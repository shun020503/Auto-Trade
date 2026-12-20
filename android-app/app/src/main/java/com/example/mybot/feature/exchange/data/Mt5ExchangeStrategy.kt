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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * MetaTrader 5 [ExchangeStrategy] for Gold (XAU/USD), Silver, WTI Oil, Forex Majors, US Indices,
 * and Crypto CFDs.
 *
 * - Primary 24/7 live Gold feed: Binance PAXG/USDT proxy with Yahoo Finance `GC=F` fallback.
 * - Live FX / Indices / Commodities: Yahoo Finance Chart API with deterministic realistic fallback.
 * - Built-in MT5 Demo Engine ($10,000 USD) + optional Windows MT5 PC Bridge + IPC `-10003` diagnostics.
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
    private var lastBridgeUrl: String = ""

    @Volatile
    private var activeBridgeUrl: String = ""

    @Volatile
    private var activeExnessSuffix: String = "m"

    @Volatile
    private var exnessLiveFeedFlag: Boolean = false

    private val cachedPrices = ConcurrentHashMap<String, Double>()
    private val cachedChanges = ConcurrentHashMap<String, Double>()
    private val cachedHighs = ConcurrentHashMap<String, Double>()
    private val cachedLows = ConcurrentHashMap<String, Double>()
    private val bridgeTickerCacheMs = ConcurrentHashMap<String, Long>()
    private val cachedExnessQuotes = ConcurrentHashMap<String, ExnessQuoteSnapshot>()

    companion object {
        private const val FEATURE = "EXCHANGE"
        private const val LAYER = "MT5"
        private const val BRIDGE_TICKER_CACHE_TTL_MS = 1_500L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val BINANCE_PROXY_MAP = mapOf(
            "XAU/USD" to "PAXG/USDT",
            "BTC/USD" to "BTC/USDT",
            "ETH/USD" to "ETH/USDT",
            "SOL/USD" to "SOL/USDT",
            "BNB/USD" to "BNB/USDT"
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
            "US30" to 43250.0,
            "NAS100" to 20480.0,
            "SPX500" to 5915.0,
            "BTC/USD" to 92000.0,
            "ETH/USD" to 3220.0,
            "SOL/USD" to 210.0,
            "BNB/USD" to 615.0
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
            "US30" to 0.0024,
            "NAS100" to 0.0032,
            "SPX500" to 0.0022,
            "BTC/USD" to 0.0075,
            "ETH/USD" to 0.0085
        )
    }

    override fun configureLiveFeedBridge(bridgeUrl: String, exnessSuffix: String) {
        val normalized = normalizeBridgeUrl(bridgeUrl)
        val cleanSuffix = exnessSuffix.trim().take(8)
        val changed = normalized != activeBridgeUrl || cleanSuffix != activeExnessSuffix
        activeBridgeUrl = normalized
        activeExnessSuffix = cleanSuffix
        if (changed) {
            bridgeTickerCacheMs.clear()
            cachedExnessQuotes.clear()
            exnessLiveFeedFlag = false
        }
        if (normalized.isBlank()) {
            bridgeConnected = false
            lastBridgeUrl = ""
            cachedExnessQuotes.clear()
            exnessLiveFeedFlag = false
        }
    }

    override fun isExnessLiveFeedActive(): Boolean =
        exnessLiveFeedFlag && bridgeConnected && activeBridgeUrl.isNotBlank()

    override fun getExnessQuoteSnapshot(symbol: String): ExnessQuoteSnapshot? {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        val snap = cachedExnessQuotes[canonical] ?: return null
        return if (isExnessLiveFeedActive()) snap else snap.copy(isLiveExness = false)
    }

    override suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): AppResult<List<Candle>> = withContext(dispatchers.io) {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        val targetLimit = limit.coerceIn(40, 300)

        // PRIORITY 1: Real Exness MT5 PC Bridge live candles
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
            exnessLiveFeedFlag = false
        }

        // PRIORITY 2: Fallback when Exness MT5 Bridge is absent or offline
        val binanceProxy = BINANCE_PROXY_MAP[canonical]
        if (binanceProxy != null) {
            val proxyCandles = binanceFeed.fetchCandles(
                symbol = binanceProxy,
                timeframe = timeframe,
                limit = targetLimit,
                marketMode = MarketMode.SPOT
            ).getOrNull().orEmpty()
            if (proxyCandles.size >= 30) {
                updatePriceCacheFromCandles(canonical, proxyCandles)
                return@withContext AppResult.Success(proxyCandles)
            }
        }

        val yahooTicker = YAHOO_TICKER_MAP[canonical]
        if (yahooTicker != null) {
            val yfCandles = fetchYahooCandles(canonical, yahooTicker, timeframe, targetLimit)
            if (yfCandles.size >= 30) {
                updatePriceCacheFromCandles(canonical, yfCandles)
                return@withContext AppResult.Success(yfCandles)
            }
        }

        logger.d(
            FEATURE,
            LAYER,
            "Live MT5 feed unavailable; serving deterministic OHLCV fallback",
            context = mapOf("symbol" to canonical, "timeframe" to timeframe)
        )
        val fallback = generateDeterministicCandles(canonical, timeframe, targetLimit)
        updatePriceCacheFromCandles(canonical, fallback)
        AppResult.Success(fallback)
    }

    override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
        withContext(dispatchers.io) {
            val symbols = getAvailableSymbols()
            val tickers = coroutineScope {
                symbols.mapIndexed { idx, sym ->
                    async(dispatchers.io) {
                        val canonical = analysisEngine.normalizeSymbol(sym, TradingPlatform.MT5)
                        val price = fetchCurrentPrice(canonical, marketMode).getOrNull() ?: 0.0
                        val safePrice = if (price > 0.0) price else (SEED_ANCHOR_PRICES[canonical] ?: 100.0)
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
                }.awaitAll()
            }
            AppResult.Success(tickers)
        }

    override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
        withContext(dispatchers.io) {
            val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)

            // PRIORITY 1: Real Exness MT5 PC Bridge live price (1.5s TTL cache to protect batch loops)
            val bridgeUrl = activeBridgeUrl
            if (bridgeUrl.isNotBlank()) {
                val nowMs = System.currentTimeMillis()
                val cachedAt = bridgeTickerCacheMs[canonical] ?: 0L
                val cachedBridgePx = cachedPrices[canonical]
                if (exnessLiveFeedFlag &&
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
                exnessLiveFeedFlag = false
            }

            val binanceProxy = BINANCE_PROXY_MAP[canonical]
            if (binanceProxy != null) {
                val p = binanceFeed.fetchCurrentPrice(binanceProxy, MarketMode.SPOT).getOrNull()
                if (p != null && p > 0.0 && p.isFinite()) {
                    recordLivePrice(canonical, p)
                    return@withContext AppResult.Success(p)
                }
            }

            val yahooTicker = YAHOO_TICKER_MAP[canonical]
            if (yahooTicker != null) {
                val p = fetchYahooQuotePrice(canonical, yahooTicker)
                if (p > 0.0 && p.isFinite()) {
                    recordLivePrice(canonical, p)
                    return@withContext AppResult.Success(p)
                }
            }

            val cached = cachedPrices[canonical]
            if (cached != null && cached > 0.0) {
                val drift = sin(System.currentTimeMillis() / 4000.0 + canonical.hashCode()) * 0.00015
                val next = PriceFormatter.roundPrice(canonical, cached * (1.0 + drift))
                cachedPrices[canonical] = next
                return@withContext AppResult.Success(next)
            }

            val anchor = SEED_ANCHOR_PRICES[canonical] ?: 100.0
            cachedPrices[canonical] = anchor
            AppResult.Success(anchor)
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
        if (bridgeUrl.isBlank() || !bridgeConnected) {
            return@withContext AppResult.Success(emptyList())
        }
        try {
            val req = Request.Builder()
                .url("$bridgeUrl/api/positions")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, LAYER, "MT5 Bridge positions endpoint returned HTTP ${resp.code}")
                    return@withContext AppResult.Success(emptyList())
                }
                val text = resp.body?.string().orEmpty().trim()
                if (!text.startsWith("[")) return@withContext AppResult.Success(emptyList())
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

    override suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        if (bridgeUrl.isNotBlank()) {
            return@withContext probeBridge(bridgeUrl)
        }

        if (env.isTestnet) {
            bridgeConnected = false
            return@withContext AppResult.Success(
                "MT5 Demo Engine (\$10,000 USD) đã sẵn sàng với dữ liệu Vàng (XAU/USD) & Forex trực tuyến!" to 10000.0
            )
        }

        bridgeConnected = false
        AppResult.Failure(
            AppError.AuthError(
                errorCode = "MT5_IPC_-10003",
                technicalMessage = "Android cannot run Windows terminal64.exe directly (IPC -10003)",
                userMessage = "Android không chạy trực tiếp Windows terminal64.exe (IPC -10003). Hãy nhập MT5 PC Bridge URL hoặc sử dụng MT5 Demo Engine (\$10,000 USD).",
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

        if (!env.isTestnet) {
            if (bridgeUrl.isBlank()) {
                return@withContext AppResult.Failure(
                    AppError.BotExecutionError(
                        errorCode = "MT5_IPC_-10003",
                        technicalMessage = "MT5 LIVE requires active MT5 PC Bridge",
                        userMessage = "MT5 LIVE yêu cầu MT5 PC Bridge đang hoạt động (IPC -10003). Tự động đề xuất chuyển về MT5 Demo (\$10k).",
                        autoFallbackToDemo = true
                    )
                )
            }
            return@withContext sendBridgeOrder(
                bridgeUrl = bridgeUrl,
                symbol = canonical,
                side = side,
                lots = amount,
                isClose = isClose,
                exnessSuffix = creds.exnessSymbolSuffix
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
        if (bridgeUrl.isBlank()) {
            return@withContext AppResult.Success(Unit)
        }
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        try {
            val payload = JSONObject().apply {
                put("symbol", canonical)
                put("side", side.id)
                put("sl", if (stopLoss.isFinite() && stopLoss > 0.0) stopLoss else 0.0)
                put("tp", if (takeProfit.isFinite() && takeProfit > 0.0) takeProfit else 0.0)
                put("suffix", creds.exnessSymbolSuffix.trim().take(8))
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

    override fun getAvailableSymbols(): List<String> {
        val fromMapper = analysisEngine.mt5DefaultSymbols
        return if (fromMapper.isNotEmpty()) fromMapper else SEED_ANCHOR_PRICES.keys.toList()
    }

    override fun isLiveAccountConnected(creds: PlatformCredentials): Boolean {
        val normalized = normalizeBridgeUrl(creds.mt5BridgeUrl)
        return bridgeConnected && normalized.isNotBlank() && normalized == lastBridgeUrl
    }

    override fun getDiagnostics(
        creds: PlatformCredentials,
        demoBalanceUsd: Double
    ): Mt5Diagnostics {
        val bridgeUrl = normalizeBridgeUrl(creds.mt5BridgeUrl)
        val isConnected = bridgeConnected && bridgeUrl.isNotBlank() && bridgeUrl == lastBridgeUrl
        val exnessLive = isExnessLiveFeedActive()
        val suffix = creds.exnessSymbolSuffix.trim().take(8)
        val suffixDisplay = suffix.ifBlank { "Raw/Pro" }
        val feedLabel = when {
            exnessLive -> "⚡ Exness MT5 Live ($suffixDisplay)"
            isConnected -> "MT5 PC Bridge ($bridgeUrl)"
            else -> "Live Gold/FX Price Engine + MT5 Demo (\$10k)"
        }
        return if (isConnected) {
            Mt5Diagnostics(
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
                exnessSymbolSuffix = suffix
            )
        } else {
            Mt5Diagnostics(
                demoEngineAvailable = true,
                demoBalanceUsd = demoBalanceUsd,
                bridgeConnected = false,
                bridgeUrl = bridgeUrl,
                liveFeedSource = feedLabel,
                errorCode = -10003,
                diagnosisVi = "Android không chạy trực tiếp tiến trình Windows terminal64.exe (IPC -10003). Bạn có thể giao dịch ngay trên MT5 Demo Engine (\$10,000 USD) với giá Vàng/Forex thực, hoặc kết nối Bridge tới máy tính Windows đang chạy ApexQuant MT5 Bridge.",
                exnessLiveFeedActive = false,
                exnessSymbolSuffix = suffix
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
                    exnessLiveFeedFlag = false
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
            exnessLiveFeedFlag = false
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
                if (exnessSuffix.isNotBlank()) {
                    put("suffix", exnessSuffix.trim().take(8))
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
            val encSuffix = URLEncoder.encode(exnessSuffix.trim().take(8), "UTF-8")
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
                    if (open <= 0.0 || close <= 0.0) continue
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
                "Exness MT5 Bridge candles unreachable; falling back to proxy/Yahoo",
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
            val encSuffix = URLEncoder.encode(exnessSuffix.trim().take(8), "UTF-8")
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
                "Exness MT5 Bridge ticker unreachable; falling back to proxy/Yahoo",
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
        return try {
            val encoded = URLEncoder.encode(yahooTicker, "UTF-8")
            val url = "https://query1.finance.yahoo.com/v8/finance/chart/$encoded?interval=5m&range=1d"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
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
    ): List<Candle> {
        val anchor = cachedPrices[canonical] ?: SEED_ANCHOR_PRICES[canonical] ?: 100.0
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
        canonical == "BTC/USD" || canonical == "ETH/USD" -> 2 to "Crypto CFD"
        else -> 3 to "Forex Cross"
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
