package com.example.mybot

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PillarScores
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.ScoredSignal
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.MarketCapRanker
import com.example.mybot.feature.analysis.domain.QuantitativeSignalScorer
import com.example.mybot.feature.analysis.domain.TradePlanBuilder
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.EntryFreshnessGuard
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Track 5 Audit & Verification Suite (Agent 5B):
 * Covers Bot Trading Algorithm Accuracy, Closed-Candle Anti-Repaint, Flash-Wick / Extreme-ATR /
 * Dead-Chop / Tug-of-War guards, TradePlanBuilder strict monotonicity & NaN hardening,
 * Anti-Junk Liquidity Filter (blocking obscure Testnet micro-caps like CYS/USDT & BTW/USDT while
 * approving Tier 1/2 majors), Minimum R:R gate, EntryFreshnessGuard malformed input rejection,
 * and DefaultAutoBotRepository stale-candidate clearing, mid-loop guards & exception handling.
 */
class AlgorithmAccuracyAuditTest {

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun utcMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
        cal.clear()
        cal.set(year, month1Based - 1, day, hour, minute, 0)
        return cal.timeInMillis
    }

    private fun defaultLimits(refPrice: Double = 100.0, isLotUnit: Boolean = false): MarketLimits =
        MarketLimits(
            minAmount = if (isLotUnit) 0.01 else 0.001,
            minCost = 5.0,
            contractSize = if (isLotUnit) 100.0 else 1.0,
            valuePerPoint = if (isLotUnit) 100.0 else 1.0,
            marginPerUnit = if (isLotUnit) refPrice * 100.0 else refPrice,
            isLotUnit = isLotUnit
        )

    private fun buildTrendingBullCandles(count: Int = 80, basePrice: Double = 500.0): List<Candle> {
        val candles = ArrayList<Candle>(count)
        var prevClose = basePrice
        val startMs = utcMs(2026, 6, 1, 0, 0)
        for (i in 0 until count) {
            val drift = 0.65 + 0.30 * sin(i * 0.25)
            val open = prevClose
            val close = open + drift
            val body = abs(close - open)
            val high = max(open, close) + 0.40 + 0.20 * body
            val low = min(open, close) - 0.30 - 0.15 * body
            val vol = 1_200.0 + 300.0 * abs(sin(i * 0.31))
            candles.add(
                Candle(
                    timestampMs = startMs + i * 14_400_000L,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = vol
                )
            )
            prevClose = close
        }
        return candles
    }

    private fun buildCleanBullSnapshot(
        currentPrice: Double = 100.0,
        atrVal: Double = 2.0,
        adxVal: Double = 30.0,
        bbWidth: Double = 4.0,
        rvolVal: Double = 1.5,
        rsiCurr: Double = 60.0,
        rsiPrev: Double = 56.0,
        plusDi: Double = 32.0,
        minusDi: Double = 12.0,
        stDir: Int = 1,
        stLine: Double = 95.0,
        ict: IctAnalysis = IctAnalysis(
            dealingHigh = 110.0,
            dealingLow = 90.0,
            equilibrium50 = 100.0,
            dealingRangePct = 40.0,
            priceZone = "DISCOUNT"
        )
    ): IndicatorSnapshot = IndicatorSnapshot(
        currentPrice = currentPrice,
        ema21 = currentPrice * 0.99,
        ema50 = currentPrice * 0.97,
        ema200 = currentPrice * 0.92,
        ema200Rising = true,
        ema200Falling = false,
        rsiCurr = rsiCurr,
        rsiPrev = rsiPrev,
        stochK = 62.0,
        stochD = 52.0,
        macdLine = 1.2,
        macdSig = 0.8,
        macdHist = 0.4,
        macdHistPrev = 0.2,
        atrVal = atrVal,
        adxVal = adxVal,
        plusDi = plusDi,
        minusDi = minusDi,
        stDir = stDir,
        stLine = stLine,
        vwapVal = currentPrice * 0.99,
        rvolVal = rvolVal,
        bbWidth = bbWidth,
        bbPctB = 0.60,
        swingHigh = currentPrice + atrVal * 4.0,
        swingLow = max(1e-6, currentPrice - atrVal * 4.0),
        macroHigh = currentPrice + atrVal * 6.0,
        macroLow = max(1e-6, currentPrice - atrVal * 6.0),
        fibRange = atrVal * 8.0,
        ict = ict
    )

    private fun buildRecommendation(
        symbol: String = "BTC/USDT",
        timeframe: String = "4h",
        side: TradeSide = TradeSide.LONG,
        currentPrice: Double = 100.0,
        stopLoss: Double = if (side == TradeSide.LONG) 96.0 else 104.0,
        tp1Price: Double = if (side == TradeSide.LONG) 104.0 else 96.0,
        tp2Price: Double = if (side == TradeSide.LONG) 108.0 else 92.0,
        tp3Price: Double = if (side == TradeSide.LONG) 112.0 else 88.0,
        ema21: Double = 100.0,
        atr: Double = 2.0,
        rsi: Double = if (side == TradeSide.LONG) 58.0 else 42.0,
        bbPctB: Double = if (side == TradeSide.LONG) 0.55 else 0.45,
        confluenceScore: Int = 78,
        winProbability: Int = 80,
        rrRatio: Double = 2.0,
        volumeUsdt: Double = 500_000_000.0,
        rvol: Double = 1.4,
        capTier: Int = 4,
        capTierLabel: String = "Altcoin",
        autoRankScore: Double = 0.0,
        pillars: PillarScores = PillarScores(
            trendPts = 24.0,
            adxDiPts = 14.0,
            momentumPts = 16.0,
            volumeVwapPts = 12.0,
            ictPts = 12.0,
            bullTotal = if (side == TradeSide.LONG) 78.0 else 10.0,
            bearTotal = if (side == TradeSide.LONG) 10.0 else 78.0
        ),
        isLotUnit: Boolean = false,
        generatedAtMs: Long = 1_000_000L
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = MarketMode.FUTURES,
        currentPrice = currentPrice,
        trendStatus = if (side == TradeSide.LONG) "UPTREND DÀI HẠN MẠNH (MACRO BULL)" else "DOWNTREND DÀI HẠN MẠNH (MACRO BEAR)",
        marketRegime = "XU HƯỚNG DÀI HẠN RÕ RÀNG",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A+",
        confluenceScore = confluenceScore,
        winProbability = winProbability,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "VÀO LỆNH THEO SÓNG DÀI HẠN (MARKET + LIMIT)",
        recommendedEntry = currentPrice,
        marketEntry = currentPrice,
        pullbackEntry = if (side == TradeSide.LONG) currentPrice * 0.99 else currentPrice * 1.01,
        deepPullbackEntry = if (side == TradeSide.LONG) currentPrice * 0.98 else currentPrice * 1.02,
        entryZoneText = "$currentPrice",
        entryGuide = "Audit setup",
        stopLoss = stopLoss,
        slPct = abs(currentPrice - stopLoss) / max(1e-9, currentPrice) * 100.0,
        slReason = "ATR",
        tp1Price = tp1Price,
        tp2Price = tp2Price,
        tp3Price = tp3Price,
        tp1Pct = abs(tp1Price - currentPrice) / max(1e-9, currentPrice) * 100.0,
        tp2Pct = abs(tp2Price - currentPrice) / max(1e-9, currentPrice) * 100.0,
        tp3Pct = abs(tp3Price - currentPrice) / max(1e-9, currentPrice) * 100.0,
        rrRatio = rrRatio,
        tpStrategyGuide = "TP",
        suggestedAmount = 1.0,
        marginRequired = 200.0,
        maxLossUsd = 100.0,
        expectedProfitTp1 = 100.0,
        expectedProfitTp2 = 200.0,
        expectedProfitTp3 = 300.0,
        isLotUnit = isLotUnit,
        ema21 = ema21,
        rsi = rsi,
        bbPctB = bbPctB,
        atr = atr,
        rvol = rvol,
        capTier = capTier,
        capTierLabel = capTierLabel,
        autoRankScore = autoRankScore,
        volumeUsdt = volumeUsdt,
        pillars = pillars,
        generatedAtMs = generatedAtMs
    )

    private class FetchPriceCustomStrategy(
        private val delegate: ExchangeStrategy,
        private val onFetchPrice: suspend (String, MarketMode) -> AppResult<Double>
    ) : ExchangeStrategy by delegate {
        override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
            onFetchPrice(symbol, marketMode)
    }

    private data class RepoAuditStack(
        val tempDir: File,
        val client: OkHttpClient,
        val scope: CoroutineScope,
        val marketRepo: DefaultMarketRepository,
        val portfolioRepo: DefaultPortfolioRepository,
        val autoBotRepo: DefaultAutoBotRepository
    ) {
        fun close() {
            marketRepo.stopRealtimeLoops()
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    private fun buildRepoStack(
        fetchPriceBehavior: (suspend (String, MarketMode) -> AppResult<Double>)? = null,
        priceMapProvider: (() -> Map<String, Double>)? = null
    ): RepoAuditStack {
        val tempDir = Files.createTempDirectory("mybot_algo_audit").toFile()
        val dispatchers = UnconfinedDispatchers()
        val client = OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(Interceptor { chain ->
                throw IOException("Offline audit blocks network call: ${chain.request().url}")
            })
            .build()
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val flags = FeatureFlags(FeatureFlagConfig())
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()

        val rawBinance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val activeBinance: ExchangeStrategy = if (fetchPriceBehavior != null) {
            FetchPriceCustomStrategy(rawBinance, fetchPriceBehavior)
        } else {
            rawBinance
        }
        val mt5 = Mt5ExchangeStrategy(activeBinance, client, dispatchers, logger, analysisEngine)
        val registry = DefaultExchangeStrategyRegistry(listOf(activeBinance, mt5))
        val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
        val baseMarketRepo = DefaultMarketRepository(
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
        val effectiveMarketRepo: MarketRepository = if (priceMapProvider != null) {
            object : MarketRepository by baseMarketRepo {
                override fun getLatestPriceMap(): Map<String, Double> = priceMapProvider()
            }
        } else {
            baseMarketRepo
        }
        val positionManager = PositionManager(initialBalance = 10_000.0)
        val portfolioRepo = DefaultPortfolioRepository(
            scope = scope,
            positionEngine = positionManager,
            strategyRegistry = registry,
            marketRepository = effectiveMarketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )
        val engine = AutoTraderEngine(analysisEngine)
        val autoBotRepo = DefaultAutoBotRepository(
            engine = engine,
            marketRepository = effectiveMarketRepo,
            portfolioRepository = portfolioRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            featureFlags = flags,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger,
            strategyRegistry = registry
        )
        return RepoAuditStack(
            tempDir = tempDir,
            client = client,
            scope = scope,
            marketRepo = baseMarketRepo,
            portfolioRepo = portfolioRepo,
            autoBotRepo = autoBotRepo
        )
    }

    // =========================================================================
    // 1. Closed-Candle Anti-Repaint Stability & Flash-Wick Penalty (> 3.5x ATR)
    // =========================================================================

    @Test
    fun closedCandleAntiRepaint_midCandleSpikeDoesNotCorruptIndicatorsAndTriggersFlashWickPenalty() {
        val baseCandles = buildTrendingBullCandles(count = 80, basePrice = 500.0)
        val fixedNow = utcMs(2026, 6, 15, 14, 0)

        val baselineEnriched = IndicatorCalculator.enrich(baseCandles)
        val closedBar = baselineEnriched[baselineEnriched.size - 2]
        val stablePrice = closedBar.close
        val baselineSnap = QuantitativeSignalScorer.extractSnapshot(baselineEnriched, stablePrice, fixedNow)
        val baselineSig = QuantitativeSignalScorer.evaluate(baselineSnap, "BTC/USDT", MarketMode.FUTURES, 5)

        // Mutate ONLY the live forming candle (candles.last()) with an extreme mid-bar flash crash + wick (> 3.5x ATR)
        val atrRef = closedBar.atr
        val mutatedRaw = baseCandles.toMutableList()
        val liveIdx = mutatedRaw.lastIndex
        val liveOrig = mutatedRaw[liveIdx]
        mutatedRaw[liveIdx] = liveOrig.copy(
            high = liveOrig.open + atrRef * 2.5,
            low = liveOrig.open - atrRef * 6.0,
            close = liveOrig.open - atrRef * 5.0,
            volume = liveOrig.volume * 6.0
        )
        val mutatedEnriched = IndicatorCalculator.enrich(mutatedRaw)
        val mutatedSnap = QuantitativeSignalScorer.extractSnapshot(mutatedEnriched, stablePrice, fixedNow)

        // Indicator snapshot MUST remain pinned to closed candle [size - 2], immune to live-bar repaint
        assertEquals("EMA21 must come from closed bar", baselineSnap.ema21, mutatedSnap.ema21, 1e-9)
        assertEquals("EMA50 must come from closed bar", baselineSnap.ema50, mutatedSnap.ema50, 1e-9)
        assertEquals("EMA200 must come from closed bar", baselineSnap.ema200, mutatedSnap.ema200, 1e-9)
        assertEquals("RSI must come from closed bar", baselineSnap.rsiCurr, mutatedSnap.rsiCurr, 1e-9)
        assertEquals("MACD line must come from closed bar", baselineSnap.macdLine, mutatedSnap.macdLine, 1e-9)
        assertEquals("MACD hist must come from closed bar", baselineSnap.macdHist, mutatedSnap.macdHist, 1e-9)
        assertEquals("ADX must come from closed bar", baselineSnap.adxVal, mutatedSnap.adxVal, 1e-9)
        assertEquals("Supertrend dir must come from closed bar", baselineSnap.stDir, mutatedSnap.stDir)
        assertEquals("Supertrend line must come from closed bar", baselineSnap.stLine, mutatedSnap.stLine, 1e-9)
        assertEquals("ATR must come from closed bar", baselineSnap.atrVal, mutatedSnap.atrVal, 1e-9)

        // Evaluating mutatedSnap MUST trigger flash-wick penalty (-12 pts, winProbability <= 64) & warning reason
        val mutatedSig = QuantitativeSignalScorer.evaluate(mutatedSnap, "BTC/USDT", MarketMode.FUTURES, 5)
        assertTrue(
            "Flash-wick candle (> 3.5x ATR) must lower confluenceScore (${mutatedSig.confluenceScore} vs ${baselineSig.confluenceScore})",
            mutatedSig.confluenceScore <= baselineSig.confluenceScore - 12
        )
        assertTrue(
            "Flash-wick candle must cap winProbability <= 64, got ${mutatedSig.winProbability}",
            mutatedSig.winProbability <= 64
        )
        assertTrue(
            "Expected flash-wick warning reason mentioning 3.5x ATR",
            mutatedSig.reasons.any { it.contains("3.5x ATR") }
        )
        // If live bar also flipped Supertrend direction vs closed bar, mid-bar repaint warning must fire too
        if (mutatedEnriched.last().supertrendDir != closedBar.supertrendDir) {
            assertTrue(
                "Expected mid-bar repaint flip warning when live bar flips Supertrend",
                mutatedSig.reasons.any { it.contains("repaint", ignoreCase = true) }
            )
        }
    }

    // =========================================================================
    // 2. Extreme Pump-and-Dump Volatility Guard (> 7% scorer, > 8.5% engine)
    // =========================================================================

    @Test
    fun extremePumpDumpVolatility_penalizedInScorerAndBlockedInAutoTraderEngine() {
        val normalSnap = buildCleanBullSnapshot(currentPrice = 100.0, atrVal = 2.0) // 2% ATR
        val extremeSnap = buildCleanBullSnapshot(currentPrice = 100.0, atrVal = 8.0) // 8% ATR (> 7%)

        val normalSig = QuantitativeSignalScorer.evaluate(normalSnap, "PUMP/USDT", MarketMode.FUTURES, 5)
        val extremeSig = QuantitativeSignalScorer.evaluate(extremeSnap, "PUMP/USDT", MarketMode.FUTURES, 5)

        assertTrue(
            "Extreme volatility (> 7% ATR/price) must cut confluenceScore by >= 14 pts (${extremeSig.confluenceScore} vs ${normalSig.confluenceScore})",
            extremeSig.confluenceScore <= normalSig.confluenceScore - 14
        )
        assertTrue(
            "Extreme volatility must cap winProbability <= 60%, got ${extremeSig.winProbability}",
            extremeSig.winProbability <= 60
        )
        assertTrue(
            "Market regime must flag extreme pump-and-dump volatility, got: ${extremeSig.marketRegime}",
            extremeSig.marketRegime.contains("BƠM XẢ CỰC ĐOAN")
        )
        assertTrue(
            "Reasons must include > 7%/nến volatility warning",
            extremeSig.reasons.any { it.contains("7%/nến") }
        )

        // AutoTraderEngine blocks > 8.5% ATR/price even on a high-score priority coin
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val volatileRec = buildRecommendation(
            symbol = "BTC/USDT",
            currentPrice = 100.0,
            stopLoss = 92.0,
            tp1Price = 108.0,
            tp2Price = 116.0,
            tp3Price = 124.0,
            atr = 9.0, // 9.0% > 8.5%
            confluenceScore = 82,
            winProbability = 82
        )
        val eval = engine.evaluate(
            scannerResults = listOf(volatileRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )
        assertTrue("ATR/price = 9.0% > 8.5% must be rejected by AutoTraderEngine", eval.ordersToOpen.isEmpty())
        val cand = eval.topCandidates.single()
        assertFalse(cand.eligible)
        assertTrue(
            "Skip reason must mention 8.5%/nến, got: ${cand.skipReason}",
            cand.skipReason.contains("8.5%/nến")
        )

        // Boundary check: 8.4% <= 8.5% should NOT be blocked by the volatility gate
        val belowCapRec = volatileRec.copy(atr = 8.4)
        val okEval = engine.evaluate(
            scannerResults = listOf(belowCapRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )
        assertEquals("ATR/price = 8.4% <= 8.5% must pass AutoTraderEngine", 1, okEval.ordersToOpen.size)
    }

    // =========================================================================
    // 3. Dead-Chop Sideway Penalty (adx < 16, bbWidth < 2.2, rvol < 1.3)
    // =========================================================================

    @Test
    fun deadChopSideway_appliesMinus10PenaltyAndDeadChopRegime() {
        // Same indicators except bbWidth/rvol: compare compressed squeeze (bbWidth=2.3 -> 0 adj at adx=19? No, adx=15)
        // Use identical rvol=1.1, adx=15.0, differing ONLY on bbWidth=1.8 (dead chop -10) vs bbWidth=2.4 (squeeze 0)
        val squeezeSnap = buildCleanBullSnapshot(adxVal = 15.0, bbWidth = 2.4, rvolVal = 1.1)
        val deadChopSnap = buildCleanBullSnapshot(adxVal = 15.0, bbWidth = 1.8, rvolVal = 1.1)

        val squeezeSig = QuantitativeSignalScorer.evaluate(squeezeSnap, "ETH/USDT", MarketMode.FUTURES, 5)
        val deadChopSig = QuantitativeSignalScorer.evaluate(deadChopSnap, "ETH/USDT", MarketMode.FUTURES, 5)

        assertEquals(
            "Dead-chop (adx<16, bbWidth<2.2, rvol<1.3) must apply exact -10 pt penalty vs tight squeeze",
            squeezeSig.confluenceScore - 10,
            deadChopSig.confluenceScore
        )
        assertTrue(
            "Market regime must identify SIDEWAYS CHẾT, got: ${deadChopSig.marketRegime}",
            deadChopSig.marketRegime.contains("SIDEWAYS CHẾT")
        )
        assertTrue(
            "Reasons must include dead-chop warning",
            deadChopSig.reasons.any { it.contains("Sideways nén chết") }
        )

        // Breakout volume (rvol >= 1.3) escapes dead-chop penalty
        val breakoutSnap = buildCleanBullSnapshot(adxVal = 15.0, bbWidth = 1.8, rvolVal = 1.35)
        val breakoutSig = QuantitativeSignalScorer.evaluate(breakoutSnap, "ETH/USDT", MarketMode.FUTURES, 5)
        assertFalse(
            "High RVOL (>= 1.3) must NOT classify as dead chop",
            breakoutSig.marketRegime.contains("SIDEWAYS CHẾT")
        )
    }

    // =========================================================================
    // 4. Tug-of-War Ambiguity Guard (< 10 pts in scorer, < 8 pts in engine)
    // =========================================================================

    @Test
    fun tugOfWarAmbiguity_penalizedAndCappedInScorerAndBlockedInAutoTraderEngine() {
        // Construct conflicting bull/bear snapshot so abs(bullTotal - bearTotal) < 6.0 (strong tug-of-war)
        val tugSnap = IndicatorSnapshot(
            currentPrice = 100.0,
            ema21 = 99.0,      // bull +2 (price > ema21)
            ema50 = 101.0,     // ema21 < ema50
            ema200 = 98.0,     // bull +7 (price > ema200) + bull +4 (ema50 > ema200) = 13 bull
            ema200Rising = false,
            ema200Falling = false,
            rsiCurr = 45.0,
            rsiPrev = 47.0,    // bear +6.5
            stochK = 40.0,
            stochD = 50.0,     // bear +3.0
            macdLine = 0.5,
            macdSig = 0.2,     // bull +6.0
            macdHist = 0.2,
            macdHistPrev = 0.1,// bull +4.0
            atrVal = 2.0,
            adxVal = 25.0,
            plusDi = 15.0,
            minusDi = 25.0,    // bear +11.5
            stDir = -1,
            stLine = 104.0,    // bear +9.0
            vwapVal = 99.0,    // bull +11.5 (rvol 1.2 -> 7 + 4.5)
            rvolVal = 1.2,
            bbWidth = 4.0,
            bbPctB = 0.50,
            swingHigh = 106.0,
            swingLow = 94.0,
            macroHigh = 110.0,
            macroLow = 90.0,
            fibRange = 12.0,
            ict = IctAnalysis(dealingRangePct = 50.0, priceZone = "EQUILIBRIUM")
        )
        val tugSig = QuantitativeSignalScorer.evaluate(tugSnap, "SOL/USDT", MarketMode.FUTURES, 5)
        val gap = abs(tugSig.pillars.bullTotal - tugSig.pillars.bearTotal)
        assertTrue("Expected tug-of-war directional edge < 10.0, got $gap", gap < 10.0)
        assertTrue(
            "Tug-of-war must cap winProbability <= 62%, got ${tugSig.winProbability}",
            tugSig.winProbability <= 62
        )
        assertTrue(
            "Tug-of-war trendStatus must classify as GIẰNG CO, got: ${tugSig.trendStatus}",
            tugSig.trendStatus.contains("GIẰNG CO")
        )
        assertTrue(
            "Tug-of-war reasons must explain gap < 10.0",
            tugSig.reasons.any { it.contains("giằng co") }
        )

        // AutoTraderEngine blocks pillar gap < 8.0 when both bullTotal > 0 and bearTotal > 0
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val tugRec = buildRecommendation(
            symbol = "BTC/USDT",
            confluenceScore = 76,
            winProbability = 78,
            pillars = PillarScores(bullTotal = 54.0, bearTotal = 47.0) // gap = 7.0 < 8.0
        )
        val blockedEval = engine.evaluate(
            scannerResults = listOf(tugRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )
        assertTrue("Pillar gap 7.0 < 8.0 must be blocked by AutoTraderEngine", blockedEval.ordersToOpen.isEmpty())
        assertTrue(
            "Skip reason must cite giằng co (< 8.0), got: ${blockedEval.topCandidates.single().skipReason}",
            blockedEval.topCandidates.single().skipReason.contains("giằng co")
        )

        // Exact boundary gap = 8.0 must pass
        val clearRec = tugRec.copy(pillars = PillarScores(bullTotal = 55.0, bearTotal = 47.0))
        val passEval = engine.evaluate(
            scannerResults = listOf(clearRec),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )
        assertEquals("Pillar gap == 8.0 must pass AutoTraderEngine", 1, passEval.ordersToOpen.size)
    }

    // =========================================================================
    // 5. Anti-Junk Liquidity Filter: CYS/USDT & BTW/USDT Blocked vs BTC/ETH/SOL/BNB
    // =========================================================================

    @Test
    fun antiJunkLiquidityFilter_blocksCysAndBtwMicroCapsWhileApprovingAndOutrankingMajors() {
        val analysisEngine = DefaultAnalysisEngine()
        val autoEngine = AutoTraderEngine(analysisEngine)

        // Verify MarketCapRanker classifies CYS/BTW as Tier 4 non-priority and majors as Tier 1/2
        assertFalse(MarketCapRanker.isPriorityCryptoCoin("CYS/USDT"))
        assertFalse(MarketCapRanker.isPriorityCryptoCoin("BTW/USDT"))
        assertTrue(MarketCapRanker.isPriorityCryptoCoin("BTC/USDT"))
        assertTrue(MarketCapRanker.isPriorityCryptoCoin("ETH/USDT"))
        assertTrue(MarketCapRanker.isPriorityCryptoCoin("SOL/USDT"))
        assertTrue(MarketCapRanker.isPriorityCryptoCoin("BNB/USDT"))
        assertEquals(4, MarketCapRanker.classifyTier("CYS/USDT", 0.0).first)
        assertEquals(4, MarketCapRanker.classifyTier("BTW/USDT", 15_000_000.0).first)
        assertEquals(1, MarketCapRanker.classifyTier("BTC/USDT", 2_000_000_000.0).first)
        assertEquals(2, MarketCapRanker.classifyTier("SOL/USDT", 600_000_000.0).first)

        // Even with artificially high score/winProb, BTC/ETH/SOL/BNB MUST outrank CYS/BTW
        val cysZeroVol = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "CYS/USDT",
                confluenceScore = 82,
                winProbability = 82,
                volumeUsdt = 0.0 // unverified Testnet zero volume
            )
        )
        val btwMidVol = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "BTW/USDT",
                confluenceScore = 82,
                winProbability = 82,
                volumeUsdt = 25_000_000.0 // >= $20M default, but non-priority < $50M gate!
            )
        )
        val btcMajor = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "BTC/USDT",
                confluenceScore = 76,
                winProbability = 78,
                volumeUsdt = 2_500_000_000.0
            )
        )
        val ethMajor = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "ETH/USDT",
                confluenceScore = 75,
                winProbability = 77,
                volumeUsdt = 1_200_000_000.0
            )
        )
        val solMajor = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "SOL/USDT",
                confluenceScore = 74,
                winProbability = 76,
                volumeUsdt = 600_000_000.0
            )
        )
        val bnbMajor = MarketCapRanker.attachRank(
            buildRecommendation(
                symbol = "BNB/USDT",
                confluenceScore = 74,
                winProbability = 76,
                volumeUsdt = 450_000_000.0
            )
        )

        assertTrue(
            "BTC (${btcMajor.autoRankScore}) must outrank CYS (${cysZeroVol.autoRankScore}) and BTW (${btwMidVol.autoRankScore})",
            btcMajor.autoRankScore > cysZeroVol.autoRankScore && btcMajor.autoRankScore > btwMidVol.autoRankScore
        )
        assertTrue(
            "ETH (${ethMajor.autoRankScore}) & BNB (${bnbMajor.autoRankScore}) & SOL (${solMajor.autoRankScore}) must outrank CYS/BTW",
            ethMajor.autoRankScore > btwMidVol.autoRankScore &&
                bnbMajor.autoRankScore > btwMidVol.autoRankScore &&
                solMajor.autoRankScore > btwMidVol.autoRankScore
        )

        val eval = autoEngine.evaluate(
            scannerResults = listOf(cysZeroVol, btwMidVol, btcMajor, ethMajor, solMajor, bnbMajor),
            openPositions = emptyList(),
            config = AutoBotConfig(
                maxPositions = 4,
                minConfluenceScore = 55,
                minWinProbability = 68,
                enforceLiquidityFilter = true,
                allowedSymbols = emptyList()
            ),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )

        val openedSyms = eval.ordersToOpen.map { it.recommendation.symbol }.toSet()
        assertEquals(
            "Only Tier 1/2 majors (BTC, ETH, SOL, BNB) should open; CYS & BTW must be strictly blocked",
            setOf("BTC/USDT", "ETH/USDT", "SOL/USDT", "BNB/USDT"),
            openedSyms
        )
        val cysCand = eval.topCandidates.first { it.symbol == "CYS/USDT" }
        assertFalse("CYS/USDT must be ineligible", cysCand.eligible)
        assertTrue(
            "CYS/USDT skipReason must cite Tier 4 unverified liquidity, got: ${cysCand.skipReason}",
            cysCand.skipReason.contains("Tier 4") && cysCand.skipReason.contains("coin rác")
        )
        val btwCand = eval.topCandidates.first { it.symbol == "BTW/USDT" }
        assertFalse("BTW/USDT must be ineligible", btwCand.eligible)
        assertTrue(
            "BTW/USDT skipReason must cite non-priority < $50M threshold, got: ${btwCand.skipReason}",
            btwCand.skipReason.contains("ngoài nhóm ưu tiên") && btwCand.skipReason.contains("50.0M")
        )
    }

    // =========================================================================
    // 6. Minimum Plan R:R Gate (rrRatio < 1.35 Rejected)
    // =========================================================================

    @Test
    fun minPlanRrGate_rejectsBelow135AndNonFiniteRrWhileApprovingValidRr() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val lowRr = buildRecommendation(
            symbol = "BTC/USDT",
            rrRatio = 1.34
        )
        val nanRr = buildRecommendation(
            symbol = "ETH/USDT",
            rrRatio = Double.NaN
        )
        val validRr = buildRecommendation(
            symbol = "SOL/USDT",
            rrRatio = 1.65
        )

        val eval = engine.evaluate(
            scannerResults = listOf(lowRr, nanRr, validRr),
            openPositions = emptyList(),
            config = AutoBotConfig(maxPositions = 3, minConfluenceScore = 55, minWinProbability = 68),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, p -> defaultLimits(p) },
            nowMs = 1_005_000L,
            autoEnabled = true
        )

        assertEquals(listOf("SOL/USDT"), eval.ordersToOpen.map { it.recommendation.symbol })
        val lowCand = eval.topCandidates.first { it.symbol == "BTC/USDT" }
        assertFalse(lowCand.eligible)
        assertTrue(
            "Expected R:R < 1:1.35 skipReason, got: ${lowCand.skipReason}",
            lowCand.skipReason.contains("1:1.35")
        )
        val nanCand = eval.topCandidates.first { it.symbol == "ETH/USDT" }
        assertFalse(nanCand.eligible)
        assertTrue(
            "Non-finite R:R must also be blocked, got: ${nanCand.skipReason}",
            nanCand.skipReason.contains("1:1.35")
        )
    }

    // =========================================================================
    // 7. TradePlanBuilder: Strict Monotonicity, SL Floors/Caps, Truthful RR & NaN Hardening
    // =========================================================================

    @Test
    fun tradePlanBuilder_strictMonotonicity_slNoiseFloorAndMaxCap_truthfulRr_andExtremeNanHardening() {
        val longSig = ScoredSignal(
            recommendedSide = TradeSide.LONG,
            confluenceScore = 80,
            winProbability = 80,
            signalGrade = "A+",
            trendStatus = "UPTREND",
            marketRegime = "TRENDING",
            isOverextended = false,
            isSpotDowntrend = false,
            distEma21Atr = 0.5
        )
        val shortSig = longSig.copy(recommendedSide = TradeSide.SHORT, trendStatus = "DOWNTREND")

        // A. Crypto SL noise floor (>= 0.25% of entry) when raw ATR is ultra-tiny
        val tinyAtrSnap = buildCleanBullSnapshot(currentPrice = 1000.0, atrVal = 0.05)
        val cryptoPlan = TradePlanBuilder.buildPlan(
            symbol = "BTC/USDT",
            timeframe = "1m",
            snap = tinyAtrSnap,
            signal = longSig,
            balanceUsd = 10_000.0,
            leverage = 5,
            marketMode = MarketMode.FUTURES,
            limits = defaultLimits(1000.0)
        )
        val cryptoSlDist = cryptoPlan.marketEntry - cryptoPlan.stopLoss
        assertTrue(
            "Crypto SL distance ($cryptoSlDist) must respect >= 0.25% noise floor (2.50)",
            cryptoSlDist >= 1000.0 * 0.0025 - 0.02
        )

        // B. SL max width cap (<= min(profile.maxSlAtr, 4.5) * effAtr) when swingLow is abnormally far away
        val farSwingSnap = buildCleanBullSnapshot(currentPrice = 1000.0, atrVal = 10.0)
            .copy(swingLow = 500.0, swingHigh = 1500.0)
        val cappedPlan = TradePlanBuilder.buildPlan(
            symbol = "ETH/USDT",
            timeframe = "4h", // maxSlAtr = 3.30 -> maxSlDist = 33.0
            snap = farSwingSnap,
            signal = longSig,
            balanceUsd = 10_000.0,
            leverage = 5,
            marketMode = MarketMode.FUTURES,
            limits = defaultLimits(1000.0)
        )
        val cappedSlDist = cappedPlan.marketEntry - cappedPlan.stopLoss
        assertTrue(
            "SL distance ($cappedSlDist) must be capped <= 3.30 * ATR + tick",
            cappedSlDist <= 33.5
        )

        // C. Truthful finite rrRatio matches actual |tp2 - entry| / |entry - sl| (even with DOL pull)
        val dolSnap = buildCleanBullSnapshot(currentPrice = 1000.0, atrVal = 10.0).copy(
            ict = IctAnalysis(dolSide = "BSL", dolPrice = 1032.0, eqhPrice = 1032.0)
        )
        val dolPlan = TradePlanBuilder.buildPlan(
            symbol = "ETH/USDT",
            timeframe = "4h",
            snap = dolSnap,
            signal = longSig,
            balanceUsd = 10_000.0,
            leverage = 5,
            marketMode = MarketMode.FUTURES,
            limits = defaultLimits(1000.0)
        )
        val expectedActualRr = abs(dolPlan.tp2Price - dolPlan.marketEntry) / abs(dolPlan.marketEntry - dolPlan.stopLoss)
        assertTrue(dolPlan.rrRatio.isFinite() && dolPlan.rrRatio > 0.0)
        assertEquals(
            "rrRatio must reflect truthful rounded actual (tp2-entry)/(entry-sl)",
            expectedActualRr,
            dolPlan.rrRatio,
            0.02
        )

        // D. Corrupt / NaN / Infinity / Negative / Micro-cap inputs produce ZERO NaN/Infinity & strict monotonicity
        val corruptSnap = IndicatorSnapshot(
            currentPrice = Double.NaN,
            ema21 = Double.POSITIVE_INFINITY,
            ema50 = Double.NEGATIVE_INFINITY,
            ema200 = Double.NaN,
            ema200Rising = true,
            ema200Falling = false,
            rsiCurr = Double.NaN,
            rsiPrev = Double.POSITIVE_INFINITY,
            stochK = Double.NaN,
            stochD = Double.NEGATIVE_INFINITY,
            macdLine = Double.NaN,
            macdSig = Double.NaN,
            macdHist = Double.POSITIVE_INFINITY,
            macdHistPrev = Double.NaN,
            atrVal = Double.NaN,
            adxVal = Double.POSITIVE_INFINITY,
            plusDi = Double.NaN,
            minusDi = Double.NaN,
            stDir = 1,
            stLine = Double.NaN,
            vwapVal = Double.NEGATIVE_INFINITY,
            rvolVal = Double.NaN,
            bbWidth = Double.NaN,
            bbPctB = Double.NaN,
            swingHigh = Double.POSITIVE_INFINITY,
            swingLow = Double.NEGATIVE_INFINITY,
            macroHigh = Double.NaN,
            macroLow = Double.NaN,
            fibRange = Double.NaN,
            ict = IctAnalysis(
                dolPrice = Double.NaN,
                dolSide = "BSL",
                eqhPrice = Double.POSITIVE_INFINITY,
                eqlPrice = Double.NEGATIVE_INFINITY,
                bullObWick = Double.NaN,
                bearObWick = Double.POSITIVE_INFINITY,
                sweepWickPrice = Double.NaN
            )
        )
        val extremeShortSnap = buildCleanBullSnapshot(currentPrice = 0.0000085, atrVal = 0.0000040)

        for ((label, sym, snap, sig) in listOf(
            Quad("corrupt-LONG", "BTC/USDT", corruptSnap, longSig),
            Quad("corrupt-SHORT", "BTC/USDT", corruptSnap, shortSig),
            Quad("micro-LONG", "PEPE/USDT", extremeShortSnap, longSig),
            Quad("micro-SHORT", "PEPE/USDT", extremeShortSnap, shortSig)
        )) {
            val plan = TradePlanBuilder.buildPlan(
                symbol = sym,
                timeframe = "4h",
                snap = snap,
                signal = sig,
                balanceUsd = Double.NaN,
                leverage = 5,
                marketMode = MarketMode.FUTURES,
                limits = MarketLimits(
                    minAmount = Double.NaN,
                    minCost = Double.NaN,
                    contractSize = Double.NaN,
                    valuePerPoint = Double.NaN,
                    marginPerUnit = Double.NaN
                ),
                riskPerTrade = Double.NaN,
                maxExposure = Double.POSITIVE_INFINITY
            )
            // Zero NaN / Infinity outputs
            val numericFields = listOf(
                plan.currentPrice, plan.marketEntry, plan.recommendedEntry, plan.pullbackEntry,
                plan.deepPullbackEntry, plan.stopLoss, plan.slPct,
                plan.tp1Price, plan.tp2Price, plan.tp3Price,
                plan.tp1Pct, plan.tp2Pct, plan.tp3Pct, plan.rrRatio,
                plan.suggestedAmount, plan.marginRequired, plan.maxLossUsd,
                plan.expectedProfitTp1, plan.expectedProfitTp2, plan.expectedProfitTp3,
                plan.ema21, plan.ema50, plan.ema200, plan.atr, plan.adx, plan.rsi,
                plan.stochK, plan.stochD, plan.macdHist, plan.vwap, plan.rvol, plan.bbPctB
            )
            assertTrue("$label must have zero NaN/Infinity fields", numericFields.all { it.isFinite() })
            assertTrue("$label rrRatio must be > 0", plan.rrRatio > 0.0)

            if (sig.recommendedSide == TradeSide.LONG) {
                assertTrue("$label LONG: 0 < sl < entry", plan.stopLoss > 0.0 && plan.stopLoss < plan.marketEntry)
                assertTrue(
                    "$label LONG: entry < tp1 < tp2 < tp3 (${plan.marketEntry}, ${plan.tp1Price}, ${plan.tp2Price}, ${plan.tp3Price})",
                    plan.marketEntry < plan.tp1Price && plan.tp1Price < plan.tp2Price && plan.tp2Price < plan.tp3Price
                )
            } else {
                assertTrue("$label SHORT: entry < sl", plan.marketEntry < plan.stopLoss)
                assertTrue(
                    "$label SHORT: 0 < tp3 < tp2 < tp1 < entry (${plan.tp3Price}, ${plan.tp2Price}, ${plan.tp1Price}, ${plan.marketEntry})",
                    plan.tp3Price > 0.0 && plan.tp3Price < plan.tp2Price &&
                        plan.tp2Price < plan.tp1Price && plan.tp1Price < plan.marketEntry
                )
            }
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    // =========================================================================
    // 8. EntryFreshnessGuard: Rejects Non-Finite/<=0 Live Prices & Inverted TP1/TP2
    // =========================================================================

    @Test
    fun entryFreshnessGuard_rejectsNonFiniteOrNonPositiveLivePriceAndInvertedTp1Tp2() {
        val nowMs = 1_005_000L
        val validLong = buildRecommendation(
            side = TradeSide.LONG,
            currentPrice = 100.0,
            stopLoss = 96.0,
            tp1Price = 104.0,
            tp2Price = 108.0,
            generatedAtMs = 1_000_000L
        )
        val validShort = buildRecommendation(
            side = TradeSide.SHORT,
            currentPrice = 100.0,
            stopLoss = 104.0,
            tp1Price = 96.0,
            tp2Price = 92.0,
            generatedAtMs = 1_000_000L
        )

        // Reject NaN, +Infinity, -Infinity, 0.0, -5.0 in BOTH evaluateCandidateFreshness and validateLiveExecutionPrice
        for (badPrice in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -10.0)) {
            val candRes = EntryFreshnessGuard.evaluateCandidateFreshness(validLong, badPrice, nowMs)
            assertFalse("evaluateCandidateFreshness must reject livePrice=$badPrice", candRes.isFresh)

            val liveRes = EntryFreshnessGuard.validateLiveExecutionPrice(validLong, badPrice, nowMs)
            assertFalse("validateLiveExecutionPrice must reject livePrice=$badPrice", liveRes.isFresh)
        }

        // Reject NaN/Infinity in rec.atr or rec.tp1Price
        assertFalse(
            "NaN atr must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(validLong.copy(atr = Double.NaN), 100.0, nowMs).isFresh
        )
        assertFalse(
            "NaN tp1Price must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(validLong.copy(tp1Price = Double.POSITIVE_INFINITY), 100.0, nowMs).isFresh
        )

        // Reject inverted TP1/TP2 geometry on LONG (tp1 > tp2) and SHORT (tp1 < tp2)
        val invertedLong = validLong.copy(tp1Price = 110.0, tp2Price = 108.0)
        val invLongRes = EntryFreshnessGuard.validateLiveExecutionPrice(invertedLong, 100.0, nowMs)
        assertFalse("LONG with tp1 > tp2 must be rejected", invLongRes.isFresh)
        assertTrue(
            "Inverted LONG TP reason must mention TP1/TP2, got: ${invLongRes.reasonVi}",
            invLongRes.reasonVi.contains("TP1/TP2")
        )
        assertFalse(
            "evaluateCandidateFreshness must also reject inverted LONG TP1/TP2",
            EntryFreshnessGuard.evaluateCandidateFreshness(invertedLong, 100.0, nowMs).isFresh
        )

        val invertedShort = validShort.copy(tp1Price = 90.0, tp2Price = 92.0)
        val invShortRes = EntryFreshnessGuard.validateLiveExecutionPrice(invertedShort, 100.0, nowMs)
        assertFalse("SHORT with tp1 < tp2 must be rejected", invShortRes.isFresh)
        assertTrue(
            "Inverted SHORT TP reason must mention TP1/TP2, got: ${invShortRes.reasonVi}",
            invShortRes.reasonVi.contains("TP1/TP2")
        )
        assertFalse(
            "evaluateCandidateFreshness must also reject inverted SHORT TP1/TP2",
            EntryFreshnessGuard.evaluateCandidateFreshness(invertedShort, 100.0, nowMs).isFresh
        )
    }

    // =========================================================================
    // 9. DefaultAutoBotRepository: Clear Stale Candidates on Enable, Mid-Loop Guards,
    //    Price-Fetch Exception Resilience & CancellationException Propagation
    // =========================================================================

    @Test
    fun defaultAutoBotRepository_clearsStaleTopCandidatesOnlyOnFalseToTrueTransition() = runBlocking {
        val stack = buildRepoStack()
        try {
            val nowMs = System.currentTimeMillis()
            val rec = buildRecommendation(symbol = "BTC/USDT", generatedAtMs = nowMs)

            // Populate topCandidates while AutoBot is OFF
            assertTrue(stack.autoBotRepo.evaluateCycle(listOf(rec)) is AppResult.Success)
            assertFalse(stack.autoBotRepo.status.value.enabled)
            assertEquals(1, stack.autoBotRepo.status.value.topCandidates.size)

            // Transition false -> true MUST clear stale topCandidates immediately
            val enableRes = stack.autoBotRepo.saveConfig(
                AutoBotConfig(maxPositions = 2, minConfluenceScore = 95, minWinProbability = 95),
                enable = true
            )
            assertTrue(enableRes is AppResult.Success)
            assertTrue(stack.autoBotRepo.status.value.enabled)
            assertTrue(
                "Transition false -> true must clear stale topCandidates",
                stack.autoBotRepo.status.value.topCandidates.isEmpty()
            )

            // Populate fresh candidates while ON, then update config while staying true -> true: preserve candidates
            assertTrue(stack.autoBotRepo.evaluateCycle(listOf(rec)) is AppResult.Success)
            assertEquals(1, stack.autoBotRepo.status.value.topCandidates.size)
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 3, minConfluenceScore = 95, minWinProbability = 95),
                    enable = true
                ) is AppResult.Success
            )
            assertEquals(
                "Staying true -> true must preserve current topCandidates",
                1,
                stack.autoBotRepo.status.value.topCandidates.size
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun defaultAutoBotRepository_midLoopMaxPositionsAndDuplicateSymbolGuardsBlockExcessOrders() = runBlocking {
        val stack = buildRepoStack(
            fetchPriceBehavior = { _, _ -> AppResult.Success(100.0) },
            priceMapProvider = { mapOf("BTC/USDT" to 100.0, "ETH/USDT" to 100.0, "SOL/USDT" to 100.0) }
        )
        try {
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            // After order #1 (BTC/USDT) opens, synchronously inject an external SOL/USDT position
            // so livePositions reaches maxPositions=2 before order #2 (ETH/USDT) executes!
            var injected = false
            stack.portfolioRepo.onPositionsCountChanged = { count ->
                if (count == 1 && !injected) {
                    injected = true
                    runBlocking {
                        stack.portfolioRepo.openPosition(
                            side = TradeSide.LONG,
                            amount = 1.0,
                            stopLoss = 96.0,
                            takeProfit = 108.0,
                            priceOverride = 100.0,
                            reason = "External manual order",
                            symbolOverride = "SOL/USDT"
                        )
                    }
                }
            }

            val nowMs = System.currentTimeMillis()
            val btcRec = buildRecommendation(symbol = "BTC/USDT", autoRankScore = 95.0, generatedAtMs = nowMs)
            val ethRec = buildRecommendation(symbol = "ETH/USDT", autoRankScore = 90.0, generatedAtMs = nowMs)

            val res = stack.autoBotRepo.evaluateCycle(listOf(btcRec, ethRec))
            assertTrue(res is AppResult.Success)
            val openSyms = stack.portfolioRepo.positions.value.map { it.symbol }.toSet()
            assertEquals(
                "Mid-loop maxPositions guard must stop ETH/USDT once live positions hit 2/2",
                setOf("BTC/USDT", "SOL/USDT"),
                openSyms
            )
            val ethCand = stack.autoBotRepo.status.value.topCandidates.first { it.symbol == "ETH/USDT" }
            assertFalse("Blocked ETH/USDT candidate must be marked ineligible", ethCand.eligible)
            assertTrue(
                "ETH/USDT skipReason must reflect live 2/2 limit, got: ${ethCand.skipReason}",
                ethCand.skipReason.contains("2/2")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun defaultAutoBotRepository_midLoopDuplicateBaseAssetGuardBlocksSecondOrder() = runBlocking {
        val stack = buildRepoStack(
            fetchPriceBehavior = { _, _ -> AppResult.Success(100.0) },
            priceMapProvider = { mapOf("BTC/USDT" to 100.0, "ETH/USDT" to 100.0) }
        )
        try {
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 3, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            // After order #1 (BTC/USDT) opens, externally open ETH/USDT before order #2 (ETH/USDT) executes
            var injected = false
            stack.portfolioRepo.onPositionsCountChanged = { count ->
                if (count == 1 && !injected) {
                    injected = true
                    runBlocking {
                        stack.portfolioRepo.openPosition(
                            side = TradeSide.LONG,
                            amount = 1.0,
                            stopLoss = 96.0,
                            takeProfit = 108.0,
                            priceOverride = 100.0,
                            reason = "Manual ETH race",
                            symbolOverride = "ETH/USDT"
                        )
                    }
                }
            }

            val nowMs = System.currentTimeMillis()
            val btcRec = buildRecommendation(symbol = "BTC/USDT", autoRankScore = 95.0, generatedAtMs = nowMs)
            val ethRec = buildRecommendation(symbol = "ETH/USDT", autoRankScore = 90.0, generatedAtMs = nowMs)
            val res = stack.autoBotRepo.evaluateCycle(listOf(btcRec, ethRec))
            assertTrue(res is AppResult.Success)
            assertEquals(
                "Mid-loop duplicate guard must prevent opening a second ETH/USDT position",
                2,
                stack.portfolioRepo.positions.value.size
            )
            val ethCand = stack.autoBotRepo.status.value.topCandidates.first { it.symbol == "ETH/USDT" }
            assertFalse(ethCand.eligible)
            assertTrue(
                "Duplicate skipReason must mention Anti-Overlap (ETH), got: ${ethCand.skipReason}",
                ethCand.skipReason.contains("Anti-Overlap") && ethCand.skipReason.contains("ETH")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun defaultAutoBotRepository_catchesRuntimePriceFetchErrorAndRethrowsCancellationException() = runBlocking {
        // 1. Unexpected RuntimeException from fetchCurrentPrice must be caught safely and fall back to cached price
        val runtimeStack = buildRepoStack(
            fetchPriceBehavior = { _, _ -> throw IllegalStateException("Simulated REST crash") },
            priceMapProvider = { mapOf("BTC/USDT" to 100.0) }
        )
        try {
            assertTrue(
                runtimeStack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            val rec = buildRecommendation(symbol = "BTC/USDT", generatedAtMs = System.currentTimeMillis())
            val res = runtimeStack.autoBotRepo.evaluateCycle(listOf(rec))
            assertTrue("RuntimeException in fetchCurrentPrice must not crash evaluateCycle", res is AppResult.Success)
            assertEquals(
                "Fallback to cached price 100.0 must allow valid order to open",
                1,
                runtimeStack.portfolioRepo.positions.value.size
            )
        } finally {
            runtimeStack.close()
        }

        // 2. CancellationException from fetchCurrentPrice MUST be rethrown, never swallowed!
        val cancelStack = buildRepoStack(
            fetchPriceBehavior = { _, _ -> throw CancellationException("Coroutine cancelled mid-fetch") },
            priceMapProvider = { mapOf("BTC/USDT" to 100.0) }
        )
        try {
            assertTrue(
                cancelStack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            val rec = buildRecommendation(symbol = "BTC/USDT", generatedAtMs = System.currentTimeMillis())
            try {
                cancelStack.autoBotRepo.evaluateCycle(listOf(rec))
                fail("Expected CancellationException to propagate out of evaluateCycle")
            } catch (ce: CancellationException) {
                assertTrue(ce.message?.contains("Coroutine cancelled") == true)
            }
            assertTrue(
                "Cancelled cycle must NOT open any position",
                cancelStack.portfolioRepo.positions.value.isEmpty()
            )
        } finally {
            cancelStack.close()
        }
    }

    // =========================================================================
    // 10. WeakHashMap<IndicatorSnapshot, LiveBarDiagnostics> Data-Class Key Check
    // =========================================================================

    @Test
    fun quantitativeSignalScorer_extractSnapshotPreservesFlashWickDiagnosticsForDirectEvaluate() {
        val candles = buildTrendingBullCandles(count = 80, basePrice = 500.0).toMutableList()
        val last = candles.last()
        // Huge flash wick (> 3.5x ATR) on live bar
        candles[candles.lastIndex] = last.copy(high = last.open + 50.0, low = last.open - 50.0)
        val enriched = IndicatorCalculator.enrich(candles)
        val fixedNow = utcMs(2026, 6, 15, 14, 0)

        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, enriched[enriched.size - 2].close, fixedNow)
        val directSig = QuantitativeSignalScorer.evaluate(snap, "BTC/USDT", MarketMode.FUTURES, 5)
        assertTrue(
            "Direct evaluate(snap) must preserve flash-wick warning",
            directSig.reasons.any { it.contains("3.5x ATR") }
        )
        // Note: copying snap with any modified field breaks WeakHashMap value-equality lookup (documented in audit report).
        val copiedSame = snap.copy()
        assertEquals("Data-class copy with identical fields equals original snapshot", snap, copiedSame)
        val copiedSameSig = QuantitativeSignalScorer.evaluate(copiedSame, "BTC/USDT", MarketMode.FUTURES, 5)
        assertTrue(
            "Identical data-class copy matches WeakHashMap entry via equals/hashCode",
            copiedSameSig.reasons.any { it.contains("3.5x ATR") }
        )
    }
}
