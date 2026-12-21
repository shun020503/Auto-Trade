package com.example.mybot.feature.exchange.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.MarketDataPort
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.Mt5Diagnostics
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class MetaApiAccountInfo(
    val broker: String = "",
    val server: String = "",
    val login: String = "",
    val currency: String = "USD",
    val balance: Double = 0.0,
    val equity: Double = 0.0,
    val margin: Double = 0.0,
    val freeMargin: Double = 0.0,
    val leverage: Int = 100
)

/**
 * MetaTrader 5 [ExchangeStrategy] for Gold (XAU/USD), Silver, WTI Oil, Forex Majors/Crosses,
 * US Indices, and Crypto CFDs.
 *
 * Priority Cascade for Realtime Quotes & Candles:
 * 1. Exness PC/VPS Bridge (`mt5BridgeUrl`) — true 0ms Exness `terminal64.exe` ticks, candles & execution.
 * 2. MetaApi Cloud Direct REST (`mt5ApiToken` + `mt5AccountId`) — direct cloud access to Exness MT5 Real without a PC.
 * 3. MT5 Crypto (`BTC/USD`, `ETH/USD`, `SOL/USD`, `BNB/USD`, `XRP/USD`, `DOGE/USD`) — live Binance Spot feed + WS.
 * 4. Swissquote Institutional Spot BBO (`XAU/USD`, `XAG/USD`, all FX pairs) — 1s Bid/Ask/Mid live spot ticks,
 *    with automatic weekend/stale (> 10 min) Gold fallback to Binance `PAXG/USDT`.
 * 5. Yahoo Finance — historical OHLCV backbone with 429 cooldown backoff, always patched on the tail candle
 *    with the latest live quote so chart close == live ticker price 100%.
 *
 * Strictly rejects unrecognized / leaked cross-platform symbols (e.g., `CYS/USDT`, `BTW/USDT`) with
 * `MT5_UNKNOWN_SYMBOL` instead of ever inventing a fake `$100.0` fallback price or candle series.
 */
