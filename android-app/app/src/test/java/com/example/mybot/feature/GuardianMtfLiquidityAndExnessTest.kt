package com.example.mybot.feature

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MtfFilterMode
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.TimeframeBiasSnapshot
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.RemoteCloudEngineClient
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.AdvisorNarrativeGenerator
import com.example.mybot.feature.analysis.domain.MarketCapRanker
import com.example.mybot.feature.analysis.domain.MultiTimeframeAnalyzer
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.MarketSizingParams
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive 100% offline JUnit 4 verification suite for Quant Terminal v5.5 covering:
 * - Pillar A: Multi-Timeframe Top-Down Analysis (`MultiTimeframeAnalyzer`), selectable AutoBot
 *   timeframe (`FOLLOW_CHART` vs explicit LTF), HTF caching & scalp/swing cooldowns.
 * - Pillar B: Hard Liquidity Filter (`MarketCapRanker`, `AutoTraderEngine`, `DefaultMarketRepository`).
 * - Pillar C: Tier 1 Exchange `TAKE_PROFIT_MARKET`, Tier 2 `BotGuardianService` keep-alive policy,
 *   and Tier 3 `RemoteCloudEngineClient` + AES-256-GCM `CredentialVault`.
 * - Pillar D: Exness MT5 Live Bridge Chart/Ticker/SL-TP integration & v5.5 state round-trip.
 */
class GuardianMtfLiquidityAndExnessTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private data class CapturedHttp(
        val method: String,
        val path: String,
        val params: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun captureHttp(request: Request): CapturedHttp {
        val params = LinkedHashMap<String, String>()
        for (name in request.url.queryParameterNames) {
            params[name] = request.url.queryParameter(name).orEmpty()
        }
        val headers = LinkedHashMap<String, String>()
        for (name in request.headers.names()) {
            headers[name] = request.header(name).orEmpty()
        }
        val bodyText = request.body?.let { rb ->
            val buf = Buffer()
            rb.writeTo(buf)
            buf.readUtf8()
        }.orEmpty()
        return CapturedHttp(
            method = request.method,
            path = request.url.encodedPath,
            params = params,
            headers = headers,
            body = bodyText
        )
    }

    private fun buildOfflineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()

    private fun buildTrendCandles(
        count: Int = 80,
        startPrice: Double = 100.0,
        stepPerBar: Double = 0.8,
        volume: Double = 5_000.0,
        startTsMs: Long = 1_700_000_000_000L,
        intervalMs: Long = 60_000L
    ): List<Candle> {
        val out = ArrayList<Candle>(count)
        var px = startPrice
        for (i in 0 until count) {
            val open = px
            val close = (px + stepPerBar).coerceAtLeast(1.0)
            val bodyHigh = maxOf(open, close)
            val bodyLow = minOf(open, close)
            val wick = kotlin.math.abs(stepPerBar) * 0.35 + 0.05
            out.add(
                Candle(
                    timestampMs = startTsMs + i * intervalMs,
                    open = open,
                    high = bodyHigh + wick,
                    low = (bodyLow - wick).coerceAtLeast(0.5),
                    close = close,
                    volume = volume
                )
            )
            px = close
        }
        return out
    }

    private fun mirrorCandles(source: List<Candle>, pivot: Double): List<Candle> =
        source.map { c ->
            val mOpen = 2.0 * pivot - c.open
            val mClose = 2.0 * pivot - c.close
            val mHigh = 2.0 * pivot - c.low
            val mLow = 2.0 * pivot - c.high
            c.copy(
                open = mOpen,
                high = mHigh,
                low = mLow,
                close = mClose
            )
        }

    private fun buildBinanceKlinesJson(candles: List<Candle>): String {
        val arr = JSONArray()
        for (c in candles) {
            arr.put(
                JSONArray().apply {
                    put(c.timestampMs)
                    put(c.open.toString())
                    put(c.high.toString())
                    put(c.low.toString())
                    put(c.close.toString())
                    put(c.volume.toString())
                    put(c.timestampMs + 60_000L)
                    put((c.volume * c.close).toString())
                    put(100)
                    put((c.volume * 0.6).toString())
                }
            )
        }
        return arr.toString()
    }

    private fun buildExchangeInfoJson(rawSymbol: String = "BTCUSDT", tickSize: String = "0.10", stepSize: String = "0.001"): String =
        """
        {
          "symbols": [
            {
              "symbol": "$rawSymbol",
              "filters": [
                {"filterType": "PRICE_FILTER", "minPrice": "$tickSize", "maxPrice": "10000000", "tickSize": "$tickSize"},
                {"filterType": "LOT_SIZE", "minQty": "$stepSize", "stepSize": "$stepSize"},
                {"filterType": "MARKET_LOT_SIZE", "minQty": "$stepSize", "stepSize": "$stepSize"},
                {"filterType": "MIN_NOTIONAL", "notional": "5"}
              ]
            }
          ]
        }
        """.trimIndent()

    private fun buildRecommendation(
        symbol: String = "SOL/USDT",
        timeframe: String = "15m",
        side: TradeSide = TradeSide.LONG,
        currentPrice: Double = 150.0,
        stopLoss: Double = 145.0,
        tp2Price: Double = 162.0,
        confluenceScore: Int = 76,
        winProbability: Int = 78,
        volumeUsdt: Double = 250_000_000.0,
        rvol: Double = 1.25,
        isLotUnit: Boolean = false,
        mtf: MultiTimeframeAnalysis = MultiTimeframeAnalysis(executionTimeframe = timeframe)
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = MarketMode.FUTURES,
        currentPrice = currentPrice,
        trendStatus = if (side == TradeSide.LONG) "Tăng mạnh" else "Giảm mạnh",
        marketRegime = "Trending",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A",
        confluenceScore = confluenceScore,
        winProbability = winProbability,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "Vào Ngay",
        recommendedEntry = currentPrice,
        marketEntry = currentPrice,
        pullbackEntry = currentPrice * 0.995,
        deepPullbackEntry = currentPrice * 0.99,
        entryZoneText = "Entry",
        entryGuide = "Guide",
        stopLoss = stopLoss,
        slPct = 3.3,
        slReason = "Swing",
        tp1Price = currentPrice + (tp2Price - currentPrice) * 0.5,
        tp2Price = tp2Price,
        tp3Price = currentPrice + (tp2Price - currentPrice) * 1.5,
        tp1Pct = 4.0,
        tp2Pct = 8.0,
        tp3Pct = 12.0,
        rrRatio = 2.4,
        tpStrategyGuide = "TP2",
        suggestedAmount = 1.0,
        marginRequired = 30.0,
        maxLossUsd = 5.0,
        expectedProfitTp1 = 6.0,
        expectedProfitTp2 = 12.0,
        expectedProfitTp3 = 18.0,
        isLotUnit = isLotUnit,
        rvol = rvol,
        volumeUsdt = volumeUsdt,
        mtf = mtf
    )

    // =========================================================================
    // PILLAR A: MULTI-TIMEFRAME TOP-DOWN & SELECTABLE AUTOBOT TIMEFRAME
    // =========================================================================

    @Test
    fun mtf_htfResolutionMapping_entryStyleVi_andAutoBotEffectiveTimeframeResolution() {
        assertEquals(listOf("15m", "1h"), MultiTimeframeAnalyzer.resolveHigherTimeframes("1m"))
        assertEquals(listOf("15m", "1h"), MultiTimeframeAnalyzer.resolveHigherTimeframes("3m"))
        assertEquals(listOf("1h", "4h"), MultiTimeframeAnalyzer.resolveHigherTimeframes("5m"))
        assertEquals(listOf("1h", "4h"), MultiTimeframeAnalyzer.resolveHigherTimeframes("15m"))
        assertEquals(listOf("1h", "4h"), MultiTimeframeAnalyzer.resolveHigherTimeframes("30m"))
        assertEquals(listOf("4h", "1d"), MultiTimeframeAnalyzer.resolveHigherTimeframes("1h"))
        assertEquals(listOf("1d"), MultiTimeframeAnalyzer.resolveHigherTimeframes("4h"))
        assertEquals(listOf("1w"), MultiTimeframeAnalyzer.resolveHigherTimeframes("1d"))

        assertTrue(MultiTimeframeAnalyzer.resolveEntryStyleVi("1m").contains("Scalp"))
        assertTrue(MultiTimeframeAnalyzer.resolveEntryStyleVi("5m").contains("Scalp"))
        assertTrue(MultiTimeframeAnalyzer.resolveEntryStyleVi("15m").contains("Intraday"))
        assertTrue(MultiTimeframeAnalyzer.resolveEntryStyleVi("1h").contains("Swing ngắn"))
        assertTrue(MultiTimeframeAnalyzer.resolveEntryStyleVi("4h").contains("Swing trung hạn"))

        val followCfg = AutoBotConfig(tradingTimeframe = AutoBotConfig.FOLLOW_CHART_TIMEFRAME)
        assertEquals("15m", followCfg.resolveEffectiveTimeframe("15m"))
        assertEquals("4h", followCfg.resolveEffectiveTimeframe("  "))

        for (explicitTf in listOf("1m", "5m", "15m", "1h", "4h", "1d")) {
            val explicitCfg = AutoBotConfig(tradingTimeframe = explicitTf.uppercase())
            assertEquals(explicitTf, explicitCfg.resolveEffectiveTimeframe("4h"))
        }
        assertEquals(
            AutoBotConfig.FOLLOW_CHART_TIMEFRAME,
            AutoBotConfig.normalizeTradingTimeframe("INVALID_TF")
        )
    }

    @Test
    fun mtf_exactBullBearMirrorSymmetry_mixedNeutral_andFlatEmptyNanGuards() {
        val bullSeries = buildTrendCandles(count = 80, startPrice = 100.0, stepPerBar = 1.2)
        val bearSeries = mirrorCandles(bullSeries, pivot = 300.0)

        val bullLong = MultiTimeframeAnalyzer.analyze(
            symbol = "BTC/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.LONG,
            htfCandlesByTimeframe = mapOf("1h" to bullSeries, "4h" to bullSeries)
        )
        val bullShort = MultiTimeframeAnalyzer.analyze(
            symbol = "BTC/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.SHORT,
            htfCandlesByTimeframe = mapOf("1h" to bullSeries, "4h" to bullSeries)
        )
        val bearShort = MultiTimeframeAnalyzer.analyze(
            symbol = "BTC/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.SHORT,
            htfCandlesByTimeframe = mapOf("1h" to bearSeries, "4h" to bearSeries)
        )
        val bearLong = MultiTimeframeAnalyzer.analyze(
            symbol = "BTC/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.LONG,
            htfCandlesByTimeframe = mapOf("1h" to bearSeries, "4h" to bearSeries)
        )

        assertEquals("BULLISH", bullLong.htfBias)
        assertEquals("ALIGNED", bullLong.htfAlignment)
        assertEquals("BULLISH", bullShort.htfBias)
        assertEquals("COUNTER_TREND", bullShort.htfAlignment)

        assertEquals("BEARISH", bearShort.htfBias)
        assertEquals("ALIGNED", bearShort.htfAlignment)
        assertEquals("BEARISH", bearLong.htfBias)
        assertEquals("COUNTER_TREND", bearLong.htfAlignment)

        // Exact mathematical mirror symmetry: score(Bull) + score(Bear) == 100
        assertEquals(2, bullLong.snapshots.size)
        assertEquals(2, bearShort.snapshots.size)
        assertEquals(100, bullLong.snapshots[0].score + bearShort.snapshots[0].score)
        assertEquals(100, bullLong.snapshots[1].score + bearShort.snapshots[1].score)
        assertTrue(bullLong.snapshots[0].supertrendBullish)
        assertFalse(bearShort.snapshots[0].supertrendBullish)

        // Mixed HTFs (1H bull vs 4H bear) -> MIXED / NEUTRAL
        val mixed = MultiTimeframeAnalyzer.analyze(
            symbol = "ETH/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.LONG,
            htfCandlesByTimeframe = mapOf("1h" to bullSeries, "4h" to bearSeries)
        )
        assertEquals("MIXED", mixed.htfBias)
        assertEquals("NEUTRAL", mixed.htfAlignment)

        // Regression for Bug #3: completely flat candles MUST score exactly 50 (NEUTRAL), NEVER BULLISH!
        val flatCandles = List(40) { i ->
            Candle(1_700_000_000_000L + i * 3_600_000L, 100.0, 100.0, 100.0, 100.0, 1_000.0)
        }
        val flatRes = MultiTimeframeAnalyzer.analyze(
            symbol = "FLAT/USDT",
            executionTimeframe = "15m",
            executionSide = TradeSide.SHORT,
            htfCandlesByTimeframe = mapOf("1h" to flatCandles, "4h" to flatCandles)
        )
        assertEquals("Flat series must be strictly NEUTRAL", "NEUTRAL", flatRes.htfBias)
        assertEquals("NEUTRAL", flatRes.htfAlignment)
        assertEquals(50, flatRes.snapshots.first().score)
        assertFalse(flatRes.snapshots.first().supertrendBullish)

        // Empty, short (< 20 bars), and NaN/Infinity candles -> finite & safe
        val emptyRes = MultiTimeframeAnalyzer.analyze("BTC/USDT", "15m", TradeSide.LONG, emptyMap())
        assertEquals("NEUTRAL", emptyRes.htfAlignment)
        assertTrue(emptyRes.snapshots.isEmpty())

        val shortRes = MultiTimeframeAnalyzer.analyze(
            "BTC/USDT", "15m", TradeSide.LONG, mapOf("1h" to bullSeries.take(10))
        )
        assertTrue(shortRes.snapshots.isEmpty())

        val nanCandles = List(30) { i ->
            Candle(1_700_000_000_000L + i * 60_000L, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN, Double.NaN)
        }
        val nanRes = MultiTimeframeAnalyzer.analyze(
            "NAN/USDT", "15m", TradeSide.LONG, mapOf("1h" to nanCandles)
        )
        assertFalse(nanRes.summaryVi.contains("NaN"))
        assertFalse(nanRes.summaryVi.contains("Infinity"))
        assertTrue(nanRes.snapshots.all { it.score in 0..100 })
    }

    @Test
    fun autoTraderEngine_mtfFilterModes_andScalpVsSwingCooldowns() {
        val analysisEngine = DefaultAnalysisEngine()
        val autoEngine = AutoTraderEngine(analysisEngine)
        val limits = MarketLimits(minAmount = 0.01, minCost = 5.0, contractSize = 1.0, valuePerPoint = 1.0, marginPerUnit = 150.0)

        val counterMtf = MultiTimeframeAnalysis(
            executionTimeframe = "5m",
            htfTimeframes = listOf("1h", "4h"),
            htfBias = "BEARISH",
            htfAlignment = "COUNTER_TREND",
            alignmentLabelVi = "⚠️ Ngược xu hướng khung lớn",
            snapshots = listOf(TimeframeBiasSnapshot("1h", "BEARISH", "Xu hướng Giảm", 22))
        )
        val alignedMtf = MultiTimeframeAnalysis(
            executionTimeframe = "5m",
            htfTimeframes = listOf("1h", "4h"),
            htfBias = "BULLISH",
            htfAlignment = "ALIGNED",
            alignmentLabelVi = "✅ Đồng pha khung lớn",
            snapshots = listOf(TimeframeBiasSnapshot("1h", "BULLISH", "Xu hướng Tăng", 82))
        )

        val counterRec = buildRecommendation(symbol = "SOL/USDT", timeframe = "5m", mtf = counterMtf)
        val alignedRec = buildRecommendation(symbol = "ETH/USDT", timeframe = "5m", mtf = alignedMtf)

        // 1. STRICT_HTF_ALIGN blocks COUNTER_TREND and allows ALIGNED
        val strictRes = autoEngine.evaluate(
            scannerResults = listOf(counterRec, alignedRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 2, mtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits }
        )
        assertEquals(listOf("ETH/USDT"), strictRes.ordersToOpen.map { it.recommendation.symbol })
        val solCand = strictRes.topCandidates.first { it.symbol == "SOL/USDT" }
        assertFalse(solCand.eligible)
        assertTrue("Expected MTF Vietnamese skip reason, got: ${solCand.skipReason}", solCand.skipReason.contains("MTF"))

        // 2. ADVISORY_ONLY & OFF allow COUNTER_TREND
        for (mode in listOf(MtfFilterMode.ADVISORY_ONLY, MtfFilterMode.OFF)) {
            val res = autoEngine.evaluate(
                scannerResults = listOf(counterRec),
                openPositions = emptyList(),
                config = AutoBotConfig(maxPositions = 2, mtfFilterMode = mode),
                platform = TradingPlatform.BINANCE,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0,
                limitsProvider = { _, _ -> limits }
            )
            assertEquals("Mode $mode must allow counter-trend setup", 1, res.ordersToOpen.size)
        }

        // 3. Cooldown: 2 minutes for 1m/3m/5m vs 5 minutes for >= 15m
        val nowMs = 1_800_000_000_000L
        val scalpRec = buildRecommendation(symbol = "SOL/USDT", timeframe = "5m", mtf = alignedMtf)
        val swingRec = buildRecommendation(symbol = "SOL/USDT", timeframe = "15m", mtf = alignedMtf.copy(executionTimeframe = "15m"))

        // 119s elapsed: blocked for 5m (2m cooldown)
        val scalpBlocked = autoEngine.evaluate(
            scannerResults = listOf(scalpRec),
            openPositions = emptyList(),
            config = AutoBotConfig(),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits },
            cooldownBySymbol = mapOf("SOL/USDT" to (nowMs - 119_000L)),
            nowMs = nowMs
        )
        assertTrue(scalpBlocked.ordersToOpen.isEmpty())
        assertTrue(scalpBlocked.topCandidates.single().skipReason.contains("2 phút"))

        // 121s elapsed: allowed for 5m, STILL blocked for 15m (5m cooldown)!
        val scalpAllowed = autoEngine.evaluate(
            scannerResults = listOf(scalpRec),
            openPositions = emptyList(),
            config = AutoBotConfig(),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits },
            cooldownBySymbol = mapOf("SOL/USDT" to (nowMs - 121_000L)),
            nowMs = nowMs
        )
        assertEquals(1, scalpAllowed.ordersToOpen.size)

        val swingBlocked = autoEngine.evaluate(
            scannerResults = listOf(swingRec),
            openPositions = emptyList(),
            config = AutoBotConfig(),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits },
            cooldownBySymbol = mapOf("SOL/USDT" to (nowMs - 299_000L)),
            nowMs = nowMs
        )
        assertTrue(swingBlocked.ordersToOpen.isEmpty())
        assertTrue(swingBlocked.topCandidates.single().skipReason.contains("5 phút"))

        val swingAllowed = autoEngine.evaluate(
            scannerResults = listOf(swingRec),
            openPositions = emptyList(),
            config = AutoBotConfig(),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits },
            cooldownBySymbol = mapOf("SOL/USDT" to (nowMs - 301_000L)),
            nowMs = nowMs
        )
        assertEquals(1, swingAllowed.ordersToOpen.size)
    }

    @Test
    fun defaultMarketRepository_scanMarket_usesAutoBotTradingTimeframe_andCachesHtfWithinTtl() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_mtf_scan").toFile()
        val klineCallsByInterval = CopyOnWriteArrayList<Pair<String, String>>()
        val klines5m = buildBinanceKlinesJson(buildTrendCandles(80, 90_000.0, 25.0))
        val klines1h = buildBinanceKlinesJson(buildTrendCandles(80, 88_000.0, 40.0))
        val klines4h = buildBinanceKlinesJson(buildTrendCandles(80, 85_000.0, 60.0))
        val tickersJson = """[{"symbol":"BTCUSDT","lastPrice":"92000","quoteVolume":"1500000000","priceChangePercent":"2.5","highPrice":"93000","lowPrice":"89000"}]"""

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    path.endsWith("/fapi/v1/klines") -> {
                        val sym = req.url.queryParameter("symbol").orEmpty()
                        val tf = req.url.queryParameter("interval").orEmpty()
                        klineCallsByInterval.add(sym to tf)
                        val body = when (tf) {
                            "5m" -> klines5m
                            "1h" -> klines1h
                            "4h" -> klines4h
                            else -> klines1h
                        }
                        jsonResponse(req, 200, body)
                    }
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val navBus = DefaultAppNavigationBus()
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysisEngine,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = navBus,
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            // Chart stays at 4h while AutoBot explicitly scans on 5m
            assertEquals("4h", marketRepo.session.value.timeframe)
            marketRepo.sizingParamsProvider = {
                MarketSizingParams(
                    allowedSymbols = listOf("BTC/USDT"),
                    tradingTimeframe = "5m",
                    mtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
                )
            }

            // First scan: fetches 5m + HTFs (1h, 4h)
            val firstRes = marketRepo.scanMarket(walletOnly = false)
            assertTrue("First scan must succeed: $firstRes", firstRes.isSuccess)
            val rec1 = firstRes.getOrNull()!!.single()
            assertEquals("5m", rec1.timeframe)
            assertEquals("5m", rec1.mtf.executionTimeframe)
            assertEquals(listOf("1h", "4h"), rec1.mtf.snapshots.map { it.timeframe })
            assertEquals("BULLISH", rec1.mtf.htfBias)

            val callsAfterFirst = klineCallsByInterval.toList()
            assertEquals(1, callsAfterFirst.count { it == ("BTCUSDT" to "5m") })
            assertEquals(1, callsAfterFirst.count { it == ("BTCUSDT" to "1h") })
            assertEquals(1, callsAfterFirst.count { it == ("BTCUSDT" to "4h") })

            // Second scan immediately within TTL: re-fetches 5m ONLY, reuses cached 1h & 4h!
            val secondRes = marketRepo.scanMarket(walletOnly = false)
            assertTrue(secondRes.isSuccess)
            val rec2 = secondRes.getOrNull()!!.single()
            assertEquals(2, rec2.mtf.snapshots.size)

            assertEquals(2, klineCallsByInterval.count { it == ("BTCUSDT" to "5m") })
            assertEquals("1h HTF must be served from TTL cache without redundant HTTP call", 1, klineCallsByInterval.count { it == ("BTCUSDT" to "1h") })
            assertEquals("4h HTF must be served from TTL cache without redundant HTTP call", 1, klineCallsByInterval.count { it == ("BTCUSDT" to "4h") })
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // PILLAR B: HARD LIQUIDITY FILTER & HIGH-LIQUIDITY COIN PRIORITIZATION
    // =========================================================================

    @Test
    fun marketCapRanker_removedLowCapCoins_highLiquidityTierRanking_andThinPenalty() {
        assertFalse("ESP must be removed from PRIORITY_COINS", "ESP" in MarketCapRanker.PRIORITY_COINS)
        assertFalse("TURTLE must be removed from PRIORITY_COINS", "TURTLE" in MarketCapRanker.PRIORITY_COINS)

        // Identical Tier-4 altcoin signal at varying 24h volumes
        val rec600m = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 600_000_000.0)
        val rec200m = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 200_000_000.0)
        val rec75m = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 75_000_000.0)
        val rec25m = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 25_000_000.0)
        val rec5m = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 5_000_000.0)
        val recZero = buildRecommendation(symbol = "ALTX/USDT", volumeUsdt = 0.0)
        val recMt5 = buildRecommendation(symbol = "XAU/USD", volumeUsdt = 5_000_000.0, isLotUnit = true)
        val recMt5Zero = buildRecommendation(symbol = "XAU/USD", volumeUsdt = 0.0, isLotUnit = true)

        val s600 = MarketCapRanker.rankAutoScore(rec600m)
        val s200 = MarketCapRanker.rankAutoScore(rec200m)
        val s75 = MarketCapRanker.rankAutoScore(rec75m)
        val s25 = MarketCapRanker.rankAutoScore(rec25m)
        val s5 = MarketCapRanker.rankAutoScore(rec5m)
        val sZero = MarketCapRanker.rankAutoScore(recZero)

        assertTrue("Expected $600M ($s600) > $200M ($s200) > $75M ($s75) > $25M ($s25) > $5M ($s5)",
            s600 > s200 && s200 > s75 && s75 > s25 && s25 > s5)
        // Thin < $10M crypto incurs -10.0 penalty relative to volumeUsdt == 0.0 (both Tier 4)
        assertEquals(sZero - 10.0, s5, 0.01)
        // MT5 Lot instruments are unaffected by crypto USDT liquidity penalty
        assertEquals(MarketCapRanker.rankAutoScore(recMt5Zero), MarketCapRanker.rankAutoScore(recMt5), 1e-6)
    }

    @Test
    fun autoTraderEngine_hardLiquidityFilter_blocksThinAndLowRvol_allowsHighLiqWhitelistMt5AndOff() {
        val analysisEngine = DefaultAnalysisEngine()
        val autoEngine = AutoTraderEngine(analysisEngine)
        val cryptoLimits = MarketLimits(minAmount = 0.01, minCost = 5.0, contractSize = 1.0, valuePerPoint = 1.0, marginPerUnit = 150.0)
        val mt5Limits = MarketLimits(minAmount = 0.01, minCost = 1.0, contractSize = 100.0, valuePerPoint = 100.0, marginPerUnit = 265_000.0, isLotUnit = true)

        val thinRec = buildRecommendation(symbol = "THIN/USDT", volumeUsdt = 3_000_000.0, rvol = 1.4)
        val lowRvolMidRec = buildRecommendation(symbol = "MID/USDT", volumeUsdt = 50_000_000.0, rvol = 0.30)
        val highLiqLowRvolRec = buildRecommendation(symbol = "SOL/USDT", volumeUsdt = 200_000_000.0, rvol = 0.30)
        val highLiqRec = buildRecommendation(symbol = "ETH/USDT", volumeUsdt = 300_000_000.0, rvol = 1.20)

        // Default filter ($20M vol, 0.45x RVOL): blocks THIN ($3M) and MID (0.30x RVOL), allows ETH & SOL ($200M >= $150M)
        val defaultRes = autoEngine.evaluate(
            scannerResults = listOf(thinRec, lowRvolMidRec, highLiqLowRvolRec, highLiqRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 4),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> cryptoLimits }
        )
        assertEquals(setOf("ETH/USDT", "SOL/USDT"), defaultRes.ordersToOpen.map { it.recommendation.symbol }.toSet())
        val thinCand = defaultRes.topCandidates.first { it.symbol == "THIN/USDT" }
        assertFalse(thinCand.eligible)
        assertTrue(thinCand.skipReason.contains("Thanh khoản 24h thấp"))
        val midCand = defaultRes.topCandidates.first { it.symbol == "MID/USDT" }
        assertFalse(midCand.eligible)
        assertTrue(midCand.skipReason.contains("RVOL phiên thấp"))

        // User-whitelisted allowedSymbols overrides liquidity filter
        val whitelistRes = autoEngine.evaluate(
            scannerResults = listOf(thinRec),
            openPositions = emptyList(),
            config = AutoBotConfig(allowedSymbols = listOf("THIN/USDT"), enforceLiquidityFilter = true),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> cryptoLimits }
        )
        assertEquals(1, whitelistRes.ordersToOpen.size)

        // enforceLiquidityFilter = false allows thin coin
        val offRes = autoEngine.evaluate(
            scannerResults = listOf(thinRec),
            openPositions = emptyList(),
            config = AutoBotConfig(enforceLiquidityFilter = false),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> cryptoLimits }
        )
        assertEquals(1, offRes.ordersToOpen.size)

        // MT5 Lot instruments bypass crypto USDT volume filter
        val mt5Rec = buildRecommendation(
            symbol = "XAU/USD",
            currentPrice = 2_650.0,
            stopLoss = 2_635.0,
            tp2Price = 2_690.0,
            volumeUsdt = 1_000_000.0,
            rvol = 0.20,
            isLotUnit = true
        )
        val mt5Res = autoEngine.evaluate(
            scannerResults = listOf(mt5Rec),
            openPositions = emptyList(),
            config = AutoBotConfig(enforceLiquidityFilter = true),
            platform = TradingPlatform.MT5,
            marketMode = MarketMode.FUTURES,
            leverage = 100,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> mt5Limits }
        )
        assertEquals(1, mt5Res.ordersToOpen.size)
    }

    @Test
    fun defaultMarketRepository_scanMarket_excludesLowLiquidityTickers_andPrioritizesTopVolume() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_liq_scan").toFile()
        val fetchedSymbols = CopyOnWriteArrayList<String>()
        val klineBody = buildBinanceKlinesJson(buildTrendCandles(80, 100.0, 0.9))

        val tickersJson = JSONArray().apply {
            fun addTicker(sym: String, price: String, vol: String) {
                put(JSONObject().apply {
                    put("symbol", sym)
                    put("lastPrice", price)
                    put("quoteVolume", vol)
                    put("priceChangePercent", "1.5")
                    put("highPrice", price)
                    put("lowPrice", price)
                })
            }
            // High liquidity coins (>= $20M)
            addTicker("BTCUSDT", "90000", "2500000000")
            addTicker("ETHUSDT", "3200", "1200000000")
            addTicker("SOLUSDT", "180", "550000000")
            addTicker("AVAXUSDT", "35", "95000000")
            // Low liquidity thin coins (< $20M) — must be excluded!
            addTicker("ESPUSDT", "0.12", "2500000")
            addTicker("TURTLEUSDT", "0.08", "4000000")
            addTicker("MICROUSDT", "0.50", "8500000")
            // Priority Tier 2 coins with low volume in tickers must ALSO be excluded!
            addTicker("BNBUSDT", "600", "5000000")
            addTicker("XRPUSDT", "1.0", "5000000")
            addTicker("ADAUSDT", "0.6", "5000000")
            addTicker("DOGEUSDT", "0.2", "5000000")
            addTicker("TRXUSDT", "0.2", "5000000")
            addTicker("LINKUSDT", "18", "5000000")
            addTicker("DOTUSDT", "6", "5000000")
            addTicker("LTCUSDT", "90", "5000000")
            addTicker("BCHUSDT", "400", "5000000")
            addTicker("SUIUSDT", "3", "5000000")
            addTicker("TONUSDT", "5", "5000000")
            addTicker("UNIUSDT", "9", "5000000")
            addTicker("NEARUSDT", "5", "5000000")
            addTicker("AAVEUSDT", "200", "5000000")
        }.toString()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    path.endsWith("/fapi/v1/klines") -> {
                        val sym = req.url.queryParameter("symbol").orEmpty()
                        fetchedSymbols.add(sym)
                        jsonResponse(req, 200, klineBody)
                    }
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysisEngine,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = DefaultAppNavigationBus(),
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            marketRepo.sizingParamsProvider = {
                MarketSizingParams(
                    maxScanCoins = 10,
                    minVolume24hUsd = 20_000_000.0,
                    enforceLiquidityFilter = true,
                    mtfFilterMode = MtfFilterMode.OFF
                )
            }

            val res = marketRepo.scanMarket(walletOnly = false)
            assertTrue(res.isSuccess)
            val scannedSyms = res.getOrNull()!!.map { it.symbol }
            assertEquals(setOf("BTC/USDT", "ETH/USDT", "SOL/USDT", "AVAX/USDT"), scannedSyms.toSet())
            assertFalse("ESP must NOT be fetched", "ESPUSDT" in fetchedSymbols)
            assertFalse("TURTLE must NOT be fetched", "TURTLEUSDT" in fetchedSymbols)
            assertFalse("MICRO must NOT be fetched", "MICROUSDT" in fetchedSymbols)
            // High liquidity BTC/ETH must rank ahead of AVAX
            assertEquals("BTC/USDT", scannedSyms.first())
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // PILLAR C: TIER 1 TAKE_PROFIT_MARKET, TIER 2 GUARDIAN, TIER 3 CLOUD CLIENT
    // =========================================================================

    @Test
    fun binanceStrategy_syncAndCancelTakeProfitOrder_tickQuantization_andScoped4130Cleanup() = runBlocking {
        val calls = CopyOnWriteArrayList<CapturedHttp>()
        val exchangeInfoBody = buildExchangeInfoJson("BTCUSDT", tickSize = "0.10", stepSize = "0.001")
        val failFirstWith4130 = AtomicBoolean(false)
        val failNextPostWith2021 = AtomicBoolean(false)
        val openOrdersJson = """
            [
              {"orderId": 55001, "symbol": "BTCUSDT", "side": "SELL", "type": "STOP_MARKET", "closePosition": true},
              {"orderId": 66001, "symbol": "BTCUSDT", "side": "SELL", "type": "TAKE_PROFIT_MARKET", "closePosition": true}
            ]
        """.trimIndent()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val captured = captureHttp(req)
                calls.add(captured)
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/openOrders") -> jsonResponse(req, 200, openOrdersJson)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        if (failFirstWith4130.compareAndSet(true, false)) {
                            jsonResponse(req, 400, """{"code":-4130,"msg":"An open stop or take profit order with GTE_GTC already exists."}""")
                        } else if (failNextPostWith2021.compareAndSet(true, false)) {
                            jsonResponse(req, 400, """{"code":-2021,"msg":"Order would immediately trigger."}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":66002,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val oid = captured.params["orderId"].orEmpty()
                        if (oid == "99999") {
                            jsonResponse(req, 400, """{"code":-2011,"msg":"Unknown order sent."}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":$oid,"status":"CANCELED"}""")
                        }
                    }
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val strategy = BinanceExchangeStrategy(client, UnconfinedDispatchers(), DefaultAppLogger(true), DefaultAnalysisEngine())
            val creds = PlatformCredentials("BINANCE_TP_KEY", "BINANCE_TP_SECRET")

            // 1. LONG TP tick quantization: 95123.49 -> FLOOR -> 95123.4
            val longRes = strategy.syncTakeProfitOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                takeProfitPrice = 95_123.49,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success("66002"), longRes)
            val longPost = calls.last { it.method == "POST" && it.path.endsWith("/fapi/v1/order") }
            assertEquals("TAKE_PROFIT_MARKET", longPost.params["type"])
            assertEquals("SELL", longPost.params["side"])
            assertEquals("95123.4", longPost.params["stopPrice"])
            assertEquals("true", longPost.params["closePosition"])
            assertEquals("MARK_PRICE", longPost.params["workingType"])
            assertEquals("true", longPost.params["priceProtect"])

            // 2. SHORT TP tick quantization: 84123.41 -> CEILING -> 84123.5
            val shortRes = strategy.syncTakeProfitOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.SHORT,
                takeProfitPrice = 84_123.41,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success("66002"), shortRes)
            val shortPost = calls.last { it.method == "POST" && it.path.endsWith("/fapi/v1/order") }
            assertEquals("BUY", shortPost.params["side"])
            assertEquals("84123.5", shortPost.params["stopPrice"])

            // 3. -4130 recovery cancels ONLY existing TAKE_PROFIT_MARKET #66001, NEVER active STOP_MARKET #55001!
            calls.clear()
            failFirstWith4130.set(true)
            val recoverRes = strategy.syncTakeProfitOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                takeProfitPrice = 96_000.0,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success("66002"), recoverRes)
            val deletedIds = calls.filter { it.method == "DELETE" }.map { it.params["orderId"] }
            assertEquals("MUST delete ONLY TAKE_PROFIT_MARKET #66001 and NEVER touch STOP_MARKET #55001!", listOf("66001"), deletedIds)

            // 4. Bug #4 regression: DELETE old TP #66002 succeeds + POST fails (-2021) -> survivingTakeProfitOrderId == ""
            failNextPostWith2021.set(true)
            val failedReplace = strategy.syncTakeProfitOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                takeProfitPrice = 90_100.0,
                marketMode = MarketMode.FUTURES,
                existingTpOrderId = "66002"
            )
            assertTrue(failedReplace.isFailure)
            val botErr = failedReplace.errorOrNull() as AppError.BotExecutionError
            assertEquals("", botErr.survivingTakeProfitOrderId)

            // 5. cancelTakeProfitOrder succeeds on 200 and idempotently on -2011
            assertTrue(strategy.cancelTakeProfitOrder(AccountEnv.MAINNET, creds, "BTC/USDT", MarketMode.FUTURES, "66002").isSuccess)
            assertTrue(strategy.cancelTakeProfitOrder(AccountEnv.MAINNET, creds, "BTC/USDT", MarketMode.FUTURES, "99999").isSuccess)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun defaultPortfolioRepository_endToEnd_syncsBothSlAndTp_updatesOnEdit_persistsAndCancelsBothOnClose() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_sl_tp_e2e").toFile()
        val calls = CopyOnWriteArrayList<CapturedHttp>()
        val exchangeInfoBody = buildExchangeInfoJson("BTCUSDT", tickSize = "0.10", stepSize = "0.001")
        val stopSeq = AtomicInteger(50_000)
        val tpSeq = AtomicInteger(60_000)
        val mktSeq = AtomicInteger(10_000)
        val failNextTpPost = AtomicBoolean(false)

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val captured = captureHttp(req)
                calls.add(captured)
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v1/ticker/price") -> jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"90500.0"}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val type = captured.params["type"].orEmpty()
                        if (type == "TAKE_PROFIT_MARKET" && failNextTpPost.compareAndSet(true, false)) {
                            jsonResponse(req, 400, """{"code":-2021,"msg":"Order would immediately trigger."}""")
                        } else {
                            val id = when (type) {
                                "STOP_MARKET" -> stopSeq.incrementAndGet()
                                "TAKE_PROFIT_MARKET" -> tpSeq.incrementAndGet()
                                else -> mktSeq.incrementAndGet()
                            }
                            jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                        jsonResponse(req, 200, """{"orderId":${captured.params["orderId"]},"status":"CANCELED"}""")
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val navBus = DefaultAppNavigationBus()
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(scope, registry, analysisEngine, store, settingsRepo, navBus, client, dispatchers, logger)
            val portfolioRepo = DefaultPortfolioRepository(scope, PositionManager(10_000.0), registry, marketRepo, settingsRepo, analysisEngine, store, navBus, dispatchers, logger)

            val creds = PlatformCredentials("LIVE_FUTURES_KEY", "LIVE_FUTURES_SECRET")
            val accountId = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.TESTNET, creds)
            vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.TESTNET, creds)

            // 1. Open -> syncs BOTH STOP_MARKET #50001 and TAKE_PROFIT_MARKET #60001 & persists both
            val openRes = portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 95_000.0,
                priceOverride = 90_000.0,
                symbolOverride = "BTC/USDT"
            )
            assertTrue(openRes.isSuccess)
            val opened = portfolioRepo.positions.value.single()
            assertEquals("50001", opened.exchangeStopOrderId)
            assertEquals("60001", opened.exchangeTakeProfitOrderId)

            val persisted1 = BotStateStore(tempDir, logger).loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId)
            assertEquals("50001", persisted1.positions.single().exchangeStopOrderId)
            assertEquals("60001", persisted1.positions.single().exchangeTakeProfitOrderId)

            // 2. Edit BOTH SL & TP -> cancels #50001 & #60001, places #50002 & #60002
            assertTrue(portfolioRepo.updatePositionTpSl(opened.id, newSl = 88_500.0, newTp = 97_000.0).isSuccess)
            val edited = portfolioRepo.positions.value.single()
            assertEquals("50002", edited.exchangeStopOrderId)
            assertEquals("60002", edited.exchangeTakeProfitOrderId)

            // 3. Bug #4 regression: failed TP replace after DELETE #60002 clears stale TP id to "" on disk
            failNextTpPost.set(true)
            assertTrue(portfolioRepo.updatePositionTpSl(opened.id, newSl = 88_500.0, newTp = 98_000.0).isSuccess)
            assertEquals("", portfolioRepo.positions.value.single().exchangeTakeProfitOrderId)
            assertEquals("", BotStateStore(tempDir, logger).loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId).positions.single().exchangeTakeProfitOrderId)

            // Re-sync TP cleanly (#60003) before close
            assertTrue(portfolioRepo.updatePositionTpSl(opened.id, newSl = 88_500.0, newTp = 99_000.0).isSuccess)
            val beforeClose = portfolioRepo.positions.value.single()
            assertEquals("50004", beforeClose.exchangeStopOrderId)
            assertEquals("60003", beforeClose.exchangeTakeProfitOrderId)

            // 4. Close -> cancels BOTH active SL #50004 and TP #60003
            calls.clear()
            assertTrue(portfolioRepo.closePosition(beforeClose.id, "Close E2E").isSuccess)
            val closeDeletes = calls.filter { it.method == "DELETE" }.map { it.params["orderId"] }.toSet()
            assertEquals(setOf("50004", "60003"), closeDeletes)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun defaultPortfolioRepository_autoClose_cancelsBothSlAndTp_andPreservesBothOnMainnetFailure() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_autoclose_sltp").toFile()
        val exchangeInfoBody = buildExchangeInfoJson("BTCUSDT", tickSize = "0.10", stepSize = "0.001")
        val calls = CopyOnWriteArrayList<CapturedHttp>()
        val failReduceClose = AtomicBoolean(false)

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val captured = captureHttp(req)
                calls.add(captured)
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v2/balance") -> jsonResponse(req, 200, """[{"asset":"USDT","balance":"10000.0","availableBalance":"10000.0"}]""")
                    path.endsWith("/fapi/v2/positionRisk") -> jsonResponse(req, 200, """[{"symbol":"BTCUSDT","positionAmt":"0.05","entryPrice":"90000.0","markPrice":"96000.0","leverage":"5"}]""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val type = captured.params["type"].orEmpty()
                        if (captured.params["reduceOnly"] == "true" && failReduceClose.get()) {
                            jsonResponse(req, 502, """{"code":-1001,"msg":"Exchange error"}""")
                        } else {
                            val id = when (type) {
                                "STOP_MARKET" -> 77_001
                                "TAKE_PROFIT_MARKET" -> 88_001
                                else -> 11_001
                            }
                            jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                        jsonResponse(req, 200, """{"orderId":${captured.params["orderId"]},"status":"CANCELED"}""")
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val navBus = DefaultAppNavigationBus()
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(scope, registry, analysisEngine, store, settingsRepo, navBus, client, dispatchers, logger)
            val posMgr = PositionManager(10_000.0)
            val portfolioRepo = DefaultPortfolioRepository(scope, posMgr, registry, marketRepo, settingsRepo, analysisEngine, store, navBus, dispatchers, logger)

            val creds = PlatformCredentials("MAIN_KEY", "MAIN_SECRET")
            val accountId = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, creds)
            vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, creds)
            marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            posMgr.setWalletBalance(10_000.0)

            assertTrue(
                portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            // Bypass anti-spike guard
            store.updateState(TradingPlatform.BINANCE, AccountEnv.MAINNET, accountId) { prev ->
                prev.copy(positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 10_000L) })
            }
            portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.MAINNET)

            // Trigger TP auto-close -> cancels BOTH #77001 and #88001 AFTER reduceOnly close
            calls.clear()
            portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 95_500.0))
            val closeIdx = calls.indexOfFirst { it.method == "POST" && it.params["reduceOnly"] == "true" }
            val delSlIdx = calls.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "77001" }
            val delTpIdx = calls.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "88001" }
            assertTrue("Close must precede BOTH SL & TP deletes", closeIdx >= 0 && delSlIdx > closeIdx && delTpIdx > closeIdx)

            // Now verify failure preserves BOTH SL & TP!
            failReduceClose.set(true)
            posMgr.setWalletBalance(10_000.0)
            assertTrue(
                portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            store.updateState(TradingPlatform.BINANCE, AccountEnv.MAINNET, accountId) { prev ->
                prev.copy(positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 10_000L) })
            }
            portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.MAINNET)

            calls.clear()
            portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 95_500.0))
            assertEquals("Failed MAINNET auto-close MUST cancel 0 SL/TP orders", 0, calls.count { it.method == "DELETE" })
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun appContainer_shouldKeepGuardianAlive_tracksActiveBackgroundAutoBotAndToggle() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_guardian_policy").toFile()
        val offlineClient = buildOfflineClient(
            Interceptor { chain -> throw IOException("Offline guardian test: ${chain.request().url}") }
        )
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = true,
            dispatchers = UnconfinedDispatchers(),
            httpClient = offlineClient
        )
        try {
            // 1. Default: guardian toggle ON, 0 positions, AutoBot OFF -> false
            assertTrue(container.settingsRepository.guardianKeepAliveEnabled.value)
            assertFalse(container.shouldKeepGuardianAlive())

            // 2. Open 1 active position on BINANCE TESTNET -> true
            val openRes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 95_000.0,
                priceOverride = 90_000.0,
                symbolOverride = "BTC/USDT"
            )
            assertTrue(openRes.isSuccess)
            assertTrue("Active open position must keep Guardian alive", container.shouldKeepGuardianAlive())

            // 3. Switch platform to MT5 TESTNET (0 active positions, 1 background position) -> STILL true!
            container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET)
            assertEquals(0, container.portfolioRepository.positions.value.size)
            assertEquals(1, container.portfolioRepository.backgroundSessions.value.sumOf { it.openPositionsCount })
            assertTrue("Background open position must keep Guardian alive", container.shouldKeepGuardianAlive())

            // 4. Disable Guardian toggle -> false even with open background position!
            container.settingsRepository.setGuardianKeepAliveEnabled(false)
            assertFalse("Disabled toggle must turn off Guardian immediately", container.shouldKeepGuardianAlive())

            // 5. Re-enable Guardian toggle -> true again
            container.settingsRepository.setGuardianKeepAliveEnabled(true)
            assertTrue(container.shouldKeepGuardianAlive())

            // 6. Switch back & close position -> 0 positions across all sessions & AutoBot OFF -> false
            container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            val posId = container.portfolioRepository.positions.value.single().id
            assertTrue(container.portfolioRepository.closePosition(posId, "Done").isSuccess)
            assertFalse("Zero positions + AutoBot OFF must stop Guardian", container.shouldKeepGuardianAlive())

            // 7. Enable AutoBot with 0 positions -> true; forceDisable -> false
            assertTrue(container.autoBotRepository.toggleEnabled().isSuccess)
            assertTrue("Enabled AutoBot must keep Guardian alive", container.shouldKeepGuardianAlive())

            container.autoBotRepository.forceDisable("Stopped")
            assertFalse("AutoBot OFF + 0 positions must return false", container.shouldKeepGuardianAlive())
        } finally {
            container.shutdown()
            offlineClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun remoteCloudClient_andSettingsRepository_healthStateAuthAndEncryptedVault() = runBlocking {
        val capturedCalls = CopyOnWriteArrayList<CapturedHttp>()
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val captured = captureHttp(req)
                capturedCalls.add(captured)
                val token = captured.headers["X-Quant-Token"].orEmpty()
                if (token != "VALID_SECRET_TOKEN") {
                    return@Interceptor jsonResponse(req, 401, """{"error":"Unauthorized"}""")
                }
                when (captured.path) {
                    "/api/remote/health" -> jsonResponse(
                        req,
                        200,
                        """{"api_version":"5.5","platform":"MT5","auto_trading":true,"mt5_exness_connected":true}"""
                    )
                    "/api/remote/state" -> jsonResponse(
                        req,
                        200,
                        // Omit "platform" here to test Bug #7 regression: must preserve "MT5" from /health!
                        """{"open_positions_count":3,"total_equity_usd":12450.75,"unrealized_pnl_usd":245.50,"mt5_exness_connected":true}"""
                    )
                    "/api/remote/action" -> jsonResponse(
                        req,
                        200,
                        """{"api_version":"5.5","platform":"MT5","auto_trading":false,"open_positions_count":3,"total_equity_usd":12450.75}"""
                    )
                    else -> jsonResponse(req, 503, """{"error":"Service Unavailable"}""")
                }
            }
        )
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val cloudClient = RemoteCloudEngineClient(client, dispatchers, logger)
            val vault = CredentialVault.inMemory(logger)
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger, cloudClient)

            // 1. Encrypt & save RemoteCloudConfig via SettingsRepository -> CredentialVault
            val saveRes = settingsRepo.saveRemoteCloudConfig(
                RemoteCloudConfig(
                    enabled = true,
                    serverUrl = "https://quant-cloud.example.com/",
                    apiToken = "VALID_SECRET_TOKEN"
                )
            )
            assertTrue(saveRes.isSuccess)
            val reloadedCfg = settingsRepo.loadRemoteCloudConfig()
            assertTrue(reloadedCfg.enabled)
            assertEquals("https://quant-cloud.example.com", reloadedCfg.serverUrl)
            assertEquals("VALID_SECRET_TOKEN", reloadedCfg.apiToken)

            // 2. Test connection -> GET /api/remote/health + /api/remote/state with X-Quant-Token header
            val testRes = settingsRepo.testRemoteCloudConnection()
            assertTrue("Expected reachable Cloud status: $testRes", testRes.isSuccess)
            val status = testRes.getOrNull()!!
            assertTrue(status.reachable)
            assertEquals("5.5", status.apiVersion)
            assertEquals("Bug #7 regression: MT5 platform from /health must be preserved", "MT5", status.platform)
            assertTrue(status.autoTrading)
            assertEquals(3, status.openPositionsCount)
            assertEquals(12_450.75, status.totalEquityUsd, 1e-6)
            assertEquals(245.50, status.unrealizedPnlUsd, 1e-6)
            assertTrue(status.mt5ExnessConnected)
            assertTrue(capturedCalls.any { it.path == "/api/remote/health" && it.headers["X-Quant-Token"] == "VALID_SECRET_TOKEN" })

            // 3. sendAction posts JSON with X-Quant-Token
            val actRes = cloudClient.sendAction(reloadedCfg, "toggle_autobot", mapOf("enabled" to false))
            assertTrue(actRes.isSuccess)
            val actCall = capturedCalls.last { it.path == "/api/remote/action" }
            assertEquals("POST", actCall.method)
            assertEquals("VALID_SECRET_TOKEN", actCall.headers["X-Quant-Token"])
            assertEquals("toggle_autobot", JSONObject(actCall.body).getString("action"))

            // 4. Wrong token -> 401 rejected cleanly with typed AppError.AuthError
            val badRes = settingsRepo.testRemoteCloudConnection(
                RemoteCloudConfig(enabled = true, serverUrl = "https://quant-cloud.example.com", apiToken = "WRONG_TOKEN")
            )
            assertTrue(badRes.isFailure)
            assertTrue(badRes.errorOrNull() is AppError.AuthError)
            assertFalse(settingsRepo.remoteCloudStatus.value.reachable)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // PILLAR D: EXNESS MT5 LIVE BRIDGE INTEGRATION & v5.5 PERSISTENCE
    // =========================================================================

    @Test
    fun mt5Strategy_exnessLiveBridge_candlesTickersModifySlTp_andOfflineFallback() = runBlocking {
        val capturedCalls = CopyOnWriteArrayList<CapturedHttp>()
        val bridgeOnline = AtomicBoolean(true)

        val exnessCandlesJson = JSONObject().apply {
            val arr = JSONArray()
            val baseTs = 1_700_000_000L
            for (i in 0 until 45) {
                val p = 2_650.0 + i * 0.75
                arr.put(JSONObject().apply {
                    put("time", baseTs + i * 900L)
                    put("open", p)
                    put("high", p + 1.2)
                    put("low", p - 0.8)
                    put("close", p + 0.5)
                    put("tick_volume", 350.0)
                })
            }
            put("candles", arr)
        }.toString()

        // Multi-symbol array to verify Bug #6 regression (XAU/USD must NOT pick EUR/USD's price at index 0!)
        val exnessTickersJson = """
            {
              "tickers": [
                {"symbol": "EURUSDm", "price": 1.0845, "change24h": 0.12},
                {"symbol": "XAUUSDm", "price": 2688.75, "change24h": 0.85, "high24h": 2695.0, "low24h": 2662.0}
              ]
            }
        """.trimIndent()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val captured = captureHttp(req)
                capturedCalls.add(captured)
                if (req.url.host != "exness-bridge.local") {
                    throw IOException("Offline fallback host blocked: ${req.url.host}")
                }
                if (!bridgeOnline.get()) {
                    return@Interceptor jsonResponse(req, 503, """{"error":"MT5 bridge offline"}""")
                }
                when (captured.path) {
                    "/api/mt5/candles" -> jsonResponse(req, 200, exnessCandlesJson)
                    "/api/mt5/tickers" -> jsonResponse(req, 200, exnessTickersJson)
                    "/api/mt5/modify_sltp" -> jsonResponse(req, 200, """{"ok":true}""")
                    else -> jsonResponse(req, 404, "{}")
                }
            }
        )
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)

            mt5.configureLiveFeedBridge("http://exness-bridge.local:8080", exnessSuffix = "m")

            // 1. fetchCandles queries Exness Bridge FIRST & activates live feed badge
            val candlesRes = mt5.fetchCandles("XAU/USD", "15m", limit = 60)
            assertTrue(candlesRes.isSuccess)
            assertEquals(45, candlesRes.getOrNull()!!.size)
            assertTrue("isExnessLiveFeedActive must be true after bridge candles", mt5.isExnessLiveFeedActive())
            val candleCall = capturedCalls.first { it.path == "/api/mt5/candles" }
            assertEquals("XAU/USD", candleCall.params["symbol"])
            assertEquals("15m", candleCall.params["timeframe"])
            assertEquals("60", candleCall.params["limit"])
            assertEquals("m", candleCall.params["suffix"])

            // 2. fetchCurrentPrice queries /api/mt5/tickers FIRST & matches XAUUSDm (2688.75), NOT index-0 EURUSDm!
            val priceRes = mt5.fetchCurrentPrice("XAU/USD")
            assertTrue(priceRes.isSuccess)
            assertEquals(2_688.75, priceRes.getOrNull()!!, 1e-6)
            val tickerCall = capturedCalls.first { it.path == "/api/mt5/tickers" }
            assertEquals("XAU/USD", tickerCall.params["symbol"])
            assertEquals("m", tickerCall.params["suffix"])

            // 3. syncPositionSlTpOnBridge posts to /api/mt5/modify_sltp with sl/tp/suffix
            val creds = PlatformCredentials(mt5BridgeUrl = "http://exness-bridge.local:8080", exnessSymbolSuffix = "m")
            val modRes = mt5.syncPositionSlTpOnBridge(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                stopLoss = 2_670.0,
                takeProfit = 2_720.0
            )
            assertTrue(modRes.isSuccess)
            val modCall = capturedCalls.last { it.path == "/api/mt5/modify_sltp" }
            val modBody = JSONObject(modCall.body)
            assertEquals("XAU/USD", modBody.getString("symbol"))
            assertEquals("LONG", modBody.getString("side"))
            assertEquals(2_670.0, modBody.getDouble("sl"), 1e-6)
            assertEquals(2_720.0, modBody.getDouble("tp"), 1e-6)
            assertEquals("m", modBody.getString("suffix"))

            // 4. Bridge returns 503 -> clean fallback & isExnessLiveFeedActive() == false
            bridgeOnline.set(false)
            val fallbackCandles = mt5.fetchCandles("XAU/USD", "15m", limit = 60)
            assertTrue("Offline bridge must cleanly fall back to deterministic candles", fallbackCandles.isSuccess)
            assertEquals(60, fallbackCandles.getOrNull()!!.size)
            assertFalse("isExnessLiveFeedActive must turn false when bridge returns 503", mt5.isExnessLiveFeedActive())
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun mt5Strategy_bridgeReconfiguration_clearsCacheAndIsolatesDemoFromLive() = runBlocking {
        val observedSuffixes = CopyOnWriteArrayList<String>()
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val captured = captureHttp(req)
                when (captured.path) {
                    "/api/health" -> jsonResponse(req, 200, """{"balance":15000.0,"mt5_exness_connected":true}""")
                    "/api/mt5/tickers" -> {
                        val suffix = captured.params["suffix"].orEmpty()
                        observedSuffixes.add(suffix)
                        val px = if (suffix == "c") 2_699.25 else 2_680.50
                        jsonResponse(req, 200, """{"symbol":"XAU/USD","price":$px}""")
                    }
                    else -> throw IOException("Unexpected: ${req.url}")
                }
            }
        )
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)

            val liveCreds = PlatformCredentials(mt5BridgeUrl = "http://bridge-a.local:8080", exnessSymbolSuffix = "m")
            val demoCreds = PlatformCredentials(mt5BridgeUrl = "", exnessSymbolSuffix = "m")

            assertTrue(mt5.probeBridge(liveCreds.mt5BridgeUrl).isSuccess)
            // Bug #5 regression: MT5 Demo (blank bridgeUrl) MUST NOT be reported as live-connected!
            assertTrue(mt5.isLiveAccountConnected(liveCreds))
            assertFalse("Blank bridgeUrl Demo creds must NOT appear live-connected", mt5.isLiveAccountConnected(demoCreds))

            mt5.configureLiveFeedBridge("http://bridge-a.local:8080", "m")
            assertEquals(2_680.50, mt5.fetchCurrentPrice("XAU/USD").getOrNull()!!, 1e-6)

            // Reconfigure suffix immediately ("m" -> "c"): must bust 1.5s cache and query with "c"!
            mt5.configureLiveFeedBridge("http://bridge-a.local:8080", "c")
            assertEquals(2_699.25, mt5.fetchCurrentPrice("XAU/USD").getOrNull()!!, 1e-6)
            assertEquals(listOf("m", "c"), observedSuffixes)

            // Clearing bridge URL resets connection state
            mt5.configureLiveFeedBridge("", "m")
            assertFalse(mt5.isExnessLiveFeedActive())
            assertFalse(mt5.isLiveAccountConnected(liveCreds))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun defaultPortfolioRepository_mt5LiveBridge_syncsSlTpOnOpenEditAndBe() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_mt5_sltp").toFile()
        val modifyPayloads = CopyOnWriteArrayList<JSONObject>()
        val mt5CandlesJson = JSONObject().apply {
            val arr = JSONArray()
            val baseTs = 1_700_000_000L
            for (i in 0 until 40) {
                arr.put(JSONObject().apply {
                    put("time", baseTs + i * 3_600L)
                    put("open", 2_652.0)
                    put("high", 2_662.0)
                    put("low", 2_648.0)
                    put("close", 2_660.0)
                    put("tick_volume", 200.0)
                })
            }
            put("candles", arr)
        }.toString()
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val captured = captureHttp(req)
                if (req.url.host != "mt5-live.local") {
                    throw IOException("Blocked external host: ${req.url.host}")
                }
                when (captured.path) {
                    "/api/health" -> jsonResponse(req, 200, """{"balance":10000.0,"mt5_exness_connected":true}""")
                    "/api/positions" -> jsonResponse(req, 200, "[]")
                    "/api/mt5/candles" -> jsonResponse(req, 200, mt5CandlesJson)
                    "/api/mt5/tickers" -> jsonResponse(req, 200, """{"symbol":"XAU/USD","price":2660.0}""")
                    "/api/trade/open" -> jsonResponse(req, 200, """{"ticket":501}""")
                    "/api/mt5/modify_sltp" -> {
                        modifyPayloads.add(JSONObject(captured.body))
                        jsonResponse(req, 200, """{"ok":true}""")
                    }
                    else -> jsonResponse(req, 200, "{}")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val navBus = DefaultAppNavigationBus()
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(scope, registry, analysisEngine, store, settingsRepo, navBus, client, dispatchers, logger)
            val posMgr = PositionManager(10_000.0)
            val portfolioRepo = DefaultPortfolioRepository(scope, posMgr, registry, marketRepo, settingsRepo, analysisEngine, store, navBus, dispatchers, logger)

            val creds = PlatformCredentials(mt5BridgeUrl = "http://mt5-live.local:8080", exnessSymbolSuffix = "m")
            vault.saveCredentials(TradingPlatform.MT5, AccountEnv.MAINNET, creds)
            mt5.configureLiveFeedBridge(creds.mt5BridgeUrl, creds.exnessSymbolSuffix)
            assertTrue(marketRepo.switchPlatform(TradingPlatform.MT5, AccountEnv.MAINNET).isSuccess)
            portfolioRepo.loadSession(TradingPlatform.MT5, AccountEnv.MAINNET)
            assertTrue(portfolioRepo.syncWalletAndLivePositions().isSuccess)

            // 1. Open position -> calls /api/mt5/modify_sltp
            val openRes = portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 2_630.0,
                takeProfit = 2_710.0,
                priceOverride = 2_650.0,
                symbolOverride = "XAU/USD"
            )
            assertTrue("Expected MT5 openPosition success, got: $openRes", openRes.isSuccess)
            assertEquals(1, modifyPayloads.size)
            assertEquals(2_630.0, modifyPayloads[0].getDouble("sl"), 1e-6)
            assertEquals(2_710.0, modifyPayloads[0].getDouble("tp"), 1e-6)
            assertEquals("m", modifyPayloads[0].getString("suffix"))

            // 2. Edit SL/TP -> calls /api/mt5/modify_sltp
            val posId = portfolioRepo.positions.value.single().id
            assertTrue(portfolioRepo.updatePositionTpSl(posId, 2_640.0, 2_725.0).isSuccess)
            assertEquals(2, modifyPayloads.size)
            assertEquals(2_640.0, modifyPayloads[1].getDouble("sl"), 1e-6)
            assertEquals(2_725.0, modifyPayloads[1].getDouble("tp"), 1e-6)

            // 3. Move SL to Breakeven -> calls /api/mt5/modify_sltp with sl == entryPrice (2650.0)
            portfolioRepo.onLivePricesUpdated(mapOf("XAU/USD" to 2_670.0))
            assertTrue(portfolioRepo.moveSlToBreakeven(posId).isSuccess)
            assertEquals(3, modifyPayloads.size)
            assertEquals(2_650.0, modifyPayloads[2].getDouble("sl"), 1e-6)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun botStateStore_andCredentialVault_v55FullPersistenceRoundTrip() {
        val tempDir = Files.createTempDirectory("mybot_v55_persist").toFile()
        val logger = DefaultAppLogger(isDebugBuild = true)
        try {
            val writerStore = BotStateStore(tempDir, logger)
            val v55Config = AutoBotConfig(
                maxPositions = 3,
                maxCoins = 25,
                allowedSymbols = listOf("BTC/USDT", "SOL/USDT"),
                capitalPerTradePct = 25.0,
                riskPerTradePct = 1.2,
                minConfluenceScore = 60,
                minWinProbability = 70,
                allocatedCapitalUsd = 500.0,
                tradingTimeframe = "5m",
                mtfFilterMode = MtfFilterMode.ADVISORY_ONLY,
                minVolume24hUsd = 50_000_000.0,
                minRvol = 0.65,
                enforceLiquidityFilter = false
            )
            val v55Pos = PositionItem(
                id = "pos_v55_1",
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 0.05,
                entryPrice = 90_000.0,
                markPrice = 91_000.0,
                liqPrice = 73_000.0,
                stopLoss = 88_000.0,
                initialStopLoss = 88_000.0,
                tp1Price = 92_000.0,
                takeProfit = 95_000.0,
                tp3Price = 98_000.0,
                marginUsed = 900.0,
                notionalValue = 4_500.0,
                entryTimeframe = "5m",
                exchangeStopOrderId = "SL_77881",
                exchangeTakeProfitOrderId = "TP_88991"
            )
            writerStore.saveState(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.TESTNET,
                state = PersistedBotState(
                    walletBalance = 9_850.0,
                    realizedPnlTotal = 150.0,
                    positions = listOf(v55Pos),
                    autoBotConfig = v55Config,
                    activeSymbol = "BTC/USDT",
                    timeframe = "4h",
                    marketMode = MarketMode.FUTURES,
                    leverage = 5,
                    autoTrading = true // MUST be reset to false on cold start!
                )
            )

            // Re-read using a brand new BotStateStore instance
            val readerStore = BotStateStore(tempDir, logger)
            val loaded = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertFalse("Cold-start safety: autoTrading MUST always load as false", loaded.autoTrading)
            assertEquals("5m", loaded.autoBotConfig.tradingTimeframe)
            assertEquals(MtfFilterMode.ADVISORY_ONLY, loaded.autoBotConfig.mtfFilterMode)
            assertEquals(50_000_000.0, loaded.autoBotConfig.minVolume24hUsd, 1e-6)
            assertEquals(0.65, loaded.autoBotConfig.minRvol, 1e-6)
            assertFalse(loaded.autoBotConfig.enforceLiquidityFilter)

            val loadedPos = loaded.positions.single()
            assertEquals("SL_77881", loadedPos.exchangeStopOrderId)
            assertEquals("TP_88991", loadedPos.exchangeTakeProfitOrderId)
            assertEquals("5m", loadedPos.entryTimeframe)

            // CredentialVault round-trip for exnessSymbolSuffix, guardianKeepAliveEnabled, RemoteCloudConfig
            val vault = CredentialVault.inMemory(logger)
            assertTrue("Guardian keep-alive defaults to true", vault.isGuardianKeepAliveEnabled())
            vault.setGuardianKeepAliveEnabled(false)
            assertFalse(vault.isGuardianKeepAliveEnabled())

            vault.saveCredentials(
                TradingPlatform.MT5,
                AccountEnv.MAINNET,
                PlatformCredentials(
                    mt5Login = "123456",
                    mt5Server = "Exness-MT5Real",
                    mt5BridgeUrl = "http://bridge.example.local:8080",
                    exnessSymbolSuffix = "c"
                )
            )
            val loadedMt5Creds = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
            assertEquals("c", loadedMt5Creds.exnessSymbolSuffix)
            assertEquals("http://bridge.example.local:8080", loadedMt5Creds.mt5BridgeUrl)

            val cloudCfg = RemoteCloudConfig(
                enabled = true,
                serverUrl = "https://quant.example.com",
                apiToken = "TOP_SECRET_QUANT_TOKEN"
            )
            vault.saveRemoteCloudConfig(cloudCfg)
            assertEquals(cloudCfg, vault.loadRemoteCloudConfig())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun advisorNarrativeGenerator_includesMtfSection_andHandlesEmptySnapshotsCleanly() {
        val mtfAligned = MultiTimeframeAnalysis(
            executionTimeframe = "15m",
            htfTimeframes = listOf("1h", "4h"),
            htfBias = "BULLISH",
            htfAlignment = "ALIGNED",
            alignmentLabelVi = "✅ Đồng pha khung lớn (1H Tăng (88) • 4H Tăng (88))",
            entryStyleVi = "Intraday (15M)",
            summaryVi = "Top-Down (Intraday (15M)): Khung lớn xác nhận xu hướng Tăng chủ đạo.",
            snapshots = listOf(TimeframeBiasSnapshot("1h", "BULLISH", "Xu hướng Tăng", 88))
        )
        val withMtf = AdvisorNarrativeGenerator.generate(buildRecommendation(mtf = mtfAligned))
        assertTrue(withMtf.trendBody.contains("Đa khung thời gian (MTF"))
        assertTrue(withMtf.trendBody.contains("Intraday (15M)"))
        assertFalse(withMtf.trendBody.contains("NaN"))

        val withoutMtf = AdvisorNarrativeGenerator.generate(buildRecommendation(mtf = MultiTimeframeAnalysis()))
        assertFalse(withoutMtf.trendBody.contains("Đa khung thời gian (MTF"))
        assertFalse(withoutMtf.trendBody.contains("NaN"))
        assertNotNull(withoutMtf.manageBody)
    }

    @Test
    fun mtf_htfFetchFailure_neverBlocksOrCrashesMarketScan() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_mtf_fail").toFile()
        val klines15m = buildBinanceKlinesJson(buildTrendCandles(80, 3_000.0, 5.0))
        val tickersJson = """[{"symbol":"ETHUSDT","lastPrice":"3400","quoteVolume":"900000000","priceChangePercent":"1.8","highPrice":"3450","lowPrice":"3300"}]"""

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    path.endsWith("/fapi/v1/klines") && req.url.queryParameter("interval") == "15m" ->
                        jsonResponse(req, 200, klines15m)
                    else -> throw IOException("Simulated HTF upstream timeout")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysisEngine,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = DefaultAppNavigationBus(),
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            marketRepo.sizingParamsProvider = {
                MarketSizingParams(
                    allowedSymbols = listOf("ETH/USDT"),
                    tradingTimeframe = "15m",
                    mtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
                )
            }

            val res = marketRepo.scanMarket(walletOnly = false)
            assertTrue("Scan must succeed even if HTF klines time out", res.isSuccess)
            val rec = res.getOrNull()!!.single()
            assertEquals("ETH/USDT", rec.symbol)
            assertEquals("15m", rec.timeframe)
            assertTrue("MTF snapshots empty on HTF failure without crashing", rec.mtf.snapshots.isEmpty())
            assertEquals("NEUTRAL", rec.mtf.htfAlignment)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mtf_offMode_triggersZeroHtfNetworkRequests() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_mtf_off").toFile()
        val intervalsFetched = CopyOnWriteArrayList<String>()
        val klines5m = buildBinanceKlinesJson(buildTrendCandles(80, 150.0, 0.6))
        val tickersJson = """[{"symbol":"SOLUSDT","lastPrice":"198","quoteVolume":"400000000","priceChangePercent":"3.0","highPrice":"200","lowPrice":"190"}]"""

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    path.endsWith("/fapi/v1/klines") -> {
                        val tf = req.url.queryParameter("interval").orEmpty()
                        intervalsFetched.add(tf)
                        jsonResponse(req, 200, klines5m)
                    }
                    else -> throw IOException("Unexpected: $path")
                }
            }
        )
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysisEngine,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = DefaultAppNavigationBus(),
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            marketRepo.sizingParamsProvider = {
                MarketSizingParams(
                    allowedSymbols = listOf("SOL/USDT"),
                    tradingTimeframe = "5m",
                    mtfFilterMode = MtfFilterMode.OFF
                )
            }

            val res = marketRepo.scanMarket(walletOnly = false)
            assertTrue(res.isSuccess)
            assertEquals("MtfFilterMode.OFF must fetch ONLY execution timeframe 5m", listOf("5m"), intervalsFetched)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun binanceStrategy_concurrentSlAndTp4130Recovery_neverCrossCancelsEachOther() = runBlocking {
        val calls = CopyOnWriteArrayList<CapturedHttp>()
        val exchangeInfoBody = buildExchangeInfoJson("ETHUSDT", tickSize = "0.01", stepSize = "0.001")
        val sl4130 = AtomicBoolean(true)
        val tp4130 = AtomicBoolean(true)
        val openOrdersJson = """
            [
              {"orderId": 41001, "symbol": "ETHUSDT", "side": "SELL", "type": "STOP_MARKET", "closePosition": true},
              {"orderId": 42001, "symbol": "ETHUSDT", "side": "SELL", "type": "TAKE_PROFIT_MARKET", "closePosition": true}
            ]
        """.trimIndent()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val captured = captureHttp(req)
                calls.add(captured)
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/openOrders") -> jsonResponse(req, 200, openOrdersJson)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val type = captured.params["type"].orEmpty()
                        if (type == "STOP_MARKET" && sl4130.compareAndSet(true, false)) {
                            jsonResponse(req, 400, """{"code":-4130,"msg":"An open stop or take profit order already exists."}""")
                        } else if (type == "TAKE_PROFIT_MARKET" && tp4130.compareAndSet(true, false)) {
                            jsonResponse(req, 400, """{"code":-4130,"msg":"An open stop or take profit order already exists."}""")
                        } else if (type == "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":41002,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":42002,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                        jsonResponse(req, 200, """{"orderId":${captured.params["orderId"]},"status":"CANCELED"}""")
                    else -> throw IOException("Unexpected: $path")
                }
            }
        )
        try {
            val strategy = BinanceExchangeStrategy(client, UnconfinedDispatchers(), DefaultAppLogger(true), DefaultAnalysisEngine())
            val creds = PlatformCredentials("CROSS_KEY", "CROSS_SECRET")

            // SL -4130 recovery cancels ONLY #41001
            val slRes = strategy.syncProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                stopPrice = 3_000.0,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success("41002"), slRes)
            assertEquals(
                listOf("41001"),
                calls.filter { it.method == "DELETE" }.map { it.params["orderId"] }
            )

            // TP -4130 recovery cancels ONLY #42001
            calls.clear()
            val tpRes = strategy.syncTakeProfitOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                takeProfitPrice = 3_500.0,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success("42002"), tpRes)
            assertEquals(
                listOf("42001"),
                calls.filter { it.method == "DELETE" }.map { it.params["orderId"] }
            )
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
