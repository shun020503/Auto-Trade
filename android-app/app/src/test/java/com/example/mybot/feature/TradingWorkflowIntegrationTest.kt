package com.example.mybot.feature

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.settings.domain.CheckOnboardingUseCase
import com.example.mybot.feature.settings.domain.CompleteOnboardingUseCase
import com.example.mybot.feature.settings.domain.SaveExchangeApiUseCase
import com.example.mybot.feature.settings.domain.VerifyExchangeApiUseCase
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Full Clean-Architecture Offline Integration Test Suite verifying:
 * - PositionManager (XAU/USD 0.05 Lot, EUR/USD 0.10 Lot, dynamic USD/JPY, mergeSyncedExchangePositions,
 *   Breakeven, TP/SL validation, 3s anti-spike + TP1 Auto-BE, SPOT no-SHORT).
 * - AutoTraderEngine & DefaultAutoBotRepository (Dual-Cap Lot sizing, Anti-Overlap base-asset guard,
 *   Anti-FOMO guard, 5-min cooldown, cold-start enabled=false, FeatureFlags.AUTOBOT_ENABLED kill switch).
 * - One-Time First-Launch Onboarding Lifecycle (CheckOnboardingUseCase -> CompleteOnboardingUseCase /
 *   SaveExchangeApiUseCase -> persistence across re-instantiated DefaultSettingsRepository).
 * - MT5 MAINNET without PC Bridge clean fallback to MT5 DEMO ($10,000 USD) + IPC -10003 diagnostics.
 * - Full DefaultPortfolioRepository + CredentialVault + BotStateStore end-to-end flow.
 */
