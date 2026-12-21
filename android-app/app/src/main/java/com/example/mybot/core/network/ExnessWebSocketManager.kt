package com.example.mybot.core.network

import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.ExnessApiSigner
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
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Parsed tick frame from the Exness Public Trader API WebSocket ticks stream.
 */
data class ParsedExnessTick(
    val instrument: String,
    val canonicalSymbol: String,
    val bid: Double,
    val ask: Double,
    val timestampMs: Long
) {
    val mid: Double get() = (bid + ask) * 0.5
    val spread: Double get() = (ask - bid).coerceAtLeast(0.0)
}

/**
 * Direct Exness Public Trader API WebSocket client (Hướng B — zero PC required).
 *
 * Connects to `wss://{wsHost}/v1/server-events/accounts/{accountId}/ws/ticks` with:
 * - `Sec-WebSocket-Protocol: exness-ws-protocol`
 * - Fresh per-attempt Ed25519 signed `GET` headers (`EXN-IDEMPOTENCY-KEY = ""`, `X-Request-ID = UUID`)
 *   or `Authorization: Bearer ...`
 * - Automatic protocol negotiation: starts with legacy subscribe payload and falls back to `streams`
 *   payload seamlessly on `{"code":3000,"error_message":"REQUEST_INVALID"}`.
 * - Synchronized `socketLock` + `AtomicReference<WebSocket?>`, generation guards, stale-stream
 *   watchdog, and exponential backoff reconnect.
 */
