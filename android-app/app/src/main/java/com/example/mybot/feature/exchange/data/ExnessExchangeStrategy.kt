package com.example.mybot.feature.exchange.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.ExnessApiSigner
import com.example.mybot.core.common.ExnessAuthMode
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.Mt5Diagnostics
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.network.ExnessWebSocketManager
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Active Exness Direct WebSocket connection parameters exposed to [DefaultMarketRepository].
 */
data class ExnessWsConnectionInfo(
    val wsBaseUrl: String,
    val accountId: String,
    val apiKey: String,
    val apiSecret: String,
    val clockOffsetMsProvider: () -> Long
)

/**
 * Resolved Exness trading & WebSocket access-point URLs from `/v1/trading/access-point`.
 */
data class ExnessAccessPointInfo(
    val restBaseUrl: String,
    val wsBaseUrl: String = ""
)

/**
 * Parsed Exness account state from `/v1/trading/accounts/{id}/snapshot` or
 * `/v1/configuration/accounts/{id}/account`.
 */
data class ExnessAccountState(
    val accountId: String = "",
    val currency: String = "USD",
    val balance: Double = 0.0,
    val equity: Double = 0.0,
    val usedMargin: Double = 0.0,
    val freeMargin: Double = 0.0,
    val leverage: Int = 100,
    val tradingAllowed: Boolean = true
)

/**
 * Parsed Exness account snapshot containing balance/equity state, open positions, and linked SL/TP orders.
 */
data class ExnessSnapshotResult(
    val accountState: ExnessAccountState?,
    val positions: List<PositionItem>,
    val sltpOrderIdsByPositionId: Map<String, String> = emptyMap()
)

/**
 * Direct Exness Public Trader API [ExchangeStrategy] (Hướng B — zero Windows PC required).
 *
 * Implements the official Exness Public Trader API REST protocol with:
 * - RFC-8032 Ed25519 request signing (`EXN-API-KEY`, `EXN-TIMESTAMP`, `EXN-SIGN-VERSION`,
 *   `EXN-IDEMPOTENCY-KEY`, `EXN-DATA`, `EXN-SIGN`) and Bearer token authentication via [ExnessApiSigner].
 * - Automatic server-clock offset calibration from HTTP `Date` headers with single automatic retry on
 *   `AUTH_INVALID_API_KEY (1000)` / `AUTH_INVALID_SIGNATURE (1001)` / timestamp tolerance rejection.
 * - Dynamic access-point discovery (`GET /v1/trading/access-point?account_id=...`) cached per account.
 * - Per-instrument `point_digits` precision cache (`/v1/configuration/accounts/{id}/instruments/{inst}/conditions`)
 *   to eliminate `REQUEST_INVALID_PRICE (3002)`.
 * - Real-time WebSocket tick cache (`updateLiveQuoteFromWs`) patching candle tails so chart close == live ticker 100%.
 * - Clean Exness Demo Engine ($10,000 USD) delegation to [mt5Reference] Swissquote Spot BBO & Binance WS
 *   when on TESTNET without live Exness API keys (ZERO fabricated `$100.0` prices!).
 */
