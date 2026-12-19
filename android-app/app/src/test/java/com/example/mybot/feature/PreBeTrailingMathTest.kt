package com.example.mybot.feature

import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.feature.analysis.domain.AuditedIctAnalyzer
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.StructureTrailingStopEngine
import com.example.mybot.feature.wallet.domain.PositionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic pure-JVM mathematical & structural verification suite for Stage 0
 * (Pre-BE Structural Risk Tightening, +0.30R .. < +0.80R) and seamless Stage 0 -> 1 -> 2
 * monotonic progression across Crypto, Micro-cap, Gold, and FX instruments.
 */
class PreBeTrailingMathTest {

    private fun mirrorCandles(src: List<Candle>, mirrorAxis: Double): List<Candle> = src.map { c ->
        c.copy(
            open = mirrorAxis - c.open,
            high = mirrorAxis - c.low,
            low = mirrorAxis - c.high,
            close = mirrorAxis - c.close,
            ema21 = if (c.ema21.isFinite()) mirrorAxis - c.ema21 else Double.NaN,
            ema50 = if (c.ema50.isFinite()) mirrorAxis - c.ema50 else Double.NaN,
            ema200 = if (c.ema200.isFinite()) mirrorAxis - c.ema200 else Double.NaN,
            supertrendLine = if (c.supertrendLine.isFinite()) mirrorAxis - c.supertrendLine else Double.NaN,
            supertrendDir = -c.supertrendDir
        )
    }

    private fun makeBar(
        index: Int,
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        atr: Double,
        ema21: Double = close - atr * 2.0,
        supertrendLine: Double = close - atr * 2.5,
        supertrendDir: Int = -1,
        rvol: Double = 1.2
    ): Candle = Candle(
        timestampMs = 1_700_000_000_000L + index * 3_600_000L,
        open = open,
        high = high,
        low = low,
        close = close,
        volume = 1_000.0,
        ema21 = ema21,
        ema50 = ema21,
        ema200 = ema21,
        atr = atr,
        supertrendLine = supertrendLine,
        supertrendDir = supertrendDir,
        rvol = rvol
    )

    private fun makePosition(
        id: String = "pos_stage0",
        symbol: String = "SOL/USDT",
        side: TradeSide = TradeSide.LONG,
        entryPrice: Double,
        stopLoss: Double,
        initialStopLoss: Double = stopLoss,
        tp1Price: Double = 0.0,
        takeProfit: Double = 0.0,
        amount: Double = 10.0,
        contractSize: Double = 1.0,
        valuePerPoint: Double = 1.0,
        quoteCurrency: String = "USDT",
        isLotUnit: Boolean = false,
        entryTimestampMs: Long = 1_700_000_000_000L,
        syncedFromExchange: Boolean = false,
        entryTimeframe: String = "4h"
    ): PositionItem = PositionItem(
        id = id,
        symbol = symbol,
        side = side,
        marketMode = MarketMode.FUTURES,
        leverage = 5,
        amount = amount,
        entryPrice = entryPrice,
        markPrice = entryPrice,
        liqPrice = 0.0,
        stopLoss = stopLoss,
        initialStopLoss = initialStopLoss,
        tp1Price = tp1Price,
        takeProfit = takeProfit,
        tp3Price = 0.0,
        marginUsed = 200.0,
        notionalValue = 1_000.0,
        contractSize = contractSize,
        valuePerPoint = valuePerPoint,
        quoteCurrency = quoteCurrency,
        isLotUnit = isLotUnit,
        entryTimestampMs = entryTimestampMs,
        syncedFromExchange = syncedFromExchange,
        entryTimeframe = entryTimeframe
    )

    /**
     * Builds 16 heavily-overlapping bars (ZERO FVG/OB) with exactly one confirmed closed-bar
     * swing low at index 9 ([swingLow]), producing swing anchor = `swingLow - 0.20 * atr`.
     */
    private fun buildSwingOnlyCandles(
        swingLow: Double,
        step: Double,
        atr: Double,
        supertrendDir: Int = -1,
        supertrendLine: Double = swingLow - atr * 2.0
    ): List<Candle> {
        val offsets = listOf(
            0.8, 1.3, 1.8, 2.3, 2.8, 3.3, 2.8, 2.0, 1.0,
            0.0, // i = 9: confirmed fractal swing low
            1.2, 2.4, 3.6, 4.8, 6.0, 7.2
        )
        return offsets.mapIndexed { i, off ->
            val l = swingLow + off * step
            makeBar(
                index = i,
                open = l + 0.5 * step,
                high = l + 3.0 * step,
                low = l,
                close = l + 1.0 * step,
                atr = atr,
                ema21 = swingLow,
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir
            )
        }
    }