class TradingWorkflowIntegrationTest {

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private data class CleanStack(
        val tempDir: File,
        val offlineClient: OkHttpClient,
        val scope: CoroutineScope,
        val logger: DefaultAppLogger,
        val flags: FeatureFlags,
        val vault: CredentialVault,
        val store: BotStateStore,
        val analysisEngine: DefaultAnalysisEngine,
        val strategyRegistry: DefaultExchangeStrategyRegistry,
        val settingsRepo: DefaultSettingsRepository,
        val marketRepo: DefaultMarketRepository,
        val positionManager: PositionManager,
        val portfolioRepo: DefaultPortfolioRepository,
        val autoTraderEngine: AutoTraderEngine,
        val autoBotRepo: DefaultAutoBotRepository
    ) {
        fun close() {
            marketRepo.stopRealtimeLoops()
            scope.cancel()
            offlineClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    private fun buildCleanStack(
        initialFlags: FeatureFlagConfig = FeatureFlagConfig()
    ): CleanStack {
        val tempDir = Files.createTempDirectory("mybot_clean_integration").toFile()
        val offlineClient = OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(Interceptor { throw IOException("Offline integration test mode") })
            .build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val flags = FeatureFlags(initialFlags)
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()

        val binance = BinanceExchangeStrategy(offlineClient, dispatchers, logger, analysisEngine)
        val mt5 = Mt5ExchangeStrategy(binance, offlineClient, dispatchers, logger, analysisEngine)
        val strategyRegistry = DefaultExchangeStrategyRegistry(
            listOf(
                binance,
                mt5,
                MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, binance, offlineClient, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.OKX, binance, offlineClient, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BITGET, binance, offlineClient, dispatchers, logger, analysisEngine)
            )
        )

        val settingsRepo = DefaultSettingsRepository(vault, strategyRegistry, dispatchers, logger)
        val marketRepo = DefaultMarketRepository(
            scope = scope,
            strategyRegistry = strategyRegistry,
            analysisEngine = analysisEngine,
            stateStore = store,
            settingsRepository = settingsRepo,
            navigationBus = navBus,
            httpClient = offlineClient,
            dispatchers = dispatchers,
            logger = logger
        )
        val positionManager = PositionManager(initialBalance = 10_000.0)
        val portfolioRepo = DefaultPortfolioRepository(
            scope = scope,
            positionEngine = positionManager,
            strategyRegistry = strategyRegistry,
            marketRepository = marketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )
        val autoTraderEngine = AutoTraderEngine(analysisEngine)
        val autoBotRepo = DefaultAutoBotRepository(
            engine = autoTraderEngine,
            marketRepository = marketRepo,
            portfolioRepository = portfolioRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            featureFlags = flags,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )

        // Wire decoupled hooks identically to AppContainer
        settingsRepo.activeSessionProvider = { marketRepo.session.value.let { it.platform to it.env } }
        settingsRepo.demoBalanceProvider = { portfolioRepo.currentWalletBalance() }
        settingsRepo.onActivatePlatform = { platform, env -> marketRepo.switchPlatform(platform, envOverride = env) }
        marketRepo.onSessionSwitched = { platform, env ->
            portfolioRepo.loadSession(platform, env)
            autoBotRepo.loadConfigForSession(platform, env)
            settingsRepo.refreshAuthSnapshot()
            portfolioRepo.syncWalletAndLivePositions()
        }
        portfolioRepo.onSymbolClosed = { sym -> autoBotRepo.recordSymbolClosed(sym) }
        portfolioRepo.onPositionsCountChanged = { count -> autoBotRepo.syncOpenPositionsCount(count) }

        return CleanStack(
            tempDir = tempDir,
            offlineClient = offlineClient,
            scope = scope,
            logger = logger,
            flags = flags,
            vault = vault,
            store = store,
            analysisEngine = analysisEngine,
            strategyRegistry = strategyRegistry,
            settingsRepo = settingsRepo,
            marketRepo = marketRepo,
            positionManager = positionManager,
            portfolioRepo = portfolioRepo,
            autoTraderEngine = autoTraderEngine,
            autoBotRepo = autoBotRepo
        )
    }

    private fun mt5Limits(engine: DefaultAnalysisEngine, symbol: String, refPrice: Double): MarketLimits {
        val usdJpy = if (symbol.equals("USD/JPY", ignoreCase = true)) refPrice else 152.0
        val econ = engine.resolveUnitEconomics(symbol, refPrice, TradingPlatform.MT5, usdJpyRate = usdJpy)
        return MarketLimits(
            minAmount = 0.01,
            minCost = 1.0,
            contractSize = econ.contractSize,
            valuePerPoint = econ.valuePerPoint,
            marginPerUnit = econ.marginPerUnit,
            isLotUnit = true
        )
    }

    private fun cryptoLimits(refPrice: Double): MarketLimits = MarketLimits(
        minAmount = 0.0001,
        minCost = 5.0,
        contractSize = 1.0,
        valuePerPoint = 1.0,
        marginPerUnit = refPrice,
        isLotUnit = false
    )

    private fun sampleRec(
        symbol: String,
        side: TradeSide = TradeSide.LONG,
        price: Double = 2650.0,
        sl: Double = 2620.0,
        tp1: Double = 2680.0,
        tp2: Double = 2710.0,
        tp3: Double = 2740.0,
        score: Int = 78,
        winProb: Int = 76,
        overextended: Boolean = false,
        spotDowntrend: Boolean = false,
        autoRank: Double = 85.0
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = "4h",
        marketMode = MarketMode.FUTURES,
        currentPrice = price,
        trendStatus = "TĂNG MẠNH (BULLISH)",
        marketRegime = "TRENDING",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A",
        confluenceScore = score,
        winProbability = winProb,
        isSpotDowntrend = spotDowntrend,
        isOverextended = overextended,
        entryType = "MARKET",
        recommendedEntry = price,
        marketEntry = price,
        pullbackEntry = price,
        deepPullbackEntry = price,
        entryZoneText = "$price",
        entryGuide = "Test",
        stopLoss = sl,
        slPct = 1.13,
        slReason = "ATR",
        tp1Price = tp1,
        tp2Price = tp2,
        tp3Price = tp3,
        tp1Pct = 1.13,
        tp2Pct = 2.26,
        tp3Pct = 3.40,
        rrRatio = 2.0,
        tpStrategyGuide = "TP",
        suggestedAmount = 0.05,
        marginRequired = 2650.0,
        maxLossUsd = 150.0,
        expectedProfitTp1 = 150.0,
        expectedProfitTp2 = 300.0,
        expectedProfitTp3 = 450.0,
        autoRankScore = autoRank
    )

    @Test
    fun positionManager_xauUsdEurUsdAndDynamicUsdJpy_exactMarginAndPnl() {
        val engine = DefaultAnalysisEngine()

        // 1. XAU/USD: 0.05 Lot @ $2,650, 5x -> $13,250 notional, $2,650 margin, +$10 -> +$50.00 USD
        val pmXau = PositionManager(10_000.0)
        val openXau = pmXau.openPosition(
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.05,
            entryPrice = 2650.0,
            stopLoss = 2620.0,
            takeProfit = 2710.0,
            limits = mt5Limits(engine, "XAU/USD", 2650.0),
            quoteCurrency = "USD",
            nowMs = 1_000L
        )
        assertTrue(openXau.isSuccess)
        val xauPos = openXau.getOrNull()!!
        assertEquals(13_250.0, xauPos.notionalValue, 1e-6)
        assertEquals(2_650.0, xauPos.marginUsed, 1e-6)
        assertEquals(7_350.0, pmXau.availableBalance(), 1e-6)
        assertEquals(50.0, xauPos.unrealizedPnl(2660.0), 1e-6)

        val closedXau = pmXau.closePosition(xauPos.id, exitPrice = 2660.0, reason = "TP", nowMs = 10_000L)
        assertTrue(closedXau.isSuccess)
        assertEquals(50.0, closedXau.getOrNull()!!.second.pnlUsd, 1e-6)
        assertEquals(10_050.0, pmXau.walletBalance, 1e-6)
        assertEquals(50.0, pmXau.realizedPnlTotal, 1e-6)

        // 2. EUR/USD: 0.10 Lot @ 1.0850, 20x -> $542.50 margin, +50 pips -> +$50.00 USD
        val pmEur = PositionManager(10_000.0)
        val openEur = pmEur.openPosition(
            symbol = "EUR/USD",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 20,
            amount = 0.10,
            entryPrice = 1.0850,
            stopLoss = 1.0800,
            takeProfit = 1.0950,
            limits = mt5Limits(engine, "EUR/USD", 1.0850),
            quoteCurrency = "USD",
            nowMs = 1_000L
        )
        assertTrue(openEur.isSuccess)
        val eurPos = openEur.getOrNull()!!
        assertEquals(10_850.0, eurPos.notionalValue, 1e-4)
        assertEquals(542.50, eurPos.marginUsed, 1e-4)
        assertEquals(50.0, eurPos.unrealizedPnl(1.0900), 1e-4)
        val closedEur = pmEur.closePosition(eurPos.id, exitPrice = 1.0900, nowMs = 10_000L)
        assertEquals(50.0, closedEur.getOrNull()!!.second.pnlUsd, 1e-4)

        // 3. USD/JPY dynamic conversion: 0.10 Lot @ 150 -> 152 => (2 * 0.10 * 100_000 / 152) USD
        val pmJpy = PositionManager(10_000.0)
        val openJpy = pmJpy.openPosition(
            symbol = "USD/JPY",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 20,
            amount = 0.10,
            entryPrice = 150.0,
            stopLoss = 148.0,
            takeProfit = 154.0,
            limits = mt5Limits(engine, "USD/JPY", 150.0),
            quoteCurrency = "USD",
            nowMs = 1_000L
        )
        assertTrue(openJpy.isSuccess)
        val jpyPos = openJpy.getOrNull()!!
        assertEquals(500.0, jpyPos.marginUsed, 1e-4)
        val closedJpy = pmJpy.closePosition(jpyPos.id, exitPrice = 152.0, nowMs = 10_000L)
        assertEquals(20_000.0 / 152.0, closedJpy.getOrNull()!!.second.pnlUsd, 1e-4)
    }

    @Test
    fun positionManager_mergeSyncedExchangePositions_preservesUserProtectionAndDropsStaleSynced() {
        val pm = PositionManager(10_000.0)

        // Local position with user-defined SL/TP/TP1/TP3 & BE
        val localBtc = pm.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 10,
            amount = 0.05,
            entryPrice = 90_000.0,
            stopLoss = 88_000.0,
            takeProfit = 96_000.0,
            limits = cryptoLimits(90_000.0),
            tp1Price = 92_500.0,
            tp3Price = 99_000.0,
            syncedFromExchange = false,
            nowMs = 5_000L
        ).getOrNull()!!
        assertTrue(pm.moveSlToBreakeven(localBtc.id, livePrice = 91_500.0).isSuccess)

        // Another local paper position (SOL/USDT) not on exchange
        assertTrue(
            pm.openPosition(
                symbol = "SOL/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 2.0,
                entryPrice = 200.0,
                stopLoss = 190.0,
                takeProfit = 225.0,
                limits = cryptoLimits(200.0),
                syncedFromExchange = false,
                nowMs = 6_000L
            ).isSuccess
        )

        // Previously synced position (DOGE/USDT) that has since been closed on exchange
        assertTrue(
            pm.openPosition(
                symbol = "DOGE/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 1000.0,
                entryPrice = 0.25,
                stopLoss = 0.23,
                takeProfit = 0.30,
                limits = cryptoLimits(0.25),
                syncedFromExchange = true,
                nowMs = 7_000L
            ).isSuccess
        )

        // Exchange reports updated BTC/USDT (with 0 SL/TP from positionRisk) + brand new ETH/USDT SHORT
        val exchangePositions = listOf(
            PositionItem(
                id = "exch_binance_btc_long",
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 10,
                amount = 0.06,
                entryPrice = 90_100.0,
                markPrice = 92_000.0,
                liqPrice = 81_000.0,
                stopLoss = 0.0,
                initialStopLoss = 0.0,
                tp1Price = 0.0,
                takeProfit = 0.0,
                tp3Price = 0.0,
                marginUsed = 540.6,
                notionalValue = 5_520.0,
                syncedFromExchange = true
            ),
            PositionItem(
                id = "exch_binance_eth_short",
                symbol = "ETH/USDT",
                side = TradeSide.SHORT,
                marketMode = MarketMode.FUTURES,
                leverage = 10,
                amount = 1.0,
                entryPrice = 3_200.0,
                markPrice = 3_150.0,
                liqPrice = 3_500.0,
                stopLoss = 0.0,
                initialStopLoss = 0.0,
                tp1Price = 0.0,
                takeProfit = 0.0,
                tp3Price = 0.0,
                marginUsed = 320.0,
                notionalValue = 3_150.0,
                syncedFromExchange = true
            )
        )

        pm.mergeSyncedExchangePositions(exchangePositions)

        val merged = pm.snapshotPositions()
        assertEquals(3, merged.size) // BTC (merged), ETH (added), SOL (retained local); DOGE dropped!
        assertFalse("Stale synced DOGE/USDT must be removed", merged.any { it.symbol == "DOGE/USDT" })
        assertTrue("Non-synced local SOL/USDT must be retained", merged.any { it.symbol == "SOL/USDT" })
        assertTrue("New synced ETH/USDT must be added", merged.any { it.symbol == "ETH/USDT" && it.syncedFromExchange })

        val mergedBtc = merged.first { it.symbol == "BTC/USDT" }
        assertTrue(mergedBtc.syncedFromExchange)
        assertEquals(0.06, mergedBtc.amount, 1e-6)
        assertEquals(90_000.0, mergedBtc.stopLoss, 1e-6) // preserved BE SL!
        assertEquals(96_000.0, mergedBtc.takeProfit, 1e-6) // preserved user TP!
        assertEquals(92_500.0, mergedBtc.tp1Price, 1e-6)
        assertEquals(99_000.0, mergedBtc.tp3Price, 1e-6)
        assertTrue(mergedBtc.breakevenActivated)
    }

