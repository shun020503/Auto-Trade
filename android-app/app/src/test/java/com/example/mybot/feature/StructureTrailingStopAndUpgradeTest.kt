package com.example.mybot.feature

import android.content.ContextWrapper
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.StructureTrailingStopEngine
import com.example.mybot.feature.logs.domain.ClearLogsUseCase
import com.example.mybot.feature.logs.domain.ObserveLogsUseCase
import com.example.mybot.feature.logs.presentation.LogsUiEvent
import com.example.mybot.feature.logs.presentation.LogsViewModel
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Comprehensive verification suite for v5.0 Structure-Based Dynamic Trailing SL,
 * Red-Team vs Blue-Team hardened invariants (C1, C2, H1, H4, M1-M4), TradingView symbol parity
 * & HTML sanitization, CredentialVault hygiene, and DefaultAppLogger bounded redaction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StructureTrailingStopAndUpgradeTest {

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

    private fun makeEnrichedBar(
        index: Int,
        open: Double,
        high: Double,
        low: Double,
        close: Double,
        atr: Double,
        ema21: Double = close - atr * 2.0,
        supertrendLine: Double = close - atr * 2.5,
        supertrendDir: Int = 1,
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
        id: String = "pos_1",
        symbol: String = "BTC/USDT",
        side: TradeSide = TradeSide.LONG,
        entryPrice: Double,
        stopLoss: Double,
        initialStopLoss: Double = stopLoss,
        tp1Price: Double = 0.0,
        takeProfit: Double = 0.0,
        amount: Double = 1.0,
        contractSize: Double = 1.0,
        valuePerPoint: Double = 1.0,
        quoteCurrency: String = "USDT",
        isLotUnit: Boolean = false,
        entryTimestampMs: Long = 1_700_000_000_000L,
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
        marginUsed = 100.0,
        notionalValue = 500.0,
        contractSize = contractSize,
        valuePerPoint = valuePerPoint,
        quoteCurrency = quoteCurrency,
        isLotUnit = isLotUnit,
        entryTimestampMs = entryTimestampMs,
        entryTimeframe = entryTimeframe
    )

    @Test
    fun structureTrailingStop_bullBearMirrorSymmetry_exactZeroDelta() {
        val entry = 1_000.0
        val mirrorAxis = 2.0 * entry
        val nowMs = 1_700_500_000_000L

        // Build clean Bull trend series with confirmed 3-bar swing + steady rise, then enrich via IndicatorCalculator
        val rawBull = ArrayList<Candle>(80)
        var price = 980.0
        for (i in 0 until 80) {
            val step = when {
                i in 66..68 -> -1.5
                i == 69 -> -2.0 // confirmed swing low
                i in 70..79 -> 2.8
                else -> 0.55
            }
            val open = price
            val close = price + step
            val high = max(open, close) + 1.2
            val low = min(open, close) - 1.0
            rawBull.add(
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
        val bullEnriched = IndicatorCalculator.enrich(rawBull)
        val bearEnriched = IndicatorCalculator.enrich(rawBear)

        // Stage 1 mirror symmetry (0.95R -> Auto-BE + Phí)
        val initialRisk = 20.0
        val stage1BullLive = entry + initialRisk * 0.95 // 1019.0
        val stage1BearLive = mirrorAxis - stage1BullLive // 981.0
        val bullPosS1 = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            entryPrice = entry,
            stopLoss = entry - initialRisk,
            initialStopLoss = entry - initialRisk
        )
        val bearPosS1 = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.SHORT,
            entryPrice = entry,
            stopLoss = entry + initialRisk,
            initialStopLoss = entry + initialRisk
        )
        val s1Bull = StructureTrailingStopEngine.evaluate(bullPosS1, bullEnriched, stage1BullLive, nowMs)
        val s1Bear = StructureTrailingStopEngine.evaluate(bearPosS1, bearEnriched, stage1BearLive, nowMs)

        assertTrue("Stage 1 Bull should trail", s1Bull.shouldUpdate)
        assertTrue("Stage 1 Bear should trail", s1Bear.shouldUpdate)
        assertEquals("Auto-BE + Phí", s1Bull.stageLabel)
        assertEquals(s1Bull.stageLabel, s1Bear.stageLabel)
        assertEquals(0.0, abs((s1Bull.newStopLoss + s1Bear.newStopLoss) - mirrorAxis), 0.0)
        assertEquals(s1Bull.lockedProfitUsd, s1Bear.lockedProfitUsd, 1e-6)
        assertEquals(s1Bull.rMultiple, s1Bear.rMultiple, 1e-9)

        // Stage 2 mirror symmetry (2.20R -> Structural anchor)
        val stage2BullLive = bullEnriched.last().close // well above entry (~1035+)
        val stage2BearLive = mirrorAxis - stage2BullLive
        val bullPosS2 = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            entryPrice = entry,
            stopLoss = entry - 15.0,
            initialStopLoss = entry - 15.0
        )
        val bearPosS2 = makePosition(
            symbol = "ETH/USDT",
            side = TradeSide.SHORT,
            entryPrice = entry,
            stopLoss = entry + 15.0,
            initialStopLoss = entry + 15.0
        )
        val s2Bull = StructureTrailingStopEngine.evaluate(bullPosS2, bullEnriched, stage2BullLive, nowMs)
        val s2Bear = StructureTrailingStopEngine.evaluate(bearPosS2, bearEnriched, stage2BearLive, nowMs)

        assertTrue("Stage 2 Bull should trail", s2Bull.shouldUpdate)
        assertTrue("Stage 2 Bear should trail", s2Bear.shouldUpdate)
        assertEquals(s2Bull.stageLabel, s2Bear.stageLabel)
        assertEquals(
            "Bull/Bear Stage 2 SL must mirror with exact 0.0 delta around 2*entry",
            0.0,
            abs((s2Bull.newStopLoss + s2Bear.newStopLoss) - mirrorAxis),
            0.0
        )
        assertEquals(s2Bull.lockedProfitUsd, s2Bear.lockedProfitUsd, 1e-6)
        assertEquals(s2Bull.rMultiple, s2Bear.rMultiple, 1e-9)

        // Fallback ATR (atr = 0.0) mirror symmetry proves entryPrice-anchored fallback (M1)
        val zeroAtrBull = (0 until 15).map { idx ->
            makeEnrichedBar(
                index = idx,
                open = 1000.0 + idx * 1.0,
                high = 1002.0 + idx * 1.0,
                low = 999.0 + idx * 1.0,
                close = 1001.0 + idx * 1.0,
                atr = 0.0,
                ema21 = Double.NaN,
                supertrendLine = Double.NaN,
                supertrendDir = 0
            )
        }
        val zeroAtrBear = mirrorCandles(zeroAtrBull, mirrorAxis)
        val fbBull = StructureTrailingStopEngine.evaluate(
            makePosition(side = TradeSide.LONG, entryPrice = entry, stopLoss = 0.0, initialStopLoss = 0.0),
            zeroAtrBull,
            entry + 25.0,
            nowMs
        )
        val fbBear = StructureTrailingStopEngine.evaluate(
            makePosition(side = TradeSide.SHORT, entryPrice = entry, stopLoss = 0.0, initialStopLoss = 0.0),
            zeroAtrBear,
            entry - 25.0,
            nowMs
        )
        assertTrue(fbBull.shouldUpdate && fbBear.shouldUpdate)
        assertEquals(fbBull.stageLabel, fbBear.stageLabel)
        assertEquals(0.0, abs((fbBull.newStopLoss + fbBear.newStopLoss) - mirrorAxis), 0.0)
    }

    @Test
    fun structureTrailingStop_stage1UpgradesBareBreakevenAfterTp1_andNeverMovesBackward() {
        val nowMs = 1_700_010_000_000L
        val candles = (0 until 15).map { idx ->
            makeEnrichedBar(
                index = idx,
                open = 100.0 + idx * 0.3,
                high = 100.6 + idx * 0.3,
                low = 99.8 + idx * 0.3,
                close = 100.4 + idx * 0.3,
                atr = 1.0,
                ema21 = 95.0,
                supertrendLine = 94.0,
                supertrendDir = 1
            )
        }

        // 1. C1 Regression Proof (LONG): bare breakeven SL == entryPrice after TP1 MUST upgrade once to entry + feeBuffer
        val bareBeLong = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 100.0, // bare breakeven set by Auto-BE or manual BE
            initialStopLoss = 95.0,
            tp1Price = 104.0,
            entryTimestampMs = nowMs - 10_000L
        )
        val upgradedLong = StructureTrailingStopEngine.evaluate(bareBeLong, candles, livePrice = 104.5, nowMs = nowMs)
        assertTrue("Bare breakeven LONG must upgrade to Auto-BE + Phí", upgradedLong.shouldUpdate)
        assertEquals("Auto-BE + Phí", upgradedLong.stageLabel)
        assertTrue("Upgraded SL must sit strictly above entryPrice", upgradedLong.newStopLoss > 100.0)
        assertTrue("Upgraded SL must stay below livePrice", upgradedLong.newStopLoss < 104.5)

        // 2. Subsequent evaluation at same Stage 1 level must be blocked by anti-churn minStep
        val alreadyBeBufferedLong = bareBeLong.copy(stopLoss = upgradedLong.newStopLoss)
        val churnAttempt = StructureTrailingStopEngine.evaluate(alreadyBeBufferedLong, candles, livePrice = 104.6, nowMs = nowMs)
        assertFalse("Subsequent tiny noise must NOT churn SL", churnAttempt.shouldUpdate)

        // 3. C1 Regression Proof (SHORT): bare breakeven SL == entryPrice upgrades once to entry - feeBuffer
        val shortCandles = mirrorCandles(candles, mirrorAxis = 200.0)
        val bareBeShort = makePosition(
            symbol = "SOL/USDT",
            side = TradeSide.SHORT,
            entryPrice = 100.0,
            stopLoss = 100.0,
            initialStopLoss = 105.0,
            tp1Price = 96.0,
            entryTimestampMs = nowMs - 10_000L
        )
        val upgradedShort = StructureTrailingStopEngine.evaluate(bareBeShort, shortCandles, livePrice = 95.5, nowMs = nowMs)
        assertTrue("Bare breakeven SHORT must upgrade to Auto-BE + Phí", upgradedShort.shouldUpdate)
        assertEquals("Auto-BE + Phí", upgradedShort.stageLabel)
        assertTrue("Upgraded SHORT SL must sit strictly below entryPrice", upgradedShort.newStopLoss < 100.0)
        assertFalse(
            "Subsequent SHORT tiny noise must NOT churn SL",
            StructureTrailingStopEngine.evaluate(
                bareBeShort.copy(stopLoss = upgradedShort.newStopLoss),
                shortCandles,
                livePrice = 95.4,
                nowMs = nowMs
            ).shouldUpdate
        )

        // 4. Manual better SL must NEVER move backward
        val manualTightLong = bareBeLong.copy(stopLoss = 103.5)
        val backwardAttempt = StructureTrailingStopEngine.evaluate(manualTightLong, candles, livePrice = 104.5, nowMs = nowMs)
        assertFalse("Manual better SL must never be moved backward", backwardAttempt.shouldUpdate)

        // 5. 3-second anti-spike guard blocks premature move right after entry
        val freshPos = bareBeLong.copy(stopLoss = 95.0, entryTimestampMs = nowMs - 1_500L)
        val spikeBlocked = StructureTrailingStopEngine.evaluate(freshPos, candles, livePrice = 106.0, nowMs = nowMs)
        assertFalse("3s anti-spike guard must block trailing", spikeBlocked.shouldUpdate)

        // 6. Losing trade must never trail
        val losingAttempt = StructureTrailingStopEngine.evaluate(
            bareBeLong.copy(stopLoss = 95.0),
            candles,
            livePrice = 98.5,
            nowMs = nowMs
        )
        assertFalse("Losing trade must never trigger trailing SL", losingAttempt.shouldUpdate)
    }

    @Test
    fun structureTrailingStop_stage2SelectsIctObFvgSwingSupertrendEma21Chandelier_andScansEarlierSwings() {
        val nowMs = 1_700_050_000_000L

        // A. Earlier confirmed swing fallback (M1 fix):
        // Overlapping bars (no FVG/OB) where newest confirmed closed-bar swing at i=13 (n-4, n=17) has low=108.9
        // (too close to livePrice=109.0 with minBreathing=0.45), while earlier confirmed swing at i=7
        // has low=108.0 -> anchor=107.80 (valid & higher than Chandelier 107.45 & Supertrend 101.9!).
        val lows = listOf(
            106.5, 107.0, 107.4, 107.8, 108.4, 108.9, 108.4, 108.0, 108.4, 108.8,
            109.1, 109.4, 109.1, 108.9, 109.1, 109.2, 109.3
        )
        val swingCandles = lows.mapIndexed { i, l ->
            makeEnrichedBar(
                index = i,
                open = l + 0.3,
                high = l + 1.4,
                low = l,
                close = l + 0.6,
                atr = 1.0,
                ema21 = 103.0,
                supertrendLine = 102.0,
                supertrendDir = 1
            )
        }
        val swingPos = makePosition(
            symbol = "AVAX/USDT",
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 95.0,
            initialStopLoss = 95.0,
            entryTimestampMs = nowMs - 20_000L
        )
        val swingDec = StructureTrailingStopEngine.evaluate(swingPos, swingCandles, livePrice = 109.0, nowMs = nowMs)
        assertTrue("Earlier valid confirmed swing must be discovered", swingDec.shouldUpdate)
        assertEquals("Swing Structure", swingDec.stageLabel)
        assertEquals(107.8, swingDec.newStopLoss, 1e-4)

        // B. Closed-Bar ICT Order Block & ICT FVG selection
        // Construct clean bearish OB candle at i=9 (open=105.6, close=105.0, low=104.9, high=105.8) followed by strong displacement FVG at i=10..12
        val ictCandles = ArrayList<Candle>(16)
        for (i in 0 until 9) {
            ictCandles.add(makeEnrichedBar(i, 100.0 + i * 0.4, 100.8 + i * 0.4, 99.8 + i * 0.4, 100.4 + i * 0.4, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        }
        // i=9: down-close Order Block bar right before displacement
        ictCandles.add(makeEnrichedBar(9, open = 105.6, high = 105.8, low = 104.9, close = 105.0, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        // i=10: candle1 (high = 106.0)
        ictCandles.add(makeEnrichedBar(10, open = 105.0, high = 106.0, low = 104.95, close = 105.9, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        // i=11: displacement candle2 (huge green body creating FVG gap between 106.0 and 107.5)
        ictCandles.add(makeEnrichedBar(11, open = 105.9, high = 108.2, low = 105.85, close = 108.0, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1, rvol = 2.0))
        // i=12: candle3 (low = 107.5 > candle1.high = 106.0 -> confirmed Bull FVG [106.0, 107.5]!)
        ictCandles.add(makeEnrichedBar(12, open = 108.0, high = 108.6, low = 107.5, close = 108.4, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        // i=13..15: price continues above FVG without mitigating it
        ictCandles.add(makeEnrichedBar(13, open = 108.4, high = 108.9, low = 108.0, close = 108.6, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        ictCandles.add(makeEnrichedBar(14, open = 108.6, high = 109.1, low = 108.2, close = 108.8, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))
        ictCandles.add(makeEnrichedBar(15, open = 108.8, high = 109.2, low = 108.4, close = 108.9, atr = 1.0, ema21 = 101.0, supertrendLine = 100.5, supertrendDir = 1))

        // At livePrice=107.0 (1.40R -> below 1.50R Chandelier & 1.75R EMA21), ICT FVG low=106.0 -> anchor=105.85 is valid & highest!
        val ictDec = StructureTrailingStopEngine.evaluate(
            swingPos.copy(entryPrice = 100.0, stopLoss = 95.0, initialStopLoss = 95.0),
            ictCandles,
            livePrice = 107.0,
            nowMs = nowMs
        )
        assertTrue("ICT FVG/OB stage 2 must trigger", ictDec.shouldUpdate)
        assertTrue(
            "Expected ICT FVG or ICT Order Block anchor, got: ${ictDec.stageLabel}",
            ictDec.stageLabel == "ICT FVG" || ictDec.stageLabel == "ICT Order Block"
        )

        // C. Supertrend, EMA21 Trend & Chandelier ATR stages (tightly overlapping bars -> no FVG/OB)
        val flatCandles = (0 until 15).map { i ->
            makeEnrichedBar(
                index = i,
                open = 101.0 + i * 0.4,
                high = 102.2 + i * 0.4,
                low = 100.8 + i * 0.4,
                close = 101.4 + i * 0.4,
                atr = 1.0,
                ema21 = 104.0,
                supertrendLine = 106.0,
                supertrendDir = 1
            )
        }
        // At livePrice = 107.0 (1.40R): Supertrend = 106.0 - 0.1 = 105.9 wins!
        val stDec = StructureTrailingStopEngine.evaluate(swingPos, flatCandles, livePrice = 107.0, nowMs = nowMs)
        assertTrue(stDec.shouldUpdate)
        assertEquals("Supertrend", stDec.stageLabel)
        assertEquals(105.9, stDec.newStopLoss, 1e-4)

        // At livePrice = 109.5 (1.90R): EMA21 = 108.8 -> 108.50 > Chandelier (107.95) & Supertrend (105.9)
        val emaCandles = flatCandles.toMutableList().apply {
            set(lastIndex, last().copy(ema21 = 108.8, supertrendLine = 105.0, supertrendDir = 1))
        }
        val emaDec = StructureTrailingStopEngine.evaluate(swingPos, emaCandles, livePrice = 109.5, nowMs = nowMs)
        assertTrue(emaDec.shouldUpdate)
        assertEquals("EMA21 Trend", emaDec.stageLabel)
        assertEquals(108.5, emaDec.newStopLoss, 1e-4)

        // At livePrice = 113.0 (2.60R): Chandelier (113.0 - 1.10*1.0 = 111.9) > EMA21 (104.0) & Supertrend (106.0)
        val chandDec = StructureTrailingStopEngine.evaluate(swingPos, flatCandles, livePrice = 113.0, nowMs = nowMs)
        assertTrue(chandDec.shouldUpdate)
        assertEquals("Chandelier ATR", chandDec.stageLabel)
        assertEquals(111.9, chandDec.newStopLoss, 1e-4)

        // D. PEPE/USDT micro-cap precision guard & PriceFormatter micro-cap preservation
        val pepeEntry = 0.0000080
        val pepeCandles = (0 until 15).map { i ->
            makeEnrichedBar(
                index = i,
                open = 0.0000080 + i * 0.0000001,
                high = 0.0000081 + i * 0.0000001,
                low = 0.00000795 + i * 0.0000001,
                close = 0.00000808 + i * 0.0000001,
                atr = 0.00000025,
                ema21 = 0.0000085,
                supertrendLine = 0.0000088,
                supertrendDir = 1
            )
        }
        val pepePos = makePosition(
            symbol = "PEPE/USDT",
            side = TradeSide.LONG,
            entryPrice = pepeEntry,
            stopLoss = 0.0000075,
            initialStopLoss = 0.0000075,
            amount = 10_000_000.0,
            entryTimestampMs = nowMs - 20_000L
        )
        val pepeDec = StructureTrailingStopEngine.evaluate(pepePos, pepeCandles, livePrice = 0.0000095, nowMs = nowMs)
        assertTrue("PEPE micro-cap must produce valid trailing SL", pepeDec.shouldUpdate)
        assertTrue(pepeDec.newStopLoss > pepeEntry && pepeDec.newStopLoss < 0.0000095)
        assertEquals("0.0000085068", PriceFormatter.formatSmartPrice(0.0000085068))
        assertEquals("0.0000085068", PriceFormatter.formatRawPrice(0.0000085068))
        assertEquals("0.0000123", PriceFormatter.formatSmartPrice(0.0000123))

        // E. Gold XAU/USD (Lot=100 oz, 2 decimals)
        val xauCandles = (0 until 15).map { i ->
            makeEnrichedBar(i, 2600.0 + i * 2.0, 2604.0 + i * 2.0, 2599.0 + i * 2.0, 2602.0 + i * 2.0, atr = 8.0, ema21 = 2610.0, supertrendLine = 2620.0, supertrendDir = 1)
        }
        val xauPos = makePosition(
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            entryPrice = 2600.0,
            stopLoss = 2580.0,
            initialStopLoss = 2580.0,
            amount = 0.10,
            contractSize = 100.0,
            valuePerPoint = 100.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = nowMs - 20_000L
        )
        val xauDec = StructureTrailingStopEngine.evaluate(xauPos, xauCandles, livePrice = 2632.0, nowMs = nowMs)
        assertTrue(xauDec.shouldUpdate)
        assertEquals((xauDec.newStopLoss - 2600.0) * 0.10 * 100.0, xauDec.lockedProfitUsd, 1e-4)

        // F. EUR/USD (5 decimals, Lot=100,000)
        val eurCandles = (0 until 15).map { i ->
            makeEnrichedBar(i, 1.0800 + i * 0.0005, 1.0806 + i * 0.0005, 1.0798 + i * 0.0005, 1.0804 + i * 0.0005, atr = 0.0015, ema21 = 1.0820, supertrendLine = 1.0840, supertrendDir = 1)
        }
        val eurPos = makePosition(
            symbol = "EUR/USD",
            side = TradeSide.LONG,
            entryPrice = 1.08000,
            stopLoss = 1.07500,
            initialStopLoss = 1.07500,
            amount = 0.05,
            contractSize = 100_000.0,
            valuePerPoint = 100_000.0,
            quoteCurrency = "USD",
            isLotUnit = true,
            entryTimestampMs = nowMs - 20_000L
        )
        val eurDec = StructureTrailingStopEngine.evaluate(eurPos, eurCandles, livePrice = 1.08800, nowMs = nowMs)
        assertTrue(eurDec.shouldUpdate)
        assertTrue(eurDec.newStopLoss > 1.08000 && eurDec.newStopLoss < 1.08800)

        // G. Dynamic USD/JPY VPP evaluated at roundedSl (exact exit price, M1 fix)
        val jpyCandles = (0 until 15).map { i ->
            makeEnrichedBar(i, 150.0 + i * 0.2, 150.4 + i * 0.2, 149.9 + i * 0.2, 150.3 + i * 0.2, atr = 0.50, ema21 = 151.0, supertrendLine = 152.5, supertrendDir = 1)
        }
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
            entryTimestampMs = nowMs - 20_000L
        )
        val jpyDec = StructureTrailingStopEngine.evaluate(jpyPos, jpyCandles, livePrice = 154.000, nowMs = nowMs)
        assertTrue(jpyDec.shouldUpdate)
        val expectedLockedAtSlExit = (jpyDec.newStopLoss - 150.000) * 0.10 * (100_000.0 / jpyDec.newStopLoss)
        assertEquals(
            "USD/JPY lockedProfitUsd must evaluate dynamic VPP at exact exit price (roundedSl)",
            expectedLockedAtSlExit,
            jpyDec.lockedProfitUsd,
            1e-4
        )
    }

    @Test
    fun positionManager_applyTrailingStop_andMergeSyncedPreservesMonotonicTrailingSl() {
        val pm = PositionManager(initialBalance = 10_000.0)
        val limits = MarketLimits(
            minAmount = 0.01,
            minCost = 1.0,
            contractSize = 100.0,
            valuePerPoint = 100.0,
            marginPerUnit = 260_000.0,
            isLotUnit = true
        )
        val nowMs = 1_700_000_000_000L
        val openRes = pm.openPosition(
            symbol = "XAU/USD",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 50,
            amount = 0.10,
            entryPrice = 2600.0,
            stopLoss = 2580.0,
            takeProfit = 2680.0,
            limits = limits,
            quoteCurrency = "USD",
            nowMs = nowMs,
            entryTimeframe = "4h"
        )
        assertTrue(openRes.isSuccess)
        val pos = openRes.getOrNull()!!
        assertEquals("4h", pos.entryTimeframe)

        // Apply trailing SL into profit
        val trailRes = pm.applyTrailingStop(
            positionId = pos.id,
            newStopLoss = 2622.50,
            stageLabel = "ICT Order Block",
            reasonVi = "Dời SL theo ICT Order Block @ 2,622.50",
            livePrice = 2640.0,
            nowMs = nowMs + 10_000L
        )
        assertTrue(trailRes.isSuccess)
        val moved = trailRes.getOrNull()!!
        assertEquals(2580.0, moved.oldStopLoss, 1e-6)
        assertEquals(2622.50, moved.newStopLoss, 1e-6)
        assertTrue(moved.position.trailingActivated)
        assertEquals("ICT Order Block", moved.position.trailingReason)

        // Reject backward SL or SL >= livePrice
        assertTrue(pm.applyTrailingStop(pos.id, 2610.0, "Backward", "bad", 2640.0).isFailure)
        assertTrue(pm.applyTrailingStop(pos.id, 2645.0, "AboveLive", "bad", 2640.0).isFailure)

        // H1 Proof: MT5 Bridge sync returns stale lower SL (2580.0) -> local ratcheted 2622.50 MUST survive!
        val staleExchangePos = moved.position.copy(
            stopLoss = 2580.0,
            trailingActivated = false,
            trailingReason = "",
            entryTimeframe = "",
            syncedFromExchange = true
        )
        pm.mergeSyncedExchangePositions(listOf(staleExchangePos))
        val afterStaleMerge = pm.snapshotPositions().single()
        assertEquals("Monotonic trailed SL must NOT revert on MT5 sync", 2622.50, afterStaleMerge.stopLoss, 1e-6)
        assertTrue(afterStaleMerge.trailingActivated)
        assertEquals("4h", afterStaleMerge.entryTimeframe)

        // Tighter exchange SL (e.g., manually raised on MT5 desktop to 2630.0) IS monotonically adopted
        pm.mergeSyncedExchangePositions(listOf(staleExchangePos.copy(stopLoss = 2630.0)))
        val afterTighterMerge = pm.snapshotPositions().single()
        assertEquals(2630.0, afterTighterMerge.stopLoss, 1e-6)

        // M1 Proof: updatePositionTpSl adopts initialStopLoss when missing and new SL is on risk side
        val noSlOpen = pm.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.01,
            entryPrice = 60_000.0,
            stopLoss = 0.0,
            takeProfit = 65_000.0,
            limits = MarketLimits(marginPerUnit = 60_000.0),
            nowMs = nowMs + 1_000L,
            entryTimeframe = "1h"
        ).getOrNull()!!
        assertEquals(0.0, noSlOpen.initialStopLoss, 1e-9)
        assertTrue(pm.updatePositionTpSl(noSlOpen.id, newSl = 58_500.0, newTp = 65_000.0, livePrice = 60_200.0).isSuccess)
        assertEquals(58_500.0, pm.getPositionById(noSlOpen.id)!!.initialStopLoss, 1e-6)

        // H4 Proof: BotStateStore persists & restores entryTimeframe faithfully
        val tempDir = File(System.getProperty("java.io.tmpdir", "."), "mybot_v5_test_${System.nanoTime()}")
        try {
            val store = BotStateStore(tempDir)
            store.saveState(
                TradingPlatform.MT5,
                AccountEnv.TESTNET,
                PersistedBotState(positions = pm.snapshotPositions())
            )
            val restored = store.loadState(TradingPlatform.MT5, AccountEnv.TESTNET)
            val restoredXau = restored.positions.first { it.symbol == "XAU/USD" }
            assertEquals("4h", restoredXau.entryTimeframe)
            assertEquals(2630.0, restoredXau.stopLoss, 1e-6)
        } finally {
            tempDir.deleteRecursively()
        }

        // C2 Proof: PriceFormatter.floorAmount never rounds up past available balance & avoids IEEE-754 under-floor
        assertEquals(0.05, PriceFormatter.floorAmount(0.05, isLotUnit = true), 1e-9)
        assertEquals(0.01, PriceFormatter.floorAmount(0.0199, isLotUnit = true), 1e-9)
        assertEquals(0.0, PriceFormatter.floorAmount(0.0099, isLotUnit = true), 1e-9)
        assertEquals(0.9999, PriceFormatter.floorAmount(0.99999, isLotUnit = false), 1e-9)
    }

    @Test
    fun tradingViewSymbolParity_andLightweightChartHtmlSanitization() {
        val engine = DefaultAnalysisEngine()
        assertEquals("BINANCE:BTCUSDT.P", engine.toTradingViewSymbol("BTC/USDT", TradingPlatform.BINANCE, MarketMode.FUTURES))
        assertEquals("BINANCE:BTCUSDT", engine.toTradingViewSymbol("BTC/USDT", TradingPlatform.BINANCE, MarketMode.SPOT))
        assertEquals("BINANCE:ETHUSDT.P", engine.toTradingViewSymbol("ETH/USDT", TradingPlatform.BINANCE, MarketMode.FUTURES))
        assertEquals("OANDA:XAUUSD", engine.toTradingViewSymbol("XAU/USD", TradingPlatform.MT5, MarketMode.FUTURES))
        assertEquals("OANDA:XAUUSD", engine.toTradingViewSymbol("XAU/USD", TradingPlatform.EXNESS, MarketMode.FUTURES))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BYBIT"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("OKX"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BITGET"))
        assertEquals(TradingPlatform.EXNESS, TradingPlatform.fromId("EXNESS"))

        // Unified offline Lightweight Charts HTML & JSON sanitization prevents </script> injection & \u2028/\u2029 JS breaks
        val maliciousJson = """{"symbol":"BINANCE:BTCUSDT.P</script><script>alert('xss')</script>\u2028\u2029"}"""
        val sanitizedJson = TradingViewLightweightHtml.sanitizeJsonForJs(maliciousJson)
        assertFalse("Sanitized JSON must escape </script>", sanitizedJson.contains("</script>", ignoreCase = true))
        assertFalse("Sanitized JSON must escape U+2028", sanitizedJson.contains("\u2028"))
        assertFalse("Sanitized JSON must escape U+2029", sanitizedJson.contains("\u2029"))
        assertTrue(sanitizedJson.contains("<\\/script>"))

        val cacheField = TradingViewLightweightHtml::class.java.getDeclaredField("cachedJs").apply {
            isAccessible = true
        }
        val prevCached = cacheField.get(TradingViewLightweightHtml)
        try {
            cacheField.set(TradingViewLightweightHtml, "window.LightweightCharts = {};")
            val html = TradingViewLightweightHtml.buildHtml(ContextWrapper(null), maliciousJson)
            assertTrue(html.contains("window.quantSetFullData("))
            assertFalse("Inline bootstrap must never emit raw </script> breakout", html.contains("</script><script>alert"))
            assertFalse("Offline Lightweight Charts HTML must never reference s3.tradingview.com/tv.js", html.contains("s3.tradingview.com"))
        } finally {
            cacheField.set(TradingViewLightweightHtml, prevCached)
        }
    }

    @Test
    fun credentialVault_clearAllCredentials_memoryHygiene_andAppLoggerRingBuffer() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val logger = DefaultAppLogger(isDebugBuild = true, maxEntries = 20)
                val vault = CredentialVault.inMemory(logger)

                vault.setOnboardingCompleted(true)
                vault.saveCredentials(
                    TradingPlatform.BINANCE,
                    AccountEnv.MAINNET,
                    PlatformCredentials(apiKey = "bn_key_1234567890", apiSecret = "bn_secret_abcdefghij")
                )
                vault.saveCredentials(
                    TradingPlatform.BINANCE,
                    AccountEnv.TESTNET,
                    PlatformCredentials(apiKey = "bn_test_1234567890", apiSecret = "bn_test_secret_abcdefghij")
                )
                vault.saveCredentials(
                    TradingPlatform.MT5,
                    AccountEnv.MAINNET,
                    PlatformCredentials(mt5Login = "12345678", mt5Password = "Mt5Secret#1", mt5Server = "MetaQuotes-Demo", mt5BridgeUrl = "http://127.0.0.1:5000")
                )
                assertTrue(vault.isConfigured(TradingPlatform.BINANCE, AccountEnv.MAINNET))
                assertTrue(vault.isConfigured(TradingPlatform.BINANCE, AccountEnv.TESTNET))
                assertTrue(vault.isConfigured(TradingPlatform.MT5, AccountEnv.MAINNET))

                // Wipe ALL credentials across all platforms & both environments while preserving onboarding flag
                vault.clearAllCredentials()
                assertTrue("clearAllCredentials must preserve onboardingCompleted=true", vault.isOnboardingCompleted())
                for (platform in TradingPlatform.entries) {
                    for (env in AccountEnv.entries) {
                        assertFalse(
                            "Expected ${platform.id}/${env.id} to be cleared",
                            vault.isConfigured(platform, env)
                        )
                    }
                }

                // DefaultAppLogger ring buffer strictly caps at maxEntries=20 & redacts secrets/throwables
                logger.clear()
                val secretHex = "abcdef0123456789abcdef0123456789"
                for (i in 1..45) {
                    logger.w(
                        feature = "PORTFOLIO",
                        layer = "TRAIL_SL",
                        message = "Entry #$i api_secret=TopSecretValue$i",
                        context = mapOf("apiKey" to "RAW_API_KEY_$i", "symbol" to "BTC/USDT"),
                        throwable = IllegalStateException("HTTP fail signature=$secretHex")
                    )
                }
                val entries = logger.logs.value
                assertEquals("Ring buffer must cap strictly at maxEntries", 20, entries.size)
                assertTrue("Newest entry must be first", entries.first().message.contains("Entry #45"))
                assertTrue("Oldest retained entry must be #26", entries.last().message.contains("Entry #26"))
                for (e in entries) {
                    assertFalse("Raw api_secret must never appear in logs", e.message.contains("TopSecretValue"))
                    assertFalse("Raw apiKey context must never appear in logs", e.message.contains("RAW_API_KEY_"))
                    assertFalse("Raw throwable signature must never appear in logs", e.message.contains(secretHex))
                    assertTrue("Redaction mask must appear", e.message.contains(DefaultAppLogger.REDACTED_MASK))
                }

                // M2 Proof: LogsViewModel Trade filter (1) includes TRAIL_SL, AUTO_BE, and PORTFOLIO logs
                val vm = LogsViewModel(ObserveLogsUseCase(logger), ClearLogsUseCase(logger))
                vm.onEvent(LogsUiEvent.SelectFilter(1))
                val state = vm.uiState.first { it.selectedFilter == 1 }
                assertEquals("All 20 PORTFOLIO/TRAIL_SL entries must match Trade filter", 20, state.filteredLogs.size)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
