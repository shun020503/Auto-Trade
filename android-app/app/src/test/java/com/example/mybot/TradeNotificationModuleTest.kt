package com.example.mybot

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.notifications.FormattedTradeAlert
import com.example.mybot.core.notifications.InMemoryTradeNotificationStore
import com.example.mybot.core.notifications.NotificationPreferences
import com.example.mybot.core.notifications.TradeAlertDispatcher
import com.example.mybot.core.notifications.TradeAlertEvent
import com.example.mybot.core.notifications.TradeAlertType
import com.example.mybot.core.notifications.TradeNotificationController
import com.example.mybot.core.notifications.TradeNotificationModule
import com.example.mybot.core.notifications.TradeNotificationPolicy
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Exhaustive unit, integration, and static architecture audit suite for the standalone
 * ApexQuant Trade Notification Module (`TradeNotificationModule.kt`) and Silent Background Keeper.
 */
class TradeNotificationModuleTest {

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private class RecordingDispatcher(
        var returnValue: Boolean = true
    ) : TradeAlertDispatcher {
        val dispatched = CopyOnWriteArrayList<Pair<FormattedTradeAlert, NotificationPreferences>>()

        override fun dispatch(alert: FormattedTradeAlert, prefs: NotificationPreferences): Boolean {
            if (!returnValue) return false
            dispatched.add(alert to prefs)
            return true
        }
    }