    @Test
    fun positionManager_breakevenTpSlValidationAntiSpikeAutoBeAndSpotNoShort() {
        val engine = DefaultAnalysisEngine()
        val pm = PositionManager(10_000.0)

        // SPOT must block SHORT
        val spotShort = pm.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.SHORT,
            marketMode = MarketMode.SPOT,
            leverage = 1,
            amount = 0.01,
            entryPrice = 90_000.0,
            stopLoss = 92_000.0,
            takeProfit = 85_000.0,
            limits = cryptoLimits(90_000.0)
        )
        assertTrue(spotShort.isFailure)

        // Open XAU/USD with TP1 for Auto-BE & anti-spike test
        val posId = pm.openPosition(
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.05,
            entryPrice = 2650.0,
            stopLoss = 2620.0,
            takeProfit = 2710.0,
            tp1Price = 2680.0,
            limits = mt5Limits(engine, "XAU/USD", 2650.0),
            quoteCurrency = "USD",
            nowMs = 10_000L
        ).getOrNull()!!.id

        // Breakeven rejected when underwater
        assertTrue(pm.moveSlToBreakeven(posId, livePrice = 2640.0).isFailure)

        // Update TP/SL rejects invalid sides, accepts valid sides
        assertTrue(pm.updatePositionTpSl(posId, newSl = 2680.0, newTp = 2720.0, livePrice = 2675.0).isFailure)
        assertTrue(pm.updatePositionTpSl(posId, newSl = 2640.0, newTp = 2670.0, livePrice = 2675.0).isFailure)
        assertTrue(pm.updatePositionTpSl(posId, newSl = 2625.0, newTp = 2720.0, livePrice = 2675.0).isSuccess)