class Mt5ExchangeStrategy(
    private val binanceFeed: MarketDataPort,
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val analysisEngine: AnalysisEnginePort
) : ExchangeStrategy {

    override val platform: TradingPlatform = TradingPlatform.MT5

    @Volatile
    var usdJpyRate: Double = 152.0
        private set

    @Volatile
    var bridgeConnected: Boolean = false
        private set

    @Volatile
    var cloudApiConnected: Boolean = false
        private set

    @Volatile
    private var lastBridgeUrl: String = ""

    @Volatile
    private var activeBridgeUrl: String = ""

    @Volatile
    private var activeExnessSuffix: String = "m"

    @Volatile
    private var activeMetaApiToken: String = ""

    @Volatile
    private var activeMetaApiAccountId: String = ""

    @Volatile
    private var activeMetaApiRegion: String = "london"

    @Volatile
    private var lastCloudAccountId: String = ""

    @Volatile
    private var lastCloudToken: String = ""

    @Volatile
    private var lastCloudRegion: String = "london"

    @Volatile
    private var exnessLiveFeedFlag: Boolean = false

    @Volatile
    private var lastSwissquoteFreshMs: Long = 0L

    @Volatile
    private var lastBinanceCryptoFreshMs: Long = 0L

    @Volatile
    private var goldUsingPaxgFallbackFlag: Boolean = false

    @Volatile
    private var yahooRateLimitUntilMs: Long = 0L

    private val cachedPrices = ConcurrentHashMap<String, Double>()
    private val cachedChanges = ConcurrentHashMap<String, Double>()
    private val cachedHighs = ConcurrentHashMap<String, Double>()
    private val cachedLows = ConcurrentHashMap<String, Double>()
    private val bridgeTickerCacheMs = ConcurrentHashMap<String, Long>()
    private val metaApiPriceCacheMs = ConcurrentHashMap<String, Long>()
    private val swissquoteCacheMs = ConcurrentHashMap<String, Long>()
    private val cachedExnessQuotes = ConcurrentHashMap<String, ExnessQuoteSnapshot>()

    companion object {
        private const val FEATURE = "EXCHANGE"
        private const val LAYER = "MT5"
        private const val BRIDGE_TICKER_CACHE_TTL_MS = 1_500L
        private const val METAAPI_PRICE_CACHE_TTL_MS = 700L
        private const val SWISSQUOTE_CACHE_TTL_MS = 700L
        private const val SWISSQUOTE_STALE_MARKET_MS = 10L * 60L * 1000L
        private const val YAHOO_429_COOLDOWN_MS = 60_000L
        private const val SWISSQUOTE_BBO_BASE =
            "https://forex-data-feed.swissquote.com/public-quotes/bboquotes/instrument"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val BINANCE_CRYPTO_MAP = mapOf(
            "BTC/USD" to "BTC/USDT",
            "ETH/USD" to "ETH/USDT",
            "SOL/USD" to "SOL/USDT",
            "BNB/USD" to "BNB/USDT",
            "XRP/USD" to "XRP/USDT",
            "DOGE/USD" to "DOGE/USDT"
        )

        private const val GOLD_BINANCE_PROXY = "PAXG/USDT"

        private val SWISSQUOTE_INSTRUMENTS = mapOf(
            "XAU/USD" to ("XAU" to "USD"),
            "XAG/USD" to ("XAG" to "USD"),
            "EUR/USD" to ("EUR" to "USD"),
            "GBP/USD" to ("GBP" to "USD"),
            "USD/JPY" to ("USD" to "JPY"),
            "AUD/USD" to ("AUD" to "USD"),
            "USD/CAD" to ("USD" to "CAD"),
            "USD/CHF" to ("USD" to "CHF"),
            "NZD/USD" to ("NZD" to "USD"),
            "EUR/JPY" to ("EUR" to "JPY"),
            "GBP/JPY" to ("GBP" to "JPY"),
            "EUR/GBP" to ("EUR" to "GBP")
        )

        private val YAHOO_TICKER_MAP = mapOf(
            "XAU/USD" to "GC=F",
            "XAG/USD" to "SI=F",
            "WTI/USD" to "CL=F",
            "EUR/USD" to "EURUSD=X",
            "GBP/USD" to "GBPUSD=X",
            "USD/JPY" to "JPY=X",
            "AUD/USD" to "AUDUSD=X",
            "USD/CAD" to "CAD=X",
            "USD/CHF" to "CHF=X",
            "NZD/USD" to "NZDUSD=X",
            "EUR/JPY" to "EURJPY=X",
            "GBP/JPY" to "GBPJPY=X",
            "EUR/GBP" to "EURGBP=X",
            "US30" to "^DJI",
            "NAS100" to "^NDX",
            "SPX500" to "^GSPC",
            "BTC/USD" to "BTC-USD",
            "ETH/USD" to "ETH-USD"
        )

        private val SEED_ANCHOR_PRICES = mapOf(
            "XAU/USD" to 2650.0,
            "XAG/USD" to 31.25,
            "WTI/USD" to 71.40,
            "EUR/USD" to 1.0845,
            "GBP/USD" to 1.2715,
            "USD/JPY" to 152.20,
            "AUD/USD" to 0.6580,
            "USD/CAD" to 1.3860,
            "USD/CHF" to 0.8815,
            "NZD/USD" to 0.5975,
            "EUR/JPY" to 162.0,
            "GBP/JPY" to 193.2,
            "EUR/GBP" to 0.8530,
            "US30" to 43250.0,
            "NAS100" to 20480.0,
            "SPX500" to 5915.0,
            "BTC/USD" to 92000.0,
            "ETH/USD" to 3220.0,
            "SOL/USD" to 210.0,
            "BNB/USD" to 615.0,
            "XRP/USD" to 2.25,
            "DOGE/USD" to 0.25
        )

        private val SEED_VOLATILITY_PCT = mapOf(
            "XAU/USD" to 0.0028,
            "XAG/USD" to 0.0045,
            "WTI/USD" to 0.0055,
            "EUR/USD" to 0.0014,
            "GBP/USD" to 0.0016,
            "USD/JPY" to 0.0018,
            "AUD/USD" to 0.0019,
            "USD/CAD" to 0.0015,
            "USD/CHF" to 0.0015,
            "NZD/USD" to 0.0020,
            "EUR/JPY" to 0.0018,
            "GBP/JPY" to 0.0020,
            "EUR/GBP" to 0.0014,
            "US30" to 0.0024,
            "NAS100" to 0.0032,
            "SPX500" to 0.0022,
            "BTC/USD" to 0.0075,
            "ETH/USD" to 0.0085,
            "SOL/USD" to 0.0095,
            "BNB/USD" to 0.0070,
            "XRP/USD" to 0.0090,
            "DOGE/USD" to 0.0110
        )

        private val EXNESS_INDEX_COMMODITY_MAP = mapOf(
            "WTI/USD" to "USOIL",
            "NAS100" to "USTEC",
            "SPX500" to "US500",
            "US30" to "US30"
        )

        private val METAAPI_ACCOUNT_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,64}$")
        private val EXNESS_SUFFIX_INVALID_CHARS = Regex("[^A-Za-z0-9._#+-]")
    }

    override fun configureLiveFeedBridge(bridgeUrl: String, exnessSuffix: String) {
        configureLiveFeedBridge(
            bridgeUrl = bridgeUrl,
            exnessSuffix = exnessSuffix,
            apiToken = activeMetaApiToken,
            accountId = activeMetaApiAccountId,
            region = activeMetaApiRegion
        )
    }

    fun configureLiveFeedBridge(
        bridgeUrl: String,
        exnessSuffix: String,
        apiToken: String = "",
        accountId: String = "",
        region: String = "london"
    ) {
        val normalized = normalizeBridgeUrl(bridgeUrl)
        val cleanSuffix = sanitizeExnessSuffix(exnessSuffix)
        val cleanToken = apiToken.trim()
        val rawAccountId = accountId.trim()
        val cleanAccountId = if (isValidMetaApiAccountId(rawAccountId)) rawAccountId else ""
        val cleanRegion = sanitizeMetaApiRegion(region)

        val bridgeTargetChanged = normalized != activeBridgeUrl
        val suffixChanged = cleanSuffix != activeExnessSuffix
        val cloudTargetChanged = cleanToken != activeMetaApiToken ||
            cleanAccountId != activeMetaApiAccountId ||
            cleanRegion != activeMetaApiRegion

        activeBridgeUrl = normalized
        activeExnessSuffix = cleanSuffix
        activeMetaApiToken = cleanToken
        activeMetaApiAccountId = cleanAccountId
        activeMetaApiRegion = cleanRegion

        if (bridgeTargetChanged || suffixChanged) {
            bridgeTickerCacheMs.clear()
            cachedExnessQuotes.clear()
        }
        if (cloudTargetChanged || suffixChanged) {
            metaApiPriceCacheMs.clear()
            cachedExnessQuotes.clear()
        }
        if (bridgeTargetChanged || normalized.isBlank()) {
            bridgeConnected = false
            lastBridgeUrl = ""
        }
        if (cloudTargetChanged || cleanToken.isBlank() || cleanAccountId.isBlank()) {
            cloudApiConnected = false
            lastCloudAccountId = ""
            lastCloudToken = ""
            lastCloudRegion = cleanRegion
        }
        if (!bridgeConnected && !cloudApiConnected) {
            exnessLiveFeedFlag = false
        }
    }

    override fun isExnessLiveFeedActive(): Boolean =
        exnessLiveFeedFlag && (
            (bridgeConnected && activeBridgeUrl.isNotBlank()) ||
                (cloudApiConnected && activeMetaApiToken.isNotBlank() && activeMetaApiAccountId.isNotBlank())
            )

    fun hasActiveDirectTransport(): Boolean =
        activeBridgeUrl.isNotBlank() ||
            (activeMetaApiToken.isNotBlank() && activeMetaApiAccountId.isNotBlank())

    fun isGoldUsingPaxgFallback(): Boolean = goldUsingPaxgFallbackFlag

    fun resolveLiveFeedBadge(symbol: String = ""): String {
        val nowMs = System.currentTimeMillis()
        val canonical = if (symbol.isNotBlank()) {
            analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        } else {
            ""
        }
        return when {
            exnessLiveFeedFlag && bridgeConnected && activeBridgeUrl.isNotBlank() -> "EXNESS LIVE"
            exnessLiveFeedFlag && cloudApiConnected &&
                activeMetaApiToken.isNotBlank() && activeMetaApiAccountId.isNotBlank() -> "METAAPI LIVE"
            canonical in BINANCE_CRYPTO_MAP -> "BINANCE WS"
            canonical == "XAU/USD" && goldUsingPaxgFallbackFlag -> "BINANCE WS"
            (nowMs - lastSwissquoteFreshMs) <= 30_000L -> "SPOT BBO LIVE"
            (nowMs - lastBinanceCryptoFreshMs) <= 30_000L -> "BINANCE WS"
            else -> "SPOT BBO LIVE"
        }
    }

    override fun getExnessQuoteSnapshot(symbol: String): ExnessQuoteSnapshot? {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        val snap = cachedExnessQuotes[canonical] ?: return null
        return if (isExnessLiveFeedActive()) snap else snap.copy(isLiveExness = false)
    }

    fun isKnownMt5Symbol(symbol: String): Boolean {
        val rawUpper = symbol.trim().uppercase(Locale.US)
        if (rawUpper.isEmpty()) return false
        if (rawUpper.endsWith("/USDT") || (rawUpper.endsWith("USDT") && !rawUpper.contains("/"))) {
            return false
        }
        val canonical = analysisEngine.normalizeSymbol(rawUpper, TradingPlatform.MT5)
        if (canonical.isBlank() || canonical.endsWith("/USDT")) return false
        return canonical in SEED_ANCHOR_PRICES ||
            canonical in SWISSQUOTE_INSTRUMENTS ||
            canonical in BINANCE_CRYPTO_MAP ||
            canonical in YAHOO_TICKER_MAP ||
            analysisEngine.mt5DefaultSymbols.any { it.equals(canonical, ignoreCase = true) }
    }

    fun isValidMetaApiAccountId(rawAccountId: String): Boolean =
        METAAPI_ACCOUNT_ID_REGEX.matches(rawAccountId.trim())

    fun sanitizeExnessSuffix(rawSuffix: String): String {
        var clean = rawSuffix.trim().replace(EXNESS_SUFFIX_INVALID_CHARS, "")
        while (clean.contains("..")) {
            clean = clean.replace("..", "")
        }
        return clean.take(8)
    }

    fun sanitizeMetaApiRegion(rawRegion: String): String {
        val clean = rawRegion.trim().lowercase(Locale.US)
        if (clean.isEmpty()) return "london"
        val validChars = clean.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        return if (validChars && clean.length in 2..32 && !clean.startsWith("-") && !clean.endsWith("-")) {
            clean
        } else {
            "london"
        }
    }

    fun metaApiClientBaseUrl(region: String): String =
        "https://mt-client-api-v1.${sanitizeMetaApiRegion(region)}.agiliumtrade.ai"

    fun metaApiMarketDataBaseUrl(region: String): String =
        "https://mt-market-data-client-api-v1.${sanitizeMetaApiRegion(region)}.agiliumtrade.ai"

    fun resolveBrokerSymbol(canonical: String, exnessSuffix: String): String {
        val norm = analysisEngine.normalizeSymbol(canonical, TradingPlatform.MT5)
        val base = EXNESS_INDEX_COMMODITY_MAP[norm] ?: norm.replace("/", "")
        val suffix = sanitizeExnessSuffix(exnessSuffix)
        return if (suffix.isNotEmpty() && !base.endsWith(suffix, ignoreCase = false)) {
            base + suffix
        } else {
            base
        }
    }

    fun mapMetaApiTimeframe(timeframe: String): String = when (timeframe.trim().lowercase(Locale.US)) {
        "1m" -> "1m"
        "5m" -> "5m"
        "15m" -> "15m"
        "30m" -> "30m"
        "1h", "60m" -> "1h"
        "4h" -> "4h"
        "1d" -> "1d"
        else -> "1h"
    }

    fun isSwissquoteTimestampFresh(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (timestampMs <= 0L) return false
        val ageMs = nowMs - timestampMs
        return ageMs <= SWISSQUOTE_STALE_MARKET_MS && ageMs >= -SWISSQUOTE_STALE_MARKET_MS
    }

    /**
     * Parses a Swissquote institutional public BBO JSON payload (`[{ "spreadProfilePrices": [...], "ts": ... }]`)
     * preferring `"standard"` > `"prime"` > `"premium"` > first finite positive quote.
     */
    fun parseSwissquoteBboResponse(body: String, symbol: String): ExnessQuoteSnapshot? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        if (canonical.isBlank()) return null

        return try {
            val entries: List<JSONObject> = when {
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }
                trimmed.startsWith("{") -> listOf(JSONObject(trimmed))
                else -> return null
            }

            var chosenBid = Double.NaN
            var chosenAsk = Double.NaN
            var chosenPriority = Int.MAX_VALUE
            var chosenTsMs = 0L

            for (entry in entries) {
                val profiles = entry.optJSONArray("spreadProfilePrices") ?: continue
                if (profiles.length() == 0) continue
                val rawTs = entry.optLong("ts", 0L)
                val resolvedTs = when {
                    rawTs <= 0L -> System.currentTimeMillis()
                    rawTs < 10_000_000_000L -> rawTs * 1000L
                    else -> rawTs
                }
                for (i in 0 until profiles.length()) {
                    val pObj = profiles.optJSONObject(i) ?: continue
                    val bid = pObj.optDouble("bid", Double.NaN)
                    val ask = pObj.optDouble("ask", Double.NaN)
                    if (!bid.isFinite() || !ask.isFinite() || bid <= 0.0 || ask <= 0.0) continue
                    val profileName = pObj.optString("spreadProfile", "").trim().lowercase(Locale.US)
                    val priority = when (profileName) {
                        "standard" -> 0
                        "prime" -> 1
                        "premium" -> 2
                        else -> 3
                    }
                    if (priority < chosenPriority) {
                        chosenPriority = priority
                        chosenBid = bid
                        chosenAsk = ask
                        chosenTsMs = resolvedTs
                        if (priority == 0) break
                    }
                }
                if (chosenPriority == 0) break
            }

            if (!chosenBid.isFinite() || !chosenAsk.isFinite() || chosenBid <= 0.0 || chosenAsk <= 0.0) {
                return null
            }
            val spread = max(0.0, chosenAsk - chosenBid)
            ExnessQuoteSnapshot(
                symbol = canonical,
                bid = chosenBid,
                ask = chosenAsk,
                spread = spread,
                timestampMs = chosenTsMs,
                isLiveExness = false
            )
        } catch (t: Throwable) {
            logger.d(
                FEATURE,
                LAYER,
                "Failed parsing Swissquote BBO JSON",
                context = mapOf("symbol" to canonical, "err" to t.message)
            )
            null
        }
    }

    fun parseMetaApiAccountInfo(body: String): MetaApiAccountInfo? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val obj = JSONObject(trimmed)
            val balance = optFiniteField(obj, "balance", "equity") ?: return null
            val equity = optFiniteField(obj, "equity", "balance") ?: balance
            val margin = optFiniteField(obj, "margin", "usedMargin")?.coerceAtLeast(0.0) ?: 0.0
            val freeMargin = optFiniteField(obj, "freeMargin", "marginFree")?.coerceAtLeast(0.0)
                ?: (equity - margin).coerceAtLeast(0.0)
            val leverage = obj.optInt("leverage", 100).coerceIn(1, 2000)
            MetaApiAccountInfo(
                broker = obj.optString("broker", "").trim(),
                server = obj.optString("server", "").trim(),
                login = obj.optString("login", "").trim(),
                currency = obj.optString("currency", "USD").trim().ifBlank { "USD" },
                balance = balance,
                equity = equity,
                margin = margin,
                freeMargin = freeMargin,
                leverage = leverage
            )
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Failed parsing MetaApi account-information JSON", context = mapOf("err" to t.message))
            null
        }
    }

    fun parseMetaApiCurrentPrice(
        body: String,
        symbol: String,
        nowMs: Long = System.currentTimeMillis()
    ): ExnessQuoteSnapshot? {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return null
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        if (canonical.isBlank()) return null
        return try {
            val obj = JSONObject(trimmed)
            val bid = optFiniteField(obj, "bid", "price")
            val ask = optFiniteField(obj, "ask", "mark")
            val safeBid = bid?.takeIf { it > 0.0 } ?: ask?.takeIf { it > 0.0 } ?: return null
            val safeAsk = ask?.takeIf { it > 0.0 } ?: safeBid
            val parsedTs = parseIsoOrEpochMs(obj.opt("time"))
                ?: parseIsoOrEpochMs(obj.opt("brokerTime"))
                ?: nowMs
            ExnessQuoteSnapshot(
                symbol = canonical,
                bid = safeBid,
                ask = safeAsk,
                spread = max(0.0, safeAsk - safeBid),
                timestampMs = parsedTs,
                isLiveExness = true
            )
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Failed parsing MetaApi current-price JSON", context = mapOf("symbol" to canonical, "err" to t.message))
            null
        }
    }

    fun parseMetaApiCandles(body: String): List<Candle> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            val arr: JSONArray = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("candles") ?: obj.optJSONArray("data") ?: return emptyList()
                }
                else -> return emptyList()
            }
            val out = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val tsMs = parseIsoOrEpochMs(o.opt("time"))
                    ?: parseIsoOrEpochMs(o.opt("brokerTime"))
                    ?: continue
                val open = optFiniteField(o, "open", "o") ?: continue
                val high = optFiniteField(o, "high", "h") ?: continue
                val low = optFiniteField(o, "low", "l") ?: continue
                val close = optFiniteField(o, "close", "c") ?: continue
                if (open <= 0.0 || high <= 0.0 || low <= 0.0 || close <= 0.0) continue
                val vol = (optFiniteField(o, "tickVolume", "volume")
                    ?: optFiniteField(o, "realVolume", "v")
                    ?: 100.0).coerceAtLeast(0.0)
                out.add(
                    Candle(
                        timestampMs = tsMs,
                        open = open,
                        high = max(high, max(open, close)),
                        low = min(low, min(open, close)),
                        close = close,
                        volume = if (vol > 0.0) vol else 100.0
                    )
                )
            }
            out.sortedBy { it.timestampMs }
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Failed parsing MetaApi candles JSON", context = mapOf("err" to t.message))
            emptyList()
        }
    }

    fun parseMetaApiPositions(body: String, nowMs: Long = System.currentTimeMillis()): List<PositionItem> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("[")) return emptyList()
        return try {
            val arr = JSONArray(trimmed)
            val out = ArrayList<PositionItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawSym = o.optString("symbol", "").trim()
                val canonical = analysisEngine.normalizeSymbol(rawSym, TradingPlatform.MT5)
                val volume = optFiniteField(o, "volume", "amount") ?: 0.0
                val openPrice = optFiniteField(o, "openPrice", "entryPrice") ?: 0.0
                if (canonical.isBlank() || volume <= 0.0 || openPrice <= 0.0) continue
                val currentPrice = optFiniteField(o, "currentPrice", "markPrice")
                    ?.takeIf { it > 0.0 } ?: openPrice
                val typeStr = o.optString("type", "POSITION_TYPE_BUY").uppercase(Locale.US)
                val side = if (typeStr.contains("SELL") || typeStr == "SHORT") TradeSide.SHORT else TradeSide.LONG
                val sl = optFiniteField(o, "stopLoss", "sl")?.takeIf { it > 0.0 } ?: 0.0
                val tp = optFiniteField(o, "takeProfit", "tp")?.takeIf { it > 0.0 } ?: 0.0
                val posId = o.optString("id", o.optString("ticket", "$i")).trim().ifBlank { "$i" }
                val econ = analysisEngine.resolveUnitEconomics(canonical, currentPrice, TradingPlatform.MT5, usdJpyRate)
                val lev = o.optInt("leverage", 100).coerceIn(1, 500)
                val notional = volume * econ.marginPerUnit

                val rawBrokerTime = o.optString("brokerTime", "").trim()
                val convertedFromBroker = if (rawBrokerTime.isNotBlank()) {
                    analysisEngine.convertMt5OpenTimeToVn(rawBrokerTime)
                } else {
                    null
                }
                val parsedIsoMs = parseIsoOrEpochMs(o.opt("time"))
                val resolvedOpenTsMs = parsedIsoMs ?: convertedFromBroker?.utcEpochMs ?: nowMs
                val resolvedEntryTime = convertedFromBroker?.vnShortText
                    ?: analysisEngine.formatVietnamTime(resolvedOpenTsMs, "dd/MM HH:mm:ss")
                        .ifBlank { SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date(resolvedOpenTsMs)) }

                out.add(
                    PositionItem(
                        id = "metaapi_$posId",
                        symbol = canonical,
                        side = side,
                        marketMode = MarketMode.FUTURES,
                        leverage = lev,
                        amount = volume,
                        entryPrice = openPrice,
                        markPrice = currentPrice,
                        liqPrice = 0.0,
                        stopLoss = sl,
                        initialStopLoss = sl,
                        tp1Price = 0.0,
                        takeProfit = tp,
                        tp3Price = 0.0,
                        marginUsed = notional / lev,
                        notionalValue = notional,
                        contractSize = econ.contractSize,
                        valuePerPoint = econ.valuePerPoint,
                        quoteCurrency = "USD",
                        isLotUnit = true,
                        entryOrderId = "METAAPI_CLOUD",
                        entryTime = resolvedEntryTime,
                        entryTimestampMs = resolvedOpenTsMs,
                        syncedFromExchange = true
                    )
                )
            }
            out
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing MetaApi positions JSON", throwable = t)
            emptyList()
        }
    }

    override suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): AppResult<List<Candle>> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.MT5)
        if (rawTrimmed.isEmpty() || !isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }
        val targetLimit = limit.coerceIn(40, 300)

        // PRIORITY 1: Real Exness MT5 PC/VPS Bridge live candles
        val bridgeUrl = activeBridgeUrl
        if (bridgeUrl.isNotBlank()) {
            val exnessCandles = fetchExnessBridgeCandles(
                bridgeUrl = bridgeUrl,
                canonical = canonical,
                timeframe = timeframe,
                limit = targetLimit,
                exnessSuffix = activeExnessSuffix
            )
            if (exnessCandles.size >= 20) {
                bridgeConnected = true
                lastBridgeUrl = bridgeUrl
                exnessLiveFeedFlag = true
                updatePriceCacheFromCandles(canonical, exnessCandles)
                return@withContext AppResult.Success(exnessCandles)
            }
            if (!cloudApiConnected) exnessLiveFeedFlag = false
        }

        // PRIORITY 2: MetaApi Cloud Direct REST historical candles (patched with live MetaApi tick)
        val cloudToken = activeMetaApiToken
        val cloudAccountId = activeMetaApiAccountId
        if (cloudToken.isNotBlank() && isValidMetaApiAccountId(cloudAccountId)) {
            val metaCandles = fetchMetaApiCandles(
                token = cloudToken,
                accountId = cloudAccountId,
                region = activeMetaApiRegion,
                canonical = canonical,
                timeframe = timeframe,
                limit = targetLimit,
                exnessSuffix = activeExnessSuffix
            )
            if (metaCandles.size >= 20) {
                cloudApiConnected = true
                lastCloudAccountId = cloudAccountId
                lastCloudToken = cloudToken
                lastCloudRegion = activeMetaApiRegion
                exnessLiveFeedFlag = true
                val liveSnap = fetchMetaApiCurrentPrice(
                    token = cloudToken,
                    accountId = cloudAccountId,
                    region = activeMetaApiRegion,
                    canonical = canonical,
                    exnessSuffix = activeExnessSuffix
                )
                val merged = if (liveSnap != null) {
                    val mid = (liveSnap.bid + liveSnap.ask) / 2.0
                    cachedExnessQuotes[canonical] = liveSnap
                    patchCandlesWithLivePrice(metaCandles, mid, timeframe)
                } else {
                    metaCandles
                }
                updatePriceCacheFromCandles(canonical, merged)
                return@withContext AppResult.Success(merged)
            }
        }

        // PRIORITY 3: MT5 Crypto CFDs -> real-time Binance Spot klines
        val cryptoProxy = BINANCE_CRYPTO_MAP[canonical]
        if (cryptoProxy != null) {
            val proxyCandles = binanceFeed.fetchCandles(
                symbol = cryptoProxy,
                timeframe = timeframe,
                limit = targetLimit,
                marketMode = MarketMode.SPOT
            ).getOrNull().orEmpty()
            if (proxyCandles.size >= 30) {
                lastBinanceCryptoFreshMs = System.currentTimeMillis()
                updatePriceCacheFromCandles(canonical, proxyCandles)
                return@withContext AppResult.Success(proxyCandles)
            }
        }

        // PRIORITY 4: Live Spot Tick (Swissquote Institutional BBO or Gold PAXG fallback) + Historical Backbone
        val liveSpotTick = fetchLiveSpotTickForCandlePatch(canonical)

        // For Gold (XAU/USD): PAXG/USDT gives 24/7 spot-aligned klines without Yahoo 429 stalls; fallback to Yahoo GC=F
        if (canonical == "XAU/USD") {
            val paxgCandles = binanceFeed.fetchCandles(
                symbol = GOLD_BINANCE_PROXY,
                timeframe = timeframe,
                limit = targetLimit,
                marketMode = MarketMode.SPOT
            ).getOrNull().orEmpty()
            if (paxgCandles.size >= 30) {
                val merged = patchCandlesWithLivePrice(paxgCandles, liveSpotTick, timeframe)
                updatePriceCacheFromCandles(canonical, merged)
                return@withContext AppResult.Success(merged)
            }
        }

        // PRIORITY 5: Yahoo Finance historical candle backbone (with 429 cooldown backoff) + live tick tail patch
        val yahooTicker = YAHOO_TICKER_MAP[canonical]
        if (yahooTicker != null) {
            val yfCandles = fetchYahooCandles(canonical, yahooTicker, timeframe, targetLimit)
            if (yfCandles.size >= 30) {
                val merged = patchCandlesWithLivePrice(yfCandles, liveSpotTick, timeframe)
                updatePriceCacheFromCandles(canonical, merged)
                return@withContext AppResult.Success(merged)
            }
        }

        // Recognized MT5 symbol offline fallback ONLY (NEVER invents $100.0 for unknown symbols)
        val fallback = generateDeterministicCandles(canonical, timeframe, targetLimit)
            ?: return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))

        logger.d(
            FEATURE,
            LAYER,
            "Live MT5 feed unavailable; serving deterministic OHLCV fallback for known MT5 symbol",
            context = mapOf("symbol" to canonical, "timeframe" to timeframe)
        )
        val patchedFallback = patchCandlesWithLivePrice(fallback, liveSpotTick, timeframe)
        updatePriceCacheFromCandles(canonical, patchedFallback)
        AppResult.Success(patchedFallback)
    }

    override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
        withContext(dispatchers.io) {
            val symbols = getAvailableSymbols()
            val tickers = coroutineScope {
                symbols.mapIndexed { idx, sym ->
                    async(dispatchers.io) {
                        val canonical = analysisEngine.normalizeSymbol(sym, TradingPlatform.MT5)
                        val fetched = fetchCurrentPrice(canonical, marketMode).getOrNull()
                        val safePrice = when {
                            fetched != null && fetched.isFinite() && fetched > 0.0 -> fetched
                            else -> SEED_ANCHOR_PRICES[canonical] ?: 0.0
                        }
                        if (!safePrice.isFinite() || safePrice <= 0.0) {
                            return@async null
                        }
                        val change = cachedChanges[canonical] ?: 0.0
                        val high = cachedHighs[canonical] ?: (safePrice * 1.006)
                        val low = cachedLows[canonical] ?: (safePrice * 0.994)
                        val (tier, label) = classifyMt5Tier(canonical)
                        MarketPairTicker(
                            symbol = canonical,
                            price = safePrice,
                            change24h = change,
                            high24h = high,
                            low24h = low,
                            volumeUsdt = (1_000_000_000.0 / (idx + 1)),
                            quoteCurrency = "USD",
                            capTier = tier,
                            capTierLabel = label
                        )
                    }
                }.awaitAll().filterNotNull()
            }
            AppResult.Success(tickers)
        }

    override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
        withContext(dispatchers.io) {
            val rawTrimmed = symbol.trim()
            val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.MT5)
            if (rawTrimmed.isEmpty() || !isKnownMt5Symbol(rawTrimmed)) {
                return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
            }

            val nowMs = System.currentTimeMillis()

            // PRIORITY 1: Real Exness MT5 PC/VPS Bridge live price (1.5s TTL cache to protect batch loops)
            val bridgeUrl = activeBridgeUrl
            if (bridgeUrl.isNotBlank()) {
                val cachedAt = bridgeTickerCacheMs[canonical] ?: 0L
                val cachedBridgePx = cachedPrices[canonical]
                if (exnessLiveFeedFlag &&
                    bridgeConnected &&
                    cachedBridgePx != null &&
                    cachedBridgePx.isFinite() &&
                    cachedBridgePx > 0.0 &&
                    (nowMs - cachedAt) < BRIDGE_TICKER_CACHE_TTL_MS
                ) {
                    return@withContext AppResult.Success(cachedBridgePx)
                }
                val liveBridgePx = fetchExnessBridgePrice(bridgeUrl, canonical, activeExnessSuffix)
                if (liveBridgePx != null && liveBridgePx.isFinite() && liveBridgePx > 0.0) {
                    bridgeConnected = true
                    lastBridgeUrl = bridgeUrl
                    exnessLiveFeedFlag = true
                    bridgeTickerCacheMs[canonical] = nowMs
                    recordLivePrice(canonical, liveBridgePx)
                    return@withContext AppResult.Success(liveBridgePx)
                }
                if (!cloudApiConnected) exnessLiveFeedFlag = false
            }

            // PRIORITY 2: MetaApi Cloud Direct REST live Exness price (700ms TTL cache)
            val cloudToken = activeMetaApiToken
            val cloudAccountId = activeMetaApiAccountId
            if (cloudToken.isNotBlank() && isValidMetaApiAccountId(cloudAccountId)) {
                val cachedAt = metaApiPriceCacheMs[canonical] ?: 0L
                val cachedCloudPx = cachedPrices[canonical]
                if (exnessLiveFeedFlag &&
                    cloudApiConnected &&
                    cachedCloudPx != null &&
                    cachedCloudPx.isFinite() &&
                    cachedCloudPx > 0.0 &&
                    (nowMs - cachedAt) < METAAPI_PRICE_CACHE_TTL_MS
                ) {
                    return@withContext AppResult.Success(cachedCloudPx)
                }
                val snap = fetchMetaApiCurrentPrice(
                    token = cloudToken,
                    accountId = cloudAccountId,
                    region = activeMetaApiRegion,
                    canonical = canonical,
                    exnessSuffix = activeExnessSuffix
                )
                if (snap != null) {
                    val mid = (snap.bid + snap.ask) / 2.0
                    if (mid.isFinite() && mid > 0.0) {
                        cloudApiConnected = true
                        lastCloudAccountId = cloudAccountId
                        lastCloudToken = cloudToken
                        lastCloudRegion = activeMetaApiRegion
                        exnessLiveFeedFlag = true
                        metaApiPriceCacheMs[canonical] = nowMs
                        cachedExnessQuotes[canonical] = snap
                        recordLivePrice(canonical, mid)
                        return@withContext AppResult.Success(mid)
                    }
                }
            }

            // PRIORITY 3: MT5 Crypto CFDs -> real-time Binance Spot price
            val cryptoProxy = BINANCE_CRYPTO_MAP[canonical]
            if (cryptoProxy != null) {
                val p = binanceFeed.fetchCurrentPrice(cryptoProxy, MarketMode.SPOT).getOrNull()
                if (p != null && p > 0.0 && p.isFinite()) {
                    lastBinanceCryptoFreshMs = nowMs
                    recordLivePrice(canonical, p)
                    return@withContext AppResult.Success(p)
                }
            }

            // PRIORITY 4: Swissquote Institutional Spot BBO (XAU/USD, XAG/USD, Forex Majors & Crosses)
            if (canonical in SWISSQUOTE_INSTRUMENTS) {
                val sqSnap = fetchSwissquoteSpotQuote(canonical, nowMs)
                if (sqSnap != null) {
                    val isFresh = isSwissquoteTimestampFresh(sqSnap.timestampMs, nowMs)
                    if (isFresh) {
                        val mid = (sqSnap.bid + sqSnap.ask) / 2.0
                        if (mid.isFinite() && mid > 0.0) {
                            lastSwissquoteFreshMs = nowMs
                            if (canonical == "XAU/USD") {
                                goldUsingPaxgFallbackFlag = false
                            }
                            cachedExnessQuotes[canonical] = sqSnap
                            recordLivePrice(canonical, mid)
                            return@withContext AppResult.Success(mid)
                        }
                    } else if (canonical == "XAU/USD") {
                        // Weekend / closed-market Gold guard -> switch cleanly to 24/7 PAXG/USDT
                        goldUsingPaxgFallbackFlag = true
                    }
                } else if (canonical == "XAU/USD") {
                    goldUsingPaxgFallbackFlag = true
                }
            }

            // PRIORITY 4B: Gold 24/7 Weekend/Closed-Market Fallback (PAXG/USDT via Binance)
            if (canonical == "XAU/USD") {
                val paxg = binanceFeed.fetchCurrentPrice(GOLD_BINANCE_PROXY, MarketMode.SPOT).getOrNull()
                if (paxg != null && paxg.isFinite() && paxg > 0.0) {
                    goldUsingPaxgFallbackFlag = true
                    lastBinanceCryptoFreshMs = nowMs
                    recordLivePrice(canonical, paxg)
                    return@withContext AppResult.Success(paxg)
                }
            }

            // PRIORITY 5: Yahoo Finance fallback (respecting 429 cooldown backoff)
            val yahooTicker = YAHOO_TICKER_MAP[canonical]
            if (yahooTicker != null) {
                val p = fetchYahooQuotePrice(canonical, yahooTicker)
                if (p > 0.0 && p.isFinite()) {
                    recordLivePrice(canonical, p)
                    return@withContext AppResult.Success(p)
                }
            }

            // Cached live price (for known MT5 symbols only)
            val cached = cachedPrices[canonical]
            if (cached != null && cached.isFinite() && cached > 0.0) {
                return@withContext AppResult.Success(cached)
            }

            // Known MT5 seed anchor fallback (NEVER invents $100.0 for unknown symbols)
            val anchor = SEED_ANCHOR_PRICES[canonical]
                ?: return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
            cachedPrices[canonical] = anchor
            AppResult.Success(anchor)
        }

    suspend fun fetchExnessLiveQuote(
        symbol: String,
        creds: PlatformCredentials? = null
    ): AppResult<ExnessQuoteSnapshot> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.MT5)
        if (rawTrimmed.isEmpty() || !isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }

        val effBridge = normalizeBridgeUrl(creds?.mt5BridgeUrl?.ifBlank { activeBridgeUrl } ?: activeBridgeUrl)
        val effSuffix = sanitizeExnessSuffix(creds?.exnessSymbolSuffix?.ifBlank { activeExnessSuffix } ?: activeExnessSuffix)
        val effToken = creds?.mt5ApiToken?.trim()?.ifBlank { activeMetaApiToken } ?: activeMetaApiToken
        val effAccId = creds?.mt5AccountId?.trim()?.ifBlank { activeMetaApiAccountId } ?: activeMetaApiAccountId
        val effRegion = sanitizeMetaApiRegion(creds?.mt5Region?.ifBlank { activeMetaApiRegion } ?: activeMetaApiRegion)

        if (effBridge.isNotBlank()) {
            val px = fetchExnessBridgePrice(effBridge, canonical, effSuffix)
            val snap = cachedExnessQuotes[canonical]
            if (px != null && snap != null) {
                bridgeConnected = true
                lastBridgeUrl = effBridge
                exnessLiveFeedFlag = true
                return@withContext AppResult.Success(snap)
            }
        }

        if (effToken.isNotBlank() && isValidMetaApiAccountId(effAccId)) {
            val snap = fetchMetaApiCurrentPrice(effToken, effAccId, effRegion, canonical, effSuffix)
            if (snap != null) {
                cloudApiConnected = true
                lastCloudAccountId = effAccId
                lastCloudToken = effToken
                lastCloudRegion = effRegion
                exnessLiveFeedFlag = true
                cachedExnessQuotes[canonical] = snap
                recordLivePrice(canonical, (snap.bid + snap.ask) / 2.0)
                return@withContext AppResult.Success(snap)
            }
        }

        if (canonical in SWISSQUOTE_INSTRUMENTS) {
            val nowMs = System.currentTimeMillis()
            val sq = fetchSwissquoteSpotQuote(canonical, nowMs)
            if (sq != null) {
                cachedExnessQuotes[canonical] = sq
                return@withContext AppResult.Success(sq)
            }
        }

        AppResult.Failure(
            AppError.NetworkError(
                errorCode = "MT5_QUOTE_UNAVAILABLE",
                technicalMessage = "No live Bid/Ask quote available for $canonical",
                userMessage = "Không lấy được báo giá Bid/Ask trực tuyến cho $canonical."
            )
        )
    }

    suspend fun fetchAccountInfo(creds: PlatformCredentials): AppResult<MetaApiAccountInfo> =
        withContext(dispatchers.io) {
            val token = creds.mt5ApiToken.trim()
            val accountId = creds.mt5AccountId.trim()
            val region = sanitizeMetaApiRegion(creds.mt5Region)
            if (token.isBlank() || accountId.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError.ValidationError(
                        errorCode = "METAAPI_MISSING_CREDS",
                        technicalMessage = "MetaApi Cloud requires both mt5ApiToken and mt5AccountId",
                        userMessage = "Vui lòng nhập đầy đủ cả MetaApi Auth Token và MetaApi Account ID."
                    )
                )
            }
            if (!isValidMetaApiAccountId(accountId)) {
                return@withContext AppResult.Failure(invalidMetaApiAccountIdError(accountId))
            }
            fetchMetaApiAccountInfoInternal(token, accountId, region)
        }

    suspend fun placeOrder(
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        volume: Double,
        stopLoss: Double = 0.0,
        takeProfit: Double = 0.0
    ): AppResult<String> = withContext(dispatchers.io) {
        val rawTrimmed = symbol.trim()
        val canonical = analysisEngine.normalizeSymbol(rawTrimmed, TradingPlatform.MT5)
        if (rawTrimmed.isEmpty() || !isKnownMt5Symbol(rawTrimmed)) {
            return@withContext AppResult.Failure(unknownSymbolError(symbol, canonical))
        }
        val token = creds.mt5ApiToken.trim()
        val accountId = creds.mt5AccountId.trim()
        val region = sanitizeMetaApiRegion(creds.mt5Region)
        if (token.isBlank() || accountId.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    errorCode = "METAAPI_MISSING_CREDS",
                    technicalMessage = "MetaApi Cloud credentials missing for placeOrder",
                    userMessage = "Chưa cấu hình MetaApi Token và Account ID để đặt lệnh trực tiếp."
                )
            )
        }
        if (!isValidMetaApiAccountId(accountId)) {
            return@withContext AppResult.Failure(invalidMetaApiAccountIdError(accountId))
        }
        val brokerSym = resolveBrokerSymbol(canonical, creds.exnessSymbolSuffix)
        val actionType = if (side == TradeSide.LONG) "ORDER_TYPE_BUY" else "ORDER_TYPE_SELL"
        val payload = JSONObject().apply {
            put("actionType", actionType)
            put("symbol", brokerSym)
            put("volume", volume)
            if (stopLoss.isFinite() && stopLoss > 0.0) put("stopLoss", stopLoss)
            if (takeProfit.isFinite() && takeProfit > 0.0) put("takeProfit", takeProfit)
        }
        executeMetaApiTrade(token, accountId, region, payload, "MetaApi Cloud khớp $actionType $brokerSym ($volume Lot)")
    }

    suspend fun closePosition(
        creds: PlatformCredentials,
        positionId: String
    ): AppResult<String> = withContext(dispatchers.io) {
        val token = creds.mt5ApiToken.trim()
        val accountId = creds.mt5AccountId.trim()
        val region = sanitizeMetaApiRegion(creds.mt5Region)
        val cleanPosId = positionId.trim().removePrefix("metaapi_")
        if (token.isBlank() || accountId.isBlank() || cleanPosId.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    errorCode = "METAAPI_CLOSE_INVALID",
                    technicalMessage = "Missing MetaApi credentials or positionId for closePosition",
                    userMessage = "Thiếu thông tin MetaApi hoặc mã vị thế cần đóng."
                )
            )
        }
        if (!isValidMetaApiAccountId(accountId)) {
            return@withContext AppResult.Failure(invalidMetaApiAccountIdError(accountId))
        }
        val payload = JSONObject().apply {
            put("actionType", "POSITION_CLOSE_ID")
            put("positionId", cleanPosId)
        }
        executeMetaApiTrade(token, accountId, region, payload, "MetaApi Cloud đã đóng vị thế #$cleanPosId")
    }

    suspend fun updatePositionSlTp(
        creds: PlatformCredentials,
        positionId: String,
        stopLoss: Double,
        takeProfit: Double
    ): AppResult<Unit> = withContext(dispatchers.io) {
        val token = creds.mt5ApiToken.trim()
        val accountId = creds.mt5AccountId.trim()
        val region = sanitizeMetaApiRegion(creds.mt5Region)
        val cleanPosId = positionId.trim().removePrefix("metaapi_")
        if (token.isBlank() || accountId.isBlank() || cleanPosId.isBlank()) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    errorCode = "METAAPI_MODIFY_INVALID",
                    technicalMessage = "Missing MetaApi credentials or positionId for updatePositionSlTp",
                    userMessage = "Thiếu thông tin MetaApi hoặc mã vị thế để sửa SL/TP."
                )
            )
        }
        if (!isValidMetaApiAccountId(accountId)) {
            return@withContext AppResult.Failure(invalidMetaApiAccountIdError(accountId))
        }
        val payload = JSONObject().apply {
            put("actionType", "POSITION_MODIFY")
            put("positionId", cleanPosId)
            if (stopLoss.isFinite() && stopLoss > 0.0) put("stopLoss", stopLoss)
            if (takeProfit.isFinite() && takeProfit > 0.0) put("takeProfit", takeProfit)
        }
        when (val res = executeMetaApiTrade(token, accountId, region, payload, "OK")) {
            is AppResult.Success -> AppResult.Success(Unit)
            is AppResult.Failure -> res
        }
    }

    override fun getMarketLimits(
        symbol: String,
        refPrice: Double,
        marketMode: MarketMode
    ): MarketLimits {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        val safePrice = refPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: cachedPrices[canonical]
            ?: SEED_ANCHOR_PRICES[canonical]
            ?: 1.0
        val econ = analysisEngine.resolveUnitEconomics(canonical, safePrice, TradingPlatform.MT5, usdJpyRate)
        return MarketLimits(
            minAmount = 0.01,
            minCost = 1.0,
            contractSize = econ.contractSize,
            valuePerPoint = econ.valuePerPoint,
            marginPerUnit = econ.marginPerUnit,
            isLotUnit = true
        )
    }

    override suspend fun fetchWalletAssets(
        env: AccountEnv,
        creds: PlatformCredentials,
        fallbackBalance: Double
    ): AppResult<Pair<Double, List<WalletAsset>>> = withContext(dispatchers.io) {
        if (creds.mt5BridgeUrl.isNotBlank()) {
            val probe = probeBridge(creds.mt5BridgeUrl)
            if (probe is AppResult.Success) {
                val bal = probe.data.second
                if (bal != null && bal.isFinite() && bal >= 0.0) {
                    return@withContext AppResult.Success(
                        bal to listOf(WalletAsset("USD", bal, 0.0, bal, ""))
                    )
                }
            }
        }
        if (creds.mt5ApiToken.isNotBlank() && creds.mt5AccountId.isNotBlank()) {
            val accRes = fetchAccountInfo(creds)
            if (accRes is AppResult.Success) {
                val info = accRes.data
                val bal = info.balance.coerceAtLeast(0.0)
                val free = info.freeMargin.takeIf { it.isFinite() && it >= 0.0 } ?: bal
                val locked = info.margin.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val eq = info.equity.takeIf { it.isFinite() && it >= 0.0 } ?: bal
                return@withContext AppResult.Success(
                    bal to listOf(
                        WalletAsset(
                            asset = info.currency.ifBlank { "USD" },
                            free = free,
                            locked = locked,
                            usdValue = eq,
                            tradeSymbol = ""
                        )
                    )
                )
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
                    tradeSymbol = ""
                )
            )
        )
    }

    override suspend fun fetchOpenPositions(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<List<PositionItem>> = withContext(dispatchers.io) {
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        if (bridgeUrl.isNotBlank() && bridgeConnected) {
            return@withContext fetchBridgeOpenPositions(bridgeUrl)
        }
        val cloudToken = creds.mt5ApiToken.trim()
        val cloudAccountId = creds.mt5AccountId.trim()
        if (cloudToken.isNotBlank() && cloudAccountId.isNotBlank()) {
            return@withContext fetchMetaApiOpenPositions(
                token = cloudToken,
                accountId = cloudAccountId,
                region = sanitizeMetaApiRegion(creds.mt5Region)
            )
        }
        AppResult.Success(emptyList())
    }

    override suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        if (bridgeUrl.isNotBlank()) {
            return@withContext probeBridge(bridgeUrl)
        }

        val cloudToken = creds.mt5ApiToken.trim()
        val cloudAccountId = creds.mt5AccountId.trim()
        if (cloudToken.isNotBlank() || cloudAccountId.isNotBlank()) {
            if (cloudToken.isBlank() || cloudAccountId.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError.ValidationError(
                        errorCode = "METAAPI_INCOMPLETE_CREDS",
                        technicalMessage = "Both MetaApi Auth Token and MetaApi Account ID are required",
                        userMessage = "Vui lòng nhập đầy đủ cả MetaApi Cloud Auth Token và MetaApi Account ID."
                    )
                )
            }
            if (!isValidMetaApiAccountId(cloudAccountId)) {
                return@withContext AppResult.Failure(invalidMetaApiAccountIdError(cloudAccountId))
            }
            val safeRegion = sanitizeMetaApiRegion(creds.mt5Region)
            return@withContext when (val infoRes = fetchMetaApiAccountInfoInternal(cloudToken, cloudAccountId, safeRegion)) {
                is AppResult.Success -> {
                    val info = infoRes.data
                    cloudApiConnected = true
                    lastCloudAccountId = cloudAccountId
                    lastCloudToken = cloudToken
                    lastCloudRegion = safeRegion
                    activeMetaApiToken = cloudToken
                    activeMetaApiAccountId = cloudAccountId
                    activeMetaApiRegion = safeRegion
                    activeExnessSuffix = sanitizeExnessSuffix(creds.exnessSymbolSuffix)
                    exnessLiveFeedFlag = true
                    val serverLabel = info.server.ifBlank { info.broker.ifBlank { "MetaApi Cloud ($safeRegion)" } }
                    val msg = "Kết nối MetaApi Cloud thành công ($serverLabel) • Equity: ${PriceFormatter.formatUsdt(info.equity)} ${info.currency}"
                    AppResult.Success(msg to info.balance)
                }
                is AppResult.Failure -> {
                    cloudApiConnected = false
                    if (!bridgeConnected) exnessLiveFeedFlag = false
                    infoRes
                }
            }
        }

        if (env.isTestnet) {
            bridgeConnected = false
            cloudApiConnected = false
            return@withContext AppResult.Success(
                "MT5 Demo Engine (\$10,000 USD) đã sẵn sàng với dữ liệu Vàng (XAU/USD) & Forex trực tuyến (Swissquote Spot BBO + Binance WS)!" to 10000.0
            )
        }

        bridgeConnected = false
        cloudApiConnected = false
        AppResult.Failure(
            AppError.AuthError(
                errorCode = "MT5_IPC_-10003",
                technicalMessage = "Android cannot run Windows terminal64.exe directly (IPC -10003)",
                userMessage = "Android không chạy trực tiếp Windows terminal64.exe (IPC -10003). Có 2 cách kết nối thẳng tới Exness-MT5Real7 trên Android: (1) MetaApi Cloud Direct — nhập MetaApi Token + Account ID (không cần bật PC; lưu ý API Key từ Exness Personal Area là Partner/PA API không mở cổng đặt lệnh MT5 trực tiếp) HOẶC (2) nhập Exness PC/VPS Bridge URL. Bạn cũng có thể dùng ngay MT5 Demo Engine (\$10,000 USD).",
                autoFallbackToDemo = true
            )
        )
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
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        val cloudToken = creds.mt5ApiToken.trim()
        val cloudAccountId = creds.mt5AccountId.trim()

        if (!env.isTestnet) {
            if (bridgeUrl.isNotBlank()) {
                return@withContext sendBridgeOrder(
                    bridgeUrl = bridgeUrl,
                    symbol = canonical,
                    side = side,
                    lots = amount,
                    isClose = isClose,
                    exnessSuffix = creds.exnessSymbolSuffix
                )
            }
            if (cloudToken.isNotBlank() && cloudAccountId.isNotBlank()) {
                return@withContext if (isClose) {
                    closeMetaApiPositionBySymbolSide(creds, canonical, side)
                } else {
                    placeOrder(creds, canonical, side, amount)
                }
            }
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    errorCode = "MT5_IPC_-10003",
                    technicalMessage = "MT5 LIVE requires MetaApi Cloud Direct or active MT5 PC Bridge",
                    userMessage = "MT5 LIVE yêu cầu MetaApi Cloud Direct (Token + Account ID) hoặc MT5 PC Bridge đang hoạt động (IPC -10003). Đề xuất chuyển về MT5 Demo (\$10k).",
                    autoFallbackToDemo = true
                )
            )
        }

        val verb = if (isClose) "Đóng" else "Mở"
        AppResult.Success(
            "MT5 Demo Engine $verb ${side.id} ${PriceFormatter.formatAmount(amount, true)} Lot $canonical @ ${PriceFormatter.formatSmartPrice(livePrice)}"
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
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        if (bridgeUrl.isNotBlank()) {
            return@withContext sendBridgeModifySlTp(bridgeUrl, creds, canonical, side, stopLoss, takeProfit)
        }

        val cloudToken = creds.mt5ApiToken.trim()
        val cloudAccountId = creds.mt5AccountId.trim()
        if (cloudToken.isNotBlank() && cloudAccountId.isNotBlank()) {
            val openRes = fetchMetaApiOpenPositions(cloudToken, cloudAccountId, sanitizeMetaApiRegion(creds.mt5Region))
            val matched = openRes.getOrNull().orEmpty().firstOrNull {
                it.symbol.equals(canonical, ignoreCase = true) && it.side == side
            } ?: return@withContext AppResult.Success(Unit)
            return@withContext updatePositionSlTp(creds, matched.id, stopLoss, takeProfit)
        }

        AppResult.Success(Unit)
    }

    override fun getAvailableSymbols(): List<String> {
        val fromMapper = analysisEngine.mt5DefaultSymbols
        return if (fromMapper.isNotEmpty()) fromMapper else SEED_ANCHOR_PRICES.keys.toList()
    }

    override fun isLiveAccountConnected(creds: PlatformCredentials): Boolean {
        val normalizedBridge = normalizeBridgeUrl(creds.mt5BridgeUrl)
        val isBridgeLive = bridgeConnected && normalizedBridge.isNotBlank() && normalizedBridge == lastBridgeUrl
        val cleanToken = creds.mt5ApiToken.trim()
        val cleanAccountId = creds.mt5AccountId.trim()
        val safeRegion = sanitizeMetaApiRegion(creds.mt5Region)
        val isCloudLive = cloudApiConnected &&
            cleanToken.isNotBlank() &&
            cleanAccountId.isNotBlank() &&
            cleanAccountId == lastCloudAccountId &&
            cleanToken == lastCloudToken &&
            safeRegion == lastCloudRegion
        return isBridgeLive || isCloudLive
    }

    override fun getDiagnostics(
        creds: PlatformCredentials,
        demoBalanceUsd: Double
    ): Mt5Diagnostics {
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        val isBridgeLive = bridgeConnected && bridgeUrl.isNotBlank() && bridgeUrl == lastBridgeUrl
        val cleanToken = creds.mt5ApiToken.trim()
        val cleanAccountId = creds.mt5AccountId.trim()
        val safeRegion = sanitizeMetaApiRegion(creds.mt5Region)
        val isCloudLive = cloudApiConnected &&
            cleanToken.isNotBlank() &&
            cleanAccountId.isNotBlank() &&
            cleanAccountId == lastCloudAccountId &&
            cleanToken == lastCloudToken &&
            safeRegion == lastCloudRegion
        val exnessLive = isExnessLiveFeedActive()
        val suffix = sanitizeExnessSuffix(creds.exnessSymbolSuffix)
        val suffixDisplay = suffix.ifBlank { "Raw/Pro" }

        val feedLabel = when {
            isBridgeLive && exnessLive -> "Exness MT5 Bridge (0ms Live)"
            isCloudLive -> "MetaApi Cloud → Exness Real (Live)"
            isBridgeLive -> "MT5 PC Bridge ($bridgeUrl)"
            else -> "Swissquote Spot BBO + Binance WS (Realtime)"
        }

        return when {
            isBridgeLive -> Mt5Diagnostics(
                demoEngineAvailable = true,
                demoBalanceUsd = demoBalanceUsd,
                bridgeConnected = true,
                bridgeUrl = bridgeUrl,
                liveFeedSource = feedLabel,
                errorCode = 0,
                diagnosisVi = if (exnessLive) {
                    "Đang dùng dữ liệu nến & giá Exness MT5 Live ($suffixDisplay) qua Bridge $bridgeUrl."
                } else {
                    "Đã kết nối MT5 PC Bridge thành công tại $bridgeUrl. Có thể định tuyến lệnh trực tiếp sang MetaTrader 5 trên Windows."
                },
                exnessLiveFeedActive = exnessLive,
                exnessSymbolSuffix = suffix,
                hasCloudApiConnected = isCloudLive,
                cloudRegion = safeRegion
            )
            isCloudLive -> Mt5Diagnostics(
                demoEngineAvailable = true,
                demoBalanceUsd = demoBalanceUsd,
                bridgeConnected = false,
                bridgeUrl = bridgeUrl,
                liveFeedSource = feedLabel,
                errorCode = 0,
                diagnosisVi = "Đã kết nối trực tiếp MetaApi Cloud (Region: $safeRegion, Suffix: $suffixDisplay) tới tài khoản Exness MT5 Real — đặt lệnh & đọc nến 24/7 không cần bật máy tính Windows.",
                exnessLiveFeedActive = true,
                exnessSymbolSuffix = suffix,
                hasCloudApiConnected = true,
                cloudRegion = safeRegion
            )
            else -> Mt5Diagnostics(
                demoEngineAvailable = true,
                demoBalanceUsd = demoBalanceUsd,
                bridgeConnected = false,
                bridgeUrl = bridgeUrl,
                liveFeedSource = feedLabel,
                errorCode = -10003,
                diagnosisVi = "Android không chạy trực tiếp tiến trình Windows terminal64.exe (IPC -10003). Để giao dịch Exness-MT5Real7 trên Android: (1) nhập MetaApi Cloud Token + Account ID (không cần PC; lưu ý API Key từ Exness Personal Area là Partner/PA API, không mở cổng MT5 trực tiếp), hoặc (2) kết nối Exness PC/VPS Bridge. MT5 Demo Engine (\$10,000 USD) đã sẵn sàng với giá Swissquote Spot BBO & Binance WS trực tuyến.",
                exnessLiveFeedActive = false,
                exnessSymbolSuffix = suffix,
                hasCloudApiConnected = false,
                cloudRegion = safeRegion
            )
        }
    }

    suspend fun probeBridge(rawUrl: String): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val url = normalizeBridgeUrl(rawUrl)
        if (url.isBlank()) {
            bridgeConnected = false
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    errorCode = "MT5_BRIDGE_INVALID_URL",
                    technicalMessage = "Invalid MT5 Bridge URL",
                    userMessage = "Bridge URL không hợp lệ (cần bắt đầu bằng http:// hoặc https://).",
                    autoFallbackToDemo = true
                )
            )
        }
        return@withContext try {
            val req = Request.Builder()
                .url("$url/api/health")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    bridgeConnected = true
                    lastBridgeUrl = url
                    activeBridgeUrl = url
                    val bal = try {
                        val o = JSONObject(text)
                        if (o.optBoolean("mt5_exness_connected", o.optBoolean("mt5Connected", false))) {
                            exnessLiveFeedFlag = true
                        }
                        o.optDouble("balance", o.optDouble("equity", Double.NaN))
                            .takeIf { it.isFinite() && it >= 0.0 }
                    } catch (t: Throwable) {
                        logger.w(FEATURE, LAYER, "MT5 Bridge health JSON missing balance field", throwable = t)
                        null
                    }
                    AppResult.Success("Kết nối MT5 PC Bridge thành công ($url)!" to bal)
                } else {
                    bridgeConnected = false
                    if (!cloudApiConnected) exnessLiveFeedFlag = false
                    AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "MT5_BRIDGE_HTTP_${resp.code}",
                            technicalMessage = "MT5 Bridge responded HTTP ${resp.code}",
                            userMessage = "MT5 Bridge phản hồi HTTP ${resp.code}. Chuyển về MT5 Demo Engine (\$10,000 USD).",
                            autoFallbackToDemo = true
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            bridgeConnected = false
            if (!cloudApiConnected) exnessLiveFeedFlag = false
            logger.w(FEATURE, LAYER, "MT5 Bridge health check failed", context = mapOf("url" to url), throwable = t)
            AppResult.Failure(
                AppError.AuthError(
                    errorCode = "MT5_BRIDGE_UNREACHABLE",
                    technicalMessage = "Cannot reach MT5 Bridge ($url): ${t.message}",
                    userMessage = "Không thể kết nối MT5 Bridge ($url): ${t.message ?: "Timeout"}. Sử dụng MT5 Demo Engine (\$10,000 USD).",
                    cause = t,
                    autoFallbackToDemo = true
                )
            )
        }
    }

    private fun fetchSwissquoteSpotQuote(canonical: String, nowMs: Long): ExnessQuoteSnapshot? {
        val pair = SWISSQUOTE_INSTRUMENTS[canonical] ?: return null
        val cachedAt = swissquoteCacheMs[canonical] ?: 0L
        val cachedSnap = cachedExnessQuotes[canonical]
        if (cachedSnap != null && !cachedSnap.isLiveExness && (nowMs - cachedAt) < SWISSQUOTE_CACHE_TTL_MS) {
            return cachedSnap
        }
        return try {
            val url = "$SWISSQUOTE_BBO_BASE/${pair.first}/${pair.second}"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "Swissquote BBO HTTP ${resp.code}", context = mapOf("symbol" to canonical))
                    return null
                }
                val body = resp.body?.string().orEmpty()
                val parsed = parseSwissquoteBboResponse(body, canonical) ?: return null
                swissquoteCacheMs[canonical] = nowMs
                parsed
            }
        } catch (t: Throwable) {
            logger.d(
                FEATURE,
                LAYER,
                "Swissquote BBO unavailable; falling back",
                context = mapOf("symbol" to canonical, "err" to t.message)
            )
            null
        }
    }

    private suspend fun fetchLiveSpotTickForCandlePatch(canonical: String): Double? {
        val nowMs = System.currentTimeMillis()
        if (canonical in SWISSQUOTE_INSTRUMENTS) {
            val sq = fetchSwissquoteSpotQuote(canonical, nowMs)
            if (sq != null && isSwissquoteTimestampFresh(sq.timestampMs, nowMs)) {
                val mid = (sq.bid + sq.ask) / 2.0
                if (mid.isFinite() && mid > 0.0) {
                    lastSwissquoteFreshMs = nowMs
                    if (canonical == "XAU/USD") goldUsingPaxgFallbackFlag = false
                    cachedExnessQuotes[canonical] = sq
                    recordLivePrice(canonical, mid)
                    return mid
                }
            } else if (canonical == "XAU/USD") {
                goldUsingPaxgFallbackFlag = true
                val paxg = binanceFeed.fetchCurrentPrice(GOLD_BINANCE_PROXY, MarketMode.SPOT).getOrNull()
                if (paxg != null && paxg.isFinite() && paxg > 0.0) {
                    lastBinanceCryptoFreshMs = nowMs
                    recordLivePrice(canonical, paxg)
                    return paxg
                }
            }
        }
        return cachedPrices[canonical]?.takeIf { it.isFinite() && it > 0.0 }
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

    private fun fetchMetaApiAccountInfoInternal(
        token: String,
        accountId: String,
        region: String
    ): AppResult<MetaApiAccountInfo> {
        if (!isValidMetaApiAccountId(accountId)) {
            return AppResult.Failure(invalidMetaApiAccountIdError(accountId))
        }
        return try {
            val encAccId = URLEncoder.encode(accountId, "UTF-8")
            val url = "${metaApiClientBaseUrl(region)}/users/current/accounts/$encAccId/account-information"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("auth-token", token)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> {
                        val parsed = parseMetaApiAccountInfo(text)
                        if (parsed != null) {
                            AppResult.Success(parsed)
                        } else {
                            AppResult.Failure(
                                AppError.SerializationError(
                                    errorCode = "METAAPI_BAD_ACCOUNT_JSON",
                                    technicalMessage = "MetaApi account-information payload missing balance/equity",
                                    userMessage = "MetaApi Cloud trả về dữ liệu tài khoản không hợp lệ."
                                )
                            )
                        }
                    }
                    resp.code == 401 || resp.code == 403 -> AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "METAAPI_AUTH_${resp.code}",
                            technicalMessage = "MetaApi Cloud rejected auth-token with HTTP ${resp.code}",
                            userMessage = "MetaApi Cloud từ chối xác thực (HTTP ${resp.code}). Kiểm tra lại MetaApi Token & Account ID (lưu ý: API Key từ Exness Personal Area là Partner/PA API, không dùng được cho MetaApi).",
                            autoFallbackToDemo = true
                        )
                    )
                    resp.code == 404 -> AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "METAAPI_NOT_FOUND",
                            technicalMessage = "MetaApi account not found in region $region (HTTP 404)",
                            userMessage = "Không tìm thấy MetaApi Account ID tại vùng '$region' (HTTP 404). Kiểm tra lại Account ID và Region (london / singapore / new-york).",
                            autoFallbackToDemo = true
                        )
                    )
                    else -> AppResult.Failure(
                        AppError.AuthError(
                            errorCode = "METAAPI_HTTP_${resp.code}",
                            technicalMessage = "MetaApi Cloud account-information returned HTTP ${resp.code}",
                            userMessage = "MetaApi Cloud phản hồi HTTP ${resp.code}. Tạm thời chuyển về MT5 Demo Engine (\$10,000 USD).",
                            autoFallbackToDemo = true
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "MetaApi Cloud account-information request failed", context = mapOf("region" to region), throwable = t)
            AppResult.Failure(
                AppError.AuthError(
                    errorCode = "METAAPI_UNREACHABLE",
                    technicalMessage = "MetaApi Cloud unreachable ($region): ${t.message}",
                    userMessage = "Không thể kết nối MetaApi Cloud ($region): ${t.message ?: "Timeout"}. Sử dụng MT5 Demo Engine (\$10,000 USD).",
                    cause = t,
                    autoFallbackToDemo = true
                )
            )
        }
    }

    private fun fetchMetaApiCurrentPrice(
        token: String,
        accountId: String,
        region: String,
        canonical: String,
        exnessSuffix: String
    ): ExnessQuoteSnapshot? {
        if (!isValidMetaApiAccountId(accountId)) return null
        val candidates = buildBrokerSymbolCandidates(canonical, exnessSuffix)
        val encAccId = URLEncoder.encode(accountId, "UTF-8")
        val baseUrl = metaApiClientBaseUrl(region)
        for (brokerSym in candidates) {
            try {
                val encSym = URLEncoder.encode(brokerSym, "UTF-8")
                val req = Request.Builder()
                    .url("$baseUrl/users/current/accounts/$encAccId/symbols/$encSym/current-price")
                    .header("Accept", "application/json")
                    .header("auth-token", token)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val snap = parseMetaApiCurrentPrice(body, canonical)
                        if (snap != null) return snap
                    } else if (resp.code == 401 || resp.code == 403) {
                        cloudApiConnected = false
                        if (!bridgeConnected) exnessLiveFeedFlag = false
                        logger.w(FEATURE, LAYER, "MetaApi Cloud current-price rejected HTTP ${resp.code}", context = mapOf("symbol" to canonical, "region" to region))
                        return null
                    } else if (resp.code != 404) {
                        logger.d(FEATURE, LAYER, "MetaApi Cloud current-price HTTP ${resp.code}", context = mapOf("symbol" to brokerSym))
                        return null
                    }
                }
            } catch (t: Throwable) {
                logger.d(FEATURE, LAYER, "MetaApi Cloud current-price error", context = mapOf("symbol" to canonical, "err" to t.message))
                return null
            }
        }
        return null
    }

    private fun fetchMetaApiCandles(
        token: String,
        accountId: String,
        region: String,
        canonical: String,
        timeframe: String,
        limit: Int,
        exnessSuffix: String
    ): List<Candle> {
        if (!isValidMetaApiAccountId(accountId)) return emptyList()
        val candidates = buildBrokerSymbolCandidates(canonical, exnessSuffix)
        val encAccId = URLEncoder.encode(accountId, "UTF-8")
        val metaTf = mapMetaApiTimeframe(timeframe)
        val baseUrl = metaApiMarketDataBaseUrl(region)
        for (brokerSym in candidates) {
            try {
                val encSym = URLEncoder.encode(brokerSym, "UTF-8")
                val url = "$baseUrl/users/current/accounts/$encAccId/historical-market-data/symbols/$encSym/timeframes/$metaTf/candles?limit=$limit"
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("auth-token", token)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val parsed = parseMetaApiCandles(resp.body?.string().orEmpty())
                        if (parsed.isNotEmpty()) return parsed
                    } else if (resp.code == 401 || resp.code == 403) {
                        cloudApiConnected = false
                        if (!bridgeConnected) exnessLiveFeedFlag = false
                        logger.w(FEATURE, LAYER, "MetaApi Cloud candles rejected HTTP ${resp.code}", context = mapOf("symbol" to canonical, "region" to region))
                        return emptyList()
                    } else if (resp.code != 404) {
                        logger.d(FEATURE, LAYER, "MetaApi Cloud candles HTTP ${resp.code}", context = mapOf("symbol" to brokerSym))
                        return emptyList()
                    }
                }
            } catch (t: Throwable) {
                logger.d(FEATURE, LAYER, "MetaApi Cloud candles request failed", context = mapOf("symbol" to canonical, "err" to t.message))
                return emptyList()
            }
        }
        return emptyList()
    }

    private fun fetchMetaApiOpenPositions(
        token: String,
        accountId: String,
        region: String
    ): AppResult<List<PositionItem>> {
        if (!isValidMetaApiAccountId(accountId)) return AppResult.Success(emptyList())
        return try {
            val encAccId = URLEncoder.encode(accountId, "UTF-8")
            val req = Request.Builder()
                .url("${metaApiClientBaseUrl(region)}/users/current/accounts/$encAccId/positions")
                .header("Accept", "application/json")
                .header("auth-token", token)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 401 || resp.code == 403) {
                        cloudApiConnected = false
                        if (!bridgeConnected) exnessLiveFeedFlag = false
                    }
                    logger.d(FEATURE, LAYER, "MetaApi Cloud positions HTTP ${resp.code}", context = mapOf("region" to region))
                    return AppResult.Success(emptyList())
                }
                cloudApiConnected = true
                lastCloudAccountId = accountId
                lastCloudToken = token
                lastCloudRegion = region
                exnessLiveFeedFlag = true
                AppResult.Success(parseMetaApiPositions(resp.body?.string().orEmpty()))
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed syncing MetaApi Cloud positions", context = mapOf("region" to region), throwable = t)
            AppResult.Success(emptyList())
        }
    }

    private suspend fun closeMetaApiPositionBySymbolSide(
        creds: PlatformCredentials,
        canonical: String,
        side: TradeSide
    ): AppResult<String> {
        val token = creds.mt5ApiToken.trim()
        val accountId = creds.mt5AccountId.trim()
        val region = sanitizeMetaApiRegion(creds.mt5Region)
        val openPositions = fetchMetaApiOpenPositions(token, accountId, region).getOrNull().orEmpty()
        val matched = openPositions.firstOrNull {
            it.symbol.equals(canonical, ignoreCase = true) && it.side == side
        }
        if (matched != null) {
            return closePosition(creds, matched.id)
        }
        val brokerSym = resolveBrokerSymbol(canonical, creds.exnessSymbolSuffix)
        val payload = JSONObject().apply {
            put("actionType", "POSITIONS_CLOSE_SYMBOL")
            put("symbol", brokerSym)
        }
        return executeMetaApiTrade(token, accountId, region, payload, "MetaApi Cloud đã đóng lệnh $canonical")
    }

    private fun executeMetaApiTrade(
        token: String,
        accountId: String,
        region: String,
        payload: JSONObject,
        successMessage: String
    ): AppResult<String> {
        if (!isValidMetaApiAccountId(accountId)) {
            return AppResult.Failure(invalidMetaApiAccountIdError(accountId))
        }
        return try {
            val encAccId = URLEncoder.encode(accountId, "UTF-8")
            val req = Request.Builder()
                .url("${metaApiClientBaseUrl(region)}/users/current/accounts/$encAccId/trade")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .header("Accept", "application/json")
                .header("auth-token", token)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    cloudApiConnected = true
                    lastCloudAccountId = accountId
                    lastCloudToken = token
                    lastCloudRegion = region
                    exnessLiveFeedFlag = true
                    AppResult.Success(successMessage)
                } else {
                    if (resp.code == 401 || resp.code == 403) {
                        cloudApiConnected = false
                        if (!bridgeConnected) exnessLiveFeedFlag = false
                    }
                    AppResult.Failure(
                        AppError.BotExecutionError(
                            errorCode = "METAAPI_TRADE_HTTP_${resp.code}",
                            technicalMessage = "MetaApi trade rejected HTTP ${resp.code}: ${text.take(160)}",
                            userMessage = "MetaApi Cloud từ chối lệnh (HTTP ${resp.code}): ${text.take(120)}"
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            logger.e(FEATURE, LAYER, "MetaApi Cloud trade execution failed", context = mapOf("region" to region), throwable = t)
            AppResult.Failure(
                AppError.BotExecutionError(
                    errorCode = "METAAPI_TRADE_NET_ERROR",
                    technicalMessage = "MetaApi Cloud trade network error: ${t.message}",
                    userMessage = "Mất kết nối MetaApi Cloud khi gửi lệnh: ${t.message ?: "Network error"}",
                    cause = t
                )
            )
        }
    }

    private fun buildBrokerSymbolCandidates(canonical: String, exnessSuffix: String): List<String> {
        val primary = resolveBrokerSymbol(canonical, exnessSuffix)
        val plain = canonical.replace("/", "")
        return if (primary.equals(plain, ignoreCase = false)) listOf(primary) else listOf(primary, plain)
    }

    private fun fetchBridgeOpenPositions(bridgeUrl: String): AppResult<List<PositionItem>> {
        return try {
            val req = Request.Builder()
                .url("$bridgeUrl/api/positions")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "MT5 Bridge positions endpoint returned HTTP ${resp.code}")
                    return AppResult.Success(emptyList())
                }
                val text = resp.body?.string().orEmpty().trim()
                if (!text.startsWith("[")) return AppResult.Success(emptyList())
                val arr = JSONArray(text)
                val out = ArrayList<PositionItem>()
                val nowMs = System.currentTimeMillis()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val canonical = analysisEngine.normalizeSymbol(o.optString("symbol", ""), TradingPlatform.MT5)
                    val amount = o.optDouble("volume", o.optDouble("amount", 0.0))
                    val entry = o.optDouble("entryPrice", o.optDouble("price_open", 0.0))
                    if (canonical.isBlank() || amount <= 0.0 || entry <= 0.0) continue
                    val mark = o.optDouble("markPrice", o.optDouble("price_current", entry)).takeIf { it > 0.0 } ?: entry
                    val side = TradeSide.fromId(o.optString("side", "LONG"))
                    val econ = analysisEngine.resolveUnitEconomics(canonical, mark, TradingPlatform.MT5, usdJpyRate)
                    val lev = o.optInt("leverage", 100).coerceIn(1, 500)
                    val notional = amount * econ.marginPerUnit
                    val rawOpenTimeStr = o.optString("openTime", "")
                        .ifBlank { o.optString("time_open", "") }
                        .ifBlank { o.optString("entryTime", "") }
                        .trim()
                    val rawOpenEpoch = o.optLong("time", o.optLong("openTimestamp", 0L))
                    val convertedFromStr = if (rawOpenTimeStr.isNotBlank()) {
                        analysisEngine.convertMt5OpenTimeToVn(rawOpenTimeStr)
                    } else {
                        null
                    }
                    val resolvedOpenTsMs = when {
                        convertedFromStr != null -> convertedFromStr.utcEpochMs
                        rawOpenEpoch > 0L -> if (rawOpenEpoch < 10_000_000_000L) rawOpenEpoch * 1000L else rawOpenEpoch
                        else -> nowMs
                    }
                    val resolvedEntryTime = convertedFromStr?.vnShortText
                        ?: analysisEngine.formatVietnamTime(resolvedOpenTsMs, "dd/MM HH:mm:ss")
                            .ifBlank { SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date(resolvedOpenTsMs)) }
                    out.add(
                        PositionItem(
                            id = "exch_mt5_${o.optString("ticket", "$i")}",
                            symbol = canonical,
                            side = side,
                            marketMode = MarketMode.FUTURES,
                            leverage = lev,
                            amount = amount,
                            entryPrice = entry,
                            markPrice = mark,
                            liqPrice = 0.0,
                            stopLoss = o.optDouble("sl", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                            initialStopLoss = o.optDouble("sl", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                            tp1Price = 0.0,
                            takeProfit = o.optDouble("tp", 0.0).takeIf { it.isFinite() && it > 0.0 } ?: 0.0,
                            tp3Price = 0.0,
                            marginUsed = notional / lev,
                            notionalValue = notional,
                            contractSize = econ.contractSize,
                            valuePerPoint = econ.valuePerPoint,
                            quoteCurrency = "USD",
                            isLotUnit = true,
                            entryOrderId = "MT5_BRIDGE",
                            entryTime = resolvedEntryTime,
                            entryTimestampMs = resolvedOpenTsMs,
                            syncedFromExchange = true
                        )
                    )
                }
                AppResult.Success(out)
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed syncing MT5 Bridge positions", throwable = t)
            AppResult.Success(emptyList())
        }
    }

    private fun sendBridgeModifySlTp(
        bridgeUrl: String,
        creds: PlatformCredentials,
        canonical: String,
        side: TradeSide,
        stopLoss: Double,
        takeProfit: Double
    ): AppResult<Unit> {
        return try {
            val payload = JSONObject().apply {
                put("symbol", canonical)
                put("side", side.id)
                put("sl", if (stopLoss.isFinite() && stopLoss > 0.0) stopLoss else 0.0)
                put("tp", if (takeProfit.isFinite() && takeProfit > 0.0) takeProfit else 0.0)
                put("suffix", sanitizeExnessSuffix(creds.exnessSymbolSuffix))
            }.toString()
            val req = Request.Builder()
                .url("$bridgeUrl/api/mt5/modify_sltp")
                .post(payload.toRequestBody(JSON_MEDIA))
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    bridgeConnected = true
                    lastBridgeUrl = bridgeUrl
                    AppResult.Success(Unit)
                } else {
                    AppResult.Failure(
                        AppError.BotExecutionError(
                            technicalMessage = "MT5 Bridge modify_sltp rejected HTTP ${resp.code}: ${text.take(120)}",
                            userMessage = "MT5 Bridge từ chối đồng bộ SL/TP (HTTP ${resp.code}): ${text.take(120)}"
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed syncing SL/TP to MT5 Bridge for $canonical", throwable = t)
            AppResult.Failure(
                AppError.NetworkError(
                    technicalMessage = "MT5 Bridge modify_sltp error: ${t.message}",
                    userMessage = "Không thể đồng bộ SL/TP tới MT5 Bridge: ${t.message ?: "Network error"}",
                    cause = t
                )
            )
        }
    }

    private fun sendBridgeOrder(
        bridgeUrl: String,
        symbol: String,
        side: TradeSide,
        lots: Double,
        isClose: Boolean,
        exnessSuffix: String = ""
    ): AppResult<String> {
        return try {
            val endpoint = if (isClose) "$bridgeUrl/api/trade/close" else "$bridgeUrl/api/trade/open"
            val payload = JSONObject().apply {
                put("symbol", symbol)
                put("side", side.id)
                put("amount", lots)
                put("platform", "MT5")
                val cleanSuffix = sanitizeExnessSuffix(exnessSuffix)
                if (cleanSuffix.isNotBlank()) {
                    put("suffix", cleanSuffix)
                }
            }.toString()
            val req = Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody(JSON_MEDIA))
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    bridgeConnected = true
                    lastBridgeUrl = bridgeUrl
                    AppResult.Success("MT5 Bridge khớp lệnh $symbol (${side.id} $lots Lot)")
                } else {
                    AppResult.Failure(
                        AppError.BotExecutionError(
                            technicalMessage = "MT5 Bridge rejected order HTTP ${resp.code}: ${text.take(120)}",
                            userMessage = "MT5 Bridge từ chối lệnh (HTTP ${resp.code}): ${text.take(120)}"
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            bridgeConnected = false
            logger.e(FEATURE, LAYER, "Lost connection to MT5 Bridge during order execution", throwable = t)
            AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "MT5 Bridge network error: ${t.message}",
                    userMessage = "Mất kết nối MT5 Bridge: ${t.message ?: "Network error"}",
                    cause = t
                )
            )
        }
    }

    private fun fetchExnessBridgeCandles(
        bridgeUrl: String,
        canonical: String,
        timeframe: String,
        limit: Int,
        exnessSuffix: String
    ): List<Candle> {
        return try {
            val encSym = URLEncoder.encode(canonical, "UTF-8")
            val encTf = URLEncoder.encode(timeframe.trim().lowercase(Locale.US), "UTF-8")
            val encSuffix = URLEncoder.encode(sanitizeExnessSuffix(exnessSuffix), "UTF-8")
            val url = "$bridgeUrl/api/mt5/candles?symbol=$encSym&timeframe=$encTf&limit=$limit&suffix=$encSuffix"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "Exness MT5 Bridge candles HTTP ${resp.code}", context = mapOf("symbol" to canonical))
                    return emptyList()
                }
                val text = resp.body?.string().orEmpty().trim()
                val arr: JSONArray = when {
                    text.startsWith("[") -> JSONArray(text)
                    text.startsWith("{") -> {
                        val obj = JSONObject(text)
                        obj.optJSONArray("candles")
                            ?: obj.optJSONArray("data")
                            ?: return emptyList()
                    }
                    else -> return emptyList()
                }
                val out = ArrayList<Candle>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawTs = o.optLong(
                        "time",
                        o.optLong("t", o.optLong("timestampMs", o.optLong("timestamp", 0L)))
                    )
                    if (rawTs <= 0L) continue
                    val tsMs = if (rawTs < 10_000_000_000L) rawTs * 1000L else rawTs
                    val open = optFiniteField(o, "open", "o") ?: continue
                    val high = optFiniteField(o, "high", "h") ?: continue
                    val low = optFiniteField(o, "low", "l") ?: continue
                    val close = optFiniteField(o, "close", "c") ?: continue
                    if (open <= 0.0 || high <= 0.0 || low <= 0.0 || close <= 0.0) continue
                    val vol = (optFiniteField(o, "volume", "v")
                        ?: optFiniteField(o, "tick_volume", "real_volume")
                        ?: 100.0).coerceAtLeast(0.0)
                    out.add(
                        Candle(
                            timestampMs = tsMs,
                            open = open,
                            high = max(high, max(open, close)),
                            low = min(low, min(open, close)),
                            close = close,
                            volume = if (vol > 0.0) vol else 100.0
                        )
                    )
                }
                out
            }
        } catch (t: Throwable) {
            logger.d(
                FEATURE,
                LAYER,
                "Exness MT5 Bridge candles unreachable; falling back to spot/proxy/Yahoo",
                context = mapOf("symbol" to canonical, "err" to t.message)
            )
            emptyList()
        }
    }

    private fun fetchExnessBridgePrice(
        bridgeUrl: String,
        canonical: String,
        exnessSuffix: String
    ): Double? {
        return try {
            val encSym = URLEncoder.encode(canonical, "UTF-8")
            val encSuffix = URLEncoder.encode(sanitizeExnessSuffix(exnessSuffix), "UTF-8")
            val url = "$bridgeUrl/api/mt5/tickers?symbol=$encSym&suffix=$encSuffix"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "Exness MT5 Bridge ticker HTTP ${resp.code}", context = mapOf("symbol" to canonical))
                    return null
                }
                val text = resp.body?.string().orEmpty().trim()
                val obj: JSONObject? = when {
                    text.startsWith("{") -> {
                        val root = JSONObject(text)
                        val nestedArr = root.optJSONArray("tickers") ?: root.optJSONArray("data")
                        if (nestedArr != null && nestedArr.length() > 0) {
                            findMatchingTickerObject(nestedArr, canonical, exnessSuffix)
                        } else {
                            root.optJSONObject("ticker") ?: root
                        }
                    }
                    text.startsWith("[") -> {
                        val arr = JSONArray(text)
                        if (arr.length() > 0) findMatchingTickerObject(arr, canonical, exnessSuffix) else null
                    }
                    else -> null
                }
                if (obj == null) return null
                val price = optFiniteField(obj, "price", "bid")
                    ?: optFiniteField(obj, "last", "close")
                    ?: optFiniteField(obj, "ask", "mark")
                if (price != null && price > 0.0) {
                    val bid = optFiniteField(obj, "bid", "price")?.takeIf { it > 0.0 } ?: price
                    val ask = optFiniteField(obj, "ask", "mark")?.takeIf { it > 0.0 } ?: price
                    val computedSpread = if (bid > 0.0 && ask > 0.0) max(0.0, ask - bid) else 0.0
                    val rawSpread = optFiniteField(obj, "spread", "spreadPrice")?.takeIf { it >= 0.0 }
                    val spread = rawSpread?.takeIf { it > 0.0 || computedSpread == 0.0 } ?: computedSpread
                    cachedExnessQuotes[canonical] = ExnessQuoteSnapshot(
                        symbol = canonical,
                        bid = bid,
                        ask = ask,
                        spread = spread,
                        timestampMs = System.currentTimeMillis(),
                        isLiveExness = true
                    )
                    optFiniteField(obj, "change24h", "changePct")?.let { chg ->
                        cachedChanges[canonical] = chg
                    }
                    optFiniteField(obj, "high24h", "high")?.takeIf { it > 0.0 }?.let { hi ->
                        cachedHighs[canonical] = hi
                    }
                    optFiniteField(obj, "low24h", "low")?.takeIf { it > 0.0 }?.let { lo ->
                        cachedLows[canonical] = lo
                    }
                    price
                } else {
                    null
                }
            }
        } catch (t: Throwable) {
            logger.d(
                FEATURE,
                LAYER,
                "Exness MT5 Bridge ticker unreachable; falling back to spot/proxy/Yahoo",
                context = mapOf("symbol" to canonical, "err" to t.message)
            )
            null
        }
    }

    private fun findMatchingTickerObject(
        arr: JSONArray,
        canonical: String,
        exnessSuffix: String
    ): JSONObject? {
        if (arr.length() == 0) return null
        val rawNoSlash = canonical.replace("/", "").uppercase(Locale.US)
        val rawWithSuffix = if (exnessSuffix.isNotBlank()) {
            (rawNoSlash + exnessSuffix.trim()).uppercase(Locale.US)
        } else {
            rawNoSlash
        }
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val itemSym = item.optString("symbol", "").ifBlank { item.optString("canonical", "") }.trim()
            if (itemSym.isBlank()) continue
            val itemUpper = itemSym.uppercase(Locale.US)
            val itemNorm = analysisEngine.normalizeSymbol(itemSym, TradingPlatform.MT5)
            if (itemNorm.equals(canonical, ignoreCase = true) ||
                itemUpper == rawNoSlash ||
                itemUpper == rawWithSuffix
            ) {
                return item
            }
        }
        return if (arr.length() == 1) arr.optJSONObject(0) else null
    }

    private fun optFiniteField(obj: JSONObject, primary: String, secondary: String): Double? {
        val v1 = obj.optDouble(primary, Double.NaN)
        if (v1.isFinite()) return v1
        val v2 = obj.optDouble(secondary, Double.NaN)
        return if (v2.isFinite()) v2 else null
    }

    private fun fetchYahooQuotePrice(canonical: String, yahooTicker: String): Double {
        val nowMs = System.currentTimeMillis()
        if (nowMs < yahooRateLimitUntilMs) return 0.0
        return try {
            val encoded = URLEncoder.encode(yahooTicker, "UTF-8")
            val url = "https://query1.finance.yahoo.com/v8/finance/chart/$encoded?interval=5m&range=1d"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    yahooRateLimitUntilMs = nowMs + YAHOO_429_COOLDOWN_MS
                    logger.w(FEATURE, LAYER, "Yahoo Finance rate-limited (HTTP 429); backing off 60s", context = mapOf("ticker" to yahooTicker))
                    return 0.0
                }
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "Yahoo quote HTTP ${resp.code}", context = mapOf("ticker" to yahooTicker))
                    return 0.0
                }
                val body = resp.body?.string() ?: return 0.0
                val result = JSONObject(body)
                    .optJSONObject("chart")
                    ?.optJSONArray("result")
                    ?.optJSONObject(0) ?: return 0.0
                val meta = result.optJSONObject("meta") ?: return 0.0
                val price = meta.optDouble("regularMarketPrice", 0.0)
                val prevClose = meta.optDouble("chartPreviousClose", price)
                val dayHigh = meta.optDouble("regularMarketDayHigh", price)
                val dayLow = meta.optDouble("regularMarketDayLow", price)
                if (price.isFinite() && price > 0.0) {
                    if (prevClose > 0.0) {
                        cachedChanges[canonical] = ((price - prevClose) / prevClose) * 100.0
                    }
                    if (dayHigh > 0.0) cachedHighs[canonical] = dayHigh
                    if (dayLow > 0.0) cachedLows[canonical] = dayLow
                    return price
                }
                0.0
            }
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Yahoo quote fetch failed", context = mapOf("ticker" to yahooTicker, "err" to t.message))
            0.0
        }
    }

    private fun fetchYahooCandles(
        canonical: String,
        yahooTicker: String,
        timeframe: String,
        limit: Int
    ): List<Candle> {
        val nowMs = System.currentTimeMillis()
        if (nowMs < yahooRateLimitUntilMs) return emptyList()

        val tf = timeframe.trim().lowercase(Locale.US)
        val aggregate4h = tf == "4h"
        val (interval, range) = when (tf) {
            "1m" -> "1m" to "1d"
            "5m" -> "5m" to "5d"
            "15m" -> "15m" to "5d"
            "30m" -> "30m" to "1mo"
            "1h" -> "60m" to "1mo"
            "4h" -> "60m" to "3mo"
            "1d" -> "1d" to "1y"
            else -> "60m" to "3mo"
        }

        return try {
            val encoded = URLEncoder.encode(yahooTicker, "UTF-8")
            val url = "https://query1.finance.yahoo.com/v8/finance/chart/$encoded?interval=$interval&range=$range"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    yahooRateLimitUntilMs = nowMs + YAHOO_429_COOLDOWN_MS
                    logger.w(FEATURE, LAYER, "Yahoo Finance candles rate-limited (HTTP 429); backing off 60s", context = mapOf("ticker" to yahooTicker))
                    return emptyList()
                }
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "Yahoo candles HTTP ${resp.code}", context = mapOf("ticker" to yahooTicker))
                    return emptyList()
                }
                val body = resp.body?.string() ?: return emptyList()
                val result = JSONObject(body)
                    .optJSONObject("chart")
                    ?.optJSONArray("result")
                    ?.optJSONObject(0) ?: return emptyList()

                val timestamps = result.optJSONArray("timestamp") ?: return emptyList()
                val quote = result.optJSONObject("indicators")
                    ?.optJSONArray("quote")
                    ?.optJSONObject(0) ?: return emptyList()

                val opens = quote.optJSONArray("open") ?: return emptyList()
                val highs = quote.optJSONArray("high") ?: return emptyList()
                val lows = quote.optJSONArray("low") ?: return emptyList()
                val closes = quote.optJSONArray("close") ?: return emptyList()
                val vols = quote.optJSONArray("volume")

                val rawCandles = ArrayList<Candle>(timestamps.length())
                for (i in 0 until timestamps.length()) {
                    val tsSec = timestamps.optLong(i, 0L)
                    if (tsSec <= 0L) continue
                    val o = optFiniteDouble(opens, i) ?: continue
                    val h = optFiniteDouble(highs, i) ?: continue
                    val l = optFiniteDouble(lows, i) ?: continue
                    val c = optFiniteDouble(closes, i) ?: continue
                    if (c <= 0.0 || o <= 0.0) continue
                    val v = optFiniteDouble(vols, i)?.coerceAtLeast(0.0) ?: 1000.0
                    rawCandles.add(
                        Candle(
                            timestampMs = tsSec * 1000L,
                            open = o,
                            high = max(h, max(o, c)),
                            low = min(l, min(o, c)),
                            close = c,
                            volume = if (v > 0.0) v else 1000.0
                        )
                    )
                }

                val processed = if (aggregate4h) aggregateCandles(rawCandles, 4) else rawCandles
                if (processed.size > limit) processed.takeLast(limit) else processed
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Yahoo candles fetch failed for $canonical", throwable = t)
            emptyList()
        }
    }

    private fun aggregateCandles(source: List<Candle>, bucketSize: Int): List<Candle> {
        if (source.isEmpty() || bucketSize <= 1) return source
        val out = ArrayList<Candle>((source.size + bucketSize - 1) / bucketSize)
        var i = 0
        while (i < source.size) {
            val end = min(i + bucketSize, source.size)
            val first = source[i]
            val last = source[end - 1]
            var hi = first.high
            var lo = first.low
            var vol = 0.0
            for (j in i until end) {
                hi = max(hi, source[j].high)
                lo = min(lo, source[j].low)
                vol += source[j].volume
            }
            out.add(
                Candle(
                    timestampMs = first.timestampMs,
                    open = first.open,
                    high = hi,
                    low = lo,
                    close = last.close,
                    volume = vol
                )
            )
            i = end
        }
        return out
    }

    private fun generateDeterministicCandles(
        canonical: String,
        timeframe: String,
        limit: Int
    ): List<Candle>? {
        val anchor = cachedPrices[canonical]?.takeIf { it.isFinite() && it > 0.0 }
            ?: SEED_ANCHOR_PRICES[canonical]
            ?: return null
        val volPct = SEED_VOLATILITY_PCT[canonical] ?: 0.0025
        val stepMs = timeframeToMs(timeframe)
        val now = System.currentTimeMillis()
        val alignedEnd = (now / stepMs) * stepMs
        val startTs = alignedEnd - (limit - 1).toLong() * stepMs

        val seed = abs(canonical.hashCode().toLong()) + 31L
        var price = anchor * 0.985
        val list = ArrayList<Candle>(limit)
        for (i in 0 until limit) {
            val t = i.toDouble()
            val wave1 = sin((t + (seed % 17)) * 0.14) * volPct * 0.65
            val wave2 = sin((t + (seed % 29)) * 0.43) * volPct * 0.45
            val meanRevert = ((anchor - price) / anchor) * 0.05
            val deltaPct = wave1 + wave2 + meanRevert
            val open = price
            val close = (open * (1.0 + deltaPct)).coerceAtLeast(anchor * 0.5)
            val wickUp = abs(sin((t + seed) * 0.71)) * volPct * 0.75 * max(open, close)
            val wickDn = abs(sin((t + seed) * 0.93)) * volPct * 0.75 * min(open, close)
            val high = max(open, close) + wickUp
            val low = (min(open, close) - wickDn).coerceAtLeast(anchor * 0.45)
            val volume = 1200.0 + abs(sin((t + seed) * 0.37)) * 2800.0
            list.add(
                Candle(
                    timestampMs = startTs + i * stepMs,
                    open = PriceFormatter.roundPrice(canonical, open),
                    high = PriceFormatter.roundPrice(canonical, high),
                    low = PriceFormatter.roundPrice(canonical, low),
                    close = PriceFormatter.roundPrice(canonical, close),
                    volume = volume
                )
            )
            price = close
        }
        return list
    }

    private fun updatePriceCacheFromCandles(canonical: String, candles: List<Candle>) {
        if (candles.isEmpty()) return
        val last = candles.last()
        recordLivePrice(canonical, last.close)
        val lookback = candles.takeLast(min(24, candles.size))
        val firstClose = lookback.first().open.takeIf { it > 0.0 } ?: last.close
        cachedChanges[canonical] = ((last.close - firstClose) / firstClose) * 100.0
        cachedHighs[canonical] = lookback.maxOf { it.high }
        cachedLows[canonical] = lookback.minOf { it.low }
    }

    private fun recordLivePrice(canonical: String, price: Double) {
        if (!price.isFinite() || price <= 0.0) return
        cachedPrices[canonical] = price
        if (canonical == "USD/JPY" && price in 80.0..240.0) {
            usdJpyRate = price
        }
    }

    private fun classifyMt5Tier(canonical: String): Pair<Int, String> = when {
        canonical == "XAU/USD" || canonical == "XAG/USD" -> 1 to "Kim Loại Quý"
        canonical == "EUR/USD" || canonical == "GBP/USD" || canonical == "USD/JPY" -> 1 to "Forex Major"
        canonical == "US30" || canonical == "NAS100" || canonical == "SPX500" -> 2 to "Chỉ Số Mỹ"
        canonical == "WTI/USD" -> 2 to "Năng Lượng"
        canonical in BINANCE_CRYPTO_MAP -> 2 to "Crypto CFD"
        else -> 3 to "Forex Cross"
    }

    private fun invalidMetaApiAccountIdError(rawAccountId: String): AppError.ValidationError =
        AppError.ValidationError(
            errorCode = "METAAPI_INVALID_ACCOUNT_ID",
            technicalMessage = "Invalid MetaApi Account ID format: '${rawAccountId.take(32)}'",
            userMessage = "MetaApi Account ID không hợp lệ (chỉ cho phép 4-64 ký tự chữ, số, '-' hoặc '_')."
        )

    private fun unknownSymbolError(rawSymbol: String, canonical: String): AppError.ValidationError =
        AppError.ValidationError(
            errorCode = "MT5_UNKNOWN_SYMBOL",
            technicalMessage = "Unrecognized or non-MT5 symbol rejected: raw='$rawSymbol' canonical='$canonical'",
            userMessage = "Mã $rawSymbol không thuộc danh mục MetaTrader 5 (từ chối định giá giả)."
        )

    private fun parseIsoOrEpochMs(raw: Any?): Long? {
        if (raw == null || raw == JSONObject.NULL) return null
        if (raw is Number) {
            val v = raw.toLong()
            if (v <= 0L) return null
            return if (v < 10_000_000_000L) v * 1000L else v
        }
        val str = raw.toString().trim()
        if (str.isEmpty()) return null
        str.toLongOrNull()?.let { numeric ->
            if (numeric > 0L) return if (numeric < 10_000_000_000L) numeric * 1000L else numeric
        }
        val normalizedIso = str
            .replace("+00:00", "Z")
            .replace(Regex("""\.(\d{3})\d+Z$"""), ".$1Z")
        val utc = TimeZone.getTimeZone("UTC")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss.SSS",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = utc
                    isLenient = false
                }
                val parsed = fmt.parse(normalizedIso)
                if (parsed != null && parsed.time > 0L) return parsed.time
            } catch (t: Throwable) {
                if (pattern == patterns.last()) {
                    logger.d(FEATURE, LAYER, "Unrecognized MT5 timestamp format", context = mapOf("raw" to str.take(32), "err" to t.message))
                }
            }
        }
        return null
    }

    private fun normalizeBridgeUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
    }

    private fun timeframeToMs(tf: String): Long = when (tf.trim().lowercase(Locale.US)) {
        "1m" -> 60_000L
        "5m" -> 5 * 60_000L
        "15m" -> 15 * 60_000L
        "30m" -> 30 * 60_000L
        "1h" -> 60 * 60_000L
        "4h" -> 4 * 60 * 60_000L
        "1d" -> 24 * 60 * 60_000L
        else -> 4 * 60 * 60_000L
    }

    private fun optFiniteDouble(arr: JSONArray?, index: Int): Double? {
        if (arr == null || arr.isNull(index)) return null
        val v = arr.optDouble(index, Double.NaN)
        return if (v.isFinite()) v else null
    }
}