class ExnessExchangeStrategy(
    private val mt5Reference: Mt5ExchangeStrategy,
    private val httpClient: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val analysisEngine: AnalysisEnginePort
) : ExchangeStrategy {

    override val platform: TradingPlatform = TradingPlatform.EXNESS

    private val clockOffsetMs = AtomicLong(0L)

    @Volatile
    var exnessApiConnected: Boolean = false
        private set

    @Volatile
    var exnessWsConnected: Boolean = false
        private set

    @Volatile
    private var activeAccountId: String = ""

    @Volatile
    private var activeApiKey: String = ""

    @Volatile
    private var activeApiSecret: String = ""

    @Volatile
    private var activeBaseUrl: String = PlatformCredentials.DEFAULT_EXNESS_API_URL

    @Volatile
    private var activeWsBaseUrl: String = ""

    @Volatile
    private var activeSymbolSuffix: String = ""

    @Volatile
    private var resolvedAccessPoint: String = ""

    @Volatile
    private var resolvedWsBaseUrl: String = ""

    private val accessPointCache = ConcurrentHashMap<String, ExnessAccessPointInfo>()
    private val pointDigitsCache = ConcurrentHashMap<String, Int>()
    private val discoveredInstrumentsByAccount = ConcurrentHashMap<String, Set<String>>()
    private val positionIdBySymbolSide = ConcurrentHashMap<Pair<String, TradeSide>, String>()
    private val sltpOrderIdByPositionId = ConcurrentHashMap<String, String>()

    private val cachedPrices = ConcurrentHashMap<String, Double>()
    private val cachedChanges = ConcurrentHashMap<String, Double>()
    private val cachedHighs = ConcurrentHashMap<String, Double>()
    private val cachedLows = ConcurrentHashMap<String, Double>()
    private val cachedExnessQuotes = ConcurrentHashMap<String, ExnessQuoteSnapshot>()

    private data class HttpCallOutcome(
        val code: Int,
        val body: String,
        val isSuccessful: Boolean,
        val dateHeader: String?
    )

    private data class LinkedSltp(
        val orderId: String,
        val sl: Double,
        val tp: Double
    )

    companion object {
        private const val FEATURE = "EXCHANGE"
        private const val LAYER = "EXNESS_API"
        private const val LIVE_WS_QUOTE_TTL_MS = 15_000L
        private const val CLOCK_SYNC_DRIFT_THRESHOLD_MS = 2_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val ACCOUNT_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,32}$")
        private val SUFFIX_INVALID_CHARS = Regex("[^A-Za-z0-9._#+-]")

        private val CANONICAL_TO_EXNESS_BASE = mapOf(
            "WTI/USD" to "USOIL",
            "NAS100" to "USTEC",
            "SPX500" to "US500",
            "US30" to "US30"
        )

        private val UTC_ISO_SECONDS = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
        }

        fun mapExnessTimeframe(timeframe: String): String = when (timeframe.trim().lowercase(Locale.US)) {
            "1m" -> "M1"
            "3m" -> "M3"
            "5m" -> "M5"
            "15m" -> "M15"
            "30m" -> "M30"
            "1h", "60m" -> "H1"
            "4h" -> "H4"
            "1d" -> "D1"
            else -> "H1"
        }

        fun sanitizeSuffix(rawSuffix: String): String {
            var clean = rawSuffix.trim().replace(SUFFIX_INVALID_CHARS, "")
            while (clean.contains("..")) {
                clean = clean.replace("..", "")
            }
            return clean.take(8)
        }

        fun formatDecimal(value: Double, pointDigits: Int): String {
            if (!value.isFinite()) return "0"
            val digits = pointDigits.coerceIn(0, 8)
            return try {
                BigDecimal.valueOf(value)
                    .setScale(digits, RoundingMode.HALF_UP)
                    .toPlainString()
            } catch (_: NumberFormatException) {
                String.format(Locale.US, "%.${digits}f", value)
            }
        }

        fun normalizeBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return PlatformCredentials.DEFAULT_EXNESS_API_URL
            return when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                else -> "https://$trimmed"
            }
        }

        fun deriveWsBaseUrl(restBaseUrl: String, explicitWsUrl: String = ""): String {
            val explicit = explicitWsUrl.trim().trimEnd('/')
            if (explicit.isNotEmpty()) {
                return ExnessWebSocketManager.toWsOrigin(explicit)
            }
            val cleanRest = normalizeBaseUrl(restBaseUrl)
            if (cleanRest.equals(PlatformCredentials.DEFAULT_EXNESS_API_URL, ignoreCase = true)) {
                return ExnessWebSocketManager.toWsOrigin(PlatformCredentials.DEFAULT_EXNESS_WS_URL)
            }
            return ExnessWebSocketManager.toWsOrigin(cleanRest)
        }

        fun parseAccessPointResponse(
            body: String,
            fallbackBaseUrl: String = PlatformCredentials.DEFAULT_EXNESS_API_URL
        ): ExnessAccessPointInfo? {
            val trimmed = body.trim()
            if (!trimmed.startsWith("{")) return null
            return try {
                val root = JSONObject(trimmed)
                val obj = root.optJSONObject("data") ?: root
                val rawRest = obj.optString("access_point", "")
                    .ifBlank { obj.optString("rest_url", "") }
                    .ifBlank { obj.optString("url", "") }
                    .ifBlank { obj.optString("host", "") }
                    .trim()
                val rawWs = obj.optString("ws_access_point", "")
                    .ifBlank { obj.optString("ws_url", "") }
                    .ifBlank { obj.optString("ws_base_url", "") }
                    .ifBlank { obj.optString("websocket_url", "") }
                    .trim()
                if (rawRest.isEmpty() && rawWs.isEmpty()) return null
                val rest = if (rawRest.isNotEmpty()) normalizeBaseUrl(rawRest) else normalizeBaseUrl(fallbackBaseUrl)
                val ws = if (rawWs.isNotEmpty()) ExnessWebSocketManager.toWsOrigin(rawWs) else deriveWsBaseUrl(rest)
                ExnessAccessPointInfo(restBaseUrl = rest, wsBaseUrl = ws)
            } catch (_: Exception) {
                null
            }
        }

        fun parsePointDigitsResponse(body: String): Int? {
            val trimmed = body.trim()
            if (!trimmed.startsWith("{")) return null
            return try {
                val root = JSONObject(trimmed)
                val obj = root.optJSONObject("data")
                    ?: root.optJSONObject("conditions")
                    ?: root
                val keys = listOf("point_digits", "price_digits", "digits", "precision")
                for (k in keys) {
                    if (obj.has(k) && !obj.isNull(k)) {
                        val v = obj.optInt(k, -1)
                        if (v in 0..8) return v
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Parses Exness Public Trader API candles JSON supporting BOTH:
         * 1. Flat bars: `{"time": "...", "open": ..., "high": ..., "low": ..., "close": ..., "volume": ...}`
         * 2. Bid/Ask bars (`CandleBidAsk`): `{"time": "...", "bid": {open,high,low,close}, "ask": {open,high,low,close}, "volume": ...}`
         *
         * Skips invalid `<= 0` bars and returns candles strictly sorted ascending by `timestampMs`.
         */
        fun parseExnessCandlesResponse(body: String): List<Candle> {
            val trimmed = body.trim()
            if (trimmed.isEmpty()) return emptyList()
            return try {
                val arr: JSONArray = when {
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    trimmed.startsWith("{") -> {
                        val root = JSONObject(trimmed)
                        root.optJSONArray("candles")
                            ?: root.optJSONArray("data")
                            ?: root.optJSONArray("result")
                            ?: root.optJSONObject("data")?.optJSONArray("candles")
                            ?: return emptyList()
                    }
                    else -> return emptyList()
                }

                val byTs = LinkedHashMap<Long, Candle>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tsMs = ExnessWebSocketManager.parseTimestampMs(
                        o.opt("time") ?: o.opt("timestamp") ?: o.opt("t")
                    ) ?: continue
                    if (tsMs <= 0L) continue

                    val bidObj = o.optJSONObject("bid")
                    val askObj = o.optJSONObject("ask")

                    val open: Double
                    val high: Double
                    val low: Double
                    val close: Double

                    if (bidObj != null || askObj != null) {
                        val bO = bidObj?.let { readPositiveDouble(it, "open", "o") }
                        val bH = bidObj?.let { readPositiveDouble(it, "high", "h") }
                        val bL = bidObj?.let { readPositiveDouble(it, "low", "l") }
                        val bC = bidObj?.let { readPositiveDouble(it, "close", "c") }

                        val aO = askObj?.let { readPositiveDouble(it, "open", "o") }
                        val aH = askObj?.let { readPositiveDouble(it, "high", "h") }
                        val aL = askObj?.let { readPositiveDouble(it, "low", "l") }
                        val aC = askObj?.let { readPositiveDouble(it, "close", "c") }

                        open = averageValidPair(bO, aO) ?: continue
                        high = averageValidPair(bH, aH) ?: continue
                        low = averageValidPair(bL, aL) ?: continue
                        close = averageValidPair(bC, aC) ?: continue
                    } else {
                        open = readPositiveDouble(o, "open", "o") ?: continue
                        high = readPositiveDouble(o, "high", "h") ?: continue
                        low = readPositiveDouble(o, "low", "l") ?: continue
                        close = readPositiveDouble(o, "close", "c") ?: continue
                    }

                    if (open <= 0.0 || high <= 0.0 || low <= 0.0 || close <= 0.0) continue
                    val vol = (readNonNegativeDouble(o, "volume", "tick_volume")
                        ?: readNonNegativeDouble(o, "tickVolume", "v")
                        ?: 100.0)
                    val safeHigh = max(high, max(open, close))
                    val safeLow = min(low, min(open, close))

                    byTs[tsMs] = Candle(
                        timestampMs = tsMs,
                        open = open,
                        high = safeHigh,
                        low = safeLow,
                        close = close,
                        volume = if (vol > 0.0) vol else 100.0
                    )
                }
                byTs.values.sortedBy { it.timestampMs }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun averageValidPair(a: Double?, b: Double?): Double? = when {
            a != null && b != null -> (a + b) * 0.5
            a != null -> a
            b != null -> b
            else -> null
        }

        private fun readPositiveDouble(obj: JSONObject, primary: String, secondary: String? = null): Double? {
            val v1 = readNumberOrString(obj, primary)?.takeIf { it.isFinite() && it > 0.0 }
            if (v1 != null) return v1
            if (secondary == null) return null
            return readNumberOrString(obj, secondary)?.takeIf { it.isFinite() && it > 0.0 }
        }

        private fun readNonNegativeDouble(obj: JSONObject, primary: String, secondary: String? = null): Double? {
            val v1 = readNumberOrString(obj, primary)?.takeIf { it.isFinite() && it >= 0.0 }
            if (v1 != null) return v1
            if (secondary == null) return null
            return readNumberOrString(obj, secondary)?.takeIf { it.isFinite() && it >= 0.0 }
        }

        private fun readNumberOrString(obj: JSONObject, key: String): Double? {
            if (!obj.has(key) || obj.isNull(key)) return null
            return when (val raw = obj.opt(key)) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }
        }

        private fun formatIsoUtc(epochMs: Long): String {
            val fmt = UTC_ISO_SECONDS.get() ?: SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            return fmt.format(Date(epochMs))
        }

        private fun timeframeToMs(tf: String): Long = when (tf.trim().lowercase(Locale.US)) {
            "1m" -> 60_000L
            "3m" -> 3L * 60_000L
            "5m" -> 5L * 60_000L
            "15m" -> 15L * 60_000L
            "30m" -> 30L * 60_000L
            "1h", "60m" -> 60L * 60_000L
            "4h" -> 4L * 60L * 60_000L
            "1d" -> 24L * 60L * 60_000L
            else -> 60L * 60_000L
        }
    }

    fun getClockOffsetMs(): Long = clockOffsetMs.get()

    fun mapExnessTimeframe(timeframe: String): String = Companion.mapExnessTimeframe(timeframe)

    fun formatDecimal(value: Double, pointDigits: Int): String =
        Companion.formatDecimal(value, pointDigits)

    fun parseAccessPointResponse(
        body: String,
        fallbackBaseUrl: String = PlatformCredentials.DEFAULT_EXNESS_API_URL
    ): ExnessAccessPointInfo? = Companion.parseAccessPointResponse(body, fallbackBaseUrl)

    fun parseExnessCandlesResponse(body: String): List<Candle> =
        Companion.parseExnessCandlesResponse(body)

    fun toExnessInstrument(canonical: String, exnessSuffix: String = ""): String {
        val norm = analysisEngine.normalizeSymbol(canonical, TradingPlatform.EXNESS)
        if (norm.isBlank()) return ""
        val base = CANONICAL_TO_EXNESS_BASE[norm] ?: norm.replace("/", "").replace("-", "")
        val cleanSuffix = sanitizeSuffix(exnessSuffix)
        return if (cleanSuffix.isNotEmpty() && !base.endsWith(cleanSuffix, ignoreCase = false)) {
            base + cleanSuffix
        } else {
            base
        }
    }

    fun fromExnessInstrument(raw: String): String {
        val wsCanonical = ExnessWebSocketManager.canonicalizeExnessInstrument(raw)
        if (wsCanonical.isBlank()) return ""
        return analysisEngine.normalizeSymbol(wsCanonical, TradingPlatform.EXNESS)
    }

    fun parseExnessSnapshotResponse(
        body: String,
        nowMs: Long = System.currentTimeMillis()
    ): ExnessSnapshotResult {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return ExnessSnapshotResult(null, emptyList())
        return try {
            val root = JSONObject(trimmed)
            val data = root.optJSONObject("data") ?: root

            val accObj = data.optJSONObject("account_state")
                ?: data.optJSONObject("accountState")
                ?: data.optJSONObject("account")
                ?: if (data.has("balance") || data.has("equity")) data else null

            val accountState = accObj?.let { ao ->
                val balance = readNonNegativeDouble(ao, "balance", "wallet_balance")
                val equity = readNonNegativeDouble(ao, "equity") ?: balance
                if (balance == null && equity == null) {
                    null
                } else {
                    val safeBal = balance ?: equity ?: 0.0
                    val safeEq = equity ?: safeBal
                    val usedMargin = readNonNegativeDouble(ao, "used_margin", "margin") ?: 0.0
                    val freeMargin = readNonNegativeDouble(ao, "free_margin", "freeMargin")
                        ?: (safeEq - usedMargin).coerceAtLeast(0.0)
                    val leverage = ao.optInt("leverage", 100).coerceIn(1, 2000)
                    val currency = ao.optString("currency", "USD").trim().ifBlank { "USD" }
                    val tradingAllowed = ao.optBoolean(
                        "trading_allowed",
                        ao.optBoolean("trade_allowed", true)
                    )
                    ExnessAccountState(
                        accountId = ao.optString("account_id", ao.optString("id", activeAccountId)).trim(),
                        currency = currency,
                        balance = safeBal,
                        equity = safeEq,
                        usedMargin = usedMargin,
                        freeMargin = freeMargin,
                        leverage = leverage,
                        tradingAllowed = tradingAllowed
                    )
                }
            }

            // First map linked SL/TP orders by position_id
            val sltpByPosId = HashMap<String, LinkedSltp>()
            val sltpOrderIds = HashMap<String, String>()
            val ordersArr = data.optJSONArray("orders")
            if (ordersArr != null) {
                for (i in 0 until ordersArr.length()) {
                    val o = ordersArr.optJSONObject(i) ?: continue
                    val orderType = o.optString("order_type", o.optString("type", "")).trim().lowercase(Locale.US)
                    val state = o.optString("state", o.optString("status", "active")).trim().lowercase(Locale.US)
                    if (state.isNotEmpty() && state != "active" && state != "open" && state != "pending") continue
                    if (orderType != "sltp" && orderType != "sl_tp") continue
                    val posId = o.optString("position_id", o.optString("positionId", "")).trim()
                    if (posId.isEmpty()) continue
                    val orderId = o.optString("order_id", o.optString("id", "")).trim()
                    val sl = readPositiveDouble(o, "stop_loss_price", "stop_loss") ?: 0.0
                    val tp = readPositiveDouble(o, "take_profit_price", "take_profit") ?: 0.0
                    sltpByPosId[posId] = LinkedSltp(orderId = orderId, sl = sl, tp = tp)
                    if (orderId.isNotEmpty()) {
                        sltpOrderIds[posId] = orderId
                    }
                }
            }

            val positionsOut = ArrayList<PositionItem>()
            val posArr = data.optJSONArray("positions")
            if (posArr != null) {
                val accountLev = accountState?.leverage ?: 100
                for (i in 0 until posArr.length()) {
                    val p = posArr.optJSONObject(i) ?: continue
                    val rawState = p.optString("state", "").trim().lowercase(Locale.US)
                    if (rawState.isNotEmpty() && rawState != "open") continue

                    val rawInst = p.optString("instrument", p.optString("symbol", "")).trim()
                    val canonical = fromExnessInstrument(rawInst)
                    val volume = readPositiveDouble(p, "volume", "amount") ?: 0.0
                    val openPrice = readPositiveDouble(p, "open_price", "entry_price")
                        ?: readPositiveDouble(p, "price_open", "price")
                        ?: 0.0
                    if (canonical.isBlank() || volume <= 0.0 || openPrice <= 0.0) continue

                    val posId = p.optString("position_id", p.optString("id", "$i")).trim().ifBlank { "$i" }
                    val dirRaw = p.optString("direction", p.optString("side", "buy")).trim().lowercase(Locale.US)
                    val side = if (dirRaw == "sell" || dirRaw == "short") TradeSide.SHORT else TradeSide.LONG

                    val markPrice = readPositiveDouble(p, "current_price", "mark_price")
                        ?: cachedPrices[canonical]?.takeIf { it.isFinite() && it > 0.0 }
                        ?: openPrice

                    val linked = sltpByPosId[posId]
                    val sl = readPositiveDouble(p, "stop_loss_price", "stop_loss")
                        ?: readPositiveDouble(p, "sl")
                        ?: linked?.sl
                        ?: 0.0
                    val tp = readPositiveDouble(p, "take_profit_price", "take_profit")
                        ?: readPositiveDouble(p, "tp")
                        ?: linked?.tp
                        ?: 0.0
                    val sltpId = linked?.orderId.orEmpty()

                    val econ = analysisEngine.resolveUnitEconomics(
                        symbol = canonical,
                        refPrice = markPrice,
                        platform = TradingPlatform.EXNESS,
                        usdJpyRate = mt5Reference.usdJpyRate
                    )
                    val lev = p.optInt("leverage", accountLev).coerceIn(1, 500)
                    val notional = volume * econ.marginPerUnit
                    val marginUsed = readPositiveDouble(p, "margin", "used_margin") ?: (notional / lev)

                    val openTsMs = ExnessWebSocketManager.parseTimestampMs(
                        p.opt("open_time") ?: p.opt("created_at") ?: p.opt("time")
                    ) ?: nowMs
                    val entryTimeStr = analysisEngine.formatVietnamTime(openTsMs, "dd/MM HH:mm:ss")
                        .ifBlank { SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date(openTsMs)) }

                    positionsOut.add(
                        PositionItem(
                            id = "exness_$posId",
                            symbol = canonical,
                            side = side,
                            marketMode = MarketMode.FUTURES,
                            leverage = lev,
                            amount = volume,
                            entryPrice = openPrice,
                            markPrice = markPrice,
                            liqPrice = 0.0,
                            stopLoss = sl,
                            initialStopLoss = sl,
                            tp1Price = 0.0,
                            takeProfit = tp,
                            tp3Price = 0.0,
                            marginUsed = marginUsed,
                            notionalValue = notional,
                            contractSize = econ.contractSize,
                            valuePerPoint = econ.valuePerPoint,
                            quoteCurrency = accountState?.currency?.ifBlank { "USD" } ?: "USD",
                            isLotUnit = true,
                            entryOrderId = posId,
                            entryTime = entryTimeStr,
                            entryTimestampMs = openTsMs,
                            syncedFromExchange = true,
                            exchangeStopOrderId = sltpId
                        )
                    )
                }
            }

            ExnessSnapshotResult(
                accountState = accountState,
                positions = positionsOut,
                sltpOrderIdsByPositionId = sltpOrderIds
            )
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing Exness snapshot JSON", throwable = t)
            ExnessSnapshotResult(null, emptyList())
        }
    }

    override fun configureCredentials(creds: PlatformCredentials) {
        val clean = CredentialSanitizer.sanitize(creds)
        val cleanAccId = clean.exnessAccountId.trim()
        val cleanKey = clean.apiKey.trim()
        val cleanSecret = clean.apiSecret.trim()
        val cleanBase = normalizeBaseUrl(clean.exnessBaseUrl)
        val cleanWs = clean.exnessWsBaseUrl.trim()
        val cleanSuffix = sanitizeSuffix(clean.exnessSymbolSuffix)

        val changed = cleanAccId != activeAccountId ||
            cleanKey != activeApiKey ||
            cleanSecret != activeApiSecret ||
            cleanBase != activeBaseUrl ||
            cleanWs != activeWsBaseUrl

        activeAccountId = cleanAccId
        activeApiKey = cleanKey
        activeApiSecret = cleanSecret
        activeBaseUrl = cleanBase
        activeWsBaseUrl = cleanWs
        activeSymbolSuffix = cleanSuffix

        if (changed) {
            resolvedAccessPoint = ""
            resolvedWsBaseUrl = if (cleanWs.isNotEmpty()) ExnessWebSocketManager.toWsOrigin(cleanWs) else ""
            exnessApiConnected = false
            exnessWsConnected = false
            cachedExnessQuotes.clear()
            positionIdBySymbolSide.clear()
            sltpOrderIdByPositionId.clear()
        }
    }

    fun getActiveWsConnectionInfo(): ExnessWsConnectionInfo? {
        val accId = activeAccountId
        val key = activeApiKey
        val secret = activeApiSecret
        if (accId.isBlank() || !ACCOUNT_ID_REGEX.matches(accId)) return null
        if (ExnessApiSigner.detectAuthMode(key, secret) == null) return null
        val wsUrl = when {
            activeWsBaseUrl.isNotBlank() -> ExnessWebSocketManager.toWsOrigin(activeWsBaseUrl)
            resolvedWsBaseUrl.isNotBlank() -> resolvedWsBaseUrl
            resolvedAccessPoint.isNotBlank() -> deriveWsBaseUrl(resolvedAccessPoint)
            else -> deriveWsBaseUrl(activeBaseUrl)
        }
        return ExnessWsConnectionInfo(
            wsBaseUrl = wsUrl,
            accountId = accId,
            apiKey = key,
            apiSecret = secret,
            clockOffsetMsProvider = { clockOffsetMs.get() }
        )
    }

    fun updateLiveQuoteFromWs(symbol: String, bid: Double, ask: Double, timestampMs: Long) {
        if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask <= 0.0) return
        val canonical = fromExnessInstrument(symbol)
        if (canonical.isBlank()) return
        val nowMs = System.currentTimeMillis()
        val safeTs = if (timestampMs > 0L) timestampMs else nowMs
        val mid = (bid + ask) * 0.5
        if (!mid.isFinite() || mid <= 0.0) return

        exnessWsConnected = true
        exnessApiConnected = true
        cachedPrices[canonical] = mid
        cachedExnessQuotes[canonical] = ExnessQuoteSnapshot(
            symbol = canonical,
            bid = bid,
            ask = ask,
            spread = max(0.0, ask - bid),
            timestampMs = safeTs,
            isLiveExness = true
        )
    }

    fun setExnessWsConnected(connected: Boolean) {
        exnessWsConnected = connected
        if (connected && hasActiveApiCredentials()) {
            exnessApiConnected = true
        }
    }

    override fun isExnessLiveFeedActive(): Boolean =
        exnessWsConnected || (exnessApiConnected && hasActiveApiCredentials())

    fun resolveLiveFeedBadge(symbol: String = ""): String = when {
        exnessWsConnected && hasActiveApiCredentials() -> "EXNESS DIRECT WS"
        exnessApiConnected && hasActiveApiCredentials() -> "EXNESS API LIVE"
        else -> mt5Reference.resolveLiveFeedBadge(symbol)
    }

    override fun getExnessQuoteSnapshot(symbol: String): ExnessQuoteSnapshot? {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.EXNESS)
        val live = cachedExnessQuotes[canonical]
        if (live != null) {
            return if (isExnessLiveFeedActive()) live else live.copy(isLiveExness = false)
        }
        return mt5Reference.getExnessQuoteSnapshot(canonical)?.copy(isLiveExness = false)
    }

    override fun isLiveAccountConnected(creds: PlatformCredentials): Boolean =
        hasCredentialsForApi(creds)

    override suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val clean = CredentialSanitizer.sanitize(creds)
        val accId = clean.exnessAccountId.trim()
        val key = clean.apiKey.trim()
        val secret = clean.apiSecret.trim()
        val baseUrl = normalizeBaseUrl(clean.exnessBaseUrl)

        val isCompletelyBlank = accId.isEmpty() && key.isEmpty() && secret.isEmpty()
        if (isCompletelyBlank) {
            if (env.isTestnet) {
                exnessApiConnected = false
                exnessWsConnected = false
                return@withContext AppResult.Success(
                    "Exness Demo Engine (\$10,000 USD) đã sẵn sàng với dữ liệu Vàng (XAU/USD) & Forex trực tuyến (Swissquote Spot BBO + Binance WS)!" to 10000.0
                )
            }
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    errorCode = "EXNESS_MISSING_CREDS",
                    technicalMessage = "Exness LIVE requires Account ID and Ed25519 API Key + Secret (or Bearer token)",
                    userMessage = "Vui lòng nhập Exness Account ID và API Key + Ed25519 Private Key (hoặc Bearer Token) từ Exness Personal Area -> Quản lý API. Bạn cũng có thể dùng ngay Exness Demo (\$10,000 USD).",
                    autoFallbackToDemo = true
                )
            )
        }

        val validationError = validateExnessCredentials(clean)
        if (validationError != null) {
            return@withContext AppResult.Failure(validationError)
        }

        // Step 1: Discover trading access-point (gracefully falls back to baseUrl on 404/unavailable)
        val apInfo = discoverAccessPoint(accId, baseUrl, key, secret, clean.exnessWsBaseUrl)
        val tradingBaseUrl = apInfo.restBaseUrl

        // Step 2: Optional account configuration metadata
        val encAccId = URLEncoder.encode(accId, "UTF-8")
        var configCurrency = "USD"
        var configLeverage = 100
        var configTradingAllowed = true
        when (val accOutcome = executeSignedRequest(
            baseUrl = tradingBaseUrl,
            pathWithQuery = "/v1/configuration/accounts/$encAccId/account",
            method = "GET",
            body = "",
            apiKey = key,
            apiSecret = secret
        )) {
            is AppResult.Success -> {
                val resp = accOutcome.data
                if (resp.code == 401 || resp.code == 403) {
                    exnessApiConnected = false
                    return@withContext AppResult.Failure(mapExnessHttpError(resp.code, resp.body, !env.isTestnet))
                }
                if (resp.isSuccessful && resp.body.trim().startsWith("{")) {
                    try {
                        val root = JSONObject(resp.body.trim())
                        val ao = root.optJSONObject("data") ?: root
                        configCurrency = ao.optString("currency", "USD").trim().ifBlank { "USD" }
                        configLeverage = ao.optInt("leverage", 100).coerceIn(1, 2000)
                        configTradingAllowed = ao.optBoolean(
                            "trading_allowed",
                            ao.optBoolean("trade_allowed", true)
                        )
                    } catch (t: Throwable) {
                        logger.d(FEATURE, LAYER, "Optional account config JSON parse warning", context = mapOf("err" to t.message))
                    }
                }
            }
            is AppResult.Failure -> {
                exnessApiConnected = false
                return@withContext accOutcome
            }
        }

        // Step 3: Live trading snapshot (real balance, equity, margin & open positions)
        val snapOutcome = executeSignedRequest(
            baseUrl = tradingBaseUrl,
            pathWithQuery = "/v1/trading/accounts/$encAccId/snapshot",
            method = "GET",
            body = "",
            apiKey = key,
            apiSecret = secret
        )
        when (snapOutcome) {
            is AppResult.Failure -> {
                exnessApiConnected = false
                return@withContext snapOutcome
            }
            is AppResult.Success -> {
                val resp = snapOutcome.data
                if (!resp.isSuccessful) {
                    exnessApiConnected = false
                    return@withContext AppResult.Failure(mapExnessHttpError(resp.code, resp.body, !env.isTestnet))
                }
                val parsed = parseExnessSnapshotResponse(resp.body)
                val state = parsed.accountState ?: ExnessAccountState(
                    accountId = accId,
                    currency = configCurrency,
                    balance = 0.0,
                    equity = 0.0,
                    leverage = configLeverage,
                    tradingAllowed = configTradingAllowed
                )
                val currency = state.currency.ifBlank { configCurrency }
                val leverage = if (state.leverage > 0) state.leverage else configLeverage
                val tradingAllowed = state.tradingAllowed && configTradingAllowed

                // Record verified live Exness API state
                activeAccountId = accId
                activeApiKey = key
                activeApiSecret = secret
                activeBaseUrl = baseUrl
                activeWsBaseUrl = clean.exnessWsBaseUrl.trim()
                activeSymbolSuffix = sanitizeSuffix(clean.exnessSymbolSuffix)
                resolvedAccessPoint = tradingBaseUrl
                resolvedWsBaseUrl = apInfo.wsBaseUrl
                exnessApiConnected = true
                cachePositionAndSltpIds(parsed)

                // Best-effort probe of account's instrument list & precision metadata
                probeAccountInstrumentsBestEffort(tradingBaseUrl, accId, key, secret)

                val statusBadge = if (tradingAllowed) "Sẵn sàng đặt lệnh" else "Chỉ đọc (Read-Only)"
                val authLabel = when (ExnessApiSigner.detectAuthMode(key, secret)) {
                    ExnessAuthMode.SIGNED_ED25519 -> "Ed25519"
                    ExnessAuthMode.BEARER_TOKEN -> "Bearer"
                    null -> "API"
                }
                val msg = "Kết nối Exness Direct API ($authLabel • #$accId) thành công | " +
                    "Equity: ${PriceFormatter.formatUsdt(state.equity)} $currency • " +
                    "Đòn bẩy 1:$leverage • $statusBadge"
                AppResult.Success(msg to state.balance)
            }
        }
    }

    override suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): AppResult<List<Candle>> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.EXNESS)
        if (rawTrimmed.isEmpty() || !mt5Reference.isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }
        val targetLimit = limit.coerceIn(40, 300)

        // PRIORITY 1: Direct Exness Public Trader API historical candles when credentials are active
        if (hasActiveApiCredentials()) {
            val apiCandles = fetchExnessApiCandles(canonical, timeframe, targetLimit)
            if (apiCandles.size >= 20) {
                exnessApiConnected = true
                val liveMid = cachedExnessQuotes[canonical]
                    ?.takeIf { it.isLiveExness && it.bid > 0.0 && it.ask > 0.0 }
                    ?.let { (it.bid + it.ask) * 0.5 }
                val patched = patchCandlesWithLivePrice(apiCandles, liveMid, timeframe)
                updatePriceCacheFromCandles(canonical, patched)
                return@withContext AppResult.Success(patched)
            }
        }

        // PRIORITY 2: Clean delegation to Swissquote Spot BBO / PAXG / Yahoo / Binance Crypto backbone
        val delegated = mt5Reference.fetchCandles(canonical, timeframe, targetLimit, marketMode)
        if (delegated is AppResult.Success) {
            val liveMid = cachedExnessQuotes[canonical]
                ?.takeIf { it.isLiveExness && it.bid > 0.0 && it.ask > 0.0 }
                ?.let { (it.bid + it.ask) * 0.5 }
            val patched = patchCandlesWithLivePrice(delegated.data, liveMid, timeframe)
            updatePriceCacheFromCandles(canonical, patched)
            return@withContext AppResult.Success(patched)
        }
        delegated
    }

    override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
        withContext(dispatchers.io) {
            val rawTrimmed = symbol.trim()
            val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.EXNESS)
            if (rawTrimmed.isEmpty() || !mt5Reference.isKnownMt5Symbol(rawTrimmed)) {
                return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
            }

            val nowMs = System.currentTimeMillis()
            val wsQuote = cachedExnessQuotes[canonical]
            if (wsQuote != null &&
                wsQuote.isLiveExness &&
                wsQuote.bid > 0.0 &&
                wsQuote.ask > 0.0 &&
                (nowMs - wsQuote.timestampMs) <= LIVE_WS_QUOTE_TTL_MS
            ) {
                val mid = (wsQuote.bid + wsQuote.ask) * 0.5
                if (mid.isFinite() && mid > 0.0) {
                    cachedPrices[canonical] = mid
                    return@withContext AppResult.Success(mid)
                }
            }

            val delegated = mt5Reference.fetchCurrentPrice(canonical, marketMode)
            if (delegated is AppResult.Success && delegated.data.isFinite() && delegated.data > 0.0) {
                cachedPrices[canonical] = delegated.data
            }
            delegated
        }

    override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
        withContext(dispatchers.io) {
            val baseResult = mt5Reference.fetchAllTickers(marketMode)
            if (baseResult !is AppResult.Success) return@withContext baseResult
            val nowMs = System.currentTimeMillis()
            val patched = baseResult.data.map { row ->
                val wsQuote = cachedExnessQuotes[row.symbol]
                if (wsQuote != null &&
                    wsQuote.isLiveExness &&
                    wsQuote.bid > 0.0 &&
                    wsQuote.ask > 0.0 &&
                    (nowMs - wsQuote.timestampMs) <= LIVE_WS_QUOTE_TTL_MS
                ) {
                    val mid = (wsQuote.bid + wsQuote.ask) * 0.5
                    row.copy(
                        price = mid,
                        change24h = cachedChanges[row.symbol] ?: row.change24h,
                        high24h = max(cachedHighs[row.symbol] ?: row.high24h, mid),
                        low24h = min(cachedLows[row.symbol] ?: row.low24h, mid)
                    )
                } else {
                    row
                }
            }
            AppResult.Success(patched)
        }

    override fun getMarketLimits(
        symbol: String,
        refPrice: Double,
        marketMode: MarketMode
    ): MarketLimits = mt5Reference.getMarketLimits(symbol, refPrice, marketMode)

    override fun getAvailableSymbols(): List<String> = mt5Reference.getAvailableSymbols()

    override suspend fun fetchWalletAssets(
        env: AccountEnv,
        creds: PlatformCredentials,
        fallbackBalance: Double
    ): AppResult<Pair<Double, List<WalletAsset>>> = withContext(dispatchers.io) {
        val clean = CredentialSanitizer.sanitize(creds)
        if (hasCredentialsForApi(clean)) {
            when (val snapRes = fetchLiveSnapshot(clean)) {
                is AppResult.Success -> {
                    val state = snapRes.data.accountState
                    if (state != null) {
                        val bal = state.balance.coerceAtLeast(0.0)
                        val free = state.freeMargin.coerceAtLeast(0.0)
                        val locked = state.usedMargin.coerceAtLeast(0.0)
                        val eq = state.equity.coerceAtLeast(0.0)
                        return@withContext AppResult.Success(
                            bal to listOf(
                                WalletAsset(
                                    asset = state.currency.ifBlank { "USD" },
                                    free = free,
                                    locked = locked,
                                    usdValue = eq,
                                    tradeSymbol = "",
                                    category = WalletCategory.FUTURES,
                                    detailNote = "Exness #${clean.exnessAccountId}"
                                )
                            )
                        )
                    }
                }
                is AppResult.Failure -> {
                    logger.w(FEATURE, LAYER, "Exness snapshot wallet sync failed: ${snapRes.error.userMessage}")
                }
            }
        }
        val safeBal = fallbackBalance.coerceAtLeast(0.0)
        AppResult.Success(
            safeBal to listOf(
                WalletAsset(
                    asset = "USD",
                    free = safeBal,
                    locked = 0.0,
                    usdValue = safeBal,
                    tradeSymbol = "",
                    category = WalletCategory.FUTURES
                )
            )
        )
    }

    override suspend fun fetchOpenPositions(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<List<PositionItem>> = withContext(dispatchers.io) {
        val clean = CredentialSanitizer.sanitize(creds)
        if (!hasCredentialsForApi(clean)) {
            return@withContext AppResult.Success(emptyList())
        }
        when (val snapRes = fetchLiveSnapshot(clean)) {
            is AppResult.Success -> AppResult.Success(snapRes.data.positions)
            is AppResult.Failure -> snapRes
        }
    }

    override suspend fun executeOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        amount: Double,
        marketMode: MarketMode,
        leverage: Int,
        livePrice: Double,
        isClose: Boolean
    ): AppResult<String> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.EXNESS)
        if (rawTrimmed.isEmpty() || !mt5Reference.isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }

        val clean = CredentialSanitizer.sanitize(creds)
        if (!hasCredentialsForApi(clean)) {
            if (env.isTestnet) {
                val verb = if (isClose) "Đóng" else "Mở"
                return@withContext AppResult.Success(
                    "Exness Demo Engine $verb ${side.id} ${PriceFormatter.formatAmount(amount, true)} Lot $canonical @ ${PriceFormatter.formatSmartPrice(livePrice)}"
                )
            }
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    errorCode = "EXNESS_MISSING_CREDS",
                    technicalMessage = "Exness LIVE order rejected: missing Exness API credentials",
                    userMessage = "Exness LIVE yêu cầu cấu hình Account ID + Ed25519 Private Key (hoặc Bearer Token) hợp lệ. Chuyển về Exness Demo (\$10,000 USD).",
                    autoFallbackToDemo = true
                )
            )
        }

        val accId = clean.exnessAccountId.trim()
        val key = clean.apiKey.trim()
        val secret = clean.apiSecret.trim()
        val baseUrl = normalizeBaseUrl(clean.exnessBaseUrl)
        val ap = discoverAccessPoint(accId, baseUrl, key, secret, clean.exnessWsBaseUrl)
        val encAccId = URLEncoder.encode(accId, "UTF-8")
        val idempotencyKey = UUID.randomUUID().toString()

        if (isClose) {
            val posId = resolveOpenPositionId(clean, canonical, side)
                ?: return@withContext AppResult.Failure(
                    AppError.BotExecutionError(
                        errorCode = "EXNESS_POSITION_NOT_FOUND",
                        technicalMessage = "No open Exness position found for $canonical ${side.id}",
                        userMessage = "Không tìm thấy vị thế đang mở trên Exness cho $canonical (${side.id})."
                    )
                )
            val encPosId = URLEncoder.encode(posId, "UTF-8")
            return@withContext when (
                val outcome = executeSignedRequest(
                    baseUrl = ap.restBaseUrl,
                    pathWithQuery = "/v1/trading/accounts/$encAccId/positions/$encPosId",
                    method = "DELETE",
                    body = "",
                    apiKey = key,
                    apiSecret = secret,
                    idempotencyKey = idempotencyKey
                )
            ) {
                is AppResult.Failure -> outcome
                is AppResult.Success -> {
                    val resp = outcome.data
                    if (resp.isSuccessful) {
                        exnessApiConnected = true
                        positionIdBySymbolSide.remove(canonical to side)
                        sltpOrderIdByPositionId.remove(posId)
                        AppResult.Success("Exness API đã đóng vị thế #$posId ($canonical)")
                    } else {
                        AppResult.Failure(mapExnessOrderError(resp.code, resp.body, "đóng lệnh $canonical"))
                    }
                }
            }
        }

        // Open new market position
        return@withContext openPositionWithSlTp(
            creds = clean,
            symbol = canonical,
            side = side,
            volume = amount,
            stopLoss = 0.0,
            takeProfit = 0.0
        )
    }

    /**
     * Opens an Exness market position via `POST /v1/trading/accounts/{id}/positions` with optional
     * `point_digits`-formatted `stop_loss_price` and `take_profit_price` plus UUID `EXN-IDEMPOTENCY-KEY`.
     */
    suspend fun openPositionWithSlTp(
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        volume: Double,
        stopLoss: Double = 0.0,
        takeProfit: Double = 0.0
    ): AppResult<String> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.EXNESS)
        if (rawTrimmed.isEmpty() || !mt5Reference.isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }
        val clean = CredentialSanitizer.sanitize(creds)
        if (!hasCredentialsForApi(clean)) {
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    errorCode = "EXNESS_MISSING_CREDS",
                    technicalMessage = "Missing Exness API credentials for openPositionWithSlTp",
                    userMessage = "Thiếu thông tin Exness API để mở vị thế trực tiếp."
                )
            )
        }
        val accId = clean.exnessAccountId.trim()
        val key = clean.apiKey.trim()
        val secret = clean.apiSecret.trim()
        val baseUrl = normalizeBaseUrl(clean.exnessBaseUrl)
        val ap = discoverAccessPoint(accId, baseUrl, key, secret, clean.exnessWsBaseUrl)
        val encAccId = URLEncoder.encode(accId, "UTF-8")
        val candidates = buildInstrumentCandidates(accId, canonical, clean.exnessSymbolSuffix)
        val exnessSide = if (side == TradeSide.LONG) "buy" else "sell"
        val volumeStr = formatDecimal(volume.coerceAtLeast(0.01), 2)
        val hasSl = stopLoss.isFinite() && stopLoss > 0.0
        val hasTp = takeProfit.isFinite() && takeProfit > 0.0

        var lastFailure: AppResult.Failure? = null
        for ((idx, inst) in candidates.withIndex()) {
            val pointDigits = if (hasSl || hasTp) {
                resolvePointDigits(ap.restBaseUrl, accId, inst, canonical, key, secret)
            } else {
                defaultPointDigitsFor(canonical)
            }
            val payload = JSONObject().apply {
                put("instrument", inst)
                put("side", exnessSide)
                put("volume", volumeStr)
                if (hasSl) put("stop_loss_price", formatDecimal(stopLoss, pointDigits))
                if (hasTp) put("take_profit_price", formatDecimal(takeProfit, pointDigits))
                put("comment", "ApexQuant")
            }.toString()
            val reqIdemp = UUID.randomUUID().toString()
            when (
                val outcome = executeSignedRequest(
                    baseUrl = ap.restBaseUrl,
                    pathWithQuery = "/v1/trading/accounts/$encAccId/positions",
                    method = "POST",
                    body = payload,
                    apiKey = key,
                    apiSecret = secret,
                    idempotencyKey = reqIdemp
                )
            ) {
                is AppResult.Failure -> return@withContext outcome
                is AppResult.Success -> {
                    val resp = outcome.data
                    if (resp.isSuccessful) {
                        exnessApiConnected = true
                        val createdPosId = extractIdFromResponse(resp.body, "position_id", "id")
                        if (createdPosId.isNotBlank()) {
                            positionIdBySymbolSide[canonical to side] = createdPosId
                        }
                        val idLabel = if (createdPosId.isNotBlank()) " (#$createdPosId)" else ""
                        return@withContext AppResult.Success(
                            "Exness API khớp ${side.id} $volumeStr Lot $inst$idLabel"
                        )
                    }
                    val retryAnotherInstrument = (resp.code == 404 || resp.body.contains("INSTRUMENT", ignoreCase = true)) &&
                        idx < candidates.lastIndex
                    if (retryAnotherInstrument) {
                        lastFailure = AppResult.Failure(mapExnessOrderError(resp.code, resp.body, "mở lệnh $canonical"))
                        continue
                    }
                    return@withContext AppResult.Failure(mapExnessOrderError(resp.code, resp.body, "mở lệnh $canonical"))
                }
            }
        }
        lastFailure ?: AppResult.Failure(
            AppError.BotExecutionError(
                errorCode = "EXNESS_ORDER_FAILED",
                technicalMessage = "Failed opening Exness position for $canonical",
                userMessage = "Không thể mở vị thế trên Exness cho $canonical."
            )
        )
    }

    override suspend fun syncPositionSlTpOnBridge(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        stopLoss: Double,
        takeProfit: Double
    ): AppResult<Unit> = withContext(dispatchers.io) {
        val clean = CredentialSanitizer.sanitize(creds)
        if (!hasCredentialsForApi(clean)) return@withContext AppResult.Success(Unit)

        val hasSl = stopLoss.isFinite() && stopLoss > 0.0
        val hasTp = takeProfit.isFinite() && takeProfit > 0.0
        if (!hasSl && !hasTp) return@withContext AppResult.Success(Unit)

        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.EXNESS)
        val posId = resolveOpenPositionId(clean, canonical, side)
            ?: return@withContext AppResult.Success(Unit)

        val accId = clean.exnessAccountId.trim()
        val key = clean.apiKey.trim()
        val secret = clean.apiSecret.trim()
        val baseUrl = normalizeBaseUrl(clean.exnessBaseUrl)
        val ap = discoverAccessPoint(accId, baseUrl, key, secret, clean.exnessWsBaseUrl)
        val encAccId = URLEncoder.encode(accId, "UTF-8")

        val inst = buildInstrumentCandidates(accId, canonical, clean.exnessSymbolSuffix).first()
        val pointDigits = resolvePointDigits(ap.restBaseUrl, accId, inst, canonical, key, secret)
        val existingSltpId = sltpOrderIdByPositionId[posId].orEmpty()
        val idempotencyKey = UUID.randomUUID().toString()

        if (existingSltpId.isNotBlank()) {
            val payload = JSONObject().apply {
                if (hasSl) put("stop_loss_price", formatDecimal(stopLoss, pointDigits))
                if (hasTp) put("take_profit_price", formatDecimal(takeProfit, pointDigits))
            }.toString()
            val encOrderId = URLEncoder.encode(existingSltpId, "UTF-8")
            when (
                val outcome = executeSignedRequest(
                    baseUrl = ap.restBaseUrl,
                    pathWithQuery = "/v1/trading/accounts/$encAccId/orders/$encOrderId",
                    method = "PATCH",
                    body = payload,
                    apiKey = key,
                    apiSecret = secret,
                    idempotencyKey = idempotencyKey
                )
            ) {
                is AppResult.Success -> {
                    if (outcome.data.isSuccessful) {
                        exnessApiConnected = true
                        return@withContext AppResult.Success(Unit)
                    }
                    // If existing SLTP order was already filled/cancelled (404), fall through to POST a fresh SLTP order
                    if (outcome.data.code != 404) {
                        return@withContext AppResult.Failure(
                            mapExnessOrderError(outcome.data.code, outcome.data.body, "cập nhật SL/TP $canonical")
                        )
                    }
                    sltpOrderIdByPositionId.remove(posId)
                }
                is AppResult.Failure -> return@withContext outcome
            }
        }

        val createPayload = JSONObject().apply {
            put("type", "sltp")
            put("position_id", posId)
            if (hasSl) put("stop_loss_price", formatDecimal(stopLoss, pointDigits))
            if (hasTp) put("take_profit_price", formatDecimal(takeProfit, pointDigits))
        }.toString()

        when (
            val createOutcome = executeSignedRequest(
                baseUrl = ap.restBaseUrl,
                pathWithQuery = "/v1/trading/accounts/$encAccId/orders",
                method = "POST",
                body = createPayload,
                apiKey = key,
                apiSecret = secret,
                idempotencyKey = UUID.randomUUID().toString()
            )
        ) {
            is AppResult.Failure -> createOutcome
            is AppResult.Success -> {
                if (createOutcome.data.isSuccessful) {
                    exnessApiConnected = true
                    val newSltpId = extractIdFromResponse(createOutcome.data.body, "order_id", "id")
                    if (newSltpId.isNotBlank()) {
                        sltpOrderIdByPositionId[posId] = newSltpId
                    }
                    AppResult.Success(Unit)
                } else {
                    AppResult.Failure(
                        mapExnessOrderError(createOutcome.data.code, createOutcome.data.body, "đặt SL/TP $canonical")
                    )
                }
            }
        }
    }

    override fun getDiagnostics(
        creds: PlatformCredentials,
        demoBalanceUsd: Double
    ): Mt5Diagnostics {
        val clean = CredentialSanitizer.sanitize(creds)
        val hasCreds = hasCredentialsForApi(clean)
        val live = exnessApiConnected && hasCreds
        val wsLive = exnessWsConnected && hasCreds
        val feedLabel = when {
            wsLive -> "Exness Direct Trading API + WebSocket"
            live -> "Exness Direct Trading API (REST)"
            else -> "Swissquote Spot BBO + Binance WS (Exness Demo)"
        }
        return Mt5Diagnostics(
            demoEngineAvailable = true,
            demoBalanceUsd = demoBalanceUsd,
            bridgeConnected = live,
            bridgeWsConnected = wsLive,
            bridgeUrl = normalizeBaseUrl(clean.exnessBaseUrl),
            liveFeedSource = feedLabel,
            errorCode = if (live) 0 else -10003,
            diagnosisVi = when {
                wsLive -> "Đang kết nối trực tiếp Exness Public Trader API + WebSocket (Account #${clean.exnessAccountId}) — không cần máy tính Windows."
                live -> "Đã kết nối Exness Public Trader API (Account #${clean.exnessAccountId}) — sẵn sàng đồng bộ số dư, vị thế và khớp lệnh trực tiếp."
                else -> "Exness Demo Engine (\$10,000 USD) đã sẵn sàng. Nhập Exness Account ID + Ed25519 Private Key (hoặc Bearer Token) từ Exness Personal Area -> Quản lý API để giao dịch trực tiếp không cần PC."
            },
            exnessLiveFeedActive = live,
            exnessSymbolSuffix = sanitizeSuffix(clean.exnessSymbolSuffix)
        )
    }

    private fun hasActiveApiCredentials(): Boolean =
        activeAccountId.isNotBlank() &&
            ACCOUNT_ID_REGEX.matches(activeAccountId) &&
            ExnessApiSigner.detectAuthMode(activeApiKey, activeApiSecret) != null

    private fun hasCredentialsForApi(creds: PlatformCredentials): Boolean {
        val accId = creds.exnessAccountId.trim()
        if (accId.isEmpty() || !ACCOUNT_ID_REGEX.matches(accId)) return false
        return ExnessApiSigner.detectAuthMode(creds.apiKey, creds.apiSecret) != null
    }

    private fun validateExnessCredentials(creds: PlatformCredentials): AppError.ValidationError? {
        val accId = creds.exnessAccountId.trim()
        if (accId.isEmpty()) {
            return AppError.ValidationError(
                errorCode = "EXNESS_MISSING_ACCOUNT_ID",
                technicalMessage = "Exness Account ID is required",
                userMessage = "Vui lòng nhập Exness Account ID (mã số tài khoản giao dịch Exness, 4-20 ký tự)."
            )
        }
        if (!ACCOUNT_ID_REGEX.matches(accId)) {
            return AppError.ValidationError(
                errorCode = "EXNESS_INVALID_ACCOUNT_ID",
                technicalMessage = "Invalid Exness Account ID format",
                userMessage = "Exness Account ID không hợp lệ (chỉ gồm chữ, số, '-' hoặc '_', độ dài 4-32 ký tự)."
            )
        }
        val key = creds.apiKey.trim()
        val secret = creds.apiSecret.trim()
        if (secret.isEmpty()) {
            return AppError.ValidationError(
                errorCode = "EXNESS_MISSING_SECRET",
                technicalMessage = "Exness Private Key or Bearer token is missing",
                userMessage = "Vui lòng dán Ed25519 Private/Secret Key (PEM/Hex/Base64) hoặc Bearer Token từ Exness Personal Area -> Quản lý API."
            )
        }
        if (key.isNotEmpty() && !secret.startsWith("Bearer ", ignoreCase = true)) {
            val seed = ExnessApiSigner.parsePrivateKeySeed(secret)
            if (seed == null) {
                return AppError.ValidationError(
                    errorCode = "EXNESS_INVALID_PRIVATE_KEY",
                    technicalMessage = "Invalid Ed25519 private key encoding for Exness API",
                    userMessage = "Khóa bí mật (Private Key) Exness không đúng chuẩn Ed25519! Hãy dán nguyên khối PEM (-----BEGIN PRIVATE KEY----- ...), chuỗi 64 ký tự Hex hoặc Base64/Base64URL từ Exness Personal Area -> Quản lý API, HOẶC để trống API Key để dùng Bearer Token."
                )
            }
            seed.fill(0)
        }
        val testHeaders = ExnessApiSigner.buildAuthHeaders(
            apiKey = key,
            apiSecret = secret,
            method = "GET",
            pathWithQuery = "/v1/trading/accounts/$accId/snapshot",
            nowMs = System.currentTimeMillis(),
            clockOffsetMs = clockOffsetMs.get()
        )
        if (testHeaders == null) {
            return AppError.ValidationError(
                errorCode = "EXNESS_INVALID_PRIVATE_KEY",
                technicalMessage = "Unable to build Exness authentication headers from supplied credentials",
                userMessage = "Thông tin xác thực Exness không hợp lệ. Vui lòng kiểm tra lại API Key + Ed25519 Private Key hoặc Bearer Token từ Exness Personal Area -> Quản lý API."
            )
        }
        return null
    }

    private fun discoverAccessPoint(
        accountId: String,
        baseUrl: String,
        apiKey: String,
        apiSecret: String,
        explicitWsUrl: String = ""
    ): ExnessAccessPointInfo {
        val cacheKey = "$accountId|$baseUrl"
        accessPointCache[cacheKey]?.let { cached ->
            return if (explicitWsUrl.isNotBlank()) {
                cached.copy(wsBaseUrl = ExnessWebSocketManager.toWsOrigin(explicitWsUrl))
            } else {
                cached
            }
        }

        val encAccId = URLEncoder.encode(accountId, "UTF-8")
        val fallback = ExnessAccessPointInfo(
            restBaseUrl = baseUrl,
            wsBaseUrl = deriveWsBaseUrl(baseUrl, explicitWsUrl)
        )
        val outcome = executeSignedRequest(
            baseUrl = baseUrl,
            pathWithQuery = "/v1/trading/access-point?account_id=$encAccId",
            method = "GET",
            body = "",
            apiKey = apiKey,
            apiSecret = apiSecret
        )
        if (outcome is AppResult.Success && outcome.data.isSuccessful) {
            val parsed = parseAccessPointResponse(outcome.data.body, baseUrl)
            if (parsed != null) {
                val finalInfo = if (explicitWsUrl.isNotBlank()) {
                    parsed.copy(wsBaseUrl = ExnessWebSocketManager.toWsOrigin(explicitWsUrl))
                } else {
                    parsed
                }
                accessPointCache[cacheKey] = finalInfo
                if (accountId == activeAccountId) {
                    resolvedAccessPoint = finalInfo.restBaseUrl
                    resolvedWsBaseUrl = finalInfo.wsBaseUrl
                }
                return finalInfo
            }
        }
        return fallback
    }

    private fun probeAccountInstrumentsBestEffort(
        tradingBaseUrl: String,
        accountId: String,
        apiKey: String,
        apiSecret: String
    ) {
        val encAccId = URLEncoder.encode(accountId, "UTF-8")
        val outcome = executeSignedRequest(
            baseUrl = tradingBaseUrl,
            pathWithQuery = "/v1/configuration/accounts/$encAccId/instruments",
            method = "GET",
            body = "",
            apiKey = apiKey,
            apiSecret = apiSecret
        )
        if (outcome !is AppResult.Success || !outcome.data.isSuccessful) return
        val trimmed = outcome.data.body.trim()
        try {
            val arr: JSONArray = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    root.optJSONArray("instruments")
                        ?: root.optJSONArray("data")
                        ?: return
                }
                else -> return
            }
            val names = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                when (item) {
                    is String -> if (item.isNotBlank()) names.add(item.trim())
                    is JSONObject -> {
                        val name = item.optString("instrument", item.optString("name", item.optString("symbol", ""))).trim()
                        if (name.isNotBlank()) {
                            names.add(name)
                            val digits = item.optInt("point_digits", item.optInt("digits", -1))
                            if (digits in 0..8) {
                                pointDigitsCache["$accountId|$name"] = digits
                            }
                        }
                    }
                }
            }
            if (names.isNotEmpty()) {
                discoveredInstrumentsByAccount[accountId] = names
            }
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Failed parsing Exness instruments list", context = mapOf("err" to t.message))
        }
    }

    private fun resolvePointDigits(
        tradingBaseUrl: String,
        accountId: String,
        instrument: String,
        canonical: String,
        apiKey: String,
        apiSecret: String
    ): Int {
        val cacheKey = "$accountId|$instrument"
        pointDigitsCache[cacheKey]?.let { return it }

        val encAccId = URLEncoder.encode(accountId, "UTF-8")
        val encInst = URLEncoder.encode(instrument, "UTF-8")
        val outcome = executeSignedRequest(
            baseUrl = tradingBaseUrl,
            pathWithQuery = "/v1/configuration/accounts/$encAccId/instruments/$encInst/conditions",
            method = "GET",
            body = "",
            apiKey = apiKey,
            apiSecret = apiSecret
        )
        if (outcome is AppResult.Success && outcome.data.isSuccessful) {
            val parsed = parsePointDigitsResponse(outcome.data.body)
            if (parsed != null) {
                pointDigitsCache[cacheKey] = parsed
                return parsed
            }
        }
        return defaultPointDigitsFor(canonical)
    }

    private fun defaultPointDigitsFor(canonical: String): Int {
        val upper = canonical.trim().uppercase(Locale.US)
        return when {
            upper.endsWith("/JPY") -> 3
            upper.startsWith("EUR/") || upper.startsWith("GBP/") || upper.startsWith("AUD/") ||
                upper.startsWith("NZD/") || upper.startsWith("USD/CAD") || upper.startsWith("USD/CHF") -> 5
            upper == "XAG/USD" -> 3
            upper == "XRP/USD" || upper == "DOGE/USD" -> 4
            else -> 2
        }
    }

    private fun buildInstrumentCandidates(
        accountId: String,
        canonical: String,
        exnessSuffix: String
    ): List<String> {
        val plain = toExnessInstrument(canonical, "")
        val withSuffix = toExnessInstrument(canonical, exnessSuffix)
        val discovered = discoveredInstrumentsByAccount[accountId]
        if (!discovered.isNullOrEmpty()) {
            if (withSuffix in discovered) return listOf(withSuffix)
            if (plain in discovered) return listOf(plain)
            val matchedInsensitive = discovered.firstOrNull {
                fromExnessInstrument(it).equals(canonical, ignoreCase = true)
            }
            if (matchedInsensitive != null) return listOf(matchedInsensitive)
        }
        return if (withSuffix == plain) {
            listOf(plain)
        } else {
            listOf(plain, withSuffix)
        }
    }

    private fun fetchExnessApiCandles(
        canonical: String,
        timeframe: String,
        limit: Int
    ): List<Candle> {
        val accId = activeAccountId
        val key = activeApiKey
        val secret = activeApiSecret
        val baseUrl = activeBaseUrl
        if (accId.isBlank() || ExnessApiSigner.detectAuthMode(key, secret) == null) return emptyList()

        val ap = discoverAccessPoint(accId, baseUrl, key, secret, activeWsBaseUrl)
        val encAccId = URLEncoder.encode(accId, "UTF-8")
        val exnessTf = mapExnessTimeframe(timeframe)
        val stepMs = timeframeToMs(timeframe)
        val fromMs = System.currentTimeMillis() - (limit.toLong() * stepMs)
        val encFrom = URLEncoder.encode(formatIsoUtc(fromMs), "UTF-8")
        val candidates = buildInstrumentCandidates(accId, canonical, activeSymbolSuffix)

        for (inst in candidates) {
            val encInst = URLEncoder.encode(inst, "UTF-8")
            val pathWithQuery =
                "/v1/market-data/accounts/$encAccId/candles?instrument=$encInst&timeframe=$exnessTf&from=$encFrom&count=$limit&price_type=both"
            val outcome = executeSignedRequest(
                baseUrl = ap.restBaseUrl,
                pathWithQuery = pathWithQuery,
                method = "GET",
                body = "",
                apiKey = key,
                apiSecret = secret
            )
            if (outcome is AppResult.Success) {
                val resp = outcome.data
                if (resp.isSuccessful) {
                    val parsed = parseExnessCandlesResponse(resp.body)
                    if (parsed.isNotEmpty()) return parsed
                } else if (resp.code == 401 || resp.code == 403) {
                    exnessApiConnected = false
                    logger.w(FEATURE, LAYER, "Exness API candles rejected HTTP ${resp.code}", context = mapOf("symbol" to canonical))
                    return emptyList()
                } else if (resp.code != 404) {
                    logger.d(FEATURE, LAYER, "Exness API candles HTTP ${resp.code}", context = mapOf("instrument" to inst))
                    return emptyList()
                }
            }
        }
        return emptyList()
    }

    private fun fetchLiveSnapshot(creds: PlatformCredentials): AppResult<ExnessSnapshotResult> {
        val accId = creds.exnessAccountId.trim()
        val key = creds.apiKey.trim()
        val secret = creds.apiSecret.trim()
        val baseUrl = normalizeBaseUrl(creds.exnessBaseUrl)
        val ap = discoverAccessPoint(accId, baseUrl, key, secret, creds.exnessWsBaseUrl)
        val encAccId = URLEncoder.encode(accId, "UTF-8")
        return when (
            val outcome = executeSignedRequest(
                baseUrl = ap.restBaseUrl,
                pathWithQuery = "/v1/trading/accounts/$encAccId/snapshot",
                method = "GET",
                body = "",
                apiKey = key,
                apiSecret = secret
            )
        ) {
            is AppResult.Failure -> outcome
            is AppResult.Success -> {
                val resp = outcome.data
                if (!resp.isSuccessful) {
                    if (resp.code == 401 || resp.code == 403) {
                        exnessApiConnected = false
                    }
                    AppResult.Failure(mapExnessHttpError(resp.code, resp.body, autoFallback = false))
                } else {
                    exnessApiConnected = true
                    val parsed = parseExnessSnapshotResponse(resp.body)
                    cachePositionAndSltpIds(parsed)
                    AppResult.Success(parsed)
                }
            }
        }
    }

    private fun resolveOpenPositionId(
        creds: PlatformCredentials,
        canonical: String,
        side: TradeSide
    ): String? {
        positionIdBySymbolSide[canonical to side]?.takeIf { it.isNotBlank() }?.let { return it }
        val snap = fetchLiveSnapshot(creds).getOrNull() ?: return null
        val matched = snap.positions.firstOrNull {
            it.symbol.equals(canonical, ignoreCase = true) && it.side == side
        } ?: return null
        val rawId = matched.entryOrderId.ifBlank { matched.id.removePrefix("exness_") }.trim()
        if (rawId.isNotBlank()) {
            positionIdBySymbolSide[canonical to side] = rawId
        }
        return rawId.ifBlank { null }
    }

    private fun cachePositionAndSltpIds(snapshot: ExnessSnapshotResult) {
        for (pos in snapshot.positions) {
            val rawId = pos.entryOrderId.ifBlank { pos.id.removePrefix("exness_") }.trim()
            if (rawId.isNotBlank()) {
                positionIdBySymbolSide[pos.symbol to pos.side] = rawId
                if (pos.exchangeStopOrderId.isNotBlank()) {
                    sltpOrderIdByPositionId[rawId] = pos.exchangeStopOrderId
                }
            }
        }
        for ((posId, orderId) in snapshot.sltpOrderIdsByPositionId) {
            if (posId.isNotBlank() && orderId.isNotBlank()) {
                sltpOrderIdByPositionId[posId] = orderId
            }
        }
    }

    private fun executeSignedRequest(
        baseUrl: String,
        pathWithQuery: String,
        method: String,
        body: String,
        apiKey: String,
        apiSecret: String,
        idempotencyKey: String = "",
        allowClockRetry: Boolean = true
    ): AppResult<HttpCallOutcome> {
        val nowMs = System.currentTimeMillis()
        val authHeaders = ExnessApiSigner.buildAuthHeaders(
            apiKey = apiKey,
            apiSecret = apiSecret,
            method = method,
            pathWithQuery = pathWithQuery,
            body = body,
            idempotencyKey = idempotencyKey,
            nowMs = nowMs,
            clockOffsetMs = clockOffsetMs.get()
        ) ?: return AppResult.Failure(
            AppError.ValidationError(
                errorCode = "EXNESS_INVALID_PRIVATE_KEY",
                technicalMessage = "Failed building Exness signed headers",
                userMessage = "Khóa bí mật Exness không hợp lệ. Vui lòng kiểm tra lại Ed25519 Private Key hoặc Bearer Token."
            )
        )

        val url = "${normalizeBaseUrl(baseUrl)}$pathWithQuery"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Request-ID", UUID.randomUUID().toString())
        for ((k, v) in authHeaders) {
            reqBuilder.header(k, v)
        }
        when (method.uppercase(Locale.US)) {
            "POST" -> reqBuilder.post(body.toRequestBody(JSON_MEDIA))
            "PATCH" -> reqBuilder.patch(body.toRequestBody(JSON_MEDIA))
            "PUT" -> reqBuilder.put(body.toRequestBody(JSON_MEDIA))
            "DELETE" -> if (body.isNotEmpty()) reqBuilder.delete(body.toRequestBody(JSON_MEDIA)) else reqBuilder.delete()
            else -> reqBuilder.get()
        }

        return try {
            val outcome = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                HttpCallOutcome(
                    code = resp.code,
                    body = resp.body?.string().orEmpty(),
                    isSuccessful = resp.isSuccessful,
                    dateHeader = resp.header("Date")
                )
            }
            val recvMs = System.currentTimeMillis()
            val serverEpochMs = ExnessApiSigner.parseHttpDateToEpochMs(outcome.dateHeader)
            val isClockOrAuthRetryable = !outcome.isSuccessful && isRetryableAuthOrTimestampError(outcome.code, outcome.body)

            if (serverEpochMs != null) {
                val measuredOffset = serverEpochMs - recvMs
                if (isClockOrAuthRetryable || abs(measuredOffset - clockOffsetMs.get()) >= CLOCK_SYNC_DRIFT_THRESHOLD_MS) {
                    clockOffsetMs.set(measuredOffset)
                }
            }

            if (allowClockRetry && isClockOrAuthRetryable && serverEpochMs != null) {
                logger.i(
                    FEATURE,
                    LAYER,
                    "Exness API clock offset calibrated (${clockOffsetMs.get()}ms); retrying request once",
                    context = mapOf("httpCode" to outcome.code)
                )
                return executeSignedRequest(
                    baseUrl = baseUrl,
                    pathWithQuery = pathWithQuery,
                    method = method,
                    body = body,
                    apiKey = apiKey,
                    apiSecret = apiSecret,
                    idempotencyKey = idempotencyKey,
                    allowClockRetry = false
                )
            }

            AppResult.Success(outcome)
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Exness Public Trader API network error", context = mapOf("method" to method), throwable = t)
            AppResult.Failure(
                AppError.NetworkError(
                    errorCode = "EXNESS_NET_ERROR",
                    technicalMessage = "Exness API request failed: ${t.message}",
                    userMessage = "Không thể kết nối Exness Public Trader API: ${t.message ?: "Timeout/Network error"}.",
                    cause = t
                )
            )
        }
    }

    private fun isRetryableAuthOrTimestampError(httpCode: Int, body: String): Boolean {
        val lower = body.lowercase(Locale.US)
        if (lower.contains("timestamp") && (lower.contains("tolerance") || lower.contains("window") || lower.contains("skew") || lower.contains("expired"))) {
            return true
        }
        val errCode = extractExnessErrorCode(body)
        if (errCode == 1000 || errCode == 1001) return true
        if (lower.contains("auth_invalid_api_key") || lower.contains("auth_invalid_signature")) return true
        return httpCode == 401 && lower.contains("signature")
    }

    private fun extractExnessErrorCode(body: String): Int? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val obj = JSONObject(trimmed)
            if (obj.has("code") && !obj.isNull("code")) obj.optInt("code", -1).takeIf { it >= 0 } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractExnessErrorMessage(body: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return trimmed.take(140)
        return try {
            val obj = JSONObject(trimmed)
            obj.optString("error_message", "")
                .ifBlank { obj.optString("message", "") }
                .ifBlank { obj.optString("detail", "") }
                .ifBlank { trimmed.take(140) }
        } catch (_: Exception) {
            trimmed.take(140)
        }
    }

    private fun extractIdFromResponse(body: String, primaryKey: String, secondaryKey: String): String {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return ""
        return try {
            val root = JSONObject(trimmed)
            val data = root.optJSONObject("data") ?: root
            data.optString(primaryKey, "")
                .ifBlank { data.optString(secondaryKey, "") }
                .trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun mapExnessHttpError(httpCode: Int, body: String, autoFallback: Boolean): AppError.AuthError {
        val apiCode = extractExnessErrorCode(body)
        val detail = extractExnessErrorMessage(body)
        val codeTag = if (apiCode != null) "EXNESS_ERR_$apiCode" else "EXNESS_HTTP_$httpCode"
        val userMsg = when {
            apiCode == 1000 ->
                "Exness API Key không hợp lệ (Mã 1000). Kiểm tra lại API Key & quyền Public Trader API trong Exness Personal Area -> Quản lý API."
            apiCode == 1001 ->
                "Chữ ký Ed25519 hoặc đồng hồ thiết bị bị Exness từ chối (Mã 1001). Hãy kiểm tra lại Ed25519 Private Key và bật đồng bộ giờ tự động trên điện thoại."
            httpCode == 401 || httpCode == 403 ->
                "Exness từ chối xác thực (HTTP $httpCode): $detail. Kiểm tra lại API Key, Ed25519 Private Key/Bearer Token và Account ID."
            httpCode == 404 ->
                "Không tìm thấy Exness Account ID trên cổng API (HTTP 404). Kiểm tra lại mã số tài khoản và Exness Base URL."
            else ->
                "Exness API phản hồi lỗi HTTP $httpCode${if (detail.isNotBlank()) ": $detail" else ""}."
        }
        return AppError.AuthError(
            errorCode = codeTag,
            technicalMessage = "Exness API HTTP $httpCode ($codeTag): ${detail.take(180)}",
            userMessage = userMsg,
            autoFallbackToDemo = autoFallback
        )
    }

    private fun mapExnessOrderError(httpCode: Int, body: String, actionVi: String): AppError.BotExecutionError {
        val apiCode = extractExnessErrorCode(body)
        val detail = extractExnessErrorMessage(body)
        val codeTag = if (apiCode != null) "EXNESS_ORDER_$apiCode" else "EXNESS_ORDER_HTTP_$httpCode"
        val userMsg = when (apiCode) {
            3002 -> "Exness từ chối $actionVi (Mã 3002 - Giá/Precision không hợp lệ): $detail"
            else -> "Exness từ chối $actionVi (HTTP $httpCode${if (apiCode != null) " / #$apiCode" else ""}): ${detail.ifBlank { "Lỗi thực thi" }}"
        }
        return AppError.BotExecutionError(
            errorCode = codeTag,
            technicalMessage = "Exness order failed HTTP $httpCode ($codeTag): ${detail.take(180)}",
            userMessage = userMsg
        )
    }

    private fun patchCandlesWithLivePrice(
        candles: List<Candle>,
        livePrice: Double?,
        timeframe: String
    ): List<Candle> {
        if (candles.isEmpty() || livePrice == null || !livePrice.isFinite() || livePrice <= 0.0) {
            return candles
        }
        val last = candles.last()
        val stepMs = timeframeToMs(timeframe)
        val alignedNow = (System.currentTimeMillis() / stepMs) * stepMs
        if (alignedNow > last.timestampMs && (alignedNow - last.timestampMs) <= stepMs * 2L) {
            val nextList = candles.toMutableList()
            nextList.add(
                Candle(
                    timestampMs = alignedNow,
                    open = last.close,
                    high = max(last.close, livePrice),
                    low = min(last.close, livePrice),
                    close = livePrice,
                    volume = 1.0
                )
            )
            return nextList
        }
        if (last.close == livePrice) return candles
        return candles.toMutableList().apply {
            set(
                lastIndex,
                last.copy(
                    close = livePrice,
                    high = max(last.high, livePrice),
                    low = min(last.low, livePrice)
                )
            )
        }
    }

    private fun updatePriceCacheFromCandles(canonical: String, candles: List<Candle>) {
        if (candles.isEmpty()) return
        val last = candles.last()
        if (last.close.isFinite() && last.close > 0.0) {
            cachedPrices[canonical] = last.close
        }
        val lookback = candles.takeLast(min(24, candles.size))
        val firstOpen = lookback.first().open.takeIf { it > 0.0 } ?: last.close
        if (firstOpen > 0.0 && last.close > 0.0) {
            cachedChanges[canonical] = ((last.close - firstOpen) / firstOpen) * 100.0
        }
        cachedHighs[canonical] = lookback.maxOf { it.high }
        cachedLows[canonical] = lookback.minOf { it.low }
    }

    private fun unknownSymbolError(rawSymbol: String, canonical: String): AppError.ValidationError =
        AppError.ValidationError(
            errorCode = "EXNESS_UNKNOWN_SYMBOL",
            technicalMessage = "Unrecognized or non-Exness symbol rejected: raw='$rawSymbol' canonical='$canonical'",
            userMessage = "Mã $rawSymbol không thuộc danh mục Exness (từ chối định giá giả)."
        )
}
