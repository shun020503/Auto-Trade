package com.example.mybot.core.network

import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Lightweight 1-second real-time ticker frame streamed from Binance `!miniTicker@arr`.
 */
data class MiniTickerTick(
    val symbol: String,
    val price: Double,
    val open24h: Double,
    val high24h: Double,
    val low24h: Double,
    val quoteVolume: Double
) {
    val change24hPct: Double
        get() = if (open24h > 0.0 && open24h.isFinite()) {
            ((price - open24h) / open24h) * 100.0
        } else {
            0.0
        }
}

/**
 * Live Binance WebSocket manager streaming `<sym>@kline_<tf>`, `<sym>@aggTrade`, and `!miniTicker@arr`
 * over a SINGLE combined WebSocket with:
 * - Fast handshake failover (`3s`) + per-mode healthy endpoint caching (never stalls 8s on blocked mirrors)
 * - Stale-stream watchdog (`10s` silence triggers automatic failover & reconnect)
 * - Generation guards, exponential backoff reconnect, injected [DispatcherProvider], and [AppLogger] reporting
 */
class BinanceWebSocketManager(
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val scope: CoroutineScope,
    private val onPriceTick: (symbol: String, price: Double) -> Unit,
    private val onKlineUpdate: (symbol: String, timeframe: String, candle: Candle, isClosed: Boolean) -> Unit,
    private val onStatusChanged: (connected: Boolean, statusText: String) -> Unit,
    private val onMiniTickersBatch: (Map<String, MiniTickerTick>) -> Unit = {}
) {
    private val generation = AtomicLong(0L)
    private val retryAttempt = AtomicInteger(0)
    private val exceptionHandler = createSafeExceptionHandler(logger, "NETWORK", "WS")
    private val preferredHostByMode = ConcurrentHashMap<MarketMode, String>()
    private val socketLock = Any()
    private val activeSocketRef = AtomicReference<WebSocket?>(null)

    @Volatile
    private var activeConnected: Boolean = false

    @Volatile
    private var lastFrameReceivedMs: Long = 0L

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var handshakeTimeoutJob: Job? = null

    @Volatile
    private var watchdogJob: Job? = null

    companion object {
        private const val HANDSHAKE_FAILOVER_MS = 3_000L
        private const val WATCHDOG_CHECK_INTERVAL_MS = 3_000L
        private const val STALE_STREAM_THRESHOLD_MS = 10_000L

        private val FUTURES_WS_HOSTS = listOf(
            "wss://fstream.binance.com",
            "wss://fstream.binance.com:9443"
        )
        private val SPOT_WS_HOSTS = listOf(
            "wss://data-stream.binance.vision",
            "wss://stream.binance.com:443"
        )

        /**
         * Parses a Binance `!miniTicker@arr` JSON array into a map of canonical `BASE/USDT` symbols
         * to real-time [MiniTickerTick] snapshots.
         */
        fun parseMiniTickerArray(arr: JSONArray): Map<String, MiniTickerTick> {
            val out = HashMap<String, MiniTickerTick>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawSym = o.optString("s", "").trim().uppercase(Locale.US)
                if (!rawSym.endsWith("USDT") || rawSym.length <= 4) continue
                val close = o.optString("c", "").toDoubleOrNull() ?: continue
                if (!close.isFinite() || close <= 0.0) continue
                val open = o.optString("o", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val high = o.optString("h", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: close
                val low = o.optString("l", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: close
                val qVol = o.optString("q", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val canonical = "${rawSym.dropLast(4)}/USDT"
                out[canonical] = MiniTickerTick(
                    symbol = canonical,
                    price = close,
                    open24h = open,
                    high24h = high,
                    low24h = low,
                    quoteVolume = qVol
                )
            }
            return out
        }

        /**
         * Parses a Binance WebSocket `"kline"` inner `"k"` JSON object into `(Candle, isClosed)`,
         * extracting live taker buy base asset volume from field `"V"` (clamped to `[0.0, volume]`).
         */
        fun parseKlineObject(k: JSONObject): Pair<Candle, Boolean>? {
            val openTime = k.optLong("t", 0L)
            val open = k.optString("o", "").toDoubleOrNull() ?: return null
            val high = k.optString("h", "").toDoubleOrNull() ?: return null
            val low = k.optString("l", "").toDoubleOrNull() ?: return null
            val close = k.optString("c", "").toDoubleOrNull() ?: return null
            if (openTime <= 0L ||
                !open.isFinite() ||
                !high.isFinite() ||
                !low.isFinite() ||
                !close.isFinite() ||
                close <= 0.0
            ) {
                return null
            }
            val rawVolume = k.optString("v", "").toDoubleOrNull() ?: 0.0
            val volume = if (rawVolume.isFinite() && rawVolume > 0.0) rawVolume else 0.0
            val rawTakerBuy = k.optString("V", "0").toDoubleOrNull() ?: 0.0
            val takerBuy = if (rawTakerBuy.isFinite() && rawTakerBuy > 0.0 && volume > 0.0) {
                rawTakerBuy.coerceAtMost(volume)
            } else {
                0.0
            }
            val isClosed = k.optBoolean("x", false)
            val candle = Candle(
                timestampMs = openTime,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume,
                takerBuyVolume = takerBuy
            )
            return candle to isClosed
        }
    }

    fun lastFrameAgeMs(nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastFrameReceivedMs
        return if (last <= 0L) Long.MAX_VALUE else (nowMs - last).coerceAtLeast(0L)
    }

    fun connect(
        symbol: String,
        timeframe: String,
        marketMode: MarketMode,
        emitSymbol: String = symbol,
        connectedStatusText: String = "WS LIVE (BINANCE)"
    ) {
        val normalizedStreamSym = symbol.trim().uppercase(Locale.US)
        val normalizedEmitSym = emitSymbol.trim().uppercase(Locale.US).ifBlank { normalizedStreamSym }
        val normalizedTf = normalizeTimeframe(timeframe)
        val gen = generation.incrementAndGet()
        retryAttempt.set(0)
        cancelBackgroundJobs()
        closeActiveSocket()

        onStatusChanged(false, "ĐANG KẾT NỐI WS...")
        logger.d(
            feature = "NETWORK",
            layer = "WS",
            message = "Connecting Binance stream",
            context = mapOf(
                "streamSymbol" to normalizedStreamSym,
                "emitSymbol" to normalizedEmitSym,
                "timeframe" to normalizedTf,
                "mode" to marketMode.id
            )
        )
        openSocket(
            gen = gen,
            streamSymbol = normalizedStreamSym,
            emitSymbol = normalizedEmitSym,
            timeframe = normalizedTf,
            marketMode = marketMode,
            connectedStatusText = connectedStatusText,
            attempt = 0
        )
    }

    fun disconnect() {
        generation.incrementAndGet()
        cancelBackgroundJobs()
        closeActiveSocket()
    }

    private fun cancelBackgroundJobs() {
        reconnectJob?.cancel()
        reconnectJob = null
        handshakeTimeoutJob?.cancel()
        handshakeTimeoutJob = null
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun isCurrentSocket(gen: Long, webSocket: WebSocket): Boolean =
        gen == generation.get() && synchronized(socketLock) { activeSocketRef.get() === webSocket }

    private fun closeActiveSocket() {
        activeConnected = false
        val old = synchronized(socketLock) { activeSocketRef.getAndSet(null) }
        if (old == null) return
        try {
            old.close(1000, "Client switch/disconnect")
        } catch (t: Throwable) {
            logger.w("NETWORK", "WS", "WebSocket close failed; forcing cancel", throwable = t)
            try {
                old.cancel()
            } catch (cancelErr: Throwable) {
                logger.w("NETWORK", "WS", "WebSocket cancel failed", throwable = cancelErr)
            }
        }
    }

    private fun orderedHosts(marketMode: MarketMode): List<String> {
        val baseList = if (marketMode == MarketMode.FUTURES) FUTURES_WS_HOSTS else SPOT_WS_HOSTS
        val preferred = preferredHostByMode[marketMode]
        return if (preferred != null && preferred in baseList) {
            listOf(preferred) + baseList.filterNot { it == preferred }
        } else {
            baseList
        }
    }

    private fun openSocket(
        gen: Long,
        streamSymbol: String,
        emitSymbol: String,
        timeframe: String,
        marketMode: MarketMode,
        connectedStatusText: String,
        attempt: Int
    ) {
        if (gen != generation.get()) return
        val raw = streamSymbol.replace("/", "").replace("-", "").lowercase(Locale.US)
        val streams = "${raw}@kline_${timeframe}/${raw}@aggTrade/!miniTicker@arr"
        val hosts = orderedHosts(marketMode)
        val host = hosts[attempt % hosts.size]
        val url = "$host/stream?streams=$streams"
        val request = Request.Builder().url(url).build()

        activeConnected = false
        handshakeTimeoutJob?.cancel()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentSocket(gen, webSocket)) {
                    webSocket.close(1000, "Stale generation")
                    return
                }
                handshakeTimeoutJob?.cancel()
                activeConnected = true
                lastFrameReceivedMs = System.currentTimeMillis()
                retryAttempt.set(0)
                val allowedForMode = if (marketMode == MarketMode.FUTURES) FUTURES_WS_HOSTS else SPOT_WS_HOSTS
                if (host in allowedForMode) {
                    preferredHostByMode[marketMode] = host
                }
                logger.i(
                    feature = "NETWORK",
                    layer = "WS",
                    message = "Binance WebSocket connected",
                    context = mapOf(
                        "streamSymbol" to streamSymbol,
                        "emitSymbol" to emitSymbol,
                        "timeframe" to timeframe,
                        "host" to host
                    )
                )
                onStatusChanged(true, connectedStatusText)
                startStaleStreamWatchdog(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, host)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(gen, webSocket)) return
                lastFrameReceivedMs = System.currentTimeMillis()
                handleMessage(emitSymbol, timeframe, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrentSocket(gen, webSocket)) return
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrentSocket(gen, webSocket)) return
                activeConnected = false
                watchdogJob?.cancel()
                logger.w(
                    feature = "NETWORK",
                    layer = "WS",
                    message = "Binance WebSocket closed; scheduling reconnect",
                    context = mapOf("code" to code, "reason" to reason.ifBlank { "none" }, "symbol" to emitSymbol, "host" to host)
                )
                onStatusChanged(false, "WS ĐÃ NGẮT - ĐANG KẾT NỐI LẠI...")
                scheduleReconnect(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, failedHost = host)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentSocket(gen, webSocket)) return
                activeConnected = false
                handshakeTimeoutJob?.cancel()
                watchdogJob?.cancel()
                logger.w(
                    feature = "NETWORK",
                    layer = "WS",
                    message = "Binance WebSocket failure; rotating mirror",
                    context = mapOf("symbol" to emitSymbol, "host" to host, "httpCode" to (response?.code ?: -1)),
                    throwable = t
                )
                onStatusChanged(false, "WS ĐANG CHUYỂN MÁY CHỦ...")
                scheduleReconnect(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, failedHost = host)
            }
        }
        val ws = synchronized(socketLock) {
            if (gen != generation.get()) return
            client.newWebSocket(request, listener).also { created ->
                activeSocketRef.set(created)
            }
        }

        // Fast handshake failover: if primary host (e.g., fstream) hangs > 3s, rotate immediately to healthy mirror
        handshakeTimeoutJob = scope.launch(dispatchers.io + exceptionHandler) {
            delay(HANDSHAKE_FAILOVER_MS)
            if (isCurrentSocket(gen, ws) && !activeConnected) {
                logger.w(
                    feature = "NETWORK",
                    layer = "WS",
                    message = "WebSocket handshake timed out after ${HANDSHAKE_FAILOVER_MS}ms; switching mirror immediately",
                    context = mapOf("host" to host, "symbol" to emitSymbol)
                )
                if (preferredHostByMode[marketMode] == host) {
                    preferredHostByMode.remove(marketMode)
                }
                closeActiveSocket()
                val nextAttempt = retryAttempt.incrementAndGet()
                openSocket(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, nextAttempt)
            }
        }
    }

    private fun startStaleStreamWatchdog(
        gen: Long,
        streamSymbol: String,
        emitSymbol: String,
        timeframe: String,
        marketMode: MarketMode,
        connectedStatusText: String,
        currentHost: String
    ) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(dispatchers.io + exceptionHandler) {
            while (isActive && gen == generation.get()) {
                delay(WATCHDOG_CHECK_INTERVAL_MS)
                if (gen != generation.get() || !activeConnected) break
                val silenceMs = lastFrameAgeMs()
                if (silenceMs > STALE_STREAM_THRESHOLD_MS) {
                    logger.w(
                        feature = "NETWORK",
                        layer = "WS",
                        message = "Binance WebSocket stalled for ${silenceMs}ms; forcing reconnect",
                        context = mapOf("symbol" to emitSymbol, "host" to currentHost)
                    )
                    if (preferredHostByMode[marketMode] == currentHost) {
                        preferredHostByMode.remove(marketMode)
                    }
                    onStatusChanged(false, "WS ĐANG KẾT NỐI LẠI...")
                    closeActiveSocket()
                    val nextAttempt = retryAttempt.incrementAndGet()
                    openSocket(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, nextAttempt)
                    break
                }
            }
        }
    }

    private fun scheduleReconnect(
        gen: Long,
        streamSymbol: String,
        emitSymbol: String,
        timeframe: String,
        marketMode: MarketMode,
        connectedStatusText: String,
        failedHost: String
    ) {
        if (gen != generation.get()) return
        if (preferredHostByMode[marketMode] == failedHost) {
            preferredHostByMode.remove(marketMode)
        }
        val attempt = retryAttempt.incrementAndGet()
        // Immediate rotation on first 2 attempts across mirrors, then exponential backoff
        val backoffMs = if (attempt <= 2) {
            400L
        } else {
            min(20_000L, 1_500L * (1L shl min(attempt - 2, 4)))
        }
        reconnectJob?.cancel()
        reconnectJob = scope.launch(dispatchers.io + exceptionHandler) {
            delay(backoffMs)
            if (gen == generation.get()) {
                closeActiveSocket()
                openSocket(gen, streamSymbol, emitSymbol, timeframe, marketMode, connectedStatusText, attempt)
            }
        }
    }

    private fun handleMessage(symbol: String, timeframe: String, rawText: String) {
        try {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return
            if (trimmed.startsWith("[")) {
                val batch = parseMiniTickerArray(JSONArray(trimmed))
                if (batch.isNotEmpty()) {
                    onMiniTickersBatch(batch)
                }
                return
            }

            val root = JSONObject(trimmed)
            val dataVal = root.opt("data")
            if (dataVal is JSONArray) {
                val batch = parseMiniTickerArray(dataVal)
                if (batch.isNotEmpty()) {
                    onMiniTickersBatch(batch)
                }
                return
            }

            val data = (dataVal as? JSONObject) ?: root
            val eventType = data.optString("e", "")
            when (eventType) {
                "aggTrade" -> {
                    val price = data.optString("p", "").toDoubleOrNull() ?: return
                    if (price.isFinite() && price > 0.0) {
                        onPriceTick(symbol, price)
                    }
                }
                "kline" -> {
                    val k = data.optJSONObject("k") ?: return
                    val (candle, isClosed) = parseKlineObject(k) ?: return
                    onPriceTick(symbol, candle.close)
                    onKlineUpdate(symbol, timeframe, candle, isClosed)
                }
            }
        } catch (t: Throwable) {
            logger.w(
                feature = "NETWORK",
                layer = "WS",
                message = "Failed to parse Binance WebSocket frame",
                context = mapOf("symbol" to symbol, "payloadLen" to rawText.length),
                throwable = t
            )
        }
    }

    private fun normalizeTimeframe(tf: String): String {
        val clean = tf.trim().lowercase(Locale.US)
        return when (clean) {
            "1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "12h", "1d", "1w" -> clean
            else -> "4h"
        }
    }
}
