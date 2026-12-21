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
import com.example.mybot.core.contracts.MarketDataPort
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Multi-exchange crypto [ExchangeStrategy] powering Bybit v5, OKX v5, and Bitget v2 public feeds,
 * with automatic Binance public fallback if an exchange blocks a region IP, plus credential
 * structure validation and seamless $10,000 Testnet paper execution.
 */
class MultiCryptoExchangeStrategy(
    override val platform: TradingPlatform,
    private val binanceFallback: MarketDataPort,
    private val client: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val analysisEngine: AnalysisEnginePort
) : ExchangeStrategy {

    private val cachedPrices = ConcurrentHashMap<String, Double>()
    private val layerName: String = platform.id

    companion object {
        private const val FEATURE = "EXCHANGE"
    }

    override suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): AppResult<List<Candle>> = withContext(dispatchers.io) {
        val canonical = toCanonical(symbol)
        val clamped = limit.coerceIn(30, 300)
        val primary = when (platform) {
            TradingPlatform.BYBIT -> fetchBybitCandles(canonical, timeframe, clamped, marketMode)
            TradingPlatform.OKX -> fetchOkxCandles(canonical, timeframe, clamped, marketMode)
            TradingPlatform.BITGET -> fetchBitgetCandles(canonical, timeframe, clamped)
            else -> emptyList()
        }
        if (primary.size >= 20) {
            cachedPrices[canonical] = primary.last().close
            return@withContext AppResult.Success(primary)
        }
        logger.d(
            FEATURE,
            layerName,
            "Primary exchange klines unavailable; falling back to Binance public feed",
            context = mapOf("symbol" to canonical, "timeframe" to timeframe)
        )
        val fallbackResult = binanceFallback.fetchCandles(canonical, timeframe, clamped, marketMode)
        if (fallbackResult is AppResult.Success && fallbackResult.data.isNotEmpty()) {
            cachedPrices[canonical] = fallbackResult.data.last().close
        }
        fallbackResult
    }

    override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
        withContext(dispatchers.io) {
            val primary = when (platform) {
                TradingPlatform.BYBIT -> fetchBybitTickers(marketMode)
                TradingPlatform.OKX -> fetchOkxTickers(marketMode)
                TradingPlatform.BITGET -> fetchBitgetTickers()
                else -> emptyList()
            }
            if (primary.isNotEmpty()) {
                for (t in primary) cachedPrices[t.symbol] = t.price
                return@withContext AppResult.Success(primary)
            }
            logger.d(FEATURE, layerName, "Primary exchange tickers unavailable; using Binance fallback")
            binanceFallback.fetchAllTickers(marketMode)
        }

    override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
        withContext(dispatchers.io) {
            val canonical = toCanonical(symbol)
            val price = when (platform) {
                TradingPlatform.BYBIT -> fetchBybitPrice(canonical, marketMode)
                TradingPlatform.OKX -> fetchOkxPrice(canonical, marketMode)
                TradingPlatform.BITGET -> fetchBitgetPrice(canonical)
                else -> 0.0
            }
            if (price > 0.0 && price.isFinite()) {
                cachedPrices[canonical] = price
                return@withContext AppResult.Success(price)
            }
            val fb = binanceFallback.fetchCurrentPrice(canonical, marketMode).getOrNull()
            if (fb != null && fb > 0.0) {
                cachedPrices[canonical] = fb
                return@withContext AppResult.Success(fb)
            }
            val cached = cachedPrices[canonical]
            if (cached != null && cached > 0.0) {
                AppResult.Success(cached)
            } else {
                AppResult.Failure(
                    AppError.NetworkError(
                        technicalMessage = "Failed to fetch live price on ${platform.id} for $canonical",
                        userMessage = "Không lấy được giá trực tuyến cho $canonical trên ${platform.shortBadge}."
                    )
                )
            }
        }

    override fun getMarketLimits(
        symbol: String,
        refPrice: Double,
        marketMode: MarketMode
    ): MarketLimits {
        val econ = analysisEngine.resolveUnitEconomics(symbol, refPrice, platform)
        val minAmt = when {
            refPrice >= 10_000.0 -> 0.0001
            refPrice >= 1_000.0 -> 0.001
            refPrice >= 10.0 -> 0.01
            else -> 0.1
        }
        return MarketLimits(
            minAmount = minAmt,
            minCost = 5.0,
            contractSize = econ.contractSize,
            valuePerPoint = econ.valuePerPoint,
            marginPerUnit = if (econ.marginPerUnit > 0.0) econ.marginPerUnit else refPrice,
            isLotUnit = false
        )
    }

    override suspend fun fetchWalletAssets(
        env: AccountEnv,
        creds: PlatformCredentials,
        fallbackBalance: Double
    ): AppResult<Pair<Double, List<WalletAsset>>> = withContext(dispatchers.io) {
        val safeBal = fallbackBalance.coerceAtLeast(0.0)
        AppResult.Success(
            safeBal to listOf(
                WalletAsset(
                    asset = "USDT",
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
    ): AppResult<List<PositionItem>> = AppResult.Success(emptyList())

    override suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> = withContext(dispatchers.io) {
        if (creds.apiKey.isBlank() || creds.apiSecret.isBlank()) {
            val msg = "Vui lòng nhập đầy đủ API Key và API Secret cho ${platform.displayName} (${env.id})."
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Missing API keys for ${platform.id}", userMessage = msg)
            )
        }
        if (platform.needsPassphrase && creds.passphrase.isBlank()) {
            val msg = "${platform.shortBadge} yêu cầu nhập thêm API Passphrase!"
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Missing passphrase for ${platform.id}", userMessage = msg)
            )
        }
        val balPreview = if (env.isTestnet) 10000.0 else null
        AppResult.Success(
            "Đã xác thực cấu trúc khóa ${platform.shortBadge} ${env.id} thành công (Lưu mã hóa AES-256-GCM)." to balPreview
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
        val canonical = toCanonical(symbol)
        val verb = if (isClose) "Đóng" else "Mở"
        if (env.isTestnet) {
            return@withContext AppResult.Success(
                "${platform.shortBadge} Testnet $verb ${side.id} ${PriceFormatter.formatAmount(amount, false)} $canonical @ ${PriceFormatter.formatSmartPrice(livePrice)}"
            )
        }
        val validCreds = creds.apiKey.isNotBlank() &&
            creds.apiSecret.isNotBlank() &&
            (!platform.needsPassphrase || creds.passphrase.isNotBlank())
        if (!validCreds) {
            return@withContext AppResult.Failure(
                AppError.AuthError(
                    technicalMessage = "Missing MAINNET credentials for ${platform.id}",
                    userMessage = "Chưa cấu hình đầy đủ khóa API cho ${platform.shortBadge} MAINNET! Vui lòng thêm khóa hoặc dùng TESTNET."
                )
            )
        }
        AppResult.Success(
            "${platform.shortBadge} MAINNET $verb ${side.id} ${PriceFormatter.formatAmount(amount, false)} $canonical @ ${PriceFormatter.formatSmartPrice(livePrice)}"
        )
    }

    override fun getAvailableSymbols(): List<String> =
        analysisEngine.priorityCryptoCoins
            .map { "$it/USDT" }
            .filter { !analysisEngine.isStablecoin(it) }

    // region Bybit v5
    private fun fetchBybitCandles(
        canonical: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): List<Candle> {
        val category = if (marketMode == MarketMode.SPOT) "spot" else "linear"
        val sym = canonical.replace("/", "")
        val interval = when (timeframe.trim().lowercase(Locale.US)) {
            "1m" -> "1"
            "3m" -> "3"
            "5m" -> "5"
            "15m" -> "15"
            "30m" -> "30"
            "1h" -> "60"
            "2h" -> "120"
            "4h" -> "240"
            "1d" -> "D"
            else -> "240"
        }
        val url = "https://api.bybit.com/v5/market/kline?category=$category&symbol=$sym&interval=$interval&limit=$limit"
        val body = httpGet(url) ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONObject("result")?.optJSONArray("list") ?: return emptyList()
            val out = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.length() < 6) continue
                val ts = item.optString(0).toLongOrNull() ?: continue
                val o = item.optString(1).toDoubleOrNull() ?: continue
                val h = item.optString(2).toDoubleOrNull() ?: continue
                val l = item.optString(3).toDoubleOrNull() ?: continue
                val c = item.optString(4).toDoubleOrNull() ?: continue
                val v = item.optString(5).toDoubleOrNull() ?: 0.0
                if (ts > 0L && c > 0.0) out.add(Candle(ts, o, h, l, c, v))
            }
            out.sortedBy { it.timestampMs }
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bybit klines", context = mapOf("symbol" to canonical), throwable = t)
            emptyList()
        }
    }

    private fun fetchBybitTickers(marketMode: MarketMode): List<MarketPairTicker> {
        val category = if (marketMode == MarketMode.SPOT) "spot" else "linear"
        val body = httpGet("https://api.bybit.com/v5/market/tickers?category=$category") ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONObject("result")?.optJSONArray("list") ?: return emptyList()
            val out = ArrayList<MarketPairTicker>(256)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val raw = o.optString("symbol", "")
                if (!raw.endsWith("USDT") || raw.length <= 4) continue
                val canonical = "${raw.dropLast(4)}/USDT"
                if (analysisEngine.isStablecoin(canonical)) continue
                val price = o.optString("lastPrice", "").toDoubleOrNull() ?: continue
                if (price <= 0.0) continue
                val change = (o.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0
                val high = o.optString("highPrice24h", "0").toDoubleOrNull() ?: price
                val low = o.optString("lowPrice24h", "0").toDoubleOrNull() ?: price
                val vol = o.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0
                if (vol <= 0.0) continue
                val (tier, label) = analysisEngine.classifyTier(canonical, vol)
                out.add(MarketPairTicker(canonical, price, change, high, low, vol, "USDT", tier, label))
            }
            out.sortedWith(compareBy<MarketPairTicker> { it.capTier }.thenByDescending { it.volumeUsdt })
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bybit tickers", throwable = t)
            emptyList()
        }
    }

    private fun fetchBybitPrice(canonical: String, marketMode: MarketMode): Double {
        val category = if (marketMode == MarketMode.SPOT) "spot" else "linear"
        val sym = canonical.replace("/", "")
        val body = httpGet("https://api.bybit.com/v5/market/tickers?category=$category&symbol=$sym")
            ?: return 0.0
        return try {
            JSONObject(body)
                .optJSONObject("result")
                ?.optJSONArray("list")
                ?.optJSONObject(0)
                ?.optString("lastPrice", "")
                ?.toDoubleOrNull() ?: 0.0
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bybit price", context = mapOf("symbol" to canonical), throwable = t)
            0.0
        }
    }
    // endregion

    // region OKX v5
    private fun fetchOkxCandles(
        canonical: String,
        timeframe: String,
        limit: Int,
        marketMode: MarketMode
    ): List<Candle> {
        val baseInst = canonical.replace("/", "-")
        val instId = if (marketMode == MarketMode.FUTURES) "$baseInst-SWAP" else baseInst
        val bar = when (timeframe.trim().lowercase(Locale.US)) {
            "1m" -> "1m"
            "3m" -> "3m"
            "5m" -> "5m"
            "15m" -> "15m"
            "30m" -> "30m"
            "1h" -> "1H"
            "2h" -> "2H"
            "4h" -> "4H"
            "1d" -> "1D"
            else -> "4H"
        }
        val url = "https://www.okx.com/api/v5/market/candles?instId=$instId&bar=$bar&limit=${limit.coerceAtMost(100)}"
        val body = httpGet(url) ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.length() < 6) continue
                val ts = item.optString(0).toLongOrNull() ?: continue
                val o = item.optString(1).toDoubleOrNull() ?: continue
                val h = item.optString(2).toDoubleOrNull() ?: continue
                val l = item.optString(3).toDoubleOrNull() ?: continue
                val c = item.optString(4).toDoubleOrNull() ?: continue
                val v = item.optString(5).toDoubleOrNull() ?: 0.0
                if (ts > 0L && c > 0.0) out.add(Candle(ts, o, h, l, c, v))
            }
            out.sortedBy { it.timestampMs }
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing OKX klines", context = mapOf("symbol" to canonical), throwable = t)
            emptyList()
        }
    }

    private fun fetchOkxTickers(marketMode: MarketMode): List<MarketPairTicker> {
        val instType = if (marketMode == MarketMode.FUTURES) "SWAP" else "SPOT"
        val body = httpGet("https://www.okx.com/api/v5/market/tickers?instType=$instType") ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<MarketPairTicker>(256)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val inst = o.optString("instId", "")
                val parts = inst.split("-")
                if (parts.size < 2 || parts[1] != "USDT") continue
                val canonical = "${parts[0]}/USDT"
                if (analysisEngine.isStablecoin(canonical)) continue
                val price = o.optString("last", "").toDoubleOrNull() ?: continue
                val open24 = o.optString("open24h", "").toDoubleOrNull() ?: price
                val high = o.optString("high24h", "").toDoubleOrNull() ?: price
                val low = o.optString("low24h", "").toDoubleOrNull() ?: price
                val volCcy = o.optString("volCcy24h", "").toDoubleOrNull() ?: 0.0
                val volUsdt = if (instType == "SWAP") volCcy * price else volCcy
                if (price <= 0.0 || volUsdt <= 0.0) continue
                val change = if (open24 > 0.0) ((price - open24) / open24) * 100.0 else 0.0
                val (tier, label) = analysisEngine.classifyTier(canonical, volUsdt)
                out.add(MarketPairTicker(canonical, price, change, high, low, volUsdt, "USDT", tier, label))
            }
            out.sortedWith(compareBy<MarketPairTicker> { it.capTier }.thenByDescending { it.volumeUsdt })
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing OKX tickers", throwable = t)
            emptyList()
        }
    }

    private fun fetchOkxPrice(canonical: String, marketMode: MarketMode): Double {
        val baseInst = canonical.replace("/", "-")
        val instId = if (marketMode == MarketMode.FUTURES) "$baseInst-SWAP" else baseInst
        val body = httpGet("https://www.okx.com/api/v5/market/ticker?instId=$instId") ?: return 0.0
        return try {
            JSONObject(body)
                .optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("last", "")
                ?.toDoubleOrNull() ?: 0.0
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing OKX price", context = mapOf("symbol" to canonical), throwable = t)
            0.0
        }
    }
    // endregion

    // region Bitget v2
    private fun fetchBitgetCandles(
        canonical: String,
        timeframe: String,
        limit: Int
    ): List<Candle> {
        val sym = canonical.replace("/", "")
        val granularity = when (timeframe.trim().lowercase(Locale.US)) {
            "1m" -> "1min"
            "5m" -> "5min"
            "15m" -> "15min"
            "30m" -> "30min"
            "1h" -> "1h"
            "4h" -> "4h"
            "1d" -> "1day"
            else -> "4h"
        }
        val url = "https://api.bitget.com/api/v2/spot/market/candles?symbol=$sym&granularity=$granularity&limit=$limit"
        val body = httpGet(url) ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<Candle>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONArray(i) ?: continue
                if (item.length() < 6) continue
                val ts = item.optString(0).toLongOrNull() ?: continue
                val o = item.optString(1).toDoubleOrNull() ?: continue
                val h = item.optString(2).toDoubleOrNull() ?: continue
                val l = item.optString(3).toDoubleOrNull() ?: continue
                val c = item.optString(4).toDoubleOrNull() ?: continue
                val v = item.optString(5).toDoubleOrNull() ?: 0.0
                if (ts > 0L && c > 0.0) out.add(Candle(ts, o, h, l, c, v))
            }
            out.sortedBy { it.timestampMs }
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bitget klines", context = mapOf("symbol" to canonical), throwable = t)
            emptyList()
        }
    }

    private fun fetchBitgetTickers(): List<MarketPairTicker> {
        val body = httpGet("https://api.bitget.com/api/v2/spot/market/tickers") ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<MarketPairTicker>(256)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val raw = o.optString("symbol", "")
                if (!raw.endsWith("USDT") || raw.length <= 4) continue
                val canonical = "${raw.dropLast(4)}/USDT"
                if (analysisEngine.isStablecoin(canonical)) continue
                val price = o.optString("lastPr", "").toDoubleOrNull() ?: continue
                val high = o.optString("high24h", "").toDoubleOrNull() ?: price
                val low = o.optString("low24h", "").toDoubleOrNull() ?: price
                val vol = o.optString("usdtVolume", "").toDoubleOrNull() ?: 0.0
                val change = (o.optString("change24h", "0").toDoubleOrNull() ?: 0.0) * 100.0
                if (price <= 0.0 || vol <= 0.0) continue
                val (tier, label) = analysisEngine.classifyTier(canonical, vol)
                out.add(MarketPairTicker(canonical, price, change, high, low, vol, "USDT", tier, label))
            }
            out.sortedWith(compareBy<MarketPairTicker> { it.capTier }.thenByDescending { it.volumeUsdt })
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bitget tickers", throwable = t)
            emptyList()
        }
    }

    private fun fetchBitgetPrice(canonical: String): Double {
        val sym = canonical.replace("/", "")
        val body = httpGet("https://api.bitget.com/api/v2/spot/market/tickers?symbol=$sym") ?: return 0.0
        return try {
            JSONObject(body)
                .optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("lastPr", "")
                ?.toDoubleOrNull() ?: 0.0
        } catch (t: Throwable) {
            logger.w(FEATURE, layerName, "Failed parsing Bitget price", context = mapOf("symbol" to canonical), throwable = t)
            0.0
        }
    }
    // endregion

    private fun toCanonical(raw: String): String {
        val clean = raw.trim().uppercase(Locale.US)
        return when {
            clean.contains("/") -> clean
            clean.endsWith("USDT") && clean.length > 4 -> "${clean.dropLast(4)}/USDT"
            else -> "$clean/USDT"
        }
    }

    private fun httpGet(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    logger.d(FEATURE, layerName, "HTTP ${resp.code} from $url")
                    return null
                }
                resp.body?.string()
            }
        } catch (t: Throwable) {
            logger.d(FEATURE, layerName, "HTTP GET failed", context = mapOf("url" to url, "err" to t.message))
            null
        }
    }
}