    /**
     * Builds 16 monotonic-low candles (ZERO swing lows) containing a single unmitigated
     * closed-bar Bull FVG at `i = 10` (`gapLow = 97.2`, `gapHigh = 99.0` at scale 1 around 100)
     * backed by a down-close Order Block at `i = 9` (`obLow = 96.0`, `obHigh = 96.8`).
     */
    private fun buildIctFvgCandles(
        entryBase: Double = 100.0,
        scale: Double = 1.0,
        supertrendDir: Int = -1,
        supertrendLine: Double = entryBase - 12.0 * scale
    ): List<Candle> {
        fun p(v: Double): Double = entryBase + (v - 100.0) * scale
        val atr = 2.0 * scale
        val bars = ArrayList<Candle>(16)
        for (i in 0 until 9) {
            bars.add(
                makeBar(
                    index = i,
                    open = p(92.0 + i * 0.4),
                    high = p(93.2 + i * 0.4),
                    low = p(91.8 + i * 0.4),
                    close = p(92.3 + i * 0.4),
                    atr = atr,
                    ema21 = p(94.0),
                    supertrendLine = supertrendLine,
                    supertrendDir = supertrendDir
                )
            )
        }
        // i = 9: down-close Order Block bar (low 95.8 <= high[7] 96.0 -> no stray FVG at i=8)
        bars.add(
            makeBar(
                index = 9,
                open = p(96.8),
                high = p(97.2),
                low = p(95.8),
                close = p(96.0),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir
            )
        )
        // i = 10: strong displacement candle
        bars.add(
            makeBar(
                index = 10,
                open = p(96.0),
                high = p(101.5),
                low = p(96.0),
                close = p(101.2),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir,
                rvol = 2.0
            )
        )
        // i = 11: low 99.0 > high[9] 97.2 -> confirmed closed-bar Bull FVG [97.2, 99.0]
        bars.add(
            makeBar(
                index = 11,
                open = p(101.2),
                high = p(103.5),
                low = p(99.0),
                close = p(103.0),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir
            )
        )
        // i = 12..15: overlapping continuation above FVG without mitigating it
        bars.add(makeBar(12, p(102.5), p(104.2), p(101.0), p(103.5), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(13, p(103.5), p(104.8), p(102.0), p(104.0), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(14, p(104.0), p(105.0), p(103.0), p(104.5), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(15, p(104.5), p(105.2), p(103.8), p(105.0), atr, p(94.0), supertrendLine, supertrendDir))
        return bars
    }

    /**
     * Builds 16 monotonic-low candles (ZERO swing lows) where the Bull FVG gapLow (`100.4` at
     * scale 1) sits at/above entryPrice so Stage 0 filters out FVG, leaving the down-close
     * Order Block (`obLow = 98.8` -> anchor `98.50`) as the sole ICT Stage 0 anchor.
     */
    private fun buildIctObOnlyCandles(
        entryBase: Double = 100.0,
        scale: Double = 1.0,
        supertrendDir: Int = -1,
        supertrendLine: Double = entryBase - 12.0 * scale
    ): List<Candle> {
        fun p(v: Double): Double = entryBase + (v - 100.0) * scale
        val atr = 2.0 * scale
        val bars = ArrayList<Candle>(16)
        for (i in 0 until 9) {
            bars.add(
                makeBar(
                    index = i,
                    open = p(92.0 + i * 0.4),
                    high = p(93.2 + i * 0.4),
                    low = p(91.8 + i * 0.4),
                    close = p(92.3 + i * 0.4),
                    atr = atr,
                    ema21 = p(94.0),
                    supertrendLine = supertrendLine,
                    supertrendDir = supertrendDir
                )
            )
        }
        // i = 9: down-close OB candle whose high (100.4) starts FVG above entry while close (98.8) is below entry
        bars.add(
            makeBar(
                index = 9,
                open = p(99.8),
                high = p(100.4),
                low = p(95.8),
                close = p(98.8),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir
            )
        )
        // i = 10: displacement candle
        bars.add(
            makeBar(
                index = 10,
                open = p(98.8),
                high = p(103.5),
                low = p(96.2),
                close = p(103.2),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir,
                rvol = 2.0
            )
        )
        // i = 11: low 102.0 > high[9] 100.4 -> Bull FVG [100.4, 102.0] (above entry), OB low = 98.8 (below entry)
        bars.add(
            makeBar(
                index = 11,
                open = p(103.2),
                high = p(104.8),
                low = p(102.0),
                close = p(104.4),
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir
            )
        )
        bars.add(makeBar(12, p(104.0), p(104.9), p(102.5), p(104.2), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(13, p(104.2), p(105.0), p(103.0), p(104.5), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(14, p(104.5), p(105.1), p(103.5), p(104.8), atr, p(94.0), supertrendLine, supertrendDir))
        bars.add(makeBar(15, p(104.8), p(105.2), p(104.0), p(105.0), atr, p(94.0), supertrendLine, supertrendDir))
        return bars
    }

    /**
     * Builds 16 monotonic overlapping bars (ZERO swings, ZERO FVG/OB) so only Supertrend acts
     * as a Stage 0 structural anchor (`supertrendLine - 0.10 * atr`).
     */
    private fun buildSupertrendOnlyCandles(
        entryBase: Double = 100.0,
        scale: Double = 1.0,
        supertrendLine: Double = entryBase - 2.5 * scale
    ): List<Candle> {
        fun p(v: Double): Double = entryBase + (v - 100.0) * scale
        val atr = 2.0 * scale
        return (0 until 16).map { i ->
            val l = p(94.0 + i * 0.6)
            makeBar(
                index = i,
                open = l + 0.3 * scale,
                high = l + 2.5 * scale,
                low = l,
                close = l + 0.7 * scale,
                atr = atr,
                ema21 = p(94.0),
                supertrendLine = supertrendLine,
                supertrendDir = 1
            )
        }
    }

    @Test
    fun stage0_preBeStructuralRiskTightening_pullsSlTowardEntryViaSwingObFvgSupertrend() {
        val nowMs = 1_700_100_000_000L
        val entryMs = nowMs - 20_000L
        val pos = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 90.0,
            initialStopLoss = 90.0,
            amount = 10.0,
            entryTimestampMs = entryMs
        )
        val initialRiskUsd = abs(pos.entryPrice - pos.initialStopLoss) * pos.amount // 100.0 USDT
        val livePrice = 105.0 // +0.50R (strictly inside [0.30R, 0.80R))

        // 1. Confirmed closed-bar Swing Low anchor: 96.2 - 0.20*2.0 = 95.80
        val swingCandles = buildSwingOnlyCandles(swingLow = 96.2, step = 1.0, atr = 2.0)
        val swingDec = StructureTrailingStopEngine.evaluate(pos, swingCandles, livePrice, nowMs)
        assertTrue("Stage 0 Swing should update SL", swingDec.shouldUpdate)
        assertTrue("Stage 0 must be marked risk-reduction-only", swingDec.isRiskReductionOnly)
        assertEquals(0.0, swingDec.lockedProfitUsd, 1e-12)
        assertEquals(42.0, swingDec.residualRiskUsd, 1e-6)
        assertTrue("Residual risk must be strictly positive and < initial risk", swingDec.residualRiskUsd > 0.0 && swingDec.residualRiskUsd < initialRiskUsd)
        assertTrue("New SL must sit strictly between old SL and entryPrice", swingDec.newStopLoss > pos.stopLoss && swingDec.newStopLoss < pos.entryPrice)
        assertEquals(95.80, swingDec.newStopLoss, 1e-6)
        assertEquals(0.50, swingDec.rMultiple, 1e-9)
        assertTrue(swingDec.stageLabel.startsWith("Giảm Rủi Ro"))
        assertEquals("Giảm Rủi Ro • Swing", swingDec.stageLabel)
        assertTrue(swingDec.reasonVi.contains("Thu hẹp SL"))
        assertTrue(swingDec.reasonVi.contains("Rủi ro còn"))

        // 2. Confirmed closed-bar ICT FVG anchor: 97.2 - 0.15*2.0 = 96.90 (beats OB 95.70)
        val fvgCandles = buildIctFvgCandles()
        val fvgDec = StructureTrailingStopEngine.evaluate(pos, fvgCandles, livePrice, nowMs)
        assertTrue("Stage 0 ICT FVG should update SL", fvgDec.shouldUpdate)
        assertTrue(fvgDec.isRiskReductionOnly)
        assertEquals(0.0, fvgDec.lockedProfitUsd, 1e-12)
        assertEquals(31.0, fvgDec.residualRiskUsd, 1e-6)
        assertEquals(96.90, fvgDec.newStopLoss, 1e-6)
        assertEquals("Giảm Rủi Ro • ICT FVG", fvgDec.stageLabel)

        // 3. Confirmed closed-bar ICT Order Block anchor: 98.8 - 0.15*2.0 = 98.50 (FVG at 100.10 >= entry filtered out)
        val obCandles = buildIctObOnlyCandles()
        val obDec = StructureTrailingStopEngine.evaluate(pos, obCandles, livePrice, nowMs)
        assertTrue("Stage 0 ICT OB should update SL", obDec.shouldUpdate)
        assertTrue(obDec.isRiskReductionOnly)
        assertEquals(0.0, obDec.lockedProfitUsd, 1e-12)
        assertEquals(15.0, obDec.residualRiskUsd, 1e-6)
        assertEquals(98.50, obDec.newStopLoss, 1e-6)
        assertEquals("Giảm Rủi Ro • ICT OB", obDec.stageLabel)

        // 4. Supertrend anchor: 97.5 - 0.10*2.0 = 97.30
        val stCandles = buildSupertrendOnlyCandles(supertrendLine = 97.5)
        val stDec = StructureTrailingStopEngine.evaluate(pos, stCandles, livePrice, nowMs)
        assertTrue("Stage 0 Supertrend should update SL", stDec.shouldUpdate)
        assertTrue(stDec.isRiskReductionOnly)
        assertEquals(0.0, stDec.lockedProfitUsd, 1e-12)
        assertEquals(27.0, stDec.residualRiskUsd, 1e-6)
        assertEquals(97.30, stDec.newStopLoss, 1e-6)
        assertEquals("Giảm Rủi Ro • Supertrend", stDec.stageLabel)

        // 5. Multi-anchor competition selects the tightest valid loss-side anchor (Supertrend 97.30 > ICT FVG 96.90 > ICT OB 95.70)
        val combinedCandles = buildIctFvgCandles(supertrendDir = 1, supertrendLine = 97.5)
        val combinedDec = StructureTrailingStopEngine.evaluate(pos, combinedCandles, livePrice, nowMs)
        assertTrue(combinedDec.shouldUpdate)
        assertEquals("Giảm Rủi Ro • Supertrend", combinedDec.stageLabel)
        assertEquals(97.30, combinedDec.newStopLoss, 1e-6)

        // 6. Apply via PositionManager.applyTrailingStop -> trailingActivated=true, breakevenActivated MUST stay false!
        val pm = PositionManager(initialBalance = 10_000.0)
        val opened = pm.openPosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 90.0,
            takeProfit = 130.0,
            limits = MarketLimits(marginPerUnit = 100.0),
            tp1Price = 112.0,
            nowMs = entryMs,
            entryTimeframe = "4h"
        ).getOrNull()!!

        val applyRes = pm.applyTrailingStop(
            positionId = opened.id,
            newStopLoss = swingDec.newStopLoss,
            stageLabel = swingDec.stageLabel,
            reasonVi = swingDec.reasonVi,
            livePrice = livePrice,
            nowMs = nowMs
        )
        assertTrue("applyTrailingStop should accept valid Stage 0 SL", applyRes.isSuccess)
        val ev = applyRes.getOrNull()!!
        assertEquals(90.0, ev.oldStopLoss, 1e-6)
        assertEquals(95.80, ev.newStopLoss, 1e-6)
        assertTrue("pos.trailingActivated must be true after Stage 0", ev.position.trailingActivated)
        assertFalse("pos.breakevenActivated MUST remain false on Stage 0 (never falsely BE!)", ev.position.breakevenActivated)
        assertTrue("Event must be risk-reduction-only", ev.isRiskReductionOnly)
        assertEquals(42.0, ev.residualRiskUsd, 1e-6)
        assertEquals(0.0, ev.lockedProfitUsd, 1e-12)
        assertEquals("Giảm Rủi Ro • Swing", ev.position.trailingReason)
    }

    @Test
    fun stage0_bullBearMirrorSymmetry_exactZeroDelta() {
        val entry = 1_000.0
        val mirrorAxis = 2.0 * entry
        val nowMs = 1_700_500_000_000L
        val entryMs = nowMs - 30_000L
        val scale = 4.0 // maps [90..105] -> [960..1020], ATR = 8.0, initialRisk = 40.0

        val bullPos = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            entryPrice = entry,
            stopLoss = entry - 40.0,
            initialStopLoss = entry - 40.0,
            amount = 2.5,
            entryTimestampMs = entryMs
        )
        val bearPos = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.SHORT,
            entryPrice = entry,
            stopLoss = entry + 40.0,
            initialStopLoss = entry + 40.0,
            amount = 2.5,
            entryTimestampMs = entryMs
        )
        val liveBull = entry + 20.0 // +0.50R
        val liveBear = mirrorAxis - liveBull // 980.0 (+0.50R)

        // Verify exact mirror symmetry across all 4 Stage 0 anchor families
        val suites = listOf(
            "Giảm Rủi Ro • Swing" to buildSwingOnlyCandles(swingLow = 984.8, step = 4.0, atr = 8.0),
            "Giảm Rủi Ro • ICT FVG" to buildIctFvgCandles(entryBase = entry, scale = scale),
            "Giảm Rủi Ro • ICT OB" to buildIctObOnlyCandles(entryBase = entry, scale = scale),
            "Giảm Rủi Ro • Supertrend" to buildSupertrendOnlyCandles(entryBase = entry, scale = scale, supertrendLine = 990.0)
        )

        for ((expectedLabel, bullCandles) in suites) {
            val bearCandles = mirrorCandles(bullCandles, mirrorAxis)
            val bull = StructureTrailingStopEngine.evaluate(bullPos, bullCandles, liveBull, nowMs)
            val bear = StructureTrailingStopEngine.evaluate(bearPos, bearCandles, liveBear, nowMs)

            assertTrue("Bull Stage 0 ($expectedLabel) must update", bull.shouldUpdate)
            assertTrue("Bear Stage 0 ($expectedLabel) must update", bear.shouldUpdate)
            assertTrue("Bull must be riskReductionOnly ($expectedLabel)", bull.isRiskReductionOnly)
            assertTrue("Bear must be riskReductionOnly ($expectedLabel)", bear.isRiskReductionOnly)
            assertEquals(expectedLabel, bull.stageLabel)
            assertEquals(bull.stageLabel, bear.stageLabel)
            assertEquals(0.0, bull.lockedProfitUsd, 1e-12)
            assertEquals(0.0, bear.lockedProfitUsd, 1e-12)
            assertTrue("Bull SL must stay strictly < entry", bull.newStopLoss < entry)
            assertTrue("Bear SL must stay strictly > entry", bear.newStopLoss > entry)
            assertEquals(
                "Bull/Bear Stage 0 SL must mirror with zero delta ($expectedLabel)",
                0.0,
                abs((bull.newStopLoss - entry) + (bear.newStopLoss - entry)),
                1e-6
            )
            assertEquals(
                "Bull/Bear Stage 0 residualRiskUsd must match ($expectedLabel)",
                0.0,
                abs(bull.residualRiskUsd - bear.residualRiskUsd),
                1e-6
            )
            assertEquals(bull.rMultiple, bear.rMultiple, 1e-9)
        }

        // End-to-end mirror symmetry using real IndicatorCalculator.enrich(rawBull) vs enrich(rawBear)
        val rawBull = ArrayList<Candle>(60)
        var price = 970.0
        for (i in 0 until 60) {
            val delta = when {
                i in 46..48 -> -1.5
                i == 49 -> -2.0 // confirmed swing low below entry (1000.0)
                i in 50..59 -> 4.3
                else -> 0.3
            }
            val open = price
            val close = price + delta
            val high = max(open, close) + 1.0
            val low = min(open, close) - 1.0
            rawBull.add(
                Candle(
                    timestampMs = 1_700_000_000_000L + i * 3_600_000L,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = 1_500.0
                )
            )
            price = close
        }
        val rawBear = rawBull.map { c ->
            Candle(
                timestampMs = c.timestampMs,
                open = mirrorAxis - c.open,
                high = mirrorAxis - c.low,
                low = mirrorAxis - c.high,
                close = mirrorAxis - c.close,
                volume = c.volume
            )
        }
        val enrichedBull = IndicatorCalculator.enrich(rawBull)
        val enrichedBear = IndicatorCalculator.enrich(rawBear)

        val realBullPos = bullPos.copy(stopLoss = 950.0, initialStopLoss = 950.0)
        val realBearPos = bearPos.copy(stopLoss = 1_050.0, initialStopLoss = 1_050.0)
        val realBull = StructureTrailingStopEngine.evaluate(realBullPos, enrichedBull, livePrice = 1_025.0, nowMs = nowMs)
        val realBear = StructureTrailingStopEngine.evaluate(realBearPos, enrichedBear, livePrice = 975.0, nowMs = nowMs)

        assertTrue("IndicatorCalculator Bull Stage 0 must update", realBull.shouldUpdate)
        assertTrue("IndicatorCalculator Bear Stage 0 must update", realBear.shouldUpdate)
        assertTrue(realBull.isRiskReductionOnly && realBear.isRiskReductionOnly)
        assertTrue(realBull.stageLabel.startsWith("Giảm Rủi Ro"))
        assertEquals(realBull.stageLabel, realBear.stageLabel)
        assertEquals(0.0, abs((realBull.newStopLoss - entry) + (realBear.newStopLoss - entry)), 1e-6)
        assertEquals(0.0, abs(realBull.residualRiskUsd - realBear.residualRiskUsd), 1e-6)
    }

    @Test
    fun stage0_guards_blocksBelow030R_blocksTooCloseToPrice_blocksChurnedStep_andBlocksWhenAlreadyAtBreakeven() {
        val nowMs = 1_700_100_000_000L
        val entryMs = nowMs - 20_000L
        val swingCandles = buildSwingOnlyCandles(swingLow = 96.2, step = 1.0, atr = 2.0) // anchor = 95.80
        val baseLong = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 90.0,
            initialStopLoss = 90.0,
            entryTimestampMs = entryMs
        )

        // 1. Profit below +0.30R (+0.20R, +0.299R, and losing) MUST NOT trigger
        val lowProfitDec = StructureTrailingStopEngine.evaluate(baseLong, swingCandles, livePrice = 102.0, nowMs = nowMs)
        assertFalse("Profit at +0.20R (< 0.30R) must NOT trigger Stage 0", lowProfitDec.shouldUpdate)
        assertFalse(lowProfitDec.isRiskReductionOnly)
        assertEquals(0.20, lowProfitDec.rMultiple, 1e-9)

        val justBelowThreshold = StructureTrailingStopEngine.evaluate(baseLong, swingCandles, livePrice = 102.99, nowMs = nowMs)
        assertFalse("Profit at +0.299R (< 0.30R) must NOT trigger Stage 0", justBelowThreshold.shouldUpdate)

        val losingDec = StructureTrailingStopEngine.evaluate(baseLong, swingCandles, livePrice = 99.0, nowMs = nowMs)
        assertFalse("Losing trade must NOT trigger Stage 0", losingDec.shouldUpdate)

        // Control: exact +0.30R boundary DOES trigger
        val atThreshold = StructureTrailingStopEngine.evaluate(baseLong, swingCandles, livePrice = 103.0, nowMs = nowMs)
        assertTrue("Profit at exact +0.30R with valid anchor must trigger Stage 0", atThreshold.shouldUpdate)
        assertTrue(atThreshold.isRiskReductionOnly)

        // 2. Anti-stop-hunt guard: structural anchor within < 0.65 * ATR of livePrice MUST NOT trigger
        // atr = 10.0 -> preBeBreathing = 6.50. At livePrice = 105.0 (+0.50R), ceiling = 98.50.
        // Swing low 100.9 -> anchor 98.90 (< 100.0, > 90.0, but only 0.61*ATR from 105.0);
        // Supertrend 99.8 -> anchor 98.80 (only 0.62*ATR from 105.0). Both blocked!
        val tightOffsets = listOf(1.1, 1.3, 1.5, 1.7, 1.9, 2.1, 1.6, 1.1, 0.5, 0.0, 0.6, 1.2, 1.8, 2.4, 3.0, 3.6)
        val tooCloseCandles = tightOffsets.mapIndexed { i, off ->
            val l = 100.9 + off
            makeBar(
                index = i,
                open = l + 0.5,
                high = l + 4.0,
                low = l,
                close = l + 1.0,
                atr = 10.0,
                ema21 = 95.0,
                supertrendLine = 99.8,
                supertrendDir = 1
            )
        }
        val tooCloseDec = StructureTrailingStopEngine.evaluate(baseLong, tooCloseCandles, livePrice = 105.0, nowMs = nowMs)
        assertFalse("Anchor within < 0.65*ATR of livePrice must be blocked by anti-stop-hunt guard", tooCloseDec.shouldUpdate)

        // Control: bumping livePrice to 105.5 (+0.55R) raises ceiling to 99.00 >= 98.90 -> unlocks!
        val clearDec = StructureTrailingStopEngine.evaluate(baseLong, tooCloseCandles, livePrice = 105.5, nowMs = nowMs)
        assertTrue("Anchor clearing >= 0.65*ATR from livePrice must be allowed", clearDec.shouldUpdate)
        assertEquals(98.90, clearDec.newStopLoss, 1e-6)

        // 3. Anti-churn step guard: improvement < minStep (max(2.0*0.15, 100*0.0012) = 0.30) MUST NOT trigger
        val churnPos = baseLong.copy(stopLoss = 95.60) // 95.80 - 95.60 = 0.20 < 0.30
        val churnDec = StructureTrailingStopEngine.evaluate(churnPos, swingCandles, livePrice = 105.0, nowMs = nowMs)
        assertFalse("Stage 0 improvement < minStep must be blocked by anti-churn guard", churnDec.shouldUpdate)

        val validStepPos = baseLong.copy(stopLoss = 95.40) // 95.80 - 95.40 = 0.40 >= 0.30
        val validStepDec = StructureTrailingStopEngine.evaluate(validStepPos, swingCandles, livePrice = 105.0, nowMs = nowMs)
        assertTrue("Stage 0 improvement >= minStep must pass", validStepDec.shouldUpdate)
        assertEquals(95.80, validStepDec.newStopLoss, 1e-6)

        // 4. Already at Breakeven or in Profit MUST NOT trigger or pull SL backward (both LONG and SHORT)
        val manualBeLong = baseLong.copy(stopLoss = 100.0)
        assertFalse(
            "Manual BE LONG (SL == entry) must NOT trigger Stage 0",
            StructureTrailingStopEngine.evaluate(manualBeLong, swingCandles, livePrice = 105.0, nowMs = nowMs).shouldUpdate
        )
        val manualProfitLong = baseLong.copy(stopLoss = 101.5)
        assertFalse(
            "Manual profit-locked LONG (SL > entry) must NOT trigger Stage 0 or move backward",
            StructureTrailingStopEngine.evaluate(manualProfitLong, swingCandles, livePrice = 105.0, nowMs = nowMs).shouldUpdate
        )

        val shortCandles = mirrorCandles(swingCandles, mirrorAxis = 200.0)
        val baseShort = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.SHORT,
            entryPrice = 100.0,
            stopLoss = 110.0,
            initialStopLoss = 110.0,
            entryTimestampMs = entryMs
        )
        assertFalse(
            "Manual BE SHORT (SL == entry) must NOT trigger Stage 0",
            StructureTrailingStopEngine.evaluate(baseShort.copy(stopLoss = 100.0), shortCandles, livePrice = 95.0, nowMs = nowMs).shouldUpdate
        )
        assertFalse(
            "Manual profit-locked SHORT (SL < entry) must NOT trigger Stage 0 or move backward",
            StructureTrailingStopEngine.evaluate(baseShort.copy(stopLoss = 98.5), shortCandles, livePrice = 95.0, nowMs = nowMs).shouldUpdate
        )

