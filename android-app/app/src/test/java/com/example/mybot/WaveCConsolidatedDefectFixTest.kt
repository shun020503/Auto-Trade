package com.example.mybot

import android.content.ContextWrapper
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.notifications.TradeAlertEvent
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.QuantitativeSignalScorer
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.EntryFreshnessGuard
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.ExnessExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.settings.domain.ClearExchangeApiUseCase
import com.example.mybot.feature.settings.domain.CompleteOnboardingUseCase
import com.example.mybot.feature.settings.domain.SaveExchangeApiUseCase
import com.example.mybot.feature.settings.domain.VerifyExchangeApiUseCase
import com.example.mybot.feature.settings.presentation.SettingsViewModel
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wave C Consolidated Defect-Fix Regression Suite (Agent 7A):
 * Verifies every high-impact defect fixed across Tracks 1, 2, 4, 5, and 6.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WaveCConsolidatedDefectFixTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SingleDispatcher(private val d: CoroutineDispatcher) : DispatcherProvider {
        override val main: CoroutineDispatcher = d
        override val io: CoroutineDispatcher = d
        override val default: CoroutineDispatcher = d
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun offlineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()

    // =========================================================================
    // Track 1: UTC+7 Bar Rollover, chartKey Guard, MT5 Security & Vault Hygiene
    // =========================================================================

    @Test
    fun track1_chartHtml_usesUtcAlignedBarRolloverAndChartKeyStaleTickGuards() {
        val cacheField = TradingViewLightweightHtml::class.java.getDeclaredField("cachedJs").apply {
            isAccessible = true
        }
        val previousCached = cacheField.get(TradingViewLightweightHtml)
        val html = try {
            cacheField.set(TradingViewLightweightHtml, "window.LightweightCharts = {};")
            TradingViewLightweightHtml.buildHtml(ContextWrapper(null), "{}")
        } finally {
            cacheField.set(TradingViewLightweightHtml, previousCached)
        }
        assertTrue(
            "Bar rollover must subtract +25200 before floor and re-add +25200",
            html.contains("var utcNowSec = nowSec - 25200;") &&
                html.contains("var barTime = Math.floor(utcNowSec / tfSec) * tfSec + 25200;")
        )
        assertTrue(
            "quantSetFullData must clear livePriceLine and validate pendingLiveTick chartKey/nowSec",
            html.contains("function clearLivePriceLine()") &&
                html.contains("bufferedKeyOk") &&
                html.contains("bufferedFreshOk")
        )

        val nowMs = 1_735_000_000_000L
        val candles = listOf(
            Candle(nowMs - 14_400_000L, 90_000.0, 90_500.0, 89_800.0, 90_200.0, 100.0),
            Candle(nowMs, 90_200.0, 90_600.0, 90_100.0, 90_400.0, 120.0)
        )
        val chartKey = ChartStructureOverlayBuilder.buildChartKey("XAU/USD", "4h")
        assertEquals("XAU/USD|4h", chartKey)
        val tickJson = JSONObject(
            ChartStructureOverlayBuilder.buildLiveTickJson(
                candles = candles,
                livePrice = 90_450.0,
                recommendation = null,
                activePosition = null,
                timeframe = "4h",
                chartKey = chartKey
            )
        )
        assertEquals("XAU/USD|4h", tickJson.optString("chartKey"))
    }

    @Test
    fun track1_mt5AndExnessSecurity_rejectsPathTraversalAccountIdSanitizesSuffixAndBlocksUnknownBeforeBridge() = runBlocking {
        val networkHits = AtomicInteger(0)
        val client = offlineClient { chain ->
            networkHits.incrementAndGet()
            jsonResponse(chain.request(), 200, """{"bid":2650.0,"ask":2650.4}""")
        }
        val logger = DefaultAppLogger()
        val dispatchers = SingleDispatcher(Dispatchers.Unconfined)
        val analysis = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
        val exness = ExnessExchangeStrategy(mt5, client, dispatchers, logger, analysis)
        val validHexSeed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"

        // 1. Path traversal Exness accountId MUST be rejected with EXNESS_INVALID_ACCOUNT_ID and 0 HTTP calls
        val badVerify = exness.verifyCredentials(
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = "exn_key_123456", apiSecret = validHexSeed, exnessAccountId = "../admin")
        )
        assertTrue(badVerify is AppResult.Failure)
        assertEquals("EXNESS_INVALID_ACCOUNT_ID", badVerify.errorOrNull()?.errorCode)
        assertEquals(0, networkHits.get())

        // 2. Exness suffix sanitization strips path/query injection characters & traversal sequences
        assertEquals("mx1", mt5.sanitizeExnessSuffix("m/../?x=1"))
        assertEquals("XAUUSDm", mt5.resolveBrokerSymbol("XAU/USD", "m/?&"))

        // 3. Unknown non-MT5 symbol (incl. slashless CYSUSDT) rejected BEFORE hitting configured Bridge or Exness API
        mt5.configureLiveFeedBridge(
            bridgeUrl = "http://bridge.local:8080",
            exnessSuffix = "m"
        )
        val priceRes = mt5.fetchCurrentPrice("CYSUSDT", MarketMode.FUTURES)
        val candleRes = mt5.fetchCandles("CYSUSDT", "4h", 60, MarketMode.FUTURES)
        val orderRes = mt5.executeOrder(
            env = AccountEnv.MAINNET,
            creds = PlatformCredentials(mt5BridgeUrl = "http://bridge.local:8080"),
            symbol = "FAKECOIN",
            side = TradeSide.LONG,
            amount = 0.01,
            marketMode = MarketMode.FUTURES,
            leverage = 100,
            livePrice = 100.0,
            isClose = false
        )
        assertEquals("MT5_UNKNOWN_SYMBOL", priceRes.errorOrNull()?.errorCode)
        assertEquals("MT5_UNKNOWN_SYMBOL", candleRes.errorOrNull()?.errorCode)
        assertEquals("MT5_UNKNOWN_SYMBOL", orderRes.errorOrNull()?.errorCode)
        assertEquals("Unknown symbols must never hit MT5 Bridge over HTTP", 0, networkHits.get())

        // 4. ExnessExchangeStrategy.parseExnessCandlesResponse skips malformed bars with high <= 0 or low <= 0
        val badCandlesBody = """
            [
              {"time":"2026-01-01T00:00:00Z","open":2650.0,"high":0.0,"low":2645.0,"close":2652.0,"volume":10},
              {"time":"2026-01-01T01:00:00Z","open":2650.0,"high":2655.0,"low":-5.0,"close":2652.0,"volume":10},
              {"time":"2026-01-01T02:00:00Z","open":2650.0,"high":2656.0,"low":2648.0,"close":2654.0,"volume":12}
            ]
        """.trimIndent()
        val parsed = exness.parseExnessCandlesResponse(badCandlesBody)
        assertEquals(1, parsed.size)
        assertEquals(2654.0, parsed.single().close, 1e-6)
    }

    @Test
    fun track1_settingsRepo_neverPersistsRejectedExnessOrMt5BridgeCredsOntoEmptyVault() = runBlocking {
        val client = offlineClient { chain ->
            jsonResponse(chain.request(), 401, """{"code":1000,"error_message":"Unauthorized"}""")
        }
        val logger = DefaultAppLogger()
        val dispatchers = SingleDispatcher(Dispatchers.Unconfined)
        val analysis = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
        val exness = ExnessExchangeStrategy(mt5, client, dispatchers, logger, analysis)
        val registry = DefaultExchangeStrategyRegistry(listOf(binance, exness, mt5))
        val vault = CredentialVault.inMemory(logger)
        val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
        val validHexSeed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"

        assertFalse(vault.isConfigured(TradingPlatform.EXNESS, AccountEnv.MAINNET))
        val exnessRes = settingsRepo.saveAndActivateCredentials(
            platform = TradingPlatform.EXNESS,
            env = AccountEnv.MAINNET,
            creds = PlatformCredentials(
                apiKey = "bad_exn_key_401",
                apiSecret = validHexSeed,
                exnessAccountId = "10203040"
            ),
            activate = false
        )
        assertTrue(exnessRes is AppResult.Failure)
        assertFalse(
            "Rejected Exness Direct API credentials must NEVER be persisted onto an empty vault",
            vault.isConfigured(TradingPlatform.EXNESS, AccountEnv.MAINNET)
        )

        assertFalse(vault.isConfigured(TradingPlatform.MT5, AccountEnv.MAINNET))
        val mt5Res = settingsRepo.saveAndActivateCredentials(
            platform = TradingPlatform.MT5,
            env = AccountEnv.MAINNET,
            creds = PlatformCredentials(mt5BridgeUrl = "http://127.0.0.1:8787"),
            activate = false
        )
        assertTrue(mt5Res is AppResult.Failure)
        assertFalse(
            "Rejected MT5 Bridge credentials must NEVER be persisted onto an empty vault",
            vault.isConfigured(TradingPlatform.MT5, AccountEnv.MAINNET)
        )
    }

    // =========================================================================
    // Track 2: updatePositionTpSl Spike Guard, Confirm/Timeout Race, BE Labels
    // =========================================================================

    @Test
    fun track2_portfolioRepo_updateTpSlSpikeGuardConfirmIdempotencyAndDistinctBeLabels() = runTest {
        val tempDir = Files.createTempDirectory("wavec_portfolio_test").toFile()
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = SingleDispatcher(testDispatcher)
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val client = offlineClient { chain -> jsonResponse(chain.request(), 200, """{}""") }
            val logger = DefaultAppLogger()
            val analysis = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(File(tempDir, "state"), logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val navBus = DefaultAppNavigationBus()
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysis,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = navBus,
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            val pm = PositionManager(initialBalance = 10_000.0)
            val alerts = CopyOnWriteArrayList<TradeAlertEvent>()
            val portfolioRepo = DefaultPortfolioRepository(
                scope = scope,
                positionEngine = pm,
                strategyRegistry = registry,
                marketRepository = marketRepo,
                settingsRepository = settingsRepo,
                analysisEngine = analysis,
                stateStore = store,
                navigationBus = navBus,
                dispatchers = dispatchers,
                logger = logger
            ).apply {
                onTradeAlert = { alerts.add(it) }
            }

            val oldMs = System.currentTimeMillis() - 30_000L
            val pos = PositionItem(
                id = "pos_wavec_1",
                symbol = "CYS/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 100.0,
                entryPrice = 1.00,
                markPrice = 1.02,
                liqPrice = 0.80,
                stopLoss = 0.95,
                initialStopLoss = 0.95,
                tp1Price = 1.05,
                takeProfit = 1.15,
                tp3Price = 1.25,
                marginUsed = 20.0,
                notionalValue = 100.0,
                contractSize = 1.0,
                valuePerPoint = 1.0,
                quoteCurrency = "USDT",
                isLotUnit = false,
                entryTimestampMs = oldMs
            )
            pm.restoreState(10_000.0, 0.0, listOf(pos), emptyList())

            // 1. Corrupt $100.00 live price in marketRepo must NOT break updatePositionTpSl
            marketRepo.ingestRealtimePriceTick("CYS/USDT", 100.0, fromWebSocket = false)
            val editRes = portfolioRepo.updatePositionTpSl("pos_wavec_1", newSl = 0.96, newTp = 1.18)
            assertTrue("Spike-guarded updatePositionTpSl must succeed using safe markPrice", editRes is AppResult.Success)
            assertEquals(0.96, pm.getPositionById("pos_wavec_1")!!.stopLoss, 1e-6)

            // 2. Trigger TP1 -> confirm -> verify accurate CONFIRM_BE label & history entry
            alerts.clear()
            portfolioRepo.onLivePricesUpdated(mapOf("CYS/USDT" to 1.06))
            runCurrent()
            assertNotNull(portfolioRepo.pendingBreakevenPrompt.value)
            val confirmRes = portfolioRepo.confirmPendingBreakeven("pos_wavec_1")
            assertTrue(confirmRes is AppResult.Success)
            val confirmedPos = pm.getPositionById("pos_wavec_1")!!
            assertEquals("Auto-BE (Xác nhận)", confirmedPos.slHistory.last().stageLabel)
            assertEquals(1, alerts.filterIsInstance<TradeAlertEvent.StopLossMoved>().size)
            assertEquals(
                "Auto-BE (Xác nhận)",
                alerts.filterIsInstance<TradeAlertEvent.StopLossMoved>().single().stageLabel
            )

            // 3. Stale confirm after prompt is gone must be idempotent (no 2nd alert)
            val duplicateConfirm = portfolioRepo.confirmPendingBreakeven("pos_wavec_1")
            assertTrue(duplicateConfirm is AppResult.Success)
            assertEquals(1, alerts.filterIsInstance<TradeAlertEvent.StopLossMoved>().size)

            // 4. Separate position hitting 15s timeout gets AUTO_BE_TIMEOUT label in both alert & slHistory
            val pos2 = pos.copy(
                id = "pos_wavec_2",
                symbol = "ETH/USDT",
                entryPrice = 2000.0,
                markPrice = 2010.0,
                stopLoss = 1960.0,
                initialStopLoss = 1960.0,
                tp1Price = 2040.0,
                takeProfit = 2120.0
            )
            pm.restoreState(10_000.0, 0.0, listOf(pos2), emptyList())
            alerts.clear()
            portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 2045.0))
            runCurrent()
            advanceTimeBy(15_000L)
            runCurrent()
            val timedOutPos = pm.getPositionById("pos_wavec_2")!!
            assertEquals("Auto-BE (Hết 15s)", timedOutPos.slHistory.last().stageLabel)
            assertEquals("Auto-BE (Hết 15s)", alerts.filterIsInstance<TradeAlertEvent.StopLossMoved>().single().stageLabel)
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // Track 5: No WeakHashMap on IndicatorSnapshot, AutoTraderEngine & Freshness
    // =========================================================================

    @Test
    fun track5_snapshotDiagnosticsSurviveCopyAndAutoTraderRejectsZeroRrNanVolAndInvertedTp1() {
        val basePrice = 100.0
        val stepMs = 3_600_000L
        val startMs = 1_735_000_000_000L
        val candles = (0 until 75).map { i ->
            val p = basePrice + i * 0.4
            Candle(startMs + i * stepMs, p - 0.1, p + 0.3, p - 0.3, p, 1000.0)
        }.toMutableList()
        // Inject huge unclosed flash-wick on tail bar
        val last = candles.last()
        candles[candles.lastIndex] = last.copy(high = last.close + 15.0, low = last.close - 15.0)
        val enriched = IndicatorCalculator.enrich(candles)

        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, enriched.last().close)
        assertTrue("Flash wick flag must live directly on IndicatorSnapshot", snap.hasFlashWick)
        assertTrue("Flash wick ratio must be > 3.5", snap.liveFlashWickRatio > 3.5)

        // Copying the snapshot MUST preserve flash-wick diagnostics (WeakHashMap previously lost it!)
        val copied = snap.copy(currentPrice = snap.currentPrice + 0.01)
        assertTrue("Copied snapshot must preserve hasFlashWick", copied.hasFlashWick)
        assertEquals(snap.liveFlashWickRatio, copied.liveFlashWickRatio, 1e-9)

        // AutoTraderEngine: reject rrRatio <= 0, NaN volumeUsdt, and never let stablecoins crowd out majors
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val baseGoodRec = TradeRecommendation(
            symbol = "BTC/USDT",
            timeframe = "4h",
            marketMode = MarketMode.FUTURES,
            currentPrice = 90_000.0,
            trendStatus = "UPTREND",
            marketRegime = "TRENDING",
            recommendedSide = TradeSide.LONG,
            actionVerdict = "VÀO LỆNH",
            signalGrade = "A",
            confluenceScore = 82,
            winProbability = 74,
            isSpotDowntrend = false,
            isOverextended = false,
            entryType = "MARKET",
            recommendedEntry = 90_000.0,
            marketEntry = 90_000.0,
            pullbackEntry = 89_500.0,
            deepPullbackEntry = 89_000.0,
            entryZoneText = "90000",
            entryGuide = "Test",
            stopLoss = 88_000.0,
            slPct = 2.2,
            slReason = "ATR",
            tp1Price = 92_000.0,
            tp2Price = 94_000.0,
            tp3Price = 96_000.0,
            tp1Pct = 2.2,
            tp2Pct = 4.4,
            tp3Pct = 6.6,
            rrRatio = 2.0,
            tpStrategyGuide = "TP",
            suggestedAmount = 0.05,
            marginRequired = 900.0,
            maxLossUsd = 100.0,
            expectedProfitTp1 = 100.0,
            expectedProfitTp2 = 200.0,
            expectedProfitTp3 = 300.0,
            volumeUsdt = 500_000_000.0,
            atr = 1_000.0,
            ema21 = 89_800.0,
            rsi = 55.0,
            bbPctB = 0.55,
            generatedAtMs = System.currentTimeMillis()
        )
        val limitsProvider = { _: String, px: Double ->
            MarketLimits(
                minAmount = 0.001,
                minCost = 5.0,
                contractSize = 1.0,
                valuePerPoint = 1.0,
                marginPerUnit = px,
                isLotUnit = false
            )
        }
        val zeroRrEval = engine.evaluate(
            scannerResults = listOf(baseGoodRec.copy(rrRatio = 0.0)),
            openPositions = emptyList(),
            config = AutoBotConfig(),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = limitsProvider,
            autoEnabled = true
        )
        assertTrue("rrRatio == 0.0 must be rejected", zeroRrEval.ordersToOpen.isEmpty())

        val nanVolEval = engine.evaluate(
            scannerResults = listOf(baseGoodRec.copy(volumeUsdt = Double.NaN)),
            openPositions = emptyList(),
            config = AutoBotConfig(enforceLiquidityFilter = true),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = limitsProvider,
            autoEnabled = true
        )
        assertTrue("NaN volumeUsdt must be rejected", nanVolEval.ordersToOpen.isEmpty())

        val stableCrowdEval = engine.evaluate(
            scannerResults = listOf(
                baseGoodRec.copy(symbol = "USDC/USDT", autoRankScore = 99.0),
                baseGoodRec.copy(symbol = "BTC/USDT", autoRankScore = 80.0)
            ),
            openPositions = emptyList(),
            config = AutoBotConfig(maxCoins = 1),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = limitsProvider,
            autoEnabled = true
        )
        assertEquals(
            "Hard-excluded stablecoin must NOT crowd out eligible BTC/USDT under maxCoins=1",
            listOf("BTC/USDT"),
            stableCrowdEval.ordersToOpen.map { it.recommendation.symbol }
        )

        // EntryFreshnessGuard: reject tp1Price < 0.0 and tp1Price == tp2Price
        assertFalse(
            EntryFreshnessGuard.evaluateCandidateFreshness(
                rec = baseGoodRec.copy(tp1Price = -10.0),
                livePrice = 90_000.0
            ).isFresh
        )
        assertFalse(
            EntryFreshnessGuard.validateLiveExecutionPrice(
                baseGoodRec.copy(tp1Price = 94_000.0, tp2Price = 94_000.0),
                livePrice = 90_000.0
            ).isFresh
        )
    }

    // =========================================================================
    // Track 6: Reactive SettingsViewModel updatesLogEnabled & Version 5.8.0
    // =========================================================================

    @Test
    fun track6_settingsViewModel_reactivelyReflectsUpdatesLogEnabledFlagAndVersionIs580() = runBlocking {
        val tempDir = Files.createTempDirectory("wavec_settings_vm_test").toFile()
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val dispatchers = SingleDispatcher(mainDispatcher)
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val client = offlineClient { chain -> jsonResponse(chain.request(), 200, """{}""") }
            val logger = DefaultAppLogger()
            val analysis = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(File(tempDir, "state"), logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
            val navBus = DefaultAppNavigationBus()
            val marketRepo = DefaultMarketRepository(
                scope = scope,
                strategyRegistry = registry,
                analysisEngine = analysis,
                stateStore = store,
                settingsRepository = settingsRepo,
                navigationBus = navBus,
                httpClient = client,
                dispatchers = dispatchers,
                logger = logger
            )
            val flags = FeatureFlags(FeatureFlagConfig())
            val vm = SettingsViewModel(
                marketRepository = marketRepo,
                settingsRepository = settingsRepo,
                featureFlags = flags,
                verifyExchangeApiUseCase = VerifyExchangeApiUseCase(settingsRepo),
                saveExchangeApiUseCase = SaveExchangeApiUseCase(settingsRepo),
                clearExchangeApiUseCase = ClearExchangeApiUseCase(settingsRepo),
                completeOnboardingUseCase = CompleteOnboardingUseCase(settingsRepo),
                logger = logger
            )

            val job = scope.launch { vm.uiState.collect {} }
            try {
                assertTrue("updatesLogEnabled defaults to true", vm.uiState.value.updatesLogEnabled)
                flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, false)
                assertFalse("updatesLogEnabled must update reactively to false", vm.uiState.value.updatesLogEnabled)
                flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, true)
                assertTrue("updatesLogEnabled must update reactively back to true", vm.uiState.value.updatesLogEnabled)
            } finally {
                job.cancel()
            }

            // Verify app version bump to v5.9.0 (versionCode = 60)
            val cwd = File(System.getProperty("user.dir") ?: ".")
            val gradleFile = listOf(File(cwd, "build.gradle.kts"), File(cwd, "app/build.gradle.kts"))
                .first { it.exists() }
            val gradleText = gradleFile.readText()
            assertTrue(gradleText.contains("versionCode = 60"))
            assertTrue(gradleText.contains("""versionName = "5.9.0-apexquant""""))
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }
}
