package com.example.mybot.feature.analysis

import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.feature.analysis.domain.AdvisorNarrativeGenerator
import com.example.mybot.feature.analysis.domain.AuditedIctAnalyzer
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.MarketCapRanker
import com.example.mybot.feature.analysis.domain.Mt5SymbolMapper
import com.example.mybot.feature.analysis.domain.QuantitativeSignalScorer
import com.example.mybot.feature.analysis.domain.TradePlanBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Audited Mathematical Invariant Suite verifying all 9 pure-Kotlin quant & ICT invariants
 * in `com.example.mybot.feature.analysis.domain.*`.
 */
class QuantAndIctCleanEngineTest {

    private fun utcMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
        cal.clear()
        cal.set(year, month1Based - 1, day, hour, minute, 0)
        return cal.timeInMillis
    }

    private fun buildTrendingBullCandles(count: Int = 260, basePrice: Double = 500.0): List<Candle> {
        val candles = ArrayList<Candle>(count)
        var prevClose = basePrice
        val startMs = utcMs(2026, 5, 1, 0, 0)
        for (i in 0 until count) {
            val drift = 0.55 + 0.35 * sin(i * 0.23)
            val close = prevClose + drift
            val open = prevClose
            val body = abs(close - open)
            val high = max(open, close) + 0.45 + 0.25 * body
            val low = min(open, close) - 0.30 - 0.15 * body
            val vol = 1000.0 + 350.0 * abs(sin(i * 0.31)) + if (i == count - 1) 700.0 else 0.0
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

    private fun mirrorCandles(src: List<Candle>, mirrorAxis: Double): List<Candle> = src.map { c ->
        Candle(
            timestampMs = c.timestampMs,
            open = mirrorAxis - c.open,
            high = mirrorAxis - c.low,
            low = mirrorAxis - c.high,
            close = mirrorAxis - c.close,
            volume = c.volume
        )
    }

    @Test
    fun invariant1_bullBearMirrorSymmetry_exactZeroDelta() {
        val bullRaw = buildTrendingBullCandles(count = 260, basePrice = 500.0)
        val bearRaw = mirrorCandles(bullRaw, mirrorAxis = 1600.0)

        val bullEnriched = IndicatorCalculator.enrich(bullRaw)
        val bearEnriched = IndicatorCalculator.enrich(bearRaw)
        val bLast = bullEnriched.last()
        val sLast = bearEnriched.last()

        assertEquals(100.0, bLast.rsi + sLast.rsi, 1e-6)
        assertEquals(100.0, bLast.stochK + sLast.stochK, 1e-6)
        assertEquals(100.0, bLast.stochD + sLast.stochD, 1e-6)
        assertEquals(bLast.adx, sLast.adx, 1e-6)
        assertEquals(bLast.plusDi, sLast.minusDi, 1e-6)
        assertEquals(bLast.minusDi, sLast.plusDi, 1e-6)
        assertEquals(0.0, bLast.macdLine + sLast.macdLine, 1e-6)
        assertEquals(0.0, bLast.macdHist + sLast.macdHist, 1e-6)
        assertEquals(-bLast.supertrendDir, sLast.supertrendDir)
        assertEquals(1.0, bLast.bbPctB + sLast.bbPctB, 1e-6)

        val fixedNow = utcMs(2026, 6, 15, 14, 0)
        val bullSnap = QuantitativeSignalScorer.extractSnapshot(bullEnriched, bLast.close, fixedNow)
        val bearSnap = QuantitativeSignalScorer.extractSnapshot(bearEnriched, sLast.close, fixedNow)

        val bullSig = QuantitativeSignalScorer.evaluate(bullSnap, "BTC/USDT", MarketMode.FUTURES, 5)
        val bearSig = QuantitativeSignalScorer.evaluate(bearSnap, "BTC/USDT", MarketMode.FUTURES, 5)

        assertEquals(TradeSide.LONG, bullSig.recommendedSide)
        assertEquals(TradeSide.SHORT, bearSig.recommendedSide)
        assertEquals(0, abs(bullSig.confluenceScore - bearSig.confluenceScore))
        assertEquals(0, abs(bullSig.winProbability - bearSig.winProbability))
        assertEquals(bullSig.pillars.bullTotal, bearSig.pillars.bearTotal, 1e-6)
        assertEquals(bullSig.pillars.bearTotal, bearSig.pillars.bullTotal, 1e-6)
        assertEquals(bullSig.pillars.trendPts, bearSig.pillars.trendPts, 1e-6)
        assertEquals(bullSig.pillars.adxDiPts, bearSig.pillars.adxDiPts, 1e-6)
        assertEquals(bullSig.pillars.momentumPts, bearSig.pillars.momentumPts, 1e-6)
        assertEquals(bullSig.pillars.volumeVwapPts, bearSig.pillars.volumeVwapPts, 1e-6)
        assertEquals(bullSig.pillars.ictPts, bearSig.pillars.ictPts, 1e-6)
    }

    @Test
    fun invariant2_exact100PointFivePillarBudget_longAndShort() {
        val maxBullIct = IctAnalysis(
            dealingHigh = 110.0,
            dealingLow = 90.0,
            equilibrium50 = 100.0,
            dealingRangePct = 30.0,
            priceZone = "DISCOUNT",
            inBullOte = true,
            hasBullFvg = true,
            bullFvgLow = 98.5,
            bullFvgHigh = 99.8,
            bullFvgCreatingLow = 97.5,
            hasBullOb = true,
            bullObLow = 98.0,
            bullObHigh = 99.5,
            bullObMt = 98.75,
            bullObWick = 97.2,
            liquidityEvent = "SSL_SWEEP",
            mssBullish = true,
            isKillzoneActive = true,
            isMacroWindow = true,
            isNyLunch = false
        )
        val maxBullSnap = IndicatorSnapshot(
            currentPrice = 100.0,
            ema21 = 99.0,
            ema50 = 97.0,
            ema200 = 92.0,
            ema200Rising = true,
            ema200Falling = false,
            rsiCurr = 32.0,
            rsiPrev = 28.0,
            stochK = 40.0,
            stochD = 25.0,
            macdLine = 1.2,
            macdSig = 0.8,
            macdHist = 0.4,
            macdHistPrev = 0.2,
            atrVal = 2.0,
            adxVal = 30.0,
            plusDi = 32.0,
            minusDi = 12.0,
            stDir = 1,
            stLine = 95.0,
            vwapVal = 99.0,
            rvolVal = 1.5,
            bbWidth = 4.0,
            bbPctB = 0.55,
            swingHigh = 110.0,
            swingLow = 90.0,
            macroHigh = 115.0,
            macroLow = 85.0,
            fibRange = 20.0,
            ict = maxBullIct
        )

        val bullSig = QuantitativeSignalScorer.evaluate(maxBullSnap, "BTC/USDT", MarketMode.FUTURES, 5)
        assertEquals(TradeSide.LONG, bullSig.recommendedSide)
        assertEquals(26.0, bullSig.pillars.trendPts, 1e-6)
        assertEquals(14.0, bullSig.pillars.adxDiPts, 1e-6)
        assertEquals(20.0, bullSig.pillars.momentumPts, 1e-6)
        assertEquals(14.0, bullSig.pillars.volumeVwapPts, 1e-6)
        assertEquals(26.0, bullSig.pillars.ictPts, 1e-6)
        assertEquals(100.0, bullSig.pillars.bullTotal, 1e-6)
        assertEquals(0.0, bullSig.pillars.bearTotal, 1e-6)
        assertEquals(98, bullSig.confluenceScore)

        val maxBearIct = IctAnalysis(
            dealingHigh = 110.0,
            dealingLow = 90.0,
            equilibrium50 = 100.0,
            dealingRangePct = 70.0,
            priceZone = "PREMIUM",
            inBearOte = true,
            hasBearFvg = true,
            bearFvgLow = 100.2,
            bearFvgHigh = 101.5,
            bearFvgCreatingHigh = 102.5,
            hasBearOb = true,
            bearObLow = 100.5,
            bearObHigh = 102.0,
            bearObMt = 101.25,
            bearObWick = 102.8,
            liquidityEvent = "BSL_SWEEP",
            mssBearish = true,
            isKillzoneActive = true,
            isMacroWindow = true,
            isNyLunch = false
        )
        val maxBearSnap = IndicatorSnapshot(
            currentPrice = 100.0,
            ema21 = 101.0,
            ema50 = 103.0,
            ema200 = 108.0,
            ema200Rising = false,
            ema200Falling = true,
            rsiCurr = 68.0,
            rsiPrev = 72.0,
            stochK = 60.0,
            stochD = 75.0,
            macdLine = -1.2,
            macdSig = -0.8,
            macdHist = -0.4,
            macdHistPrev = -0.2,
            atrVal = 2.0,
            adxVal = 30.0,
            plusDi = 12.0,
            minusDi = 32.0,
            stDir = -1,
            stLine = 105.0,
            vwapVal = 101.0,
            rvolVal = 1.5,
            bbWidth = 4.0,
            bbPctB = 0.45,
            swingHigh = 110.0,
            swingLow = 90.0,
            macroHigh = 115.0,
            macroLow = 85.0,
            fibRange = 20.0,
            ict = maxBearIct
        )

        val bearSig = QuantitativeSignalScorer.evaluate(maxBearSnap, "BTC/USDT", MarketMode.FUTURES, 5)
        assertEquals(TradeSide.SHORT, bearSig.recommendedSide)
        assertEquals(26.0, bearSig.pillars.trendPts, 1e-6)
        assertEquals(14.0, bearSig.pillars.adxDiPts, 1e-6)
        assertEquals(20.0, bearSig.pillars.momentumPts, 1e-6)
        assertEquals(14.0, bearSig.pillars.volumeVwapPts, 1e-6)
        assertEquals(26.0, bearSig.pillars.ictPts, 1e-6)
        assertEquals(100.0, bearSig.pillars.bearTotal, 1e-6)
        assertEquals(0.0, bearSig.pillars.bullTotal, 1e-6)
        assertEquals(98, bearSig.confluenceScore)
    }

    @Test
    fun invariant3_closedBarThreeCandleFvgNonRepaintGuard() {
        val baseTs = utcMs(2026, 6, 15, 14, 0)
        val liveBullCandles = listOf(
            Candle(baseTs, 100.0, 101.0, 99.0, 100.2, 100.0),
            Candle(baseTs + 1, 100.2, 101.5, 99.5, 100.5, 100.0),
            Candle(baseTs + 2, 100.5, 101.8, 99.8, 101.0, 100.0),
            Candle(baseTs + 3, 101.0, 102.0, 100.0, 100.5, 100.0),
            Candle(baseTs + 4, 100.5, 109.0, 100.4, 108.5, 250.0),
            Candle(baseTs + 5, 108.5, 111.0, 108.0, 110.0, 180.0)
        )
        val liveBullIct = AuditedIctAnalyzer.analyze(liveBullCandles, 110.0, 2.0, 1.2, baseTs)
        assertFalse("Live bar n-1 must NOT confirm Bullish FVG (i <= n-3 guard)", liveBullIct.hasBullFvg)
        assertFalse("No Bullish OB without confirmed FVG", liveBullIct.hasBullOb)

        val closedBullCandles = liveBullCandles + Candle(baseTs + 6, 110.0, 112.0, 109.0, 111.0, 150.0)
        val closedBullIct = AuditedIctAnalyzer.analyze(closedBullCandles, 111.0, 2.0, 1.2, baseTs)
        assertTrue("Closed 3-bar Bullish FVG must be detected", closedBullIct.hasBullFvg)
        assertEquals(102.0, closedBullIct.bullFvgLow, 1e-6)
        assertEquals(108.0, closedBullIct.bullFvgHigh, 1e-6)
        assertTrue("Bullish OB must attach to confirmed FVG", closedBullIct.hasBullOb)

        val liveBearCandles = mirrorCandles(liveBullCandles, 200.0)
        val liveBearIct = AuditedIctAnalyzer.analyze(liveBearCandles, 90.0, 2.0, 1.2, baseTs)
        assertFalse("Live bar n-1 must NOT confirm Bearish FVG", liveBearIct.hasBearFvg)

        val closedBearCandles = mirrorCandles(closedBullCandles, 200.0)
        val closedBearIct = AuditedIctAnalyzer.analyze(closedBearCandles, 89.0, 2.0, 1.2, baseTs)
        assertTrue("Closed 3-bar Bearish FVG must be detected", closedBearIct.hasBearFvg)
        assertEquals(92.0, closedBearIct.bearFvgLow, 1e-6)
        assertEquals(98.0, closedBearIct.bearFvgHigh, 1e-6)
        assertTrue(closedBearIct.hasBearOb)
    }

    @Test
    fun invariant4_distantFvgYieldsZeroPoints() {
        val distantBullIct = IctAnalysis(
            dealingHigh = 110.0,
            dealingLow = 90.0,
            equilibrium50 = 100.0,
            dealingRangePct = 50.0,
            priceZone = "EQUILIBRIUM",
            hasBullFvg = true,
            bullFvgLow = 78.0,
            bullFvgHigh = 80.0,
            hasBullOb = true,
            bullObLow = 76.0,
            bullObHigh = 78.0
        )
        val snapBull = IndicatorSnapshot(
            currentPrice = 100.0,
            ema21 = 99.0,
            ema50 = 98.0,
            ema200 = 95.0,
            ema200Rising = true,
            ema200Falling = false,
            rsiCurr = 55.0,
            rsiPrev = 53.0,
            stochK = 55.0,
            stochD = 50.0,
            macdLine = 0.5,
            macdSig = 0.3,
            macdHist = 0.2,
            macdHistPrev = 0.1,
            atrVal = 1.0,
            adxVal = 25.0,
            plusDi = 25.0,
            minusDi = 15.0,
            stDir = 1,
            stLine = 97.0,
            vwapVal = 99.0,
            rvolVal = 1.1,
            bbWidth = 3.0,
            bbPctB = 0.55,
            swingHigh = 105.0,
            swingLow = 95.0,
            macroHigh = 110.0,
            macroLow = 90.0,
            fibRange = 10.0,
            ict = distantBullIct
        )
        val resBull = QuantitativeSignalScorer.evaluate(snapBull, "BTC/USDT", MarketMode.FUTURES, 5)
        assertEquals(0.0, resBull.pillars.ictPts, 1e-6)

        val distantBearIct = IctAnalysis(
            dealingHigh = 110.0,
            dealingLow = 90.0,
            equilibrium50 = 100.0,
            dealingRangePct = 50.0,
            priceZone = "EQUILIBRIUM",
            hasBearFvg = true,
            bearFvgLow = 120.0,
            bearFvgHigh = 122.0,
            hasBearOb = true,
            bearObLow = 122.0,
            bearObHigh = 124.0
        )
        val snapBear = snapBull.copy(
            ema21 = 101.0,
            ema50 = 102.0,
            ema200 = 105.0,
            ema200Rising = false,
            ema200Falling = true,
            rsiCurr = 45.0,
            rsiPrev = 47.0,
            stochK = 45.0,
            stochD = 50.0,
            macdLine = -0.5,
            macdSig = -0.3,
            macdHist = -0.2,
            macdHistPrev = -0.1,
            plusDi = 15.0,
            minusDi = 25.0,
            stDir = -1,
            stLine = 103.0,
            vwapVal = 101.0,
            bbPctB = 0.45,
            ict = distantBearIct
        )
        val resBear = QuantitativeSignalScorer.evaluate(snapBear, "BTC/USDT", MarketMode.FUTURES, 5)
        assertEquals(TradeSide.SHORT, resBear.recommendedSide)
        assertEquals(0.0, resBear.pillars.ictPts, 1e-6)
    }

    @Test
    fun invariant5_bearishObWithoutFvgGuard() {
        val baseTs = utcMs(2026, 6, 15, 14, 0)
        val candles = ArrayList<Candle>()
        var price = 200.0
        for (i in 0 until 20) {
            val isGreen = (i % 4 == 0)
            val open = price
            val close = if (isGreen) price + 0.5 else price - 1.0
            val high = max(open, close) + 2.5
            val low = min(open, close) - 0.5
            candles.add(Candle(baseTs + i * 3_600_000L, open, high, low, close, 1000.0))
            price = close
        }
        val ict = AuditedIctAnalyzer.analyze(candles, price, 2.0, 1.0, baseTs)
        assertFalse("Overlapping wicks must produce no Bearish FVG", ict.hasBearFvg)
        assertFalse("Without imbalance (FVG), there must be NO Bearish OB", ict.hasBearOb)
        assertEquals(0.0, ict.bearObHigh, 1e-9)
        assertEquals(0.0, ict.bearObLow, 1e-9)
    }

    @Test
    fun invariant6_flatZeroVolumeAndTwoCandleNanFreeSafety() {
        val baseTs = utcMs(2026, 6, 15, 14, 0)
        val flatCandles = List(30) { i ->
            Candle(baseTs + i * 3_600_000L, 100.0, 100.0, 100.0, 100.0, 0.0)
        }
        val twoCandles = listOf(
            Candle(baseTs, 0.0000085, 0.0000085, 0.0000085, 0.0000085, 0.0),
            Candle(baseTs + 3_600_000L, 0.0000085, 0.0000085, 0.0000085, 0.0000085, 0.0)
        )

        for (input in listOf(flatCandles, twoCandles)) {
            val enriched = IndicatorCalculator.enrich(input)
            assertEquals(input.size, enriched.size)
            for (c in enriched) {
                assertTrue(c.ema21.isFinite())
                assertTrue(c.ema50.isFinite())
                assertTrue(c.ema200.isFinite())
                assertTrue(c.rsi.isFinite())
                assertTrue(c.stochK.isFinite())
                assertTrue(c.stochD.isFinite())
                assertTrue(c.macdLine.isFinite())
                assertTrue(c.macdSignal.isFinite())
                assertTrue(c.macdHist.isFinite())
                assertTrue(c.atr.isFinite())
                assertTrue(c.adx.isFinite())
                assertTrue(c.plusDi.isFinite())
                assertTrue(c.minusDi.isFinite())
                assertTrue(c.supertrendLine.isFinite())
                assertTrue(c.vwap.isFinite())
                assertTrue(c.rvol.isFinite())
                assertTrue(c.bbUpper.isFinite())
                assertTrue(c.bbMid.isFinite())
                assertTrue(c.bbLower.isFinite())
                assertTrue(c.bbWidth.isFinite())
                assertTrue(c.bbPctB.isFinite())
                assertEquals(50.0, c.rsi, 1e-6)
                assertEquals(0.0, c.bbWidth, 1e-6)
                assertEquals(0.5, c.bbPctB, 1e-6)
                assertEquals(1.0, c.rvol, 1e-6)
            }

            val lastPrice = enriched.last().close
            val snap = QuantitativeSignalScorer.extractSnapshot(enriched, lastPrice, baseTs)
            val sig = QuantitativeSignalScorer.evaluate(snap, "PEPE/USDT", MarketMode.FUTURES, 5)
            assertEquals(sig.pillars.bullTotal, sig.pillars.bearTotal, 1e-6)

            val plan = TradePlanBuilder.buildPlan(
                symbol = "PEPE/USDT",
                timeframe = "4h",
                snap = snap,
                signal = sig,
                balanceUsd = 10_000.0,
                leverage = 5,
                marketMode = MarketMode.FUTURES,
                limits = MarketLimits()
            )
            assertTrue(plan.stopLoss.isFinite() && plan.stopLoss > 0.0)
            assertTrue(plan.tp1Price.isFinite() && plan.tp1Price > 0.0)
            assertTrue(plan.tp2Price.isFinite() && plan.tp2Price > 0.0)
            assertTrue(plan.tp3Price.isFinite() && plan.tp3Price > 0.0)
            assertTrue(plan.suggestedAmount.isFinite())
        }
    }

    @Test
    fun invariant7_strictMonotonicNonOverlappingLevelsAcrossAllAssetClassesAndAdvisorNarrative() {
        data class AssetCase(
            val symbol: String,
            val basePrice: Double,
            val platform: TradingPlatform
        )

        val cases = listOf(
            AssetCase("BTC/USDT", 86_500.0, TradingPlatform.BINANCE),
            AssetCase("PEPE/USDT", 0.0000085, TradingPlatform.BINANCE),
            AssetCase("XAU/USD", 2_918.50, TradingPlatform.MT5),
            AssetCase("EUR/USD", 1.08420, TradingPlatform.MT5),
            AssetCase("USD/JPY", 149.420, TradingPlatform.MT5)
        )
        val fixedNow = utcMs(2026, 6, 15, 14, 0)

        for (tc in cases) {
            val scale = tc.basePrice / 500.0
            val bullRaw = buildTrendingBullCandles(120, 500.0).map { c ->
                c.copy(
                    open = c.open * scale,
                    high = c.high * scale,
                    low = c.low * scale,
                    close = c.close * scale
                )
            }
            val bearRaw = mirrorCandles(bullRaw, mirrorAxis = bullRaw.last().close * 2.2)

            for (raw in listOf(bullRaw, bearRaw)) {
                val enriched = IndicatorCalculator.enrich(raw)
                val curr = enriched.last().close
                val snap = QuantitativeSignalScorer.extractSnapshot(enriched, curr, fixedNow)
                val sig = QuantitativeSignalScorer.evaluate(snap, tc.symbol, MarketMode.FUTURES, 20)
                val econ = Mt5SymbolMapper.resolveUnitEconomics(tc.symbol, curr, tc.platform)
                val limits = MarketLimits(
                    minAmount = if (econ.isLotUnit) 0.01 else 0.001,
                    minCost = 5.0,
                    contractSize = econ.contractSize,
                    valuePerPoint = econ.valuePerPoint,
                    marginPerUnit = econ.marginPerUnit,
                    isLotUnit = econ.isLotUnit
                )
                val plan = TradePlanBuilder.buildPlan(
                    symbol = tc.symbol,
                    timeframe = "4h",
                    snap = snap,
                    signal = sig,
                    balanceUsd = 10_000.0,
                    leverage = 20,
                    marketMode = MarketMode.FUTURES,
                    limits = limits,
                    quoteCurrency = econ.quoteCurrency
                )

                if (plan.recommendedSide == TradeSide.LONG) {
                    assertTrue("${tc.symbol} LONG SL > 0", plan.stopLoss > 0.0)
                    assertTrue("${tc.symbol} LONG SL < deepPullback", plan.stopLoss < plan.deepPullbackEntry)
                    assertTrue("${tc.symbol} LONG deepPullback <= pullback", plan.deepPullbackEntry <= plan.pullbackEntry)
                    assertTrue("${tc.symbol} LONG pullback < market", plan.pullbackEntry < plan.marketEntry)
                    assertTrue("${tc.symbol} LONG market < tp1", plan.marketEntry < plan.tp1Price)
                    assertTrue("${tc.symbol} LONG tp1 < tp2", plan.tp1Price < plan.tp2Price)
                    assertTrue("${tc.symbol} LONG tp2 < tp3", plan.tp2Price < plan.tp3Price)
                } else {
                    assertTrue("${tc.symbol} SHORT tp3 > 0", plan.tp3Price > 0.0)
                    assertTrue("${tc.symbol} SHORT tp3 < tp2", plan.tp3Price < plan.tp2Price)
                    assertTrue("${tc.symbol} SHORT tp2 < tp1", plan.tp2Price < plan.tp1Price)
                    assertTrue("${tc.symbol} SHORT tp1 < market", plan.tp1Price < plan.marketEntry)
                    assertTrue("${tc.symbol} SHORT market < pullback", plan.marketEntry < plan.pullbackEntry)
                    assertTrue("${tc.symbol} SHORT pullback <= deepPullback", plan.pullbackEntry <= plan.deepPullbackEntry)
                    assertTrue("${tc.symbol} SHORT deepPullback < SL", plan.deepPullbackEntry < plan.stopLoss)
                }

                val narrative = AdvisorNarrativeGenerator.generate(plan, curr)
                assertTrue(narrative.trendTag.isNotBlank())
                assertTrue(narrative.trendBody.contains(econ.quoteCurrency))
                assertTrue(narrative.levelsTag.isNotBlank())
                assertTrue(narrative.levelsBody.isNotBlank())
                assertTrue(narrative.tpAdvice.contains(econ.quoteCurrency))
                assertTrue(narrative.tp1Body.contains(econ.quoteCurrency))
                assertTrue(narrative.tp2Body.contains(econ.quoteCurrency))
                assertTrue(narrative.tp3Body.contains(econ.quoteCurrency))
                assertTrue(narrative.manageTag.contains(econ.quoteCurrency))
                assertTrue(narrative.manageBody.contains("Tình huống 3"))
            }
        }
    }

    @Test
    fun invariant8_xauUsd010LotSizingAndMt5UnitEconomics() {
        val entryPrice = 2900.0
        val atrVal = 15.0 / 1.8
        val snap = IndicatorSnapshot(
            currentPrice = entryPrice,
            ema21 = 2890.0,
            ema50 = 2875.0,
            ema200 = 2830.0,
            ema200Rising = true,
            ema200Falling = false,
            rsiCurr = 58.0,
            rsiPrev = 55.0,
            stochK = 60.0,
            stochD = 50.0,
            macdLine = 4.0,
            macdSig = 2.5,
            macdHist = 1.5,
            macdHistPrev = 1.0,
            atrVal = atrVal,
            adxVal = 28.0,
            plusDi = 30.0,
            minusDi = 14.0,
            stDir = 1,
            stLine = 2870.0,
            vwapVal = 2892.0,
            rvolVal = 1.3,
            bbWidth = 3.5,
            bbPctB = 0.65,
            swingHigh = 2940.0,
            swingLow = 2885.0 + 0.35 * atrVal,
            macroHigh = 2960.0,
            macroLow = 2850.0,
            fibRange = 55.0,
            ict = IctAnalysis()
        )
        val sig = QuantitativeSignalScorer.evaluate(snap, "XAU/USD", MarketMode.FUTURES, 100)
        assertEquals(TradeSide.LONG, sig.recommendedSide)

        val xauEcon = Mt5SymbolMapper.computeMt5UnitEconomics("XAU/USD", entryPrice)
        assertEquals(100.0, xauEcon.contractSize, 1e-6)
        assertEquals(100.0, xauEcon.valuePerPoint, 1e-6)
        assertEquals(290_000.0, xauEcon.marginPerUnit, 1e-6)
        assertEquals("USD", xauEcon.quoteCurrency)
        assertTrue(xauEcon.isLotUnit)

        val limits = MarketLimits(
            minAmount = 0.01,
            minCost = 5.0,
            contractSize = xauEcon.contractSize,
            valuePerPoint = xauEcon.valuePerPoint,
            marginPerUnit = xauEcon.marginPerUnit,
            isLotUnit = true
        )
        val plan = TradePlanBuilder.buildPlan(
            symbol = "XAU/USD",
            timeframe = "4h",
            snap = snap,
            signal = sig,
            balanceUsd = 10_000.0,
            leverage = 100,
            marketMode = MarketMode.FUTURES,
            limits = limits,
            quoteCurrency = "USD",
            riskPerTrade = 0.015,
            maxExposure = 0.30
        )

        assertEquals(2885.00, plan.stopLoss, 0.01)
        assertEquals(0.10, plan.suggestedAmount, 1e-6)
        assertEquals(150.0, plan.maxLossUsd, 0.05)
        assertEquals(100.0, plan.contractSize, 1e-6)
        assertEquals(100.0, plan.valuePerPoint, 1e-6)
        assertEquals("USD", plan.quoteCurrency)
        assertTrue(plan.isLotUnit)

        val usdJpy = Mt5SymbolMapper.computeMt5UnitEconomics("USD/JPY", 150.0)
        assertEquals(100_000.0, usdJpy.contractSize, 1e-6)
        assertEquals(100_000.0 / 150.0, usdJpy.valuePerPoint, 1e-6)
        assertEquals(100_000.0, usdJpy.marginPerUnit, 1e-6)

        val eurJpy = Mt5SymbolMapper.computeMt5UnitEconomics("EUR/JPY", 162.0, usdJpyRate = 152.0)
        assertEquals(100_000.0 / 152.0, eurJpy.valuePerPoint, 1e-6)
        assertEquals((100_000.0 * 162.0) / 152.0, eurJpy.marginPerUnit, 1e-6)

        assertEquals(19, Mt5SymbolMapper.DEFAULT_SYMBOLS.size)
        assertEquals("XAU/USD", Mt5SymbolMapper.normalizeCanonical("GOLD"))
        assertEquals("XAU/USD", Mt5SymbolMapper.normalizeCanonical("XAUUSDm"))
        assertEquals("WTI/USD", Mt5SymbolMapper.normalizeCanonical("USOIL"))
        assertEquals("NAS100", Mt5SymbolMapper.normalizeCanonical("USTEC"))
        assertEquals("SPX500", Mt5SymbolMapper.normalizeCanonical("US500"))
        assertEquals("EUR/USD", Mt5SymbolMapper.normalizeCanonical("EURUSD"))
        assertEquals("OANDA:XAUUSD", Mt5SymbolMapper.toTradingViewSymbol("XAU/USD", TradingPlatform.MT5))
        assertEquals("FX:EURUSD", Mt5SymbolMapper.toTradingViewSymbol("EUR/USD", TradingPlatform.MT5))
        assertEquals("TVC:DJI", Mt5SymbolMapper.toTradingViewSymbol("US30", TradingPlatform.MT5))
        assertEquals("NASDAQ:NDX", Mt5SymbolMapper.toTradingViewSymbol("NAS100", TradingPlatform.MT5))
        assertEquals("BINANCE:BTCUSDT", Mt5SymbolMapper.toTradingViewSymbol("BTC/USDT", TradingPlatform.BINANCE))
        assertEquals("BINANCE:BTCUSDT.P", Mt5SymbolMapper.toTradingViewSymbol("BTC/USDT", TradingPlatform.BINANCE, MarketMode.FUTURES))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BYBIT"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("OKX"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BITGET"))
    }

    @Test
    fun invariant9_marketCapRankerAndNyKillzonesMacros() {
        assertTrue(MarketCapRanker.isStablecoin("USDC/USDT"))
        assertTrue(MarketCapRanker.isStablecoin("EUR/USDT"))
        assertTrue(MarketCapRanker.isStablecoin("FDUSD/USDT"))
        assertFalse(MarketCapRanker.isStablecoin("EUR/USD"))
        assertFalse(MarketCapRanker.isStablecoin("GBP/USD"))
        assertFalse(MarketCapRanker.isStablecoin("XAU/USD"))
        assertFalse(MarketCapRanker.isStablecoin("USD/JPY"))
        assertFalse(MarketCapRanker.isStablecoin("US30"))
        assertFalse(MarketCapRanker.isStablecoin("BTC/USDT"))

        assertEquals(1 to "Tier 1 (Mega-Cap)", MarketCapRanker.classifyTier("BTC/USDT"))
        assertEquals(1 to "Tier 1 (Mega-Cap)", MarketCapRanker.classifyTier("XAU/USD"))
        assertEquals(1 to "Tier 1 (Mega-Cap)", MarketCapRanker.classifyTier("USD/JPY"))
        assertEquals(2 to "Tier 2 (Large-Cap)", MarketCapRanker.classifyTier("SOL/USDT"))
        assertEquals(2 to "Tier 2 (Large-Cap)", MarketCapRanker.classifyTier("NAS100"))
        assertEquals(3 to "Tier 3 (Mid-Cap)", MarketCapRanker.classifyTier("PEPE/USDT", 35_000_000.0))
        assertEquals(4 to "Tier 4 (Altcoin)", MarketCapRanker.classifyTier("PEPE/USDT", 1_000_000.0))

        // June 15, 2026 -> EDT (UTC-4): 10:00 EDT = 14:00 UTC -> NY AM Killzone + Silver Bullet Macro
        val nyAmMacro = AuditedIctAnalyzer.analyzeTimeWindows(utcMs(2026, 6, 15, 14, 0))
        assertEquals(true, nyAmMacro["isKillzoneActive"])
        assertEquals(true, nyAmMacro["isMacroWindow"])
        assertEquals(false, nyAmMacro["isNyLunch"])

        // 12:30 EDT = 16:30 UTC -> NY Lunch Dead Zone
        val nyLunch = AuditedIctAnalyzer.analyzeTimeWindows(utcMs(2026, 6, 15, 16, 30))
        assertEquals(false, nyLunch["isKillzoneActive"])
        assertEquals(true, nyLunch["isNyLunch"])

        // Jan 15, 2026 -> EST (UTC-5): 03:00 EST = 08:00 UTC -> London Open Killzone + Macro
        val londonMacro = AuditedIctAnalyzer.analyzeTimeWindows(utcMs(2026, 1, 15, 8, 0))
        assertEquals(true, londonMacro["isKillzoneActive"])
        assertEquals(true, londonMacro["isMacroWindow"])
        assertEquals(false, londonMacro["isNyLunch"])
    }
}