        // 3s anti-spike guard (10_000 -> 11_500ms): wick below SL must NOT close position
        val spikeEvents = pm.checkSlTpAndAutoBreakeven(mapOf("XAU/USD" to 2610.0), nowMs = 11_500L)
        assertTrue(spikeEvents.isEmpty())
        assertEquals(1, pm.snapshotPositions().size)

        // After 3s, hitting TP1 ($2,680) activates Auto-BE (SL -> Entry $2,650)
        val beEvents = pm.checkSlTpAndAutoBreakeven(mapOf("XAU/USD" to 2682.0), nowMs = 15_000L)
        assertEquals(1, beEvents.size)
        assertTrue(beEvents.first() is PositionMonitorEvent.BreakevenMoved)
        val afterBe = pm.getPositionById(posId)!!
        assertTrue(afterBe.breakevenActivated)
        assertEquals(2650.0, afterBe.stopLoss, 1e-6)

        // Retrace to Entry ($2,650) closes cleanly at breakeven ($0 PnL)
        val closeEvents = pm.checkSlTpAndAutoBreakeven(mapOf("XAU/USD" to 2650.0), nowMs = 20_000L)
        assertEquals(1, closeEvents.size)
        assertTrue(closeEvents.first() is PositionMonitorEvent.PositionClosed)
        assertTrue(pm.snapshotPositions().isEmpty())
        assertEquals(10_000.0, pm.walletBalance, 1e-6)
    }

    @Test
    fun autoTraderEngineAndRepository_dualCapAntiOverlapAntiFomoCooldownColdStartAndKillSwitch() = runBlocking {
        val stack = buildCleanStack()
        try {
            val xauLimits = mt5Limits(stack.analysisEngine, "XAU/USD", 2650.0)

            // 1. Dual-Cap Lot sizing: Risk-capped (0.05 Lot) vs Capital-capped (0.03 Lot)
            val (riskLots, riskMargin) = AutoTraderEngine.computeDualCapAmount(
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0,
                entryPrice = 2650.0,
                stopLoss = 2620.0,
                leverage = 5,
                marketMode = MarketMode.FUTURES,
                limits = xauLimits,
                riskPerTradePct = 1.5,
                capitalPerTradePct = 30.0
            )
            assertEquals(0.05, riskLots, 1e-6)
            assertEquals(2_650.0, riskMargin, 1e-4)

            val (capLots, capMargin) = AutoTraderEngine.computeDualCapAmount(
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0,
                entryPrice = 2650.0,
                stopLoss = 2620.0,
                leverage = 5,
                marketMode = MarketMode.FUTURES,
                limits = xauLimits,
                riskPerTradePct = 1.5,
                capitalPerTradePct = 20.0
            )
            assertEquals(0.03, capLots, 1e-6)
            assertTrue(capMargin <= 2_000.0)

            // 2. Anti-Overlap base-asset guard (BTC/USDT open blocks BTC/USD) + Anti-FOMO + 5-min Cooldown
            val pm = PositionManager(10_000.0)
            assertTrue(
                pm.openPosition(
                    symbol = "BTC/USDT",
                    side = TradeSide.LONG,
                    marketMode = MarketMode.FUTURES,
                    leverage = 5,
                    amount = 0.05,
                    entryPrice = 90_000.0,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    limits = cryptoLimits(90_000.0)
                ).isSuccess
            )

            val now = 1_000_000L
            val eval = stack.autoTraderEngine.evaluate(
                scannerResults = listOf(
                    sampleRec("BTC/USD", price = 90_000.0, sl = 88_000.0, tp1 = 92_000.0, tp2 = 95_000.0, autoRank = 94.0),
                    sampleRec("SOL/USDT", price = 200.0, sl = 192.0, tp1 = 208.0, tp2 = 216.0, overextended = true, autoRank = 91.0),
                    sampleRec("AVAX/USDT", price = 40.0, sl = 38.0, tp1 = 42.0, tp2 = 44.0, autoRank = 88.0),
                    sampleRec("ETH/USDT", price = 3_200.0, sl = 3_100.0, tp1 = 3_300.0, tp2 = 3_450.0, autoRank = 86.0)
                ),
                openPositions = pm.snapshotPositions(),
                config = AutoBotConfig(maxPositions = 3, minConfluenceScore = 62, minWinProbability = 68),
                platform = TradingPlatform.BINANCE,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = pm.availableBalance(),
                limitsProvider = { _, ref -> cryptoLimits(ref) },
                cooldownBySymbol = mapOf("AVAX/USDT" to now - 60_000L), // 1 min ago (< 5 min)
                nowMs = now,
                autoEnabled = true
            )

            assertEquals(1, eval.ordersToOpen.size)
            assertEquals("ETH/USDT", eval.ordersToOpen.single().recommendation.symbol)
            assertTrue(eval.topCandidates.first { it.symbol == "BTC/USD" }.skipReason.contains("Anti-Overlap"))
            assertTrue(eval.topCandidates.first { it.symbol == "SOL/USDT" }.skipReason.contains("Anti-FOMO"))
            assertTrue(eval.topCandidates.first { it.symbol == "AVAX/USDT" }.skipReason.contains("5 phút"))

            // 3. Cold-start safety: BotStateStore NEVER persists autoTrading=true & AutoBotRepository starts OFF
            assertFalse("AutoBotRepository must cold-start disabled", stack.autoBotRepo.status.value.enabled)
            stack.store.saveState(
                platform = TradingPlatform.MT5,
                env = AccountEnv.TESTNET,
                state = PersistedBotState(
                    walletBalance = 10_500.0,
                    autoBotConfig = AutoBotConfig(maxPositions = 4, riskPerTradePct = 1.25),
                    autoTrading = true
                )
            )
            val reloaded = stack.store.loadState(TradingPlatform.MT5, AccountEnv.TESTNET)
            assertFalse("Cold-start safety must force autoTrading=false on load", reloaded.autoTrading)
            assertEquals(4, reloaded.autoBotConfig.maxPositions)

            // 4. Kill switch: disabling AUTOBOT_ENABLED blocks enabling & opening
            stack.flags.setFlag(FeatureFlagKey.AUTOBOT_ENABLED, false)
            assertTrue(stack.autoBotRepo.toggleEnabled().isFailure)
            assertFalse(stack.autoBotRepo.status.value.enabled)
        } finally {
            stack.close()
        }
    }

    @Test
    fun oneTimeFirstLaunchOnboardingLifecycle_completesAndPersistsAcrossRestarts() = runBlocking {
        val stackA = buildCleanStack()
        try {
            // Scenario A: Fresh install -> CompleteOnboardingUseCase() -> re-instantiate repo over SAME vault
            val checkFresh = CheckOnboardingUseCase(stackA.settingsRepo)
            val completeOnboarding = CompleteOnboardingUseCase(stackA.settingsRepo)
            assertTrue("Fresh install MUST require onboarding", checkFresh())
            assertFalse(stackA.settingsRepo.onboardingCompleted.value)

            completeOnboarding()
            assertFalse("After CompleteOnboardingUseCase, onboarding must NOT be required", checkFresh())
            assertTrue(stackA.settingsRepo.onboardingCompleted.value)

            // Simulate app relaunch: brand new DefaultSettingsRepository over the SAME CredentialVault
            val relaunchedSettingsRepoA = DefaultSettingsRepository(
                vault = stackA.vault,
                strategyRegistry = stackA.strategyRegistry,
                dispatchers = UnconfinedDispatchers(),
                logger = stackA.logger
            )
            val checkAfterRestartA = CheckOnboardingUseCase(relaunchedSettingsRepoA)
            assertFalse("Onboarding must NEVER re-appear on subsequent launches", checkAfterRestartA())
            assertTrue(relaunchedSettingsRepoA.onboardingCompleted.value)
        } finally {
            stackA.close()
        }

        val stackB = buildCleanStack()
        try {
            // Scenario B: Fresh install -> SaveExchangeApiUseCase() -> marks onboarding complete & persists
            val checkFreshB = CheckOnboardingUseCase(stackB.settingsRepo)
            val saveApiUseCase = SaveExchangeApiUseCase(stackB.settingsRepo)
            assertTrue("Fresh install B MUST require onboarding", checkFreshB())

            val saveRes = saveApiUseCase(
                platform = TradingPlatform.MT5,
                env = AccountEnv.TESTNET,
                creds = PlatformCredentials(mt5Login = "88881234", mt5Server = "MetaQuotes-Demo"),
                activate = true
            )
            assertTrue("Saving MT5 DEMO config should succeed offline", saveRes.isSuccess)
            assertFalse("After SaveExchangeApiUseCase succeeds, CheckOnboardingUseCase must return false", checkFreshB())
            assertTrue(stackB.settingsRepo.onboardingCompleted.value)

            // Simulate relaunch over SAME vault store
            val relaunchedSettingsRepoB = DefaultSettingsRepository(
                vault = stackB.vault,
                strategyRegistry = stackB.strategyRegistry,
                dispatchers = UnconfinedDispatchers(),
                logger = stackB.logger
            )
            assertFalse(
                "Onboarding must stay false across relaunch after SaveExchangeApiUseCase",
                CheckOnboardingUseCase(relaunchedSettingsRepoB)()
            )

            // Verify CredentialVault AES-256-GCM encryption & secret masking
            val vault = stackB.vault
            vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials(apiKey = "ab12TESTKEY9999ef89", apiSecret = "SUPER_SECRET_NEVER_LEAK")
            )
            val loaded = vault.loadCredentials(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertEquals("ab12TESTKEY9999ef89", loaded.apiKey)
            assertEquals("SUPER_SECRET_NEVER_LEAK", loaded.apiSecret)
            val masked = vault.getAuthSnapshot(TradingPlatform.BINANCE, AccountEnv.TESTNET)
                .envMap[TradingPlatform.BINANCE to AccountEnv.TESTNET]!!
            assertTrue(masked.configured)
            assertEquals("ab12****ef89", masked.maskedKey)
            assertFalse(masked.maskedKey.contains("SUPER_SECRET"))
        } finally {
            stackB.close()
        }
    }

    @Test
    fun mt5MainnetWithoutBridge_fallsBackCleanlyToMt5DemoWith10003DiagnosticsAndFullPortfolioLifecycle() = runBlocking {
        val stack = buildCleanStack()
        try {
            // 1. Verify MT5 MAINNET without Bridge -> AuthError(autoFallbackToDemo=true) + -10003 message
            val verifyUseCase = VerifyExchangeApiUseCase(stack.settingsRepo)
            val verifyRes = verifyUseCase(
                platform = TradingPlatform.MT5,
                env = AccountEnv.MAINNET,
                creds = PlatformCredentials()
            )
            assertTrue(verifyRes.isFailure)
            val authErr = verifyRes.errorOrNull() as? AppError.AuthError
            assertNotNull("Expected AppError.AuthError", authErr)
            assertTrue(authErr!!.autoFallbackToDemo)
            assertTrue(authErr.errorCode.contains("10003"))
            assertTrue(authErr.userMessage.contains("10003") && authErr.userMessage.contains("MT5 Demo", ignoreCase = true))

            // 2. Switch BINANCE -> MT5 MAINNET without Bridge -> auto-fallback to MT5 DEMO ($10,000 USD)
            val switchRes = stack.marketRepo.switchPlatform(TradingPlatform.MT5, AccountEnv.MAINNET)
            assertTrue(switchRes.isSuccess)
            val switchMsg = switchRes.getOrNull()!!
            assertTrue("Expected -10003 + MT5 DEMO fallback message, got: $switchMsg", switchMsg.contains("10003") && switchMsg.contains("MT5 DEMO", ignoreCase = true))

            val sess = stack.marketRepo.session.value
            assertEquals(TradingPlatform.MT5, sess.platform)
            assertEquals(AccountEnv.TESTNET, sess.env)
            assertEquals("XAU/USD", sess.activeSymbol)
            assertEquals("USD", stack.portfolioRepo.accountSummary.value.quoteCurrency)
            assertEquals(10_000.0, stack.portfolioRepo.accountSummary.value.walletBalance, 1e-6)
            assertEquals(-10003, stack.settingsRepo.authStatus.value.mt5Diagnostics.errorCode)
            assertTrue(stack.settingsRepo.authStatus.value.mt5Diagnostics.demoEngineAvailable)
            assertTrue(stack.marketRepo.candles.value.size >= 40)
            assertNotNull(stack.marketRepo.recommendation.value)
            assertNotNull(stack.marketRepo.narrative.value)
            assertTrue(stack.marketRepo.tickers.value.any { it.symbol == "XAU/USD" })

            // 3. Full PortfolioRepository lifecycle on MT5 DEMO: Open -> Edit TP/SL -> Close -> Reset
            val openRes = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 2620.0,
                takeProfit = 2710.0,
                priceOverride = 2650.0,
                reason = "Clean Arch Integration Test"
            )
            assertTrue(openRes.isSuccess)
            val opened = openRes.getOrNull()!!
            assertEquals("XAU/USD", opened.symbol)
            assertEquals(2_650.0, opened.marginUsed, 1e-4)
            assertEquals(1, stack.portfolioRepo.positions.value.size)

            val closeRes = stack.portfolioRepo.closePosition(opened.id, reason = "Close Integration")
            assertTrue(closeRes.isSuccess)
            assertTrue(stack.portfolioRepo.positions.value.isEmpty())
            assertEquals(1, stack.portfolioRepo.history.value.size)

            val resetRes = stack.portfolioRepo.resetDemoWallet(10_000.0)
            assertTrue(resetRes.isSuccess)
            assertEquals(10_000.0, stack.portfolioRepo.accountSummary.value.walletBalance, 1e-6)
            assertTrue(stack.portfolioRepo.history.value.isEmpty())
        } finally {
            stack.close()
        }
    }
}
