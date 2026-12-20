package com.example.mybot

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PlaybookAnalysis
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.EntryFreshnessGuard
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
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
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Comprehensive verification suite for Agent 2's Entry Freshness & Anti-Chase Guard (Gates 1–5),
 * AutoTraderEngine NO-QUEUE invariant, DefaultAutoBotRepository pre-execution live price drift
 * guard & stale-candidate clearing, and AppContainer fresh-scan wiring.
 */
class EntryFreshnessAndNoQueueTest {

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun resolveAppMainDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main"),
            File(cwd, "app/src/main"),
            File(cwd.parentFile ?: cwd, "app/src/main")
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: error("Unable to locate app/src/main from working directory: ${cwd.absolutePath}")
    }

    private fun defaultLimits(symbol: String = "BTC/USDT", refPrice: Double = 100.0): MarketLimits =
        MarketLimits(
            minAmount = 0.001,
            minCost = 5.0,
            contractSize = 1.0,
            valuePerPoint = 1.0,
            marginPerUnit = refPrice,
            isLotUnit = false
        )

    private fun buildFreshRecommendation(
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
        entryType: String = "MARKET",
        pullbackEntry: Double = 100.0,
        confluenceScore: Int = 76,
        winProbability: Int = 78,
        autoRankScore: Double = 88.0,
        generatedAtMs: Long = 1_000_000L
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = MarketMode.FUTURES,
        currentPrice = currentPrice,
        trendStatus = if (side == TradeSide.LONG) "TĂNG MẠNH" else "GIẢM MẠNH",
        marketRegime = "XU HƯỚNG RÕ",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A",
        confluenceScore = confluenceScore,
        winProbability = winProbability,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = entryType,
        recommendedEntry = currentPrice,
        marketEntry = currentPrice,
        pullbackEntry = pullbackEntry,
        deepPullbackEntry = pullbackEntry,
        entryZoneText = "$currentPrice",
        entryGuide = "Test setup",
        stopLoss = stopLoss,
        slPct = abs(currentPrice - stopLoss) / currentPrice * 100.0,
        slReason = "ATR",
        tp1Price = tp1Price,
        tp2Price = tp2Price,
        tp3Price = tp3Price,
        tp1Pct = abs(tp1Price - currentPrice) / currentPrice * 100.0,
        tp2Pct = abs(tp2Price - currentPrice) / currentPrice * 100.0,
        tp3Pct = abs(tp3Price - currentPrice) / currentPrice * 100.0,
        rrRatio = 2.0,
        tpStrategyGuide = "TP",
        suggestedAmount = 1.0,
        marginRequired = 500.0,
        maxLossUsd = 100.0,
        expectedProfitTp1 = 100.0,
        expectedProfitTp2 = 200.0,
        expectedProfitTp3 = 300.0,
        ema21 = ema21,
        rsi = rsi,
        bbPctB = bbPctB,
        atr = atr,
        autoRankScore = autoRankScore,
        volumeUsdt = 250_000_000.0,
        rvol = 1.5,
        generatedAtMs = generatedAtMs
    )

    private fun buildOpenPosition(symbol: String, id: String = "open_$symbol"): PositionItem =
        PositionItem(
            id = id,
            symbol = symbol,
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 1.0,
            entryPrice = 100.0,
            markPrice = 101.0,
            liqPrice = 80.0,
            stopLoss = 96.0,
            initialStopLoss = 96.0,
            tp1Price = 104.0,
            takeProfit = 108.0,
            tp3Price = 112.0,
            marginUsed = 200.0,
            notionalValue = 1_000.0
        )

    private class SequencedPriceMarketRepo(
        private val delegate: MarketRepository,
        private val priceMapSequence: (callIndex: Int) -> Map<String, Double>
    ) : MarketRepository by delegate {
        val getLatestCalls = AtomicInteger(0)
        override fun getLatestPriceMap(): Map<String, Double> =
            priceMapSequence(getLatestCalls.getAndIncrement())
    }

    private class FetchPriceOverrideStrategy(
        private val delegate: ExchangeStrategy,
        private val livePriceOverride: (String) -> Double
    ) : ExchangeStrategy by delegate {
        override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
            AppResult.Success(livePriceOverride(symbol))
    }

    private data class AutoBotTestStack(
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

    private fun buildAutoBotStack(
        priceMapSequence: ((Int) -> Map<String, Double>)? = null,
        fetchCurrentPriceOverride: ((String) -> Double)? = null
    ): AutoBotTestStack {
        val tempDir = Files.createTempDirectory("mybot_freshness_noqueue").toFile()
        val dispatchers = UnconfinedDispatchers()
        val client = OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(Interceptor { chain ->
                throw IOException("Offline test blocks network call: ${chain.request().url}")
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
        val activeBinance: ExchangeStrategy = if (fetchCurrentPriceOverride != null) {
            FetchPriceOverrideStrategy(rawBinance, fetchCurrentPriceOverride)
        } else {
            rawBinance
        }
        val mt5 = Mt5ExchangeStrategy(activeBinance, client, dispatchers, logger, analysisEngine)
        val registry = DefaultExchangeStrategyRegistry(
            listOf(
                activeBinance,
                mt5,
                MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, activeBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.OKX, activeBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BITGET, activeBinance, client, dispatchers, logger, analysisEngine)
            )
        )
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
        val effectiveMarketRepo: MarketRepository = if (priceMapSequence != null) {
            SequencedPriceMarketRepo(baseMarketRepo, priceMapSequence)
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
        return AutoBotTestStack(
            tempDir = tempDir,
            client = client,
            scope = scope,
            marketRepo = baseMarketRepo,
            portfolioRepo = portfolioRepo,
            autoBotRepo = autoBotRepo
        )
    }

    // =========================================================================
    // 1. Timeframe TTL & Min Effective R:R Mapping
    // =========================================================================

    @Test
    fun maxSignalAgeMsAndMinEffectiveRr_acrossAllTimeframes() {
        for (tf in listOf("1m", "3m", "5m", " 5M ")) {
            assertEquals("Scalp TTL must be 45s for $tf", 45_000L, EntryFreshnessGuard.maxSignalAgeMs(tf))
            assertEquals("Scalp min RR must be 1.35 for $tf", 1.35, EntryFreshnessGuard.minEffectiveRr(tf), 1e-9)
        }
        for (tf in listOf("15m", "30m", "15M")) {
            assertEquals("Intraday TTL must be 90s for $tf", 90_000L, EntryFreshnessGuard.maxSignalAgeMs(tf))
            assertEquals("Intraday min RR must be 1.45 for $tf", 1.45, EntryFreshnessGuard.minEffectiveRr(tf), 1e-9)
        }
        for (tf in listOf("1h", "4h", "1d", "1W")) {
            assertEquals("Swing TTL must be 120s for $tf", 120_000L, EntryFreshnessGuard.maxSignalAgeMs(tf))
            assertEquals("Swing min RR must be 1.45 for $tf", 1.45, EntryFreshnessGuard.minEffectiveRr(tf), 1e-9)
        }
    }

    // =========================================================================
    // 2. Gate 1 — Signal Age TTL
    // =========================================================================

    @Test
    fun gate1_signalAgeTtl_rejectsStaleAndAcceptsFreshAcrossTimeframes() {
        val genMs = 1_000_000L

        val scalpRec = buildFreshRecommendation(timeframe = "5m", generatedAtMs = genMs)
        assertTrue(
            "Exact 45s boundary on 5m must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(scalpRec, 100.0, nowMs = genMs + 45_000L).isFresh
        )
        val staleScalp = EntryFreshnessGuard.evaluateCandidateFreshness(scalpRec, 100.0, nowMs = genMs + 45_001L)
        assertFalse("45.001s on 5m must be rejected", staleScalp.isFresh)
        assertTrue(staleScalp.reasonVi.contains("quá hạn"))

        val intradayRec = buildFreshRecommendation(timeframe = "15m", generatedAtMs = genMs)
        assertTrue(
            "Exact 90s boundary on 15m must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(intradayRec, 100.0, nowMs = genMs + 90_000L).isFresh
        )
        assertFalse(
            "90.001s on 15m must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(intradayRec, 100.0, nowMs = genMs + 90_001L).isFresh
        )

        val swingRec = buildFreshRecommendation(timeframe = "4h", generatedAtMs = genMs)
        assertTrue(
            "Exact 120s boundary on 4h must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(swingRec, 100.0, nowMs = genMs + 120_000L).isFresh
        )
        assertFalse(
            "120.001s on 4h must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(swingRec, 100.0, nowMs = genMs + 120_001L).isFresh
        )
        assertFalse(
            "validateLiveExecutionPrice must also reject expired signal",
            EntryFreshnessGuard.validateLiveExecutionPrice(swingRec, 100.0, nowMs = genMs + 125_000L).isFresh
        )
    }

    // =========================================================================
    // 3. Gate 2 — Directional EMA21 Chase Guard (LONG & SHORT)
    // =========================================================================

    @Test
    fun gate2_directionalEma21Chase_blocksOverstretchedLongAndShortAllowsHealthy() {
        val nowMs = 1_005_000L

        // LONG: ema21 = 100, atr = 2 -> limit = 1.55 * 2 = 3.10 (price > 103.10 rejected)
        val stretchedLong = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 103.2,
            stopLoss = 99.0,
            tp1Price = 108.0,
            tp2Price = 112.0,
            ema21 = 100.0,
            atr = 2.0,
            generatedAtMs = 1_000_000L
        )
        val longReject = EntryFreshnessGuard.evaluateCandidateFreshness(stretchedLong, 103.2, nowMs)
        assertFalse("LONG stretched +1.60x ATR from EMA21 must be rejected", longReject.isFresh)
        assertTrue(longReject.reasonVi.contains("EMA21"))
        assertEquals(1.60, longReject.driftAtr, 1e-6)

        val healthyLong = stretchedLong.copy(currentPrice = 103.0)
        assertTrue(
            "LONG at +1.50x ATR from EMA21 must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(healthyLong, 103.0, nowMs).isFresh
        )

        // SHORT: ema21 = 100, atr = 2 -> limit = 1.55 * 2 = 3.10 (price < 96.90 rejected)
        val stretchedShort = buildFreshRecommendation(
            side = TradeSide.SHORT,
            currentPrice = 96.8,
            stopLoss = 101.0,
            tp1Price = 92.0,
            tp2Price = 88.0,
            ema21 = 100.0,
            atr = 2.0,
            generatedAtMs = 1_000_000L
        )
        val shortReject = EntryFreshnessGuard.evaluateCandidateFreshness(stretchedShort, 96.8, nowMs)
        assertFalse("SHORT stretched -1.60x ATR from EMA21 must be rejected", shortReject.isFresh)
        assertTrue(shortReject.reasonVi.contains("EMA21"))
        assertEquals(1.60, shortReject.driftAtr, 1e-6)

        val healthyShort = stretchedShort.copy(currentPrice = 97.0)
        assertTrue(
            "SHORT at -1.50x ATR from EMA21 must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(healthyShort, 97.0, nowMs).isFresh
        )
    }

    // =========================================================================
    // 4. Gate 3 — Bull/Bear Symmetric Momentum Exhaustion (RSI / BB%B)
    // =========================================================================

    @Test
    fun gate3_momentumExhaustion_symmetricBullBearRejectionAndHealthyPass() {
        val nowMs = 1_005_000L

        // LONG exhaustion triggers
        assertFalse(
            "LONG RSI >= 72 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.LONG, rsi = 72.0, bbPctB = 0.50),
                100.0,
                nowMs
            ).isFresh
        )
        assertFalse(
            "LONG BB%B >= 0.96 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.LONG, rsi = 58.0, bbPctB = 0.96),
                100.0,
                nowMs
            ).isFresh
        )
        assertFalse(
            "LONG RSI >= 70 && BB%B >= 0.80 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.LONG, rsi = 70.0, bbPctB = 0.80),
                100.0,
                nowMs
            ).isFresh
        )
        assertTrue(
            "LONG healthy RSI=60 BB%B=0.60 must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.LONG, rsi = 60.0, bbPctB = 0.60),
                100.0,
                nowMs
            ).isFresh
        )
        assertTrue(
            "LONG RSI=70 with BB%B=0.79 (just below combo threshold) must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.LONG, rsi = 70.0, bbPctB = 0.79),
                100.0,
                nowMs
            ).isFresh
        )

        // Exact SHORT mirror exhaustion triggers
        assertFalse(
            "SHORT RSI <= 28 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.SHORT, rsi = 28.0, bbPctB = 0.50),
                100.0,
                nowMs
            ).isFresh
        )
        assertFalse(
            "SHORT BB%B <= 0.04 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.SHORT, rsi = 42.0, bbPctB = 0.04),
                100.0,
                nowMs
            ).isFresh
        )
        assertFalse(
            "SHORT RSI <= 30 && BB%B <= 0.20 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.SHORT, rsi = 30.0, bbPctB = 0.20),
                100.0,
                nowMs
            ).isFresh
        )
        assertTrue(
            "SHORT healthy RSI=40 BB%B=0.40 must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.SHORT, rsi = 40.0, bbPctB = 0.40),
                100.0,
                nowMs
            ).isFresh
        )
        assertTrue(
            "SHORT RSI=30 with BB%B=0.21 (just above combo threshold) must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(
                buildFreshRecommendation(side = TradeSide.SHORT, rsi = 30.0, bbPctB = 0.21),
                100.0,
                nowMs
            ).isFresh
        )
    }

    // =========================================================================
    // 5. Gate 4 — Missed Pullback Zone (LONG & SHORT)
    // =========================================================================

    @Test
    fun gate4_missedPullbackZone_enforces135AtrHybridAnd085AtrStrictPullbackAndBlocksStandAside() {
        val nowMs = 1_005_000L

        // Hybrid CHỜ NHỊP HỒI (recommendedEntry == marketEntry): threshold = 1.35 * ATR (2.0 -> 2.70)
        val missedLong = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 102.8,
            stopLoss = 98.0,
            tp1Price = 108.0,
            tp2Price = 112.0,
            ema21 = 102.0,
            atr = 2.0,
            entryType = "CHỜ NHỊP HỒI (EMA21)",
            pullbackEntry = 100.0
        )
        val longRes = EntryFreshnessGuard.evaluateCandidateFreshness(missedLong, 102.8, nowMs)
        assertFalse("LONG price +1.40x ATR above pullbackEntry must be rejected", longRes.isFresh)
        assertTrue(longRes.reasonVi.contains("vùng hồi"))

        val nearLong = missedLong.copy(currentPrice = 102.6)
        assertTrue(
            "LONG price +1.30x ATR above pullbackEntry must pass hybrid threshold",
            EntryFreshnessGuard.evaluateCandidateFreshness(nearLong, 102.6, nowMs).isFresh
        )

        // Strict pullback-only (CHIA VỐN GOM DCA or recommendedEntry == pullbackEntry): threshold = 0.85 * ATR (1.70)
        val missedDca = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 101.8, // +0.90x ATR
            stopLoss = 97.0,
            tp1Price = 108.0,
            tp2Price = 112.0,
            ema21 = 101.5,
            atr = 2.0,
            entryType = "CHIA VỐN GOM DCA KHI ĐIỀU CHỈNH (SPOT LIMIT)",
            pullbackEntry = 100.0
        )
        assertFalse(
            "CHIA VỐN GOM DCA missed by +0.90x ATR must be rejected (> 0.85x ATR)",
            EntryFreshnessGuard.evaluateCandidateFreshness(missedDca, 101.8, nowMs).isFresh
        )
        val nearDca = missedDca.copy(currentPrice = 101.6) // +0.80x ATR
        assertTrue(
            "CHIA VỐN GOM DCA within +0.80x ATR must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(nearDca, 101.6, nowMs).isFresh
        )

        val strictLimitPullback = missedLong.copy(
            currentPrice = 101.8,
            recommendedEntry = 100.0, // explicitly requires pullbackEntry
            ema21 = 101.5
        )
        assertFalse(
            "Strict pullback-only plan (recommendedEntry==pullbackEntry) missed by +0.90x ATR must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(strictLimitPullback, 101.8, nowMs).isFresh
        )

        // SHORT mirror: pullbackEntry=100.0, ema21=98.0, atr=2.0 -> 1.35 * 2.0 = 2.70
        val missedShort = buildFreshRecommendation(
            side = TradeSide.SHORT,
            currentPrice = 97.2,
            stopLoss = 102.0,
            tp1Price = 92.0,
            tp2Price = 88.0,
            ema21 = 98.0,
            atr = 2.0,
            entryType = "CHỜ NHỊP HỒI (FVG)",
            pullbackEntry = 100.0
        )
        val shortRes = EntryFreshnessGuard.evaluateCandidateFreshness(missedShort, 97.2, nowMs)
        assertFalse("SHORT price -1.40x ATR below pullbackEntry must be rejected", shortRes.isFresh)
        assertTrue(shortRes.reasonVi.contains("vùng hồi"))

        val nearShort = missedShort.copy(currentPrice = 97.4)
        assertTrue(
            "SHORT price -1.30x ATR below pullbackEntry must pass hybrid threshold",
            EntryFreshnessGuard.evaluateCandidateFreshness(nearShort, 97.4, nowMs).isFresh
        )

        // H-2: Explicit ĐỨNG NGOÀI verdict must always be blocked
        val standAside = buildFreshRecommendation(entryType = "ĐỨNG NGOÀI GIỮ USDT / CHỜ ĐÁY DÀI HẠN")
        val standAsideRes = EntryFreshnessGuard.evaluateCandidateFreshness(standAside, 100.0, nowMs)
        assertFalse("ĐỨNG NGOÀI entryType must be rejected", standAsideRes.isFresh)
        assertTrue(standAsideRes.reasonVi.contains("đứng ngoài", ignoreCase = true))
    }

    @Test
    fun h2AndM2_zeroSlTp_shortRsiZero_tp1Crossed_ema21PctFallback_andMidRangeChopGuard() {
        val nowMs = 1_005_000L

        // M-2: evaluateCandidateFreshness with livePrice=null and stopLoss=0 or tp2Price=0 MUST fail
        val zeroSlRec = buildFreshRecommendation(stopLoss = 0.0)
        assertFalse(
            "Zero SL with livePrice=null must return isFresh=false",
            EntryFreshnessGuard.evaluateCandidateFreshness(zeroSlRec, null, nowMs).isFresh
        )
        val zeroTpRec = buildFreshRecommendation(tp2Price = 0.0)
        assertFalse(
            "Zero TP2 with livePrice=null must return isFresh=false",
            EntryFreshnessGuard.evaluateCandidateFreshness(zeroTpRec, null, nowMs).isFresh
        )

        // M-2: SHORT with extreme capitulation rsi=0.0 MUST be rejected (not skipped)
        val shortRsiZero = buildFreshRecommendation(side = TradeSide.SHORT, rsi = 0.0, bbPctB = 0.45)
        assertFalse(
            "SHORT with RSI == 0.0 must be rejected as oversold exhaustion",
            EntryFreshnessGuard.evaluateCandidateFreshness(shortRsiZero, 100.0, nowMs).isFresh
        )

        // M-2: Price already at/past TP1 must be rejected immediately even when scanPrice >= tp1Price
        val longPastTp1 = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 104.5,
            stopLoss = 96.0,
            tp1Price = 104.0,
            tp2Price = 120.0,
            ema21 = 104.0,
            atr = 5.0
        )
        val pastTp1Res = EntryFreshnessGuard.validateLiveExecutionPrice(longPastTp1, 104.5, nowMs)
        assertFalse("LONG livePrice >= tp1Price must be rejected", pastTp1Res.isFresh)
        assertTrue(pastTp1Res.reasonVi.contains("TP1"))

        val shortPastTp1 = buildFreshRecommendation(
            side = TradeSide.SHORT,
            currentPrice = 95.5,
            stopLoss = 104.0,
            tp1Price = 96.0,
            tp2Price = 80.0,
            ema21 = 96.0,
            atr = 5.0
        )
        assertFalse(
            "SHORT livePrice <= tp1Price must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortPastTp1, 95.5, nowMs).isFresh
        )

        // M-2: EMA21 percentage stretch fallback (2.5%) when ATR == 0.0
        val noAtrStretched = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 102.6, // +2.6% above EMA21=100.0
            stopLoss = 98.0,
            tp1Price = 108.0,
            tp2Price = 112.0,
            ema21 = 100.0,
            atr = 0.0
        )
        assertFalse(
            "ATR=0 with +2.6% stretch above EMA21 must be rejected",
            EntryFreshnessGuard.evaluateCandidateFreshness(noAtrStretched, 102.6, nowMs).isFresh
        )
        val noAtrHealthy = noAtrStretched.copy(currentPrice = 102.4)
        assertTrue(
            "ATR=0 with +2.4% stretch above EMA21 must pass",
            EntryFreshnessGuard.evaluateCandidateFreshness(noAtrHealthy, 102.4, nowMs).isFresh
        )

        // H-2: AutoTraderEngine rejects playbook.isMidRangeChop when enforcePlaybookGuards=true
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val chopRec = buildFreshRecommendation(symbol = "ADA/USDT", generatedAtMs = 1_000_000L)
            .copy(playbook = PlaybookAnalysis(isMidRangeChop = true))
        val chopBlocked = engine.evaluate(
            scannerResults = listOf(chopRec),
            openPositions = emptyList(),
            config = AutoBotConfig(enforcePlaybookGuards = true),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = nowMs,
            autoEnabled = true
        )
        assertTrue("isMidRangeChop=true must block AutoBot when enforcePlaybookGuards=true", chopBlocked.ordersToOpen.isEmpty())
        assertTrue(chopBlocked.topCandidates.single().skipReason.contains("Mid-Range Chop"))

        val chopAllowedWhenOff = engine.evaluate(
            scannerResults = listOf(chopRec),
            openPositions = emptyList(),
            config = AutoBotConfig(enforcePlaybookGuards = false),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = nowMs,
            autoEnabled = true
        )
        assertEquals(1, chopAllowedWhenOff.ordersToOpen.size)

        // H-2: When openPositions.size (3) > maxPositions (2), skipReason prints actual 3/2 (not 2/2)
        val overCap = engine.evaluate(
            scannerResults = listOf(buildFreshRecommendation(symbol = "SUI/USDT", generatedAtMs = 1_000_000L)),
            openPositions = listOf(
                buildOpenPosition("BTC/USDT"),
                buildOpenPosition("ETH/USDT"),
                buildOpenPosition("SOL/USDT")
            ),
            config = AutoBotConfig(maxPositions = 2),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 9_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = nowMs,
            autoEnabled = true
        )
        assertTrue(
            "Expected actual count 3/2 in skipReason, got: ${overCap.topCandidates.single().skipReason}",
            overCap.topCandidates.single().skipReason.contains("3/2")
        )
    }

    // =========================================================================
    // 6. Gate 5 — validateLiveExecutionPrice (Drift, TP1 Progress, SL/TP, RR, Pullback)
    // =========================================================================

    @Test
    fun gate5_adverseChaseDrift_atrAndPercentageFallbackForLongAndShort() {
        val nowMs = 1_005_000L

        // With ATR = 2.0 -> maxDrift = 0.40 * 2.0 = 0.80
        val longAtr = buildFreshRecommendation(side = TradeSide.LONG, currentPrice = 100.0, atr = 2.0)
        assertFalse(
            "LONG adverse drift > 0.40 ATR must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(longAtr, 100.85, nowMs).isFresh
        )
        assertTrue(
            "LONG adverse drift <= 0.40 ATR must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(longAtr, 100.75, nowMs).isFresh
        )

        val shortAtr = buildFreshRecommendation(side = TradeSide.SHORT, currentPrice = 100.0, atr = 2.0)
        assertFalse(
            "SHORT adverse drift > 0.40 ATR must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortAtr, 99.15, nowMs).isFresh
        )
        assertTrue(
            "SHORT adverse drift <= 0.40 ATR must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortAtr, 99.25, nowMs).isFresh
        )

        // With ATR = 0.0 -> maxDrift = 0.45% of 100.0 = 0.45
        val longNoAtr = buildFreshRecommendation(side = TradeSide.LONG, currentPrice = 100.0, atr = 0.0)
        assertFalse(
            "LONG adverse drift > 0.45% with ATR=0 must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(longNoAtr, 100.50, nowMs).isFresh
        )
        assertTrue(
            "LONG adverse drift <= 0.45% with ATR=0 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(longNoAtr, 100.40, nowMs).isFresh
        )

        val shortNoAtr = buildFreshRecommendation(side = TradeSide.SHORT, currentPrice = 100.0, atr = 0.0)
        assertFalse(
            "SHORT adverse drift > 0.45% with ATR=0 must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortNoAtr, 99.50, nowMs).isFresh
        )
        assertTrue(
            "SHORT adverse drift <= 0.45% with ATR=0 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortNoAtr, 99.60, nowMs).isFresh
        )
    }

    @Test
    fun gate5_progressToTp1_slCrossed_tp2Hit_minEffectiveRr_andFavorablePullback() {
        val nowMs = 1_005_000L

        // 1. Progress >= 45% toward TP1 (use large ATR=5.0 so 0.40*ATR=2.0 doesn't reject before 45% TP1)
        val longTp1Rec = buildFreshRecommendation(
            side = TradeSide.LONG,
            currentPrice = 100.0,
            stopLoss = 94.0,
            tp1Price = 102.0, // span = 2.0 -> 45% = 0.90 -> livePrice >= 100.90 rejected
            tp2Price = 112.0,
            atr = 5.0
        )
        val longTp1Fail = EntryFreshnessGuard.validateLiveExecutionPrice(longTp1Rec, 100.90, nowMs)
        assertFalse("LONG >= 45% progress to TP1 must be rejected", longTp1Fail.isFresh)
        assertTrue(longTp1Fail.reasonVi.contains("45%"))
        assertTrue(
            "LONG 40% progress to TP1 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(longTp1Rec, 100.80, nowMs).isFresh
        )

        val shortTp1Rec = buildFreshRecommendation(
            side = TradeSide.SHORT,
            currentPrice = 100.0,
            stopLoss = 106.0,
            tp1Price = 98.0, // span = 2.0 -> 45% = 0.90 -> livePrice <= 99.10 rejected
            tp2Price = 88.0,
            atr = 5.0
        )
        val shortTp1Fail = EntryFreshnessGuard.validateLiveExecutionPrice(shortTp1Rec, 99.10, nowMs)
        assertFalse("SHORT >= 45% progress to TP1 must be rejected", shortTp1Fail.isFresh)
        assertTrue(shortTp1Fail.reasonVi.contains("45%"))
        assertTrue(
            "SHORT 40% progress to TP1 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(shortTp1Rec, 99.20, nowMs).isFresh
        )

        // 2. Price crossed SL or already hit TP2
        val baseLong = buildFreshRecommendation(side = TradeSide.LONG, currentPrice = 100.0, stopLoss = 96.0, tp2Price = 108.0)
        assertFalse("LONG crossing SL must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseLong, 96.0, nowMs).isFresh)
        assertFalse("LONG below SL must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseLong, 95.0, nowMs).isFresh)
        assertFalse("LONG hitting TP2 must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseLong, 108.0, nowMs).isFresh)

        val baseShort = buildFreshRecommendation(side = TradeSide.SHORT, currentPrice = 100.0, stopLoss = 104.0, tp2Price = 92.0)
        assertFalse("SHORT crossing SL must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseShort, 104.0, nowMs).isFresh)
        assertFalse("SHORT above SL must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseShort, 105.0, nowMs).isFresh)
        assertFalse("SHORT hitting TP2 must fail", EntryFreshnessGuard.validateLiveExecutionPrice(baseShort, 92.0, nowMs).isFresh)

        // 3. Live effective R:R below minEffectiveRr (1.35 scalp vs 1.45 standard)
        val scalpLowRr = buildFreshRecommendation(
            timeframe = "5m",
            side = TradeSide.LONG,
            currentPrice = 100.0,
            stopLoss = 98.0,
            tp1Price = 102.0,
            tp2Price = 102.6 // RR = 2.6 / 2.0 = 1.30 < 1.35
        )
        val scalpLowRes = EntryFreshnessGuard.validateLiveExecutionPrice(scalpLowRr, 100.0, nowMs)
        assertFalse("5m scalp with RR=1.30 < 1.35 must be rejected", scalpLowRes.isFresh)
        assertEquals(1.30, scalpLowRes.effectiveRr, 1e-6)

        val scalpOkRr = scalpLowRr.copy(tp2Price = 102.8) // RR = 1.40 >= 1.35
        assertTrue(
            "5m scalp with RR=1.40 >= 1.35 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(scalpOkRr, 100.0, nowMs).isFresh
        )

        val standardLowRr = scalpOkRr.copy(timeframe = "4h") // RR = 1.40 < 1.45
        assertFalse(
            "4h standard with RR=1.40 < 1.45 must be rejected",
            EntryFreshnessGuard.validateLiveExecutionPrice(standardLowRr, 100.0, nowMs).isFresh
        )
        val standardOkRr = standardLowRr.copy(tp2Price = 103.0) // RR = 1.50 >= 1.45
        assertTrue(
            "4h standard with RR=1.50 >= 1.45 must pass",
            EntryFreshnessGuard.validateLiveExecutionPrice(standardOkRr, 100.0, nowMs).isFresh
        )

        // 4. Favorable slight pullback (better entry than scan price!) MUST PASS
        val favorableLong = EntryFreshnessGuard.validateLiveExecutionPrice(baseLong, 99.5, nowMs)
        assertTrue("Favorable LONG pullback must pass", favorableLong.isFresh)
        assertTrue("Favorable LONG pullback improves effective R:R above 2.0", favorableLong.effectiveRr > 2.0)

        val favorableShort = EntryFreshnessGuard.validateLiveExecutionPrice(baseShort, 100.5, nowMs)
        assertTrue("Favorable SHORT pullback must pass", favorableShort.isFresh)
        assertTrue("Favorable SHORT pullback improves effective R:R above 2.0", favorableShort.effectiveRr > 2.0)
    }

    // =========================================================================
    // 7. AutoTraderEngine NO-QUEUE Invariant & Stale Slot Re-entry Rejection
    // =========================================================================

    @Test
    fun autoTraderEngine_noQueueWhenMaxPositionsFull_andRefusesStaleCandidateAfterSlotFrees() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val config = AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68)
        val genMs = 1_000_000L

        val highScoreCandidate = buildFreshRecommendation(
            symbol = "SOL/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            currentPrice = 100.0,
            stopLoss = 96.0,
            tp1Price = 104.0,
            tp2Price = 108.0,
            confluenceScore = 85,
            winProbability = 84,
            generatedAtMs = genMs
        )

        // Slots full (2/2) -> MUST NOT open, MUST NOT mark eligible, MUST NOT say "Đạt chuẩn vào lệnh"
        val fullRes = engine.evaluate(
            scannerResults = listOf(highScoreCandidate),
            openPositions = listOf(buildOpenPosition("BTC/USDT"), buildOpenPosition("ETH/USDT")),
            config = config,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 9_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = genMs + 5_000L,
            autoEnabled = true
        )
        assertTrue("ordersToOpen must be empty when slots full", fullRes.ordersToOpen.isEmpty())
        assertEquals(1, fullRes.topCandidates.size)
        val candWhenFull = fullRes.topCandidates.first()
        assertFalse("Candidate must NOT be eligible when slots full", candWhenFull.eligible)
        assertNotEquals("Đạt chuẩn vào lệnh", candWhenFull.skipReason)
        assertTrue(
            "Skip reason must explicitly indicate no queuing, got: ${candWhenFull.skipReason}",
            candWhenFull.skipReason.contains("Không xếp hàng chờ")
        )
        assertTrue(
            "lastDecision must indicate no queuing, got: ${fullRes.lastDecision}",
            fullRes.lastDecision.contains("Không xếp hàng chờ")
        )

        // Slot frees up later, but candidate aged past 120s TTL -> MUST REFUSE
        val staleAfterFree = engine.evaluate(
            scannerResults = listOf(highScoreCandidate),
            openPositions = emptyList(),
            config = config,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = genMs + 130_000L,
            autoEnabled = true
        )
        assertTrue("Stale old candidate must be refused when slot frees up", staleAfterFree.ordersToOpen.isEmpty())
        assertFalse(staleAfterFree.topCandidates.first().eligible)
        assertTrue(staleAfterFree.topCandidates.first().skipReason.contains("quá hạn"))

        // Slot frees up within TTL, but live price already chased +1.2 ATR -> MUST REFUSE
        val driftedAfterFree = engine.evaluate(
            scannerResults = listOf(highScoreCandidate),
            openPositions = emptyList(),
            config = config,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { s, p -> defaultLimits(s, p) },
            nowMs = genMs + 10_000L,
            autoEnabled = true,
            livePricesBySymbol = mapOf("SOL/USDT" to 102.4)
        )
        assertTrue("Drifted candidate must be refused when slot frees up", driftedAfterFree.ordersToOpen.isEmpty())
        assertFalse(driftedAfterFree.topCandidates.first().eligible)
    }

    // =========================================================================
    // 8. DefaultAutoBotRepository: recordSymbolClosed & Pre-Execution Drift Guard
    // =========================================================================

    @Test
    fun autoBotRepository_recordSymbolClosed_clearsStaleTopCandidates() = runBlocking {
        val stack = buildAutoBotStack()
        try {
            val nowMs = System.currentTimeMillis()
            val rec = buildFreshRecommendation(
                symbol = "SOL/USDT",
                generatedAtMs = nowMs
            )
            // Run an evaluation while AutoBot is OFF so topCandidates is populated without opening
            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(rec))
            assertTrue(evalRes is AppResult.Success)
            assertTrue(
                "Expected topCandidates populated before close",
                stack.autoBotRepo.status.value.topCandidates.isNotEmpty()
            )

            // Closing a symbol while AutoBot is OFF must clear topCandidates AND preserve the OFF lastDecision
            val decisionWhileOff = stack.autoBotRepo.status.value.lastDecision
            stack.autoBotRepo.recordSymbolClosed("SOL/USDT")
            assertTrue(
                "recordSymbolClosed must clear stale topCandidates to empty",
                stack.autoBotRepo.status.value.topCandidates.isEmpty()
            )
            assertEquals(
                "recordSymbolClosed must preserve OFF lastDecision when AutoBot is OFF",
                decisionWhileOff,
                stack.autoBotRepo.status.value.lastDecision
            )

            // When AutoBot is ON, recordSymbolClosed clears topCandidates AND updates lastDecision with normalized symbol
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 95, minWinProbability = 95),
                    enable = true
                ) is AppResult.Success
            )
            assertTrue(stack.autoBotRepo.evaluateCycle(listOf(rec)) is AppResult.Success)
            assertTrue(stack.autoBotRepo.status.value.topCandidates.isNotEmpty())
            stack.autoBotRepo.recordSymbolClosed("solusdt")
            assertTrue(stack.autoBotRepo.status.value.topCandidates.isEmpty())
            assertTrue(
                "When AutoBot is ON, lastDecision must mention normalized SOL/USDT, got: ${stack.autoBotRepo.status.value.lastDecision}",
                stack.autoBotRepo.status.value.lastDecision.contains("SOL/USDT")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun c4_preExecutionLivePriceFetch_abortsEvenWhenLatestPricesCacheStillHoldsStaleScanPrice() = runBlocking {
        // C-4 regression: latestPrices still has stale scan-time 100.0, while live REST fetchCurrentPrice returns drifted 102.0!
        val stack = buildAutoBotStack(
            priceMapSequence = { mapOf("AVAX/USDT" to 100.0) },
            fetchCurrentPriceOverride = { 102.0 }
        )
        try {
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            val freshRec = buildFreshRecommendation(
                symbol = "AVAX/USDT",
                currentPrice = 100.0,
                stopLoss = 96.0,
                tp1Price = 104.0,
                tp2Price = 108.0,
                atr = 2.0,
                generatedAtMs = System.currentTimeMillis()
            )
            val res = stack.autoBotRepo.evaluateCycle(listOf(freshRec))
            assertTrue(res is AppResult.Success)
            assertTrue(
                "Pre-exec live REST quote (102.0) must override stale cached 100.0 and ABORT order!",
                stack.portfolioRepo.positions.value.isEmpty()
            )
            val cand = stack.autoBotRepo.status.value.topCandidates.single()
            assertFalse(cand.eligible)
            assertTrue("Expected ⏱️ skipReason, got: ${cand.skipReason}", cand.skipReason.startsWith("⏱️"))
        } finally {
            stack.close()
        }
    }

    @Test
    fun h5_midLoopDisableDuringEvaluateCycle_abortsSecondOrderAndKeepsAutoBotOff() = runBlocking {
        val stack = buildAutoBotStack(
            priceMapSequence = { mapOf("BTC/USDT" to 100.0, "ETH/USDT" to 100.0) },
            fetchCurrentPriceOverride = { 100.0 }
        )
        try {
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            // Disable AutoBot right when order #1 finishes opening (inside onPositionsCountChanged)
            stack.portfolioRepo.onPositionsCountChanged = { count ->
                if (count >= 1) {
                    stack.autoBotRepo.forceDisable("Người dùng tắt AutoBot giữa vòng lặp")
                }
            }

            val nowMs = System.currentTimeMillis()
            val btcRec = buildFreshRecommendation(symbol = "BTC/USDT", autoRankScore = 92.0, generatedAtMs = nowMs)
            val ethRec = buildFreshRecommendation(symbol = "ETH/USDT", autoRankScore = 90.0, generatedAtMs = nowMs)
            val res = stack.autoBotRepo.evaluateCycle(listOf(btcRec, ethRec))
            assertTrue(res is AppResult.Success)
            assertEquals("Mid-loop disable must abort order #2 cleanly", 1, stack.portfolioRepo.positions.value.size)
            assertFalse("AutoBot must stay OFF after mid-loop disable", stack.autoBotRepo.status.value.enabled)
        } finally {
            stack.close()
        }
    }

    @Test
    fun c5_scanMarketWalletOnly_doesNotTriggerOnScanCompletedWhileFullScanDoes() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_c5_wallet_scan").toFile()
        val dispatchers = UnconfinedDispatchers()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("offline") })
            .build()
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()

        val candles = (0 until 60).map { i ->
            val o = 100.0 + i * 0.5
            Candle(1_700_000_000_000L + i * 3_600_000L, o, o + 1.0, o - 0.5, o + 0.4, 1_000.0)
        }
        val rawBinance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val mockBinance = object : ExchangeStrategy by rawBinance {
            override suspend fun fetchCandles(
                symbol: String,
                timeframe: String,
                limit: Int,
                marketMode: MarketMode
            ): AppResult<List<Candle>> = AppResult.Success(candles)

            override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
                AppResult.Success(
                    listOf(
                        MarketPairTicker("BTC/USDT", 130.0, 2.0, 132.0, 128.0, 2_000_000_000.0),
                        MarketPairTicker("ETH/USDT", 130.0, 2.0, 132.0, 128.0, 1_500_000_000.0)
                    )
                )
        }
        val registry = DefaultExchangeStrategyRegistry(
            listOf(
                mockBinance,
                Mt5ExchangeStrategy(mockBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, mockBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.OKX, mockBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BITGET, mockBinance, client, dispatchers, logger, analysisEngine)
            )
        )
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
        try {
            marketRepo.heldAssetsProvider = {
                listOf(WalletAsset("BTC", 1.0, 0.0, 130.0, tradeSymbol = "BTC/USDT"))
            }
            val scanCompletedCalls = AtomicInteger(0)
            marketRepo.onScanCompleted = { scanCompletedCalls.incrementAndGet() }

            // C-5: walletOnly=true MUST NOT trigger onScanCompleted
            val walletScan = marketRepo.scanMarket(walletOnly = true)
            assertTrue(walletScan is AppResult.Success)
            assertEquals("walletOnly=true must NOT invoke onScanCompleted", 0, scanCompletedCalls.get())

            // Full scan (walletOnly=false) MUST invoke onScanCompleted once
            val fullScan = marketRepo.scanMarket(walletOnly = false)
            assertTrue(fullScan is AppResult.Success)
            assertEquals("walletOnly=false must invoke onScanCompleted once", 1, scanCompletedCalls.get())
        } finally {
            marketRepo.stopRealtimeLoops()
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun autoBotRepository_preExecutionLivePriceDriftGuard_abortsOrderAndMarksClockReason() = runBlocking {
        // Call #0 (inside DefaultPortfolioRepository init): empty
        // Call #1 (inside evaluateCycle -> rawLivePrices for engine.evaluate): fresh 100.0 -> passes engine
        // Call #2 (inside evaluateCycle pre-exec right before openPosition): drifted 101.5 (> 0.40*2.0 ATR!) -> ABORT
        val stack = buildAutoBotStack(
            priceMapSequence = { callIdx ->
                when {
                    callIdx <= 1 -> mapOf("AVAX/USDT" to 100.0)
                    else -> mapOf("AVAX/USDT" to 101.5)
                }
            }
        )
        try {
            val saveRes = stack.autoBotRepo.saveConfig(
                AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                enable = true
            )
            assertTrue("AutoBot config must save & enable", saveRes is AppResult.Success)

            val freshRec = buildFreshRecommendation(
                symbol = "AVAX/USDT",
                timeframe = "4h",
                side = TradeSide.LONG,
                currentPrice = 100.0,
                stopLoss = 96.0,
                tp1Price = 104.0,
                tp2Price = 108.0,
                atr = 2.0,
                generatedAtMs = System.currentTimeMillis()
            )
            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(freshRec))
            assertTrue(evalRes is AppResult.Success)
            val status = (evalRes as AppResult.Success).data

            assertTrue(
                "Pre-exec live drift guard must abort opening order!",
                stack.portfolioRepo.positions.value.isEmpty()
            )
            assertEquals(1, status.topCandidates.size)
            val cand = status.topCandidates.first()
            assertFalse("Aborted candidate must be marked ineligible", cand.eligible)
            assertTrue(
                "Aborted candidate skipReason must have ⏱️ prefix, got: ${cand.skipReason}",
                cand.skipReason.startsWith("⏱️")
            )
            assertTrue(
                "Final decision must report pre-exec freshness skip, got: ${status.lastDecision}",
                status.lastDecision.contains("⏱️")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun autoBotRepository_staleSignalPassedAfterSlotFrees_refusesToOpen() = runBlocking {
        val stack = buildAutoBotStack()
        try {
            val saveRes = stack.autoBotRepo.saveConfig(
                AutoBotConfig(maxPositions = 1, minConfluenceScore = 55, minWinProbability = 68),
                enable = true
            )
            assertTrue(saveRes is AppResult.Success)

            // Candidate generated 3 minutes ago on 4h (TTL = 120s)
            val expiredRec = buildFreshRecommendation(
                symbol = "LINK/USDT",
                timeframe = "4h",
                side = TradeSide.LONG,
                currentPrice = 100.0,
                generatedAtMs = System.currentTimeMillis() - 180_000L
            )
            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(expiredRec))
            assertTrue(evalRes is AppResult.Success)
            assertTrue(
                "Expired candidate must never open a position",
                stack.portfolioRepo.positions.value.isEmpty()
            )
            assertFalse(stack.autoBotRepo.status.value.topCandidates.first().eligible)
        } finally {
            stack.close()
        }
    }

    @Test
    fun autoBotRepository_preExecutionRestFallbackDriftGuard_abortsWhenPriceMapEmpty() = runBlocking {
        // When priceMap is empty, pre-exec fetches live price via strategyRegistry.fetchCurrentPrice -> drifted 102.0
        val stack = buildAutoBotStack(
            priceMapSequence = { emptyMap() },
            fetchCurrentPriceOverride = { 102.0 }
        )
        try {
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(maxPositions = 2, minConfluenceScore = 55, minWinProbability = 68),
                    enable = true
                ) is AppResult.Success
            )
            val freshRec = buildFreshRecommendation(
                symbol = "DOT/USDT",
                currentPrice = 100.0,
                stopLoss = 96.0,
                tp1Price = 104.0,
                tp2Price = 108.0,
                atr = 2.0,
                generatedAtMs = System.currentTimeMillis()
            )
            val res = stack.autoBotRepo.evaluateCycle(listOf(freshRec))
            assertTrue(res is AppResult.Success)
            assertTrue("REST live price drift must abort order", stack.portfolioRepo.positions.value.isEmpty())
            val cand = stack.autoBotRepo.status.value.topCandidates.first()
            assertFalse(cand.eligible)
            assertTrue("Candidate must have ⏱️ reason, got: ${cand.skipReason}", cand.skipReason.startsWith("⏱️"))
        } finally {
            stack.close()
        }
    }

    // =========================================================================
    // 9. Static Check: AppContainer.onEnabledTriggered Forces Fresh Scan (No Cache Replay)
    // =========================================================================

    @Test
    fun staticAudit_appContainerOnEnabledTriggered_doesNotReplayCachedScannerResults() {
        val appContainerFile = File(resolveAppMainDir(), "java/com/example/mybot/core/di/AppContainer.kt")
        assertTrue("AppContainer.kt must exist", appContainerFile.exists())
        val content = appContainerFile.readText()

        val marker = "autoBotRepoImpl.onEnabledTriggered"
        val startIdx = content.indexOf(marker)
        assertTrue("Expected $marker in AppContainer.kt", startIdx >= 0)
        // Extract the lambda block starting at onEnabledTriggered
        val braceStart = content.indexOf('{', startIdx)
        assertTrue(braceStart > startIdx)
        var depth = 0
        var braceEnd = -1
        for (i in braceStart until content.length) {
            when (content[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        braceEnd = i
                        break
                    }
                }
            }
        }
        assertTrue("Expected balanced braces for onEnabledTriggered", braceEnd > braceStart)
        val block = content.substring(braceStart, braceEnd + 1)

        assertTrue(
            "onEnabledTriggered must trigger a fresh marketRepoImpl.scanMarket(walletOnly = false)",
            block.contains("marketRepoImpl.scanMarket(walletOnly = false)")
        )
        assertFalse(
            "onEnabledTriggered must NOT read cached scannerResults",
            block.contains("scannerResults")
        )
        assertFalse(
            "onEnabledTriggered must NOT replay cached candidates directly into evaluateCycle",
            block.contains("evaluateCycle")
        )
    }
}
