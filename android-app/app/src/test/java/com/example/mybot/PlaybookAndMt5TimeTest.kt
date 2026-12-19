package com.example.mybot

import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PlaybookAnalysis
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.AdvisorNarrativeGenerator
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.Mt5SymbolMapper
import com.example.mybot.feature.analysis.domain.Mt5TimeConverter
import com.example.mybot.feature.analysis.domain.PlaybookPriceActionAnalyzer
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.TradingDisciplineGuard
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
import java.io.IOException
import java.nio.file.Files
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure offline JVM verification suite for the trading playbook rules from:
 * - `01_quy_uoc_thoi_gian_va_lenh.md` (MT5 EET/EEST DST -> Vietnam UTC+7 Open Time conversion)
 * - `02_kien_thuc_co_ban.md` (M1 guard, MA 7/34/89 + MA 200 H1+, Hard S&R, Fake Break Traps,
 *   Dinosaur Volume, W/M/Flag/Loa patterns, Unfilled Gaps, PIPs math, Streak Cooldown,
 *   Daily Target/Max Loss, and Spread Guard).
 */
class PlaybookAndMt5TimeTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun simpleSnap(price: Double, atr: Double = 5.0, ema200: Double = price * 0.99): IndicatorSnapshot =
        IndicatorSnapshot(
            currentPrice = price,
            ema21 = price,
            ema50 = price,
            ema200 = ema200,
            ema200Rising = true,
            ema200Falling = false,
            rsiCurr = 55.0,
            rsiPrev = 52.0,
            stochK = 55.0,
            stochD = 50.0,
            macdLine = 1.0,
            macdSig = 0.5,
            macdHist = 0.5,
            macdHistPrev = 0.3,
            atrVal = atr,
            adxVal = 26.0,
            plusDi = 28.0,
            minusDi = 16.0,
            stDir = 1,
            stLine = price - atr * 2.0,
            vwapVal = price,
            rvolVal = 1.4,
            bbWidth = 4.0,
            bbPctB = 0.6,
            swingHigh = price + atr * 4.0,
            swingLow = price - atr * 4.0,
            macroHigh = price + atr * 8.0,
            macroLow = price - atr * 8.0,
            fibRange = atr * 8.0,
            ict = IctAnalysis()
        )

    private fun makeCandidate(
        symbol: String = "BTC/USDT",
        timeframe: String = "4h",
        side: TradeSide = TradeSide.LONG,
        price: Double = 90_000.0,
        atr: Double = 500.0,
        playbook: PlaybookAnalysis = PlaybookAnalysis(),
        mtf: MultiTimeframeAnalysis = MultiTimeframeAnalysis()
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = MarketMode.FUTURES,
        currentPrice = price,
        trendStatus = if (side == TradeSide.LONG) "Tăng mạnh" else "Giảm mạnh",
        marketRegime = "TRENDING",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = "A",
        confluenceScore = 82,
        winProbability = 78,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "MARKET",
        recommendedEntry = price,
        marketEntry = price,
        pullbackEntry = if (side == TradeSide.LONG) price - atr else price + atr,
        deepPullbackEntry = if (side == TradeSide.LONG) price - atr * 1.5 else price + atr * 1.5,
        entryZoneText = "$price",
        entryGuide = "Test",
        stopLoss = if (side == TradeSide.LONG) price - atr * 2.0 else price + atr * 2.0,
        slPct = 1.1,
        slReason = "ATR",
        tp1Price = if (side == TradeSide.LONG) price + atr * 3.0 else price - atr * 3.0,
        tp2Price = if (side == TradeSide.LONG) price + atr * 5.0 else price - atr * 5.0,
        tp3Price = if (side == TradeSide.LONG) price + atr * 7.0 else price - atr * 7.0,
        tp1Pct = 1.6,
        tp2Pct = 2.8,
        tp3Pct = 4.0,
        rrRatio = 2.5,
        tpStrategyGuide = "TP",
        suggestedAmount = 0.05,
        marginRequired = 900.0,
        maxLossUsd = 100.0,
        expectedProfitTp1 = 150.0,
        expectedProfitTp2 = 250.0,
        expectedProfitTp3 = 350.0,
        atr = atr,
        volumeUsdt = 500_000_000.0,
        rvol = 1.5,
        autoRankScore = 85.0,
        mtf = mtf,
        playbook = playbook
    )

    private fun makeHistory(pnlUsd: Double, closeTimestampMs: Long, idx: Int): TradeHistoryItem =
        TradeHistoryItem(
            id = "h_$idx",
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.05,
            marginUsed = 900.0,
            entryPrice = 90_000.0,
            exitPrice = if (pnlUsd >= 0.0) 91_000.0 else 89_000.0,
            pnlUsd = pnlUsd,
            roePct = (pnlUsd / 900.0) * 100.0,
            balanceAfter = 10_000.0 + pnlUsd,
            entryTime = "19/12 10:00:00",
            closeTime = "19/12 11:00:00",
            reason = "Test",
            closeTimestampMs = closeTimestampMs
        )

    // =========================================================================
    // 1. MT5 SERVER TIME (EET/EEST) -> VIETNAM UTC+7 (01_quy_uoc_thoi_gian_va_lenh.md)
    // =========================================================================

    @Test
    fun mt5TimeConverter_matchesAuditedSummerWinterAndDstBoundaryRules() {
        // Exact verified example from 01_quy_uoc_thoi_gian_va_lenh.md:
        // 2026.09.11 16:05:48 (UTC+3 summer) -> 2026-09-11 20:05:48 (UTC+7, +4h)
        val summer = Mt5TimeConverter.convertMt5OpenTimeStringToVn("2026.09.11 16:05:48")
        assertNotNull(summer)
        assertEquals(3, summer!!.serverOffsetHours)
        assertEquals(4, summer.hoursAddedToVn)
        assertEquals("2026-09-11 20:05:48", summer.vnFullText)
        assertEquals("11/09 20:05:48", summer.vnShortText)

        // Winter EET (UTC+2 -> +5h)
        val winter = Mt5TimeConverter.convertMt5OpenTimeStringToVn("2026.12.15 14:30:10")
        assertNotNull(winter)
        assertEquals(2, winter!!.serverOffsetHours)
        assertEquals(5, winter.hoursAddedToVn)
        assertEquals("2026-12-15 19:30:10", winter.vnFullText)

        // Optional explicit broker UTC+3 override in winter (Nov-Dec verification rule)
        val winterOverride = Mt5TimeConverter.convertMt5OpenTimeStringToVn("2026.12.15 14:30:10", serverOffsetOverride = 3)
        assertNotNull(winterOverride)
        assertEquals(3, winterOverride!!.serverOffsetHours)
        assertEquals(4, winterOverride.hoursAddedToVn)
        assertEquals("2026-12-15 18:30:10", winterOverride.vnFullText)

        // 2026 DST boundaries: last Sunday of March = 2026-03-29; last Sunday of October = 2026-10-25
        assertEquals(2, Mt5TimeConverter.resolveMt5ServerOffsetHours(2026, 3, 29, 2))
        assertEquals(3, Mt5TimeConverter.resolveMt5ServerOffsetHours(2026, 3, 29, 3))
        assertEquals(3, Mt5TimeConverter.resolveMt5ServerOffsetHours(2026, 10, 25, 3))
        assertEquals(2, Mt5TimeConverter.resolveMt5ServerOffsetHours(2026, 10, 25, 4))

        // Malformed input returns null safely
        assertNull(Mt5TimeConverter.convertMt5OpenTimeStringToVn("not-a-timestamp"))
    }

    @Test
    fun mt5ExchangeStrategy_fetchOpenPositions_convertsOpenTimeToVietnamUtc7() = runBlocking {
        val bridgeUrl = "http://mock-exness.local:8765"
        val positionsJson = """
            [
              {
                "ticket": 99123,
                "symbol": "XAUUSDm",
                "side": "SHORT",
                "volume": 0.10,
                "entryPrice": 4393.00,
                "markPrice": 4273.00,
                "sl": 4410.00,
                "tp": 4250.00,
                "openTime": "2026.09.11 16:05:48"
              }
            ]
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                when {
                    req.url.encodedPath.endsWith("/api/health") ->
                        jsonResponse(req, 200, """{"ok":true,"balance":10000.0}""")
                    req.url.encodedPath.endsWith("/api/positions") ->
                        jsonResponse(req, 200, positionsJson)
                    else -> throw IOException("Unexpected path: ${req.url}")
                }
            })
            .build()

        try {
            val engine = DefaultAnalysisEngine()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val dispatchers = UnconfinedDispatchers()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, engine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, engine)
            val creds = PlatformCredentials(mt5BridgeUrl = bridgeUrl, exnessSymbolSuffix = "m")

            val verify = mt5.verifyCredentials(AccountEnv.MAINNET, creds)
            assertTrue("Expected mock MT5 bridge verify success", verify.isSuccess)

            val res = mt5.fetchOpenPositions(AccountEnv.MAINNET, creds)
            assertTrue(res.isSuccess)
            val pos = res.getOrNull()!!.single()
            assertEquals("XAU/USD", pos.symbol)
            assertEquals("11/09 20:05:48", pos.entryTime)
            // Verify PnL matches audited doc example: 0.10 lot, 4393 -> 4273 (+120 price = +1200 PIP = +$1,200)
            assertEquals(1200.0, pos.unrealizedPnl(), 0.01)
            assertEquals(1200.0, PriceFormatter.priceDeltaToPips("XAU/USD", 4393.0 - 4273.0), 0.01)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 2. PIP CALCULATOR (02_kien_thuc_co_ban.md)
    // =========================================================================

    @Test
    fun priceFormatter_pipConversions_matchGoldForexJpyAndIndices() {
        // Gold: 1 price = 10 PIP; 0.01 lot × 10 PIP = 1 price × 100 oz × 0.01 = $1.00
        assertEquals(0.1, PriceFormatter.pipSizeFor("XAU/USD"), 1e-9)
        assertEquals(10.0, PriceFormatter.priceDeltaToPips("XAU/USD", 1.0), 1e-6)
        assertEquals(1200.0, PriceFormatter.priceDeltaToPips("XAU/USD", 120.0), 1e-6)
        val goldEcon = Mt5SymbolMapper.computeMt5UnitEconomics("XAU/USD", 2650.0)
        assertEquals(1.0, 1.0 * 0.01 * goldEcon.valuePerPoint, 1e-6)

        // Forex Majors & JPY & Silver & Indices
        assertEquals(25.0, PriceFormatter.priceDeltaToPips("EUR/USD", 0.0025), 1e-6)
        assertEquals(35.0, PriceFormatter.priceDeltaToPips("USD/JPY", 0.35), 1e-6)
        assertEquals(50.0, PriceFormatter.priceDeltaToPips("XAG/USD", 0.50), 1e-6)
        assertEquals(150.0, PriceFormatter.priceDeltaToPips("US30", 150.0), 1e-6)

        assertEquals("+120 PIP", PriceFormatter.formatPips(120.0, signed = true))
        assertEquals("-25.5 PIP", PriceFormatter.formatPips(-25.5, signed = true))
        assertEquals("-- PIP", PriceFormatter.formatPips(Double.NaN))
        assertEquals(0.0, PriceFormatter.priceDeltaToPips("XAU/USD", Double.POSITIVE_INFINITY), 1e-9)
    }

    // =========================================================================
    // 3. PLAYBOOK PRICE ACTION ANALYZER (MA 7/34/89, M1, Cản, Trap, W/Loa, Gap)
    // =========================================================================

    @Test
    fun playbookAnalyzer_m1Guard_maAlignment_ma200HtfAndGapLifecycle() {
        val baseTs = 1_700_000_000_000L
        // 100 steadily rising candles for clear MA7 > MA34 > MA89 alignment
        val risingCandles = (0 until 100).map { i ->
            val o = 1000.0 + i * 2.0
            val c = o + 1.5
            Candle(baseTs + i * 3_600_000L, o, c + 0.6, o - 0.4, c, 1000.0)
        }
        val enriched = IndicatorCalculator.enrich(risingCandles)
        val lastPrice = enriched.last().close

        // 1) M1 skips MA 7/34/89 and sets early-watch warning
        val m1Pb = PlaybookPriceActionAnalyzer.analyze("1m", enriched, simpleSnap(lastPrice, atr = 2.0, ema200 = lastPrice))
        assertTrue(m1Pb.isM1EarlySignalOnly)
        assertEquals("M1_SKIPPED", m1Pb.maAlignment)
        assertEquals("M1_EARLY_WATCH", m1Pb.tradingStyle)
        assertFalse(m1Pb.fvgGapHtfReliable)
        assertTrue(m1Pb.warningsVi.any { it.contains("1M") })

        // 2) H1 confirms MA 7/34/89 BULLISH + MA 200 dynamic S&R anchor + HTF FVG/Gap reliability
        val h1Pb = PlaybookPriceActionAnalyzer.analyze("1h", enriched, simpleSnap(lastPrice, atr = 2.0, ema200 = lastPrice - 1.0))
        assertFalse(h1Pb.isM1EarlySignalOnly)
        assertEquals("BULLISH", h1Pb.maAlignment)
        assertTrue("Expected ma7 > ma34 > ma89", h1Pb.ma7 > h1Pb.ma34 && h1Pb.ma34 > h1Pb.ma89)
        assertTrue("H1 near MA200 must surface dynamic S&R note", h1Pb.ma200DynamicZoneVi.contains("MA200"))
        assertTrue(h1Pb.fvgGapHtfReliable)

        // 3) 5M scalp sets SCALP style and does NOT mark HTF FVG/Gap reliable or MA200 H1 limit
        val m5Pb = PlaybookPriceActionAnalyzer.analyze("5m", enriched, simpleSnap(lastPrice, atr = 2.0, ema200 = lastPrice - 1.0))
        assertEquals("SCALP", m5Pb.tradingStyle)
        assertFalse(m5Pb.fvgGapHtfReliable)
        assertTrue(m5Pb.ma200DynamicZoneVi.isEmpty())

        // 4) Unfilled Bull Gap detected, then erased automatically once filled!
        val withUnfilledGap = risingCandles.toMutableList()
        val prev = withUnfilledGap[95]
        withUnfilledGap[96] = Candle(prev.timestampMs + 3_600_000L, prev.high + 10.0, prev.high + 14.0, prev.high + 9.0, prev.high + 13.0, 1500.0)
        withUnfilledGap[97] = Candle(prev.timestampMs + 7_200_000L, prev.high + 13.0, prev.high + 16.0, prev.high + 11.0, prev.high + 15.0, 1400.0)
        withUnfilledGap[98] = Candle(prev.timestampMs + 10_800_000L, prev.high + 15.0, prev.high + 17.0, prev.high + 12.0, prev.high + 16.0, 1300.0)
        withUnfilledGap[99] = Candle(prev.timestampMs + 14_400_000L, prev.high + 16.0, prev.high + 18.0, prev.high + 14.0, prev.high + 17.0, 1200.0)
        val gapOpenPb = PlaybookPriceActionAnalyzer.analyze("4h", withUnfilledGap, simpleSnap(withUnfilledGap.last().close, atr = 2.0))
        assertTrue("Expected unfilled BULL_GAP", gapOpenPb.hasUnfilledGap)
        assertEquals("BULL_GAP", gapOpenPb.gapDirection)

        val withFilledGap = withUnfilledGap.toMutableList()
        // Bar 98 (closed) drops down and fills the gap below prev.high
        withFilledGap[98] = Candle(prev.timestampMs + 10_800_000L, prev.high + 12.0, prev.high + 13.0, prev.high - 1.0, prev.high + 2.0, 1800.0)
        val gapFilledPb = PlaybookPriceActionAnalyzer.analyze("4h", withFilledGap, simpleSnap(withFilledGap.last().close, atr = 2.0))
        assertFalse("Filled gap MUST be erased automatically", gapFilledPb.hasUnfilledGap)
    }

    @Test
    fun playbookAnalyzer_detectsFakeBreakBullTrap_dinosaurVolume_andBroadeningLoa() {
        val baseTs = 1_700_000_000_000L
        // Build 40 bars with two clear resistance peaks at 105.0 (Hard Resistance) and lows at 95.0
        val candles = MutableList(40) { i ->
            Candle(baseTs + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1000.0)
        }
        // First peak at index 12 (high=105)
        candles[11] = Candle(baseTs + 11 * 3_600_000L, 101.0, 103.0, 100.5, 102.5, 1100.0)
        candles[12] = Candle(baseTs + 12 * 3_600_000L, 102.5, 105.0, 102.0, 104.0, 2200.0)
        candles[13] = Candle(baseTs + 13 * 3_600_000L, 104.0, 104.2, 101.0, 101.5, 1100.0)
        // Second peak at index 24 (high=105.0 -> 2 touches = Hard Resistance)
        candles[23] = Candle(baseTs + 23 * 3_600_000L, 101.5, 103.5, 101.0, 103.0, 1100.0)
        candles[24] = Candle(baseTs + 24 * 3_600_000L, 103.0, 105.0, 102.5, 103.8, 2100.0)
        candles[25] = Candle(baseTs + 25 * 3_600_000L, 103.8, 104.0, 100.5, 101.0, 1100.0)
        // Closed bar (index 38 = n - 2) pierces 105.0 up to 108.5 then closes back at 103.5 with dinosaur volume (3.0x)!
        candles[38] = Candle(baseTs + 38 * 3_600_000L, 104.0, 108.5, 103.0, 103.5, 3500.0)
        candles[39] = Candle(baseTs + 39 * 3_600_000L, 103.5, 104.0, 103.0, 103.6, 1000.0)

        val trapPb = PlaybookPriceActionAnalyzer.analyze("4h", candles, simpleSnap(103.6, atr = 2.0))
        assertEquals("FAKE_BREAK_BULL_TRAP", trapPb.candleSignalType)
        assertTrue(trapPb.isFakeBreakTrapFor(TradeSide.LONG))
        assertFalse(trapPb.isFakeBreakTrapFor(TradeSide.SHORT))
        assertTrue("Expected Dinosaur Volume >= 2.0x on closed bar", trapPb.hasDinosaurVolume)

        // Broadening / Loa pattern: H2 > H1 AND L2 < L1, unbroken inside [L2, H2]
        val loa = MutableList(40) { i ->
            Candle(baseTs + i * 3_600_000L, 100.0, 101.0, 99.0, 100.0, 1000.0)
        }
        // L1 at 8 (96.0), H1 at 14 (104.0), L2 at 22 (91.0 < 96.0), H2 at 30 (110.0 > 104.0)
        loa[8] = Candle(baseTs + 8 * 3_600_000L, 98.0, 98.5, 96.0, 97.5, 1000.0)
        loa[14] = Candle(baseTs + 14 * 3_600_000L, 102.0, 104.0, 101.5, 103.0, 1000.0)
        loa[22] = Candle(baseTs + 22 * 3_600_000L, 94.0, 94.5, 91.0, 93.0, 1000.0)
        loa[30] = Candle(baseTs + 30 * 3_600_000L, 108.0, 110.0, 107.0, 108.5, 1000.0)
        loa[38] = Candle(baseTs + 38 * 3_600_000L, 100.0, 102.0, 99.0, 101.0, 1000.0)
        loa[39] = Candle(baseTs + 39 * 3_600_000L, 101.0, 102.0, 100.0, 101.2, 1000.0)
        val loaPb = PlaybookPriceActionAnalyzer.analyze("4h", loa, simpleSnap(101.2, atr = 2.0))
        assertEquals("BROADENING_LOA", loaPb.chartPattern)
        assertFalse("Unbroken Broadening Loa must NOT be completed", loaPb.patternCompleted)
        assertTrue(loaPb.warningsVi.any { it.contains("Loa") })
    }

    // =========================================================================
    // 4. DISCIPLINE GUARD & AUTOBOT PLAYBOOK SAFEGUARDS + PERSISTENCE
    // =========================================================================

    @Test
    fun tradingDisciplineGuard_enforcesLossWinStreakCooldown_dailyTarget_andMaxLoss_inUtc7() {
        val vnCal = Calendar.getInstance(TimeZone.getTimeZone("GMT+07:00"), Locale.US).apply {
            set(2026, Calendar.DECEMBER, 19, 15, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = vnCal.timeInMillis

        // 1) 3 consecutive losses closed 10 minutes ago -> PAUSED (20 min remaining)
        val loss3 = listOf(
            makeHistory(-50.0, nowMs - 10 * 60_000L, 1),
            makeHistory(-40.0, nowMs - 40 * 60_000L, 2),
            makeHistory(-30.0, nowMs - 70 * 60_000L, 3)
        )
        val cfg = AutoBotConfig(enforceStreakCooldown = true)
        val snapLoss = TradingDisciplineGuard.evaluate(loss3, cfg, 10_000.0, nowMs)
        assertTrue("3 consecutive losses must trigger cooling-off pause", snapLoss.isPaused)
        assertEquals(3, snapLoss.consecutiveLosses)
        assertEquals(20, snapLoss.remainingCooldownMin)
        assertEquals(-120.0, snapLoss.todayPnlUsd, 0.01)

        // After 31 minutes elapsed -> cooldown expires cleanly!
        val snapAfter = TradingDisciplineGuard.evaluate(loss3, cfg, 10_000.0, nowMs + 21 * 60_000L)
        assertFalse("Pause must expire cleanly after 30 minutes", snapAfter.isPaused)

        // 2) 4 consecutive wins closed 5 minutes ago -> 15-min euphoria guard (10 min remaining)
        val win4 = listOf(
            makeHistory(60.0, nowMs - 5 * 60_000L, 1),
            makeHistory(50.0, nowMs - 25 * 60_000L, 2),
            makeHistory(40.0, nowMs - 45 * 60_000L, 3),
            makeHistory(30.0, nowMs - 65 * 60_000L, 4)
        )
        val snapWin = TradingDisciplineGuard.evaluate(win4, cfg, 10_000.0, nowMs)
        assertTrue("4 consecutive wins must trigger 15-min stabilization pause", snapWin.isPaused)
        assertEquals(4, snapWin.consecutiveWins)
        assertEquals(10, snapWin.remainingCooldownMin)

        // 3) Daily Profit Target (+3.0%) hit -> PAUSED
        val targetCfg = AutoBotConfig(enforceStreakCooldown = false, dailyProfitTargetPct = 3.0)
        val snapTarget = TradingDisciplineGuard.evaluate(
            listOf(makeHistory(320.0, nowMs - 2 * 60_000L, 1)),
            targetCfg,
            10_000.0,
            nowMs
        )
        assertTrue("Daily profit target hit must pause AutoBot", snapTarget.isPaused)
        assertTrue(snapTarget.pauseReasonVi.contains("target", ignoreCase = true))

        // 4) Daily Max Loss (-2.0%) hit -> PAUSED
        val maxLossCfg = AutoBotConfig(enforceStreakCooldown = false, dailyMaxLossPct = 2.0)
        val snapMaxLoss = TradingDisciplineGuard.evaluate(
            listOf(makeHistory(-210.0, nowMs - 2 * 60_000L, 1)),
            maxLossCfg,
            10_000.0,
            nowMs
        )
        assertTrue("Daily max loss breach must stop AutoBot", snapMaxLoss.isPaused)
        assertTrue(snapMaxLoss.pauseReasonVi.contains("giới hạn lỗ ngày", ignoreCase = true))
    }

    @Test
    fun autoTraderEngine_enforcesPlaybookTrapLoaM1SpreadGuards_andAdvisorIncludesPlaybook() {
        val engine = AutoTraderEngine(DefaultAnalysisEngine())
        val limits = MarketLimits(minAmount = 0.001, minCost = 5.0, contractSize = 1.0, valuePerPoint = 1.0, marginPerUnit = 90_000.0)
        val cfgOn = AutoBotConfig(enforcePlaybookGuards = true, enforceLiquidityFilter = false)

        // 1) Fake Break Bull Trap blocks LONG
        val trapCand = makeCandidate(
            side = TradeSide.LONG,
            playbook = PlaybookAnalysis(candleSignalType = "FAKE_BREAK_BULL_TRAP", summaryVi = "Bẫy Bull Trap")
        )
        val trapRes = engine.evaluate(
            scannerResults = listOf(trapCand),
            openPositions = emptyList(),
            config = cfgOn,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits }
        )
        assertTrue("Fake Break Bull Trap must block AutoBot LONG", trapRes.ordersToOpen.isEmpty())
        assertTrue(trapRes.topCandidates.first().skipReason.contains("Fake Break", ignoreCase = true))

        // 2) Unbroken Broadening Loa blocks AutoBot
        val loaCand = makeCandidate(
            playbook = PlaybookAnalysis(chartPattern = "BROADENING_LOA", patternCompleted = false)
        )
        val loaRes = engine.evaluate(
            scannerResults = listOf(loaCand),
            openPositions = emptyList(),
            config = cfgOn,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits }
        )
        assertTrue("Unbroken Loa pattern must block AutoBot", loaRes.ordersToOpen.isEmpty())
        assertTrue(loaRes.topCandidates.first().skipReason.contains("Loa", ignoreCase = true))

        // 3) M1 unaligned signal blocked by Playbook guard
        val m1Cand = makeCandidate(
            timeframe = "1m",
            playbook = PlaybookAnalysis(isM1EarlySignalOnly = true),
            mtf = MultiTimeframeAnalysis(executionTimeframe = "1m", htfAlignment = "NEUTRAL")
        )
        val m1Res = engine.evaluate(
            scannerResults = listOf(m1Cand),
            openPositions = emptyList(),
            config = cfgOn,
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits }
        )
        assertTrue("Unaligned M1 noise must block AutoBot", m1Res.ordersToOpen.isEmpty())
        assertTrue(m1Res.topCandidates.first().skipReason.contains("1M"))

        // 4) MT5 Exness extreme spread (> 35% ATR) blocks AutoBot
        val goldCand = makeCandidate(symbol = "XAU/USD", price = 2650.0, atr = 5.0)
        val goldLimits = MarketLimits(minAmount = 0.01, minCost = 1.0, contractSize = 100.0, valuePerPoint = 100.0, marginPerUnit = 265_000.0, isLotUnit = true)
        val spreadRes = engine.evaluate(
            scannerResults = listOf(goldCand),
            openPositions = emptyList(),
            config = cfgOn,
            platform = TradingPlatform.MT5,
            marketMode = MarketMode.FUTURES,
            leverage = 100,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> goldLimits },
            liveSpreadBySymbol = mapOf("XAU/USD" to 2.5) // 2.5 / 5.0 = 50% ATR > 35%
        )
        assertTrue("Extreme Exness spread (50% ATR) must block entry", spreadRes.ordersToOpen.isEmpty())
        assertTrue(spreadRes.topCandidates.first().skipReason.contains("Spread", ignoreCase = true))

        // 5) Turning enforcePlaybookGuards = false allows candidate cleanly
        val bypassRes = engine.evaluate(
            scannerResults = listOf(trapCand),
            openPositions = emptyList(),
            config = cfgOn.copy(enforcePlaybookGuards = false),
            platform = TradingPlatform.BINANCE,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            totalEquityUsd = 10_000.0,
            availableBalanceUsd = 10_000.0,
            limitsProvider = { _, _ -> limits }
        )
        assertEquals(1, bypassRes.ordersToOpen.size)

        // 6) AdvisorNarrative embeds Playbook summary, MA200 anchor & No-Negative-DCA discipline
        val recWithPb = makeCandidate(
            playbook = PlaybookAnalysis(
                maAlignment = "BULLISH",
                ma200DynamicZoneVi = "Cản động MA200 (4H @ 89,000.00): canh kê Limit",
                tradingStyle = "SWING",
                tradingStyleLabelVi = "Swing 4H (Vol nhỏ)",
                summaryVi = "MA 7/34/89 ▲ Tăng • Breakout Tăng"
            )
        )
        val narrative = AdvisorNarrativeGenerator.generate(recWithPb)
        assertTrue(narrative.trendBody.contains("MA 7/34/89"))
        assertTrue(narrative.levelsBody.contains("MA200"))
        assertTrue(narrative.manageBody.contains("DCA âm"))
    }

    @Test
    fun botStateStore_persistsDisciplineConfigAndHistoryCloseTimestamp() {
        val tempDir = Files.createTempDirectory("playbook_state_store").toFile()
        try {
            val store = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = true))
            val cfg = AutoBotConfig(
                enforcePlaybookGuards = false,
                enforceStreakCooldown = false,
                dailyProfitTargetPct = 4.5,
                dailyMaxLossPct = 2.5
            )
            val hist = listOf(makeHistory(125.0, 1_766_100_000_000L, 1))
            store.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PersistedBotState(autoBotConfig = cfg, history = hist)
            )
            val loaded = store.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertFalse(loaded.autoBotConfig.enforcePlaybookGuards)
            assertFalse(loaded.autoBotConfig.enforceStreakCooldown)
            assertEquals(4.5, loaded.autoBotConfig.dailyProfitTargetPct, 1e-6)
            assertEquals(2.5, loaded.autoBotConfig.dailyMaxLossPct, 1e-6)
            assertEquals(1_766_100_000_000L, loaded.history.single().closeTimestampMs)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