    private data class PortfolioTestStack(
        val tempDir: File,
        val client: OkHttpClient,
        val scope: CoroutineScope,
        val logger: DefaultAppLogger,
        val store: BotStateStore,
        val analysisEngine: DefaultAnalysisEngine,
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

    private fun sampleOpenEvent(
        symbol: String = "BTC/USDT",
        sideId: String = "LONG",
        entryPrice: Double = 68_500.0,
        stopLoss: Double = 67_000.0,
        takeProfit: Double = 72_250.0,
        rrText: String = "1:2.50",
        sourceLabel: String = "AutoBot [A]",
        scopeLabel: String = "BINANCE TESTNET",
        timestampMs: Long = 100_000L
    ) = TradeAlertEvent.OrderOpened(
        symbol = symbol,
        sideId = sideId,
        amountText = "0.05 BTC",
        entryPrice = entryPrice,
        stopLoss = stopLoss,
        takeProfit = takeProfit,
        rrText = rrText,
        sourceLabel = sourceLabel,
        scopeLabel = scopeLabel,
        timestampMs = timestampMs
    )

    private fun sampleSlEvent(
        symbol: String = "BTC/USDT",
        sideId: String = "LONG",
        oldSl: Double = 67_000.0,
        newSl: Double = 68_500.0,
        stageLabel: String = "Auto-BE Hòa Vốn",
        impactSummary: String = "Tự động bảo vệ hòa vốn",
        scopeLabel: String = "BINANCE TESTNET",
        timestampMs: Long = 100_000L
    ) = TradeAlertEvent.StopLossMoved(
        symbol = symbol,
        sideId = sideId,
        oldStopLoss = oldSl,
        newStopLoss = newSl,
        stageLabel = stageLabel,
        impactSummary = impactSummary,
        scopeLabel = scopeLabel,
        timestampMs = timestampMs
    )

    private fun sampleCloseEvent(
        symbol: String = "BTC/USDT",
        sideId: String = "LONG",
        exitPrice: Double = 72_250.0,
        pnlUsd: Double = 187.50,
        roePct: Double = 27.37,
        quoteCurrency: String = "USDT",
        reason: String = "Chạm Chốt Lời (Take Profit)",
        scopeLabel: String = "BINANCE TESTNET",
        timestampMs: Long = 100_000L
    ) = TradeAlertEvent.OrderClosed(
        symbol = symbol,
        sideId = sideId,
        exitPrice = exitPrice,
        pnlUsd = pnlUsd,
        roePct = roePct,
        quoteCurrency = quoteCurrency,
        reason = reason,
        scopeLabel = scopeLabel,
        timestampMs = timestampMs
    )

    private fun buildOfflinePortfolioStack(
        preSeedState: ((BotStateStore) -> Unit)? = null
    ): PortfolioTestStack {
        val tempDir = Files.createTempDirectory("mybot_notif_integration").toFile()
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
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        preSeedState?.invoke(store)

        val analysisEngine = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
        val registry = DefaultExchangeStrategyRegistry(
            listOf(
                binance,
                mt5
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
        val positionManager = PositionManager(initialBalance = 10_000.0)
        val portfolioRepo = DefaultPortfolioRepository(
            scope = scope,
            positionEngine = positionManager,
            strategyRegistry = registry,
            marketRepository = marketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )
        val captured = CopyOnWriteArrayList<TradeAlertEvent>()
        portfolioRepo.onTradeAlert = { ev -> captured.add(ev) }

        return PortfolioTestStack(
            tempDir = tempDir,
            client = client,
            scope = scope,
            logger = logger,
            store = store,
            analysisEngine = analysisEngine,
            positionManager = positionManager,
            marketRepo = marketRepo,
            portfolioRepo = portfolioRepo,
            capturedAlerts = captured
        )
    }

    private fun buildTrailingCandlesForLong(entry: Double = 1_000.0): List<Candle> {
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

    // =========================================================================
    // 1. Policy Toggle Matrix (All 16 combinations x 3 event types = 48 cases)
    // =========================================================================

    @Test
    fun shouldNotify_exhaustiveToggleMatrix_masterAndIndividualIsolation() {
        val openEvent = sampleOpenEvent()
        val slEvent = sampleSlEvent()
        val closeEvent = sampleCloseEvent()

        val bools = listOf(false, true)
        for (master in bools) {
            for (openToggle in bools) {
                for (slToggle in bools) {
                    for (closeToggle in bools) {
                        val prefs = NotificationPreferences(
                            masterEnabled = master,
                            notifyOrderOpened = openToggle,
                            notifySlMoved = slToggle,
                            notifyOrderClosed = closeToggle
                        )
                        val label = "master=$master open=$openToggle sl=$slToggle close=$closeToggle"
                        assertEquals(
                            "OrderOpened mismatch for $label",
                            master && openToggle,
                            TradeNotificationPolicy.shouldNotify(prefs, openEvent)
                        )
                        assertEquals(
                            "StopLossMoved mismatch for $label",
                            master && slToggle,
                            TradeNotificationPolicy.shouldNotify(prefs, slEvent)
                        )
                        assertEquals(
                            "OrderClosed mismatch for $label",
                            master && closeToggle,
                            TradeNotificationPolicy.shouldNotify(prefs, closeEvent)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun shouldNotify_masterDisabled_blocksAllThreeEventsEvenWhenAllSubTogglesEnabled() {
        val prefs = NotificationPreferences(
            masterEnabled = false,
            notifyOrderOpened = true,
            notifySlMoved = true,
            notifyOrderClosed = true
        )
        assertFalse(TradeNotificationPolicy.shouldNotify(prefs, sampleOpenEvent()))
        assertFalse(TradeNotificationPolicy.shouldNotify(prefs, sampleSlEvent()))
        assertFalse(TradeNotificationPolicy.shouldNotify(prefs, sampleCloseEvent()))
    }

    // =========================================================================
    // 2. Channel Resolution
    // =========================================================================

    @Test
    fun resolveChannelId_allFourSoundAndVibrateMatrixCombinationsAreDistinct() {
        val soundVib = TradeNotificationPolicy.resolveChannelId(
            NotificationPreferences(soundEnabled = true, vibrateEnabled = true)
        )
        val soundNoVib = TradeNotificationPolicy.resolveChannelId(
            NotificationPreferences(soundEnabled = true, vibrateEnabled = false)
        )
        val quietVib = TradeNotificationPolicy.resolveChannelId(
            NotificationPreferences(soundEnabled = false, vibrateEnabled = true)
        )
        val quietNoVib = TradeNotificationPolicy.resolveChannelId(
            NotificationPreferences(soundEnabled = false, vibrateEnabled = false)
        )

        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_SOUND_VIB_CHANNEL_ID, soundVib)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_SOUND_NOVIB_CHANNEL_ID, soundNoVib)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_QUIET_VIB_CHANNEL_ID, quietVib)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_QUIET_NOVIB_CHANNEL_ID, quietNoVib)

        val allFour = listOf(soundVib, soundNoVib, quietVib, quietNoVib)
        assertEquals("All 4 (sound x vibrate) channel IDs must be unique", 4, allFour.toSet().size)
        for (ch in allFour) {
            assertNotEquals(TradeNotificationPolicy.SILENT_BG_CHANNEL_ID, ch)
            assertNotEquals(TradeNotificationPolicy.LEGACY_GUARDIAN_CHANNEL_ID, ch)
            assertNotEquals(TradeNotificationPolicy.LEGACY_GUARDIAN_ALERT_CHANNEL_ID, ch)
            assertNotEquals(TradeNotificationPolicy.LEGACY_TRADE_ALERTS_SOUND_V1_CHANNEL_ID, ch)
            assertNotEquals(TradeNotificationPolicy.LEGACY_TRADE_ALERTS_QUIET_V1_CHANNEL_ID, ch)
        }
    }

    // =========================================================================
    // 3. Vietnamese Message Formatter
    // =========================================================================

    @Test
    fun formatAlert_orderOpened_containsVietnameseFieldsAndScopePrefix() {
        val longAlert = TradeNotificationPolicy.formatAlert(
            sampleOpenEvent(sideId = "LONG", scopeLabel = "BINANCE MAINNET"),
            NotificationPreferences(soundEnabled = true)
        )
        assertEquals(TradeAlertType.ORDER_OPENED, longAlert.type)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_SOUND_VIB_CHANNEL_ID, longAlert.channelId)
        assertTrue("Title must be non-blank Vietnamese with scope", longAlert.title.contains("[BINANCE MAINNET]"))
        assertTrue("Title must contain Vào lệnh LONG BTC/USDT", longAlert.title.contains("Vào lệnh LONG BTC/USDT"))
        assertTrue("Title must show green icon for LONG", longAlert.title.contains("🟢"))
        assertTrue("Body must contain Entry", longAlert.body.contains("Entry:"))
        assertTrue("Body must contain SL", longAlert.body.contains("SL:"))
        assertTrue("Body must contain TP", longAlert.body.contains("TP:"))
        assertTrue("Body must contain R:R", longAlert.body.contains("R:R 1:2.50"))
        assertTrue("Body must contain source", longAlert.body.contains("Nguồn: AutoBot [A]"))
        assertTrue("Notification ID must be positive in alert range", longAlert.notificationId >= 8_100)

        val shortNoScope = TradeNotificationPolicy.formatAlert(
            sampleOpenEvent(sideId = "SHORT", stopLoss = 0.0, takeProfit = 0.0, scopeLabel = ""),
            NotificationPreferences(soundEnabled = false, vibrateEnabled = false)
        )
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_QUIET_NOVIB_CHANNEL_ID, shortNoScope.channelId)
        assertTrue("SHORT icon must be red", shortNoScope.title.contains("🔴"))
        assertFalse("Blank scope must not render empty brackets", shortNoScope.title.contains("[]"))
        assertTrue("Missing SL/TP must render Chưa đặt", shortNoScope.body.contains("Chưa đặt"))
    }

    @Test
    fun formatAlert_stopLossMoved_containsOldToNewStageImpactAndScope() {
        val alert = TradeNotificationPolicy.formatAlert(
            sampleSlEvent(
                oldSl = 67_000.0,
                newSl = 68_500.0,
                stageLabel = "Trailing SL Cấu Trúc",
                impactSummary = "Khóa +45.00 USDT",
                scopeLabel = "MT5 DEMO"
            ),
            NotificationPreferences(soundEnabled = true)
        )
        assertEquals(TradeAlertType.SL_MOVED, alert.type)
        assertTrue(alert.title.contains("[MT5 DEMO]"))
        assertTrue(alert.title.contains("Dời SL BTC/USDT (LONG)"))
        assertTrue("Body must contain arrow old→new", alert.body.contains("→"))
        assertTrue("Body must contain old SL", alert.body.contains("67,000") || alert.body.contains("67000"))
        assertTrue("Body must contain new SL", alert.body.contains("68,500") || alert.body.contains("68500"))
        assertTrue("Body must contain stage label", alert.body.contains("[Trailing SL Cấu Trúc]"))
        assertTrue("Body must contain impact summary", alert.body.contains("Khóa +45.00 USDT"))
    }

    @Test
    fun formatAlert_orderClosed_containsExitPnlRoeReasonAndHandlesNonFinite() {
        val profitAlert = TradeNotificationPolicy.formatAlert(
            sampleCloseEvent(
                exitPrice = 72_250.0,
                pnlUsd = 187.50,
                roePct = 27.37,
                quoteCurrency = "USDT",
                reason = "Chạm Chốt Lời (Take Profit)",
                scopeLabel = "BINANCE TESTNET"
            )
        )
        assertEquals(TradeAlertType.ORDER_CLOSED, profitAlert.type)
        assertTrue(profitAlert.title.contains("🏁"))
        assertTrue(profitAlert.title.contains("[BINANCE TESTNET]"))
        assertTrue(profitAlert.title.contains("Đóng lệnh LONG BTC/USDT"))
        assertTrue(profitAlert.body.contains("Giá đóng:"))
        assertTrue(profitAlert.body.contains("PnL:"))
        assertTrue(profitAlert.body.contains("+27.37%"))
        assertTrue(profitAlert.body.contains("USDT"))
        assertTrue(profitAlert.body.contains("Lý do: Chạm Chốt Lời (Take Profit)"))

        val lossAlert = TradeNotificationPolicy.formatAlert(
            sampleCloseEvent(pnlUsd = -42.10, roePct = -8.42, reason = "Chạm Cắt Lỗ (Stop Loss)", scopeLabel = "")
        )
        assertTrue(lossAlert.title.contains("🔻"))
        assertTrue(lossAlert.body.contains("-8.42%"))
        assertFalse(lossAlert.title.contains("[]"))

        val nonFiniteAlert = TradeNotificationPolicy.formatAlert(
            sampleCloseEvent(pnlUsd = Double.NaN, roePct = Double.POSITIVE_INFINITY)
        )
        assertFalse("Formatted body must never leak NaN", nonFiniteAlert.body.contains("NaN"))
        assertFalse("Formatted body must never leak Infinity", nonFiniteAlert.body.contains("Infinity"))
    }

    // =========================================================================
    // 4. TradeNotificationController: Persistence, Dedup, and Test Alert
    // =========================================================================

    @Test
    fun controller_persistsPreferencesAndUpdatesStateFlow() {
        val store = InMemoryTradeNotificationStore()
        val dispatcher = RecordingDispatcher()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val controller = TradeNotificationController(store, dispatcher, logger)

        assertTrue(controller.preferences.value.masterEnabled)
        assertTrue(controller.preferences.value.soundEnabled)

        controller.updatePreferences {
            it.copy(
                notifySlMoved = false,
                soundEnabled = false,
                vibrateEnabled = false
            )
        }

        val current = controller.preferences.value
        assertTrue(current.masterEnabled)
        assertTrue(current.notifyOrderOpened)
        assertFalse(current.notifySlMoved)
        assertTrue(current.notifyOrderClosed)
        assertFalse(current.soundEnabled)
        assertFalse(current.vibrateEnabled)

        // Verify persisted into store & reloaded by a fresh controller instance
        assertEquals(current, store.load())
        val reloaded = TradeNotificationController(store, dispatcher, logger)
        assertEquals(current, reloaded.preferences.value)
    }

    @Test
    fun controller_deduplicatesIdenticalEventsWithin3SecondsUsingInjectedClock() {
        var fakeClockMs = 50_000L
        val store = InMemoryTradeNotificationStore()
        val dispatcher = RecordingDispatcher()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val controller = TradeNotificationController(
            store = store,
            dispatcher = dispatcher,
            logger = logger,
            clockMs = { fakeClockMs }
        )

        // Pass timestampMs = 0L so controller uses injected clockMs()
        val ev1 = sampleOpenEvent(timestampMs = 0L)
        assertTrue("First dispatch must succeed", controller.onTradeEvent(ev1))
        assertEquals(1, dispatcher.dispatched.size)

        // Within 3-second dedup window (+1000ms and +2999ms) -> MUST be suppressed
        fakeClockMs = 51_000L
        assertFalse("Duplicate at +1000ms must be deduped", controller.onTradeEvent(ev1))
        assertEquals(1, dispatcher.dispatched.size)

        fakeClockMs = 52_999L
        assertFalse("Duplicate at +2999ms must be deduped", controller.onTradeEvent(ev1))
        assertEquals(1, dispatcher.dispatched.size)

        // Distinct symbol within same 3-second window -> MUST NOT be deduped
        val ethEv = sampleOpenEvent(symbol = "ETH/USDT", timestampMs = 0L)
        assertTrue("Different symbol within 3s must dispatch", controller.onTradeEvent(ethEv))
        assertEquals(2, dispatcher.dispatched.size)

        // At exact 3000ms boundary -> allowed again
        fakeClockMs = 53_000L
        assertTrue("Identical event at +3000ms must dispatch", controller.onTradeEvent(ev1))
        assertEquals(3, dispatcher.dispatched.size)

        // Beyond 3 seconds (+3500ms after 53_000) -> allowed again
        fakeClockMs = 56_500L
        assertTrue("Identical event at +3500ms must dispatch", controller.onTradeEvent(ev1))
        assertEquals(4, dispatcher.dispatched.size)
    }

    @Test
    fun controller_deduplicatesUsingEventTimestampAndDoesNotPoisonCacheOnDispatchFailure() {
        val store = InMemoryTradeNotificationStore()
        val dispatcher = RecordingDispatcher(returnValue = false)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val controller = TradeNotificationController(store, dispatcher, logger)

        val ev = sampleSlEvent(timestampMs = 200_000L)
        assertFalse("Failed dispatch must return false", controller.onTradeEvent(ev))
        assertEquals(0, dispatcher.dispatched.size)

        // Retry with same timestamp after dispatcher recovers -> must NOT be blocked by failed attempt
        dispatcher.returnValue = true
        assertTrue("Retry after failed dispatch must succeed", controller.onTradeEvent(ev))
        assertEquals(1, dispatcher.dispatched.size)

        // Identical event 2s later -> blocked
        assertFalse(controller.onTradeEvent(ev.copy(timestampMs = 202_000L)))
        assertEquals(1, dispatcher.dispatched.size)

        // Identical event >3s later -> allowed
        assertTrue(controller.onTradeEvent(ev.copy(timestampMs = 203_001L)))
        assertEquals(2, dispatcher.dispatched.size)
    }

    @Test
    fun controller_sendTestAlert_respectsMasterAndIndividualPreferencesAndSelectsEnabledType() {
        var fakeClockMs = 90_000L
        val store = InMemoryTradeNotificationStore()
        val dispatcher = RecordingDispatcher()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val controller = TradeNotificationController(store, dispatcher, logger, clockMs = { fakeClockMs })

        // Default all ON -> dispatches ORDER_OPENED test alert with sound+vibrate channel
        assertTrue(controller.sendTestAlert())
        assertEquals(1, dispatcher.dispatched.size)
        assertEquals(TradeAlertType.ORDER_OPENED, dispatcher.dispatched.last().first.type)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_SOUND_VIB_CHANNEL_ID, dispatcher.dispatched.last().first.channelId)

        // Disable OrderOpened, keep SlMoved ON + sound OFF + vibrate ON -> dispatches SL_MOVED on quiet+vibrate channel
        controller.updatePreferences { it.copy(notifyOrderOpened = false, soundEnabled = false, vibrateEnabled = true) }
        assertTrue(controller.sendTestAlert())
        assertEquals(2, dispatcher.dispatched.size)
        assertEquals(TradeAlertType.SL_MOVED, dispatcher.dispatched.last().first.type)
        assertEquals(TradeNotificationPolicy.TRADE_ALERTS_QUIET_VIB_CHANNEL_ID, dispatcher.dispatched.last().first.channelId)

        // Disable SlMoved too, keep OrderClosed ON -> dispatches ORDER_CLOSED
        controller.updatePreferences { it.copy(notifySlMoved = false) }
        assertTrue(controller.sendTestAlert())
        assertEquals(3, dispatcher.dispatched.size)
        assertEquals(TradeAlertType.ORDER_CLOSED, dispatcher.dispatched.last().first.type)

        // Disable all 3 sub-toggles -> returns false, dispatches nothing
        controller.updatePreferences { it.copy(notifyOrderClosed = false) }
        assertFalse(controller.sendTestAlert())
        assertEquals(3, dispatcher.dispatched.size)

        // Re-enable all sub-toggles but disable master -> returns false, dispatches nothing
        controller.updatePreferences {
            it.copy(
                masterEnabled = false,
                notifyOrderOpened = true,
                notifySlMoved = true,
                notifyOrderClosed = true
            )
        }
        assertFalse(controller.sendTestAlert())
        assertEquals(3, dispatcher.dispatched.size)
    }

    @Test
    fun controller_sameSecondEventsAndBoundedDedupCache_assignUniqueNotificationIdsAndCapAt64() {
        val fixedClockMs = 500_000L
        val store = InMemoryTradeNotificationStore()
        val dispatcher = RecordingDispatcher()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val controller = TradeNotificationController(
            store = store,
            dispatcher = dispatcher,
            logger = logger,
            clockMs = { fixedClockMs }
        )

        // C-3: Two test alerts and two distinct events in the exact same millisecond MUST get distinct notificationIds
        assertTrue(controller.sendTestAlert())
        assertTrue(controller.sendTestAlert())
        val evA = sampleOpenEvent(symbol = "BTC/USDT", timestampMs = fixedClockMs).copy(eventId = "pos_1")
        val evB = sampleOpenEvent(symbol = "BTC/USDT", timestampMs = fixedClockMs).copy(eventId = "pos_2")
        assertTrue("Distinct eventId on same symbol/side must NOT be deduped", controller.onTradeEvent(evA))
        assertTrue("Second position on same symbol/side must NOT be deduped", controller.onTradeEvent(evB))

        val firstFourIds = dispatcher.dispatched.map { it.first.notificationId }
        assertEquals("All 4 same-second alerts must have distinct notificationIds: $firstFourIds", 4, firstFourIds.toSet().size)

        // H-3: Burst of 100 unique events in 1 second must keep dedup cache strictly bounded <= 64
        for (i in 0 until 100) {
            val burstEv = sampleOpenEvent(
                symbol = "COIN$i/USDT",
                timestampMs = fixedClockMs + (i * 5L)
            ).copy(eventId = "burst_$i")
            assertTrue("Burst event $i must dispatch", controller.onTradeEvent(burstEv))
        }
        assertTrue(
            "Dedup cache size must remain strictly <= 64 after 100-event 1s burst, got ${controller.dedupCacheSizeForTest()}",
            controller.dedupCacheSizeForTest() <= 64
        )
        val allIds = dispatcher.dispatched.map { it.first.notificationId }
        assertEquals("Every dispatched alert must have a unique notificationId", allIds.size, allIds.toSet().size)
    }

    @Test
    fun portfolioIntegration_closeAllSameSymbolPositions_firesTwoDistinctAlertsAndNoCountStormOnPriceTicks() = runBlocking {
        val stack = buildOfflinePortfolioStack()
        val dispatcher = RecordingDispatcher()
        val controller = TradeNotificationController(
            store = InMemoryTradeNotificationStore(),
            dispatcher = dispatcher,
            logger = stack.logger
        )
        stack.portfolioRepo.onTradeAlert = { ev ->
            stack.capturedAlerts.add(ev)
            controller.onTradeEvent(ev)
        }
        var countChangedCalls = 0
        val reportedCounts = mutableListOf<Int>()
        stack.portfolioRepo.onPositionsCountChanged = { c ->
            countChangedCalls++
            reportedCounts.add(c)
        }

        try {
            // Open 2 LONG positions on the SAME symbol (BTC/USDT)
            val open1 = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 58_000.0,
                takeProfit = 64_000.0,
                priceOverride = 60_000.0,
                reason = "Pos 1",
                symbolOverride = "BTC/USDT"
            )
            val open2 = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 58_000.0,
                takeProfit = 64_000.0,
                priceOverride = 60_000.0,
                reason = "Pos 2",
                symbolOverride = "BTC/USDT"
            )
            assertTrue(open1 is AppResult.Success && open2 is AppResult.Success)
            assertEquals("Expected count transitions 1 and 2", listOf(1, 2), reportedCounts)

            // C-1: 20 rapid unchanged markPrice ticks MUST NOT re-fire onPositionsCountChanged!
            val callsBeforeTicks = countChangedCalls
            for (i in 0 until 20) {
                stack.portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to (60_100.0 + i * 5.0)))
            }
            assertEquals(
                "onPositionsCountChanged must NOT fire on unchanged markPrice ticks (anti-IPC-storm)",
                callsBeforeTicks,
                countChangedCalls
            )

            // C-3: closeAllPositions on 2 same-symbol/same-side positions MUST fire 2 distinct OrderClosed notifications
            dispatcher.dispatched.clear()
            stack.capturedAlerts.clear()
            val closeAllRes = stack.portfolioRepo.closeAllPositions(reason = "Đóng tất cả test")
            assertTrue(closeAllRes is AppResult.Success)
            assertEquals("Expected 2 OrderClosed events", 2, stack.capturedAlerts.size)
            assertEquals(
                "Both same-symbol closes must pass controller dedup via unique eventId",
                2,
                dispatcher.dispatched.size
            )
            val closeIds = dispatcher.dispatched.map { it.first.notificationId }
            assertEquals("Both close notifications must have distinct notificationIds", 2, closeIds.toSet().size)
            assertEquals("Closing all must trigger final count=0 transition", 0, reportedCounts.last())
        } finally {
            stack.close()
        }
    }

    // =========================================================================
    // 5. Integration with DefaultPortfolioRepository & AppContainer
    // =========================================================================

    @Test
    fun portfolioIntegration_openMoveSlEditTpOnlyAndClose_fireExactExpectedTradeAlerts() = runBlocking {
        val stack = buildOfflinePortfolioStack()
        try {
            // 1. Open position -> fires OrderOpened ONCE
            val openRes = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.1,
                stopLoss = 58_000.0,
                takeProfit = 64_000.0,
                priceOverride = 60_000.0,
                reason = "Test Manual Entry",
                symbolOverride = "BTC/USDT",
                tp1Override = 62_000.0,
                tp3Override = 66_000.0
            )
            assertTrue("openPosition must succeed", openRes is AppResult.Success)
            val pos = (openRes as AppResult.Success).data
            assertEquals("Opening position must fire exactly 1 alert", 1, stack.capturedAlerts.size)
            val openAlert = stack.capturedAlerts[0]
            assertTrue("Alert must be OrderOpened", openAlert is TradeAlertEvent.OrderOpened)
            openAlert as TradeAlertEvent.OrderOpened
            assertEquals("BTC/USDT", openAlert.symbol)
            assertEquals("LONG", openAlert.sideId)
            assertEquals(60_000.0, openAlert.entryPrice, 1e-6)
            assertEquals(58_000.0, openAlert.stopLoss, 1e-6)
            assertEquals(64_000.0, openAlert.takeProfit, 1e-6)
            assertEquals("1:2.00", openAlert.rrText)

            // 2. Update ONLY TP (SL unchanged) -> MUST NOT fire StopLossMoved
            stack.capturedAlerts.clear()
            val tpOnlyRes = stack.portfolioRepo.updatePositionTpSl(
                positionId = pos.id,
                newSl = 58_000.0,
                newTp = 65_000.0
            )
            assertTrue("Updating TP only must succeed", tpOnlyRes is AppResult.Success)
            assertTrue("Updating ONLY TP must NOT fire StopLossMoved", stack.capturedAlerts.isEmpty())

            // Update ONLY TP with newSl = 0.0 -> MUST NOT fire StopLossMoved
            val tpOnlyZeroSlRes = stack.portfolioRepo.updatePositionTpSl(
                positionId = pos.id,
                newSl = 0.0,
                newTp = 66_000.0
            )
            assertTrue(tpOnlyZeroSlRes is AppResult.Success)
            assertTrue("Updating ONLY TP with newSl=0 must NOT fire StopLossMoved", stack.capturedAlerts.isEmpty())

            // 3. Update SL -> MUST fire StopLossMoved ONCE
            val editSlRes = stack.portfolioRepo.updatePositionTpSl(
                positionId = pos.id,
                newSl = 59_000.0,
                newTp = 66_000.0
            )
            assertTrue(editSlRes is AppResult.Success)
            assertEquals(1, stack.capturedAlerts.size)
            val editSlAlert = stack.capturedAlerts[0] as TradeAlertEvent.StopLossMoved
            assertEquals(58_000.0, editSlAlert.oldStopLoss, 1e-6)
            assertEquals(59_000.0, editSlAlert.newStopLoss, 1e-6)

            // 4. Move SL to breakeven -> MUST fire StopLossMoved ONCE
            stack.capturedAlerts.clear()
            // Move mark price above entry so breakeven is permitted
            stack.portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 61_000.0))
            assertTrue("Price tick below TP1 must not fire alert", stack.capturedAlerts.isEmpty())

            val beRes = stack.portfolioRepo.moveSlToBreakeven(pos.id)
            assertTrue(beRes is AppResult.Success)
            assertEquals(1, stack.capturedAlerts.size)
            val beAlert = stack.capturedAlerts[0] as TradeAlertEvent.StopLossMoved
            assertEquals(59_000.0, beAlert.oldStopLoss, 1e-6)
            assertEquals(60_000.0, beAlert.newStopLoss, 1e-6)

            // Repeat moveSlToBreakeven when already at BE -> MUST NOT fire duplicate alert
            stack.capturedAlerts.clear()
            val repeatBeRes = stack.portfolioRepo.moveSlToBreakeven(pos.id)
            assertTrue(repeatBeRes is AppResult.Success)
            assertTrue("No-op breakeven move must NOT fire StopLossMoved", stack.capturedAlerts.isEmpty())

            // 5. Close position -> MUST fire OrderClosed ONCE
            val closeRes = stack.portfolioRepo.closePosition(pos.id, reason = "Chốt tay test")
            assertTrue(closeRes is AppResult.Success)
            assertEquals(1, stack.capturedAlerts.size)
            val closeAlert = stack.capturedAlerts[0] as TradeAlertEvent.OrderClosed
            assertEquals("BTC/USDT", closeAlert.symbol)
            assertEquals("LONG", closeAlert.sideId)
            assertEquals("Chốt tay test", closeAlert.reason)
            assertTrue("Positive exit above entry must have positive PnL", closeAlert.pnlUsd > 0.0)
        } finally {
            stack.close()
        }
    }

    @Test
    fun portfolioIntegration_autoBeTrailingSlAndAutoClose_fireTradeAlerts() {
        val stack = buildOfflinePortfolioStack()
        try {
            // Seed a position older than 3s anti-spike guard directly into PositionManager
            val oldEntryMs = System.currentTimeMillis() - 15_000L
            val seeded = PositionItem(
                id = "pos_auto_be_1",
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 1.0,
                entryPrice = 1_000.0,
                markPrice = 1_000.0,
                liqPrice = 800.0,
                stopLoss = 980.0,
                initialStopLoss = 980.0,
                tp1Price = 1_020.0,
                takeProfit = 1_100.0,
                tp3Price = 1_150.0,
                marginUsed = 200.0,
                notionalValue = 1_000.0,
                entryTimestampMs = oldEntryMs,
                entryTimeframe = "4h"
            )
            stack.positionManager.restoreState(
                balance = 10_000.0,
                realizedPnl = 0.0,
                restoredPositions = listOf(seeded),
                restoredHistory = emptyList()
            )
            stack.capturedAlerts.clear()

            // Trigger Auto-BE by crossing TP1 (1_020.0) -> foreground emits 15s pending prompt first
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_022.0))
            val pendingPrompt = stack.portfolioRepo.pendingBreakevenPrompt.value
            assertNotNull("Crossing TP1 in foreground must emit pendingBreakevenPrompt", pendingPrompt)
            assertEquals("pos_auto_be_1", pendingPrompt!!.positionId)
            assertEquals("ETH/USDT", pendingPrompt.symbol)
            assertEquals(1_000.0, pendingPrompt.proposedBreakevenSl, 1e-6)
            assertTrue("SL alert must wait until user confirms or 15s timeout fires", stack.capturedAlerts.isEmpty())

            // Confirming the pending BE prompt moves SL to entry and fires 1 StopLossMoved alert
            val confirmRes = stack.portfolioRepo.confirmPendingBreakeven("pos_auto_be_1")
            assertTrue("confirmPendingBreakeven must succeed", confirmRes is AppResult.Success)
            assertNull("Confirmed prompt must be cleared", stack.portfolioRepo.pendingBreakevenPrompt.value)
            assertEquals("Auto-BE confirm must fire 1 StopLossMoved alert", 1, stack.capturedAlerts.size)
            val autoBeAlert = stack.capturedAlerts[0] as TradeAlertEvent.StopLossMoved
            assertEquals("ETH/USDT", autoBeAlert.symbol)
            assertEquals(980.0, autoBeAlert.oldStopLoss, 1e-6)
            assertEquals(1_000.0, autoBeAlert.newStopLoss, 1e-6)
            assertTrue(
                "Expected breakeven stageLabel on StopLossMoved, got '${autoBeAlert.stageLabel}'",
                autoBeAlert.stageLabel.contains("BE") || autoBeAlert.stageLabel.contains("Hòa Vốn")
            )

            // Trigger Structure Trailing SL on rising enriched candles (above +1.5R -> locks profit > entry)
            stack.capturedAlerts.clear()
            val candles = buildTrailingCandlesForLong(entry = 1_000.0)
            val moved = stack.portfolioRepo.evaluateStructureTrailingStops(
                symbol = "ETH/USDT",
                enrichedCandles = candles,
                livePrice = 1_055.0,
                marketMode = MarketMode.FUTURES,
                timeframe = "4h"
            )
            assertTrue("Trailing SL should move on +2.75R favorable wave", moved.isNotEmpty())
            assertEquals(1, stack.capturedAlerts.size)
            val trailAlert = stack.capturedAlerts[0] as TradeAlertEvent.StopLossMoved
            assertEquals("ETH/USDT", trailAlert.symbol)
            assertTrue("New trailing SL must be strictly above old BE SL", trailAlert.newStopLoss > trailAlert.oldStopLoss)

            // Trigger auto-close on TP hit (1_100.0)
            stack.capturedAlerts.clear()
            stack.portfolioRepo.onLivePricesUpdated(mapOf("ETH/USDT" to 1_105.0))
            assertEquals("TP auto-close must fire 1 OrderClosed alert", 1, stack.capturedAlerts.size)
            val autoCloseAlert = stack.capturedAlerts[0] as TradeAlertEvent.OrderClosed
            assertEquals("ETH/USDT", autoCloseAlert.symbol)
            assertTrue(autoCloseAlert.pnlUsd > 0.0)
        } finally {
            stack.close()
        }
    }

    @Test
    fun portfolioIntegration_loadSessionAndColdStartHydration_neverFireFakeOrderOpenedAlerts() {
        val persistedPos = PositionItem(
            id = "persisted_pos_1",
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 20,
            amount = 0.05,
            entryPrice = 2_650.0,
            markPrice = 2_655.0,
            liqPrice = 2_500.0,
            stopLoss = 2_635.0,
            initialStopLoss = 2_635.0,
            tp1Price = 2_670.0,
            takeProfit = 2_690.0,
            tp3Price = 2_710.0,
            marginUsed = 662.5,
            notionalValue = 13_250.0,
            contractSize = 100.0,
            valuePerPoint = 100.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = System.currentTimeMillis() - 60_000L
        )

        val stack = buildOfflinePortfolioStack(
            preSeedState = { store ->
                // Pre-seed BOTH active BINANCE TESTNET and background MT5 TESTNET persisted positions
                store.saveState(
                    TradingPlatform.BINANCE,
                    AccountEnv.TESTNET,
                    PersistedBotState(
                        walletBalance = 10_000.0,
                        positions = listOf(persistedPos.copy(id = "bin_pos_1", symbol = "SOL/USDT", isLotUnit = false, contractSize = 1.0, valuePerPoint = 1.0, quoteCurrency = "USDT"))
                    )
                )
                store.saveState(
                    TradingPlatform.MT5,
                    AccountEnv.TESTNET,
                    PersistedBotState(
                        walletBalance = 10_000.0,
                        positions = listOf(persistedPos)
                    )
                )
            }
        )
        try {
            // Confirm cold-start hydration loaded the background MT5 session
            assertEquals(1, stack.portfolioRepo.positions.value.size)
            assertEquals(1, stack.portfolioRepo.backgroundSessions.value.size)
            assertTrue("Cold-start hydration must fire zero alerts", stack.capturedAlerts.isEmpty())

            // Switching / reloading sessions with onTradeAlert wired must NEVER fire fake OrderOpened alerts
            stack.portfolioRepo.loadSession(TradingPlatform.MT5, AccountEnv.TESTNET)
            stack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            stack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.TESTNET) // reload same session
            assertTrue(
                "loadSession / hydration must NEVER emit OrderOpened alerts, got: ${stack.capturedAlerts}",
                stack.capturedAlerts.isEmpty()
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun appContainerHeadless_initializesTradeNotificationControllerWithoutAndroidContext() {
        val tempDir = Files.createTempDirectory("mybot_container_notif_test").toFile()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            dispatchers = UnconfinedDispatchers()
        )
        try {
            assertTrue(container.tradeNotificationController.preferences.value.masterEnabled)
            container.tradeNotificationController.updatePreferences { it.copy(soundEnabled = false) }
            assertFalse(container.tradeNotificationController.preferences.value.soundEnabled)
        } finally {
            container.shutdown()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 6. Static Architecture & Anti-Duplication Audit
    // =========================================================================

    @Test
    fun staticAudit_notificationLogicLivesOnlyInTradeNotificationModuleAndGuardianHasNoTelemetrySpamLoop() {
        val javaRoot = File(resolveAppMainDir(), "java/com/example/mybot")

        val moduleFile = File(javaRoot, "core/notifications/TradeNotificationModule.kt")
        val settingsFragFile = File(javaRoot, "feature/settings/presentation/SettingsFragment.kt")
        val guardianFile = File(javaRoot, "core/service/BotGuardianService.kt")

        assertTrue("TradeNotificationModule.kt must exist", moduleFile.exists())
        assertTrue("SettingsFragment.kt must exist", settingsFragFile.exists())
        assertTrue("BotGuardianService.kt must exist", guardianFile.exists())

        val moduleSource = moduleFile.readText()
        assertTrue(moduleSource.contains("object TradeNotificationPolicy"))
        assertTrue(moduleSource.contains("class TradeNotificationController"))
        assertTrue(moduleSource.contains("class AndroidTradeNotificationDispatcher"))
        assertTrue(moduleSource.contains("class NotificationSettingsFragment"))
        assertTrue(moduleSource.contains("class NotificationFeatureEntry"))

        // SettingsFragment must NOT duplicate notification policy/channel/controller/UI logic
        val settingsSource = settingsFragFile.readText()
        val forbiddenInSettings = listOf(
            "NotificationChannel",
            "NotificationManager",
            "NotificationCompat",
            "TradeNotificationPolicy",
            "TradeNotificationController",
            "SharedPreferencesTradeNotificationStore",
            "NotificationSettingsFragment"
        )
        for (token in forbiddenInSettings) {
            assertFalse(
                "SettingsFragment.kt must NOT duplicate notification token '$token'",
                settingsSource.contains(token)
            )
        }

        // BotGuardianService must NOT contain continuous telemetry notification loop or legacy channel creation
        val guardianSource = guardianFile.readText()
        val forbiddenInGuardian = listOf(
            "NOTIFICATION_THROTTLE_MS",
            "updateNotification",
            "GuardianTelemetry",
            "quant_bot_guardian_channel",
            "quant_bot_guardian_alert_channel",
            "ACTION_STOP_GUARDIAN"
        )
        for (token in forbiddenInGuardian) {
            assertFalse(
                "BotGuardianService.kt must NOT contain removed telemetry spam symbol '$token'",
                guardianSource.contains(token)
            )
        }
        assertTrue(
            "BotGuardianService.kt must delegate silent keeper channel to TradeNotificationModule.SILENT_BG_CHANNEL_ID",
            guardianSource.contains("TradeNotificationModule.SILENT_BG_CHANNEL_ID")
        )
        assertTrue(
            "BotGuardianService.kt must deduplicate lifecycle observer with distinctUntilChanged()",
            guardianSource.contains("distinctUntilChanged()")
        )

        // Ensure no other Kotlin file duplicates NotificationSettingsFragment or TradeNotificationPolicy declarations
        val allKt = javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        for (file in allKt) {
            if (file.canonicalPath == moduleFile.canonicalPath) continue
            val text = file.readText()
            assertFalse(
                "Duplicate TradeNotificationPolicy declaration in ${file.name}",
                text.contains("object TradeNotificationPolicy")
            )
            assertFalse(
                "Duplicate TradeNotificationController declaration in ${file.name}",
                text.contains("class TradeNotificationController")
            )
            assertFalse(
                "Duplicate NotificationSettingsFragment declaration in ${file.name}",
                text.contains("class NotificationSettingsFragment")
            )
        }
    }
}
