package com.example.mybot.feature

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.VolumeDominanceSide
import com.example.mybot.core.contracts.VolumeFlowAnalysis
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.BinanceWebSocketManager
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.core.ui.TabSwipeGestureHelper
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.AdvisorNarrativeGenerator
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.QuantitativeSignalScorer
import com.example.mybot.feature.analysis.domain.VolumeFlowAnalyzer
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-JVM unit & integration test suite for v5.3 upgrades:
 * A. Gentle Horizontal Swipe Tab Navigation (`TabSwipeGestureHelper`)
 * B. Buy/Sell Volume Dominance, Smart-Money Flow & Liquidity Analysis (`VolumeFlowAnalyzer`, `BinanceExchangeStrategy`, `DefaultAnalysisEngine`)
 * C. Allocated Capital Budget (`$100` / `$10,000`), Persistence (`BotStateStore`), Custom Demo Balance (`PositionManager`) & `AppContainer` Integration
 */
class SwipeVolumeAndCapitalAllocationTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun buildBullishSeries(count: Int = 50, basePrice: Double = 100.0): List<Candle> {
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L
        return (0 until count).map { i ->
            val open = basePrice + i * 1.4
            val low = open - 0.35
            val close = open + 1.85
            val high = close + 0.15
            val volume = 1_000.0 + i * 85.0
            Candle(
                timestampMs = baseTs + i * stepMs,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume
            )
        }
    }

    private fun buildBearishSeries(count: Int = 50, basePrice: Double = 220.0): List<Candle> {
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L
        return (0 until count).map { i ->
            val open = basePrice - i * 1.4
            val high = open + 0.35
            val close = open - 1.85
            val low = close - 0.15
            val volume = 1_000.0 + i * 85.0
            Candle(
                timestampMs = baseTs + i * stepMs,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume
            )
        }
    }

    private fun simpleSnapshot(
        currentPrice: Double = 100.0,
        atrVal: Double = 2.0,
        vwapVal: Double = 100.0,
        rvolVal: Double = 1.0,
        swingHigh: Double = 108.0,
        swingLow: Double = 92.0,
        ict: IctAnalysis = IctAnalysis()
    ): IndicatorSnapshot = IndicatorSnapshot(
        currentPrice = currentPrice,
        ema21 = currentPrice,
        ema50 = currentPrice,
        ema200 = currentPrice,
        ema200Rising = true,
        ema200Falling = false,
        rsiCurr = 50.0,
        rsiPrev = 50.0,
        stochK = 50.0,
        stochD = 50.0,
        macdLine = 0.0,
        macdSig = 0.0,
        macdHist = 0.0,
        macdHistPrev = 0.0,
        atrVal = atrVal,
        adxVal = 25.0,
        plusDi = 25.0,
        minusDi = 20.0,
        stDir = 1,
        stLine = currentPrice * 0.98,
        vwapVal = vwapVal,
        rvolVal = rvolVal,
        bbWidth = 4.0,
        bbPctB = 0.5,
        swingHigh = swingHigh,
        swingLow = swingLow,
        macroHigh = swingHigh,
        macroLow = swingLow,
        fibRange = (swingHigh - swingLow).coerceAtLeast(1e-6),
        ict = ict
    )

    private fun assertAllVolumeFlowFinite(vf: VolumeFlowAnalysis, label: String) {
        val numericFields = listOf(
            "buyVolumePct" to vf.buyVolumePct,
            "sellVolumePct" to vf.sellVolumePct,
            "netDeltaPct" to vf.netDeltaPct,
            "recentBuyVolume" to vf.recentBuyVolume,
            "recentSellVolume" to vf.recentSellVolume,
            "cmf20" to vf.cmf20,
            "mfi14" to vf.mfi14,
            "cvdSlopePct" to vf.cvdSlopePct,
            "rvol" to vf.rvol,
            "quoteVolume24hUsd" to vf.quoteVolume24hUsd,
            "atrPct" to vf.atrPct
        )
        for ((name, value) in numericFields) {
            assertTrue("[$label] $name must be finite, got $value", value.isFinite())
        }
        assertEquals(
            "[$label] buyVolumePct + sellVolumePct must equal 100.0",
            100.0,
            vf.buyVolumePct + vf.sellVolumePct,
            1e-6
        )
        val texts = listOf(
            vf.dominanceVerdictVi,
            vf.obvTrendVi,
            vf.vwapFlowBiasVi,
            vf.moneyFlowPhaseVi,
            vf.moneyFlowSummaryVi,
            vf.liquidityTierVi,
            vf.slippageRiskVi,
            vf.liquidityPoolVi,
            vf.liquiditySummaryVi
        )
        for (txt in texts) {
            assertFalse("[$label] text must not contain NaN: $txt", txt.contains("NaN"))
            assertFalse("[$label] text must not contain Infinity: $txt", txt.contains("Infinity"))
        }
    }

    private fun makeEligibleCandidate(
        symbol: String,
        side: TradeSide = TradeSide.LONG,
        price: Double,
        stopLoss: Double,
        tp2: Double,
        score: Int = 82,
        winProb: Int = 78,
        rankScore: Double = 90.0
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = "4h",
        marketMode = MarketMode.FUTURES,
        currentPrice = price,
        trendStatus = if (side == TradeSide.LONG) "TĂNG MẠNH" else "GIẢM MẠNH",
        marketRegime = "TRENDING",
        recommendedSide = side,
        actionVerdict = if (side == TradeSide.LONG) "MUA NGAY" else "BÁN NGAY",
        signalGrade = "A+",
        confluenceScore = score,
        winProbability = winProb,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "Market / Pullback",
        recommendedEntry = price,
        marketEntry = price,
        pullbackEntry = price,
        deepPullbackEntry = price,
        entryZoneText = "",
        entryGuide = "",
        stopLoss = stopLoss,
        slPct = abs((price - stopLoss) / price) * 100.0,
        slReason = "Structural SL",
        tp1Price = if (side == TradeSide.LONG) price + (tp2 - price) * 0.5 else price - (price - tp2) * 0.5,
        tp2Price = tp2,
        tp3Price = if (side == TradeSide.LONG) tp2 + (tp2 - price) * 0.5 else tp2 - (price - tp2) * 0.5,
        tp1Pct = 1.5,
        tp2Pct = 3.0,
        tp3Pct = 4.5,
        rrRatio = 2.5,
        tpStrategyGuide = "",
        suggestedAmount = 0.0,
        marginRequired = 0.0,
        maxLossUsd = 0.0,
        expectedProfitTp1 = 0.0,
        expectedProfitTp2 = 0.0,
        expectedProfitTp3 = 0.0,
        autoRankScore = rankScore
    )

    // =========================================================================
    // A. NATURAL HORIZONTAL SWIPE TAB NAVIGATION & SMOOTH PHYSICS (TabSwipeGestureHelper)
    // =========================================================================

    @Test
    fun tabSwipe_fiveTabs_naturalDirection_fromTab3_swipeRightGoesToTab2_swipeLeftGoesToTab4() {
        val tabCount = 5 // Tabs 1, 2, 3, 4, 5 -> indices [0, 1, 2, 3, 4]
        val tab3Index = 2

        // Natural page-following direction from Tab 3 (index = 2):
        // Swipe Right (deltaX = +140f > 0, finger moves left-to-right) -> Tab 2 (index = 1)
        assertEquals(
            1,
            TabSwipeGestureHelper.computeTargetTabIndex(
                currentIndex = tab3Index,
                tabCount = tabCount,
                deltaX = +140f
            )
        )
        // Swipe Left (deltaX = -140f < 0, finger moves right-to-left) -> Tab 4 (index = 3)
        assertEquals(
            3,
            TabSwipeGestureHelper.computeTargetTabIndex(
                currentIndex = tab3Index,
                tabCount = tabCount,
                deltaX = -140f
            )
        )

        // Full traversal across all 5 tabs:
        // Repeatedly swiping left (deltaX < 0) moves 0 -> 1 -> 2 -> 3 -> 4 -> null
        var idx = 0
        for (expected in 1..4) {
            val next = TabSwipeGestureHelper.computeTargetTabIndex(idx, tabCount, -100f)
            assertEquals("Swipe left from $idx should move to $expected", expected, next)
            idx = next!!
        }
        assertNull(
            "Swipe left at last tab (4) must clamp and return null",
            TabSwipeGestureHelper.computeTargetTabIndex(idx, tabCount, -100f)
        )

        // Repeatedly swiping right (deltaX > 0) moves 4 -> 3 -> 2 -> 1 -> 0 -> null
        for (expected in 3 downTo 0) {
            val prev = TabSwipeGestureHelper.computeTargetTabIndex(idx, tabCount, +100f)
            assertEquals("Swipe right from $idx should move to $expected", expected, prev)
            idx = prev!!
        }
        assertNull(
            "Swipe right at first tab (0) must clamp and return null",
            TabSwipeGestureHelper.computeTargetTabIndex(idx, tabCount, +100f)
        )

        // Minimal 2-tab layout [0, 1]
        assertEquals(1, TabSwipeGestureHelper.computeTargetTabIndex(0, 2, -80f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(0, 2, +80f))
        assertEquals(0, TabSwipeGestureHelper.computeTargetTabIndex(1, 2, +80f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(1, 2, -80f))
    }

    @Test
    fun tabSwipe_boundaryClamping_andInvalidInputsReturnNull() {
        val tabCount = 5

        // Tab 1 (index = 0): Swipe Right (+120f) blocked -> null; Swipe Left (-120f) -> Tab 2 (1)
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = tabCount, deltaX = +120f))
        assertEquals(1, TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = tabCount, deltaX = -120f))

        // Tab 5 (index = 4): Swipe Left (-120f) blocked -> null; Swipe Right (+120f) -> Tab 4 (3)
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 4, tabCount = tabCount, deltaX = -120f))
        assertEquals(3, TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 4, tabCount = tabCount, deltaX = +120f))

        // Invalid tabCount <= 1, out-of-range index, 0f, -0f, NaN, +/-Infinity -> null
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = 0, deltaX = -100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = 0, deltaX = +100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = 1, deltaX = -100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = 1, deltaX = +100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 0, tabCount = -2, deltaX = -100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = -1, tabCount = tabCount, deltaX = -100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = -1, tabCount = tabCount, deltaX = +100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 5, tabCount = tabCount, deltaX = -100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 5, tabCount = tabCount, deltaX = +100f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 2, tabCount = tabCount, deltaX = 0f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 2, tabCount = tabCount, deltaX = -0f))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 2, tabCount = tabCount, deltaX = Float.NaN))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 2, tabCount = tabCount, deltaX = Float.POSITIVE_INFINITY))
        assertNull(TabSwipeGestureHelper.computeTargetTabIndex(currentIndex = 2, tabCount = tabCount, deltaX = Float.NEGATIVE_INFINITY))
    }

    @Test
    fun tabSwipe_distanceDragAndQuickGentleFlick_acceptsValidAndRejectsSlowTinyDiagonalAndNonFinite() {
        val density = 3f
        val minDistPx = TabSwipeGestureHelper.DEFAULT_MIN_DISTANCE_DP * density            // 44dp = 132px
        val flickMinDistPx = TabSwipeGestureHelper.DEFAULT_FLICK_MIN_DISTANCE_DP * density // 24dp = 72px
        val flickMinVelPx = TabSwipeGestureHelper.DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC * density // 280dp/s = 840px/s
        val ratio = TabSwipeGestureHelper.DEFAULT_DOMINANCE_RATIO                          // 1.4f
        val maxDur = TabSwipeGestureHelper.DEFAULT_MAX_DURATION_MS                         // 850L

        assertEquals(44f, TabSwipeGestureHelper.DEFAULT_MIN_DISTANCE_DP, 1e-6f)
        assertEquals(24f, TabSwipeGestureHelper.DEFAULT_FLICK_MIN_DISTANCE_DP, 1e-6f)
        assertEquals(280f, TabSwipeGestureHelper.DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC, 1e-6f)
        assertEquals(1.4f, ratio, 1e-6f)
        assertEquals(1.6f, TabSwipeGestureHelper.DEFAULT_FLICK_DOMINANCE_RATIO, 1e-6f)
        assertEquals(12L, TabSwipeGestureHelper.MIN_SWIPE_DURATION_MS)
        assertEquals(850L, maxDur)

        // 1. Gentle full distance drags (abs(dx) >= minDistancePx, abs(dx) >= abs(dy) * 1.4f, 12..850ms) -> accepted
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(-132f, 0f, 180L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+140f, 100f, 250L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(-180f, -120f, 15L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+180f, 40f, 12L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+180f, 50f, 850L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))

        // 2. Quick gentle flicks (flickMinDist <= abs(dx) < minDist, vel >= 280 dp/s, horizontal dominant >= 1.6x dy) -> accepted
        val shortFlickPx = 30f * density // 30dp = 90px (between 24dp and 44dp)
        // 30dp in 80ms = 375 dp/s (>= 280 dp/s)
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 0f, 80L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(-shortFlickPx, 0f, 80L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(-shortFlickPx, 50f, 80L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx)) // 90 >= 50 * 1.6 = 80
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+flickMinDistPx, 0f, 85L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx)) // 72 / 0.085 = 847.1 >= 840
        // Also verify default flick parameters computed from minDistPx accept the same quick flick
        assertTrue(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 10f, 80L, minDistPx))

        // 3. Same short drag done slowly (30dp in 450ms = 66.7 dp/s < 280 dp/s) -> rejected!
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 0f, 450L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(-shortFlickPx, 0f, 450L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 0f, 450L, minDistPx))
        // Just below flick velocity (30dp in 108ms = 277.8 dp/s < 280 dp/s) -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 0f, 108L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        // Just below minDistPx done slowly (43.8dp in 600ms = 73 dp/s) -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(131.5f, 0f, 600L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        // Fast short drag failing 1.6x flick dominance (90px vs 60px -> 1.5x < 1.6x) -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(+shortFlickPx, 60f, 60L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))

        // 4. Tiny taps / micro-jitter (< flickMinDistancePx) -> rejected even when fast
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(71.5f, 0f, 20L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(-40f, 5f, 30L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(0f, 0f, 100L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))

        // 5. Vertical & diagonal drags -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(150f, 150f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(150f, -200f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(-150f, 108f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx)) // 108 * 1.4 = 151.2 > 150

        // 6. Ultra-short spikes (< 12ms) and slow holds (> 850ms) -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 10f, 0L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 10f, 5L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 10f, 11L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 10f, 851L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(-200f, 10f, 2_000L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))

        // 7. NaN / Infinity / invalid config parameters -> rejected
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(Float.NaN, 0f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, Float.NaN, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(Float.POSITIVE_INFINITY, 0f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(Float.NEGATIVE_INFINITY, 0f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, Float.NEGATIVE_INFINITY, 200L, minDistPx, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, 0f, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, -10f, ratio, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, minDistPx, 0f, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, minDistPx, Float.NaN, maxDur, flickMinDistPx, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, minDistPx, ratio, maxDur, Float.NaN, flickMinVelPx))
        assertFalse(TabSwipeGestureHelper.isValidHorizontalSwipe(200f, 0f, 200L, minDistPx, ratio, maxDur, flickMinDistPx, Float.POSITIVE_INFINITY))
    }

    @Test
    fun tabSwipe_horizontalDragLock_vsVerticalScrollLock_andLeftDrawerEdgeExclusion() {
        val hSlop = TabSwipeGestureHelper.DEFAULT_HORIZONTAL_LOCK_SLOP_DP // 12f
        val vSlop = TabSwipeGestureHelper.DEFAULT_VERTICAL_LOCK_SLOP_DP   // 14f

        // Clear horizontal move (dx = 25f, dy = 4f): locks horizontal drag, does NOT lock vertical scroll
        assertTrue(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 25f, deltaY = 4f, horizontalLockSlopPx = hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 25f, deltaY = 4f, verticalLockSlopPx = vSlop))
        assertTrue(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = -25f, deltaY = -4f, horizontalLockSlopPx = hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = -25f, deltaY = -4f, verticalLockSlopPx = vSlop))

        // Clear vertical move (dx = 4f, dy = 25f): locks vertical scroll, does NOT lock horizontal drag
        assertTrue(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 4f, deltaY = 25f, verticalLockSlopPx = vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 4f, deltaY = 25f, horizontalLockSlopPx = hSlop))
        assertTrue(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = -4f, deltaY = -25f, verticalLockSlopPx = vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = -4f, deltaY = -25f, horizontalLockSlopPx = hSlop))

        // Exact diagonal (dx = 25f, dy = 25f): locks NEITHER (both ratios 1.25x & 1.15x require clear dominance)
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 25f, deltaY = 25f, horizontalLockSlopPx = hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 25f, deltaY = 25f, verticalLockSlopPx = vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = -25f, deltaY = 25f, horizontalLockSlopPx = hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = -25f, deltaY = 25f, verticalLockSlopPx = vSlop))

        // Strict threshold boundaries for horizontal drag lock (slop = 12f, ratio = 1.25f)
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 12f, deltaY = 0f, horizontalLockSlopPx = hSlop))
        assertTrue(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 12.1f, deltaY = 0f, horizontalLockSlopPx = hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 25f, deltaY = 20f, horizontalLockSlopPx = hSlop)) // 25 == 20 * 1.25
        assertTrue(TabSwipeGestureHelper.shouldLockHorizontalDrag(deltaX = 25.1f, deltaY = 20f, horizontalLockSlopPx = hSlop))

        // Strict threshold boundaries for vertical scroll lock (slop = 14f, ratio = 1.15f)
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 14f, verticalLockSlopPx = vSlop))
        assertTrue(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 14.1f, verticalLockSlopPx = vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 20f, deltaY = 23f, verticalLockSlopPx = vSlop)) // 23 == 20 * 1.15
        assertTrue(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 20f, deltaY = 23.1f, verticalLockSlopPx = vSlop))

        // Non-finite & invalid params -> false
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(Float.NaN, 0f, hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, Float.NaN, hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(Float.POSITIVE_INFINITY, 0f, hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, Float.NEGATIVE_INFINITY, hSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, 0f, Float.NaN))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, 0f, -1f))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, 0f, hSlop, lockRatio = 0f))
        assertFalse(TabSwipeGestureHelper.shouldLockHorizontalDrag(25f, 0f, hSlop, lockRatio = Float.POSITIVE_INFINITY))

        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(Float.NaN, 80f, vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(0f, Float.NaN, vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(0f, Float.POSITIVE_INFINITY, vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(Float.NEGATIVE_INFINITY, 80f, vSlop))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(0f, 80f, Float.NaN))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(0f, 80f, vSlop, verticalLockRatio = Float.POSITIVE_INFINITY))

        // Left navigation drawer edge exclusion
        val edgePx = 72f // 24dp at 3x density
        assertTrue(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 0f, edgeExclusionPx = edgePx))
        assertTrue(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 20f, edgeExclusionPx = edgePx))
        assertTrue(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 71.9f, edgeExclusionPx = edgePx))
        assertFalse(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 72f, edgeExclusionPx = edgePx))
        assertFalse(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 320f, edgeExclusionPx = edgePx))
        assertTrue(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = Float.NaN, edgeExclusionPx = edgePx))
        assertTrue(TabSwipeGestureHelper.isInLeftEdgeExclusion(rawX = 100f, edgeExclusionPx = Float.POSITIVE_INFINITY))
    }

    @Test
    fun tabSwipe_dampedDragTranslation_followFingerMonotonicBoundedSymmetricAndEdgeRubberBand() {
        val maxDragPx = 320f
        val edgeBounceMaxPx = 66f
        val samples = listOf(1f, 12f, 36f, 72f, 132f, 240f, 480f, 1_000f, 3_000f, 10_000f)

        var prevNormal = 0f
        var prevEdge = 0f

        for (dx in samples) {
            val txNormalPos = TabSwipeGestureHelper.computeDampedDragTranslation(dx, true, maxDragPx, edgeBounceMaxPx)
            val txNormalNeg = TabSwipeGestureHelper.computeDampedDragTranslation(-dx, true, maxDragPx, edgeBounceMaxPx)
            val txEdgePos = TabSwipeGestureHelper.computeDampedDragTranslation(dx, false, maxDragPx, edgeBounceMaxPx)
            val txEdgeNeg = TabSwipeGestureHelper.computeDampedDragTranslation(-dx, false, maxDragPx, edgeBounceMaxPx)

            // Same sign as deltaX (follows finger direction)
            assertTrue("Expected positive normal tx for dx=$dx, got $txNormalPos", txNormalPos > 0f)
            assertTrue("Expected negative normal tx for dx=-$dx, got $txNormalNeg", txNormalNeg < 0f)
            assertTrue("Expected positive edge tx for dx=$dx, got $txEdgePos", txEdgePos > 0f)
            assertTrue("Expected negative edge tx for dx=-$dx, got $txEdgeNeg", txEdgeNeg < 0f)

            // Strictly monotonically increasing in magnitude as abs(deltaX) grows
            assertTrue("Normal drag must increase monotonically at dx=$dx ($txNormalPos <= $prevNormal)", txNormalPos > prevNormal)
            assertTrue("Edge bounce must increase monotonically at dx=$dx ($txEdgePos <= $prevEdge)", txEdgePos > prevEdge)
            prevNormal = txNormalPos
            prevEdge = txEdgePos

            // Strictly bounded: abs(tx) < maxDragPx (normal) and abs(tx) < edgeBounceMaxPx (edge)
            assertTrue("Normal tx ($txNormalPos) must be strictly < maxDragPx ($maxDragPx)", abs(txNormalPos) < maxDragPx)
            assertTrue("Normal -tx ($txNormalNeg) must be strictly < maxDragPx ($maxDragPx)", abs(txNormalNeg) < maxDragPx)
            assertTrue("Edge tx ($txEdgePos) must be strictly < edgeBounceMaxPx ($edgeBounceMaxPx)", abs(txEdgePos) < edgeBounceMaxPx)
            assertTrue("Edge -tx ($txEdgeNeg) must be strictly < edgeBounceMaxPx ($edgeBounceMaxPx)", abs(txEdgeNeg) < edgeBounceMaxPx)

            // Edge rubber-band resistance is strictly smaller than normal drag for identical deltaX
            assertTrue(
                "Edge bounce ($txEdgePos) must be strictly smaller than normal drag ($txNormalPos) at dx=$dx",
                abs(txEdgePos) < abs(txNormalPos)
            )

            // Exact left/right odd symmetry: f(-dx) == -f(+dx)
            assertEquals("Normal drag must be exact odd symmetric at dx=$dx", -txNormalPos, txNormalNeg, 0f)
            assertEquals("Edge bounce must be exact odd symmetric at dx=$dx", -txEdgePos, txEdgeNeg, 0f)
        }

        // Even with equal caps, edge bounce damping (3.5) is stiffer than normal damping (1.45)
        val equalCapNormal = TabSwipeGestureHelper.computeDampedDragTranslation(150f, true, 100f, 100f)
        val equalCapEdge = TabSwipeGestureHelper.computeDampedDragTranslation(150f, false, 100f, 100f)
        assertTrue("Edge damping must still be strictly smaller under equal caps", equalCapEdge < equalCapNormal)

        // Zero, NaN, +/-Infinity, and non-positive bounds -> 0f
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(0f, true, maxDragPx, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(-0f, false, maxDragPx, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(Float.NaN, true, maxDragPx, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(Float.POSITIVE_INFINITY, true, maxDragPx, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(Float.NEGATIVE_INFINITY, false, maxDragPx, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, true, 0f, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, true, -50f, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, false, maxDragPx, 0f), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, false, maxDragPx, -20f), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, true, Float.NaN, edgeBounceMaxPx), 0f)
        assertEquals(0f, TabSwipeGestureHelper.computeDampedDragTranslation(100f, false, maxDragPx, Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun tabSwipe_dragAlpha_smoothFadeWithinBoundsAndSafeOnInvalidInputs() {
        val maxDragPx = 320f

        // Returns 1.0f at zero translation
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(0f, maxDragPx), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(-0f, maxDragPx), 0f)

        // Smooth monotonic decrease in [0.86f, 1.0f] and symmetric for left/right drag
        val offsets = listOf(0f, 32f, 80f, 160f, 240f, 320f)
        var prevAlpha = 1.01f
        for (tx in offsets) {
            val alphaPos = TabSwipeGestureHelper.computeDragAlpha(tx, maxDragPx)
            val alphaNeg = TabSwipeGestureHelper.computeDragAlpha(-tx, maxDragPx)
            assertTrue("Alpha must be finite at tx=$tx", alphaPos.isFinite())
            assertTrue("Alpha ($alphaPos) must remain within [0.86f, 1.0f]", alphaPos in 0.86f..1.0f)
            assertTrue("Alpha must strictly decrease as |tx| increases at tx=$tx ($alphaPos >= $prevAlpha)", alphaPos < prevAlpha)
            assertEquals("Alpha must be symmetric for +tx and -tx at tx=$tx", alphaPos, alphaNeg, 0f)
            prevAlpha = alphaPos
        }

        // Exact expected checkpoints: midpoint = 0.93f, full drag = 0.86f
        assertEquals(0.93f, TabSwipeGestureHelper.computeDragAlpha(160f, maxDragPx), 1e-5f)
        assertEquals(0.86f, TabSwipeGestureHelper.computeDragAlpha(320f, maxDragPx), 1e-5f)

        // Clamped floor: never < 0.86f even beyond maxDragPx
        assertEquals(0.86f, TabSwipeGestureHelper.computeDragAlpha(1_000f, maxDragPx), 1e-5f)
        assertEquals(0.86f, TabSwipeGestureHelper.computeDragAlpha(-99_999f, maxDragPx), 1e-5f)

        // Safe on NaN / Infinity / non-positive maxDragPx -> returns 1.0f
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(Float.NaN, maxDragPx), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(Float.POSITIVE_INFINITY, maxDragPx), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(Float.NEGATIVE_INFINITY, maxDragPx), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(100f, 0f), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(100f, -100f), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(100f, Float.NaN), 0f)
        assertEquals(1.0f, TabSwipeGestureHelper.computeDragAlpha(100f, Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun tabSwipe_v531Regressions_verticalLockGuards_strictFlickDominance_andExtremeDeltaXPrecisionClamp() {
        val density = 3f
        val minDistPx = TabSwipeGestureHelper.DEFAULT_MIN_DISTANCE_DP * density            // 132px
        val flickMinDistPx = TabSwipeGestureHelper.DEFAULT_FLICK_MIN_DISTANCE_DP * density // 72px
        val flickMinVelPx = TabSwipeGestureHelper.DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC * density // 840px/s
        val maxDur = TabSwipeGestureHelper.DEFAULT_MAX_DURATION_MS                         // 850L
        val vSlop = TabSwipeGestureHelper.DEFAULT_VERTICAL_LOCK_SLOP_DP                    // 14f

        // 1. Guard parity in shouldLockVerticalScroll: negative slop or <= 0 ratio must return false
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 80f, verticalLockSlopPx = -1f))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 80f, verticalLockSlopPx = -0.01f))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 80f, verticalLockSlopPx = vSlop, verticalLockRatio = 0f))
        assertFalse(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 80f, verticalLockSlopPx = vSlop, verticalLockRatio = -1.5f))
        // Zero slop with valid positive ratio still works as expected (same parity as shouldLockHorizontalDrag)
        assertTrue(TabSwipeGestureHelper.shouldLockVerticalScroll(deltaX = 0f, deltaY = 1f, verticalLockSlopPx = 0f))

        // 2. Quick-flick branch must respect stricter custom dominanceRatio (e.g., 2.0f)
        // dx = 90f, dy = 50f -> ratio = 1.8 (>= 1.6 default flick dominance, but < 2.0 custom dominanceRatio)
        // velocity = 90 * 1000 / 80 = 1125 px/s >= 840 px/s
        assertTrue(
            "Default dominanceRatio=1.4f accepts 1.8x quick flick",
            TabSwipeGestureHelper.isValidHorizontalSwipe(90f, 50f, 80L, minDistPx, 1.4f, maxDur, flickMinDistPx, flickMinVelPx)
        )
        assertFalse(
            "Stricter custom dominanceRatio=2.0f must reject 1.8x quick flick",
            TabSwipeGestureHelper.isValidHorizontalSwipe(90f, 50f, 80L, minDistPx, 2.0f, maxDur, flickMinDistPx, flickMinVelPx)
        )
        assertFalse(
            "Stricter custom dominanceRatio=2.0f must reject negative 1.8x quick flick",
            TabSwipeGestureHelper.isValidHorizontalSwipe(-90f, -50f, 80L, minDistPx, 2.0f, maxDur, flickMinDistPx, flickMinVelPx)
        )
        assertTrue(
            "Stricter custom dominanceRatio=2.0f must accept 2.0x quick flick (90 / 45 = 2.0)",
            TabSwipeGestureHelper.isValidHorizontalSwipe(90f, 45f, 80L, minDistPx, 2.0f, maxDur, flickMinDistPx, flickMinVelPx)
        )
        // Looser custom dominanceRatio=1.0f still enforces DEFAULT_FLICK_DOMINANCE_RATIO (1.6f) on flick branch
        assertFalse(
            "Looser dominanceRatio=1.0f must still enforce 1.6x floor on quick flick (90 / 60 = 1.5 < 1.6)",
            TabSwipeGestureHelper.isValidHorizontalSwipe(90f, 60f, 80L, minDistPx, 1.0f, maxDur, flickMinDistPx, flickMinVelPx)
        )

        // 3. Float precision clamp in computeDampedDragTranslation on astronomical deltaX values
        val maxDragPx = 320f
        val edgeBounceMaxPx = 66f
        val extremeDeltas = listOf(1e9f, 1e12f, 1e25f, Float.MAX_VALUE)
        for (dx in extremeDeltas) {
            val posNormal = TabSwipeGestureHelper.computeDampedDragTranslation(dx, true, maxDragPx, edgeBounceMaxPx)
            val negNormal = TabSwipeGestureHelper.computeDampedDragTranslation(-dx, true, maxDragPx, edgeBounceMaxPx)
            val posEdge = TabSwipeGestureHelper.computeDampedDragTranslation(dx, false, maxDragPx, edgeBounceMaxPx)
            val negEdge = TabSwipeGestureHelper.computeDampedDragTranslation(-dx, false, maxDragPx, edgeBounceMaxPx)

            assertTrue("Normal +tx must be finite at dx=$dx, got $posNormal", posNormal.isFinite())
            assertTrue("Normal -tx must be finite at dx=-$dx, got $negNormal", negNormal.isFinite())
            assertTrue("Edge +tx must be finite at dx=$dx, got $posEdge", posEdge.isFinite())
            assertTrue("Edge -tx must be finite at dx=-$dx, got $negEdge", negEdge.isFinite())

            assertTrue("Normal +tx ($posNormal) must be > 0 and strictly < $maxDragPx", posNormal > 0f && posNormal < maxDragPx)
            assertTrue("Normal -tx ($negNormal) must be < 0 and strictly > -$maxDragPx", negNormal < 0f && abs(negNormal) < maxDragPx)
            assertTrue("Edge +tx ($posEdge) must be > 0 and strictly < $edgeBounceMaxPx", posEdge > 0f && posEdge < edgeBounceMaxPx)
            assertTrue("Edge -tx ($negEdge) must be < 0 and strictly > -$edgeBounceMaxPx", negEdge < 0f && abs(negEdge) < edgeBounceMaxPx)

            assertEquals("Exact odd symmetry must hold at dx=$dx (normal)", -posNormal, negNormal, 0f)
            assertEquals("Exact odd symmetry must hold at dx=$dx (edge)", -posEdge, negEdge, 0f)
        }
    }

    // =========================================================================
    // B. VOLUME DOMINANCE, MONEY FLOW & LIQUIDITY ANALYSIS
    // =========================================================================

    @Test
    fun volumeFlow_strongBuyingPressure_buyersDominancePositiveCmfMfiCvdAndVietnameseSummaries() {
        val enriched = IndicatorCalculator.enrich(buildBullishSeries(count = 50, basePrice = 100.0))
        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, enriched.last().close)
        val vf = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = enriched,
            snap = snap,
            quoteVolume24hUsd = 500_000_000.0,
            isLotUnit = false
        )

        assertAllVolumeFlowFinite(vf, "bullish")
        assertEquals(VolumeDominanceSide.BUYERS, vf.dominanceSide)
        assertTrue("Expected buyVolumePct > 60%, got ${vf.buyVolumePct}", vf.buyVolumePct > 60.0)
        assertTrue("Expected sellVolumePct < 40%, got ${vf.sellVolumePct}", vf.sellVolumePct < 40.0)
        assertEquals(vf.buyVolumePct - vf.sellVolumePct, vf.netDeltaPct, 1e-6)
        assertTrue("Expected cmf20 > 0, got ${vf.cmf20}", vf.cmf20 > 0.0)
        assertTrue("Expected mfi14 > 55, got ${vf.mfi14}", vf.mfi14 > 55.0)
        assertTrue("Expected cvdSlopePct > 0, got ${vf.cvdSlopePct}", vf.cvdSlopePct > 0.0)
        assertTrue(
            "Expected bullish inflow/accumulation phase, got: ${vf.moneyFlowPhaseVi}",
            vf.moneyFlowPhaseVi.contains("Đẩy giá", ignoreCase = true) ||
                vf.moneyFlowPhaseVi.contains("Inflow", ignoreCase = true) ||
                vf.moneyFlowPhaseVi.contains("Tích lũy", ignoreCase = true)
        )
        assertTrue(vf.dominanceVerdictVi.isNotBlank())
        assertTrue(vf.moneyFlowSummaryVi.isNotBlank())
        assertTrue(vf.liquiditySummaryVi.isNotBlank())
        assertTrue(vf.obvTrendVi.isNotBlank())
        assertTrue(vf.vwapFlowBiasVi.isNotBlank())
    }

    @Test
    fun volumeFlow_strongSellingPressure_sellersDominanceNegativeCmfMfiCvdAndOutflowPhase() {
        val enriched = IndicatorCalculator.enrich(buildBearishSeries(count = 50, basePrice = 240.0))
        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, enriched.last().close)
        val vf = VolumeFlowAnalyzer.analyze(
            symbol = "ETH/USDT",
            candles = enriched,
            snap = snap,
            quoteVolume24hUsd = 200_000_000.0,
            isLotUnit = false
        )

        assertAllVolumeFlowFinite(vf, "bearish")
        assertEquals(VolumeDominanceSide.SELLERS, vf.dominanceSide)
        assertTrue("Expected sellVolumePct > 60%, got ${vf.sellVolumePct}", vf.sellVolumePct > 60.0)
        assertTrue("Expected buyVolumePct < 40%, got ${vf.buyVolumePct}", vf.buyVolumePct < 40.0)
        assertTrue("Expected cmf20 < 0, got ${vf.cmf20}", vf.cmf20 < 0.0)
        assertTrue("Expected mfi14 < 45, got ${vf.mfi14}", vf.mfi14 < 45.0)
        assertTrue("Expected cvdSlopePct < 0, got ${vf.cvdSlopePct}", vf.cvdSlopePct < 0.0)
        assertTrue(
            "Expected bearish outflow/distribution phase, got: ${vf.moneyFlowPhaseVi}",
            vf.moneyFlowPhaseVi.contains("Xả hàng", ignoreCase = true) ||
                vf.moneyFlowPhaseVi.contains("Outflow", ignoreCase = true) ||
                vf.moneyFlowPhaseVi.contains("Phân phối", ignoreCase = true)
        )
        assertTrue(vf.dominanceVerdictVi.isNotBlank())
        assertTrue(vf.moneyFlowSummaryVi.isNotBlank())
        assertTrue(vf.liquiditySummaryVi.isNotBlank())
    }

    @Test
    fun volumeFlow_exactBullBearMirrorSymmetry_holdsWithinTolerance() {
        val pivotP0 = 1_000.0
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L

        // Construct asymmetric bullish candles safely above 0 and below 2*P0 so reflection stays strictly positive
        val origRaw = (0 until 40).map { i ->
            val drift = i * 2.1 + if (i % 5 == 0) -0.8 else 0.6
            val open = 920.0 + drift
            val close = open + if (i % 6 == 0) -0.6 else 2.2
            val low = minOf(open, close) - 0.55
            val high = maxOf(open, close) + 0.30
            val vol = 800.0 + (i % 7) * 140.0 + i * 25.0
            Candle(baseTs + i * stepMs, open, high, low, close, vol, takerBuyVolume = 0.0)
        }

        // Exact linear price reflection p' = 2*P0 - p with swapped high/low and identical volume
        val mirrorRaw = origRaw.map { c ->
            Candle(
                timestampMs = c.timestampMs,
                open = 2.0 * pivotP0 - c.open,
                high = 2.0 * pivotP0 - c.low,
                low = 2.0 * pivotP0 - c.high,
                close = 2.0 * pivotP0 - c.close,
                volume = c.volume,
                takerBuyVolume = 0.0
            )
        }

        val origEnriched = IndicatorCalculator.enrich(origRaw)
        val mirrorEnriched = IndicatorCalculator.enrich(mirrorRaw)
        val origSnap = QuantitativeSignalScorer.extractSnapshot(origEnriched, origEnriched.last().close)
        val mirrorSnap = QuantitativeSignalScorer.extractSnapshot(mirrorEnriched, mirrorEnriched.last().close)

        val origVf = VolumeFlowAnalyzer.analyze("BTC/USDT", origEnriched, origSnap, quoteVolume24hUsd = 100_000_000.0)
        val mirrorVf = VolumeFlowAnalyzer.analyze("BTC/USDT", mirrorEnriched, mirrorSnap, quoteVolume24hUsd = 100_000_000.0)

        assertAllVolumeFlowFinite(origVf, "orig")
        assertAllVolumeFlowFinite(mirrorVf, "mirror")

        assertEquals(VolumeDominanceSide.BUYERS, origVf.dominanceSide)
        assertEquals(VolumeDominanceSide.SELLERS, mirrorVf.dominanceSide)

        assertEquals(100.0 - origVf.buyVolumePct, mirrorVf.buyVolumePct, 1e-6)
        assertEquals(origVf.buyVolumePct, mirrorVf.sellVolumePct, 1e-6)
        assertEquals(-origVf.netDeltaPct, mirrorVf.netDeltaPct, 1e-6)
        assertEquals(-origVf.cmf20, mirrorVf.cmf20, 1e-6)
        assertEquals(-origVf.cvdSlopePct, mirrorVf.cvdSlopePct, 1e-6)
    }

    @Test
    fun volumeFlow_realBinanceTakerBuyVolumeMode_overridesNeutralDojiOhlcv_andFallbackWorks() = runBlocking {
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L

        // Perfectly neutral/doji bars (open == close == midpoint of high/low) -> OHLCV alone would give 50/50
        val dojiWithTaker = (0 until 30).map { i ->
            Candle(
                timestampMs = baseTs + i * stepMs,
                open = 100.0,
                high = 105.0,
                low = 95.0,
                close = 100.0,
                volume = 1_000.0,
                takerBuyVolume = 780.0 // 78% real taker buy flow
            )
        }
        val snap = simpleSnapshot(currentPrice = 100.0, atrVal = 3.0, vwapVal = 100.0)

        val realVf = VolumeFlowAnalyzer.analyze("BTC/USDT", dojiWithTaker, snap, quoteVolume24hUsd = 400_000_000.0)
        assertTrue("Expected isRealTakerFlow == true", realVf.isRealTakerFlow)
        assertEquals(78.0, realVf.buyVolumePct, 1e-6)
        assertEquals(22.0, realVf.sellVolumePct, 1e-6)
        assertEquals(VolumeDominanceSide.BUYERS, realVf.dominanceSide)
        assertTrue(realVf.moneyFlowSummaryVi.contains("Taker Orderflow thực"))

        // Same neutral bars with takerBuyVolume = 0.0 (MT5/Bybit/synthetic) -> OHLCV decomposition fallback
        val dojiNoTaker = dojiWithTaker.map { it.copy(takerBuyVolume = 0.0) }
        val fallbackVf = VolumeFlowAnalyzer.analyze("BTC/USDT", dojiNoTaker, snap, quoteVolume24hUsd = 400_000_000.0)
        assertFalse("Expected isRealTakerFlow == false when takerBuyVolume is 0", fallbackVf.isRealTakerFlow)
        assertEquals(50.0, fallbackVf.buyVolumePct, 1e-6)
        assertEquals(50.0, fallbackVf.sellVolumePct, 1e-6)
        assertEquals(VolumeDominanceSide.BALANCED, fallbackVf.dominanceSide)
        assertTrue(fallbackVf.moneyFlowSummaryVi.contains("OHLCV"))

        // Verify BinanceExchangeStrategy.fetchCandles parses index 9 (takerBuyBaseAssetVolume) & clamps > volume
        val klinesPayload = JSONArray().apply {
            for (i in 0 until 30) {
                val takerVal = if (i == 29) "1200.0" else "780.0" // last bar intentionally > volume to test clamping
                put(
                    JSONArray()
                        .put(baseTs + i * stepMs) // 0 open time
                        .put("100.0")             // 1 open
                        .put("105.0")             // 2 high
                        .put("95.0")              // 3 low
                        .put("100.0")             // 4 close
                        .put("1000.0")            // 5 volume
                        .put(baseTs + (i + 1) * stepMs - 1L) // 6 close time
                        .put("100000.0")          // 7 quote asset volume
                        .put(500)                 // 8 trades
                        .put(takerVal)            // 9 taker buy base asset volume
                        .put("78000.0")           // 10 taker buy quote volume
                        .put("0")                 // 11 ignore
                )
            }
        }.toString()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(klinesPayload.toResponseBody(jsonMedia))
                    .build()
            })
            .build()
        try {
            val strategy = BinanceExchangeStrategy(
                client = mockClient,
                dispatchers = UnconfinedDispatchers(),
                logger = DefaultAppLogger(isDebugBuild = false),
                analysisEngine = DefaultAnalysisEngine()
            )
            val fetchRes = strategy.fetchCandles("BTC/USDT", "1h", 30, MarketMode.FUTURES)
            assertTrue("Expected fetchCandles Success, got $fetchRes", fetchRes is AppResult.Success)
            val parsed = (fetchRes as AppResult.Success).data
            assertEquals(30, parsed.size)
            assertEquals(780.0, parsed[0].takerBuyVolume, 1e-6)
            assertEquals(1_000.0, parsed.last().takerBuyVolume, 1e-6) // clamped to bar volume

            // Feeding parsed Binance candles directly into DefaultAnalysisEngine activates real taker flow
            val rec = DefaultAnalysisEngine().analyzeCandles(
                symbol = "BTC/USDT",
                timeframe = "1h",
                candles = parsed,
                livePrice = 100.0,
                balanceUsd = 10_000.0,
                leverage = 5,
                marketMode = MarketMode.FUTURES,
                limits = MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = 100.0),
                quoteCurrency = "USDT"
            )
            assertTrue("Expected real taker flow from parsed Binance klines", rec.volumeFlow.isRealTakerFlow)
            assertTrue("Expected buyVolumePct >= 78%, got ${rec.volumeFlow.buyVolumePct}", rec.volumeFlow.buyVolumePct >= 78.0)
        } finally {
            mockClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun volumeFlow_liquidityTiers_deepCrypto_thinAltcoin_mt5GoldInterbank_andIctPoolNotes() {
        val candles = buildBullishSeries(count = 30, basePrice = 100.0)
        val ictWithPools = IctAnalysis(
            dealingHigh = 148.0,
            dealingLow = 98.0,
            eqhPrice = 148.5,
            eqlPrice = 99.2,
            liquidityEvent = "SSL_SWEEP",
            sweepWickPrice = 99.1,
            dolPrice = 148.5,
            dolSide = "BSL",
            dolLabel = "Đỉnh EQH (BSL)"
        )
        val snapCrypto = simpleSnapshot(currentPrice = 140.0, atrVal = 2.5, rvolVal = 1.2, ict = ictWithPools)

        // 1. Deep crypto liquidity ($600M 24h volume)
        val deepCrypto = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = candles,
            snap = snapCrypto,
            quoteVolume24hUsd = 600_000_000.0,
            isLotUnit = false
        )
        assertTrue("Expected deep tier, got: ${deepCrypto.liquidityTierVi}", deepCrypto.liquidityTierVi.contains("Cực Sâu"))
        assertTrue("Expected low slippage, got: ${deepCrypto.slippageRiskVi}", deepCrypto.slippageRiskVi.contains("rất thấp"))

        // 2. Thin altcoin ($2M 24h volume) -> warns slippage
        val thinAlt = VolumeFlowAnalyzer.analyze(
            symbol = "MICRO/USDT",
            candles = candles,
            snap = snapCrypto,
            quoteVolume24hUsd = 2_000_000.0,
            isLotUnit = false
        )
        assertTrue("Expected thin tier, got: ${thinAlt.liquidityTierVi}", thinAlt.liquidityTierVi.contains("Mỏng"))
        assertTrue(
            "Expected high slippage warning, got: ${thinAlt.slippageRiskVi}",
            thinAlt.slippageRiskVi.contains("Rủi ro trượt giá cao")
        )

        // 3. MT5 Gold XAU/USD (isLotUnit = true, rvol = 1.2, quoteVolume24hUsd = 0.0) -> Interbank/Deep, NOT thin crypto!
        val snapGold = simpleSnapshot(currentPrice = 2_650.0, atrVal = 18.0, rvolVal = 1.2, ict = ictWithPools)
        val mt5Gold = VolumeFlowAnalyzer.analyze(
            symbol = "XAU/USD",
            candles = candles,
            snap = snapGold,
            quoteVolume24hUsd = 0.0,
            isLotUnit = true
        )
        assertTrue(
            "MT5 Gold must classify as Interbank/Deep, got: ${mt5Gold.liquidityTierVi}",
            mt5Gold.liquidityTierVi.contains("Liên Ngân Hàng")
        )
        assertFalse(
            "MT5 Gold must NEVER be flagged as thin crypto, got: ${mt5Gold.liquidityTierVi}",
            mt5Gold.liquidityTierVi.contains("Mỏng")
        )

        // 4. ICT EQH/EQL/Sweep notes present in pool & summary strings
        assertTrue("Expected BSL/EQH in pool note: ${deepCrypto.liquidityPoolVi}", deepCrypto.liquidityPoolVi.contains("BSL/EQH"))
        assertTrue("Expected SSL/EQL in pool note: ${deepCrypto.liquidityPoolVi}", deepCrypto.liquidityPoolVi.contains("SSL/EQL"))
        assertTrue("Expected SSL sweep note: ${deepCrypto.liquidityPoolVi}", deepCrypto.liquidityPoolVi.contains("quét thanh khoản đáy SSL"))
        assertTrue("Expected sweep & DOL in summary: ${deepCrypto.liquiditySummaryVi}", deepCrypto.liquiditySummaryVi.contains("quét thanh khoản đáy SSL"))
    }

    @Test
    fun volumeFlow_edgeCases_empty_oneBar_zeroVolume_flatCandles_andNan_produceZeroNanOrInfinity() {
        val baseTs = 1_700_000_000_000L

        // 1. Empty list
        val emptyVf = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = emptyList(),
            snap = simpleSnapshot(currentPrice = 0.0, atrVal = 0.0, vwapVal = 0.0, rvolVal = 0.0)
        )
        assertAllVolumeFlowFinite(emptyVf, "empty")
        assertEquals(50.0, emptyVf.buyVolumePct, 1e-6)
        assertEquals(VolumeDominanceSide.BALANCED, emptyVf.dominanceSide)

        // 2. Single-bar candle
        val oneBar = listOf(Candle(baseTs, 100.0, 102.0, 99.0, 101.5, 500.0))
        val oneBarVf = VolumeFlowAnalyzer.analyze("BTC/USDT", oneBar, simpleSnapshot(currentPrice = 101.5))
        assertAllVolumeFlowFinite(oneBarVf, "oneBar")

        // 3. All-zero volume
        val zeroVol = (0 until 25).map { i ->
            Candle(baseTs + i * 60_000L, 100.0 + i, 102.0 + i, 99.0 + i, 101.0 + i, volume = 0.0)
        }
        val zeroVolVf = VolumeFlowAnalyzer.analyze("BTC/USDT", zeroVol, simpleSnapshot(currentPrice = 125.0))
        assertAllVolumeFlowFinite(zeroVolVf, "zeroVol")
        assertEquals(50.0, zeroVolVf.buyVolumePct, 1e-6)

        // 4. Completely flat candles (open == high == low == close)
        val flat = (0 until 25).map { i ->
            Candle(baseTs + i * 60_000L, 100.0, 100.0, 100.0, 100.0, volume = 500.0)
        }
        val flatVf = VolumeFlowAnalyzer.analyze("BTC/USDT", flat, simpleSnapshot(currentPrice = 100.0, atrVal = 0.0))
        assertAllVolumeFlowFinite(flatVf, "flat")
        assertEquals(50.0, flatVf.buyVolumePct, 1e-6)
        assertEquals(0.0, flatVf.cmf20, 1e-6)
        assertEquals(50.0, flatVf.mfi14, 1e-6)

        // 5. NaN / Infinity polluted candles & snapshot
        val dirty = (0 until 25).map { i ->
            Candle(
                timestampMs = baseTs + i * 60_000L,
                open = if (i % 3 == 0) Double.NaN else 100.0,
                high = if (i % 4 == 0) Double.POSITIVE_INFINITY else 102.0,
                low = if (i % 5 == 0) Double.NEGATIVE_INFINITY else 98.0,
                close = if (i % 2 == 0) Double.NaN else 101.0,
                volume = if (i % 3 == 0) Double.NaN else Double.POSITIVE_INFINITY,
                takerBuyVolume = Double.NaN
            )
        }
        val dirtySnap = simpleSnapshot(
            currentPrice = Double.NaN,
            atrVal = Double.POSITIVE_INFINITY,
            vwapVal = Double.NaN,
            rvolVal = Double.NaN,
            swingHigh = Double.NaN,
            swingLow = Double.NaN,
            ict = IctAnalysis(
                eqhPrice = Double.NaN,
                eqlPrice = Double.POSITIVE_INFINITY,
                dolPrice = Double.NaN,
                sweepWickPrice = Double.NaN,
                liquidityEvent = "SSL_SWEEP"
            )
        )
        val dirtyVf = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = dirty,
            snap = dirtySnap,
            quoteVolume24hUsd = Double.NaN,
            isLotUnit = false
        )
        assertAllVolumeFlowFinite(dirtyVf, "nanDirty")
    }

    @Test
    fun defaultAnalysisEngine_analyzeCandles_populatesVolumeFlowAndNarrativeWithoutAlteringScoring() {
        val rawCandles = buildBullishSeries(count = 80, basePrice = 200.0)
        val enriched = IndicatorCalculator.enrich(rawCandles)
        val livePrice = enriched.last().close
        val limits = MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = livePrice)
        val ticker = MarketPairTicker(
            symbol = "SOL/USDT",
            price = livePrice,
            change24h = 4.5,
            high24h = livePrice * 1.03,
            low24h = livePrice * 0.96,
            volumeUsdt = 450_000_000.0
        )

        // Direct baseline scoring
        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, livePrice)
        val expectedScored = QuantitativeSignalScorer.evaluate(snap, "SOL/USDT", MarketMode.FUTURES, leverage = 5)

        val engine = DefaultAnalysisEngine()
        val rec = engine.analyzeCandles(
            symbol = "SOL/USDT",
            timeframe = "4h",
            candles = rawCandles,
            livePrice = livePrice,
            balanceUsd = 10_000.0,
            leverage = 5,
            marketMode = MarketMode.FUTURES,
            limits = limits,
            quoteCurrency = "USDT",
            ticker = ticker
        )

        // Existing quantitative scoring invariants strictly preserved
        assertEquals(expectedScored.recommendedSide, rec.recommendedSide)
        assertEquals(expectedScored.confluenceScore, rec.confluenceScore)
        assertEquals(expectedScored.winProbability, rec.winProbability)
        assertEquals(expectedScored.signalGrade, rec.signalGrade)

        // VolumeFlowAnalysis populated cleanly
        assertAllVolumeFlowFinite(rec.volumeFlow, "defaultAnalysisEngine")
        assertEquals(VolumeDominanceSide.BUYERS, rec.volumeFlow.dominanceSide)
        assertEquals(450_000_000.0, rec.volumeFlow.quoteVolume24hUsd, 1e-6)
        assertTrue(rec.volumeFlow.dominanceVerdictVi.isNotBlank())
        assertTrue(rec.volumeFlow.moneyFlowSummaryVi.isNotBlank())
        assertTrue(rec.volumeFlow.liquiditySummaryVi.isNotBlank())

        // AdvisorNarrativeGenerator includes volume & money flow insights in Chapter 1
        val narrative = AdvisorNarrativeGenerator.generate(rec, livePrice)
        assertTrue(
            "Narrative trendBody must include volume/money flow bullet",
            narrative.trendBody.contains("Áp lực Mua/Bán, Dòng tiền & Thanh khoản")
        )
        assertTrue(narrative.trendBody.contains(rec.volumeFlow.dominanceVerdictVi))
        assertTrue(narrative.trendBody.contains(rec.volumeFlow.liquidityTierVi))
    }

    // =========================================================================
    // C. ALLOCATED CAPITAL BUDGET ($100 / $10,000) & CUSTOM DEMO BALANCE
    // =========================================================================

    @Test
    fun autoBotConfig_resolveCapitalBudget_uncapped_capped_partial_exhausted_andOverAllocated() {
        // 1. Uncapped (allocatedCapitalUsd = 0.0) -> full $10,000 wallet
        val uncapped = AutoBotConfig(allocatedCapitalUsd = 0.0).resolveCapitalBudget(
            walletEquityUsd = 10_000.0,
            walletAvailableUsd = 10_000.0,
            openMarginUsedUsd = 0.0
        )
        assertFalse(uncapped.isCapped)
        assertEquals(10_000.0, uncapped.effectiveEquityUsd, 1e-6)
        assertEquals(10_000.0, uncapped.effectiveAvailableUsd, 1e-6)

        // 2. Capped $100 / $10,000 with 0 open margin
        val cappedFresh = AutoBotConfig(allocatedCapitalUsd = 100.0).resolveCapitalBudget(
            walletEquityUsd = 10_000.0,
            walletAvailableUsd = 10_000.0,
            openMarginUsedUsd = 0.0
        )
        assertTrue(cappedFresh.isCapped)
        assertEquals(100.0, cappedFresh.effectiveEquityUsd, 1e-6)
        assertEquals(100.0, cappedFresh.effectiveAvailableUsd, 1e-6)

        // 3. Partial deployment: openMarginUsed = $60 out of $100 cap on $10,000 wallet -> $40 left (NOT $9,940!)
        val partial = AutoBotConfig(allocatedCapitalUsd = 100.0).resolveCapitalBudget(
            walletEquityUsd = 10_000.0,
            walletAvailableUsd = 9_940.0,
            openMarginUsedUsd = 60.0
        )
        assertTrue(partial.isCapped)
        assertEquals(100.0, partial.effectiveEquityUsd, 1e-6)
        assertEquals(40.0, partial.effectiveAvailableUsd, 1e-6)

        // 4. Exhausted cap: openMarginUsed = $105 >= $100 cap -> $0 available
        val exhausted = AutoBotConfig(allocatedCapitalUsd = 100.0).resolveCapitalBudget(
            walletEquityUsd = 10_000.0,
            walletAvailableUsd = 9_895.0,
            openMarginUsedUsd = 105.0
        )
        assertTrue(exhausted.isCapped)
        assertEquals(100.0, exhausted.effectiveEquityUsd, 1e-6)
        assertEquals(0.0, exhausted.effectiveAvailableUsd, 1e-6)

        // 5. Over-allocated cap ($500 requested on $80 real wallet) -> safely clamped to $80
        val overAllocated = AutoBotConfig(allocatedCapitalUsd = 500.0).resolveCapitalBudget(
            walletEquityUsd = 80.0,
            walletAvailableUsd = 75.0,
            openMarginUsedUsd = 5.0
        )
        assertTrue(overAllocated.isCapped)
        assertEquals(80.0, overAllocated.effectiveEquityUsd, 1e-6)
        assertTrue(overAllocated.effectiveAvailableUsd <= 80.0)
        assertEquals(75.0, overAllocated.effectiveAvailableUsd, 1e-6)

        // 6. Negative / NaN cap safely treated as uncapped
        val nanCap = AutoBotConfig(allocatedCapitalUsd = Double.NaN).resolveCapitalBudget(10_000.0, 9_500.0, 500.0)
        assertFalse(nanCap.isCapped)
        assertEquals(10_000.0, nanCap.effectiveEquityUsd, 1e-6)
        assertEquals(9_500.0, nanCap.effectiveAvailableUsd, 1e-6)
    }

    @Test
    fun autoTraderEngine_evaluate_allocated100OutOf10000_sizesStrictlyFrom100Budget() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val cfg = AutoBotConfig(
            maxPositions = 2,
            capitalPerTradePct = 30.0,
            riskPerTradePct = 1.5,
            minConfluenceScore = 55,
            minWinProbability = 68,
            allocatedCapitalUsd = 100.0
        )

        // Part A: Risk-bound trade ($100 * 1.5% = $1.50 max SL loss; margin <= $30)
        val ethCand = makeEligibleCandidate(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            price = 2_000.0,
            stopLoss = 1_960.0, // 2% SL distance = $40/ETH
            tp2 = 2_120.0
        )
        val resRiskBound = engine.evaluate(
            scannerResults = listOf(ethCand),
            openPositions = emptyList(),
            config = cfg,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, ref -> MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = ref) },
            autoEnabled = true
        )
        assertEquals(1, resRiskBound.ordersToOpen.size)
        val order1 = resRiskBound.ordersToOpen.single()
        val maxSlLossUsd = abs(order1.entryPrice - order1.stopLoss) * order1.amount
        assertTrue("Margin must be <= $30 (30% of $100), got ${order1.marginRequired}", order1.marginRequired <= 30.0 + 1e-6)
        assertTrue("Max SL loss must be <= $1.50 (1.5% of $100), got $maxSlLossUsd", maxSlLossUsd <= 1.50 + 1e-3)
        assertTrue("Must NOT be sized from $10,000 equity (margin would be ~$1,500)", order1.marginRequired < 50.0)

        // Part B: Capital-cap-bound trade (tight SL so riskAmt is large; capAmt must cap margin at <= $30, NOT $3,000!)
        val tightSlCand = makeEligibleCandidate(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            price = 100.0,
            stopLoss = 99.5, // 0.5% tight SL
            tp2 = 103.0
        )
        val resCapBound = engine.evaluate(
            scannerResults = listOf(tightSlCand),
            openPositions = emptyList(),
            config = cfg.copy(riskPerTradePct = 10.0),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, ref -> MarketLimits(minAmount = 0.01, minCost = 5.0, marginPerUnit = ref) },
            autoEnabled = true
        )
        assertEquals(1, resCapBound.ordersToOpen.size)
        val order2 = resCapBound.ordersToOpen.single()
        assertTrue("Margin must be capped at <= $30.00, got ${order2.marginRequired}", order2.marginRequired <= 30.0 + 1e-6)
        assertTrue("Expected meaningful capped margin near $30, got ${order2.marginRequired}", order2.marginRequired >= 25.0)
    }

    @Test
    fun autoTraderEngine_evaluate_exhaustedAllocatedCap_blocksNewOrdersWithVietnameseSkipReason() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val cfg = AutoBotConfig(
            maxPositions = 3,
            capitalPerTradePct = 30.0,
            riskPerTradePct = 1.5,
            minConfluenceScore = 55,
            minWinProbability = 68,
            allocatedCapitalUsd = 100.0
        )
        // Existing position already holds $100 margin, even though wallet still has $9,900 free
        val existingPos = PositionItem(
            id = "pos_existing_1",
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.005,
            entryPrice = 100_000.0,
            markPrice = 100_000.0,
            liqPrice = 80_000.0,
            stopLoss = 98_000.0,
            initialStopLoss = 98_000.0,
            tp1Price = 102_000.0,
            takeProfit = 105_000.0,
            tp3Price = 108_000.0,
            marginUsed = 100.0,
            notionalValue = 500.0
        )
        val solCand = makeEligibleCandidate(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            price = 150.0,
            stopLoss = 147.0,
            tp2 = 160.0
        )

        val res = engine.evaluate(
            scannerResults = listOf(solCand),
            openPositions = listOf(existingPos),
            config = cfg,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 9_900.0,
            limitsProvider = { _, ref -> MarketLimits(minAmount = 0.01, minCost = 5.0, marginPerUnit = ref) },
            autoEnabled = true
        )

        assertTrue("Expected 0 new orders when $100 cap is exhausted", res.ordersToOpen.isEmpty())
        assertEquals(1, res.topCandidates.size)
        assertFalse(res.topCandidates.single().eligible)
        assertTrue(
            "Expected Vietnamese exhausted-cap skip reason, got: ${res.topCandidates.single().skipReason}",
            res.topCandidates.single().skipReason.contains("Đã dùng hết vốn cấp cho Bot")
        )
    }

    @Test
    fun autoTraderEngine_evaluate_twoOrdersWith60PctCap_totalMarginNeverExceedsAllocated100() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val cfg = AutoBotConfig(
            maxPositions = 2,
            capitalPerTradePct = 60.0,
            riskPerTradePct = 20.0,
            minConfluenceScore = 55,
            minWinProbability = 68,
            allocatedCapitalUsd = 100.0
        )
        val cand1 = makeEligibleCandidate(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            price = 2_000.0,
            stopLoss = 1_960.0,
            tp2 = 2_120.0,
            rankScore = 95.0
        )
        val cand2 = makeEligibleCandidate(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            price = 100.0,
            stopLoss = 98.0,
            tp2 = 108.0,
            rankScore = 90.0
        )

        val res = engine.evaluate(
            scannerResults = listOf(cand1, cand2),
            openPositions = emptyList(),
            config = cfg,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, ref -> MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = ref) },
            autoEnabled = true
        )

        assertEquals(2, res.ordersToOpen.size)
        val m1 = res.ordersToOpen[0].marginRequired
        val m2 = res.ordersToOpen[1].marginRequired
        val totalMargin = m1 + m2
        assertTrue("Order 1 margin ($m1) must be <= $60.0", m1 <= 60.0 + 1e-6)
        assertTrue("Order 2 margin ($m2) must be <= remaining budget ($40.0)", m2 <= 40.0 + 1e-6)
        assertTrue(
            "Total deployed margin ($totalMargin) across 2 orders must NEVER exceed $100.0 cap",
            totalMargin <= 100.0 + 1e-6
        )
    }

    @Test
    fun botStateStore_allocatedCapitalUsd_roundTripAndLegacyJsonDefaultZero() {
        val tempDir = Files.createTempDirectory("bot_state_alloc_test").toFile()
        try {
            val logger = DefaultAppLogger(isDebugBuild = false)
            val store1 = BotStateStore(tempDir, logger)

            // 1. Round-trip allocatedCapitalUsd = 100.0
            val savedCfg = AutoBotConfig(
                maxPositions = 3,
                capitalPerTradePct = 25.0,
                riskPerTradePct = 1.2,
                minConfluenceScore = 60,
                minWinProbability = 70,
                allocatedCapitalUsd = 100.0
            )
            store1.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PersistedBotState(walletBalance = 10_000.0, autoBotConfig = savedCfg)
            )
            val reloaded = BotStateStore(tempDir, logger).loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertEquals(100.0, reloaded.autoBotConfig.allocatedCapitalUsd, 1e-6)
            assertEquals(25.0, reloaded.autoBotConfig.capitalPerTradePct, 1e-6)
            assertEquals(1.2, reloaded.autoBotConfig.riskPerTradePct, 1e-6)

            // 2. Legacy JSON without "allocatedCapitalUsd" defaults cleanly to 0.0
            val legacyFile = store1.stateFileFor(TradingPlatform.MT5, AccountEnv.TESTNET)
            val legacyJson = JSONObject().apply {
                put("walletBalance", 10_000.0)
                put("activeSymbol", "XAU/USD")
                put("autoBotConfig", JSONObject().apply {
                    put("maxPositions", 2)
                    put("capitalPerTradePct", 30.0)
                    put("riskPerTradePct", 1.5)
                })
            }
            legacyFile.writeText(legacyJson.toString(2), Charsets.UTF_8)
            val reloadedLegacy = BotStateStore(tempDir, logger).loadState(TradingPlatform.MT5, AccountEnv.TESTNET)
            assertEquals(0.0, reloadedLegacy.autoBotConfig.allocatedCapitalUsd, 1e-6)

            // 3. Negative value in JSON is sanitized to 0.0
            val negFile = store1.stateFileFor(TradingPlatform.BYBIT, AccountEnv.TESTNET)
            val negJson = JSONObject().apply {
                put("walletBalance", 5_000.0)
                put("autoBotConfig", JSONObject().apply {
                    put("allocatedCapitalUsd", -250.0)
                })
            }
            negFile.writeText(negJson.toString(2), Charsets.UTF_8)
            val reloadedNeg = BotStateStore(tempDir, logger).loadState(TradingPlatform.BYBIT, AccountEnv.TESTNET)
            assertEquals(0.0, reloadedNeg.autoBotConfig.allocatedCapitalUsd, 1e-6)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun positionManager_resetAccount_customDemoBalances100And25_floorClampAt10_andDefault10000() {
        val pm = PositionManager()
        assertEquals(10_000.0, pm.walletBalance, 1e-6)

        // Custom Demo balance $100
        pm.resetAccount(100.0)
        assertEquals(100.0, pm.walletBalance, 1e-6)
        assertEquals(100.0, pm.availableBalance(), 1e-6)

        // Custom Demo balance $25
        pm.resetAccount(25.0)
        assertEquals(25.0, pm.walletBalance, 1e-6)
        assertEquals(25.0, pm.availableBalance(), 1e-6)

        // Below floor ($2.0 and negative) -> clamped to $10.0 floor
        pm.resetAccount(2.0)
        assertEquals(10.0, pm.walletBalance, 1e-6)

        pm.resetAccount(-50.0)
        assertEquals(10.0, pm.walletBalance, 1e-6)

        // Non-finite -> safe fallback $10,000.0
        pm.resetAccount(Double.NaN)
        assertEquals(10_000.0, pm.walletBalance, 1e-6)

        // Default parameter remains $10,000.0
        pm.resetAccount(250.0)
        assertEquals(250.0, pm.walletBalance, 1e-6)
        pm.resetAccount()
        assertEquals(10_000.0, pm.walletBalance, 1e-6)
    }

    @Test
    fun appContainer_allocatedCapital100_persistsToDisk_updatesSizingParams_andCapsAutoBotCycle() = runBlocking {
        val tempDir = Files.createTempDirectory("app_container_alloc100_test").toFile()
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L

        val mockKlinesJson = JSONArray().apply {
            for (i in 0 until 80) {
                val o = 100.0 + i * 0.6
                val c = o + 0.8
                val h = c + 0.2
                val l = o - 0.2
                put(
                    JSONArray()
                        .put(baseTs + i * stepMs)
                        .put(String.format(Locale.US, "%.2f", o))
                        .put(String.format(Locale.US, "%.2f", h))
                        .put(String.format(Locale.US, "%.2f", l))
                        .put(String.format(Locale.US, "%.2f", c))
                        .put("1500.0")
                        .put(baseTs + (i + 1) * stepMs - 1L)
                        .put("180000.0")
                        .put(400)
                        .put("1050.0") // 70% taker buy volume
                        .put("126000.0")
                        .put("0")
                )
            }
        }.toString()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/fapi/v1/klines", "/api/v3/klines" -> mockKlinesJson
                    "/fapi/v1/ticker/24hr", "/api/v3/ticker/24hr" ->
                        """[
                            {"symbol":"BTCUSDT","lastPrice":"148.0","priceChangePercent":"2.5","highPrice":"150.0","lowPrice":"140.0","quoteVolume":"600000000"},
                            {"symbol":"ETHUSDT","lastPrice":"2000.0","priceChangePercent":"3.0","highPrice":"2050.0","lowPrice":"1950.0","quoteVolume":"400000000"},
                            {"symbol":"SOLUSDT","lastPrice":"100.0","priceChangePercent":"4.0","highPrice":"104.0","lowPrice":"96.0","quoteVolume":"250000000"}
                        ]"""
                    "/fapi/v1/exchangeInfo", "/api/v3/exchangeInfo" ->
                        """{"symbols":[]}"""
                    else -> """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()

        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = mockClient
        )
        try {
            // Confirm default Testnet wallet starts at $10,000
            assertEquals(10_000.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)

            // 1. Save allocatedCapitalUsd = $100 (while keeping auto disabled first to inspect sizing deterministically)
            val targetCfg = AutoBotConfig(
                maxPositions = 2,
                capitalPerTradePct = 60.0,
                riskPerTradePct = 20.0,
                minConfluenceScore = 55,
                minWinProbability = 68,
                allocatedCapitalUsd = 100.0
            )
            val saveRes = container.autoBotRepository.saveConfig(targetCfg, enable = false)
            assertTrue("Expected saveConfig Success, got $saveRes", saveRes is AppResult.Success)
            assertEquals(100.0, container.autoBotRepository.status.value.config.allocatedCapitalUsd, 1e-6)

            // 2. Verify persistence on disk
            val persisted = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertEquals(100.0, persisted.autoBotConfig.allocatedCapitalUsd, 1e-6)

            // 3. Verify AppContainer's sizingParamsProvider feeds effectiveEquityUsd = $100 into MarketRepository analysis
            val refreshRes = container.marketRepository.refreshNow(forceOhlcv = true)
            assertTrue("Expected refreshNow Success, got $refreshRes", refreshRes is AppResult.Success)
            val rec = container.marketRepository.recommendation.value
            assertNotNull("Recommendation should be populated after refreshNow", rec)
            assertTrue(
                "TradeRecommendation marginRequired (${rec!!.marginRequired}) must reflect $100 cap (<= $60), NOT $10,000 ($6,000)!",
                rec.marginRequired <= 60.0 + 1e-6
            )
            assertTrue("VolumeFlow must be populated on MarketRepository recommendation", rec.volumeFlow.isRealTakerFlow)

            // 4. Enable AutoBot & run evaluateCycle with 2 eligible candidates on $10,000 wallet with $100 cap
            val enableRes = container.autoBotRepository.saveConfig(targetCfg, enable = true)
            assertTrue(enableRes is AppResult.Success)

            // Clear any positions opened by background scan triggered on enable, or measure total cap directly
            val positionsBefore = container.portfolioRepository.positions.value
            val totalBefore = positionsBefore.sumOf { it.marginUsed }
            assertTrue(
                "Any positions opened immediately on enable must still obey $100 cap, got $totalBefore",
                totalBefore <= 100.0 + 1e-6
            )

            // Run explicit evaluateCycle with 2 fresh high-score candidates
            val c1 = makeEligibleCandidate("ETH/USDT", TradeSide.LONG, 2_000.0, 1_960.0, 2_120.0, rankScore = 96.0)
            val c2 = makeEligibleCandidate("SOL/USDT", TradeSide.LONG, 100.0, 98.0, 108.0, rankScore = 92.0)
            val evalRes = container.autoBotRepository.evaluateCycle(listOf(c1, c2))
            assertTrue(evalRes is AppResult.Success)

            val allOpen = container.portfolioRepository.positions.value
            assertTrue("Expected at least 1 position opened by AutoBot", allOpen.isNotEmpty())
            val totalMarginDeployed = allOpen.sumOf { it.marginUsed }
            assertTrue(
                "Total margin deployed ($totalMarginDeployed) across all open positions must NEVER exceed $100.0 allocated cap!",
                totalMarginDeployed <= 100.0 + 1e-6
            )

            // 5. Even if maxPositions is raised to 5 and another candidate arrives, total margin stays <= $100
            container.autoBotRepository.saveConfig(targetCfg.copy(maxPositions = 5), enable = true)
            val c3 = makeEligibleCandidate("ADA/USDT", TradeSide.LONG, 0.50, 0.49, 0.54, rankScore = 99.0)
            container.autoBotRepository.evaluateCycle(listOf(c3))
            val totalAfterThird = container.portfolioRepository.positions.value.sumOf { it.marginUsed }
            assertTrue(
                "Total deployed margin ($totalAfterThird) after 3rd candidate must NEVER exceed $100.0 cap!",
                totalAfterThird <= 100.0 + 1e-6
            )
        } finally {
            container.shutdown()
            mockClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // D. ADVERSARIAL AUDIT REGRESSION SUITE (v5.3 HARDENING)
    // =========================================================================

    @Test
    fun binanceWsKline_parsesTakerBuyVolumeV_andVolumeFlowAnalyzerProtectsBullishFormingBar() {
        // 1. Direct Binance WS kline inner "k" object parsing (uppercase "V" = taker buy base volume)
        val wsKlineJson = JSONObject(
            """
            {
              "t": 1700000000000,
              "o": "60000.0",
              "h": "61200.0",
              "l": "59900.0",
              "c": "61100.0",
              "v": "2500.0",
              "V": "1875.0",
              "x": false
            }
            """.trimIndent()
        )
        val parsed = BinanceWebSocketManager.parseKlineObject(wsKlineJson)
        assertNotNull("Expected valid kline pair", parsed)
        val (wsCandle, isClosed) = parsed!!
        assertFalse(isClosed)
        assertEquals(2500.0, wsCandle.volume, 1e-6)
        assertEquals(1875.0, wsCandle.takerBuyVolume, 1e-6)

        // Clamping when malformed "V" > "v"
        val overTakerJson = JSONObject(
            """{"t":1700003600000,"o":"100","h":"105","l":"99","c":"104","v":"500.0","V":"800.0","x":true}"""
        )
        val (clampedCandle, closedFlag) = BinanceWebSocketManager.parseKlineObject(overTakerJson)!!
        assertTrue(closedFlag)
        assertEquals(500.0, clampedCandle.takerBuyVolume, 1e-6)

        // 2. Mixed REST (real takerBuyVolume > 0) + forming bullish WS bar with missing takerBuyVolume = 0.0
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L
        val mixedCandles = (0 until 30).map { i ->
            if (i < 29) {
                Candle(
                    timestampMs = baseTs + i * stepMs,
                    open = 100.0,
                    high = 104.0,
                    low = 99.0,
                    close = 103.5,
                    volume = 1_000.0,
                    takerBuyVolume = 750.0 // 75% real taker buy
                )
            } else {
                // Huge bullish forming bar where WS omitted "V" -> takerBuyVolume == 0.0
                Candle(
                    timestampMs = baseTs + i * stepMs,
                    open = 103.5,
                    high = 112.0,
                    low = 103.0,
                    close = 111.8,
                    volume = 20_000.0, // dominates the 5-bar & 20-bar window!
                    takerBuyVolume = 0.0
                )
            }
        }
        val vfMixed = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = mixedCandles,
            snap = simpleSnapshot(currentPrice = 111.8, atrVal = 2.5, vwapVal = 102.0),
            quoteVolume24hUsd = 500_000_000.0
        )
        assertAllVolumeFlowFinite(vfMixed, "mixedRestPlusFormingBullish")
        assertTrue("Expected real taker mode active from prior REST bars", vfMixed.isRealTakerFlow)
        assertEquals(VolumeDominanceSide.BUYERS, vfMixed.dominanceSide)
        assertTrue(
            "Forming bullish candle with tb=0 MUST NOT collapse to 0% buy / 100% sell (got buy=${vfMixed.buyVolumePct}%)",
            vfMixed.buyVolumePct > 75.0
        )

        // 3. Genuine pure-sell bar closing right at bar low with tb = 0.0 still counts as 0% buy / 100% sell
        val pureSellTail = mixedCandles.dropLast(1) + Candle(
            timestampMs = baseTs + 29 * stepMs,
            open = 103.5,
            high = 104.0,
            low = 95.0,
            close = 95.0, // exact close at low -> genuine 0% buy
            volume = 20_000.0,
            takerBuyVolume = 0.0
        )
        val vfPureSell = VolumeFlowAnalyzer.analyze(
            symbol = "BTC/USDT",
            candles = pureSellTail,
            snap = simpleSnapshot(currentPrice = 95.0, atrVal = 2.5, vwapVal = 102.0),
            quoteVolume24hUsd = 500_000_000.0
        )
        assertEquals(VolumeDominanceSide.SELLERS, vfPureSell.dominanceSide)
        assertTrue(
            "Exact close-at-low bar with tb=0 should register strong sell dominance (got sell=${vfPureSell.sellVolumePct}%)",
            vfPureSell.sellVolumePct > 65.0
        )
    }

    @Test
    fun defaultPortfolioRepository_resetDemoWallet_reportsClampedAppliedBalanceNotRawInput() {
        val tempDir = Files.createTempDirectory("portfolio_reset_clamp_test").toFile()
        val mockClient = OkHttpClient.Builder().build()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = mockClient
        )
        try {
            val resLow = container.portfolioRepository.resetDemoWallet(2.0)
            assertTrue("Expected Success on Testnet reset, got $resLow", resLow is AppResult.Success)
            val msgLow = (resLow as AppResult.Success).data
            assertEquals(10.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertTrue("Message must report clamped $10.00 balance, got: $msgLow", msgLow.contains("10.00"))
            assertFalse("Message must NOT report raw unclamped $2.00, got: $msgLow", msgLow.contains("$2.00"))

            val resNan = container.portfolioRepository.resetDemoWallet(Double.NaN)
            assertTrue("Expected Success on NaN reset fallback, got $resNan", resNan is AppResult.Success)
            val msgNan = (resNan as AppResult.Success).data
            assertEquals(10_000.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertTrue("Message must report fallback $10,000.00 balance, got: $msgNan", msgNan.contains("10,000.00"))
            assertFalse("Message must NOT contain NaN, got: $msgNan", msgNan.contains("NaN"))
        } finally {
            container.shutdown()
            mockClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun appContainer_saveAllocatedCapitalWithBotOff_immediatelyRefreshesRecommendationWithoutNetwork() = runBlocking {
        val tempDir = Files.createTempDirectory("app_container_instant_refresh_test").toFile()
        val baseTs = 1_700_000_000_000L
        val stepMs = 3_600_000L
        var networkHits = 0

        val mockKlinesJson = JSONArray().apply {
            for (i in 0 until 80) {
                val o = 100.0 + i * 0.6
                val c = o + 0.8
                val h = c + 0.2
                val l = o - 0.2
                put(
                    JSONArray()
                        .put(baseTs + i * stepMs)
                        .put(String.format(Locale.US, "%.2f", o))
                        .put(String.format(Locale.US, "%.2f", h))
                        .put(String.format(Locale.US, "%.2f", l))
                        .put(String.format(Locale.US, "%.2f", c))
                        .put("1500.0")
                        .put(baseTs + (i + 1) * stepMs - 1L)
                        .put("180000.0")
                        .put(400)
                        .put("1050.0")
                        .put("126000.0")
                        .put("0")
                )
            }
        }.toString()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                networkHits++
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/fapi/v1/klines", "/api/v3/klines" -> mockKlinesJson
                    "/fapi/v1/ticker/24hr", "/api/v3/ticker/24hr" ->
                        """[{"symbol":"BTCUSDT","lastPrice":"148.0","priceChangePercent":"2.5","highPrice":"150.0","lowPrice":"140.0","quoteVolume":"600000000"}]"""
                    else -> """{"symbols":[]}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()

        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = mockClient
        )
        try {
            // 1. Initial load with uncapped $10,000 wallet
            val refreshRes = container.marketRepository.refreshNow(forceOhlcv = true)
            assertTrue(refreshRes is AppResult.Success)
            val recFull = container.marketRepository.recommendation.value
            assertNotNull(recFull)
            assertTrue("Expected large margin for $10,000 equity, got ${recFull!!.marginRequired}", recFull.marginRequired > 100.0)

            val hitsBeforeSave = networkHits

            // 2. Save allocatedCapitalUsd = $100 with AutoBot OFF -> MUST refresh recommendation immediately with ZERO network calls!
            val saveRes = container.autoBotRepository.saveConfig(
                AutoBotConfig(
                    capitalPerTradePct = 30.0,
                    riskPerTradePct = 1.5,
                    allocatedCapitalUsd = 100.0
                ),
                enable = false
            )
            assertTrue(saveRes is AppResult.Success)
            assertEquals("Instant config refresh must NOT hit network", hitsBeforeSave, networkHits)

            val recCapped100 = container.marketRepository.recommendation.value
            assertNotNull(recCapped100)
            assertTrue(
                "Recommendation marginRequired (${recCapped100!!.marginRequired}) must immediately drop to <= $30 for $100 cap",
                recCapped100.marginRequired <= 30.0 + 1e-6
            )
            assertTrue(
                "Recommendation suggestedAmount (${recCapped100.suggestedAmount}) must drop well below uncapped (${recFull.suggestedAmount})",
                recCapped100.suggestedAmount < recFull.suggestedAmount * 0.05
            )

            // 3. Sub-$100 cap ($50) MUST size from $50 (<= $15 margin), NOT silently inflate back to $100!
            container.autoBotRepository.saveConfig(
                AutoBotConfig(
                    capitalPerTradePct = 30.0,
                    riskPerTradePct = 10.0,
                    allocatedCapitalUsd = 50.0
                ),
                enable = false
            )
            val recCapped50 = container.marketRepository.recommendation.value!!
            assertTrue(
                "Sub-$100 allocatedCapital ($50) must size <= $15 margin, got ${recCapped50.marginRequired}",
                recCapped50.marginRequired <= 15.0 + 1e-6
            )

            // 4. Verify 0.0 available balance when 100% margin is deployed is respected (NOT replaced with rawEquity)
            val zeroAvailBudget = AutoBotConfig(allocatedCapitalUsd = 0.0).resolveCapitalBudget(
                walletEquityUsd = 10_000.0,
                walletAvailableUsd = 0.0,
                openMarginUsedUsd = 10_000.0
            )
            assertEquals(0.0, zeroAvailBudget.effectiveAvailableUsd, 1e-6)
        } finally {
            container.shutdown()
            mockClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun uiExtensions_parseDecimalAmount_parsesThousandsCommaDecimalsAndRejectsMalformed() {
        assertEquals(100.0, UiExtensions.parseDecimalAmount("100")!!, 1e-6)
        assertEquals(100.5, UiExtensions.parseDecimalAmount("100,5")!!, 1e-6)
        assertEquals(100.5, UiExtensions.parseDecimalAmount("100.5")!!, 1e-6)
        assertEquals(1_000.0, UiExtensions.parseDecimalAmount("1,000")!!, 1e-6)
        assertEquals(10_000.0, UiExtensions.parseDecimalAmount("10,000")!!, 1e-6)
        assertEquals(1_000.5, UiExtensions.parseDecimalAmount("1,000.50")!!, 1e-6)
        assertEquals(1_000.5, UiExtensions.parseDecimalAmount("1.000,50")!!, 1e-6)
        assertEquals(500.0, UiExtensions.parseDecimalAmount("$500")!!, 1e-6)
        assertEquals(-50.0, UiExtensions.parseDecimalAmount("-50")!!, 1e-6)
        assertNull(UiExtensions.parseDecimalAmount(""))
        assertNull(UiExtensions.parseDecimalAmount("   "))
        assertNull(UiExtensions.parseDecimalAmount("."))
        assertNull(UiExtensions.parseDecimalAmount("abc"))
        assertNull(UiExtensions.parseDecimalAmount("NaN"))
        assertNull(UiExtensions.parseDecimalAmount("Infinity"))
    }
}
