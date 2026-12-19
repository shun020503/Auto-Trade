package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TrailingStopDecision
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round

/**
 * Pure-Kotlin institutional structure-based dynamic Trailing Stop-Loss engine.
 *
 * Combines 8-Layer Quant indicators (Confirmed Non-Repainting Swing Fractals, Supertrend,
 * EMA21, Chandelier ATR) with Audited ICT Smart Money anchors (Closed-Bar Order Block & FVG)
 * to monotonically lock net profit while leaving ATR breathing room against wick noise.
 *
 * Strictly 100% Bull/Bear mirror-symmetric and ZERO `android.*` imports.
 */
object StructureTrailingStopEngine {

    const val ANTI_SPIKE_GUARD_MS = 3_000L

    fun evaluate(
        position: PositionItem,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): TrailingStopDecision {
        if (!livePrice.isFinite() || livePrice <= 0.0 ||
            !position.entryPrice.isFinite() || position.entryPrice <= 0.0 ||
            enrichedCandles.size < 10
        ) {
            return TrailingStopDecision()
        }

        if (position.entryTimestampMs > 0L && (nowMs - position.entryTimestampMs) < ANTI_SPIKE_GUARD_MS) {
            return TrailingStopDecision()
        }

        val isLong = position.side == TradeSide.LONG
        val profitDist = if (isLong) {
            livePrice - position.entryPrice
        } else {
            position.entryPrice - livePrice
        }
        if (!profitDist.isFinite() || profitDist <= 0.0) {
            return TrailingStopDecision()
        }

        val last = enrichedCandles.last()
        val atr = last.atr.takeIf { it.isFinite() && it > 0.0 } ?: (position.entryPrice * 0.008)
        val safeAmount = position.amount.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        val rawInitialRisk = if (position.initialStopLoss.isFinite() && position.initialStopLoss > 0.0) {
            abs(position.entryPrice - position.initialStopLoss)
        } else {
            atr * 1.8
        }
        val initialRisk = max(rawInitialRisk, position.entryPrice * 0.0005)
        val rMultiple = profitDist / initialRisk

        val feeBuffer = max(position.entryPrice * 0.0008, atr * 0.08)
        val minBreathing = atr * 0.45
        val minStep = max(atr * 0.15, position.entryPrice * 0.0012)

        val hitTp1 = position.tp1Price.isFinite() && position.tp1Price > 0.0 && if (isLong) {
            livePrice >= position.tp1Price
        } else {
            livePrice <= position.tp1Price
        }

        if (rMultiple < 0.30 && !hitTp1) {
            return TrailingStopDecision(rMultiple = rMultiple)
        }

        val currentSl = position.stopLoss.takeIf { it.isFinite() } ?: 0.0

        // Stage 0: +0.30R .. < +0.80R (before TP1) -> Pre-BE Structural Risk Tightening on loss side only
        if (rMultiple >= 0.30 && rMultiple < 0.80 && !hitTp1) {
            val slOnRiskSideOrUnset = currentSl <= 0.0 ||
                (isLong && currentSl < position.entryPrice) ||
                (!isLong && currentSl > position.entryPrice)
            if (!slOnRiskSideOrUnset) {
                return TrailingStopDecision(rMultiple = rMultiple)
            }

            val preBeBreathing = atr * 0.65
            val ictZones = AuditedIctAnalyzer.findUnmitigatedZones(enrichedCandles, livePrice, atr)
            val preBeSwing = findProtectedSwingAnchor(
                candles = enrichedCandles,
                isLong = isLong,
                atr = atr,
                livePrice = livePrice,
                minBreathing = preBeBreathing,
                boundExclusive = position.entryPrice
            )

            val stage0Candidates = ArrayList<Pair<Double, String>>(8)
            if (isLong) {
                for (zone in ictZones.bullZones) {
                    if (zone.obHigh > 0.0 && zone.obLow.isFinite() && zone.obLow > 0.0) {
                        stage0Candidates.add((zone.obLow - 0.15 * atr) to "Giảm Rủi Ro • ICT OB")
                    }
                    if (zone.gapLow.isFinite() && zone.gapLow > 0.0) {
                        stage0Candidates.add((zone.gapLow - 0.15 * atr) to "Giảm Rủi Ro • ICT FVG")
                    }
                }
                if (preBeSwing != null) {
                    stage0Candidates.add(preBeSwing to "Giảm Rủi Ro • Swing")
                }
                if (last.supertrendDir == 1 && last.supertrendLine.isFinite() && last.supertrendLine > 0.0) {
                    stage0Candidates.add((last.supertrendLine - 0.10 * atr) to "Giảm Rủi Ro • Supertrend")
                }
            } else {
                for (zone in ictZones.bearZones) {
                    if (zone.obHigh > 0.0 && zone.obHigh.isFinite()) {
                        stage0Candidates.add((zone.obHigh + 0.15 * atr) to "Giảm Rủi Ro • ICT OB")
                    }
                    if (zone.gapHigh.isFinite() && zone.gapHigh > 0.0) {
                        stage0Candidates.add((zone.gapHigh + 0.15 * atr) to "Giảm Rủi Ro • ICT FVG")
                    }
                }
                if (preBeSwing != null) {
                    stage0Candidates.add(preBeSwing to "Giảm Rủi Ro • Swing")
                }
                if (last.supertrendDir == -1 && last.supertrendLine.isFinite() && last.supertrendLine > 0.0) {
                    stage0Candidates.add((last.supertrendLine + 0.10 * atr) to "Giảm Rủi Ro • Supertrend")
                }
            }

            if (stage0Candidates.isEmpty()) {
                return TrailingStopDecision(rMultiple = rMultiple)
            }

            val validStage0 = stage0Candidates.filter { (anchor, _) ->
                anchor.isFinite() && anchor > 0.0 && if (isLong) {
                    anchor < position.entryPrice &&
                        anchor <= livePrice - preBeBreathing &&
                        (currentSl <= 0.0 || anchor > currentSl)
                } else {
                    anchor > position.entryPrice &&
                        anchor >= livePrice + preBeBreathing &&
                        (currentSl <= 0.0 || anchor < currentSl)
                }
            }

            val orderedStage0 = if (isLong) {
                validStage0.sortedByDescending { it.first }
            } else {
                validStage0.sortedBy { it.first }
            }

            val chosenStage0 = orderedStage0.firstNotNullOfOrNull { (rawAnchor, label) ->
                val rounded = roundTrailingPrice(position.symbol, rawAnchor)
                if (!rounded.isFinite() || rounded <= 0.0) return@firstNotNullOfOrNull null
                val stage0SideAndBreathingValid = if (isLong) {
                    rounded < position.entryPrice &&
                        rounded < livePrice &&
                        rounded <= livePrice - preBeBreathing + 1e-12
                } else {
                    rounded > position.entryPrice &&
                        rounded > livePrice &&
                        rounded >= livePrice + preBeBreathing - 1e-12
                }
                if (!stage0SideAndBreathingValid) return@firstNotNullOfOrNull null
                if (currentSl > 0.0) {
                    val passesStep = if (isLong) {
                        rounded > currentSl && (rounded - currentSl) >= minStep
                    } else {
                        rounded < currentSl && (currentSl - rounded) >= minStep
                    }
                    if (!passesStep) return@firstNotNullOfOrNull null
                }
                rounded to label
            } ?: return TrailingStopDecision(rMultiple = rMultiple)

            val (roundedSl, chosenLabel) = chosenStage0
            val effectiveVpp = computeEffectiveValuePerPoint(position, roundedSl)
            val residualRiskUsd = abs(position.entryPrice - roundedSl) * safeAmount * effectiveVpp
            val reasonVi = "Thu hẹp SL theo $chosenLabel @ ${PriceFormatter.formatSmartPrice(roundedSl)} " +
                "(+${String.format(Locale.US, "%.2f", rMultiple)}R • Rủi ro còn -${PriceFormatter.formatUsdt(residualRiskUsd)} ${position.quoteCurrency})"

            return TrailingStopDecision(
                shouldUpdate = true,
                newStopLoss = roundedSl,
                stageLabel = chosenLabel,
                reasonVi = reasonVi,
                lockedProfitUsd = 0.0,
                rMultiple = rMultiple,
                residualRiskUsd = residualRiskUsd,
                isRiskReductionOnly = true
            )
        }

        val candidates = ArrayList<Pair<Double, String>>(8)

        // Stage 1: Profit >= 0.80R or TP1 touched -> lock Breakeven + round-trip fee cushion
        if (rMultiple >= 0.80 || hitTp1) {
            val beLock = if (isLong) {
                position.entryPrice + feeBuffer
            } else {
                position.entryPrice - feeBuffer
            }
            candidates.add(beLock to "Auto-BE + Phí")
        }

        // Stage 2: Profit >= 1.15R -> harvest confirmed ICT & Quant structural anchors
        if (rMultiple >= 1.15) {
            val ictZones = AuditedIctAnalyzer.findUnmitigatedZones(enrichedCandles, livePrice, atr)
            val swingAnchor = findProtectedSwingAnchor(enrichedCandles, isLong, atr, livePrice, minBreathing)
            if (isLong) {
                for (zone in ictZones.bullZones) {
                    if (zone.obHigh > 0.0 && zone.obLow.isFinite() && zone.obLow > 0.0) {
                        candidates.add((zone.obLow - 0.15 * atr) to "ICT Order Block")
                    }
                    if (zone.gapLow.isFinite() && zone.gapLow > 0.0) {
                        candidates.add((zone.gapLow - 0.15 * atr) to "ICT FVG")
                    }
                }
                if (swingAnchor != null) {
                    candidates.add(swingAnchor to "Swing Structure")
                }
                if (last.supertrendDir == 1 && last.supertrendLine.isFinite() && last.supertrendLine > 0.0) {
                    candidates.add((last.supertrendLine - 0.10 * atr) to "Supertrend")
                }
                if (rMultiple >= 1.75 && last.ema21.isFinite() && last.ema21 > 0.0) {
                    candidates.add((last.ema21 - 0.30 * atr) to "EMA21 Trend")
                }
                if (rMultiple >= 1.50) {
                    val mult = if (rMultiple >= 2.50) 1.10 else 1.55
                    candidates.add((livePrice - mult * atr) to "Chandelier ATR")
                }
            } else {
                for (zone in ictZones.bearZones) {
                    if (zone.obHigh > 0.0 && zone.obHigh.isFinite()) {
                        candidates.add((zone.obHigh + 0.15 * atr) to "ICT Order Block")
                    }
                    if (zone.gapHigh.isFinite() && zone.gapHigh > 0.0) {
                        candidates.add((zone.gapHigh + 0.15 * atr) to "ICT FVG")
                    }
                }
                if (swingAnchor != null) {
                    candidates.add(swingAnchor to "Swing Structure")
                }
                if (last.supertrendDir == -1 && last.supertrendLine.isFinite() && last.supertrendLine > 0.0) {
                    candidates.add((last.supertrendLine + 0.10 * atr) to "Supertrend")
                }
                if (rMultiple >= 1.75 && last.ema21.isFinite() && last.ema21 > 0.0) {
                    candidates.add((last.ema21 + 0.30 * atr) to "EMA21 Trend")
                }
                if (rMultiple >= 1.50) {
                    val mult = if (rMultiple >= 2.50) 1.10 else 1.55
                    candidates.add((livePrice + mult * atr) to "Chandelier ATR")
                }
            }
        }

        if (candidates.isEmpty()) {
            return TrailingStopDecision(rMultiple = rMultiple)
        }

        val validCandidates = candidates.filter { (anchor, _) ->
            anchor.isFinite() && anchor > 0.0 && if (isLong) {
                anchor >= position.entryPrice + feeBuffer && anchor <= livePrice - minBreathing
            } else {
                anchor <= position.entryPrice - feeBuffer && anchor >= livePrice + minBreathing
            }
        }

        val orderedCandidates = if (isLong) {
            validCandidates.sortedByDescending { it.first }
        } else {
            validCandidates.sortedBy { it.first }
        }

        val chosen = orderedCandidates.firstNotNullOfOrNull { (rawAnchor, label) ->
            val rounded = roundTrailingPrice(position.symbol, rawAnchor)
            if (!rounded.isFinite() || rounded <= 0.0) return@firstNotNullOfOrNull null

            // Strict market-side, breathing room, and profit-protection invariant after rounding
            val sideAndBreathingValid = if (isLong) {
                rounded > position.entryPrice &&
                    rounded < livePrice &&
                    rounded <= livePrice - minBreathing + 1e-12
            } else {
                rounded < position.entryPrice &&
                    rounded > livePrice &&
                    rounded >= livePrice + minBreathing - 1e-12
            }
            if (!sideAndBreathingValid) return@firstNotNullOfOrNull null

            // Strict monotonic ratchet & anti-churn step guard
            // Allows upgrading risk-side or bare breakeven (currentSl <= entryPrice) once to entry ± feeBuffer,
            // while subsequent profit-locking ratchets enforce minStep.
            if (currentSl > 0.0) {
                if (isLong) {
                    val improves = rounded > currentSl
                    val crossesFromLossOrBe = currentSl <= position.entryPrice
                    val passesStep = crossesFromLossOrBe || (rounded - currentSl) >= minStep
                    if (!improves || !passesStep) return@firstNotNullOfOrNull null
                } else {
                    val improves = rounded < currentSl
                    val crossesFromLossOrBe = currentSl >= position.entryPrice
                    val passesStep = crossesFromLossOrBe || (currentSl - rounded) >= minStep
                    if (!improves || !passesStep) return@firstNotNullOfOrNull null
                }
            }
            rounded to label
        } ?: return TrailingStopDecision(rMultiple = rMultiple)

        val (roundedSl, chosenLabel) = chosen
        val effectiveVpp = computeEffectiveValuePerPoint(position, roundedSl)
        val lockedProfitUsd = abs(roundedSl - position.entryPrice) * safeAmount * effectiveVpp
        val reasonVi = String.format(
            Locale.US,
            "Dời SL theo %s @ %s (+%.2fR • Khóa +%s %s)",
            chosenLabel,
            PriceFormatter.formatSmartPrice(roundedSl),
            rMultiple,
            PriceFormatter.formatUsdt(lockedProfitUsd),
            position.quoteCurrency
        )

        return TrailingStopDecision(
            shouldUpdate = true,
            newStopLoss = roundedSl,
            stageLabel = chosenLabel,
            reasonVi = reasonVi,
            lockedProfitUsd = lockedProfitUsd,
            rMultiple = rMultiple,
            residualRiskUsd = 0.0,
            isRiskReductionOnly = false
        )
    }

