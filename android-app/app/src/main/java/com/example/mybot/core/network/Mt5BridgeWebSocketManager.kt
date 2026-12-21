package com.example.mybot.core.network

import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.createSafeExceptionHandler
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
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Parsed 150ms live tick frame streamed from the self-hosted MT5 PC/VPS Bridge WebSocket
 * (`/ws/mt5/ticks`).
 */
data class ParsedBridgeTick(
    val symbol: String,
    val brokerSymbol: String,
    val bid: Double,
    val ask: Double,
    val mid: Double,
    val spread: Double,
    val timeMs: Long,
    val source: String
)

/**
 * Real-time WebSocket client for the self-hosted Windows PC/VPS MT5 Bridge (Hướng A — 150ms ticks).
 *
 * Connects to `ws(s)://<bridgeBaseUrl>/ws/mt5/ticks?symbol=<encoded>&suffix=<encoded>&interval_ms=150`
 * (with optional `Authorization: Bearer <token>` header) and supports live zero-reconnect symbol
 * switching via `{"symbol":"...","suffix":"..."}` on the open socket.
 */
class Mt5BridgeWebSocketManager(
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val scope: CoroutineScope,
    private val onTick: (symbol: String, bid: Double, ask: Double, timeMs: Long) -> Unit,
    private val onStatusChanged: (connected: Boolean, statusText: String) -> Unit
) {
    private val generation = AtomicLong(0L)
    private val retryAttempt = AtomicInteger(0)
    private val exceptionHandler = createSafeExceptionHandler(logger, FEATURE, LAYER)
    private val socketLock = Any()
    private val activeSocketRef = AtomicReference<WebSocket?>(null)

    @Volatile
    private var activeConnected: Boolean = false

    @Volatile
    private var lastFrameReceivedMs: Long = 0L

    @Volatile
    private var activeBridgeBaseUrl: String = ""

    @Volatile
    private var activeSymbol: String = "XAU/USD"

    @Volatile
    private var activeSuffix: String = "m"

    @Volatile
    private var activeAuthToken: String = ""

    @Volatile
    private var activeIntervalMs: Int = DEFAULT_INTERVAL_MS

    @Volatile
    private var activeConnectedStatusText: String = DEFAULT_CONNECTED_STATUS

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var watchdogJob: Job? = null

    companion object {
        private const val FEATURE = "NETWORK"
        private const val LAYER = "MT5_BRIDGE_WS"
        const val DEFAULT_INTERVAL_MS: Int = 150
        const val DEFAULT_CONNECTED_STATUS: String = "EXNESS WS (150ms)"
        private const val WATCHDOG_CHECK_INTERVAL_MS = 4_000L
        private const val STALE_STREAM_THRESHOLD_MS = 12_000L

        /**
         * Builds `ws(s)://<bridgeBaseUrl>/ws/mt5/ticks?symbol=<encoded>&suffix=<encoded>&interval_ms=<ms>`.
         * Returns `null` if `bridgeBaseUrl` or `symbol` is blank.
         */
        fun buildWsUrl(
            bridgeBaseUrl: String,
            symbol: String,
            suffix: String = "m",
            intervalMs: Int = DEFAULT_INTERVAL_MS
        ): String? {
            val cleanBase = bridgeBaseUrl.trim().trimEnd('/')
            val cleanSymbol = symbol.trim().uppercase(Locale.US)
            if (cleanBase.isEmpty() || cleanSymbol.isEmpty()) return null

            val wsOrigin = when {
                cleanBase.startsWith("https://", ignoreCase = true) -> "wss://${cleanBase.substring(8)}"
                cleanBase.startsWith("http://", ignoreCase = true) -> "ws://${cleanBase.substring(7)}"
                cleanBase.startsWith("wss://", ignoreCase = true) -> "wss://${cleanBase.substring(6)}"
                cleanBase.startsWith("ws://", ignoreCase = true) -> "ws://${cleanBase.substring(5)}"
                else -> "ws://$cleanBase"
            }
            val cleanSuffix = suffix.trim().take(8)
            val safeInterval = intervalMs.coerceIn(50, 5_000)
            val encodedSymbol = URLEncoder.encode(cleanSymbol, "UTF-8")
            val encodedSuffix = URLEncoder.encode(cleanSuffix, "UTF-8")
            return "$wsOrigin/ws/mt5/ticks?symbol=$encodedSymbol&suffix=$encodedSuffix&interval_ms=$safeInterval"
        }

        /**
         * Builds the live symbol-switch JSON control message sent on an already-open Bridge socket.
         */
        fun buildSwitchSymbolFrame(symbol: String, suffix: String): String =
            JSONObject().apply {
                put("symbol", symbol.trim().uppercase(Locale.US))
                put("suffix", suffix.trim().take(8))
            }.toString()

        /**
         * Deterministic parser for MT5 PC/VPS Bridge WebSocket tick frames:
         * `{"ok":true,"symbol":"XAU/USD","broker_symbol":"XAUUSDm","bid":...,"ask":...,"mid":...,"spread":...,"time_ms":...,"source":"EXNESS_MT5_LIVE"}`
         */
        fun parseBridgeTickJson(raw: String, fallbackNowMs: Long = System.currentTimeMillis()): ParsedBridgeTick? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            val obj = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                return null
            }

            if (obj.has("ok") && !obj.optBoolean("ok", true)) {
                return null
            }

            val brokerSymbol = obj.optString("broker_symbol", "").trim()
            val symbol = obj.optString("symbol", "")
                .ifBlank { brokerSymbol }
                .trim()
                .uppercase(Locale.US)
            if (symbol.isEmpty()) return null

            val rawBid = readPositiveDouble(obj, "bid")
            val rawAsk = readPositiveDouble(obj, "ask")
            val rawMid = readPositiveDouble(obj, "mid")
            val bid = rawBid ?: rawMid ?: return null
            val ask = rawAsk ?: rawMid ?: return null
            val mid = rawMid ?: ((bid + ask) * 0.5)
            val spread = readNonNegativeDouble(obj, "spread") ?: (ask - bid).coerceAtLeast(0.0)

            val rawTime = readPositiveLong(obj, "time_ms")
                ?: readPositiveLong(obj, "timestamp_ms")
                ?: readPositiveLong(obj, "timestamp")
            val timeMs = when {
                rawTime == null -> fallbackNowMs
                rawTime < 1_000_000_000_000L -> rawTime * 1_000L
                else -> rawTime
            }
            val source = obj.optString("source", "EXNESS_MT5_LIVE").trim().ifBlank { "EXNESS_MT5_LIVE" }

            return ParsedBridgeTick(
                symbol = symbol,
                brokerSymbol = brokerSymbol.ifBlank { symbol },
                bid = bid,
                ask = ask,
                mid = mid,
                spread = spread,
                timeMs = timeMs,
                source = source
            )
        }

        private fun readPositiveDouble(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val parsed = when (val raw = obj.opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            } ?: return null
            return parsed.takeIf { it.isFinite() && it > 0.0 }
        }

        private fun readNonNegativeDouble(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val parsed = when (val raw = obj.opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            } ?: return null
            return parsed.takeIf { it.isFinite() && it >= 0.0 }
        }

        private fun readPositiveLong(obj: JSONObject, key: String): Long? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val parsed = when (val raw = obj.opt(key)) {
                is Number -> raw.toLong()
                is String -> raw.trim().toLongOrNull()
                else -> null
            } ?: return null
            return parsed.takeIf { it > 0L }
        }
    }

    fun isConnected(): Boolean = activeConnected

    fun lastFrameAgeMs(nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastFrameReceivedMs
        return if (last <= 0L) Long.MAX_VALUE else (nowMs - last).coerceAtLeast(0L)
    }

    fun connect(
        bridgeBaseUrl: String,
        symbol: String,
        suffix: String = "m",
        authToken: String = "",
        intervalMs: Int = DEFAULT_INTERVAL_MS,
        connectedStatusText: String = DEFAULT_CONNECTED_STATUS
    ) {
        val cleanBase = bridgeBaseUrl.trim().trimEnd('/')
        val cleanSymbol = symbol.trim().uppercase(Locale.US)
        val cleanSuffix = suffix.trim().take(8)
        val cleanToken = authToken.trim()

        val gen = generation.incrementAndGet()
        retryAttempt.set(0)
        cancelBackgroundJobs()
        closeActiveSocket()

        if (cleanBase.isEmpty() || cleanSymbol.isEmpty()) {
            activeBridgeBaseUrl = ""
            onStatusChanged(false, "CHƯA CẤU HÌNH MT5 BRIDGE")
            return
        }

        activeBridgeBaseUrl = cleanBase
        activeSymbol = cleanSymbol
        activeSuffix = cleanSuffix
        activeAuthToken = cleanToken
        activeIntervalMs = intervalMs.coerceIn(50, 5_000)
        activeConnectedStatusText = connectedStatusText

        onStatusChanged(false, "ĐANG KẾT NỐI MT5 BRIDGE WS...")
        openSocket(gen)
    }

    /**
     * Switches the streamed MT5 symbol live on the existing TCP WebSocket connection without
     * reconnecting. Returns `true` if the control frame was dispatched on an open socket.
     */
    fun switchSymbol(symbol: String, suffix: String = activeSuffix): Boolean {
        val cleanSymbol = symbol.trim().uppercase(Locale.US)
        if (cleanSymbol.isEmpty()) return false
        val cleanSuffix = suffix.trim().take(8)
        activeSymbol = cleanSymbol
        activeSuffix = cleanSuffix

        val ws = synchronized(socketLock) { activeSocketRef.get() }
        if (ws != null && activeConnected) {
            return try {
                val sent = ws.send(buildSwitchSymbolFrame(cleanSymbol, cleanSuffix))
                if (sent) {
                    logger.d(
                        feature = FEATURE,
                        layer = LAYER,
                        message = "Switched MT5 Bridge WS symbol in-place",
                        context = mapOf("symbol" to cleanSymbol, "suffix" to cleanSuffix)
                    )
                }
                sent
            } catch (t: Throwable) {
                logger.w(FEATURE, LAYER, "Failed sending MT5 Bridge symbol switch frame", throwable = t)
                false
            }
        }
        return false
    }

    fun disconnect() {
        generation.incrementAndGet()
        activeBridgeBaseUrl = ""
        cancelBackgroundJobs()
        closeActiveSocket()
    }

    private fun cancelBackgroundJobs() {
        reconnectJob?.cancel()
        reconnectJob = null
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
            logger.w(FEATURE, LAYER, "MT5 Bridge WebSocket close failed; forcing cancel", throwable = t)
            try {
                old.cancel()
            } catch (cancelErr: Throwable) {
                logger.w(FEATURE, LAYER, "MT5 Bridge WebSocket cancel failed", throwable = cancelErr)
            }
        }
    }

    private fun openSocket(gen: Long) {
        if (gen != generation.get()) return
        val baseUrl = activeBridgeBaseUrl
        val symbol = activeSymbol
        val suffix = activeSuffix
        val url = buildWsUrl(baseUrl, symbol, suffix, activeIntervalMs) ?: return

        val reqBuilder = Request.Builder().url(url)
        val token = activeAuthToken
        if (token.isNotBlank()) {
            val bare = if (token.startsWith("Bearer ", ignoreCase = true)) {
                token.substring(7).trim()
            } else {
                token
            }
            if (bare.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer $bare")
            }
        }
        val request = reqBuilder.build()

        activeConnected = false

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentSocket(gen, webSocket)) {
                    webSocket.close(1000, "Stale generation")
                    return
                }
                activeConnected = true
                lastFrameReceivedMs = System.currentTimeMillis()
                retryAttempt.set(0)
                logger.i(
                    feature = FEATURE,
                    layer = LAYER,
                    message = "MT5 Bridge WebSocket connected",
                    context = mapOf("symbol" to activeSymbol, "suffix" to activeSuffix)
                )
                onStatusChanged(true, activeConnectedStatusText)
                startStaleStreamWatchdog(gen)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(gen, webSocket)) return
                lastFrameReceivedMs = System.currentTimeMillis()
                handleMessage(text)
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
                    feature = FEATURE,
                    layer = LAYER,
                    message = "MT5 Bridge WebSocket closed; scheduling reconnect",
                    context = mapOf("code" to code, "reason" to reason.ifBlank { "none" }, "symbol" to activeSymbol)
                )
                onStatusChanged(false, "MT5 BRIDGE WS ĐÃ NGẮT - ĐANG KẾT NỐI LẠI...")
                scheduleReconnect(gen)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentSocket(gen, webSocket)) return
                activeConnected = false
                watchdogJob?.cancel()
                logger.w(
                    feature = FEATURE,
                    layer = LAYER,
                    message = "MT5 Bridge WebSocket failure; scheduling reconnect",
                    context = mapOf("symbol" to activeSymbol, "httpCode" to (response?.code ?: -1)),
                    throwable = t
                )
                onStatusChanged(false, "MT5 BRIDGE WS LỖI - ĐANG KẾT NỐI LẠI...")
                scheduleReconnect(gen)
            }
        }

        synchronized(socketLock) {
            if (gen != generation.get()) return
            val created = client.newWebSocket(request, listener)
            activeSocketRef.set(created)
        }
    }

    private fun handleMessage(rawText: String) {
        try {
            val parsed = parseBridgeTickJson(rawText) ?: return
            onTick(parsed.symbol, parsed.bid, parsed.ask, parsed.timeMs)
        } catch (t: Throwable) {
            logger.w(
                feature = FEATURE,
                layer = LAYER,
                message = "Failed to parse MT5 Bridge WebSocket frame",
                context = mapOf("payloadLen" to rawText.length),
                throwable = t
            )
        }
    }

    private fun startStaleStreamWatchdog(gen: Long) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(dispatchers.io + exceptionHandler) {
            while (isActive && gen == generation.get()) {
                delay(WATCHDOG_CHECK_INTERVAL_MS)
                if (gen != generation.get() || !activeConnected) break
                val silenceMs = lastFrameAgeMs()
                if (silenceMs > STALE_STREAM_THRESHOLD_MS) {
                    logger.w(
                        feature = FEATURE,
                        layer = LAYER,
                        message = "MT5 Bridge WS stalled for ${silenceMs}ms; forcing reconnect",
                        context = mapOf("symbol" to activeSymbol)
                    )
                    onStatusChanged(false, "MT5 BRIDGE WS ĐANG KẾT NỐI LẠI...")
                    closeActiveSocket()
                    openSocket(gen)
                    break
                }
            }
        }
    }

    private fun scheduleReconnect(gen: Long) {
        if (gen != generation.get()) return
        val attempt = retryAttempt.incrementAndGet()
        val backoffMs = min(15_000L, 500L * (1L shl min(attempt - 1, 5)))
        reconnectJob?.cancel()
        reconnectJob = scope.launch(dispatchers.io + exceptionHandler) {
            delay(backoffMs)
            if (gen == generation.get() && activeBridgeBaseUrl.isNotBlank()) {
                closeActiveSocket()
                openSocket(gen)
            }
        }
    }
}
