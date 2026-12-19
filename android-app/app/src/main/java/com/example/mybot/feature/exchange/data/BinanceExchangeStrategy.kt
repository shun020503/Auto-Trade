package com.example.mybot.feature.exchange.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

internal data class SymbolLotFilter(
    val stepSize: BigDecimal,
    val minQty: BigDecimal,
    val minNotional: Double,
    val tickSize: BigDecimal? = null
)

/**
 * Live Binance Spot & Futures [ExchangeStrategy] with automatic mirror fallback,
 * HMAC-SHA256 authenticated requests, live Futures position sync (`/fapi/v2/positionRisk`),
 * and zero-config Testnet Paper Wallet ($10,000 USDT).
 */
class BinanceExchangeStrategy(
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val analysisEngine: AnalysisEnginePort
) : ExchangeStrategy {

    override val platform: TradingPlatform = TradingPlatform.BINANCE

    private val cachedPrices = ConcurrentHashMap<String, Double>()
    internal val lotFilters = ConcurrentHashMap<String, SymbolLotFilter>()
    internal val nonCryptoSymbolsCache: MutableSet<String> = ConcurrentHashMap.newKeySet()
    internal val inactiveSymbolsByMode: ConcurrentHashMap<MarketMode, MutableSet<String>> =
        ConcurrentHashMap()
    private val exchangeInfoLoaded = ConcurrentHashMap<String, AtomicBoolean>()
    private val exchangeInfoLastAttemptMs = ConcurrentHashMap<String, Long>()
    private val serverTimeOffsetMsByHost = ConcurrentHashMap<String, Long>()

    @Volatile
    private var preferredTestnetFuturesBase: String? = null

    @Volatile
    private var preferredTestnetSpotBase: String? = null

    companion object {
        private const val FEATURE = "EXCHANGE"
        private const val LAYER = "BINANCE"
        private const val EXCHANGE_INFO_RETRY_COOLDOWN_MS = 60_000L
        private const val RECV_WINDOW_MS = 20_000L

        private val FUTURES_MIRRORS = listOf(
            "https://fapi.binance.com",
            "https://fapi1.binance.com",
            "https://fapi2.binance.com"
        )
        private val SPOT_MIRRORS = listOf(
            "https://data-api.binance.vision",
            "https://api.binance.com",
            "https://api1.binance.com",
            "https://api3.binance.com"
        )
        private val TESTNET_FUTURES_BASES = listOf(
            "https://testnet.binancefuture.com",
            "https://demo-fapi.binance.com"
        )
        private val TESTNET_SPOT_BASES = listOf(
            "https://testnet.binance.vision",
            "https://demo-api.binance.com"
        )
        private const val MAINNET_FUTURES_BASE = "https://fapi.binance.com"
        private const val MAINNET_SPOT_BASE = "https://api.binance.com"
        private val MAINNET_AUTH_SPOT_BASES = listOf(
            MAINNET_SPOT_BASE,
            "https://api1.binance.com",
            "https://api3.binance.com"
        )
        private val KNOWN_LD_UNDERLYINGS = setOf(
            "USDT", "USDC", "FDUSD", "BUSD", "BTC", "ETH", "BNB", "SOL", "XRP",
            "ADA", "DOGE", "DOT", "MATIC", "POL", "AVAX", "LINK", "TRX", "LTC",
            "ATOM", "NEAR", "UNI", "ARB", "OP", "SUI", "APT", "PEPE", "SHIB"
        )
        private val NON_CRYPTO_SUBTYPE_KEYWORDS = listOf(
            "tradfi", "stock", "equity", "commodity", "index",
            "gold", "silver", "precious metal", "metal", "forex", "etf"
        )

        private val API_KEY_PERM_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)(-2015|-2014|-2008)\b""")
        private val TIMESTAMP_DRIFT_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)-1021\b""")
        private val UNKNOWN_ORDER_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)-2011\b""")
        private val IMMEDIATE_TRIGGER_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)-2021\b""")
        private val REDUCE_ONLY_REJECTED_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)-2022\b""")
        private val CLOSE_POSITION_EXISTS_CODE_REGEX = Regex("""(?:"code"\s*:\s*|\[)-4130\b""")
        private val SAFE_ORDER_ID_REGEX = Regex("""[^A-Za-z0-9_-]""")
        private val EMPTY_BODY = "".toRequestBody("application/x-www-form-urlencoded".toMediaType())

        fun toRawSymbol(symbol: String): String =
            symbol.trim().uppercase(Locale.US).replace("/", "").replace("-", "")

        fun toCanonicalSymbol(raw: String): String {
            val upper = raw.trim().uppercase(Locale.US)
            if (upper.contains("/")) return upper
            return if (upper.endsWith("USDT") && upper.length > 4) {
                "${upper.dropLast(4)}/USDT"
            } else {
                "$upper/USDT"
            }
        }

        fun normalizeTimeframe(tf: String): String {
            val clean = tf.trim().lowercase(Locale.US)
            return when (clean) {
                "1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "12h", "1d", "1w" -> clean
                else -> "4h"
            }
        }

        fun isApiKeyPermissionError(body: String): Boolean {
            if (body.isBlank()) return false
            if (API_KEY_PERM_CODE_REGEX.containsMatchIn(body)) return true
            return body.contains("Invalid API-key", ignoreCase = true) ||
                body.contains("API-key format invalid", ignoreCase = true) ||
                body.contains("Invalid Api-Key ID", ignoreCase = true)
        }

        fun isTimestampDriftError(body: String): Boolean {
            if (body.isBlank()) return false
            return TIMESTAMP_DRIFT_CODE_REGEX.containsMatchIn(body) ||
                body.contains("outside of the recvWindow", ignoreCase = true) ||
                body.contains("ahead of the server's time", ignoreCase = true)
        }

        fun isUnknownOrderError(body: String): Boolean {
            if (body.isBlank()) return false
            return UNKNOWN_ORDER_CODE_REGEX.containsMatchIn(body) ||
                body.contains("Unknown order", ignoreCase = true)
        }

        fun isClosePositionOrderExistsError(body: String): Boolean {
            if (body.isBlank()) return false
            return CLOSE_POSITION_EXISTS_CODE_REGEX.containsMatchIn(body) ||
                body.contains("open stop or take profit order", ignoreCase = true)
        }

        fun isWouldImmediatelyTriggerError(body: String): Boolean {
            if (body.isBlank()) return false
            return IMMEDIATE_TRIGGER_CODE_REGEX.containsMatchIn(body) ||
                body.contains("Order would immediately trigger", ignoreCase = true)
        }

        fun isReduceOnlyRejectedError(body: String): Boolean {
            if (body.isBlank()) return false
            return REDUCE_ONLY_REJECTED_CODE_REGEX.containsMatchIn(body) ||
                body.contains("ReduceOnly Order is rejected", ignoreCase = true)
        }

        private fun sanitizeOrderId(raw: String): String =
            SAFE_ORDER_ID_REGEX.replace(raw.trim(), "")

        fun quantizeQuantity(
            rawAmount: Double,
            stepSize: BigDecimal,
            minQty: BigDecimal
        ): Pair<Double, String> {
            if (!rawAmount.isFinite() || rawAmount <= 0.0) return 0.0 to "0"
            val rawBd = BigDecimal.valueOf(rawAmount)
            val quantized = if (stepSize > BigDecimal.ZERO) {
                val steps = rawBd.divide(stepSize, 0, RoundingMode.FLOOR)
                steps.multiply(stepSize).stripTrailingZeros()
            } else {
                rawBd.stripTrailingZeros()
            }
            if (quantized.compareTo(BigDecimal.ZERO) <= 0) return 0.0 to "0"
            if (minQty > BigDecimal.ZERO && quantized < minQty) return 0.0 to "0"
            return quantized.toDouble() to quantized.toPlainString()
        }

        fun quantizeStopPrice(
            rawStop: Double,
            tickSize: BigDecimal,
            isLong: Boolean
        ): Pair<Double, String> {
            if (!rawStop.isFinite() || rawStop <= 0.0) return 0.0 to "0"
            val rawBd = BigDecimal.valueOf(rawStop)
            val quantized = if (tickSize > BigDecimal.ZERO) {
                val roundingMode = if (isLong) RoundingMode.FLOOR else RoundingMode.CEILING
                val ticks = rawBd.divide(tickSize, 0, roundingMode)
                ticks.multiply(tickSize).stripTrailingZeros()
            } else {
                rawBd.stripTrailingZeros()
            }
            if (quantized.compareTo(BigDecimal.ZERO) <= 0) return 0.0 to "0"
            return quantized.toDouble() to quantized.toPlainString()
        }

        fun hmacSha256Hex(payload: String, secret: String): String {
            val secretBytes = secret.toByteArray(Charsets.UTF_8)
            val payloadBytes = payload.toByteArray(Charsets.UTF_8)
            return try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
                val bytes = mac.doFinal(payloadBytes)
                try {
                    val sb = StringBuilder(bytes.size * 2)
                    for (b in bytes) {
                        sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
                    }
                    sb.toString()
                } finally {
                    bytes.fill(0)
                }
            } finally {
                secretBytes.fill(0)
                payloadBytes.fill(0)
            }
        }
    }

    override suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): AppResult<List<Candle>> = withContext(dispatchers.io) {
        val rawSym = toRawSymbol(symbol)
        val interval = normalizeTimeframe(timeframe)
        val clampedLimit = limit.coerceIn(30, 500)

        val candidates = if (marketMode == MarketMode.FUTURES) {
            FUTURES_MIRRORS.map { "$it/fapi/v1/klines?symbol=$rawSym&interval=$interval&limit=$clampedLimit" } +
                SPOT_MIRRORS.map { "$it/api/v3/klines?symbol=$rawSym&interval=$interval&limit=$clampedLimit" }
        } else {
            SPOT_MIRRORS.map { "$it/api/v3/klines?symbol=$rawSym&interval=$interval&limit=$clampedLimit" }
        }

        var lastError: String = "No mirror responded"
        for (url in candidates) {
            val bodyResult = httpGet(url)
            if (bodyResult is AppResult.Failure) {
                lastError = bodyResult.error.technicalMessage
                continue
            }
            val body = (bodyResult as AppResult.Success).data
            val parsed = parseKlines(body)
            if (parsed.isNotEmpty()) {
                cachedPrices[toCanonicalSymbol(symbol)] = parsed.last().close
                return@withContext AppResult.Success(parsed)
            }
            lastError = "Empty klines payload from mirror"
        }

        logger.w(
            FEATURE,
            LAYER,
            "All Binance kline mirrors failed",
            context = mapOf("symbol" to rawSym, "timeframe" to interval, "lastError" to lastError)
        )
        AppResult.Failure(
            AppError.NetworkError(
                technicalMessage = "Failed to fetch Binance klines for $rawSym ($interval): $lastError",
                userMessage = "Không tải được dữ liệu nến Binance cho $symbol."
            )
        )
    }

    override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
        withContext(dispatchers.io) {
            if (marketMode == MarketMode.FUTURES) {
                // Best-effort preload of Binance Futures exchangeInfo to populate nonCryptoSymbolsCache
                // (TradFi stocks, indices, commodities, non-perpetual contracts) before filtering tickers.
                ensureLotFiltersLoaded(MarketMode.FUTURES, isTestnet = false, targetSym = "")
            }

            val candidates = if (marketMode == MarketMode.FUTURES) {
                FUTURES_MIRRORS.map { "$it/fapi/v1/ticker/24hr" } +
                    SPOT_MIRRORS.map { "$it/api/v3/ticker/24hr" }
            } else {
                SPOT_MIRRORS.map { "$it/api/v3/ticker/24hr" }
            }

            var lastError = "No ticker mirror responded"
            for (url in candidates) {
                val bodyResult = httpGet(url)
                if (bodyResult is AppResult.Failure) {
                    lastError = bodyResult.error.technicalMessage
                    continue
                }
                val mirrorMode = if (url.contains("/fapi/")) MarketMode.FUTURES else MarketMode.SPOT
                val parsed = parseTickers((bodyResult as AppResult.Success).data, mirrorMode)
                if (parsed.isNotEmpty()) {
                    for (t in parsed) {
                        cachedPrices[t.symbol] = t.price
                    }
                    return@withContext AppResult.Success(parsed)
                }
                lastError = "Empty tickers array"
            }

            logger.w(FEATURE, LAYER, "All Binance ticker mirrors failed", context = mapOf("lastError" to lastError))
            AppResult.Failure(
                AppError.NetworkError(
                    technicalMessage = "Failed to fetch Binance 24h tickers: $lastError",
                    userMessage = "Không tải được bảng giá Binance 24h."
                )
            )
        }

    override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
        withContext(dispatchers.io) {
            val canonical = toCanonicalSymbol(symbol)
            val rawSym = toRawSymbol(canonical)
            val candidates = if (marketMode == MarketMode.FUTURES) {
                FUTURES_MIRRORS.map { "$it/fapi/v1/ticker/price?symbol=$rawSym" } +
                    SPOT_MIRRORS.map { "$it/api/v3/ticker/price?symbol=$rawSym" }
            } else {
                SPOT_MIRRORS.map { "$it/api/v3/ticker/price?symbol=$rawSym" }
            }

            var lastError = "No price mirror responded"
            for (url in candidates) {
                val bodyResult = httpGet(url)
                if (bodyResult is AppResult.Failure) {
                    lastError = bodyResult.error.technicalMessage
                    continue
                }
                val body = (bodyResult as AppResult.Success).data
                try {
                    val price = JSONObject(body).optString("price", "").toDoubleOrNull()
                    if (price != null && price.isFinite() && price > 0.0) {
                        cachedPrices[canonical] = price
                        return@withContext AppResult.Success(price)
                    }
                } catch (t: Throwable) {
                    lastError = t.message ?: "JSON parse error"
                    logger.w(FEATURE, LAYER, "Malformed Binance price payload", context = mapOf("symbol" to canonical), throwable = t)
                }
            }

            val cached = cachedPrices[canonical]
            if (cached != null && cached > 0.0) {
                AppResult.Success(cached)
            } else {
                AppResult.Failure(
                    AppError.NetworkError(
                        technicalMessage = "Failed to fetch Binance live price for $canonical: $lastError",
                        userMessage = "Không lấy được giá trực tuyến cho $canonical."
                    )
                )
            }
        }

    override fun getMarketLimits(
        symbol: String,
        refPrice: Double,
        marketMode: MarketMode
    ): MarketLimits {
        val econ = analysisEngine.resolveUnitEconomics(symbol, refPrice, TradingPlatform.BINANCE)
        val rawSym = toRawSymbol(symbol)
        val cachedFilter = lotFilters[lotFilterKey(marketMode, isTestnet = false, rawSym)]
            ?: lotFilters[lotFilterKey(marketMode, isTestnet = true, rawSym)]
        val minAmt = cachedFilter?.minQty?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
            ?: when {
                refPrice >= 10_000.0 -> 0.0001
                refPrice >= 1_000.0 -> 0.001
                refPrice >= 10.0 -> 0.01
                else -> 0.1
            }
        val minCost = cachedFilter?.minNotional?.takeIf { it.isFinite() && it > 0.0 }?.coerceAtLeast(5.0)
            ?: 5.0
        return MarketLimits(
            minAmount = minAmt,
            minCost = minCost,
            contractSize = econ.contractSize,
            valuePerPoint = econ.valuePerPoint,
            marginPerUnit = if (econ.marginPerUnit > 0.0) econ.marginPerUnit else refPrice,
            isLotUnit = false
        )
    }

    private class FlexEarnAccumulator(
        var totalAmount: Double = 0.0,
        var maxApr: Double = 0.0
    )

    private fun assetTradeSymbol(asset: String): String =
        if (asset == "USDT" || asset == "USDC" || asset == "FDUSD" || asset == "BUSD") "" else "$asset/USDT"

    private fun isSyntheticLdEarnReceipt(asset: String, flexibleEarnAssetSet: Set<String>): Boolean {
        if (!asset.startsWith("LD") || asset.length < 5) return false
        val underlying = asset.removePrefix("LD")
        return underlying in flexibleEarnAssetSet || underlying in KNOWN_LD_UNDERLYINGS
    }

    override suspend fun fetchWalletAssets(
        env: AccountEnv,
        creds: PlatformCredentials,
        fallbackBalance: Double
    ): AppResult<Pair<Double, List<WalletAsset>>> = withContext(dispatchers.io) {
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        if (cleanCreds.apiKey.isBlank() || cleanCreds.apiSecret.isBlank()) {
            val safeBal = fallbackBalance.coerceAtLeast(0.0)
            return@withContext AppResult.Success(
                safeBal to listOf(
                    WalletAsset(
                        asset = "USDT",
                        free = safeBal,
                        locked = 0.0,
                        usdValue = safeBal,
                        tradeSymbol = "",
                        category = WalletCategory.FUTURES,
                        detailNote = if (env.isTestnet) "Ví Paper Testnet" else "Ví USDⓈ-M Futures"
                    )
                )
            )
        }

        val (futuresResp, spotResp, earnFlexResp, earnLockedResp, fundingResp) = coroutineScope {
            val futuresDef = async { signedFuturesGetArray(env, "/fapi/v2/balance", cleanCreds) }
            val spotDef = async { signedSpotGetObject(env, "/api/v3/account", cleanCreds) }
            val earnFlexDef = if (!env.isTestnet) {
                async {
                    signedMainnetSapiGetObject(
                        path = "/sapi/v1/simple-earn/flexible/position",
                        params = "size=100",
                        creds = cleanCreds
                    )
                }
            } else {
                null
            }
            val earnLockedDef = if (!env.isTestnet) {
                async {
                    signedMainnetSapiGetObject(
                        path = "/sapi/v1/simple-earn/locked/position",
                        params = "size=100",
                        creds = cleanCreds
                    )
                }
            } else {
                null
            }
            val fundingDef = if (!env.isTestnet) {
                async {
                    signedMainnetSapiPostArray(
                        path = "/sapi/v1/asset/get-funding-asset",
                        params = "",
                        creds = cleanCreds
                    )
                }
            } else {
                null
            }
            WalletEndpointResponses(
                futures = futuresDef.await(),
                spot = spotDef.await(),
                earnFlex = earnFlexDef?.await(),
                earnLocked = earnLockedDef?.await(),
                funding = fundingDef?.await()
            )
        }

        if (!futuresResp.first && !spotResp.first) {
            val errDetail = selectMostInformativeAuthError(futuresResp.second, spotResp.second)
            logger.w(
                FEATURE,
                LAYER,
                "Failed syncing Binance wallet balance",
                context = mapOf("env" to env.id, "detail" to errDetail)
            )
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    technicalMessage = "Binance wallet sync failed (${env.id}): $errDetail",
                    userMessage = "Không đồng bộ được ví Binance ${env.id}: ${errDetail.ifBlank { "Lỗi xác thực hoặc mạng" }}"
                )
            )
        }

        val assets = mutableListOf<WalletAsset>()
        var futuresUsdtBalance: Double? = null
        var spotUsdtBalance: Double? = null
        val flexibleEarnAssetSet = LinkedHashSet<String>()
        var flexibleEarnSucceeded = false

        // 1. Futures Wallet (/fapi/v2/balance)
        if (futuresResp.first && futuresResp.second.trim().startsWith("[")) {
            try {
                val arr = JSONArray(futuresResp.second)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val asset = o.optString("asset", "").trim().uppercase(Locale.US)
                    if (asset.isBlank()) continue
                    val bal = o.optString("balance", "0").toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
                    val avail = (o.optString("availableBalance", "0").toDoubleOrNull()?.takeIf { it.isFinite() } ?: bal)
                        .coerceAtLeast(0.0)
                    val locked = (bal - avail).coerceAtLeast(0.0)
                    if (bal <= 1e-8) continue
                    val usdVal = estimateUsdValue(asset, bal)
                    if (asset == "USDT") futuresUsdtBalance = bal
                    assets.add(
                        WalletAsset(
                            asset = asset,
                            free = avail,
                            locked = locked,
                            usdValue = usdVal,
                            tradeSymbol = assetTradeSymbol(asset),
                            category = WalletCategory.FUTURES,
                            detailNote = "Ví USDⓈ-M Futures"
                        )
                    )
                }
            } catch (t: Throwable) {
                logger.w(FEATURE, LAYER, "Failed parsing Binance Futures balance JSON", context = mapOf("env" to env.id), throwable = t)
            }
        } else {
            logger.d(
                FEATURE,
                LAYER,
                "Binance Futures balance unavailable; continuing with Spot/other wallets",
                context = mapOf("env" to env.id, "detail" to parseBinanceError(futuresResp.second))
            )
        }

        // 2. MAINNET Simple Earn Flexible (/sapi/v1/simple-earn/flexible/position) — parsed before Spot for LD* dedup
        if (!env.isTestnet && earnFlexResp != null) {
            if (earnFlexResp.first && earnFlexResp.second.trim().startsWith("{")) {
                try {
                    val root = JSONObject(earnFlexResp.second)
                    val rows = root.optJSONArray("rows")
                    flexibleEarnSucceeded = true
                    if (rows != null) {
                        val flexByAsset = LinkedHashMap<String, FlexEarnAccumulator>()
                        for (i in 0 until rows.length()) {
                            val row = rows.optJSONObject(i) ?: continue
                            val asset = row.optString("asset", "").trim().uppercase(Locale.US)
                            if (asset.isBlank()) continue
                            val rawAmt = row.optString("totalAmount", "").ifBlank { row.optString("amount", "0") }
                            val totalAmt = rawAmt.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                            if (totalAmt <= 1e-8) continue
                            val apr = row.optString("latestAnnualPercentageRate", "0")
                                .toDoubleOrNull()
                                ?.takeIf { it.isFinite() && it > 0.0 }
                                ?: 0.0
                            flexibleEarnAssetSet.add(asset)
                            val acc = flexByAsset.getOrPut(asset) { FlexEarnAccumulator() }
                            acc.totalAmount += totalAmt
                            if (apr > acc.maxApr) acc.maxApr = apr
                        }
                        for ((asset, acc) in flexByAsset) {
                            val aprSuffix = if (acc.maxApr > 0.0) {
                                String.format(Locale.US, " • APR %.2f%%", acc.maxApr * 100.0)
                            } else {
                                ""
                            }
                            assets.add(
                                WalletAsset(
                                    asset = asset,
                                    free = acc.totalAmount,
                                    locked = 0.0,
                                    usdValue = estimateUsdValue(asset, acc.totalAmount),
                                    tradeSymbol = assetTradeSymbol(asset),
                                    category = WalletCategory.EARN,
                                    detailNote = "Earn Linh Hoạt$aprSuffix"
                                )
                            )
                        }
                    }
                } catch (t: Throwable) {
                    flexibleEarnSucceeded = false
                    logger.w(FEATURE, LAYER, "Failed parsing Binance Simple Earn Flexible JSON", throwable = t)
                }
            } else {
                logger.d(
                    FEATURE,
                    LAYER,
                    "Binance Simple Earn Flexible unavailable; falling back to Spot LD* detection if present",
                    context = mapOf("detail" to parseBinanceError(earnFlexResp.second))
                )
            }
        }

        // 3. Spot Wallet (/api/v3/account) — always parsed on BOTH Mainnet and Testnet with LD* double-count guard
        if (spotResp.first && spotResp.second.trim().startsWith("{")) {
            try {
                val balances = JSONObject(spotResp.second).optJSONArray("balances")
                if (balances != null) {
                    for (i in 0 until balances.length()) {
                        val o = balances.optJSONObject(i) ?: continue
                        val asset = o.optString("asset", "").trim().uppercase(Locale.US)
                        if (asset.isBlank()) continue
                        val free = o.optString("free", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val locked = o.optString("locked", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val total = free + locked
                        if (total <= 1e-8) continue

                        if (!env.isTestnet && isSyntheticLdEarnReceipt(asset, flexibleEarnAssetSet)) {
                            if (flexibleEarnSucceeded) {
                                // Skip synthetic LD* Earn receipt to prevent double-counting with Simple Earn Flexible
                                continue
                            } else {
                                val underlying = asset.removePrefix("LD")
                                assets.add(
                                    WalletAsset(
                                        asset = underlying,
                                        free = free,
                                        locked = locked,
                                        usdValue = estimateUsdValue(underlying, total),
                                        tradeSymbol = assetTradeSymbol(underlying),
                                        category = WalletCategory.EARN,
                                        detailNote = "Earn Linh Hoạt (LD-$underlying)"
                                    )
                                )
                                continue
                            }
                        }

                        val usdVal = estimateUsdValue(asset, total)
                        if (asset == "USDT") spotUsdtBalance = total
                        assets.add(
                            WalletAsset(
                                asset = asset,
                                free = free,
                                locked = locked,
                                usdValue = usdVal,
                                tradeSymbol = assetTradeSymbol(asset),
                                category = WalletCategory.SPOT,
                                detailNote = "Ví Giao Ngay (Spot)"
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                logger.w(FEATURE, LAYER, "Failed parsing Binance Spot account JSON", context = mapOf("env" to env.id), throwable = t)
            }
        } else {
            logger.d(
                FEATURE,
                LAYER,
                "Binance Spot account unavailable",
                context = mapOf("env" to env.id, "detail" to parseBinanceError(spotResp.second))
            )
        }

        // 4. MAINNET Simple Earn Locked (/sapi/v1/simple-earn/locked/position)
        if (!env.isTestnet && earnLockedResp != null) {
            if (earnLockedResp.first && earnLockedResp.second.trim().startsWith("{")) {
                try {
                    val rows = JSONObject(earnLockedResp.second).optJSONArray("rows")
                    if (rows != null) {
                        for (i in 0 until rows.length()) {
                            val row = rows.optJSONObject(i) ?: continue
                            val asset = row.optString("asset", "").trim().uppercase(Locale.US)
                            if (asset.isBlank()) continue
                            val rawAmt = row.optString("amount", "").ifBlank { row.optString("totalAmount", "0") }
                            val amount = rawAmt.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                            if (amount <= 1e-8) continue
                            val rawApy = row.optString("apy", "")
                                .ifBlank { row.optString("apr", "") }
                                .ifBlank { row.optString("latestAnnualPercentageRate", "0") }
                            val apy = rawApy.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                            val apySuffix = if (apy > 0.0) {
                                String.format(Locale.US, " • APY %.2f%%", apy * 100.0)
                            } else {
                                ""
                            }
                            assets.add(
                                WalletAsset(
                                    asset = asset,
                                    free = 0.0,
                                    locked = amount,
                                    usdValue = estimateUsdValue(asset, amount),
                                    tradeSymbol = assetTradeSymbol(asset),
                                    category = WalletCategory.EARN,
                                    detailNote = "Earn Cố Định$apySuffix"
                                )
                            )
                        }
                    }
                } catch (t: Throwable) {
                    logger.w(FEATURE, LAYER, "Failed parsing Binance Simple Earn Locked JSON", throwable = t)
                }
            } else {
                logger.d(
                    FEATURE,
                    LAYER,
                    "Binance Simple Earn Locked unavailable",
                    context = mapOf("detail" to parseBinanceError(earnLockedResp.second))
                )
            }
        }

        // 5. MAINNET Funding Wallet (POST /sapi/v1/asset/get-funding-asset)
        if (!env.isTestnet && fundingResp != null) {
            if (fundingResp.first && fundingResp.second.trim().startsWith("[")) {
                try {
                    val arr = JSONArray(fundingResp.second)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val asset = o.optString("asset", "").trim().uppercase(Locale.US)
                        if (asset.isBlank()) continue
                        val free = o.optString("free", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val locked = o.optString("locked", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val freeze = o.optString("freeze", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val withdrawing = o.optString("withdrawing", "0").toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                        val lockedTotal = locked + freeze + withdrawing
                        val total = free + lockedTotal
                        if (total <= 1e-8) continue
                        assets.add(
                            WalletAsset(
                                asset = asset,
                                free = free,
                                locked = lockedTotal,
                                usdValue = estimateUsdValue(asset, total),
                                tradeSymbol = assetTradeSymbol(asset),
                                category = WalletCategory.FUNDING,
                                detailNote = "Ví Funding (P2P / Pay)"
                            )
                        )
                    }
                } catch (t: Throwable) {
                    logger.w(FEATURE, LAYER, "Failed parsing Binance Funding wallet JSON", throwable = t)
                }
            } else {
                logger.d(
                    FEATURE,
                    LAYER,
                    "Binance Funding wallet unavailable",
                    context = mapOf("detail" to parseBinanceError(fundingResp.second))
                )
            }
        }

        if (assets.isEmpty()) {
            val safeBal = if (env.isTestnet) fallbackBalance.coerceAtLeast(0.0) else 0.0
            val emptyCategory = if (futuresResp.first) WalletCategory.FUTURES else WalletCategory.SPOT
            val emptyNote = if (futuresResp.first) "Ví USDⓈ-M Futures" else "Ví Giao Ngay (Spot)"
            return@withContext AppResult.Success(
                safeBal to listOf(
                    WalletAsset(
                        asset = "USDT",
                        free = safeBal,
                        locked = 0.0,
                        usdValue = safeBal,
                        tradeSymbol = "",
                        category = emptyCategory,
                        detailNote = emptyNote
                    )
                )
            )
        }

        val sorted = assets.sortedByDescending { it.usdValue }
        val resolvedTradingBalance = futuresUsdtBalance
            ?: spotUsdtBalance
            ?: sorted.filter { it.category == WalletCategory.FUTURES }.sumOf { it.usdValue }.takeIf { it > 0.0 }
            ?: sorted.filter { it.category == WalletCategory.SPOT }.sumOf { it.usdValue }
        AppResult.Success(resolvedTradingBalance to sorted)
    }

    private data class WalletEndpointResponses(
        val futures: Pair<Boolean, String>,
        val spot: Pair<Boolean, String>,
        val earnFlex: Pair<Boolean, String>?,
        val earnLocked: Pair<Boolean, String>?,
        val funding: Pair<Boolean, String>?
    )

    /**
     * Syncs live open Binance Futures positions via signed `GET /fapi/v2/positionRisk`.
     */
    override suspend fun fetchOpenPositions(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<List<PositionItem>> = withContext(dispatchers.io) {
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        if (cleanCreds.apiKey.isBlank() || cleanCreds.apiSecret.isBlank()) {
            return@withContext AppResult.Success(emptyList())
        }

        val resp = signedFuturesGetArray(env, "/fapi/v2/positionRisk", cleanCreds)
        if (!resp.first || !resp.second.trim().startsWith("[")) {
            val errDetail = parseBinanceError(resp.second)
            logger.w(
                FEATURE,
                LAYER,
                "Unable to fetch Binance Futures open positions",
                context = mapOf("env" to env.id, "detail" to errDetail)
            )
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    technicalMessage = "Binance /fapi/v2/positionRisk failed (${env.id}): $errDetail",
                    userMessage = "Không đồng bộ được vị thế Futures từ Binance: ${errDetail.ifBlank { "Tài khoản chưa bật Futures hoặc lỗi mạng" }}"
                )
            )
        }

        try {
            val arr = JSONArray(resp.second)
            val synced = ArrayList<PositionItem>()
            val nowMs = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val posAmt = o.optString("positionAmt", "0").toDoubleOrNull() ?: 0.0
                if (!posAmt.isFinite() || abs(posAmt) <= 1e-12) continue

                val rawSym = o.optString("symbol", "").uppercase(Locale.US)
                if (rawSym.isBlank()) continue
                val canonical = toCanonicalSymbol(rawSym)

                val entryPrice = o.optString("entryPrice", "0").toDoubleOrNull() ?: 0.0
                if (!entryPrice.isFinite() || entryPrice <= 0.0) continue

                val markPrice = o.optString("markPrice", "0").toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it > 0.0 } ?: entryPrice
                val liqPrice = o.optString("liquidationPrice", "0").toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val leverage = o.optString("leverage", "5").toIntOrNull()?.coerceIn(1, 100) ?: 5
                val amount = abs(posAmt)
                val side = if (posAmt > 0.0) TradeSide.LONG else TradeSide.SHORT
                val notionalRaw = abs(o.optString("notional", "0").toDoubleOrNull() ?: 0.0)
                val notional = if (notionalRaw > 0.0) notionalRaw else (amount * markPrice)
                val isoMargin = o.optString("isolatedMargin", "0").toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                val marginUsed = if (isoMargin > 0.0) isoMargin else ((amount * entryPrice) / leverage)
                val updateMs = o.optLong("updateTime", nowMs).takeIf { it > 0L } ?: nowMs

                cachedPrices[canonical] = markPrice
                synced.add(
                    PositionItem(
                        id = "exch_binance_${env.id.lowercase(Locale.US)}_${rawSym}_${side.id}",
                        symbol = canonical,
                        side = side,
                        marketMode = MarketMode.FUTURES,
                        leverage = leverage,
                        amount = amount,
                        entryPrice = entryPrice,
                        markPrice = markPrice,
                        liqPrice = liqPrice,
                        stopLoss = 0.0,
                        initialStopLoss = 0.0,
                        tp1Price = 0.0,
                        takeProfit = 0.0,
                        tp3Price = 0.0,
                        marginUsed = marginUsed,
                        notionalValue = notional,
                        contractSize = 1.0,
                        valuePerPoint = 1.0,
                        quoteCurrency = "USDT",
                        isLotUnit = false,
                        breakevenActivated = false,
                        entryOrderId = "BINANCE_SYNC",
                        entryTime = formatTimestamp(updateMs),
                        entryTimestampMs = updateMs,
                        syncedFromExchange = true
                    )
                )
            }
            logger.i(
                FEATURE,
                LAYER,
                "Synced open Binance Futures positions",
                context = mapOf("env" to env.id, "openCount" to synced.size)
            )
            AppResult.Success(synced)
        } catch (t: Throwable) {
            logger.e(FEATURE, LAYER, "Failed parsing Binance positionRisk JSON", context = mapOf("env" to env.id), throwable = t)
            AppResult.Failure(
                AppError.SerializationError(
                    technicalMessage = "Malformed /fapi/v2/positionRisk JSON: ${t.message}",
                    userMessage = "Dữ liệu vị thế mở từ Binance không hợp lệ.",
                    cause = t
                )
            )
        }
    }

    override suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        if (cleanCreds.apiKey.isBlank() || cleanCreds.apiSecret.isBlank()) {
            val msg = "Vui lòng nhập đầy đủ API Key và API Secret cho Binance ${env.id}."
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Missing Binance credentials", userMessage = msg)
            )
        }
        if (CredentialSanitizer.isPemPrivateKey(cleanCreds.apiSecret) || CredentialSanitizer.isPemPrivateKey(cleanCreds.apiKey)) {
            val msg = "Phát hiện khóa RSA/Ed25519 (định dạng PEM). App sử dụng chuẩn HMAC-SHA256 — hãy tạo khóa HMAC-SHA256 trên Binance ${env.id}."
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Unsupported PEM key format (HMAC-SHA256 required)", userMessage = msg)
            )
        }
        if (cleanCreds.apiKey == cleanCreds.apiSecret) {
            val msg = "API Key và Secret Key đang giống hệt nhau! Vui lòng dán đúng Secret Key riêng biệt."
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Duplicate apiKey and apiSecret", userMessage = msg)
            )
        }

        val fResp = signedFuturesGetArray(env, "/fapi/v2/balance", cleanCreds)
        if (fResp.first && fResp.second.trim().startsWith("[")) {
            var usdt = 0.0
            try {
                val arr = JSONArray(fResp.second)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("asset", "").equals("USDT", ignoreCase = true)) {
                        usdt = o.optString("balance", "0").toDoubleOrNull() ?: 0.0
                        break
                    }
                }
            } catch (t: Throwable) {
                logger.w(FEATURE, LAYER, "Could not parse USDT balance during Futures verify", throwable = t)
            }
            val hostLabel = if (env.isTestnet && preferredTestnetFuturesBase?.contains("demo-fapi") == true) {
                "Binance Demo Futures"
            } else {
                "Binance Futures ${env.id}"
            }
            val msg = "Kết nối $hostLabel thành công! Số dư USDT: \$${PriceFormatter.formatUsdt(usdt)}"
            return@withContext AppResult.Success(msg to usdt)
        }

        val sResp = signedSpotGetObject(env, "/api/v3/account", cleanCreds)
        if (sResp.first && sResp.second.trim().startsWith("{")) {
            var usdt = 0.0
            try {
                val balances = JSONObject(sResp.second).optJSONArray("balances")
                if (balances != null) {
                    for (i in 0 until balances.length()) {
                        val o = balances.optJSONObject(i) ?: continue
                        if (o.optString("asset", "").equals("USDT", ignoreCase = true)) {
                            val free = o.optString("free", "0").toDoubleOrNull() ?: 0.0
                            val locked = o.optString("locked", "0").toDoubleOrNull() ?: 0.0
                            usdt = free + locked
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                logger.w(FEATURE, LAYER, "Could not parse USDT balance during Spot verify", throwable = t)
            }
            val hostLabel = if (env.isTestnet && preferredTestnetSpotBase?.contains("demo-api") == true) {
                "Binance Demo Spot"
            } else {
                "Binance Spot ${env.id}"
            }
            val msg = "Kết nối $hostLabel thành công! Số dư USDT: \$${PriceFormatter.formatUsdt(usdt)}"
            return@withContext AppResult.Success(msg to usdt)
        }

        val errDetail = selectMostInformativeAuthError(fResp.second, sResp.second)
        val userMsg = buildAuthFailureUserMessage(env, errDetail)
        AppResult.Failure(
            AppError.AuthError(
                technicalMessage = "Binance verify failed (${env.id}): $errDetail",
                userMessage = userMsg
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
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        val hasKeys = cleanCreds.apiKey.isNotBlank() && cleanCreds.apiSecret.isNotBlank()

        if (env.isTestnet && !hasKeys) {
            val verb = if (isClose) "Đóng" else "Mở"
            return@withContext AppResult.Success(
                "Paper Testnet $verb ${side.id} ${PriceFormatter.formatAmount(amount, false)} $symbol @ ${PriceFormatter.formatSmartPrice(livePrice)}"
            )
        }

        if (!env.isTestnet && !hasKeys) {
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    technicalMessage = "Missing Binance MAINNET credentials",
                    userMessage = "Chưa cấu hình API Key Binance MAINNET! Hãy thêm API Key trong Cài Đặt API hoặc chuyển sang TESTNET."
                )
            )
        }

        val rawSym = toRawSymbol(symbol)
        val orderSide = when {
            !isClose && side == TradeSide.LONG -> "BUY"
            !isClose && side == TradeSide.SHORT -> "SELL"
            isClose && side == TradeSide.LONG -> "SELL"
            else -> "BUY"
        }

        val lotFilter = resolveLotFilter(marketMode, env.isTestnet, rawSym, livePrice)
        val (quantizedAmt, qtyStr) = quantizeQuantity(amount, lotFilter.stepSize, lotFilter.minQty)
        if (quantizedAmt <= 0.0 || quantizedAmt < lotFilter.minQty.toDouble()) {
            val minQtyStr = lotFilter.minQty.stripTrailingZeros().toPlainString()
            val stepStr = lotFilter.stepSize.stripTrailingZeros().toPlainString()
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Order quantity $amount quantized to $qtyStr below minQty $minQtyStr for $rawSym",
                    userMessage = "Khối lượng đặt lệnh $symbol quá nhỏ (tối thiểu $minQtyStr ${symbol.substringBefore("/")}, bước nhảy $stepStr)."
                )
            )
        }
        val notionalUsd = quantizedAmt * livePrice
        if (!isClose && livePrice > 0.0 && notionalUsd < lotFilter.minNotional) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Order notional $notionalUsd below minNotional ${lotFilter.minNotional} for $rawSym",
                    userMessage = "Giá trị lệnh $symbol (\$${PriceFormatter.formatUsdt(notionalUsd)}) thấp hơn mức tối thiểu của sàn (\$${PriceFormatter.formatUsdt(lotFilter.minNotional)} USDT)."
                )
            )
        }

        if (marketMode == MarketMode.FUTURES) {
            val bases = resolvedFuturesBases(env)
            val extra = if (isClose) "&reduceOnly=true" else ""
            val query = "symbol=$rawSym&side=$orderSide&type=MARKET&quantity=$qtyStr$extra"
            var lastResp: Pair<Boolean, String> = false to ""
            var sawPermissionError = false
            var lastPermDetail = ""

            for (base in bases) {
                if (!isClose) {
                    val levResp = signedRequest(
                        "POST",
                        base,
                        "/fapi/v1/leverage",
                        "symbol=$rawSym&leverage=${leverage.coerceIn(1, 100)}",
                        cleanCreds
                    )
                    if (!levResp.first) {
                        val levDetail = parseBinanceError(levResp.second)
                        logger.w(
                            FEATURE,
                            LAYER,
                            "Failed setting Binance Futures leverage before order",
                            context = mapOf(
                                "symbol" to rawSym,
                                "leverage" to leverage,
                                "host" to base,
                                "detail" to levDetail
                            )
                        )
                        if (env.isTestnet && isApiKeyPermissionError(levResp.second)) {
                            sawPermissionError = true
                            lastPermDetail = levDetail
                            lastResp = levResp
                            continue
                        }
                    }
                }
                val resp = signedRequest("POST", base, "/fapi/v1/order", query, cleanCreds)
                if (resp.first) {
                    if (env.isTestnet) {
                        preferredTestnetFuturesBase = base
                    }
                    val orderId = try {
                        JSONObject(resp.second).optString("orderId", "")
                    } catch (t: Throwable) {
                        logger.w(FEATURE, LAYER, "Order succeeded but could not parse orderId", throwable = t)
                        ""
                    }
                    return@withContext AppResult.Success(
                        "Binance Futures ${env.id} khớp lệnh #$orderId ($orderSide $qtyStr $rawSym)"
                    )
                }
                if (isClose && isReduceOnlyRejectedError(resp.second)) {
                    if (isFuturesPositionFlatOnHost(base, rawSym, side, cleanCreds)) {
                        if (env.isTestnet) {
                            preferredTestnetFuturesBase = base
                        }
                        logger.i(
                            FEATURE,
                            LAYER,
                            "Binance Futures trả -2022 nhưng xác minh positionRisk đã về 0 (SL/TP sàn đã khớp trước)",
                            context = mapOf("symbol" to rawSym, "side" to side.id, "env" to env.id)
                        )
                        return@withContext AppResult.Success(
                            "Binance Futures ${env.id} vị thế $rawSym (${side.id}) đã đóng sẵn trên sàn (STOP_MARKET/TP đã khớp)"
                        )
                    }
                    lastResp = resp
                    break
                }
                if (isApiKeyPermissionError(resp.second)) {
                    sawPermissionError = true
                    lastPermDetail = parseBinanceError(resp.second)
                }
                lastResp = resp
                if (env.isTestnet && shouldTryNextFuturesHost(resp.second)) {
                    continue
                }
                break
            }

            val detail = parseBinanceError(lastResp.second)
            val useTestnetPermFallback = env.isTestnet && (
                isApiKeyPermissionError(lastResp.second) ||
                    (sawPermissionError && shouldTryNextFuturesHost(lastResp.second))
                )
            if (useTestnetPermFallback) {
                val verb = if (isClose) "Đóng" else "Mở"
                val permDetail = lastPermDetail.ifBlank { detail }
                logger.w(
                    FEATURE,
                    LAYER,
                    "Binance Futures Testnet trả lỗi quyền API ($permDetail); chuyển lệnh sang Paper Futures Testnet",
                    context = mapOf("symbol" to rawSym, "side" to side.id, "qty" to qtyStr)
                )
                return@withContext AppResult.Success(
                    "PAPER_FALLBACK: Futures Testnet $verb ${side.id} ${PriceFormatter.formatAmount(amount, false)} $symbol @ ${PriceFormatter.formatSmartPrice(livePrice)} (Key hiện tại chỉ hỗ trợ Spot Testnet)"
                )
            }
            if (isApiKeyPermissionError(lastResp.second)) {
                return@withContext AppResult.Failure(
                    AppError.AuthError(
                        technicalMessage = "Binance MAINNET Futures API key permission error ($rawSym $orderSide): $detail",
                        userMessage = "Lỗi quyền API Binance MAINNET: $detail. Hãy bật quyền Enable Futures trên Binance API Management hoặc chuyển sang chế độ SPOT."
                    )
                )
            }
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "Binance Futures order rejected ($rawSym $orderSide): $detail",
                    userMessage = "Lỗi đặt lệnh Binance Futures: $detail"
                )
            )
        } else {
            val bases = resolvedSpotBases(env)
            val query = "symbol=$rawSym&side=$orderSide&type=MARKET&quantity=$qtyStr"
            var lastResp: Pair<Boolean, String> = false to ""
            var sawPermissionError = false
            var lastPermDetail = ""
            for (base in bases) {
                val resp = signedRequest("POST", base, "/api/v3/order", query, cleanCreds)
                if (resp.first) {
                    if (env.isTestnet) {
                        preferredTestnetSpotBase = base
                    }
                    val orderId = try {
                        JSONObject(resp.second).optString("orderId", "")
                    } catch (t: Throwable) {
                        logger.w(FEATURE, LAYER, "Spot order succeeded but could not parse orderId", throwable = t)
                        ""
                    }
                    return@withContext AppResult.Success(
                        "Binance Spot ${env.id} khớp lệnh #$orderId ($orderSide $qtyStr $rawSym)"
                    )
                }
                if (isApiKeyPermissionError(resp.second)) {
                    sawPermissionError = true
                    lastPermDetail = parseBinanceError(resp.second)
                }
                lastResp = resp
                if (env.isTestnet && shouldTryNextAuthHost(resp.second)) {
                    continue
                }
                break
            }
            val detail = parseBinanceError(lastResp.second)
            val useTestnetPermFallback = env.isTestnet && (
                isApiKeyPermissionError(lastResp.second) ||
                    (sawPermissionError && shouldTryNextAuthHost(lastResp.second))
                )
            if (useTestnetPermFallback) {
                val verb = if (isClose) "Đóng" else "Mở"
                val permDetail = lastPermDetail.ifBlank { detail }
                logger.w(
                    FEATURE,
                    LAYER,
                    "Binance Spot Testnet trả lỗi quyền API ($permDetail); chuyển lệnh sang Paper Spot Testnet",
                    context = mapOf("symbol" to rawSym, "side" to side.id, "qty" to qtyStr)
                )
                return@withContext AppResult.Success(
                    "PAPER_FALLBACK: Spot Testnet $verb ${side.id} ${PriceFormatter.formatAmount(amount, false)} $symbol @ ${PriceFormatter.formatSmartPrice(livePrice)} (Key hiện tại không hỗ trợ Spot Testnet)"
                )
            }
            if (isApiKeyPermissionError(lastResp.second)) {
                return@withContext AppResult.Failure(
                    AppError.AuthError(
                        technicalMessage = "Binance MAINNET Spot API key permission error ($rawSym $orderSide): $detail",
                        userMessage = "Lỗi quyền API Binance MAINNET: $detail. Hãy bật quyền Enable Spot & Margin Trading trên Binance API Management."
                    )
                )
            }
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "Binance Spot order rejected ($rawSym $orderSide): $detail",
                    userMessage = "Lỗi đặt lệnh Binance Spot: $detail"
                )
            )
        }
    }

    override suspend fun syncProtectiveStopOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        stopPrice: Double,
        marketMode: MarketMode,
        existingStopOrderId: String,
        fallbackStopPrice: Double
    ): AppResult<String> = withContext(dispatchers.io) {
        if (marketMode != MarketMode.FUTURES || !stopPrice.isFinite() || stopPrice <= 0.0) {
            return@withContext AppResult.Success("")
        }
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        val hasKeys = cleanCreds.apiKey.isNotBlank() && cleanCreds.apiSecret.isNotBlank()
        if (!hasKeys) {
            return@withContext AppResult.Success("")
        }

        val rawSym = toRawSymbol(symbol)
        val lotFilter = resolveLotFilter(MarketMode.FUTURES, env.isTestnet, rawSym, stopPrice)
        val effectiveTick = lotFilter.tickSize ?: fallbackTickSize(rawSym, stopPrice)
        val (quantizedStop, stopStr) = quantizeStopPrice(stopPrice, effectiveTick, side == TradeSide.LONG)
        if (quantizedStop <= 0.0) {
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "Stop price $stopPrice quantized to $stopStr for $rawSym (tickSize=$effectiveTick)",
                    userMessage = "Giá Stop Loss $symbol không hợp lệ theo bước giá sàn (${effectiveTick.stripTrailingZeros().toPlainString()})."
                )
            )
        }

        val rollbackStopStr = if (fallbackStopPrice.isFinite() && fallbackStopPrice > 0.0) {
            val (rbVal, rbStr) = quantizeStopPrice(fallbackStopPrice, effectiveTick, side == TradeSide.LONG)
            if (rbVal > 0.0 && rbStr != stopStr) rbStr else ""
        } else {
            ""
        }

        val closeSide = if (side == TradeSide.LONG) "SELL" else "BUY"
        val orderQuery = "symbol=$rawSym&side=$closeSide&type=STOP_MARKET&stopPrice=$stopStr&closePosition=true&workingType=MARK_PRICE&priceProtect=true"
        val safeExistingId = sanitizeOrderId(existingStopOrderId)
        val bases = resolvedFuturesBases(env)
        var lastResp: Pair<Boolean, String> = false to ""
        var sawPermissionError = false
        var lastPermDetail = ""
        var anyPriorStopGone = false
        var survivingStopOrderId: String? = null
        var rollbackRestored = false

        for (base in bases) {
            var activelyDeletedLiveStop = false
            var priorStopGone = false
            if (safeExistingId.isNotEmpty()) {
                val cancelResp = signedRequest(
                    "DELETE",
                    base,
                    "/fapi/v1/order",
                    "symbol=$rawSym&orderId=$safeExistingId",
                    cleanCreds
                )
                if (cancelResp.first) {
                    activelyDeletedLiveStop = true
                    priorStopGone = true
                } else {
                    if (isApiKeyPermissionError(cancelResp.second)) {
                        sawPermissionError = true
                        lastPermDetail = parseBinanceError(cancelResp.second)
                    }
                    if (env.isTestnet && shouldTryNextFuturesHost(cancelResp.second)) {
                        lastResp = cancelResp
                        continue
                    }
                    if (isUnknownOrderError(cancelResp.second)) {
                        priorStopGone = true
                    } else {
                        logger.w(
                            FEATURE,
                            LAYER,
                            "Failed canceling prior Binance Futures STOP_MARKET before replace",
                            context = mapOf(
                                "symbol" to rawSym,
                                "orderId" to safeExistingId,
                                "detail" to parseBinanceError(cancelResp.second)
                            )
                        )
                    }
                }
            }

            var placeResp = signedRequest("POST", base, "/fapi/v1/order", orderQuery, cleanCreds)
            if (!placeResp.first && isClosePositionOrderExistsError(placeResp.second)) {
                val canceled = cancelExistingClosePositionOrders(base, rawSym, closeSide, "STOP_MARKET", cleanCreds)
                if (canceled > 0) {
                    activelyDeletedLiveStop = true
                    priorStopGone = true
                    placeResp = signedRequest("POST", base, "/fapi/v1/order", orderQuery, cleanCreds)
                }
            }

            if (placeResp.first) {
                if (env.isTestnet) {
                    preferredTestnetFuturesBase = base
                }
                val newOrderId = try {
                    JSONObject(placeResp.second).optString("orderId", "")
                } catch (t: Throwable) {
                    logger.w(FEATURE, LAYER, "STOP_MARKET succeeded but could not parse orderId", throwable = t)
                    ""
                }
                return@withContext AppResult.Success(newOrderId)
            }

            if (isApiKeyPermissionError(placeResp.second)) {
                sawPermissionError = true
                lastPermDetail = parseBinanceError(placeResp.second)
            }
            lastResp = placeResp
            if (priorStopGone) {
                anyPriorStopGone = true
                survivingStopOrderId = ""
                if (activelyDeletedLiveStop && rollbackStopStr.isNotEmpty()) {
                    val rollbackQuery =
                        "symbol=$rawSym&side=$closeSide&type=STOP_MARKET&stopPrice=$rollbackStopStr&closePosition=true&workingType=MARK_PRICE&priceProtect=true"
                    val rollbackResp = signedRequest("POST", base, "/fapi/v1/order", rollbackQuery, cleanCreds)
                    if (rollbackResp.first) {
                        val restoredId = try {
                            JSONObject(rollbackResp.second).optString("orderId", "")
                        } catch (t: Throwable) {
                            logger.w(FEATURE, LAYER, "Rollback STOP_MARKET succeeded but could not parse orderId", throwable = t)
                            ""
                        }
                        if (restoredId.isNotBlank()) {
                            survivingStopOrderId = restoredId
                            rollbackRestored = true
                            logger.w(
                                FEATURE,
                                LAYER,
                                "Đặt STOP_MARKET mới @ $stopStr thất bại; đã khôi phục STOP_MARKET cũ #$restoredId @ $rollbackStopStr",
                                context = mapOf("symbol" to rawSym, "restoredOrderId" to restoredId)
                            )
                        }
                    } else {
                        logger.e(
                            FEATURE,
                            LAYER,
                            "CẢNH BÁO: Hủy STOP_MARKET cũ thành công nhưng đặt SL mới @ $stopStr và khôi phục SL cũ @ $rollbackStopStr đều thất bại!",
                            context = mapOf(
                                "symbol" to rawSym,
                                "detail" to parseBinanceError(rollbackResp.second)
                            )
                        )
                    }
                }
                break
            }
            if (env.isTestnet && shouldTryNextFuturesHost(placeResp.second)) {
                continue
            }
            break
        }

        val detail = parseBinanceError(lastResp.second)
        val useTestnetPermFallback = !anyPriorStopGone && env.isTestnet && (
            isApiKeyPermissionError(lastResp.second) ||
                (sawPermissionError && shouldTryNextFuturesHost(lastResp.second))
            )
        if (useTestnetPermFallback) {
            val permDetail = lastPermDetail.ifBlank { detail }
            logger.w(
                FEATURE,
                LAYER,
                "Binance Futures Testnet trả lỗi quyền API khi đồng bộ STOP_MARKET ($permDetail); duy trì bảo vệ SL cục bộ",
                context = mapOf("symbol" to rawSym, "stopPrice" to stopStr)
            )
            return@withContext AppResult.Success("")
        }

        val baseUserMsg = if (isWouldImmediatelyTriggerError(lastResp.second)) {
            "Giá Stop Loss $symbol @ $stopStr quá sát giá thị trường (Mark Price) — sàn từ chối (-2021)"
        } else {
            "Không đồng bộ được lệnh STOP_MARKET $symbol @ $stopStr lên Binance Futures: ${detail.ifBlank { "Lỗi kết nối sàn" }}"
        }
        val finalUserMsg = when {
            rollbackRestored && !survivingStopOrderId.isNullOrBlank() ->
                "$baseUserMsg (đã khôi phục SL cũ #$survivingStopOrderId @ $rollbackStopStr)"
            survivingStopOrderId == "" ->
                "$baseUserMsg — vị thế hiện KHÔNG có lệnh SL trên sàn!"
            else -> baseUserMsg
        }

        AppResult.Failure(
            AppError.BotExecutionError(
                technicalMessage = "Binance Futures STOP_MARKET sync rejected ($rawSym $closeSide @ $stopStr): $detail",
                userMessage = finalUserMsg,
                survivingStopOrderId = survivingStopOrderId
            )
        )
    }

    override suspend fun cancelProtectiveStopOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        marketMode: MarketMode,
        stopOrderId: String
    ): AppResult<Unit> = cancelFuturesConditionalOrder(
        env = env,
        creds = creds,
        symbol = symbol,
        marketMode = marketMode,
        orderId = stopOrderId,
        orderLabel = "STOP_MARKET"
    )

    override suspend fun syncTakeProfitOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        takeProfitPrice: Double,
        marketMode: MarketMode,
        existingTpOrderId: String
    ): AppResult<String> = withContext(dispatchers.io) {
        if (marketMode != MarketMode.FUTURES || !takeProfitPrice.isFinite() || takeProfitPrice <= 0.0) {
            return@withContext AppResult.Success("")
        }
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        val hasKeys = cleanCreds.apiKey.isNotBlank() && cleanCreds.apiSecret.isNotBlank()
        if (!hasKeys) {
            return@withContext AppResult.Success("")
        }

        val rawSym = toRawSymbol(symbol)
        val lotFilter = resolveLotFilter(MarketMode.FUTURES, env.isTestnet, rawSym, takeProfitPrice)
        val effectiveTick = lotFilter.tickSize ?: fallbackTickSize(rawSym, takeProfitPrice)
        // FLOOR for LONG TP & CEILING for SHORT TP keeps take-profit conservatively inside target
        val (quantizedTp, tpStr) = quantizeStopPrice(takeProfitPrice, effectiveTick, side == TradeSide.LONG)
        if (quantizedTp <= 0.0) {
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "Take profit price $takeProfitPrice quantized to $tpStr for $rawSym (tickSize=$effectiveTick)",
                    userMessage = "Giá Take Profit $symbol không hợp lệ theo bước giá sàn (${effectiveTick.stripTrailingZeros().toPlainString()})."
                )
            )
        }

        val closeSide = if (side == TradeSide.LONG) "SELL" else "BUY"
        val orderQuery = "symbol=$rawSym&side=$closeSide&type=TAKE_PROFIT_MARKET&stopPrice=$tpStr&closePosition=true&workingType=MARK_PRICE&priceProtect=true"
        val safeExistingId = sanitizeOrderId(existingTpOrderId)
        val bases = resolvedFuturesBases(env)
        var lastResp: Pair<Boolean, String> = false to ""
        var sawPermissionError = false
        var lastPermDetail = ""
        var anyPriorTpGone = false

        for (base in bases) {
            var priorTpGone = false
            if (safeExistingId.isNotEmpty()) {
                val cancelResp = signedRequest(
                    "DELETE",
                    base,
                    "/fapi/v1/order",
                    "symbol=$rawSym&orderId=$safeExistingId",
                    cleanCreds
                )
                if (cancelResp.first) {
                    priorTpGone = true
                } else {
                    if (isApiKeyPermissionError(cancelResp.second)) {
                        sawPermissionError = true
                        lastPermDetail = parseBinanceError(cancelResp.second)
                    }
                    if (env.isTestnet && shouldTryNextFuturesHost(cancelResp.second)) {
                        lastResp = cancelResp
                        continue
                    }
                    if (isUnknownOrderError(cancelResp.second)) {
                        priorTpGone = true
                    } else {
                        logger.w(
                            FEATURE,
                            LAYER,
                            "Failed canceling prior Binance Futures TAKE_PROFIT_MARKET before replace",
                            context = mapOf(
                                "symbol" to rawSym,
                                "orderId" to safeExistingId,
                                "detail" to parseBinanceError(cancelResp.second)
                            )
                        )
                    }
                }
            }

            var placeResp = signedRequest("POST", base, "/fapi/v1/order", orderQuery, cleanCreds)
            if (!placeResp.first && isClosePositionOrderExistsError(placeResp.second)) {
                val canceled = cancelExistingClosePositionOrders(
                    base,
                    rawSym,
                    closeSide,
                    "TAKE_PROFIT_MARKET",
                    cleanCreds
                )
                if (canceled > 0) {
                    priorTpGone = true
                    placeResp = signedRequest("POST", base, "/fapi/v1/order", orderQuery, cleanCreds)
                }
            }

            if (placeResp.first) {
                if (env.isTestnet) {
                    preferredTestnetFuturesBase = base
                }
                val newOrderId = try {
                    JSONObject(placeResp.second).optString("orderId", "")
                } catch (t: Throwable) {
                    logger.w(FEATURE, LAYER, "TAKE_PROFIT_MARKET succeeded but could not parse orderId", throwable = t)
                    ""
                }
                return@withContext AppResult.Success(newOrderId)
            }

            if (isApiKeyPermissionError(placeResp.second)) {
                sawPermissionError = true
                lastPermDetail = parseBinanceError(placeResp.second)
            }
            lastResp = placeResp
            if (priorTpGone) {
                anyPriorTpGone = true
                break
            }
            if (env.isTestnet && shouldTryNextFuturesHost(placeResp.second)) {
                continue
            }
            break
        }

        val detail = parseBinanceError(lastResp.second)
        val useTestnetPermFallback = !anyPriorTpGone && env.isTestnet && (
            isApiKeyPermissionError(lastResp.second) ||
                (sawPermissionError && shouldTryNextFuturesHost(lastResp.second))
            )
        if (useTestnetPermFallback) {
            val permDetail = lastPermDetail.ifBlank { detail }
            logger.w(
                FEATURE,
                LAYER,
                "Binance Futures Testnet trả lỗi quyền API khi đồng bộ TAKE_PROFIT_MARKET ($permDetail); duy trì theo dõi TP cục bộ",
                context = mapOf("symbol" to rawSym, "takeProfitPrice" to tpStr)
            )
            return@withContext AppResult.Success("")
        }

        val userMsg = if (isWouldImmediatelyTriggerError(lastResp.second)) {
            "Giá Take Profit $symbol @ $tpStr quá sát giá thị trường (Mark Price) — sàn từ chối (-2021)"
        } else {
            "Không đồng bộ được lệnh TAKE_PROFIT_MARKET $symbol @ $tpStr lên Binance Futures: ${detail.ifBlank { "Lỗi kết nối sàn" }}"
        }

        AppResult.Failure(
            AppError.BotExecutionError(
                technicalMessage = "Binance Futures TAKE_PROFIT_MARKET sync rejected ($rawSym $closeSide @ $tpStr): $detail",
                userMessage = userMsg,
                survivingTakeProfitOrderId = if (anyPriorTpGone) "" else null
            )
        )
    }

    override suspend fun cancelTakeProfitOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        marketMode: MarketMode,
        tpOrderId: String
    ): AppResult<Unit> = cancelFuturesConditionalOrder(
        env = env,
        creds = creds,
        symbol = symbol,
        marketMode = marketMode,
        orderId = tpOrderId,
        orderLabel = "TAKE_PROFIT_MARKET"
    )

    private suspend fun cancelFuturesConditionalOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        marketMode: MarketMode,
        orderId: String,
        orderLabel: String
    ): AppResult<Unit> = withContext(dispatchers.io) {
        val safeOrderId = sanitizeOrderId(orderId)
        if (marketMode != MarketMode.FUTURES || safeOrderId.isEmpty()) {
            return@withContext AppResult.Success(Unit)
        }
        val cleanCreds = CredentialSanitizer.sanitize(creds)
        val hasKeys = cleanCreds.apiKey.isNotBlank() && cleanCreds.apiSecret.isNotBlank()
        if (!hasKeys) {
            return@withContext AppResult.Success(Unit)
        }

        val rawSym = toRawSymbol(symbol)
        val bases = resolvedFuturesBases(env)
        var lastResp: Pair<Boolean, String> = false to ""
        var sawPermissionError = false
        var lastPermDetail = ""

        for (base in bases) {
            val resp = signedRequest(
                "DELETE",
                base,
                "/fapi/v1/order",
                "symbol=$rawSym&orderId=$safeOrderId",
                cleanCreds
            )
            if (resp.first || isUnknownOrderError(resp.second)) {
                if (env.isTestnet && resp.first) {
                    preferredTestnetFuturesBase = base
                }
                return@withContext AppResult.Success(Unit)
            }
            if (isApiKeyPermissionError(resp.second)) {
                sawPermissionError = true
                lastPermDetail = parseBinanceError(resp.second)
            }
            lastResp = resp
            if (env.isTestnet && shouldTryNextFuturesHost(resp.second)) {
                continue
            }
            break
        }

        val detail = parseBinanceError(lastResp.second)
        val useTestnetPermFallback = env.isTestnet && (
            isApiKeyPermissionError(lastResp.second) ||
                (sawPermissionError && shouldTryNextFuturesHost(lastResp.second))
            )
        if (useTestnetPermFallback) {
            val permDetail = lastPermDetail.ifBlank { detail }
            logger.w(
                FEATURE,
                LAYER,
                "Binance Futures Testnet trả lỗi quyền API khi hủy $orderLabel #$safeOrderId ($permDetail); bỏ qua an toàn",
                context = mapOf("symbol" to rawSym, "orderId" to safeOrderId)
            )
            return@withContext AppResult.Success(Unit)
        }

        AppResult.Failure(
            AppError.BotExecutionError(
                technicalMessage = "Failed canceling Binance Futures $orderLabel #$safeOrderId ($rawSym): $detail",
                userMessage = "Không hủy được lệnh $orderLabel #$safeOrderId ($symbol) trên Binance: ${detail.ifBlank { "Lỗi kết nối sàn" }}"
            )
        )
    }

    private fun isFuturesPositionFlatOnHost(
        base: String,
        rawSym: String,
        side: TradeSide,
        cleanCreds: PlatformCredentials
    ): Boolean {
        val riskResp = signedRequest("GET", base, "/fapi/v2/positionRisk", "symbol=$rawSym", cleanCreds)
        if (!riskResp.first || !riskResp.second.trim().startsWith("[")) {
            return false
        }
        return try {
            val arr = JSONArray(riskResp.second)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rowSym = o.optString("symbol", "").uppercase(Locale.US)
                if (rowSym.isNotBlank() && rowSym != rawSym) continue
                val posAmt = o.optString("positionAmt", "0").toDoubleOrNull() ?: 0.0
                if (!posAmt.isFinite()) continue
                val posSide = o.optString("positionSide", "").uppercase(Locale.US)
                val isMatchingOpen = when (side) {
                    TradeSide.LONG -> posAmt > 1e-12 && (posSide.isBlank() || posSide == "BOTH" || posSide == "LONG")
                    TradeSide.SHORT -> posAmt < -1e-12 && (posSide.isBlank() || posSide == "BOTH" || posSide == "SHORT")
                }
                if (isMatchingOpen) return false
            }
            true
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing positionRisk during -2022 verification", context = mapOf("symbol" to rawSym), throwable = t)
            false
        }
    }

    private fun cancelExistingClosePositionOrders(
        base: String,
        rawSym: String,
        closeSide: String,
        orderType: String,
        cleanCreds: PlatformCredentials
    ): Int {
        val openResp = signedRequest("GET", base, "/fapi/v1/openOrders", "symbol=$rawSym", cleanCreds)
        if (!openResp.first || !openResp.second.trim().startsWith("[")) {
            return 0
        }
        var canceledCount = 0
        try {
            val arr = JSONArray(openResp.second)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val type = o.optString("type", "").uppercase(Locale.US)
                val ordSide = o.optString("side", "").uppercase(Locale.US)
                val closePos = o.optBoolean("closePosition", false) ||
                    o.optString("closePosition", "").equals("true", ignoreCase = true)
                val ordId = sanitizeOrderId(o.optString("orderId", ""))
                if (type == orderType && ordSide == closeSide && closePos && ordId.isNotEmpty()) {
                    val delResp = signedRequest(
                        "DELETE",
                        base,
                        "/fapi/v1/order",
                        "symbol=$rawSym&orderId=$ordId",
                        cleanCreds
                    )
                    if (delResp.first || isUnknownOrderError(delResp.second)) {
                        canceledCount++
                    }
                }
            }
        } catch (t: Throwable) {
            logger.w(
                FEATURE,
                LAYER,
                "Failed parsing openOrders during -4130 recovery",
                context = mapOf("symbol" to rawSym, "orderType" to orderType),
                throwable = t
            )
        }
        return canceledCount
    }

    override fun getAvailableSymbols(): List<String> =
        analysisEngine.priorityCryptoCoins
            .map { "$it/USDT" }
            .filter { !analysisEngine.isStablecoin(it) && !analysisEngine.isNonCryptoStockOrIndex(it) }

    private fun estimateUsdValue(asset: String, amount: Double): Double {
        if (asset == "USDT" || asset == "USDC" || asset == "BUSD" || asset == "FDUSD" ||
            asset == "DAI" || asset == "TUSD" || asset == "USDP"
        ) {
            return amount
        }
        val p = cachedPrices["$asset/USDT"] ?: 0.0
        return if (p > 0.0) amount * p else 0.0
    }

    private fun resolvedFuturesBases(env: AccountEnv): List<String> {
        if (!env.isTestnet) return listOf(MAINNET_FUTURES_BASE)
        val preferred = preferredTestnetFuturesBase
        return if (preferred != null && preferred in TESTNET_FUTURES_BASES) {
            listOf(preferred) + TESTNET_FUTURES_BASES.filterNot { it == preferred }
        } else {
            TESTNET_FUTURES_BASES
        }
    }

    private fun resolvedSpotBases(env: AccountEnv): List<String> {
        if (!env.isTestnet) return listOf(MAINNET_SPOT_BASE)
        val preferred = preferredTestnetSpotBase
        return if (preferred != null && preferred in TESTNET_SPOT_BASES) {
            listOf(preferred) + TESTNET_SPOT_BASES.filterNot { it == preferred }
        } else {
            TESTNET_SPOT_BASES
        }
    }

    private fun shouldTryNextAuthHost(body: String): Boolean {
        if (body.isBlank()) return true
        if (isApiKeyPermissionError(body)) return true
        return !body.trimStart().startsWith("{")
    }

    private fun shouldTryNextFuturesHost(body: String): Boolean = shouldTryNextAuthHost(body)

    private fun signedFuturesGetArray(
        env: AccountEnv,
        path: String,
        creds: PlatformCredentials
    ): Pair<Boolean, String> {
        val bases = resolvedFuturesBases(env)
        var lastResp: Pair<Boolean, String> = false to ""
        for (base in bases) {
            val resp = signedRequest("GET", base, path, "", creds)
            if (resp.first && resp.second.trim().startsWith("[")) {
                if (env.isTestnet) {
                    preferredTestnetFuturesBase = base
                }
                return resp
            }
            lastResp = resp
            if (!env.isTestnet) break
        }
        return lastResp
    }

    private fun signedSpotGetObject(
        env: AccountEnv,
        path: String,
        creds: PlatformCredentials
    ): Pair<Boolean, String> {
        val bases = if (env.isTestnet) resolvedSpotBases(env) else MAINNET_AUTH_SPOT_BASES
        var lastResp: Pair<Boolean, String> = false to ""
        for (base in bases) {
            val resp = signedRequest("GET", base, path, "", creds)
            val trimmed = resp.second.trim()
            if (resp.first && trimmed.startsWith("{")) {
                if (env.isTestnet) {
                    preferredTestnetSpotBase = base
                }
                return resp
            }
            lastResp = resp
            if (!env.isTestnet) {
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) break
                continue
            }
            if (!shouldTryNextAuthHost(resp.second)) break
        }
        return lastResp
    }

    private fun signedMainnetSapiGetObject(
        path: String,
        params: String,
        creds: PlatformCredentials
    ): Pair<Boolean, String> {
        var lastResp: Pair<Boolean, String> = false to ""
        for (base in MAINNET_AUTH_SPOT_BASES) {
            val resp = signedRequest("GET", base, path, params, creds)
            val trimmed = resp.second.trim()
            if (resp.first && trimmed.startsWith("{")) {
                return resp
            }
            lastResp = resp
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) break
        }
        return lastResp
    }

    private fun signedMainnetSapiPostArray(
        path: String,
        params: String,
        creds: PlatformCredentials
    ): Pair<Boolean, String> {
        var lastResp: Pair<Boolean, String> = false to ""
        for (base in MAINNET_AUTH_SPOT_BASES) {
            val resp = signedRequest("POST", base, path, params, creds)
            val trimmed = resp.second.trim()
            if (resp.first && trimmed.startsWith("[")) {
                return resp
            }
            lastResp = resp
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) break
        }
        return lastResp
    }

    private fun selectMostInformativeAuthError(futuresBody: String, spotBody: String): String {
        val fErr = parseBinanceError(futuresBody)
        val sErr = parseBinanceError(spotBody)
        if (sErr.isBlank()) return fErr
        if (fErr.isBlank()) return sErr

        // Never let Futures' generic -2015 hide a specific Spot error (-1021 clock drift, -1022 bad secret, network error)
        val fIsPerm = isApiKeyPermissionError(futuresBody)
        val sIsPerm = isApiKeyPermissionError(spotBody)
        return when {
            fIsPerm && !sIsPerm -> sErr
            !fIsPerm && sIsPerm -> fErr
            else -> sErr
        }
    }

    private fun buildAuthFailureUserMessage(env: AccountEnv, errDetail: String): String {
        if (errDetail.isBlank()) {
            return "Xác thực Binance ${env.id} thất bại: Sai API Key/Secret hoặc lỗi mạng."
        }
        return when {
            errDetail.contains("-1021") ->
                "Xác thực Binance ${env.id} thất bại ($errDetail): Đồng hồ thiết bị bị lệch so với máy chủ Binance. Hãy bật đồng bộ giờ tự động trên máy!"
            errDetail.contains("-1022") ->
                "Xác thực Binance ${env.id} thất bại ($errDetail): Chữ ký Secret Key không khớp! Kiểm tra lại API Secret đã dán đủ và không bị thừa ký tự."
            errDetail.contains("-2014") ->
                "Xác thực Binance ${env.id} thất bại ($errDetail): Định dạng API Key không hợp lệ."
            errDetail.contains("-2015") && env.isTestnet ->
                "Xác thực Binance TESTNET thất bại ($errDetail). Lưu ý: Không dán nhầm Key Mainnet vào Testnet; Key Testnet cần là loại HMAC-SHA256 từ testnet.binance.vision, testnet.binancefuture.com hoặc demo.binance.com và mở quyền Reading/Trading (không chặn IP)."
            errDetail.contains("-2015") ->
                "Xác thực Binance MAINNET thất bại ($errDetail). Kiểm tra không dán nhầm Key Testnet, đã bật quyền Reading/Spot/Futures và không chặn IP."
            else ->
                "Xác thực Binance ${env.id} thất bại: $errDetail"
        }
    }

    private fun lotFilterKey(marketMode: MarketMode, isTestnet: Boolean, rawSym: String): String =
        "${marketMode.id}_${if (isTestnet) "TESTNET" else "MAINNET"}_${rawSym.uppercase(Locale.US)}"

    private fun resolveLotFilter(
        marketMode: MarketMode,
        isTestnet: Boolean,
        rawSym: String,
        refPrice: Double
    ): SymbolLotFilter {
        val cleanSym = rawSym.uppercase(Locale.US)
        val key = lotFilterKey(marketMode, isTestnet, cleanSym)
        lotFilters[key]?.let { return it }

        ensureLotFiltersLoaded(marketMode, isTestnet, cleanSym)
        return lotFilters[key] ?: fallbackLotFilter(cleanSym, marketMode, refPrice)
    }

    private fun ensureLotFiltersLoaded(
        marketMode: MarketMode,
        isTestnet: Boolean,
        targetSym: String
    ) {
        val bucket = "${marketMode.id}_${if (isTestnet) "TESTNET" else "MAINNET"}"
        val loadedFlag = exchangeInfoLoaded.computeIfAbsent(bucket) { AtomicBoolean(false) }

        if (marketMode == MarketMode.SPOT) {
            val spotBases = if (isTestnet) {
                resolvedSpotBases(AccountEnv.TESTNET) + SPOT_MIRRORS
            } else {
                SPOT_MIRRORS
            }
            val symAttemptKey = "${bucket}_$targetSym"
            val now = System.currentTimeMillis()
            val lastAttempt = exchangeInfoLastAttemptMs[symAttemptKey] ?: 0L
            if (now - lastAttempt < EXCHANGE_INFO_RETRY_COOLDOWN_MS) return
            exchangeInfoLastAttemptMs[symAttemptKey] = now
            for (base in spotBases) {
                val res = httpGet("$base/api/v3/exchangeInfo?symbol=$targetSym")
                if (res is AppResult.Success) {
                    val count = parseExchangeInfoFilters(res.data, MarketMode.SPOT, isTestnet)
                    if (count > 0) {
                        loadedFlag.set(true)
                        return
                    }
                }
            }
            return
        }

        if (loadedFlag.get()) return
        val now = System.currentTimeMillis()
        val lastAttempt = exchangeInfoLastAttemptMs[bucket] ?: 0L
        if (now - lastAttempt < EXCHANGE_INFO_RETRY_COOLDOWN_MS) return
        exchangeInfoLastAttemptMs[bucket] = now

        val futuresUrls = if (isTestnet) {
            resolvedFuturesBases(AccountEnv.TESTNET).map { "$it/fapi/v1/exchangeInfo" } +
                FUTURES_MIRRORS.map { "$it/fapi/v1/exchangeInfo" }
        } else {
            FUTURES_MIRRORS.map { "$it/fapi/v1/exchangeInfo" }
        }

        for (url in futuresUrls) {
            val res = httpGet(url)
            if (res is AppResult.Success) {
                val count = parseExchangeInfoFilters(res.data, MarketMode.FUTURES, isTestnet)
                if (count > 0) {
                    loadedFlag.set(true)
                    logger.d(
                        FEATURE,
                        LAYER,
                        "Loaded Binance Futures exchangeInfo lot filters",
                        context = mapOf("count" to count, "isTestnet" to isTestnet)
                    )
                    return
                }
            }
        }
    }

    private fun parseExchangeInfoFilters(
        jsonText: String,
        marketMode: MarketMode,
        isTestnet: Boolean
    ): Int {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return 0
        return try {
            val root = JSONObject(trimmed)
            val symbols = root.optJSONArray("symbols") ?: return 0
            var parsedCount = 0
            for (i in 0 until symbols.length()) {
                val symObj = symbols.optJSONObject(i) ?: continue
                val rawSym = symObj.optString("symbol", "").trim().uppercase(Locale.US)
                if (rawSym.isBlank()) continue

                val status = symObj.optString("status", "").trim().uppercase(Locale.US)
                val contractType = symObj.optString("contractType", "").trim().uppercase(Locale.US)
                val underlyingType = symObj.optString("underlyingType", "").trim().uppercase(Locale.US)
                val subTypes = symObj.optJSONArray("underlyingSubType")
                var hasNonCryptoSubType = false
                if (subTypes != null) {
                    for (k in 0 until subTypes.length()) {
                        val sub = subTypes.optString(k, "").trim().lowercase(Locale.US)
                        if (sub.isNotEmpty() && NON_CRYPTO_SUBTYPE_KEYWORDS.any { kw -> sub.contains(kw) }) {
                            hasNonCryptoSubType = true
                            break
                        }
                    }
                }
                val isNonTrading = status.isNotEmpty() && status != "TRADING"
                val isNonPerpetualFutures = marketMode == MarketMode.FUTURES &&
                    contractType.isNotEmpty() &&
                    contractType != "PERPETUAL"
                val isNonCoinUnderlying = underlyingType.isNotEmpty() && underlyingType != "COIN"
                val isNonCrypto = isNonCoinUnderlying || hasNonCryptoSubType
                if (isNonCrypto) {
                    nonCryptoSymbolsCache.add(rawSym)
                } else if (underlyingType == "COIN") {
                    nonCryptoSymbolsCache.remove(rawSym)
                }
                val modeInactiveSet = inactiveSymbolsByMode.computeIfAbsent(marketMode) {
                    ConcurrentHashMap.newKeySet()
                }
                if (isNonTrading || isNonPerpetualFutures) {
                    modeInactiveSet.add(rawSym)
                } else if (status == "TRADING") {
                    modeInactiveSet.remove(rawSym)
                }

                val filters = symObj.optJSONArray("filters") ?: continue

                var lotStep: BigDecimal? = null
                var lotMinQty: BigDecimal? = null
                var marketStep: BigDecimal? = null
                var marketMinQty: BigDecimal? = null
                var priceTickSize: BigDecimal? = null
                var minNotional = 5.0

                for (j in 0 until filters.length()) {
                    val f = filters.optJSONObject(j) ?: continue
                    when (f.optString("filterType", "").uppercase(Locale.US)) {
                        "PRICE_FILTER" -> {
                            priceTickSize = parsePositiveBigDecimal(f.optString("tickSize", ""))
                        }
                        "LOT_SIZE" -> {
                            lotStep = parsePositiveBigDecimal(f.optString("stepSize", ""))
                            lotMinQty = parsePositiveBigDecimal(f.optString("minQty", ""))
                        }
                        "MARKET_LOT_SIZE" -> {
                            marketStep = parsePositiveBigDecimal(f.optString("stepSize", ""))
                            marketMinQty = parsePositiveBigDecimal(f.optString("minQty", ""))
                        }
                        "MIN_NOTIONAL", "NOTIONAL" -> {
                            val notionalVal = f.optString("notional", "").toDoubleOrNull()
                                ?: f.optString("minNotional", "").toDoubleOrNull()
                            if (notionalVal != null && notionalVal.isFinite() && notionalVal > 0.0) {
                                minNotional = notionalVal
                            }
                        }
                    }
                }

                val effectiveStep = maxPositiveBigDecimal(lotStep, marketStep) ?: continue
                val effectiveMinQty = maxPositiveBigDecimal(lotMinQty, marketMinQty) ?: effectiveStep
                lotFilters[lotFilterKey(marketMode, isTestnet, rawSym)] = SymbolLotFilter(
                    stepSize = effectiveStep.stripTrailingZeros(),
                    minQty = effectiveMinQty.stripTrailingZeros(),
                    minNotional = minNotional,
                    tickSize = priceTickSize?.stripTrailingZeros()
                )
                parsedCount++
            }
            parsedCount
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing Binance exchangeInfo filters", throwable = t)
            0
        }
    }

    private fun fallbackLotFilter(
        rawSym: String,
        marketMode: MarketMode,
        refPrice: Double
    ): SymbolLotFilter {
        val sym = rawSym.uppercase(Locale.US)
        val stepStr = when (sym) {
            "BTCUSDT", "ETHUSDT" -> "0.001"
            "BNBUSDT", "SOLUSDT", "AVAXUSDT", "LINKUSDT", "LTCUSDT", "BCHUSDT", "AAVEUSDT", "TAOUSDT" -> "0.01"
            "XRPUSDT", "ADAUSDT", "DOGEUSDT", "TRXUSDT", "SUIUSDT", "DOTUSDT", "UNIUSDT",
            "NEARUSDT", "APTUSDT", "ARBUSDT", "OPUSDT", "TONUSDT", "HBARUSDT", "XLMUSDT",
            "FILUSDT", "ATOMUSDT", "INJUSDT", "TIAUSDT", "SEIUSDT", "WIFUSDT", "RENDERUSDT", "FETUSDT" ->
                if (marketMode == MarketMode.FUTURES) "1" else "0.1"
            "PEPEUSDT", "1000PEPEUSDT", "SHIBUSDT", "1000SHIBUSDT", "BONKUSDT", "1000BONKUSDT", "FLOKIUSDT" -> "1"
            else -> when {
                refPrice >= 1_000.0 -> "0.001"
                refPrice >= 10.0 -> "0.01"
                refPrice >= 1.0 -> if (marketMode == MarketMode.FUTURES) "1" else "0.1"
                else -> "1"
            }
        }
        val step = BigDecimal(stepStr)
        val tick = fallbackTickSize(sym, refPrice)
        return SymbolLotFilter(stepSize = step, minQty = step, minNotional = 5.0, tickSize = tick)
    }

    private fun fallbackTickSize(rawSym: String, refPrice: Double): BigDecimal {
        val sym = rawSym.uppercase(Locale.US)
        val tickStr = when (sym) {
            "BTCUSDT" -> "0.1"
            "ETHUSDT", "BNBUSDT", "SOLUSDT", "BCHUSDT", "LTCUSDT", "AAVEUSDT", "TAOUSDT" -> "0.01"
            "AVAXUSDT", "LINKUSDT", "INJUSDT", "UNIUSDT", "FILUSDT", "ATOMUSDT",
            "TONUSDT", "NEARUSDT", "APTUSDT", "DOTUSDT", "TIAUSDT" -> "0.001"
            "DOGEUSDT", "XRPUSDT", "ADAUSDT", "TRXUSDT", "SUIUSDT", "ARBUSDT", "OPUSDT",
            "HBARUSDT", "XLMUSDT", "SEIUSDT", "WIFUSDT", "RENDERUSDT", "FETUSDT" -> "0.0001"
            "PEPEUSDT", "1000PEPEUSDT", "SHIBUSDT", "1000SHIBUSDT", "BONKUSDT", "1000BONKUSDT", "FLOKIUSDT" -> "0.0000001"
            else -> when {
                refPrice >= 10_000.0 -> "0.1"
                refPrice >= 100.0 -> "0.01"
                refPrice >= 1.0 -> "0.001"
                refPrice >= 0.01 -> "0.0001"
                refPrice >= 0.001 -> "0.00001"
                else -> "0.0000001"
            }
        }
        return BigDecimal(tickStr)
    }

    private fun parsePositiveBigDecimal(raw: String): BigDecimal? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        return try {
            val bd = BigDecimal(clean)
            if (bd > BigDecimal.ZERO) bd else null
        } catch (t: NumberFormatException) {
            logger.d(FEATURE, LAYER, "Skipping non-numeric exchangeInfo filter value", context = mapOf("value" to clean.take(24)))
            null
        }
    }

    private fun maxPositiveBigDecimal(a: BigDecimal?, b: BigDecimal?): BigDecimal? = when {
        a == null -> b
        b == null -> a
        a >= b -> a
        else -> b
    }

    private fun parseKlines(jsonText: String): List<Candle> {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()
        return try {
            val arr = JSONArray(trimmed)
            val list = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.length() < 6) continue
                val ts = item.optLong(0, 0L)
                val open = item.optString(1).toDoubleOrNull() ?: continue
                val high = item.optString(2).toDoubleOrNull() ?: continue
                val low = item.optString(3).toDoubleOrNull() ?: continue
                val close = item.optString(4).toDoubleOrNull() ?: continue
                val rawVol = item.optString(5).toDoubleOrNull() ?: 0.0
                val vol = if (rawVol.isFinite() && rawVol >= 0.0) rawVol else 0.0
                val takerBuy = if (item.length() >= 10) {
                    val rawTakerBuy = item.optString(9, "0").toDoubleOrNull() ?: 0.0
                    if (rawTakerBuy.isFinite() && rawTakerBuy > 0.0 && vol > 0.0) {
                        rawTakerBuy.coerceAtMost(vol)
                    } else {
                        0.0
                    }
                } else {
                    0.0
                }
                if (ts > 0L && close.isFinite() && close > 0.0) {
                    list.add(Candle(ts, open, high, low, close, vol, takerBuyVolume = takerBuy))
                }
            }
            list
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing Binance klines array", throwable = t)
            emptyList()
        }
    }

    private fun parseTickers(
        jsonText: String,
        marketMode: MarketMode = MarketMode.FUTURES
    ): List<MarketPairTicker> {
        val trimmed = jsonText.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("[")) return emptyList()
        val modeInactive = inactiveSymbolsByMode[marketMode]
        return try {
            val arr = JSONArray(trimmed)
            val list = ArrayList<MarketPairTicker>(256)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val rawSym = o.optString("symbol", "").trim()
                val rawUpper = rawSym.uppercase(Locale.US)
                if (!rawUpper.endsWith("USDT") || rawUpper.length <= 4) continue
                if (rawUpper in nonCryptoSymbolsCache) continue
                if (modeInactive != null && rawUpper in modeInactive) continue
                val canonical = toCanonicalSymbol(rawUpper)
                if (analysisEngine.isStablecoin(canonical)) continue
                if (analysisEngine.isNonCryptoStockOrIndex(canonical)) continue

                val price = o.optString("lastPrice", "").toDoubleOrNull() ?: continue
                val quoteVol = o.optString("quoteVolume", "").toDoubleOrNull() ?: 0.0
                if (!price.isFinite() || price <= 0.0 || quoteVol <= 0.0) continue

                val changePct = o.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0
                val high24 = o.optString("highPrice", "0").toDoubleOrNull() ?: price
                val low24 = o.optString("lowPrice", "0").toDoubleOrNull() ?: price
                val (tier, tierLabel) = analysisEngine.classifyTier(canonical, quoteVol)

                list.add(
                    MarketPairTicker(
                        symbol = canonical,
                        price = price,
                        change24h = changePct,
                        high24h = high24,
                        low24h = low24,
                        volumeUsdt = quoteVol,
                        quoteCurrency = "USDT",
                        capTier = tier,
                        capTierLabel = tierLabel
                    )
                )
            }
            list.sortedWith(
                compareByDescending<MarketPairTicker> { it.volumeUsdt }
                    .thenBy { it.capTier }
            )
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing Binance 24h tickers array", throwable = t)
            emptyList()
        }
    }

    private fun httpGet(url: String): AppResult<String> {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    AppResult.Failure(
                        AppError.NetworkError(
                            technicalMessage = "HTTP ${resp.code} for $url",
                            httpCode = resp.code
                        )
                    )
                } else {
                    AppResult.Success(text)
                }
            }
        } catch (t: Throwable) {
            AppResult.Failure(
                AppError.NetworkError(
                    technicalMessage = "Network I/O error for $url: ${t.message}",
                    cause = t
                )
            )
        }
    }

    private fun syncServerTimeOffset(baseUrl: String): Long? {
        val timePath = if (baseUrl.contains("fapi", ignoreCase = true) ||
            baseUrl.contains("binancefuture", ignoreCase = true)
        ) {
            "/fapi/v1/time"
        } else {
            "/api/v3/time"
        }
        val res = httpGet("$baseUrl$timePath")
        if (res is AppResult.Failure) return null
        return try {
            val serverTime = JSONObject((res as AppResult.Success).data).optLong("serverTime", 0L)
            if (serverTime <= 0L) return null
            val offset = serverTime - System.currentTimeMillis()
            serverTimeOffsetMsByHost[baseUrl] = offset
            logger.d(
                FEATURE,
                LAYER,
                "Synchronized Binance server time offset",
                context = mapOf("host" to baseUrl, "offsetMs" to offset)
            )
            offset
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Failed parsing Binance serverTime response", context = mapOf("host" to baseUrl), throwable = t)
            null
        }
    }

    private fun signedRequest(
        method: String,
        baseUrl: String,
        path: String,
        params: String,
        creds: PlatformCredentials,
        allowTimeSyncRetry: Boolean = true
    ): Pair<Boolean, String> {
        val cleanKey = CredentialSanitizer.sanitizeToken(creds.apiKey)
        val cleanSecret = CredentialSanitizer.sanitizeToken(creds.apiSecret)
        val attempt = executeSingleSignedRequest(
            method = method,
            baseUrl = baseUrl,
            path = path,
            params = params,
            apiKey = cleanKey,
            apiSecret = cleanSecret,
            offsetMs = serverTimeOffsetMsByHost[baseUrl] ?: 0L
        )
        if (!attempt.first && allowTimeSyncRetry && isTimestampDriftError(attempt.second)) {
            val syncedOffset = syncServerTimeOffset(baseUrl)
            if (syncedOffset != null) {
                return executeSingleSignedRequest(
                    method = method,
                    baseUrl = baseUrl,
                    path = path,
                    params = params,
                    apiKey = cleanKey,
                    apiSecret = cleanSecret,
                    offsetMs = syncedOffset
                )
            }
        }
        return attempt
    }

    private fun executeSingleSignedRequest(
        method: String,
        baseUrl: String,
        path: String,
        params: String,
        apiKey: String,
        apiSecret: String,
        offsetMs: Long
    ): Pair<Boolean, String> {
        return try {
            val ts = System.currentTimeMillis() + offsetMs
            val query = buildString {
                if (params.isNotBlank()) {
                    append(params)
                    append("&")
                }
                append("recvWindow=")
                append(RECV_WINDOW_MS)
                append("&timestamp=")
                append(ts)
            }
            val sig = hmacSha256Hex(query, apiSecret)
            val fullUrl = "$baseUrl$path?$query&signature=$sig"
            val builder = Request.Builder()
                .url(fullUrl)
                .header("X-MBX-APIKEY", apiKey)
                .header("Accept", "application/json")
            when {
                method.equals("POST", ignoreCase = true) -> builder.post(EMPTY_BODY)
                method.equals("DELETE", ignoreCase = true) -> builder.delete()
                else -> builder.get()
            }
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                resp.isSuccessful to text
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Signed Binance HTTP request failed", context = mapOf("path" to path), throwable = t)
            false to (t.message ?: "Network error")
        }
    }

    private fun parseBinanceError(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val o = JSONObject(body)
            val code = o.optInt("code", 0)
            val msg = o.optString("msg", "")
            if (msg.isNotBlank()) "[$code] $msg" else body.take(140)
        } catch (t: Throwable) {
            logger.d(FEATURE, LAYER, "Non-JSON Binance error body", context = mapOf("preview" to body.take(80)))
            body.take(140)
        }
    }

    private fun formatTimestamp(epochMs: Long): String {
        val fmt = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)
        return fmt.format(Date(epochMs))
    }
}