    /**
     * Locates the most recent confirmed non-repainting 5-bar closed swing fractal (`i in 2..(n - 4)`,
     * never touching the live forming bar `candles[n - 1]`) whose protected anchor leaves at least
     * [minBreathing] clearance from [livePrice], optionally bounded strictly below (LONG) / above
     * (SHORT) [boundExclusive], scanning backward to earlier confirmed swings if the newest fractal
     * is too close.
     */
    private fun findProtectedSwingAnchor(
        candles: List<Candle>,
        isLong: Boolean,
        atr: Double,
        livePrice: Double,
        minBreathing: Double,
        boundExclusive: Double? = null
    ): Double? {
        val n = candles.size
        if (n < 6) return null
        for (i in (n - 4) downTo 2) {
            val c = candles[i]
            val p1 = candles[i - 1]
            val p2 = candles[i - 2]
            val n1 = candles[i + 1]
            val n2 = candles[i + 2]
            if (isLong) {
                if (c.low.isFinite() && c.low > 0.0 &&
                    c.low <= p1.low && c.low < p2.low &&
                    c.low <= n1.low && c.low < n2.low
                ) {
                    val anchor = c.low - 0.20 * atr
                    val withinBound = boundExclusive == null || anchor < boundExclusive
                    if (anchor.isFinite() && anchor > 0.0 && withinBound && anchor <= livePrice - minBreathing) {
                        return anchor
                    }
                }
            } else {
                if (c.high.isFinite() && c.high > 0.0 &&
                    c.high >= p1.high && c.high > p2.high &&
                    c.high >= n1.high && c.high > n2.high
                ) {
                    val anchor = c.high + 0.20 * atr
                    val withinBound = boundExclusive == null || anchor > boundExclusive
                    if (anchor.isFinite() && anchor > 0.0 && withinBound && anchor >= livePrice + minBreathing) {
                        return anchor
                    }
                }
            }
        }
        return null
    }

    private fun computeEffectiveValuePerPoint(position: PositionItem, livePrice: Double): Double {
        if (position.isLotUnit &&
            position.symbol.uppercase(Locale.US).startsWith("USD/") &&
            livePrice > 0.0
        ) {
            return position.contractSize / livePrice
        }
        return position.valuePerPoint.takeIf { it.isFinite() && it > 0.0 }
            ?: position.contractSize.coerceAtLeast(1.0)
    }

    internal fun roundTrailingPrice(symbol: String, price: Double): Double {
        if (!price.isFinite() || price <= 0.0) return 0.0
        val absP = abs(price)
        if (absP >= 1e-4) {
            val rounded = PriceFormatter.roundPrice(symbol, price)
            if (rounded > 0.0) return rounded
        }
        // Micro-cap precision guard (e.g., PEPE/USDT ~ 0.0000085): preserve >= 5 sig figs
        val mag = floor(log10(absP)).toInt()
        val sigDecimals = (4 - mag).coerceIn(7, 12)
        val factor = 10.0.pow(sigDecimals)
        val fine = round(price * factor) / factor
        return if (fine > 0.0) fine else price
    }
}