class ExnessWebSocketManager(
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val scope: CoroutineScope,
    private val onTick: (canonicalSymbol: String, bid: Double, ask: Double, timestampMs: Long) -> Unit,
    private val onStatusChanged: (connected: Boolean, statusText: String) -> Unit
) {
    private enum class SubscribeProtocol {
        LEGACY,
        STREAMS
    }

    private data class SessionTarget(
        val wsOrigin: String,
        val accountId: String,
        val apiKey: String,
        val apiSecret: String,
        val clockOffsetMs: Long,
        val connectedStatusText: String
    )

    private val generation = AtomicLong(0L)
    private val retryAttempt = AtomicInteger(0)
    private val requestSeq = AtomicInteger(0)
    private val exceptionHandler = createSafeExceptionHandler(logger, FEATURE, LAYER)
    private val socketLock = Any()
    private val activeSocketRef = AtomicReference<WebSocket?>(null)

    @Volatile
    private var activeConnected: Boolean = false

    @Volatile
    private var lastFrameReceivedMs: Long = 0L

    @Volatile
    private var subscribeProtocol: SubscribeProtocol = SubscribeProtocol.LEGACY

    @Volatile
    private var subscribedInstruments: List<String> = emptyList()

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var watchdogJob: Job? = null

    companion object {
        private const val FEATURE = "NETWORK"
        private const val LAYER = "EXNESS_WS"
        private const val WS_SUBPROTOCOL = "exness-ws-protocol"
        private const val DEFAULT_WS_ORIGIN = "wss://ws.api.exness.com"
        private const val WATCHDOG_CHECK_INTERVAL_MS = 5_000L
        private const val STALE_STREAM_THRESHOLD_MS = 25_000L

        private val KNOWN_QUOTES = setOf("USD", "JPY", "GBP", "EUR", "CHF", "CAD", "AUD", "NZD")

        private val CANONICAL_TO_EXNESS = mapOf(
            "WTI/USD" to "USOIL",
            "NAS100" to "USTEC",
            "SPX500" to "US500",
            "US30" to "US30"
        )

        private val EXNESS_TO_CANONICAL = mapOf(
            "USOIL" to "WTI/USD",
            "WTIUSD" to "WTI/USD",
            "USTEC" to "NAS100",
            "NAS100" to "NAS100",
            "US500" to "SPX500",
            "SPX500" to "SPX500",
            "US30" to "US30"
        )

        private val ISO_SECONDS_UTC = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
        }

        private val ISO_REGEX = Regex(
            """^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})?$"""
        )

        /**
         * Converts an HTTP(S)/WS(S) base URL into a clean `ws(s)://host[:port]` origin.
         */
        fun toWsOrigin(rawBaseUrl: String): String {
            val trimmed = rawBaseUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_WS_ORIGIN
            return when {
                trimmed.startsWith("https://", ignoreCase = true) -> "wss://${trimmed.substring(8)}"
                trimmed.startsWith("http://", ignoreCase = true) -> "ws://${trimmed.substring(7)}"
                trimmed.startsWith("wss://", ignoreCase = true) -> "wss://${trimmed.substring(6)}"
                trimmed.startsWith("ws://", ignoreCase = true) -> "ws://${trimmed.substring(5)}"
                else -> "wss://$trimmed"
            }
        }

        /**
         * Builds the Exness Public Trader API ticks path `/v1/server-events/accounts/{accountId}/ws/ticks`.
         */
        fun buildTicksPath(accountId: String): String =
            "/v1/server-events/accounts/${accountId.trim()}/ws/ticks"

        /**
         * Maps a canonical MyBot symbol (e.g. `XAU/USD`, `WTI/USD`) to an Exness API instrument (`XAUUSD`, `USOIL`).
         */
        fun toExnessInstrument(symbol: String): String {
            val clean = symbol.trim().uppercase(Locale.US)
            if (clean.isEmpty()) return ""
            CANONICAL_TO_EXNESS[clean]?.let { return it }
            return clean.replace("/", "").replace("-", "")
        }

        /**
         * Maps an Exness API instrument name (e.g. `XAUUSD`, `XAUUSDm`, `USOIL`) to canonical MyBot symbol (`XAU/USD`, `WTI/USD`).
         */
        fun canonicalizeExnessInstrument(rawInstrument: String): String {
            val trimmed = rawInstrument.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.contains('/')) {
                return trimmed.uppercase(Locale.US)
            }
            // Strip trailing lowercase broker suffix (e.g. XAUUSDm -> XAUUSD, EURUSDc -> EURUSD)
            val withoutLowerSuffix = if (trimmed.length > 4 &&
                trimmed.last().isLowerCase() &&
                trimmed.dropLast(1).any { it.isUpperCase() }
            ) {
                trimmed.dropLast(1)
            } else {
                trimmed
            }
            val upper = withoutLowerSuffix.uppercase(Locale.US)
            EXNESS_TO_CANONICAL[upper]?.let { return it }

            if (upper.endsWith("USDT") && upper.length > 4) {
                return "${upper.dropLast(4)}/USDT"
            }
            if (upper.length in 6..8) {
                val quote = upper.takeLast(3)
                val base = upper.dropLast(3)
                if (quote in KNOWN_QUOTES && base.all { it.isLetter() }) {
                    return "$base/$quote"
                }
            }
            return upper
        }

        /**
         * Builds the legacy Exness subscribe JSON frame:
         * `{"id":"ticks-1","subscribe":{"event":"ticks","instruments":["XAUUSD"]}}`
         */
        fun buildLegacySubscribeFrame(requestId: String, instruments: List<String>): String {
            val root = JSONObject()
            root.put("id", requestId)
            val sub = JSONObject()
            sub.put("event", "ticks")
            val arr = JSONArray()
            for (inst in instruments) {
                arr.put(inst)
            }
            sub.put("instruments", arr)
            root.put("subscribe", sub)
            return root.toString()
        }

        /**
         * Builds the fallback `streams` Exness subscribe JSON frame:
         * `{"type":"subscribe","streams":[{"event":"ticks","instruments":["XAUUSD"]}]}`
         */
        fun buildStreamsSubscribeFrame(instruments: List<String>): String {
            val root = JSONObject()
            root.put("type", "subscribe")
            val streamObj = JSONObject()
            streamObj.put("event", "ticks")
            val arr = JSONArray()
            for (inst in instruments) {
                arr.put(inst)
            }
            streamObj.put("instruments", arr)
            val streams = JSONArray()
            streams.put(streamObj)
            root.put("streams", streams)
            return root.toString()
        }

        /**
         * Deterministic parser for Exness WebSocket tick JSON payloads (supports both numeric and string
         * bid/ask values, ISO-8601 UTC or epoch ms/s timestamps, and top-level or `data`/`tick` wrapped frames).
         */
        fun parseExnessTickJson(raw: String, fallbackNowMs: Long = System.currentTimeMillis()): ParsedExnessTick? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            val root = try {
                JSONObject(trimmed)
            } catch (_: Exception) {
                return null
            }

            val payload = root.optJSONObject("data")
                ?: root.optJSONObject("tick")
                ?: root.optJSONObject("payload")
                ?: root

            val instrument = payload.optString("instrument", "")
                .ifBlank { payload.optString("symbol", "") }
                .trim()
            if (instrument.isEmpty()) return null

            val bid = readPositiveDouble(payload, "bid") ?: return null
            val ask = readPositiveDouble(payload, "ask") ?: return null
            val timestampMs = parseTimestampMs(payload.opt("timestamp") ?: payload.opt("time"))
                ?: fallbackNowMs

            return ParsedExnessTick(
                instrument = instrument,
                canonicalSymbol = canonicalizeExnessInstrument(instrument),
                bid = bid,
                ask = ask,
                timestampMs = timestampMs
            )
        }

        /**
         * Parses ISO-8601 UTC timestamps (`2026-12-21T14:30:00.123Z`) or epoch milliseconds/seconds
         * without relying on API 26+ `java.time`.
         */
        fun parseTimestampMs(raw: Any?): Long? {
            if (raw == null || raw == JSONObject.NULL) return null
            when (raw) {
                is Number -> {
                    val v = raw.toLong()
                    if (v <= 0L) return null
                    return if (v < 1_000_000_000_000L) v * 1_000L else v
                }
                is String -> {
                    val s = raw.trim()
                    if (s.isEmpty()) return null
                    s.toLongOrNull()?.let { num ->
                        if (num <= 0L) return null
                        return if (num < 1_000_000_000_000L) num * 1_000L else num
                    }
                    val match = ISO_REGEX.matchEntire(s) ?: return null
                    val basePart = match.groupValues[1]
                    val fracPart = match.groupValues[2]
                    val zonePart = match.groupValues[3]
                    val baseMs = try {
                        val fmt = ISO_SECONDS_UTC.get() ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                            timeZone = TimeZone.getTimeZone("UTC")
                            isLenient = false
                        }
                        fmt.parse(basePart)?.time ?: return null
                    } catch (_: Exception) {
                        return null
                    }
                    val millis = if (fracPart.isNotEmpty()) {
                        fracPart.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                    } else {
                        0L
                    }
                    val tzOffsetMs = parseZoneOffsetMs(zonePart)
                    return baseMs + millis - tzOffsetMs
                }
                else -> return null
            }
        }

        private fun parseZoneOffsetMs(zone: String): Long {
            if (zone.isEmpty() || zone.equals("Z", ignoreCase = true)) return 0L
            val sign = if (zone[0] == '-') -1L else 1L
            val digits = zone.substring(1).replace(":", "")
            if (digits.length != 4) return 0L
            val hh = digits.substring(0, 2).toLongOrNull() ?: return 0L
            val mm = digits.substring(2, 4).toLongOrNull() ?: return 0L
            return sign * ((hh * 60L) + mm) * 60_000L
        }

        private fun readPositiveDouble(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key)
            val parsed = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            } ?: return null
            return parsed.takeIf { it.isFinite() && it > 0.0 }
        }
    }

    fun isConnected(): Boolean = activeConnected

    fun lastFrameAgeMs(nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastFrameReceivedMs
        return if (last <= 0L) Long.MAX_VALUE else (nowMs - last).coerceAtLeast(0L)
    }

    fun connect(
        wsBaseUrl: String,
        accountId: String,
        apiKey: String,
        apiSecret: String,
        instruments: List<String>,
        clockOffsetMs: Long = 0L,
        connectedStatusText: String = "EXNESS DIRECT WS"
    ) {
        val cleanAccountId = accountId.trim()
        val normalizedInstruments = instruments
            .map { toExnessInstrument(it) }
            .filter { it.isNotEmpty() }
            .distinct()

        val gen = generation.incrementAndGet()
        retryAttempt.set(0)
        cancelBackgroundJobs()
        closeActiveSocket()

        if (cleanAccountId.isEmpty() || normalizedInstruments.isEmpty()) {
            onStatusChanged(false, "THIẾU ACCOUNT ID / SYMBOL EXNESS")
            return
        }

        val target = SessionTarget(
            wsOrigin = toWsOrigin(wsBaseUrl),
            accountId = cleanAccountId,
            apiKey = apiKey.trim(),
            apiSecret = apiSecret.trim(),
            clockOffsetMs = clockOffsetMs,
            connectedStatusText = connectedStatusText
        )
        subscribedInstruments = normalizedInstruments
        subscribeProtocol = SubscribeProtocol.LEGACY

        onStatusChanged(false, "ĐANG KẾT NỐI EXNESS WS...")
        openSocket(gen, target)
    }

    /**
     * Convenience overload subscribing to a single canonical or broker symbol.
     */
    fun connect(
        wsBaseUrl: String,
        accountId: String,
        apiKey: String,
        apiSecret: String,
        symbol: String,
        clockOffsetMs: Long = 0L,
        connectedStatusText: String = "EXNESS DIRECT WS"
    ) {
        connect(
            wsBaseUrl = wsBaseUrl,
            accountId = accountId,
            apiKey = apiKey,
            apiSecret = apiSecret,
            instruments = listOf(symbol),
            clockOffsetMs = clockOffsetMs,
            connectedStatusText = connectedStatusText
        )
    }

    /**
     * Updates the subscribed instrument set live on an already-open socket without tearing down TCP.
     */
    fun updateInstruments(instruments: List<String>): Boolean {
        val normalized = instruments
            .map { toExnessInstrument(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (normalized.isEmpty()) return false
        subscribedInstruments = normalized
        val ws = synchronized(socketLock) { activeSocketRef.get() }
        if (ws != null && activeConnected) {
            return sendSubscribeFrame(ws, normalized, subscribeProtocol)
        }
        return false
    }

    fun disconnect() {
        generation.incrementAndGet()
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
            logger.w(FEATURE, LAYER, "Exness WebSocket close failed; forcing cancel", throwable = t)
            try {
                old.cancel()
            } catch (cancelErr: Throwable) {
                logger.w(FEATURE, LAYER, "Exness WebSocket cancel failed", throwable = cancelErr)
            }
        }
    }

    private fun openSocket(gen: Long, target: SessionTarget) {
        if (gen != generation.get()) return
        val path = buildTicksPath(target.accountId)
        val url = "${target.wsOrigin}$path"

        val authHeaders = ExnessApiSigner.buildAuthHeaders(
            apiKey = target.apiKey,
            apiSecret = target.apiSecret,
            method = "GET",
            pathWithQuery = path,
            body = "",
            idempotencyKey = "",
            nowMs = System.currentTimeMillis(),
            clockOffsetMs = target.clockOffsetMs
        )
        if (authHeaders == null) {
            logger.w(
                feature = FEATURE,
                layer = LAYER,
                message = "Unable to build Exness WS auth headers; invalid or missing credentials"
            )
            onStatusChanged(false, "KEY EXNESS KHÔNG HỢP LỆ")
            return
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Sec-WebSocket-Protocol", WS_SUBPROTOCOL)
            .header("X-Request-ID", UUID.randomUUID().toString())
        for ((k, v) in authHeaders) {
            reqBuilder.header(k, v)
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
                val instruments = subscribedInstruments
                logger.i(
                    feature = FEATURE,
                    layer = LAYER,
                    message = "Exness Direct WebSocket connected",
                    context = mapOf(
                        "origin" to target.wsOrigin,
                        "instruments" to instruments.joinToString(","),
                        "protocol" to subscribeProtocol.name
                    )
                )
                sendSubscribeFrame(webSocket, instruments, subscribeProtocol)
                onStatusChanged(true, target.connectedStatusText)
                startStaleStreamWatchdog(gen, target)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(gen, webSocket)) return
                lastFrameReceivedMs = System.currentTimeMillis()
                handleMessage(webSocket, text)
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
                    message = "Exness Direct WebSocket closed; scheduling reconnect",
                    context = mapOf("code" to code, "reason" to reason.ifBlank { "none" })
                )
                onStatusChanged(false, "EXNESS WS ĐÃ NGẮT - ĐANG KẾT NỐI LẠI...")
                scheduleReconnect(gen, target)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrentSocket(gen, webSocket)) return
                activeConnected = false
                watchdogJob?.cancel()
                val httpCode = response?.code ?: -1
                logger.w(
                    feature = FEATURE,
                    layer = LAYER,
                    message = "Exness Direct WebSocket failure",
                    context = mapOf("httpCode" to httpCode, "origin" to target.wsOrigin),
                    throwable = t
                )
                if (httpCode == 401 || httpCode == 403) {
                    onStatusChanged(false, "EXNESS WS TỪ CHỐI XÁC THỰC ($httpCode)")
                    return
                }
                onStatusChanged(false, "EXNESS WS LỖI - ĐANG KẾT NỐI LẠI...")
                scheduleReconnect(gen, target)
            }
        }

        synchronized(socketLock) {
            if (gen != generation.get()) return
            val created = client.newWebSocket(request, listener)
            activeSocketRef.set(created)
        }
    }

    private fun sendSubscribeFrame(
        webSocket: WebSocket,
        instruments: List<String>,
        protocol: SubscribeProtocol
    ): Boolean {
        if (instruments.isEmpty()) return false
        val frame = when (protocol) {
            SubscribeProtocol.LEGACY -> buildLegacySubscribeFrame("ticks-${requestSeq.incrementAndGet()}", instruments)
            SubscribeProtocol.STREAMS -> buildStreamsSubscribeFrame(instruments)
        }
        return try {
            webSocket.send(frame)
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed sending Exness subscribe frame", throwable = t)
            false
        }
    }

    private fun handleMessage(webSocket: WebSocket, rawText: String) {
        try {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return
            val obj = JSONObject(trimmed)

            // Subscribe ACK: {"id":"ticks-1","code":200}
            if (obj.has("code")) {
                val code = obj.optInt("code", -1)
                if (code == 200) {
                    logger.d(
                        feature = FEATURE,
                        layer = LAYER,
                        message = "Exness WS subscribe ACK received",
                        context = mapOf("id" to obj.optString("id", ""))
                    )
                    return
                }
                val errMsg = obj.optString("error_message", obj.optString("message", ""))
                val isRequestInvalid = code == 3000 || errMsg.equals("REQUEST_INVALID", ignoreCase = true)
                if (isRequestInvalid && subscribeProtocol == SubscribeProtocol.LEGACY) {
                    subscribeProtocol = SubscribeProtocol.STREAMS
                    logger.i(
                        feature = FEATURE,
                        layer = LAYER,
                        message = "Exness WS returned REQUEST_INVALID (3000); auto-switching to streams subscribe format"
                    )
                    sendSubscribeFrame(webSocket, subscribedInstruments, SubscribeProtocol.STREAMS)
                    return
                }
                logger.w(
                    feature = FEATURE,
                    layer = LAYER,
                    message = "Exness WS server status message",
                    context = mapOf("code" to code, "error" to errMsg)
                )
                return
            }

            val parsed = parseExnessTickJson(trimmed) ?: return
            onTick(parsed.canonicalSymbol, parsed.bid, parsed.ask, parsed.timestampMs)
        } catch (t: Throwable) {
            logger.w(
                feature = FEATURE,
                layer = LAYER,
                message = "Failed to parse Exness WebSocket frame",
                context = mapOf("payloadLen" to rawText.length),
                throwable = t
            )
        }
    }

    private fun startStaleStreamWatchdog(gen: Long, target: SessionTarget) {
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
                        message = "Exness WS stalled for ${silenceMs}ms; forcing reconnect"
                    )
                    onStatusChanged(false, "EXNESS WS ĐANG KẾT NỐI LẠI...")
                    closeActiveSocket()
                    openSocket(gen, target)
                    break
                }
            }
        }
    }

    private fun scheduleReconnect(gen: Long, target: SessionTarget) {
        if (gen != generation.get()) return
        val attempt = retryAttempt.incrementAndGet()
        val backoffMs = min(20_000L, 1_000L * (1L shl min(attempt - 1, 4)))
        reconnectJob?.cancel()
        reconnectJob = scope.launch(dispatchers.io + exceptionHandler) {
            delay(backoffMs)
            if (gen == generation.get()) {
                closeActiveSocket()
                openSocket(gen, target)
            }
        }
    }
}