        // 5. Anti-spike guard (< 3000ms after entry) MUST NOT trigger
        val spikeBlockedPos = baseLong.copy(entryTimestampMs = nowMs - 2_999L)
        assertFalse(
            "Anti-spike guard (< 3000ms) must block Stage 0",
            StructureTrailingStopEngine.evaluate(spikeBlockedPos, swingCandles, livePrice = 105.0, nowMs = nowMs).shouldUpdate
        )
        val spikeElapsedPos = baseLong.copy(entryTimestampMs = nowMs - 3_000L)
        assertTrue(
            "Once >= 3000ms elapsed, Stage 0 must be unblocked",
            StructureTrailingStopEngine.evaluate(spikeElapsedPos, swingCandles, livePrice = 105.0, nowMs = nowMs).shouldUpdate
        )

        // 6. Rounding-to-entry safety invariant: raw anchor 999.999 rounds to 1000.00 (== entry) -> rejected by Stage 0
        val roundToEntryPos = makePosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            entryPrice = 1_000.0,
            stopLoss = 960.0,
            initialStopLoss = 960.0,
            entryTimestampMs = entryMs
        )
        val roundToEntryCandles = buildSupertrendOnlyCandles(
            entryBase = 1_000.0,
            scale = 1.0,
            supertrendLine = 1_000.199 // 1000.199 - 0.10*2.0 = 999.999 -> rounds to 1000.00 == entry
        )
        assertFalse(
            "Stage 0 must never promote a rounded SL onto entryPrice",
            StructureTrailingStopEngine.evaluate(roundToEntryPos, roundToEntryCandles, livePrice = 1_020.0, nowMs = nowMs).shouldUpdate
        )
    }

    @Test
    fun fullProgression_stage0RiskReduction_toStage1AutoBePlusFee_toStage2ProfitLock_strictlyMonotonic() {
        val pm = PositionManager(initialBalance = 10_000.0)
        val t0 = 1_700_000_000_000L
        val limits = MarketLimits(marginPerUnit = 100.0)

        // Lifecycle A: Full Stage 0 -> Stage 1 -> Stage 2 -> Profit Close
        val opened = pm.openPosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 90.0,
            takeProfit = 140.0,
            limits = limits,
            tp1Price = 112.0,
            nowMs = t0,
            entryTimeframe = "4h"
        ).getOrNull()!!
        assertEquals(90.0, opened.stopLoss, 1e-6)
        assertFalse(opened.trailingActivated)
        assertFalse(opened.breakevenActivated)

        // Step 1 (+0.50R @ 105.0): Stage 0 pulls SL from 90.0 (-1R) -> 95.80 (-0.42R)
        val t1 = t0 + 10_000L
        assertTrue(pm.checkSlTpAndAutoBreakeven(mapOf("SOL/USDT" to 105.0), t1).isEmpty())
        val candlesStage0 = buildSwingOnlyCandles(swingLow = 96.2, step = 1.0, atr = 2.0)
        val dec0 = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage0, 105.0, t1)
        assertTrue(dec0.shouldUpdate)
        assertTrue(dec0.isRiskReductionOnly)
        assertEquals(0.0, dec0.lockedProfitUsd, 1e-12)
        assertEquals(42.0, dec0.residualRiskUsd, 1e-6)
        assertEquals(95.80, dec0.newStopLoss, 1e-6)
        assertEquals("Giảm Rủi Ro • Swing", dec0.stageLabel)

        val ev0 = pm.applyTrailingStop(opened.id, dec0.newStopLoss, dec0.stageLabel, dec0.reasonVi, 105.0, t1).getOrNull()!!
        assertTrue(ev0.position.trailingActivated)
        assertFalse("Stage 0 must NOT set breakevenActivated", ev0.position.breakevenActivated)
        assertTrue(ev0.isRiskReductionOnly)
        assertEquals(42.0, ev0.residualRiskUsd, 1e-6)
        assertEquals(0.0, ev0.lockedProfitUsd, 1e-12)

        // Step 2 (+0.85R @ 108.5): Stage 1 upgrades SL to entry + feeBuffer (100.0 + 0.16 = 100.16)
        val t2 = t0 + 20_000L
        assertTrue(pm.checkSlTpAndAutoBreakeven(mapOf("SOL/USDT" to 108.5), t2).isEmpty())
        val dec1 = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage0, 108.5, t2)
        assertTrue(dec1.shouldUpdate)
        assertFalse("Stage 1 is profit-locking, not risk-reduction-only", dec1.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", dec1.stageLabel)
        assertEquals(100.16, dec1.newStopLoss, 1e-6)
        assertEquals(1.60, dec1.lockedProfitUsd, 1e-6)
        assertEquals(0.0, dec1.residualRiskUsd, 1e-12)

        val ev1 = pm.applyTrailingStop(opened.id, dec1.newStopLoss, dec1.stageLabel, dec1.reasonVi, 108.5, t2).getOrNull()!!
        assertEquals(95.80, ev1.oldStopLoss, 1e-6)
        assertEquals(100.16, ev1.newStopLoss, 1e-6)
        assertTrue("Stage 1 must activate breakevenActivated", ev1.position.breakevenActivated)
        assertTrue(ev1.position.trailingActivated)
        assertFalse(ev1.isRiskReductionOnly)
        assertEquals(1.60, ev1.lockedProfitUsd, 1e-6)
        assertEquals(0.0, ev1.residualRiskUsd, 1e-12)

        // Step 3a (+1.80R @ 118.0): Stage 2 upgrades SL via Supertrend (115.6 - 0.2 = 115.40 > Chandelier 114.90)
        val t3 = t0 + 30_000L
        val candlesStage2 = (0 until 16).map { i ->
            val l = 106.0 + i * 0.7
            makeBar(
                index = i,
                open = l + 0.3,
                high = l + 2.5,
                low = l,
                close = l + 0.7,
                atr = 2.0,
                ema21 = 113.0,
                supertrendLine = 115.6,
                supertrendDir = 1
            )
        }
        val dec2a = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage2, 118.0, t3)
        assertTrue(dec2a.shouldUpdate)
        assertFalse(dec2a.isRiskReductionOnly)
        assertEquals("Supertrend", dec2a.stageLabel)
        assertEquals(115.40, dec2a.newStopLoss, 1e-6)
        assertEquals(154.0, dec2a.lockedProfitUsd, 1e-6)

        val ev2a = pm.applyTrailingStop(opened.id, dec2a.newStopLoss, dec2a.stageLabel, dec2a.reasonVi, 118.0, t3).getOrNull()!!
        assertTrue(ev2a.position.breakevenActivated && ev2a.position.trailingActivated)
        assertTrue("Stage 2 lockedProfitUsd must strictly increase", ev2a.lockedProfitUsd > ev1.lockedProfitUsd)

        // Step 3b (+2.60R @ 126.0): Stage 2 ratchets further via Chandelier ATR (126.0 - 1.10*2.0 = 123.80)
        val t3b = t0 + 40_000L
        val dec2b = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage2, 126.0, t3b)
        assertTrue(dec2b.shouldUpdate)
        assertEquals("Chandelier ATR", dec2b.stageLabel)
        assertEquals(123.80, dec2b.newStopLoss, 1e-6)
        assertEquals(238.0, dec2b.lockedProfitUsd, 1e-6)

        val ev2b = pm.applyTrailingStop(opened.id, dec2b.newStopLoss, dec2b.stageLabel, dec2b.reasonVi, 126.0, t3b).getOrNull()!!
        // Verify strict monotonicity across every stage: initial -> Stage 0 -> Stage 1 -> Stage 2a -> Stage 2b
        assertTrue(90.0 < ev0.newStopLoss && ev0.newStopLoss < ev1.newStopLoss && ev1.newStopLoss < ev2a.newStopLoss && ev2a.newStopLoss < ev2b.newStopLoss)
        assertTrue(0.0 < ev1.lockedProfitUsd && ev1.lockedProfitUsd < ev2a.lockedProfitUsd && ev2a.lockedProfitUsd < ev2b.lockedProfitUsd)

        // Step 4: Price retraces and triggers trailing SL at 123.50 -> closes at profit with "Chạm Trailing SL"
        val t4 = t0 + 50_000L
        val closeEvents = pm.checkSlTpAndAutoBreakeven(mapOf("SOL/USDT" to 123.50), t4)
        assertEquals(1, closeEvents.size)
        val closed = closeEvents.single() as PositionMonitorEvent.PositionClosed
        assertTrue("Must close at profit", closed.historyItem.pnlUsd > 0.0)
        assertEquals(235.0, closed.historyItem.pnlUsd, 1e-6)
        assertTrue("Reason must start with 'Chạm Trailing SL'", closed.historyItem.reason.startsWith("Chạm Trailing SL"))
        assertTrue(pm.snapshotPositions().isEmpty())

        // Lifecycle B: Direct Stage 0 SL hit before reaching Stage 1 -> closes with "Chạm SL Giảm Rủi Ro (...)" & smaller loss than -1R
        val t5 = t0 + 60_000L
        val secondPos = pm.openPosition(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 90.0,
            takeProfit = 140.0,
            limits = limits,
            tp1Price = 112.0,
            nowMs = t5,
            entryTimeframe = "4h"
        ).getOrNull()!!

        val t6 = t5 + 10_000L
        val decStage0Only = StructureTrailingStopEngine.evaluate(secondPos, candlesStage0, 105.0, t6)
        assertTrue(decStage0Only.shouldUpdate && decStage0Only.isRiskReductionOnly)
        val evStage0Only = pm.applyTrailingStop(
            secondPos.id,
            decStage0Only.newStopLoss,
            decStage0Only.stageLabel,
            decStage0Only.reasonVi,
            105.0,
            t6
        ).getOrNull()!!
        assertFalse(evStage0Only.position.breakevenActivated)
        assertTrue(evStage0Only.position.trailingActivated)

        // Price reverses directly to 95.80 and hits the tightened Stage 0 SL
        val t7 = t5 + 20_000L
        val stage0HitEvents = pm.checkSlTpAndAutoBreakeven(mapOf("ETH/USDT" to 95.80), t7)
        assertEquals(1, stage0HitEvents.size)
        val stage0Closed = stage0HitEvents.single() as PositionMonitorEvent.PositionClosed
        assertEquals("Chạm SL Giảm Rủi Ro (Giảm Rủi Ro • Swing)", stage0Closed.historyItem.reason)
        assertTrue("Stage 0 SL hit is still a controlled loss (< 0)", stage0Closed.historyItem.pnlUsd < 0.0)
        assertEquals(-42.0, stage0Closed.historyItem.pnlUsd, 1e-6)
        assertTrue("Loss magnitude must be strictly smaller than initial -1R (100 USDT)", abs(stage0Closed.historyItem.pnlUsd) < 100.0)

        // Lifecycle C: Stage 0 tight SL close to entry (99.90) MUST seamlessly cross to Stage 1 (100.16) even though delta 0.26 < minStep 0.30
        val tightStage0Pos = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 99.90,
            initialStopLoss = 90.0,
            entryTimestampMs = t0
        )
        val crossToStage1 = StructureTrailingStopEngine.evaluate(tightStage0Pos, candlesStage0, livePrice = 108.5, nowMs = t2)
        assertTrue("Stage 1 must cross from risk side even when delta < minStep", crossToStage1.shouldUpdate)
        assertEquals("Auto-BE + Phí", crossToStage1.stageLabel)
        assertEquals(100.16, crossToStage1.newStopLoss, 1e-6)
        assertFalse(crossToStage1.isRiskReductionOnly)
    }

    @Test
    fun stage0_multiAssetPrecision_pepeMicroCap_xauUsdGold_eurUsd_andDynamicUsdJpy() {
        val nowMs = 1_700_200_000_000L
        val entryMs = nowMs - 20_000L

        // 1. PEPE/USDT micro-cap (~0.0000085): preserves >= 5 significant figures, exact residualRiskUsd
        val pepePos = makePosition(
            symbol = "PEPE/USDT",
            side = TradeSide.LONG,
            entryPrice = 0.0000085,
            stopLoss = 0.0000075,
            initialStopLoss = 0.0000075,
            amount = 100_000_000.0,
            entryTimestampMs = entryMs
        )
        val pepeCandles = buildSwingOnlyCandles(
            swingLow = 0.0000081634,
            step = 0.0000001,
            atr = 0.00000030
        )
        val pepeDec = StructureTrailingStopEngine.evaluate(pepePos, pepeCandles, livePrice = 0.0000090, nowMs = nowMs)
        assertTrue("PEPE Stage 0 must trigger", pepeDec.shouldUpdate)
        assertTrue(pepeDec.isRiskReductionOnly)
        assertEquals(0.0, pepeDec.lockedProfitUsd, 1e-12)
        // anchor = 0.0000081634 - 0.20*0.00000030 = 0.0000081034 (10 decimals preserved!)
        assertEquals(0.0000081034, pepeDec.newStopLoss, 1e-12)
        assertTrue(pepeDec.newStopLoss > pepePos.stopLoss && pepeDec.newStopLoss < pepePos.entryPrice)
        val expectedPepeRisk = (0.0000085 - 0.0000081034) * 100_000_000.0 // 39.66 USDT (< 100.0 initial)
        assertEquals(expectedPepeRisk, pepeDec.residualRiskUsd, 1e-4)
        assertTrue(pepeDec.residualRiskUsd < 100.0)

        // 2. XAU/USD Gold (2900.0, 0.10 Lot, contractSize = 100, 2 decimals)
        val xauPos = makePosition(
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            entryPrice = 2_900.0,
            stopLoss = 2_860.0,
            initialStopLoss = 2_860.0,
            amount = 0.10,
            contractSize = 100.0,
            valuePerPoint = 100.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = entryMs
        )
        val xauCandles = buildSwingOnlyCandles(swingLow = 2_884.334, step = 2.0, atr = 10.0)
        val xauDec = StructureTrailingStopEngine.evaluate(xauPos, xauCandles, livePrice = 2_920.0, nowMs = nowMs)
        assertTrue("XAU/USD Stage 0 must trigger", xauDec.shouldUpdate)
        assertTrue(xauDec.isRiskReductionOnly)
        assertEquals(0.0, xauDec.lockedProfitUsd, 1e-12)
        assertEquals(2_882.33, xauDec.newStopLoss, 1e-6) // rounded to 2 decimals
        assertEquals((2_900.0 - 2_882.33) * 0.10 * 100.0, xauDec.residualRiskUsd, 1e-4) // 176.70 < 400.0
        assertTrue(xauDec.residualRiskUsd < 400.0)

        // 3. EUR/USD (1.08420, 0.10 Lot, contractSize = 100,000, 5 decimals)
        val eurPos = makePosition(
            symbol = "EUR/USD",
            side = TradeSide.LONG,
            entryPrice = 1.08420,
            stopLoss = 1.07920,
            initialStopLoss = 1.07920,
            amount = 0.10,
            contractSize = 100_000.0,
            valuePerPoint = 100_000.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = entryMs
        )
        val eurCandles = buildSwingOnlyCandles(swingLow = 1.082574, step = 0.0005, atr = 0.00200)
        val eurDec = StructureTrailingStopEngine.evaluate(eurPos, eurCandles, livePrice = 1.08670, nowMs = nowMs)
        assertTrue("EUR/USD Stage 0 must trigger", eurDec.shouldUpdate)
        assertTrue(eurDec.isRiskReductionOnly)
        assertEquals(0.0, eurDec.lockedProfitUsd, 1e-12)
        assertEquals(1.08217, eurDec.newStopLoss, 1e-7) // rounded to 5 decimals
        assertEquals((1.08420 - 1.08217) * 0.10 * 100_000.0, eurDec.residualRiskUsd, 1e-4) // 20.30 < 50.0
        assertTrue(eurDec.residualRiskUsd < 50.0)

        // 4. USD/JPY (150.000, 0.10 Lot, 3 decimals, dynamic VPP evaluated at roundedSl!)
        val jpyPos = makePosition(
            symbol = "USD/JPY",
            side = TradeSide.LONG,
            entryPrice = 150.000,
            stopLoss = 148.000,
            initialStopLoss = 148.000,
            amount = 0.10,
            contractSize = 100_000.0,
            valuePerPoint = 100_000.0 / 150.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = entryMs
        )
        val jpyCandles = buildSwingOnlyCandles(swingLow = 149.3544, step = 0.20, atr = 0.60)
        val jpyDec = StructureTrailingStopEngine.evaluate(jpyPos, jpyCandles, livePrice = 151.000, nowMs = nowMs)
        assertTrue("USD/JPY Stage 0 must trigger", jpyDec.shouldUpdate)
        assertTrue(jpyDec.isRiskReductionOnly)
        assertEquals(0.0, jpyDec.lockedProfitUsd, 1e-12)
        assertEquals(149.234, jpyDec.newStopLoss, 1e-6) // rounded to 3 decimals

        val expectedJpyRiskAtRoundedSl = (150.000 - 149.234) * 0.10 * (100_000.0 / 149.234)
        val staleEntryVppRisk = (150.000 - 149.234) * 0.10 * (100_000.0 / 150.000)
        assertEquals(
            "USD/JPY residualRiskUsd must evaluate dynamic VPP at exact exit price (roundedSl)",
            expectedJpyRiskAtRoundedSl,
            jpyDec.residualRiskUsd,
            1e-6
        )
        assertTrue(
            "Dynamic VPP at roundedSl must differ measurably from static entry VPP",
            abs(jpyDec.residualRiskUsd - staleEntryVppRisk) > 0.20
        )

        // Verify PositionManager.applyTrailingStop AND settlement at roundedSl agree identically with engine!
        val pm = PositionManager(initialBalance = 10_000.0)
        val jpyLimits = MarketLimits(
            minAmount = 0.01,
            minCost = 1.0,
            contractSize = 100_000.0,
            valuePerPoint = 100_000.0 / 150.0,
            marginPerUnit = 100_000.0,
            isLotUnit = true
        )
        val pmJpy = pm.openPosition(
            symbol = "USD/JPY",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 50,
            amount = 0.10,
            entryPrice = 150.000,
            stopLoss = 148.000,
            takeProfit = 156.000,
            limits = jpyLimits,
            quoteCurrency = "USD",
            nowMs = entryMs,
            entryTimeframe = "4h"
        ).getOrNull()!!
        val jpyEv = pm.applyTrailingStop(
            positionId = pmJpy.id,
            newStopLoss = jpyDec.newStopLoss,
            stageLabel = jpyDec.stageLabel,
            reasonVi = jpyDec.reasonVi,
            livePrice = 151.000,
            nowMs = nowMs
        ).getOrNull()!!
        assertEquals(jpyDec.residualRiskUsd, jpyEv.residualRiskUsd, 1e-6)
        assertTrue(jpyEv.isRiskReductionOnly)
        assertFalse(jpyEv.position.breakevenActivated)

        val closedJpy = pm.checkSlTpAndAutoBreakeven(mapOf("USD/JPY" to jpyDec.newStopLoss), nowMs + 5_000L)
            .single() as PositionMonitorEvent.PositionClosed
        assertEquals(
            "Actual USD/JPY settlement loss at roundedSl must equal reported residualRiskUsd",
            -jpyDec.residualRiskUsd,
            closedJpy.historyItem.pnlUsd,
            1e-6
        )
    }

    @Test
    fun stage0_zeroInitialSlSyncedPosition_attachesProtectiveStructuralSl() {
        val nowMs = 1_700_300_000_000L
        val entryMs = nowMs - 20_000L
        val atr = 2.0 // fallback initialRisk = 1.8 * atr = 3.60 -> +0.50R = +1.80

        // LONG synced exchange position with stopLoss == 0.0, initialStopLoss == 0.0
        val syncedLong = makePosition(
            id = "sync_long",
            symbol = "AVAX/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 0.0,
            initialStopLoss = 0.0,
            amount = 5.0,
            entryTimestampMs = entryMs,
            syncedFromExchange = true
        )
        val longCandles = buildSwingOnlyCandles(swingLow = 98.80, step = 0.30, atr = atr) // anchor = 98.40
        val longDec = StructureTrailingStopEngine.evaluate(syncedLong, longCandles, livePrice = 101.80, nowMs = nowMs)

        assertTrue("Zero-SL synced LONG at +0.50R must attach structural SL", longDec.shouldUpdate)
        assertTrue(longDec.isRiskReductionOnly)
        assertEquals(0.0, longDec.lockedProfitUsd, 1e-12)
        assertEquals(0.50, longDec.rMultiple, 1e-9)
        assertEquals(98.40, longDec.newStopLoss, 1e-6)
        assertTrue("Attached SL must be strictly below entryPrice", longDec.newStopLoss > 0.0 && longDec.newStopLoss < syncedLong.entryPrice)
        assertEquals(8.0, longDec.residualRiskUsd, 1e-6) // (100.0 - 98.40) * 5.0
        assertEquals("Giảm Rủi Ro • Swing", longDec.stageLabel)

        // Apply to PositionManager with zero initial SL -> attaches cleanly without failing monotonic check
        val pm = PositionManager(initialBalance = 10_000.0)
        val pmLong = pm.openPosition(
            symbol = "AVAX/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 5.0,
            entryPrice = 100.0,
            stopLoss = 0.0,
            takeProfit = 0.0,
            limits = MarketLimits(marginPerUnit = 100.0),
            syncedFromExchange = true,
            nowMs = entryMs,
            entryTimeframe = "1h"
        ).getOrNull()!!
        assertEquals(0.0, pmLong.stopLoss, 1e-12)
        assertEquals(0.0, pmLong.initialStopLoss, 1e-12)

        val applyLong = pm.applyTrailingStop(
            positionId = pmLong.id,
            newStopLoss = longDec.newStopLoss,
            stageLabel = longDec.stageLabel,
            reasonVi = longDec.reasonVi,
            livePrice = 101.80,
            nowMs = nowMs
        )
        assertTrue("PositionManager must accept initial protective Stage 0 SL attachment", applyLong.isSuccess)
        val evLong = applyLong.getOrNull()!!
        assertEquals(0.0, evLong.oldStopLoss, 1e-12)
        assertEquals(98.40, evLong.newStopLoss, 1e-6)
        assertEquals(98.40, evLong.position.stopLoss, 1e-6)
        assertTrue(evLong.position.trailingActivated)
        assertFalse("Zero-SL protective attachment must NOT falsely activate breakeven", evLong.position.breakevenActivated)
        assertTrue(evLong.isRiskReductionOnly)
        assertEquals(8.0, evLong.residualRiskUsd, 1e-6)
        assertEquals(0.0, evLong.lockedProfitUsd, 1e-12)

        // Mirrored SHORT synced exchange position with stopLoss == 0.0, initialStopLoss == 0.0
        val syncedShort = syncedLong.copy(id = "sync_short", side = TradeSide.SHORT)
        val shortCandles = mirrorCandles(longCandles, mirrorAxis = 200.0) // anchor = 101.60
        val shortDec = StructureTrailingStopEngine.evaluate(syncedShort, shortCandles, livePrice = 98.20, nowMs = nowMs)

        assertTrue("Zero-SL synced SHORT at +0.50R must attach structural SL", shortDec.shouldUpdate)
        assertTrue(shortDec.isRiskReductionOnly)
        assertEquals(0.0, shortDec.lockedProfitUsd, 1e-12)
        assertEquals(101.60, shortDec.newStopLoss, 1e-6)
        assertTrue("Attached SHORT SL must be strictly above entryPrice", shortDec.newStopLoss > syncedShort.entryPrice)
        assertEquals(8.0, shortDec.residualRiskUsd, 1e-6)
        assertEquals("Giảm Rủi Ro • Swing", shortDec.stageLabel)

        val pmShort = pm.openPosition(
            symbol = "AVAX/USDT",
            side = TradeSide.SHORT,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 5.0,
            entryPrice = 100.0,
            stopLoss = 0.0,
            takeProfit = 0.0,
            limits = MarketLimits(marginPerUnit = 100.0),
            syncedFromExchange = true,
            nowMs = entryMs,
            entryTimeframe = "1h"
        ).getOrNull()!!
        val applyShort = pm.applyTrailingStop(
            positionId = pmShort.id,
            newStopLoss = shortDec.newStopLoss,
            stageLabel = shortDec.stageLabel,
            reasonVi = shortDec.reasonVi,
            livePrice = 98.20,
            nowMs = nowMs
        )
        assertTrue(applyShort.isSuccess)
        val evShort = applyShort.getOrNull()!!
        assertEquals(0.0, evShort.oldStopLoss, 1e-12)
        assertEquals(101.60, evShort.newStopLoss, 1e-6)
        assertTrue(evShort.position.trailingActivated)
        assertFalse(evShort.position.breakevenActivated)
        assertTrue(evShort.isRiskReductionOnly)
        assertEquals(8.0, evShort.residualRiskUsd, 1e-6)
    }

    @Test
    fun stage0_upperBoundary07999Vs08000_andTp1BypassWithNoStage0Fallback() {
        val nowMs = 1_700_400_000_000L
        val entryMs = nowMs - 20_000L
        val swingCandles = buildSwingOnlyCandles(swingLow = 96.2, step = 1.0, atr = 2.0) // anchor = 95.80
        val longPos = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 90.0,
            initialStopLoss = 90.0,
            amount = 10.0,
            entryTimestampMs = entryMs
        )

        // 1. Exact upper Stage 0 boundary: +0.7999R stays Stage 0, +0.8000R promotes to Stage 1
        val at07999 = StructureTrailingStopEngine.evaluate(longPos, swingCandles, livePrice = 107.999, nowMs = nowMs)
        assertTrue("LONG at +0.7999R must stay in Stage 0", at07999.shouldUpdate)
        assertTrue(at07999.isRiskReductionOnly)
        assertEquals("Giảm Rủi Ro • Swing", at07999.stageLabel)
        assertEquals(95.80, at07999.newStopLoss, 1e-6)

        val at08000 = StructureTrailingStopEngine.evaluate(longPos, swingCandles, livePrice = 108.000, nowMs = nowMs)
        assertTrue("LONG at +0.8000R must promote to Stage 1", at08000.shouldUpdate)
        assertFalse(at08000.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", at08000.stageLabel)
        assertEquals(100.16, at08000.newStopLoss, 1e-6)
        assertEquals(1.60, at08000.lockedProfitUsd, 1e-6)
        assertEquals(0.0, at08000.residualRiskUsd, 1e-12)

        // Exact SHORT mirror at +0.7999R vs +0.8000R
        val shortCandles = mirrorCandles(swingCandles, mirrorAxis = 200.0)
        val shortPos = longPos.copy(side = TradeSide.SHORT, stopLoss = 110.0, initialStopLoss = 110.0)
        val short07999 = StructureTrailingStopEngine.evaluate(shortPos, shortCandles, livePrice = 92.001, nowMs = nowMs)
        assertTrue(short07999.shouldUpdate && short07999.isRiskReductionOnly)
        assertEquals("Giảm Rủi Ro • Swing", short07999.stageLabel)
        assertEquals(104.20, short07999.newStopLoss, 1e-6)

        val short08000 = StructureTrailingStopEngine.evaluate(shortPos, shortCandles, livePrice = 92.000, nowMs = nowMs)
        assertTrue(short08000.shouldUpdate && !short08000.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", short08000.stageLabel)
        assertEquals(99.84, short08000.newStopLoss, 1e-6)

        // 2. hitTp1 == true inside [0.30R, 0.80R) bypasses Stage 0 straight into Stage 1
        val tightTp1Pos = longPos.copy(tp1Price = 105.0)
        val tp1Bypass = StructureTrailingStopEngine.evaluate(tightTp1Pos, swingCandles, livePrice = 105.0, nowMs = nowMs)
        assertTrue("Touching TP1 at +0.50R must jump straight to Stage 1", tp1Bypass.shouldUpdate)
        assertFalse(tp1Bypass.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", tp1Bypass.stageLabel)
        assertEquals(100.16, tp1Bypass.newStopLoss, 1e-6)

        // 3. hitTp1 == true at +0.35R with high ATR (beLock blocked by minBreathing) returns shouldUpdate=false (NO fallback to Stage 0)
        val highAtrCandles = buildSwingOnlyCandles(swingLow = 95.0, step = 1.0, atr = 10.0) // anchor=93.0 valid for Stage 0, but minBreathing=4.5 blocks BE lock
        val highAtrTp1Pos = longPos.copy(tp1Price = 103.5)
        val blockedTp1 = StructureTrailingStopEngine.evaluate(highAtrTp1Pos, highAtrCandles, livePrice = 103.5, nowMs = nowMs)
        assertFalse("Once TP1 hit, blocked Stage 1 must NOT silently fall back to Stage 0", blockedTp1.shouldUpdate)
        assertFalse(blockedTp1.isRiskReductionOnly)
    }

    @Test
    fun shortFullProgression_stage0ToStage1ToStage2_andStage0SlHit_strictlyMonotonic() {
        val pm = PositionManager(initialBalance = 10_000.0)
        val t0 = 1_700_000_000_000L
        val limits = MarketLimits(marginPerUnit = 100.0)
        val candlesStage0Short = mirrorCandles(buildSwingOnlyCandles(swingLow = 96.2, step = 1.0, atr = 2.0), mirrorAxis = 200.0)

        // Lifecycle A (SHORT): Stage 0 -> Stage 1 -> Stage 2a -> Stage 2b -> Profitable Trailing Close
        val opened = pm.openPosition(
            symbol = "SOL/USDT",
            side = TradeSide.SHORT,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 110.0,
            takeProfit = 60.0,
            limits = limits,
            tp1Price = 88.0,
            nowMs = t0,
            entryTimeframe = "4h"
        ).getOrNull()!!

        val t1 = t0 + 10_000L
        val dec0 = StructureTrailingStopEngine.evaluate(opened, candlesStage0Short, livePrice = 95.0, nowMs = t1)
        assertTrue(dec0.shouldUpdate && dec0.isRiskReductionOnly)
        assertEquals(104.20, dec0.newStopLoss, 1e-6)
        assertEquals(42.0, dec0.residualRiskUsd, 1e-6)
        val ev0 = pm.applyTrailingStop(opened.id, dec0.newStopLoss, dec0.stageLabel, dec0.reasonVi, 95.0, t1).getOrNull()!!
        assertTrue(ev0.position.trailingActivated)
        assertFalse("SHORT Stage 0 must NOT set breakevenActivated", ev0.position.breakevenActivated)

        val t2 = t0 + 20_000L
        val dec1 = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage0Short, livePrice = 91.5, nowMs = t2)
        assertTrue(dec1.shouldUpdate && !dec1.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", dec1.stageLabel)
        assertEquals(99.84, dec1.newStopLoss, 1e-6)
        val ev1 = pm.applyTrailingStop(opened.id, dec1.newStopLoss, dec1.stageLabel, dec1.reasonVi, 91.5, t2).getOrNull()!!
        assertTrue(ev1.position.breakevenActivated && ev1.position.trailingActivated)

        val t3 = t0 + 30_000L
        val candlesStage2Short = mirrorCandles(
            (0 until 16).map { i ->
                val l = 106.0 + i * 0.7
                makeBar(i, l + 0.3, l + 2.5, l, l + 0.7, atr = 2.0, ema21 = 113.0, supertrendLine = 115.6, supertrendDir = 1)
            },
            mirrorAxis = 200.0
        )
        val dec2a = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage2Short, livePrice = 82.0, nowMs = t3)
        assertTrue(dec2a.shouldUpdate && !dec2a.isRiskReductionOnly)
        assertEquals("Supertrend", dec2a.stageLabel)
        assertEquals(84.60, dec2a.newStopLoss, 1e-6)
        val ev2a = pm.applyTrailingStop(opened.id, dec2a.newStopLoss, dec2a.stageLabel, dec2a.reasonVi, 82.0, t3).getOrNull()!!

        val t3b = t0 + 40_000L
        val dec2b = StructureTrailingStopEngine.evaluate(pm.getPositionById(opened.id)!!, candlesStage2Short, livePrice = 74.0, nowMs = t3b)
        assertTrue(dec2b.shouldUpdate && !dec2b.isRiskReductionOnly)
        assertEquals("Chandelier ATR", dec2b.stageLabel)
        assertEquals(76.20, dec2b.newStopLoss, 1e-6)
        val ev2b = pm.applyTrailingStop(opened.id, dec2b.newStopLoss, dec2b.stageLabel, dec2b.reasonVi, 74.0, t3b).getOrNull()!!

        assertTrue(110.0 > ev0.newStopLoss && ev0.newStopLoss > ev1.newStopLoss && ev1.newStopLoss > ev2a.newStopLoss && ev2a.newStopLoss > ev2b.newStopLoss)
        val closeEvents = pm.checkSlTpAndAutoBreakeven(mapOf("SOL/USDT" to 76.50), t0 + 50_000L)
        val closed = closeEvents.single() as PositionMonitorEvent.PositionClosed
        assertEquals(235.0, closed.historyItem.pnlUsd, 1e-6)
        assertTrue(closed.historyItem.reason.startsWith("Chạm Trailing SL"))

        // Lifecycle B (SHORT): Direct Stage 0 SL hit -> controlled loss < 1R & "Chạm SL Giảm Rủi Ro"
        val t5 = t0 + 60_000L
        val secondShort = pm.openPosition(
            symbol = "ETH/USDT",
            side = TradeSide.SHORT,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 110.0,
            takeProfit = 60.0,
            limits = limits,
            tp1Price = 88.0,
            nowMs = t5,
            entryTimeframe = "4h"
        ).getOrNull()!!
        val decS0 = StructureTrailingStopEngine.evaluate(secondShort, candlesStage0Short, livePrice = 95.0, nowMs = t5 + 10_000L)
        pm.applyTrailingStop(secondShort.id, decS0.newStopLoss, decS0.stageLabel, decS0.reasonVi, 95.0, t5 + 10_000L)
        val hitS0 = pm.checkSlTpAndAutoBreakeven(mapOf("ETH/USDT" to 104.20), t5 + 20_000L)
            .single() as PositionMonitorEvent.PositionClosed
        assertEquals("Chạm SL Giảm Rủi Ro (Giảm Rủi Ro • Swing)", hitS0.historyItem.reason)
        assertEquals(-42.0, hitS0.historyItem.pnlUsd, 1e-6)

        // Lifecycle C (SHORT): Tight Stage 0 SL (100.10) crosses seamlessly to Stage 1 (99.84) despite delta 0.26 < minStep 0.30
        val tightShort = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.SHORT,
            entryPrice = 100.0,
            stopLoss = 100.10,
            initialStopLoss = 110.0,
            entryTimestampMs = t0
        )
        val crossShort = StructureTrailingStopEngine.evaluate(tightShort, candlesStage0Short, livePrice = 91.5, nowMs = t2)
        assertTrue(crossShort.shouldUpdate && !crossShort.isRiskReductionOnly)
        assertEquals("Auto-BE + Phí", crossShort.stageLabel)
        assertEquals(99.84, crossShort.newStopLoss, 1e-6)
    }

    @Test
    fun positionManager_mergeSyncedAndManualProfitSl_preservesInitialSlAndReconcilesState() {
        val t0 = 1_700_000_000_000L
        val limits = MarketLimits(marginPerUnit = 100.0)

        // A2-1: Zero-SL synced position -> Stage 0 attaches 98.40 -> exchange sync returns ex.stopLoss=98.40
        // initialStopLoss MUST stay 0.0 (never collapsed to trailed SL!)
        val pm = PositionManager(initialBalance = 10_000.0)
        val zeroSl = pm.openPosition(
            symbol = "AVAX/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 5.0,
            entryPrice = 100.0,
            stopLoss = 0.0,
            takeProfit = 0.0,
            limits = limits,
            syncedFromExchange = true,
            nowMs = t0,
            entryTimeframe = "1h"
        ).getOrNull()!!
        pm.applyTrailingStop(zeroSl.id, 98.40, "Giảm Rủi Ro • Swing", "Stage 0", 101.80, t0 + 10_000L)
        pm.mergeSyncedExchangePositions(
            listOf(
                zeroSl.copy(
                    id = "exch_binance_testnet_AVAXUSDT_LONG",
                    stopLoss = 98.40,
                    initialStopLoss = 98.40,
                    syncedFromExchange = true
                )
            )
        )
        val mergedAfterStage0 = pm.snapshotPositions().single()
        assertEquals("A2-1: initialStopLoss must remain 0.0 after Stage 0 sync", 0.0, mergedAfterStage0.initialStopLoss, 1e-12)
        assertEquals(98.40, mergedAfterStage0.stopLoss, 1e-6)
        assertFalse(mergedAfterStage0.breakevenActivated)

        // Control: untrailed zero-SL position receiving risk-side SL from exchange DOES initialize initialStopLoss
        val pmControl = PositionManager(initialBalance = 10_000.0)
        val untrailedZero = pmControl.openPosition(
            symbol = "LINK/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 5.0,
            entryPrice = 100.0,
            stopLoss = 0.0,
            takeProfit = 0.0,
            limits = limits,
            syncedFromExchange = true,
            nowMs = t0
        ).getOrNull()!!
        pmControl.mergeSyncedExchangePositions(listOf(untrailedZero.copy(stopLoss = 90.0, initialStopLoss = 90.0)))
        assertEquals(90.0, pmControl.snapshotPositions().single().initialStopLoss, 1e-6)

        // Brand-new synced position arriving with profit-side SL -> initialStopLoss=0.0, breakevenActivated=true
        pmControl.mergeSyncedExchangePositions(
            listOf(
                makePosition(
                    id = "exch_new_profit",
                    symbol = "BNB/USDT",
                    side = TradeSide.LONG,
                    entryPrice = 500.0,
                    stopLoss = 510.0,
                    initialStopLoss = 510.0,
                    syncedFromExchange = true
                )
            )
        )
        val newProfitSynced = pmControl.snapshotPositions().single()
        assertEquals(0.0, newProfitSynced.initialStopLoss, 1e-12)
        assertTrue(newProfitSynced.breakevenActivated)
        assertTrue(newProfitSynced.trailingActivated)
        assertEquals("Khóa Lãi (Sàn)", newProfitSynced.trailingReason)

        // A2-2: External exchange SL moves Stage 0 position into profit (LONG & SHORT) -> upgrades breakevenActivated & reason
        pm.mergeSyncedExchangePositions(
            listOf(
                mergedAfterStage0.copy(
                    stopLoss = 102.0,
                    breakevenActivated = false,
                    trailingActivated = false,
                    trailingReason = ""
                )
            )
        )
        val upgradedLong = pm.snapshotPositions().single()
        assertTrue("A2-2 LONG: external profit SL must activate breakevenActivated", upgradedLong.breakevenActivated)
        assertTrue(upgradedLong.trailingActivated)
        assertEquals("Khóa Lãi (Sàn)", upgradedLong.trailingReason)
        val closedProfitLong = pm.checkSlTpAndAutoBreakeven(mapOf("AVAX/USDT" to 102.0), t0 + 20_000L)
            .single() as PositionMonitorEvent.PositionClosed
        assertEquals(10.0, closedProfitLong.historyItem.pnlUsd, 1e-6)
        assertTrue("Profit close must NOT be mislabeled Giảm Rủi Ro", closedProfitLong.historyItem.reason.startsWith("Chạm Trailing SL"))

        val pmShort = PositionManager(initialBalance = 10_000.0)
        val shortStage0 = pmShort.openPosition(
            symbol = "AVAX/USDT",
            side = TradeSide.SHORT,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 5.0,
            entryPrice = 100.0,
            stopLoss = 110.0,
            takeProfit = 70.0,
            limits = limits,
            syncedFromExchange = true,
            nowMs = t0
        ).getOrNull()!!
        pmShort.applyTrailingStop(shortStage0.id, 104.20, "Giảm Rủi Ro • Swing", "Stage 0", 95.0, t0 + 10_000L)
        pmShort.mergeSyncedExchangePositions(
            listOf(shortStage0.copy(stopLoss = 98.0, breakevenActivated = false, trailingActivated = false, trailingReason = ""))
        )
        val upgradedShort = pmShort.snapshotPositions().single()
        assertTrue("A2-2 SHORT: external profit SL must activate breakevenActivated", upgradedShort.breakevenActivated)
        assertEquals("Khóa Lãi (Sàn)", upgradedShort.trailingReason)
        val closedProfitShort = pmShort.checkSlTpAndAutoBreakeven(mapOf("AVAX/USDT" to 98.0), t0 + 20_000L)
            .single() as PositionMonitorEvent.PositionClosed
        assertEquals(10.0, closedProfitShort.historyItem.pnlUsd, 1e-6)
        assertTrue(closedProfitShort.historyItem.reason.startsWith("Chạm Trailing SL"))

        // NEW-3: updatePositionTpSl manually sets SL into profit -> keeps breakevenActivated=true, TP1 emits 0 BreakevenMoved
        val pmManual = PositionManager(initialBalance = 10_000.0)
        val manualPos = pmManual.openPosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 10.0,
            entryPrice = 100.0,
            stopLoss = 90.0,
            takeProfit = 130.0,
            tp1Price = 105.0,
            limits = limits,
            nowMs = t0
        ).getOrNull()!!
        assertTrue(pmManual.updatePositionTpSl(manualPos.id, newSl = 103.0, newTp = 130.0, livePrice = 104.5).isSuccess)
        val afterProfitEdit = pmManual.getPositionById(manualPos.id)!!
        assertTrue("Manual profit SL must set breakevenActivated=true", afterProfitEdit.breakevenActivated)
        assertTrue(afterProfitEdit.trailingActivated)
        assertEquals("Khóa Lãi Thủ Công", afterProfitEdit.trailingReason)
        assertEquals(90.0, afterProfitEdit.initialStopLoss, 1e-6)

        // Crossing TP1 must NOT emit a bogus BreakevenMoved event
        val tp1Events = pmManual.checkSlTpAndAutoBreakeven(mapOf("SOL/USDT" to 106.0), t0 + 10_000L)
        assertTrue("Manual profit SL must NOT emit bogus BreakevenMoved on TP1", tp1Events.isEmpty())

        // Moving manual SL back to risk side resets breakevenActivated=false without corrupting initialStopLoss
        assertTrue(pmManual.updatePositionTpSl(manualPos.id, newSl = 95.0, newTp = 130.0, livePrice = 106.0).isSuccess)
        val backToRisk = pmManual.getPositionById(manualPos.id)!!
        assertFalse(backToRisk.breakevenActivated)
        assertFalse(backToRisk.trailingActivated)
        assertEquals(90.0, backToRisk.initialStopLoss, 1e-6)

        // A2-6: Backward trailing SL error message mentions both risk reduction and profit lock
        val backLongErr = pmManual.applyTrailingStop(manualPos.id, 94.0, "Stage 0", "bad", 106.0).errorOrNull()
        assertTrue(backLongErr?.userMessage?.contains("giảm rủi ro hoặc khóa lãi") == true)
    }

    @Test
    fun stage0AndStage2_postRoundingFallback_nonRepaintingFractalNMinus4_andUnmaskedEarlierIctZones() {
        val nowMs = 1_700_600_000_000L
        val entryMs = nowMs - 20_000L

        // 1. A2-3: Best raw Stage 0 candidate rounds onto entryPrice (1000.00) -> falls back to valid Swing @ 985.00
        val btcPos = makePosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            entryPrice = 1_000.0,
            stopLoss = 960.0,
            initialStopLoss = 960.0,
            entryTimestampMs = entryMs
        )
        val fallbackCandles = buildSwingOnlyCandles(
            swingLow = 985.40,
            step = 1.0,
            atr = 2.0,
            supertrendDir = 1,
            supertrendLine = 1_000.199 // raw 999.999 -> rounds to 1000.00 (== entry, invalid!)
        )
        val fallbackDec = StructureTrailingStopEngine.evaluate(btcPos, fallbackCandles, livePrice = 1_020.0, nowMs = nowMs)
        assertTrue("Stage 0 must fall back to 2nd valid candidate when tightest rounds to entryPrice", fallbackDec.shouldUpdate)
        assertEquals("Giảm Rủi Ro • Swing", fallbackDec.stageLabel)
        assertEquals(985.00, fallbackDec.newStopLoss, 1e-6)

        // Post-rounding breathing check: raw anchor 997.256 passes raw <= 997.256, but rounds UP to 997.26 (> 997.256) -> falls back to Swing!
        val breathingFallbackCandles = buildSwingOnlyCandles(
            swingLow = 992.0, // 992.0 - 0.20*35.0 = 985.00 (valid!)
            step = 1.0,
            atr = 35.0,
            supertrendDir = 1,
            supertrendLine = 1_000.756 // raw = 997.256 -> rounds to 997.26 > 1020.006 - 22.75 (= 997.256)
        )
        val breathingFallbackDec = StructureTrailingStopEngine.evaluate(btcPos, breathingFallbackCandles, livePrice = 1_020.006, nowMs = nowMs)
        assertTrue("Post-rounding breathing violation must fall back to next valid candidate", breathingFallbackDec.shouldUpdate)
        assertEquals("Giảm Rủi Ro • Swing", breathingFallbackDec.stageLabel)
        assertEquals(985.00, breathingFallbackDec.newStopLoss, 1e-6)

        // 2. A2-4: Non-repainting 5-bar fractal (i <= n - 4):
        // 12 bars where SOLE swing low sits at i = 9 (= n - 3, depending on live forming bar n - 1 = 11)
        val unclosedOffsets = listOf(1.2, 1.6, 2.0, 2.4, 2.8, 3.2, 2.6, 1.8, 0.8, 0.0, 1.0, 2.0)
        val unclosedSwingBars = unclosedOffsets.mapIndexed { i, off ->
            val l = 96.2 + off
            makeBar(i, l + 0.4, l + 2.8, l, l + 0.9, atr = 2.0, ema21 = 94.0, supertrendLine = 90.0, supertrendDir = -1)
        }
        val solLong = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 90.0,
            initialStopLoss = 90.0,
            entryTimestampMs = entryMs
        )
        assertFalse(
            "A2-4 Stage 0 LONG: fractal at i=n-3 depending on live forming bar MUST NOT trigger",
            StructureTrailingStopEngine.evaluate(solLong, unclosedSwingBars, livePrice = 105.0, nowMs = nowMs).shouldUpdate
        )
        val solShort = solLong.copy(side = TradeSide.SHORT, stopLoss = 110.0, initialStopLoss = 110.0)
        assertFalse(
            "A2-4 Stage 0 SHORT: fractal at i=n-3 depending on live forming bar MUST NOT trigger",
            StructureTrailingStopEngine.evaluate(
                solShort,
                mirrorCandles(unclosedSwingBars, mirrorAxis = 200.0),
                livePrice = 95.0,
                nowMs = nowMs
            ).shouldUpdate
        )

        // Stage 2 non-repainting check (swing at i=9 = n-3 above entry at 105.0; currentSl already at Auto-BE+Fee 100.16)
        val unclosedStage2Bars = unclosedOffsets.mapIndexed { i, off ->
            val l = 105.0 + off
            makeBar(i, l + 0.4, l + 2.8, l, l + 0.9, atr = 2.0, ema21 = 98.0, supertrendLine = 96.0, supertrendDir = -1)
        }
        val stage2Pos = solLong.copy(stopLoss = 100.16)
        assertFalse(
            "A2-4 Stage 2 LONG: fractal at i=n-3 depending on live forming bar MUST NOT trigger",
            StructureTrailingStopEngine.evaluate(stage2Pos, unclosedStage2Bars, livePrice = 113.0, nowMs = nowMs).shouldUpdate
        )

        // Appending 1 forming bar turns i=9 into n-4 (all 5 fractal bars strictly closed) -> BOTH Stage 0 & Stage 2 unlock!
        val closedSwingBars = unclosedSwingBars + makeBar(12, 99.6, 102.0, 99.2, 100.1, atr = 2.0, ema21 = 94.0, supertrendLine = 90.0, supertrendDir = -1)
        val confirmedS0Long = StructureTrailingStopEngine.evaluate(solLong, closedSwingBars, livePrice = 105.0, nowMs = nowMs)
        assertTrue("Once i=9 becomes n-4, Stage 0 LONG must unlock", confirmedS0Long.shouldUpdate)
        assertEquals("Giảm Rủi Ro • Swing", confirmedS0Long.stageLabel)
        assertEquals(95.80, confirmedS0Long.newStopLoss, 1e-6)

        val confirmedS0Short = StructureTrailingStopEngine.evaluate(solShort, mirrorCandles(closedSwingBars, 200.0), livePrice = 95.0, nowMs = nowMs)
        assertTrue("Once i=9 becomes n-4, Stage 0 SHORT must unlock", confirmedS0Short.shouldUpdate)
        assertEquals(104.20, confirmedS0Short.newStopLoss, 1e-6)

        val closedStage2Bars = unclosedStage2Bars + makeBar(12, 108.4, 111.0, 108.0, 109.0, atr = 2.0, ema21 = 98.0, supertrendLine = 96.0, supertrendDir = -1)
        val confirmedS2Long = StructureTrailingStopEngine.evaluate(stage2Pos, closedStage2Bars, livePrice = 113.0, nowMs = nowMs)
        assertTrue("Once i=9 becomes n-4, Stage 2 LONG must unlock", confirmedS2Long.shouldUpdate)
        assertEquals("Swing Structure", confirmedS2Long.stageLabel)
        assertEquals(104.60, confirmedS2Long.newStopLoss, 1e-6)

        // 3. A2-5: Dual unmitigated Bull FVGs (deeper FVG #1 below entry [96.0, 97.5] + newer FVG #2 above entry [101.5, 103.5])
        // Monotonic lows (zero swing lows) and supertrendDir=-1 so ONLY ICT FVG/OB candidates exist.
        val dualFvgBars = ArrayList<Candle>(18)
        for (i in 0 until 5) {
            val b = 92.0 + i * 0.5
            dualFvgBars.add(makeBar(i, b, b + 1.0, b - 0.1, b + 0.4, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        }
        // i=5: down-close OB #1 (high=96.0, close=94.8)
        dualFvgBars.add(makeBar(5, 95.6, 96.0, 94.5, 94.8, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        // i=6: displacement #1
        dualFvgBars.add(makeBar(6, 94.8, 99.5, 94.8, 99.2, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1, rvol = 2.0))
        // i=7: low=97.5 > high[5]=96.0 -> confirmed Bull FVG #1 [96.0, 97.5] (anchor = 95.70 < entry 100.0!)
        dualFvgBars.add(makeBar(7, 99.2, 100.4, 97.5, 100.0, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        // i=8..11: consolidation above FVG #1 without mitigating 96.0
        dualFvgBars.add(makeBar(8, 100.0, 100.8, 98.2, 100.3, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(9, 100.3, 101.0, 98.8, 100.6, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(10, 100.6, 101.2, 99.4, 100.9, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        // i=11: down-close OB #2 (high=101.5, close=101.2 -> OB anchor=100.90, FVG anchor=101.20)
        dualFvgBars.add(makeBar(11, 101.4, 101.5, 100.2, 101.2, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        // i=12: displacement #2
        dualFvgBars.add(makeBar(12, 101.2, 104.8, 100.5, 104.5, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1, rvol = 2.0))
        // i=13: low=103.5 > high[11]=101.5 -> confirmed Bull FVG #2 [101.5, 103.5] (ABOVE entry 100.0!)
        dualFvgBars.add(makeBar(13, 104.5, 105.4, 103.5, 105.0, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(14, 105.0, 105.6, 103.8, 105.1, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(15, 105.1, 105.8, 104.0, 105.2, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(16, 105.2, 105.9, 104.2, 105.3, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))
        dualFvgBars.add(makeBar(17, 105.3, 106.0, 104.4, 105.4, atr = 2.0, ema21 = 90.0, supertrendLine = 88.0, supertrendDir = -1))

        // Stage 0 MUST NOT be masked by newer FVG #2 above entry — discovers FVG #1 @ 95.70 with exact 0.0 mirror delta!
        val unmaskedLong = StructureTrailingStopEngine.evaluate(solLong, dualFvgBars, livePrice = 105.0, nowMs = nowMs)
        val unmaskedShort = StructureTrailingStopEngine.evaluate(
            solShort,
            mirrorCandles(dualFvgBars, mirrorAxis = 200.0),
            livePrice = 95.0,
            nowMs = nowMs
        )
        assertTrue("A2-5 Stage 0 LONG must discover earlier FVG #1 below entry", unmaskedLong.shouldUpdate)
        assertTrue("A2-5 Stage 0 SHORT must discover earlier FVG #1 above entry", unmaskedShort.shouldUpdate)
        assertEquals("Giảm Rủi Ro • ICT FVG", unmaskedLong.stageLabel)
        assertEquals(unmaskedLong.stageLabel, unmaskedShort.stageLabel)
        assertEquals(95.70, unmaskedLong.newStopLoss, 1e-6)
        assertEquals(104.30, unmaskedShort.newStopLoss, 1e-6)
        assertEquals(0.0, abs((unmaskedLong.newStopLoss + unmaskedShort.newStopLoss) - 200.0), 1e-6)

        // Stage 2: when newest FVG #2 (anchor=101.20) AND OB #2 (anchor=100.90) are within < minBreathing (0.90)
        // of livePrice=101.6 (+1.16R, ceiling=100.70), Stage 2 MUST fall back to earlier FVG #1 (anchor=95.70)!
        val s2UnmaskedPos = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 90.0,
            stopLoss = 80.0,
            initialStopLoss = 80.0,
            entryTimestampMs = entryMs
        )
        val s2Unmasked = StructureTrailingStopEngine.evaluate(s2UnmaskedPos, dualFvgBars, livePrice = 101.6, nowMs = nowMs)
        assertTrue(s2Unmasked.shouldUpdate && !s2Unmasked.isRiskReductionOnly)
        assertEquals("ICT FVG", s2Unmasked.stageLabel)
        assertEquals(95.70, s2Unmasked.newStopLoss, 1e-6)

        // Live-price mitigation: if livePrice pierces down to 95.8 (<= gapLow 96.0), FVG #1 is mitigated & excluded!
        val mitigatedZones = AuditedIctAnalyzer.findUnmitigatedZones(dualFvgBars, livePrice = 95.8, atrVal = 2.0)
        assertTrue("Mitigated FVGs must be excluded when livePrice pierces gapLow", mitigatedZones.bullZones.isEmpty())
    }
}
