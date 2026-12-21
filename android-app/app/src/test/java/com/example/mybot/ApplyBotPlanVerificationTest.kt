package com.example.mybot

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.AutoBotStatus
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.contracts.TrailingStopDecision
import com.example.mybot.core.contracts.UnitEconomics
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.feature.trade.domain.ManageTradePositionUseCase
import com.example.mybot.feature.trade.domain.PlaceManualOrderUseCase
import com.example.mybot.feature.trade.domain.ResolveTradeChartSymbolUseCase
import com.example.mybot.feature.trade.domain.SelectTradingSettingsUseCase
import com.example.mybot.feature.trade.presentation.TradeUiEffect
import com.example.mybot.feature.trade.presentation.TradeUiEvent
import com.example.mybot.feature.trade.presentation.TradeViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Track 4 Verification Suite ("⚡ Nạp Chuẩn Bot" Button & Cross-Feature Plan Transfer):
 * 1. `ApplyBotPlanNow` when recommendation is loaded (TP1/TP2/TP3, LONG & SHORT, SPOT forcing LONG,
 *    `suggestedAmount <= 0` falling back to `minAmount`, `selectedSide` / `selectedTpTier` updates, `isManualApply = true`).
 * 2. `ApplyBotPlanNow` when recommendation is initially `null` -> triggers `refreshNow`, delivers plan once loaded.
 * 3. `ApplyBotPlanNow` when recommendation stays `null` after refresh -> emits explicit error `ShowMessage(isError = true)`.
 * 4. Buffered `Channel(Channel.BUFFERED)` guarantee -> `ApplyBotPlanNow` emitted BEFORE collector subscribes is NOT dropped.
 * 5. Cross-feature plan transfer via `AppNavigationBus.emit(AppNavCommand.OpenTrade(symbol, tpTier, autoFillPlan = true))` ->
 *    switches symbol, waits for matching symbol recommendation (ignores stale symbol data), consumes `pendingTradePlan`,
 *    and emits `ApplyPlanToTicket` with expected `symbol`, `tpTier`, and `isManualApply = true`.
 * 6. Repeated clicks of `ApplyBotPlanNow` emit an `ApplyPlanToTicket` effect EVERY time (never deduplicated).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ApplyBotPlanVerificationTest {

    // -------------------------------------------------------------------------
    // Controllable Fake Dependencies (100% Pure JVM, Zero Network)
    // -------------------------------------------------------------------------

    private class FakeMarketRepository(
        initialSession: TradingSessionState = TradingSessionState(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.TESTNET,
            activeSymbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.FUTURES,
            leverage = 5
        ),
        initialLivePrice: Double = 90_000.0
    ) : MarketRepository {
        val mutableSession = MutableStateFlow(initialSession)
        val mutableLivePrice = MutableStateFlow(
            LivePriceState(symbol = initialSession.activeSymbol, price = initialLivePrice)
        )
        val mutableCandles = MutableStateFlow<List<Candle>>(emptyList())
        val mutableTickers = MutableStateFlow<List<MarketPairTicker>>(emptyList())
        val mutableRecommendation = MutableStateFlow<TradeRecommendation?>(null)
        val mutableNarrative = MutableStateFlow<AdvisorNarrative?>(null)
        val mutableScannerResults = MutableStateFlow<List<TradeRecommendation>>(emptyList())
        val mutableLoading = MutableStateFlow(false)
        val mutableScanning = MutableStateFlow(false)

        val refreshCalls = CopyOnWriteArrayList<Boolean>()
        val updateSettingsCalls = CopyOnWriteArrayList<String>()

        var limitsProvider: (symbol: String, refPrice: Double, mode: MarketMode) -> MarketLimits =
            { _, refPrice, _ ->
                MarketLimits(
                    minAmount = 0.005,
                    minCost = 5.0,
                    contractSize = 1.0,
                    valuePerPoint = 1.0,
                    marginPerUnit = if (refPrice > 0.0) refPrice else 90_000.0,
                    isLotUnit = false
                )
            }

        var onRefreshNow: suspend (forceOhlcv: Boolean) -> AppResult<Unit> = { AppResult.Success(Unit) }

        var onUpdateSettings: suspend (
            symbol: String?,
            timeframe: String?,
            marketMode: MarketMode?,
            leverage: Int?
        ) -> AppResult<Unit> = { symbol, timeframe, marketMode, leverage ->
            val cur = mutableSession.value
            val nextMode = marketMode ?: cur.marketMode
            val nextLev = if (nextMode == MarketMode.SPOT) 1 else (leverage ?: cur.leverage)
            val nextSymbol = symbol?.trim()?.uppercase(Locale.US)?.ifBlank { cur.activeSymbol } ?: cur.activeSymbol
            val nextTf = timeframe?.trim()?.lowercase(Locale.US)?.ifBlank { cur.timeframe } ?: cur.timeframe
            mutableSession.value = cur.copy(
                activeSymbol = nextSymbol,
                timeframe = nextTf,
                marketMode = nextMode,
                leverage = nextLev
            )
            AppResult.Success(Unit)
        }

        override val session: StateFlow<TradingSessionState> = mutableSession.asStateFlow()
        override val livePrice: StateFlow<LivePriceState> = mutableLivePrice.asStateFlow()
        override val candles: StateFlow<List<Candle>> = mutableCandles.asStateFlow()
        override val tickers: StateFlow<List<MarketPairTicker>> = mutableTickers.asStateFlow()
        override val recommendation: StateFlow<TradeRecommendation?> = mutableRecommendation.asStateFlow()
        override val narrative: StateFlow<AdvisorNarrative?> = mutableNarrative.asStateFlow()
        override val scannerResults: StateFlow<List<TradeRecommendation>> = mutableScannerResults.asStateFlow()
        override val isLoading: StateFlow<Boolean> = mutableLoading.asStateFlow()
        override val isScanning: StateFlow<Boolean> = mutableScanning.asStateFlow()

        override fun startRealtimeLoops() = Unit
        override fun stopRealtimeLoops() = Unit

        override suspend fun refreshNow(forceOhlcv: Boolean): AppResult<Unit> {
            refreshCalls.add(forceOhlcv)
            return onRefreshNow(forceOhlcv)
        }

        override suspend fun switchPlatform(
            platform: TradingPlatform,
            envOverride: AccountEnv?
        ): AppResult<String> {
            mutableSession.value = mutableSession.value.copy(
                platform = platform,
                env = envOverride ?: mutableSession.value.env
            )
            return AppResult.Success("Switched to ${platform.id}")
        }

        override suspend fun switchEnvironment(targetEnv: AccountEnv): AppResult<String> =
            AppResult.Success("OK")

        override suspend fun selectSymbol(symbol: String): AppResult<Unit> =
            updateTradingSettings(symbol = symbol)

        override suspend fun updateTradingSettings(
            symbol: String?,
            timeframe: String?,
            marketMode: MarketMode?,
            leverage: Int?
        ): AppResult<Unit> {
            updateSettingsCalls.add(
                "symbol=$symbol|tf=$timeframe|mode=$marketMode|lev=$leverage"
            )
            return onUpdateSettings(symbol, timeframe, marketMode, leverage)
        }

        override suspend fun scanMarket(walletOnly: Boolean): AppResult<List<TradeRecommendation>> =
            AppResult.Success(emptyList())

        override fun getLatestPriceMap(): Map<String, Double> = emptyMap()

        override fun getMarketLimits(symbol: String, refPrice: Double, mode: MarketMode): MarketLimits =
            limitsProvider(symbol, refPrice, mode)
    }

    private class FakePortfolioRepository : PortfolioRepository {
        override val positions: StateFlow<List<PositionItem>> = MutableStateFlow(emptyList())
        override val accountSummary: StateFlow<AccountSummary> = MutableStateFlow(AccountSummary())
        override val history: StateFlow<List<TradeHistoryItem>> = MutableStateFlow(emptyList())
        override val backgroundSessions: StateFlow<List<BackgroundSessionSummary>> = MutableStateFlow(emptyList())

        override fun loadSession(platform: TradingPlatform, env: AccountEnv) = Unit
        override suspend fun openPosition(
            side: TradeSide,
            amount: Double,
            stopLoss: Double,
            takeProfit: Double,
            priceOverride: Double,
            reason: String,
            symbolOverride: String?,
            tp1Override: Double,
            tp3Override: Double,
            entryTimeframeOverride: String?
        ): AppResult<PositionItem> = AppResult.Failure(
            AppError.ValidationError(technicalMessage = "stub", userMessage = "stub")
        )

        override suspend fun closePosition(positionId: String, reason: String): AppResult<TradeHistoryItem> =
            AppResult.Failure(AppError.ValidationError(technicalMessage = "stub", userMessage = "stub"))

        override suspend fun closeAllPositions(reason: String): AppResult<String> = AppResult.Success("OK")
        override fun moveSlToBreakeven(positionId: String): AppResult<String> = AppResult.Success("OK")
        override fun updatePositionTpSl(positionId: String, newSl: Double, newTp: Double): AppResult<String> =
            AppResult.Success("OK")

        override suspend fun syncWalletAndLivePositions(): AppResult<AccountSummary> =
            AppResult.Success(accountSummary.value)

        override fun resetDemoWallet(targetBalance: Double): AppResult<String> = AppResult.Success("OK")
        override fun onLivePricesUpdated(pricesBySymbol: Map<String, Double>): List<String> = emptyList()
        override fun evaluateStructureTrailingStops(
            symbol: String,
            enrichedCandles: List<Candle>,
            livePrice: Double,
            marketMode: MarketMode?,
            timeframe: String?
        ): List<PositionMonitorEvent.TrailingStopMoved> = emptyList()
    }

    private class FakeAutoBotRepository : AutoBotRepository {
        override val status: StateFlow<AutoBotStatus> = MutableStateFlow(AutoBotStatus())
        override fun loadConfigForSession(platform: TradingPlatform, env: AccountEnv) = Unit
        override fun saveConfig(config: AutoBotConfig, enable: Boolean?): AppResult<AutoBotStatus> =
            AppResult.Success(status.value)

        override fun toggleEnabled(): AppResult<AutoBotStatus> = AppResult.Success(status.value)
        override fun forceDisable(reason: String) = Unit
        override suspend fun evaluateCycle(candidates: List<TradeRecommendation>): AppResult<AutoBotStatus> =
            AppResult.Success(status.value)

        override fun recordSymbolClosed(symbol: String) = Unit
    }

    private class FakeAnalysisEngine : AnalysisEnginePort {
        override val mt5DefaultSymbols: List<String> = listOf("XAU/USD")
        override val priorityCryptoCoins: List<String> = listOf("BTC/USDT", "ETH/USDT")
        override fun enrichCandles(candles: List<Candle>): List<Candle> = candles
        override fun analyzeCandles(
            symbol: String,
            timeframe: String,
            candles: List<Candle>,
            livePrice: Double,
            balanceUsd: Double,
            leverage: Int,
            marketMode: MarketMode,
            limits: MarketLimits,
            quoteCurrency: String,
            riskPerTrade: Double,
            maxExposure: Double,
            ticker: MarketPairTicker?
        ): TradeRecommendation = error("Not used in TradeViewModel unit tests")

        override fun generateNarrative(rec: TradeRecommendation, livePrice: Double): AdvisorNarrative =
            error("Not used in TradeViewModel unit tests")

        override fun classifyTier(symbol: String, volumeUsdt: Double): Pair<Int, String> = 1 to "Top Cap"
        override fun isStablecoin(symbol: String): Boolean = false
        override fun rankAutoScore(rec: TradeRecommendation): Double = 80.0
        override fun attachRank(rec: TradeRecommendation): TradeRecommendation = rec
        override fun isDowntrend(rec: TradeRecommendation): Boolean = false
        override fun normalizeSymbol(raw: String, platform: TradingPlatform): String =
            raw.trim().uppercase(Locale.US)

        override fun resolveUnitEconomics(
            symbol: String,
            refPrice: Double,
            platform: TradingPlatform,
            usdJpyRate: Double
        ): UnitEconomics = UnitEconomics()

        override fun toTradingViewSymbol(
            symbol: String,
            platform: TradingPlatform,
            marketMode: MarketMode
        ): String = "${platform.id}:${symbol.replace("/", "")}"

        override fun evaluateTrailingStop(
            position: PositionItem,
            enrichedCandles: List<Candle>,
            livePrice: Double,
            nowMs: Long
        ): TrailingStopDecision = TrailingStopDecision()
    }

    private data class TestHarness(
        val marketRepo: FakeMarketRepository,
        val navBus: DefaultAppNavigationBus,
        val vm: TradeViewModel,
        val collectorScope: CoroutineScope
    )

    private fun withHarness(
        initialSession: TradingSessionState = TradingSessionState(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.TESTNET,
            activeSymbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.FUTURES,
            leverage = 5
        ),
        initialLivePrice: Double = 90_000.0,
        block: suspend TestHarness.() -> Unit
    ) = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val collectorScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val marketRepo = FakeMarketRepository(
                initialSession = initialSession,
                initialLivePrice = initialLivePrice
            )
            val portfolioRepo = FakePortfolioRepository()
            val autoBotRepo = FakeAutoBotRepository()
            val navBus = DefaultAppNavigationBus()
            val logger = DefaultAppLogger(isDebugBuild = false)
            val vm = TradeViewModel(
                marketRepository = marketRepo,
                portfolioRepository = portfolioRepo,
                autoBotRepository = autoBotRepo,
                featureFlags = FeatureFlags(),
                navigationBus = navBus,
                selectTradingSettingsUseCase = SelectTradingSettingsUseCase(marketRepo),
                placeManualOrderUseCase = PlaceManualOrderUseCase(portfolioRepo),
                manageTradePositionUseCase = ManageTradePositionUseCase(portfolioRepo),
                resolveTradeChartSymbolUseCase = ResolveTradeChartSymbolUseCase(
                    analysisEngine = FakeAnalysisEngine(),
                    marketRepository = marketRepo
                ),
                logger = logger
            )
            TestHarness(marketRepo, navBus, vm, collectorScope).block()
        } finally {
            collectorScope.cancel()
            Dispatchers.resetMain()
        }
    }

    private fun sampleRec(
        symbol: String = "BTC/USDT",
        timeframe: String = "4h",
        marketMode: MarketMode = MarketMode.FUTURES,
        side: TradeSide = TradeSide.LONG,
        entry: Double = 90_000.0,
        sl: Double = 88_000.0,
        tp1: Double = 92_000.0,
        tp2: Double = 94_000.0,
        tp3: Double = 96_000.0,
        suggestedAmount: Double = 0.05,
        marginRequired: Double = 900.0,
        rrRatio: Double = 2.0,
        isLotUnit: Boolean = false
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = marketMode,
        currentPrice = entry,
        trendStatus = if (side == TradeSide.LONG) "TĂNG MẠNH" else "GIẢM MẠNH",
        marketRegime = "TRENDING",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A",
        confluenceScore = 82,
        winProbability = 75,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "MARKET",
        recommendedEntry = entry,
        marketEntry = entry,
        pullbackEntry = entry,
        deepPullbackEntry = entry,
        entryZoneText = "$entry",
        entryGuide = "Test plan",
        stopLoss = sl,
        slPct = abs(entry - sl) / entry.coerceAtLeast(1e-9) * 100.0,
        slReason = "Swing/ATR",
        tp1Price = tp1,
        tp2Price = tp2,
        tp3Price = tp3,
        tp1Pct = abs(tp1 - entry) / entry.coerceAtLeast(1e-9) * 100.0,
        tp2Pct = abs(tp2 - entry) / entry.coerceAtLeast(1e-9) * 100.0,
        tp3Pct = abs(tp3 - entry) / entry.coerceAtLeast(1e-9) * 100.0,
        rrRatio = rrRatio,
        tpStrategyGuide = "TP guide",
        suggestedAmount = suggestedAmount,
        marginRequired = marginRequired,
        maxLossUsd = 100.0,
        expectedProfitTp1 = 100.0,
        expectedProfitTp2 = 200.0,
        expectedProfitTp3 = 300.0,
        isLotUnit = isLotUnit
    )

    // =========================================================================
    // 1. LOADED RECOMMENDATION: TP1/TP2/TP3, LONG & SHORT, SPOT LONG ENFORCEMENT,
    //    suggestedAmount <= 0 -> minAmount FALLBACK, uiState UPDATES, isManualApply
    // =========================================================================

    @Test
    fun applyBotPlanNow_loadedLongRecommendation_selectsTp1Tp2Tp3AndUpdatesUiState() = withHarness {
        val longRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            entry = 90_000.0,
            sl = 88_000.0,
            tp1 = 92_000.0,
            tp2 = 95_000.0,
            tp3 = 98_000.0,
            suggestedAmount = 0.08,
            marginRequired = 1_440.0
        )
        marketRepo.mutableRecommendation.value = longRec

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            val expectedTpByTier = listOf(
                Triple(1, 92_000.0, 1.0),
                Triple(2, 95_000.0, 2.5),
                Triple(3, 98_000.0, 4.0)
            )
            for ((tier, expectedTp, expectedRr) in expectedTpByTier) {
                effects.clear()
                vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = tier))

                val applied = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
                assertEquals("Expected exactly 1 ApplyPlanToTicket for TP$tier", 1, applied.size)
                val eff = applied.single()
                assertEquals("BTC/USDT", eff.symbol)
                assertEquals("4h", eff.timeframe)
                assertEquals(tier, eff.tpTier)
                assertEquals(TradeSide.LONG, eff.side)
                assertEquals(90_000.0, eff.entryPrice, 1e-6)
                assertEquals(0.08, eff.amount, 1e-6)
                assertEquals(88_000.0, eff.stopLoss, 1e-6)
                assertEquals(expectedTp, eff.takeProfit, 1e-6)
                assertEquals(expectedRr, eff.rrRatio, 1e-6)
                assertEquals(1_440.0, eff.marginRequired, 1e-6)
                assertTrue("Manual button tap MUST set isManualApply = true", eff.isManualApply)

                assertEquals(tier, vm.uiState.value.selectedTpTier)
                assertEquals(TradeSide.LONG, vm.uiState.value.selectedSide)
                assertFalse(vm.uiState.value.isApplyingBotPlan)
            }
            assertTrue("Should NOT trigger refreshNow when matching rec is already loaded", marketRepo.refreshCalls.isEmpty())
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    @Test
    fun applyBotPlanNow_loadedShortRecommendation_updatesSelectedSideToShortInFutures() = withHarness {
        val shortRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.FUTURES,
            side = TradeSide.SHORT,
            entry = 90_000.0,
            sl = 91_500.0,
            tp1 = 88_500.0,
            tp2 = 86_250.0,
            tp3 = 84_000.0,
            suggestedAmount = 0.04,
            marginRequired = 720.0
        )
        marketRepo.mutableRecommendation.value = shortRec

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 2))

            val eff = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().single()
            assertEquals(TradeSide.SHORT, eff.side)
            assertEquals(91_500.0, eff.stopLoss, 1e-6)
            assertEquals(86_250.0, eff.takeProfit, 1e-6)
            assertEquals(2.5, eff.rrRatio, 1e-6)
            assertTrue(eff.isManualApply)
            assertEquals(TradeSide.SHORT, vm.uiState.value.selectedSide)
            assertEquals(2, vm.uiState.value.selectedTpTier)
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    @Test
    fun applyBotPlanNow_spotModeWithShortRecommendation_enforcesLongAndUpdatesUiState() = withHarness(
        initialSession = TradingSessionState(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.TESTNET,
            activeSymbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.SPOT,
            leverage = 1
        )
    ) {
        val shortRecOnSpot = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.SPOT,
            side = TradeSide.SHORT,
            entry = 90_000.0,
            sl = 91_500.0,
            tp1 = 88_500.0,
            tp2 = 87_000.0,
            tp3 = 85_500.0,
            suggestedAmount = 0.02
        )
        marketRepo.mutableRecommendation.value = shortRecOnSpot

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 1))

            val eff = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().single()
            assertEquals(
                "SPOT mode MUST enforce TradeSide.LONG even if recommendation side is SHORT",
                TradeSide.LONG,
                eff.side
            )
            assertEquals(TradeSide.LONG, vm.uiState.value.selectedSide)
            assertEquals(1, vm.uiState.value.selectedTpTier)
            assertTrue(eff.isManualApply)
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    @Test
    fun applyBotPlanNow_nonPositiveSuggestedAmount_fallsBackToMarketLimitsMinAmount() = withHarness {
        marketRepo.limitsProvider = { _, _, _ ->
            MarketLimits(
                minAmount = 0.012,
                minCost = 5.0,
                contractSize = 1.0,
                valuePerPoint = 1.0,
                marginPerUnit = 90_000.0,
                isLotUnit = false
            )
        }
        val zeroAmountRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            entry = 90_000.0,
            sl = 88_000.0,
            tp1 = 92_000.0,
            tp2 = 94_000.0,
            tp3 = 96_000.0,
            suggestedAmount = 0.0,
            marginRequired = 0.0
        )
        val negativeAmountRec = zeroAmountRec.copy(suggestedAmount = -5.0)

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            marketRepo.mutableRecommendation.value = zeroAmountRec
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 2))
            val effZero = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().single()
            assertEquals(0.012, effZero.amount, 1e-9)
            assertEquals((0.012 * 90_000.0) / 5.0, effZero.marginRequired, 1e-6)
            assertTrue(effZero.isManualApply)

            effects.clear()
            marketRepo.mutableRecommendation.value = negativeAmountRec
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 3))
            val effNeg = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().single()
            assertEquals(0.012, effNeg.amount, 1e-9)
            assertEquals(96_000.0, effNeg.takeProfit, 1e-6)
            assertTrue(effNeg.isManualApply)
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    // =========================================================================
    // 2. NULL RECOMMENDATION INITIALLY -> REFRESHES & DELIVERS PLAN ONCE LOADED
    // =========================================================================

    @Test
    fun applyBotPlanNow_whenRecommendationNullInitially_triggersRefreshAndDeliversLoadedPlan() = withHarness {
        assertNull(marketRepo.recommendation.value)

        val refreshGate = CompletableDeferred<Unit>()
        val loadedRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.SHORT,
            entry = 90_000.0,
            sl = 91_200.0,
            tp1 = 88_800.0,
            tp2 = 87_000.0,
            tp3 = 85_200.0,
            suggestedAmount = 0.03
        )
        marketRepo.onRefreshNow = { _ ->
            refreshGate.await()
            marketRepo.mutableRecommendation.value = loadedRec
            AppResult.Success(Unit)
        }

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 3))

            // While refresh is in flight: loading flag is active and immediate progress message was emitted
            assertTrue("Expected isApplyingBotPlan == true during in-flight refresh", vm.uiState.value.isApplyingBotPlan)
            val loadingMsg = effects.filterIsInstance<TradeUiEffect.ShowMessage>().firstOrNull()
            assertNotNull("Expected non-error loading progress message when rec is null", loadingMsg)
            assertFalse(loadingMsg!!.isError)
            assertEquals(listOf(false), marketRepo.refreshCalls.toList())

            // Duplicate tap while already loading must be ignored cleanly (no parallel duplicate refresh)
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 1))
            assertEquals(1, marketRepo.refreshCalls.size)

            // Complete refresh -> delivers ApplyPlanToTicket and resets isApplyingBotPlan
            refreshGate.complete(Unit)

            assertFalse("isApplyingBotPlan must reset to false after refresh finishes", vm.uiState.value.isApplyingBotPlan)
            val applied = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
            assertEquals("Expected refreshed plan to be applied to ticket", 1, applied.size)
            val eff = applied.single()
            assertEquals("BTC/USDT", eff.symbol)
            assertEquals(3, eff.tpTier)
            assertEquals(TradeSide.SHORT, eff.side)
            assertEquals(85_200.0, eff.takeProfit, 1e-6)
            assertEquals(91_200.0, eff.stopLoss, 1e-6)
            assertEquals(0.03, eff.amount, 1e-6)
            assertTrue(eff.isManualApply)
            assertEquals(TradeSide.SHORT, vm.uiState.value.selectedSide)
            assertEquals(3, vm.uiState.value.selectedTpTier)
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    // =========================================================================
    // 3. NULL RECOMMENDATION EVEN AFTER REFRESH -> EXPLICIT ERROR SNACKBAR
    // =========================================================================

    @Test
    fun applyBotPlanNow_whenRecommendationRemainsNullAfterRefresh_emitsExplicitErrorMessage() = withHarness {
        assertNull(marketRepo.recommendation.value)

        marketRepo.onRefreshNow = { _ ->
            AppResult.Failure(
                AppError.NetworkError(
                    technicalMessage = "HTTP 503",
                    userMessage = "Mất kết nối mạng"
                )
            )
        }

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 2))

            assertFalse("isApplyingBotPlan must reset to false even when refresh fails", vm.uiState.value.isApplyingBotPlan)
            assertEquals(
                "Should attempt non-forced refresh then forced OHLCV retry",
                listOf(false, true),
                marketRepo.refreshCalls.toList()
            )
            assertTrue(
                "Must NOT emit ApplyPlanToTicket when recommendation stays null",
                effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().isEmpty()
            )
            val errorMessages = effects.filterIsInstance<TradeUiEffect.ShowMessage>().filter { it.isError }
            assertEquals(
                "Must emit an explicit error ShowMessage(isError = true) instead of failing silently",
                1,
                errorMessages.size
            )
            assertTrue(
                "Error message should mention active symbol, got: ${errorMessages.single().message}",
                errorMessages.single().message.contains("BTC/USDT")
            )
            assertTrue(
                "Error message should include refresh failure detail, got: ${errorMessages.single().message}",
                errorMessages.single().message.contains("Mất kết nối mạng")
            )
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    // =========================================================================
    // 4. BUFFERED CHANNEL DELIVERY: ZERO DROPPED EFFECTS BEFORE COLLECTOR ATTACHES
    // =========================================================================

    @Test
    fun effectsChannel_emitsBeforeAnyCollectorSubscribes_deliversBufferedApplyPlanToTicket() = withHarness {
        val loadedRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            entry = 90_000.0,
            sl = 88_500.0,
            tp1 = 91_500.0,
            tp2 = 93_000.0,
            tp3 = 94_500.0,
            suggestedAmount = 0.06
        )
        marketRepo.mutableRecommendation.value = loadedRec

        // Emit BEFORE any collector subscribes to vm.effects!
        vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 3))

        val lateCollectedEffects = CopyOnWriteArrayList<TradeUiEffect>()
        val effectJob = collectorScope.launch {
            vm.effects.collect { lateCollectedEffects.add(it) }
        }
        try {
            val applied = lateCollectedEffects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
            assertEquals(
                "Channel(Channel.BUFFERED) MUST retain and deliver ApplyPlanToTicket to late-subscribing collector",
                1,
                applied.size
            )
            val eff = applied.single()
            assertEquals("BTC/USDT", eff.symbol)
            assertEquals(3, eff.tpTier)
            assertEquals(94_500.0, eff.takeProfit, 1e-6)
            assertTrue(eff.isManualApply)
        } finally {
            effectJob.cancel()
        }
    }

    // =========================================================================
    // 5. CROSS-FEATURE PLAN TRANSFER VIA AppNavigationBus.emit(OpenTrade(...))
    // =========================================================================

    @Test
    fun openTradeCommand_switchesSymbolWaitsForMatchingRecommendationAndConsumesPendingPlan() = withHarness {
        // Start on BTC/USDT with an existing BTC recommendation (stale for the incoming ETH command!)
        val staleBtcRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            entry = 90_000.0,
            sl = 88_000.0,
            tp1 = 92_000.0,
            tp2 = 94_000.0,
            tp3 = 96_000.0
        )
        marketRepo.mutableRecommendation.value = staleBtcRec

        val switchGate = CompletableDeferred<Unit>()
        marketRepo.onUpdateSettings = { symbol, timeframe, marketMode, leverage ->
            val cur = marketRepo.mutableSession.value
            val nextSym = symbol?.trim()?.uppercase(Locale.US)?.ifBlank { cur.activeSymbol } ?: cur.activeSymbol
            marketRepo.mutableSession.value = cur.copy(
                activeSymbol = nextSym,
                timeframe = timeframe ?: cur.timeframe,
                marketMode = marketMode ?: cur.marketMode,
                leverage = leverage ?: cur.leverage
            )
            // Wait to simulate async OHLCV analysis completing AFTER symbol switch starts
            switchGate.await()
            AppResult.Success(Unit)
        }

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val stateJob = collectorScope.launch { vm.uiState.collect {} }
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            navBus.emit(
                AppNavCommand.OpenTrade(
                    symbol = "ETH/USDT",
                    tpTier = 3,
                    autoFillPlan = true
                )
            )

            // 1. Pending nav command is consumed promptly and symbol switch started
            assertNull(
                "pendingTradePlan MUST be consumed once handled by TradeViewModel",
                navBus.pendingTradePlan.value
            )
            assertEquals("ETH/USDT", marketRepo.session.value.activeSymbol)
            assertEquals(3, vm.uiState.value.selectedTpTier)
            assertTrue(
                "Must NOT apply stale BTC/USDT recommendation while waiting for ETH/USDT",
                effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().isEmpty()
            )

            // 2. Another stale emission for BTC/USDT or SOL/USDT must still be ignored
            marketRepo.mutableRecommendation.value = sampleRec(
                symbol = "SOL/USDT",
                timeframe = "4h",
                entry = 180.0,
                sl = 172.0,
                tp1 = 188.0,
                tp2 = 196.0,
                tp3 = 204.0
            )
            assertTrue(
                "Must ignore non-matching symbol SOL/USDT while waiting for ETH/USDT",
                effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>().isEmpty()
            )

            // 3. Matching ETH/USDT recommendation arrives -> delivers ApplyPlanToTicket(tpTier = 3)
            val ethRec = sampleRec(
                symbol = "ETH/USDT",
                timeframe = "4h",
                side = TradeSide.SHORT,
                entry = 3_200.0,
                sl = 3_300.0,
                tp1 = 3_100.0,
                tp2 = 3_000.0,
                tp3 = 2_850.0,
                suggestedAmount = 0.75,
                marginRequired = 480.0
            )
            marketRepo.mutableRecommendation.value = ethRec
            switchGate.complete(Unit)

            val applied = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
            assertEquals(
                "Expected exactly 1 ApplyPlanToTicket once ETH/USDT recommendation arrives",
                1,
                applied.size
            )
            val eff = applied.single()
            assertEquals("ETH/USDT", eff.symbol)
            assertEquals(3, eff.tpTier)
            assertEquals(TradeSide.SHORT, eff.side)
            assertEquals(3_300.0, eff.stopLoss, 1e-6)
            assertEquals(2_850.0, eff.takeProfit, 1e-6)
            assertEquals(0.75, eff.amount, 1e-6)
            assertTrue(eff.isManualApply)
            assertEquals(TradeSide.SHORT, vm.uiState.value.selectedSide)
            assertEquals(3, vm.uiState.value.selectedTpTier)
        } finally {
            stateJob.cancel()
            effectJob.cancel()
        }
    }

    // =========================================================================
    // 6. REPEATED CLICKS ALWAYS EMIT (ZERO StateFlow DEDUPLICATION)
    // =========================================================================

    @Test
    fun applyBotPlanNow_repeatedIdenticalClicks_emitsApplyPlanToTicketEverySingleTime() = withHarness {
        val stableRec = sampleRec(
            symbol = "BTC/USDT",
            timeframe = "4h",
            side = TradeSide.LONG,
            entry = 90_000.0,
            sl = 88_000.0,
            tp1 = 92_000.0,
            tp2 = 94_000.0,
            tp3 = 96_000.0,
            suggestedAmount = 0.05
        )
        marketRepo.mutableRecommendation.value = stableRec

        val effects = CopyOnWriteArrayList<TradeUiEffect>()
        val effectJob = collectorScope.launch { vm.effects.collect { effects.add(it) } }
        try {
            val tapCount = 5
            repeat(tapCount) {
                vm.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = 2))
            }

            val applied = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
            assertEquals(
                "Every identical tap of ApplyBotPlanNow MUST emit a fresh ApplyPlanToTicket (never deduplicated)",
                tapCount,
                applied.size
            )
            assertTrue(applied.all { it.isManualApply && it.tpTier == 2 && it.symbol == "BTC/USDT" })
        } finally {
            effectJob.cancel()
        }
    }
}
