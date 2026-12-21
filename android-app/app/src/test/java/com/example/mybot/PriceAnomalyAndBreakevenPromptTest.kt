package com.example.mybot

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.BreakevenPromptCoordinator
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PendingBreakevenRequest
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.notifications.TradeAlertEvent
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Exhaustive unit, virtual-time coroutine, integration, and static-audit test suite for Track 2:
 * 1. Phantom `$100.00` price spike guard (`PositionManager.isAnomalousSingleTickPrice` +
 *    Screenshot #2 reproduction for `CYS/USDT` & `BTW/USDT` + `DefaultPortfolioRepository` guards).
 * 2. 15-second Auto-Breakeven confirmation coordinator (`BreakevenPromptCoordinator`) race
 *    safety, FIFO queueing, confirm/decline/timeout idempotency, and position-close cancellation.
 * 3. `DefaultPortfolioRepository` foreground prompt vs. background immediate Auto-BE, exchange
 *    `STOP_MARKET` sync on timeout/confirm, decline persistence, and manual SL/BE non-blocking.
 * 4. `MainActivity.kt` static audit for dialog lifecycle safety, zero `feature.*` imports,
 *    and countdown formatting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PriceAnomalyAndBreakevenPromptTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class SingleDispatcherProvider(
        private val dispatcher: CoroutineDispatcher
    ) : DispatcherProvider {
        override val main: CoroutineDispatcher = dispatcher
        override val io: CoroutineDispatcher = dispatcher
        override val default: CoroutineDispatcher = dispatcher
    }

    private data class PortfolioStack(
        val tempDir: File,
        val client: OkHttpClient,
        val scope: CoroutineScope,
        val logger: DefaultAppLogger,
        val navBus: DefaultAppNavigationBus,
        val store: BotStateStore,
        val settingsRepo: DefaultSettingsRepository,
        val positionManager: PositionManager,
        val marketRepo: DefaultMarketRepository,
        val portfolioRepo: DefaultPortfolioRepository,
        val capturedAlerts: CopyOnWriteArrayList<TradeAlertEvent>
    ) {
        fun close() {
            marketRepo.stopRealtimeLoops()
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun buildOfflineStack(
        scope: CoroutineScope? = null,
        dispatchers: DispatcherProvider = SingleDispatcherProvider(Dispatchers.Unconfined),
        interceptor: Interceptor = Interceptor { chain ->
            throw IOException("Offline test blocks network: ${chain.request().url}")
        }
    ): PortfolioStack {
        val tempDir = Files.createTempDirectory("mybot_track2_test").toFile()
        val client = OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()
        val effectiveScope = scope ?: CoroutineScope(SupervisorJob() + dispatchers.io)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
        val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
        val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
        val marketRepo = DefaultMarketRepository(
            scope = effectiveScope,
            strategyRegistry = registry,
            analysisEngine = analysisEngine,
            stateStore = store,
            settingsRepository = settingsRepo,
            navigationBus = navBus,
            httpClient = client,
            dispatchers = dispatchers,
            logger = logger
        )
        val pm = PositionManager(initialBalance = 10_000.0)
        val portfolioRepo = DefaultPortfolioRepository(
            scope = effectiveScope,
            positionEngine = pm,
            strategyRegistry = registry,
            marketRepository = marketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )
        val alerts = CopyOnWriteArrayList<TradeAlertEvent>()
        portfolioRepo.onTradeAlert = { ev -> alerts.add(ev) }
        return PortfolioStack(
            tempDir = tempDir,
            client = client,
            scope = effectiveScope,
            logger = logger,
            navBus = navBus,
            store = store,
            settingsRepo = settingsRepo,
            positionManager = pm,
            marketRepo = marketRepo,
            portfolioRepo = portfolioRepo,
            capturedAlerts = alerts
        )
    }

    private fun seedPosition(
        id: String,
        symbol: String,
        side: TradeSide,
        entryPrice: Double,
        markPrice: Double = entryPrice,
        stopLoss: Double,
        tp1Price: Double,
        takeProfit: Double,
        leverage: Int = 10,
        amount: Double = 100.0,
        marginUsed: Double = (entryPrice * amount) / leverage,
        entryTimestampMs: Long = 10_000L,
        breakevenActivated: Boolean = false,
        breakevenPromptDeclined: Boolean = false,
        entryOrderId: String = "ORD_$id"
    ): PositionItem = PositionItem(
        id = id,
        symbol = symbol,
        side = side,
        marketMode = MarketMode.FUTURES,
        leverage = leverage,
        amount = amount,
        entryPrice = entryPrice,
        markPrice = markPrice,
        liqPrice = if (side == TradeSide.LONG) entryPrice * 0.9 else entryPrice * 1.1,
        stopLoss = stopLoss,
        initialStopLoss = stopLoss,
        tp1Price = tp1Price,
        takeProfit = takeProfit,
        tp3Price = if (side == TradeSide.LONG) takeProfit * 1.05 else takeProfit * 0.95,
        marginUsed = marginUsed,
        notionalValue = entryPrice * amount,
        entryTimestampMs = entryTimestampMs,
        entryTimeframe = "4h",
        breakevenActivated = breakevenActivated,
        breakevenPromptDeclined = breakevenPromptDeclined,
        entryOrderId = entryOrderId
    )

    private fun sampleBeRequest(
        positionId: String,
        symbol: String = "ETH/USDT",
        side: TradeSide = TradeSide.LONG,
        entryPrice: Double = 1_000.0,
        currentSl: Double = 980.0,
        triggerPrice: Double = 1_022.0,
        createdAtMs: Long = 100_000L,
        expiresAtMs: Long = 115_000L,
        timeoutSeconds: Int = 15
    ): PendingBreakevenRequest = PendingBreakevenRequest(
        positionId = positionId,
        symbol = symbol,
        side = side,
        entryPrice = entryPrice,
        currentStopLoss = currentSl,
        proposedBreakevenSl = entryPrice,
        triggerPrice = triggerPrice,
        currentR = 1.1,
        createdAtMs = createdAtMs,
        expiresAtMs = expiresAtMs,
        timeoutSeconds = timeoutSeconds
    )

    private fun buildRisingCandles(entry: Double): List<Candle> {
        val raw = ArrayList<Candle>(80)
        var price = entry - 20.0
        for (i in 0 until 80) {
            val step = when {
                i in 66..68 -> -1.5
                i == 69 -> -2.0
                i in 70..79 -> 2.8
                else -> 0.55
            }
            val open = price
            val close = price + step
            val high = max(open, close) + 1.2
            val low = min(open, close) - 1.0
            raw.add(
                Candle(
                    timestampMs = 1_700_000_000_000L + i * 3_600_000L,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = 1_200.0
                )
            )
            price = close
        }
        return IndicatorCalculator.enrich(raw)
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

    // =========================================================================
    // 1. Phantom $100.00 Price Spike Guard (Screenshot #2 Exact Reproduction)
    // =========================================================================

    @Test
    fun screenshot2Repro_cysLongAndBtwShort_phantom100TickIsCompletelyRejected() {
        val pm = PositionManager(initialBalance = 1_000.0)
        // Exact Screenshot #2 positions:
        // CYS/USDT LONG 10x @ 0.04409 (approx ~400 USDT notional -> ~9,072 coins -> $100 tick would fabricate +$906k or +$39,249 equity!)
        val cysLong = seedPosition(
            id = "pos_cys",
            symbol = "CYS/USDT",
            side = TradeSide.LONG,
            entryPrice = 0.04409,
            markPrice = 0.04420,
            stopLoss = 0.04200,
            tp1Price = 0.04650,
            takeProfit = 0.04900,
            leverage = 10,
            amount = 392.65, // at $100 -> ~+$39,249 fake profit!
            marginUsed = 1.73,
            entryTimestampMs = 1_000L
        )
        // BTW/USDT SHORT 10x @ 1.8144 ($100 tick would falsely hit SL at 1.90!)
        val btwShort = seedPosition(
            id = "pos_btw",
            symbol = "BTW/USDT",
            side = TradeSide.SHORT,
            entryPrice = 1.8144,
            markPrice = 1.8100,
            stopLoss = 1.9000,
            tp1Price = 1.7200,
            takeProfit = 1.6500,
            leverage = 10,
            amount = 50.0,
            marginUsed = 9.072,
            entryTimestampMs = 1_000L
        )
        pm.restoreState(
            balance = 1_000.0,
            realizedPnl = 0.0,
            restoredPositions = listOf(cysLong, btwShort),
            restoredHistory = emptyList()
        )

        val corruptTicks = mapOf("CYS/USDT" to 100.0, "BTW/USDT" to 100.0)
        assertTrue(PositionManager.isAnomalousSingleTickPrice(cysLong, 100.0))
        assertTrue(PositionManager.isAnomalousSingleTickPrice(btwShort, 100.0))

        // 1. checkSlTpAndAutoBreakeven MUST reject $100.00 completely -> zero fake TP/SL/BE events
        val events = pm.checkSlTpAndAutoBreakeven(
            pricesBySymbol = corruptTicks,
            nowMs = 30_000L,
            deferBreakevenToPrompt = true
        )
        assertTrue("Phantom \$100 tick must emit ZERO monitor events, got: $events", events.isEmpty())
        assertEquals("Both positions must remain open", 2, pm.snapshotPositions().size)
        assertTrue("No fake trade history may be recorded", pm.snapshotHistory().isEmpty())

        // 2. markPrice must NEVER be corrupted to 100.00
        val cysAfter = pm.getPositionById("pos_cys")!!
        val btwAfter = pm.getPositionById("pos_btw")!!
        assertEquals(0.04420, cysAfter.markPrice, 1e-9)
        assertEquals(1.8100, btwAfter.markPrice, 1e-9)
        assertFalse(cysAfter.breakevenActivated)
        assertFalse(btwAfter.breakevenActivated)

        // 3. buildAccountSummary MUST ignore corrupt $100.00 map and use last valid markPrice (no fake +$39,249 equity!)
        val summary = pm.buildAccountSummary(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.TESTNET,
            pricesBySymbol = corruptTicks
        )
        val expectedPnl = cysAfter.unrealizedPnl(0.04420) + btwAfter.unrealizedPnl(1.8100)
        assertEquals(expectedPnl, summary.unrealizedPnl, 1e-6)
        assertEquals(1_000.0 + expectedPnl, summary.totalEquity, 1e-6)
        assertTrue("Equity must NOT explode to fake +\$39,249: ${summary.totalEquity}", summary.totalEquity < 1_010.0)

        // 4. closeAllPositions with corrupt $100.00 map MUST fall back to safe markPrice (never settle at $100.00!)
        val closed = pm.closeAllPositions(pricesBySymbol = corruptTicks, reason = "Emergency close", nowMs = 35_000L)
        assertEquals(2, closed.size)
        val cysHist = closed.first { it.first.id == "pos_cys" }.second
        val btwHist = closed.first { it.first.id == "pos_btw" }.second
        assertEquals(0.04420, cysHist.exitPrice, 1e-9)
        assertEquals(1.8100, btwHist.exitPrice, 1e-9)
        assertTrue("Settled PnL must be realistic (< \$5), got ${cysHist.pnlUsd}", kotlin.math.abs(cysHist.pnlUsd) < 5.0)
    }

    @Test
    fun isAnomalousSingleTickPrice_exhaustiveEdgeCasesAndBoundaryRatios() {
        val pos = seedPosition(
            id = "pos_edge",
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            markPrice = 100.0,
            stopLoss = 95.0,
            tp1Price = 105.0,
            takeProfit = 110.0
        )

        // Invalid / non-finite / non-positive prices MUST be rejected
        assertTrue("NaN must be anomalous", PositionManager.isAnomalousSingleTickPrice(pos, Double.NaN))
        assertTrue("+Infinity must be anomalous", PositionManager.isAnomalousSingleTickPrice(pos, Double.POSITIVE_INFINITY))
        assertTrue("-Infinity must be anomalous", PositionManager.isAnomalousSingleTickPrice(pos, Double.NEGATIVE_INFINITY))
        assertTrue("-1.0 must be anomalous", PositionManager.isAnomalousSingleTickPrice(pos, -1.0))
        assertTrue("0.0 must be anomalous", PositionManager.isAnomalousSingleTickPrice(pos, 0.0))

        // Exact upper ratio boundary: 3.0x allowed, 3.01x rejected
        assertFalse("3.0x exact boundary should be allowed", PositionManager.isAnomalousSingleTickPrice(pos, 300.0))
        assertTrue("3.01x above upper bound must be rejected", PositionManager.isAnomalousSingleTickPrice(pos, 301.0))

        // Exact lower ratio boundary: 0.34x allowed (> 1/3), 0.32x rejected (< 1/3)
        assertFalse("0.34x above 1/3 lower bound should be allowed", PositionManager.isAnomalousSingleTickPrice(pos, 34.0))
        assertTrue("0.32x below 1/3 lower bound must be rejected", PositionManager.isAnomalousSingleTickPrice(pos, 32.0))
        assertFalse("1.0x exact mark price should be allowed", PositionManager.isAnomalousSingleTickPrice(pos, 100.0))

        // Fallback to entryPrice when markPrice == 0.0 (or NaN / negative)
        val zeroMarkPos = pos.copy(markPrice = 0.0, entryPrice = 2.0)
        assertFalse("markPrice=0 fallback to entryPrice=2.0 allows 6.0 (3.0x)", PositionManager.isAnomalousSingleTickPrice(zeroMarkPos, 6.0))
        assertTrue("markPrice=0 fallback to entryPrice=2.0 rejects 6.02 (3.01x)", PositionManager.isAnomalousSingleTickPrice(zeroMarkPos, 6.02))
        assertFalse("markPrice=0 fallback to entryPrice=2.0 allows 0.68 (0.34x)", PositionManager.isAnomalousSingleTickPrice(zeroMarkPos, 0.68))
        assertTrue("markPrice=0 fallback to entryPrice=2.0 rejects 0.64 (0.32x)", PositionManager.isAnomalousSingleTickPrice(zeroMarkPos, 0.64))
        assertTrue("markPrice=0 fallback to entryPrice=2.0 rejects phantom 100.0", PositionManager.isAnomalousSingleTickPrice(zeroMarkPos, 100.0))

        // Both markPrice <= 0 and entryPrice <= 0 -> always reject
        val brokenRefPos = pos.copy(markPrice = 0.0, entryPrice = 0.0)
        assertTrue("Zero mark & zero entry must always reject", PositionManager.isAnomalousSingleTickPrice(brokenRefPos, 10.0))
    }

    @Test
    fun positionManager_applyTrailingStop_rejectsAnomalousLivePrice() {
        val pm = PositionManager(initialBalance = 10_000.0)
        val cys = seedPosition(
            id = "pos_cys_trail",
            symbol = "CYS/USDT",
            side = TradeSide.LONG,
            entryPrice = 0.04409,
            markPrice = 0.04420,
            stopLoss = 0.04200,
            tp1Price = 0.04650,
            takeProfit = 0.04900,
            entryTimestampMs = 1_000L
        )
        pm.restoreState(10_000.0, 0.0, listOf(cys), emptyList())

        val res = pm.applyTrailingStop(
            positionId = "pos_cys_trail",
            newStopLoss = 0.04450,
            stageLabel = "Swing Structure",
            reasonVi = "Test spike guard",
            livePrice = 100.0,
            nowMs = 30_000L
        )
        assertTrue("applyTrailingStop must fail on anomalous livePrice 100.0", res is AppResult.Failure)
        assertEquals(0.04200, pm.getPositionById("pos_cys_trail")!!.stopLoss, 1e-9)
        assertEquals(0.04420, pm.getPositionById("pos_cys_trail")!!.markPrice, 1e-9)
    }

    @Test
    fun defaultPortfolioRepository_onLivePricesUpdated_ignoresCorrupt100TickForCysAndBtw() {
        val stack = buildOfflineStack()
        try {
            val oldMs = System.currentTimeMillis() - 30_000L
            val cys = seedPosition(
                id = "pos_repo_cys",
                symbol = "CYS/USDT",
                side = TradeSide.LONG,
                entryPrice = 0.04409,
                markPrice = 0.04420,
                stopLoss = 0.04200,
                tp1Price = 0.04650,
                takeProfit = 0.04900,
                leverage = 10,
                amount = 392.65,
                entryTimestampMs = oldMs
            )
            val btw = seedPosition(
                id = "pos_repo_btw",
                symbol = "BTW/USDT",
                side = TradeSide.SHORT,
                entryPrice = 1.8144,
                markPrice = 1.8100,
                stopLoss = 1.9000,
                tp1Price = 1.7200,
                takeProfit = 1.6500,
                leverage = 10,
                amount = 50.0,
                entryTimestampMs = oldMs
            )
            stack.positionManager.restoreState(1_000.0, 0.0, listOf(cys, btw), emptyList())

            val msgs = stack.portfolioRepo.onLivePricesUpdated(
                mapOf("CYS/USDT" to 100.0, "BTW/USDT" to 100.0)
            )
            assertTrue("Corrupt 100.0 ticks must emit zero monitor messages", msgs.isEmpty())
            assertTrue("Corrupt 100.0 ticks must emit zero trade alerts", stack.capturedAlerts.isEmpty())
            assertNull("Corrupt 100.0 ticks must NOT open a BE prompt", stack.portfolioRepo.pendingBreakevenPrompt.value)
            assertEquals(2, stack.portfolioRepo.positions.value.size)
            assertTrue(
                "Account equity must stay near \$1,000, got ${stack.portfolioRepo.accountSummary.value.totalEquity}",
                stack.portfolioRepo.accountSummary.value.totalEquity in 990.0..1_010.0
            )
        } finally {
            stack.close()
        }
    }

    // =========================================================================
    // 2. BreakevenPromptCoordinator — Virtual-Time, Concurrency & Queueing Tests
    // =========================================================================

    @Test
    fun coordinator_timeoutExecutesAutoBeExactlyOnceAndClearsActivePrompt() = runTest {
        val executed = mutableListOf<PendingBreakevenRequest>()
        val coordinator = BreakevenPromptCoordinator(
            scope = this,
            timeoutMs = 15_000L,
            onAutoExecute = { executed.add(it) },
            nowMsProvider = { testScheduler.currentTime }
        )

        val req = sampleBeRequest("pos_1", createdAtMs = 0L, expiresAtMs = 15_000L)
        assertTrue(coordinator.enqueue(req))
        assertEquals("pos_1", coordinator.activePrompt.value?.positionId)
        assertTrue(coordinator.isPending("pos_1"))
        assertEquals(1, coordinator.pendingCount())

        // Duplicate enqueue for same positionId MUST be ignored
        assertFalse("Duplicate enqueue must be rejected", coordinator.enqueue(req))
        assertEquals(1, coordinator.pendingCount())

        // Just before 15s -> still active, not executed
        advanceTimeBy(14_999L)
        runCurrent()
        assertTrue("Must not auto-execute before 15s", executed.isEmpty())
        assertEquals("pos_1", coordinator.activePrompt.value?.positionId)

        // Crossing 15s -> executes ONCE and clears activePrompt
        advanceTimeBy(1L)
        runCurrent()
        assertEquals("Must auto-execute exactly once at 15s", 1, executed.size)
        assertEquals("pos_1", executed[0].positionId)
        assertNull("activePrompt must be cleared after expiry", coordinator.activePrompt.value)
        assertFalse(coordinator.isPending("pos_1"))
        assertEquals(0, coordinator.pendingCount())

        // Late confirm after timeout MUST return null (idempotent, never double-acts)
        assertNull("Late confirm after timeout must return null", coordinator.confirm("pos_1"))
    }

    @Test
    fun coordinator_confirmAndDeclineBeforeTimeout_cancelTimerAndNeverAutoExecute() = runTest {
        val executed = mutableListOf<PendingBreakevenRequest>()
        val coordinator = BreakevenPromptCoordinator(
            scope = this,
            timeoutMs = 15_000L,
            onAutoExecute = { executed.add(it) },
            nowMsProvider = { testScheduler.currentTime }
        )

        // Confirm at 5s
        assertTrue(coordinator.enqueue(sampleBeRequest("pos_confirm")))
        advanceTimeBy(5_000L)
        runCurrent()
        val confirmed = coordinator.confirm("pos_confirm")
        assertNotNull(confirmed)
        assertEquals("pos_confirm", confirmed!!.positionId)
        assertNull(coordinator.activePrompt.value)
        // Second confirm is idempotent null
        assertNull(coordinator.confirm("pos_confirm"))

        // Decline at 3s
        assertTrue(coordinator.enqueue(sampleBeRequest("pos_decline")))
        advanceTimeBy(3_000L)
        runCurrent()
        val declined = coordinator.decline("pos_decline")
        assertNotNull(declined)
        assertEquals("pos_decline", declined!!.positionId)
        assertNull(coordinator.activePrompt.value)

        // Advance well past 15s -> ZERO auto-executions
        advanceTimeBy(30_000L)
        runCurrent()
        assertTrue("Confirmed/declined prompts must NEVER auto-execute on timer", executed.isEmpty())
    }

    @Test
    fun coordinator_raceBetweenConfirmAndTimeout_isStrictlyAtMostOnce() {
        val executor = Executors.newFixedThreadPool(2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Stress-test 25 iterations where confirm() races directly against a short 40ms timeout
            for (iter in 0 until 25) {
                val autoCount = AtomicInteger(0)
                val confirmCount = AtomicInteger(0)
                val coordinator = BreakevenPromptCoordinator(
                    scope = scope,
                    timeoutMs = 35L,
                    onAutoExecute = { autoCount.incrementAndGet() },
                    dispatcher = Dispatchers.Default
                )
                val posId = "race_pos_$iter"
                assertTrue(coordinator.enqueue(sampleBeRequest(posId, createdAtMs = 0L, expiresAtMs = 0L)))

                // Sleep near the exact expiry boundary and fire confirm() from a worker thread
                Thread.sleep(33L)
                val latch = CountDownLatch(1)
                executor.submit {
                    if (coordinator.confirm(posId) != null) {
                        confirmCount.incrementAndGet()
                    }
                    latch.countDown()
                }
                assertTrue(latch.await(2, TimeUnit.SECONDS))
                Thread.sleep(45L) // Let any pending timer coroutine settle

                val totalActions = autoCount.get() + confirmCount.get()
                assertEquals(
                    "Iteration $iter: confirm (${confirmCount.get()}) + autoExecute (${autoCount.get()}) MUST equal exactly 1 (never 0 or 2!)",
                    1,
                    totalActions
                )
                assertNull(coordinator.activePrompt.value)
            }
        } finally {
            scope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun coordinator_twoPositionsHittingBeSameTick_queuesSecondAndPromotesWithFresh15sWindow() = runTest {
        val executed = mutableListOf<PendingBreakevenRequest>()
        val fakeClock = AtomicLong(1_000_000L)
        val coordinator = BreakevenPromptCoordinator(
            scope = this,
            timeoutMs = 15_000L,
            onAutoExecute = { executed.add(it) },
            nowMsProvider = { fakeClock.get() }
        )

        // Both hit BE on the exact same tick at t = 1_000_000ms
        val req1 = sampleBeRequest("pos_A", symbol = "BTC/USDT", createdAtMs = 1_000_000L, expiresAtMs = 1_015_000L)
        val req2 = sampleBeRequest("pos_B", symbol = "ETH/USDT", createdAtMs = 1_000_000L, expiresAtMs = 1_015_000L)
        assertTrue(coordinator.enqueue(req1))
        assertTrue(coordinator.enqueue(req2))

        assertEquals("pos_A", coordinator.activePrompt.value?.positionId)
        assertEquals(2, coordinator.pendingCount())
        assertTrue(coordinator.isPending("pos_A"))
        assertTrue(coordinator.isPending("pos_B"))

        // After 10s, user confirms #1 -> #2 MUST be promoted immediately with a FRESH 15s window!
        advanceTimeBy(10_000L)
        fakeClock.set(1_010_000L)
        runCurrent()
        assertNotNull(coordinator.confirm("pos_A"))

        val promoted = coordinator.activePrompt.value
        assertNotNull("Second queued prompt must promote immediately", promoted)
        assertEquals("pos_B", promoted!!.positionId)
        assertEquals("Promoted prompt must reset createdAtMs to promotion time", 1_010_000L, promoted.createdAtMs)
        assertEquals("Promoted prompt must get a FULL fresh 15s expiresAtMs", 1_025_000L, promoted.expiresAtMs)
        assertEquals(15, promoted.timeoutSeconds)
        assertEquals(1, coordinator.pendingCount())

        // 14s later (t = 24s total) -> #2 MUST still be active (fresh 15s window, NOT expired at original 15s!)
        advanceTimeBy(14_000L)
        runCurrent()
        assertTrue("Promoted prompt #2 must NOT expire before its own 15s window", executed.isEmpty())
        assertEquals("pos_B", coordinator.activePrompt.value?.positionId)

        // 1 more second (full 15s after promotion) -> #2 auto-executes!
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, executed.size)
        assertEquals("pos_B", executed[0].positionId)
        assertNull(coordinator.activePrompt.value)
    }

    @Test
    fun coordinator_cancelForPositionDuring15sWindow_cancelsActiveOrQueuedAndPromotesNext() = runTest {
        val executed = mutableListOf<PendingBreakevenRequest>()
        val coordinator = BreakevenPromptCoordinator(
            scope = this,
            timeoutMs = 15_000L,
            onAutoExecute = { executed.add(it) },
            nowMsProvider = { testScheduler.currentTime }
        )

        coordinator.enqueue(sampleBeRequest("pos_1", createdAtMs = 0L, expiresAtMs = 15_000L))
        coordinator.enqueue(sampleBeRequest("pos_2", createdAtMs = 0L, expiresAtMs = 15_000L))
        coordinator.enqueue(sampleBeRequest("pos_3", createdAtMs = 0L, expiresAtMs = 15_000L))

        // Cancel queued #2 -> #1 stays active, #3 remains queued
        assertTrue(coordinator.cancelForPosition("pos_2"))
        assertEquals("pos_1", coordinator.activePrompt.value?.positionId)
        assertFalse(coordinator.isPending("pos_2"))
        assertEquals(2, coordinator.pendingCount())

        // Cancel active #1 at t = 4s -> immediately dismisses #1 and promotes #3
        advanceTimeBy(4_000L)
        runCurrent()
        assertTrue(coordinator.cancelForPosition("pos_1"))
        assertEquals("pos_3", coordinator.activePrompt.value?.positionId)
        assertFalse(coordinator.isPending("pos_1"))

        // Advance 15s -> ONLY #3 auto-executes
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(listOf("pos_3"), executed.map { it.positionId })
    }

    // =========================================================================
    // 3. Repository Integration: 15s Timeout, Decline Suppression, Close Cancel
    // =========================================================================

    @Test
    fun repository_15sTimeout_autoExecutesBe_syncsExchangeStop_emitsAlertAndClearsPrompt() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = SingleDispatcherProvider(testDispatcher)
        val repoScope = CoroutineScope(SupervisorJob() + testDispatcher)

        val exchangeInfoBody = """
            {
              "symbols": [
                {
                  "symbol": "ETHUSDT",
                  "filters": [
                    {"filterType": "PRICE_FILTER", "minPrice": "0.01", "maxPrice": "1000000", "tickSize": "0.01"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MARKET_LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                }
              ]
            }
        """.trimIndent()
        val stopSyncPrices = CopyOnWriteArrayList<String>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                    jsonResponse(req, 200, """{"orderId":9001,"status":"CANCELED"}""")
                path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                    if (req.url.queryParameter("type") == "STOP_MARKET") {
                        stopSyncPrices.add(req.url.queryParameter("stopPrice").orEmpty())
                    }
                    jsonResponse(req, 200, """{"orderId":9002,"status":"NEW"}""")
                }
                else -> jsonResponse(req, 200, """{}""")
            }
        }

        val creds = PlatformCredentials(apiKey = "test_key_be", apiSecret = "test_secret_be")
        val stack = buildOfflineStack(
            scope = repoScope,
            dispatchers = dispatchers,
            interceptor = interceptor
        )
        try {
            // Configure live Binance Testnet credentials so exchange STOP_MARKET sync is active
            stack.settingsRepo.saveAndActivateCredentials(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.TESTNET,
                creds = creds,
                activate = false
            )
            stack.portfolioRepo.onCredentialsChanged(TradingPlatform.BINANCE, AccountEnv.TESTNET)

            val oldMs = System.currentTimeMillis() - 30_000L
            val ethPos = seedPosition(
                id = "pos_timeout_be",
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                entryPrice = 2_000.0,
                markPrice = 2_005.0,
                stopLoss = 1_960.0,
                tp1Price = 2_040.0,
                takeProfit = 2_120.0,
                leverage = 5,
                amount = 0.5,
                entryTimestampMs = oldMs,
                entryOrderId = "EXCH_ORD_1"
            ).copy(exchangeStopOrderId = "9001", syncedFromExchange = true)

            // Seed directly into the currently active scope via BotStateStore + loadSession
            stack.store.updateState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                AccountScopeKey.from(TradingPlatform.BINANCE, AccountEnv.TESTNET, creds).accountId
            ) { prev ->
                prev.copy(positions = listOf(ethPos))
            }
            stack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            stack.capturedAlerts.clear()

            // Cross TP1 (2_040.0) in foreground -> emits pendingBreakevenPrompt, does NOT move SL yet
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 2_045.0))
            runCurrent()
            val prompt = stack.portfolioRepo.pendingBreakevenPrompt.value
            assertNotNull("TP1 hit must emit pendingBreakevenPrompt", prompt)
            assertEquals("pos_timeout_be", prompt!!.positionId)
            assertEquals(1_960.0, stack.portfolioRepo.positions.value.single().stopLoss, 1e-6)
            assertTrue("No StopLossMoved alert before 15s timeout", stack.capturedAlerts.isEmpty())

            // Advance virtual time to 15s -> automatic BE execution fires!
            advanceTimeBy(15_000L)
            runCurrent()

            assertNull("activePrompt must clear after 15s auto-execute", stack.portfolioRepo.pendingBreakevenPrompt.value)
            val updated = stack.portfolioRepo.positions.value.single()
            assertEquals("SL must move to entryPrice on 15s timeout", 2_000.0, updated.stopLoss, 1e-6)
            assertTrue("breakevenActivated must become true", updated.breakevenActivated)

            // TradeAlertEvent.StopLossMoved emitted ONCE with Auto-BE label
            assertEquals(1, stack.capturedAlerts.size)
            val slAlert = stack.capturedAlerts.single() as TradeAlertEvent.StopLossMoved
            assertEquals("ETH/USDT", slAlert.symbol)
            assertEquals(1_960.0, slAlert.oldStopLoss, 1e-6)
            assertEquals(2_000.0, slAlert.newStopLoss, 1e-6)
            assertTrue("Timeout alert must carry Auto-BE stageLabel, got ${slAlert.stageLabel}", slAlert.stageLabel.contains("Auto-BE"))

            // Exchange STOP_MARKET synced to 2000
            assertTrue("Exchange STOP_MARKET must be synced on 15s Auto-BE timeout, got $stopSyncPrices", stopSyncPrices.isNotEmpty())
            assertEquals("2000", stopSyncPrices.last())
        } finally {
            stack.close()
        }
    }

    @Test
    fun repository_declineSuppressesFutureAutoBe_butDoesNotBlockManualBeOrExplicitSlEdit() {
        val stack = buildOfflineStack()
        try {
            val oldMs = System.currentTimeMillis() - 30_000L
            val ethPos = seedPosition(
                id = "pos_decline_test",
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                entryPrice = 1_000.0,
                markPrice = 1_000.0,
                stopLoss = 980.0,
                tp1Price = 1_020.0,
                takeProfit = 1_100.0,
                leverage = 5,
                amount = 1.0,
                entryTimestampMs = oldMs
            )
            stack.positionManager.restoreState(10_000.0, 0.0, listOf(ethPos), emptyList())

            // 1. Trigger TP1 -> prompt appears
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_025.0))
            assertEquals("pos_decline_test", stack.portfolioRepo.pendingBreakevenPrompt.value?.positionId)

            // 2. User declines -> prompt clears, breakevenPromptDeclined=true, SL unchanged
            val declineRes = stack.portfolioRepo.declinePendingBreakeven("pos_decline_test")
            assertTrue(declineRes is AppResult.Success)
            assertNull(stack.portfolioRepo.pendingBreakevenPrompt.value)
            val afterDecline = stack.portfolioRepo.positions.value.single()
            assertTrue("breakevenPromptDeclined must be persisted true", afterDecline.breakevenPromptDeclined)
            assertFalse("breakevenActivated must remain false", afterDecline.breakevenActivated)
            assertEquals(980.0, afterDecline.stopLoss, 1e-6)

            // 3. Subsequent ticks above TP1 MUST NOT re-prompt or auto-move SL
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_030.0))
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_040.0))
            assertNull("Declined position must NEVER re-prompt Auto-BE", stack.portfolioRepo.pendingBreakevenPrompt.value)
            assertEquals(980.0, stack.portfolioRepo.positions.value.single().stopLoss, 1e-6)

            // 4. Stage 1 "Auto-BE + Phí" in applyTrailingStop MUST also respect breakevenPromptDeclined
            val stage1Blocked = stack.positionManager.applyTrailingStop(
                positionId = "pos_decline_test",
                newStopLoss = 1_001.0,
                stageLabel = "Auto-BE + Phí",
                reasonVi = "Stage 1 auto BE",
                livePrice = 1_035.0
            )
            assertTrue("Stage 1 Auto-BE + Phí must be skipped when prompt was declined", stage1Blocked is AppResult.Failure)

            // 5. Explicit manual updatePositionTpSl MUST NOT be blocked by breakevenPromptDeclined
            val editRes = stack.portfolioRepo.updatePositionTpSl(
                positionId = "pos_decline_test",
                newSl = 990.0,
                newTp = 1_120.0
            )
            assertTrue("Manual updatePositionTpSl must succeed after BE decline", editRes is AppResult.Success)
            assertEquals(990.0, stack.portfolioRepo.positions.value.single().stopLoss, 1e-6)

            // 6. Explicit manual moveSlToBreakeven MUST NOT be blocked by breakevenPromptDeclined
            val manualBeRes = stack.portfolioRepo.moveSlToBreakeven("pos_decline_test")
            assertTrue("Manual moveSlToBreakeven must succeed after BE decline", manualBeRes is AppResult.Success)
            val afterManualBe = stack.portfolioRepo.positions.value.single()
            assertEquals(1_000.0, afterManualBe.stopLoss, 1e-6)
            assertTrue(afterManualBe.breakevenActivated)
        } finally {
            stack.close()
        }
    }

    @Test
    fun repository_positionClosingDuring15sWindow_immediatelyCancelsPendingPrompt() = runBlocking {
        val stack = buildOfflineStack()
        try {
            val oldMs = System.currentTimeMillis() - 30_000L

            // Case A: Auto-close on TP hit during 15s window cancels pending prompt
            val posTp = seedPosition(
                id = "pos_close_tp",
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                entryPrice = 1_000.0,
                markPrice = 1_000.0,
                stopLoss = 980.0,
                tp1Price = 1_020.0,
                takeProfit = 1_100.0,
                entryTimestampMs = oldMs
            )
            stack.positionManager.restoreState(10_000.0, 0.0, listOf(posTp), emptyList())
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_025.0))
            assertEquals("pos_close_tp", stack.portfolioRepo.pendingBreakevenPrompt.value?.positionId)

            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_105.0))
            assertNull("TP hit during 15s window must immediately cancel pending BE prompt", stack.portfolioRepo.pendingBreakevenPrompt.value)
            assertTrue(stack.portfolioRepo.positions.value.isEmpty())

            // Case B: Auto-close on SL hit during 15s window cancels pending prompt
            val posSl = posTp.copy(id = "pos_close_sl")
            stack.positionManager.restoreState(10_000.0, 0.0, listOf(posSl), emptyList())
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_025.0))
            assertEquals("pos_close_sl", stack.portfolioRepo.pendingBreakevenPrompt.value?.positionId)

            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 975.0))
            assertNull("SL hit during 15s window must immediately cancel pending BE prompt", stack.portfolioRepo.pendingBreakevenPrompt.value)
            assertTrue(stack.portfolioRepo.positions.value.isEmpty())

            // Case C: Manual closePosition during 15s window cancels pending prompt
            val posManual = posTp.copy(id = "pos_close_manual")
            stack.positionManager.restoreState(10_000.0, 0.0, listOf(posManual), emptyList())
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_025.0))
            assertEquals("pos_close_manual", stack.portfolioRepo.pendingBreakevenPrompt.value?.positionId)

            val closeRes = stack.portfolioRepo.closePosition("pos_close_manual", reason = "Manual close")
            assertTrue(closeRes is AppResult.Success)
            assertNull("Manual closePosition during 15s window must immediately cancel pending BE prompt", stack.portfolioRepo.pendingBreakevenPrompt.value)
        } finally {
            stack.close()
        }
    }

    @Test
    fun positionManager_singleTickSkippingTp1DirectlyToTp2_closesWithoutStrandedBreakevenPrompt() {
        val pm = PositionManager(initialBalance = 10_000.0)
        val pos = seedPosition(
            id = "pos_jump_tp",
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            entryPrice = 1_000.0,
            markPrice = 1_000.0,
            stopLoss = 980.0,
            tp1Price = 1_020.0,
            takeProfit = 1_080.0,
            entryTimestampMs = 1_000L
        )
        pm.restoreState(10_000.0, 0.0, listOf(pos), emptyList())

        // Tick jumps directly to 1_090.0 (past BOTH TP1 and TP)
        val events = pm.checkSlTpAndAutoBreakeven(
            pricesBySymbol = mapOf("ETH/USDT" to 1_090.0),
            nowMs = 30_000L,
            deferBreakevenToPrompt = true
        )
        assertFalse(
            "Must NOT emit BreakevenRequested when position is closing on TP in the same tick",
            events.any { it is PositionMonitorEvent.BreakevenRequested }
        )
        assertTrue(
            "Must emit PositionClosed for TP hit",
            events.any { it is PositionMonitorEvent.PositionClosed }
        )
    }

    @Test
    fun repository_structureTrailingStopStage1_waitsWhileForegroundBePromptIsPending() {
        val stack = buildOfflineStack()
        try {
            val oldMs = System.currentTimeMillis() - 30_000L
            val ethPos = seedPosition(
                id = "pos_trail_wait",
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                entryPrice = 1_000.0,
                markPrice = 1_000.0,
                stopLoss = 980.0,
                tp1Price = 1_020.0,
                takeProfit = 1_100.0,
                leverage = 5,
                amount = 1.0,
                entryTimestampMs = oldMs
            )
            stack.positionManager.restoreState(10_000.0, 0.0, listOf(ethPos), emptyList())

            // Trigger foreground BE prompt at +1.05R (1_021.0)
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_021.0))
            assertEquals("pos_trail_wait", stack.portfolioRepo.pendingBreakevenPrompt.value?.positionId)

            // Evaluate structure trailing at +1.05R (Stage 1 "Auto-BE + Phí") -> must NOT bypass pending 15s dialog!
            val candles = buildRisingCandles(entry = 1_000.0)
            val moved = stack.portfolioRepo.evaluateStructureTrailingStops(
                symbol = "ETH/USDT",
                enrichedCandles = candles,
                livePrice = 1_021.0,
                marketMode = MarketMode.FUTURES,
                timeframe = "4h"
            )
            assertTrue("Stage 1 Auto-BE + Phí must wait while foreground 15s prompt is pending", moved.isEmpty())
            assertEquals(980.0, stack.portfolioRepo.positions.value.single().stopLoss, 1e-6)
        } finally {
            stack.close()
        }
    }

    // =========================================================================
    // 4. Static Audit: MainActivity Lifecycle, Memory Leaks & Clean Boundaries
    // =========================================================================

    @Test
    fun staticAudit_mainActivityBreakevenDialog_cleanArchitectureAndLifecycleCleanup() {
        val javaRoot = File(resolveAppMainDir(), "java/com/example/mybot")
        val mainActivityFile = File(javaRoot, "MainActivity.kt")
        val coordinatorFile = File(javaRoot, "core/common/BreakevenPromptCoordinator.kt")
        assertTrue(mainActivityFile.exists())
        assertTrue(coordinatorFile.exists())

        val mainSource = mainActivityFile.readText()
        // 1. ZERO com.example.mybot.feature.* imports in MainActivity.kt
        val featureImports = mainActivityFile.readLines().filter {
            it.trimStart().startsWith("import com.example.mybot.feature.")
        }
        assertTrue("MainActivity must have ZERO feature.* imports, found: $featureImports", featureImports.isEmpty())

        // 2. Dialog cleanup on BOTH onStop() and onDestroy() to prevent WindowLeaked / memory leaks
        assertTrue("MainActivity must observe pendingBreakevenPrompt", mainSource.contains("pendingBreakevenPrompt.collect"))
        assertTrue("MainActivity must dismiss BE dialog in lifecycle cleanup", mainSource.contains("dismissBreakevenConfirmDialog()"))
        assertTrue("MainActivity must cancel breakevenCountdownJob on dismiss", mainSource.contains("breakevenCountdownJob?.cancel()"))
        assertTrue("MainActivity must null out breakevenConfirmDialog on dismiss", mainSource.contains("breakevenConfirmDialog = null"))
        assertTrue("MainActivity must guard against isFinishing/isDestroyed before showing dialog", mainSource.contains("isFinishing || isDestroyed"))

        // 3. Countdown display formatting present
        assertTrue("Countdown text must display remaining seconds", mainSource.contains("Tự động kéo SL về hòa sau: \${remainingSec}s"))
        assertTrue("Positive button must display live countdown", mainSource.contains("Kéo SL Về Hòa Ngay (\${remainingSec}s)"))

        // 4. BreakevenPromptCoordinator must have ZERO android.* imports (pure Kotlin)
        val coordAndroidImports = coordinatorFile.readLines().filter {
            it.trimStart().startsWith("import android.")
        }
        assertTrue("BreakevenPromptCoordinator must have ZERO android.* imports, found: $coordAndroidImports", coordAndroidImports.isEmpty())
    }
}
