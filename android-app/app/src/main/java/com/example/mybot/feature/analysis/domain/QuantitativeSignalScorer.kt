package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PillarScores
import com.example.mybot.core.contracts.ScoredSignal
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * 5-Pillar Orthogonal 100.0-Point Quantitative & ICT Signal Scorer (Zero Double-Counting,
 * 100% Bull/Bear Mirror Symmetry, Relative IEEE-754 Epsilon Guards):
 * - Pillar 1 (max 26.0): EMA Ribbon (17.0) + Supertrend (9.0)
 * - Pillar 2 (max 14.0): DI+/DI- (8.0) + ADX strength (6.0)
 * - Pillar 3 (max 20.0): MACD (10.0) + 100%-Symmetric RSI(14)/StochRSI (10.0)
 * - Pillar 4 (max 14.0): VWAP (7.0) + RVOL participation (+7.0 / -2.5 dead volume)
 * - Pillar 5 (max 26.0): Audited ICT OTE/Zone (8.0 / -6.0 FOMO) + Independent ATR-Proximity
 *                        FVG/OB (7.0) + Sweep/MSS (8.0 / -7.0 Trap Veto) + Killzone/Macro (+3.0/-3.0)
 */
object QuantitativeSignalScorer {

    private val DOWNTREND_TOKENS = listOf("GIẢM", "BEAR", "DOWNTREND")

    private const val CLOSED_CANDLE_MIN_HISTORY = 60
    private const val FLASH_WICK_ATR_THRESHOLD = 3.5
    private const val FLASH_WICK_SCORE_PENALTY = 12.0
    private const val FLASH_WICK_WIN_CAP = 64
    private const val MID_BAR_REPAINT_PENALTY = 4.0

    private const val EXTREME_VOLATILITY_ATR_PCT = 0.07
    private const val EXTREME_VOLATILITY_SCORE_PENALTY = 14.0
    private const val EXTREME_VOLATILITY_WIN_CAP = 60

    private const val DEAD_CHOP_MAX_ADX = 16.0
    private const val DEAD_CHOP_MAX_BB_WIDTH = 2.2
    private const val DEAD_CHOP_MAX_RVOL = 1.3
    private const val DEAD_CHOP_SCORE_PENALTY = -10.0

    private const val TUG_OF_WAR_STRONG_GAP = 6.0
    private const val TUG_OF_WAR_AMBIGUOUS_GAP = 10.0
    private const val TUG_OF_WAR_STRONG_PENALTY = 8.0
    private const val TUG_OF_WAR_MILD_PENALTY = 5.0
    private const val TUG_OF_WAR_WIN_CAP = 62

    private data class DirectionalBreakdown(
        val bullPts: Double,
        val bearPts: Double,
        val p1Bull: Double,
        val p1Bear: Double,
        val p2Bull: Double,
        val p2Bear: Double,
        val p3Bull: Double,
        val p3Bear: Double,
        val p4Bull: Double,
        val p4Bear: Double,
        val p5Bull: Double,
        val p5Bear: Double
    )

    fun isDowntrend(rec: TradeRecommendation): Boolean {
        if (rec.isSpotDowntrend) return true
        val status = rec.trendStatus.uppercase(Locale.US)
        return DOWNTREND_TOKENS.any { it in status }
    }

    private fun finiteOr(v: Double, fallback: Double): Double =
        if (v.isFinite()) v else fallback

    fun extractSnapshot(
        candles: List<Candle>,
        currentPrice: Double,
        nowEpochMs: Long = System.currentTimeMillis()
    ): IndicatorSnapshot {
        if (candles.isEmpty()) {
            val p = if (currentPrice.isFinite() && currentPrice > 0.0) currentPrice else 1.0
            val atr = max(1e-12, p * 0.012)
            val ict = AuditedIctAnalyzer.analyze(emptyList(), p, atr, 1.0, nowEpochMs)
            return IndicatorSnapshot(
                currentPrice = p,
                ema21 = p,
                ema50 = p,
                ema200 = p,
                ema200Rising = false,
                ema200Falling = false,
                rsiCurr = 50.0,
                rsiPrev = 50.0,
                stochK = 50.0,
                stochD = 50.0,
                macdLine = 0.0,
                macdSig = 0.0,
                macdHist = 0.0,
                macdHistPrev = 0.0,
                atrVal = atr,
                adxVal = 15.0,
                plusDi = 0.0,
                minusDi = 0.0,
                stDir = 1,
                stLine = p,
                vwapVal = p,
                rvolVal = 1.0,
                bbWidth = 0.0,
                bbPctB = 0.5,
                swingHigh = p + atr,
                swingLow = max(1e-12, p - atr),
                macroHigh = p + atr,
                macroLow = max(1e-12, p - atr),
                fibRange = max(atr * 0.5, 2.0 * atr),
                ict = ict
            )
        }

        val curr = candles.last()
        val useClosedBar = candles.size >= CLOSED_CANDLE_MIN_HISTORY
        val indicatorIdx = if (useClosedBar) candles.size - 2 else candles.size - 1
        val prevIndicatorIdx = if (indicatorIdx >= 1) indicatorIdx - 1 else indicatorIdx
        val indicatorBar = candles[indicatorIdx]
        val prevBar = candles[prevIndicatorIdx]

        val effPrice = when {
            currentPrice.isFinite() && currentPrice > 0.0 -> currentPrice
            curr.close.isFinite() && curr.close > 0.0 -> curr.close
            indicatorBar.close.isFinite() && indicatorBar.close > 0.0 -> indicatorBar.close
            else -> 1.0
        }

        val ema21 = finiteOr(indicatorBar.ema21, effPrice)
        val ema50 = finiteOr(indicatorBar.ema50, effPrice)
        val ema200 = finiteOr(indicatorBar.ema200, effPrice)

        val closedAtrRaw = finiteOr(indicatorBar.atr, 0.0)
        val currAtrRaw = finiteOr(curr.atr, 0.0)
        val atrRaw = if (closedAtrRaw > 0.0) closedAtrRaw else currAtrRaw
        val atrVal = if (atrRaw > 0.0) atrRaw else max(1e-12, effPrice * 0.012)

        val lookback = candles.takeLast(22)
        val recentBars = if (lookback.size > 3) lookback.dropLast(1) else lookback
        val macroBars = if (candles.size > 10) candles.takeLast(56).dropLast(1) else recentBars

        val swingHigh = recentBars.maxOfOrNull { if (it.high.isFinite()) it.high else effPrice } ?: (effPrice + atrVal)
        val swingLow = recentBars.minOfOrNull { if (it.low.isFinite()) it.low else effPrice } ?: max(1e-12, effPrice - atrVal)
        val macroHigh = macroBars.maxOfOrNull { if (it.high.isFinite()) it.high else swingHigh } ?: swingHigh
        val macroLow = macroBars.minOfOrNull { if (it.low.isFinite()) it.low else swingLow } ?: swingLow
        val fibRange = max(atrVal * 0.5, swingHigh - swingLow)

        val refSpan = min(indicatorIdx + 1, 10)
        val refIdx = max(0, indicatorIdx + 1 - refSpan)
        val ema200Prev10 = if (candles.size >= 2 && candles[refIdx].ema200.isFinite()) {
            candles[refIdx].ema200
        } else {
            ema200
        }

        val rvolVal = finiteOr(indicatorBar.rvol, 1.0)
        val ictCandles = if (useClosedBar) candles.dropLast(1) else candles
        val ictSnap = AuditedIctAnalyzer.analyze(
            candles = ictCandles,
            currentPrice = effPrice,
            atrVal = atrVal,
            rvolVal = rvolVal,
            nowEpochMs = nowEpochMs
        )

        val stDir = if (indicatorBar.supertrendDir == -1) -1 else 1
        val currStDir = if (curr.supertrendDir == -1) -1 else 1

        val currRange = if (curr.high.isFinite() && curr.low.isFinite() && curr.high >= curr.low) {
            curr.high - curr.low
        } else {
            0.0
        }
        val flashWickRatio = if (atrVal > 0.0 && currRange.isFinite()) currRange / atrVal else 0.0
        val hasFlashWick = candles.size >= 2 && flashWickRatio.isFinite() && flashWickRatio > FLASH_WICK_ATR_THRESHOLD
        val hasMidBarRepaintFlip = useClosedBar &&
            curr.supertrendLine.isFinite() &&
            indicatorBar.supertrendLine.isFinite() &&
            currStDir != stDir

        return IndicatorSnapshot(
            currentPrice = effPrice,
            ema21 = ema21,
            ema50 = ema50,
            ema200 = ema200,
            ema200Rising = ema200 > ema200Prev10,
            ema200Falling = ema200 < ema200Prev10,
            rsiCurr = finiteOr(indicatorBar.rsi, 50.0),
            rsiPrev = finiteOr(prevBar.rsi, 50.0),
            stochK = finiteOr(indicatorBar.stochK, 50.0),
            stochD = finiteOr(indicatorBar.stochD, 50.0),
            macdLine = finiteOr(indicatorBar.macdLine, 0.0),
            macdSig = finiteOr(indicatorBar.macdSignal, 0.0),
            macdHist = finiteOr(indicatorBar.macdHist, 0.0),
            macdHistPrev = finiteOr(prevBar.macdHist, 0.0),
            atrVal = atrVal,
            adxVal = finiteOr(indicatorBar.adx, 15.0),
            plusDi = finiteOr(indicatorBar.plusDi, 0.0),
            minusDi = finiteOr(indicatorBar.minusDi, 0.0),
            stDir = stDir,
            stLine = finiteOr(indicatorBar.supertrendLine, effPrice),
            vwapVal = finiteOr(indicatorBar.vwap, effPrice),
            rvolVal = rvolVal,
            bbWidth = finiteOr(indicatorBar.bbWidth, 4.0),
            bbPctB = finiteOr(indicatorBar.bbPctB, 0.5),
            swingHigh = swingHigh,
            swingLow = swingLow,
            macroHigh = macroHigh,
            macroLow = macroLow,
            fibRange = fibRange,
            ict = ictSnap,
            liveFlashWickRatio = if (flashWickRatio.isFinite()) flashWickRatio else 0.0,
            hasFlashWick = hasFlashWick,
            hasMidBarRepaintFlip = hasMidBarRepaintFlip
        )
    }

    fun evaluate(
        snap: IndicatorSnapshot,
        symbol: String,
        marketMode: MarketMode,
        leverage: Int
    ): ScoredSignal {
        val bd = computeDirectionalPoints(snap)
        val bullPts = bd.bullPts
        val bearPts = bd.bearPts

        val recommendedSide: TradeSide
        var rawScore: Double
        if (marketMode == MarketMode.SPOT) {
            recommendedSide = TradeSide.LONG
            rawScore = bullPts
        } else if (bullPts >= bearPts) {
            recommendedSide = TradeSide.LONG
            rawScore = bullPts
        } else {
            recommendedSide = TradeSide.SHORT
            rawScore = bearPts
        }

        // Tug-of-War / Signal Conflict Guard
        val directionalEdge = abs(bullPts - bearPts)
        val isTugOfWar = directionalEdge < TUG_OF_WAR_AMBIGUOUS_GAP
        if (directionalEdge < TUG_OF_WAR_STRONG_GAP) {
            rawScore -= TUG_OF_WAR_STRONG_PENALTY
        } else if (isTugOfWar) {
            rawScore -= TUG_OF_WAR_MILD_PENALTY
        }

        val safePrice = if (snap.currentPrice.isFinite() && snap.currentPrice > 0.0) snap.currentPrice else 0.0
        val safeAtr = if (snap.atrVal.isFinite() && snap.atrVal > 0.0) snap.atrVal else 0.0
        val distEma21Atr = if (safeAtr > 0.0 && snap.ema21.isFinite() && safePrice > 0.0) {
            abs(safePrice - snap.ema21) / safeAtr
        } else {
            0.0
        }

        val atrPct = if (safePrice > 0.0 && safeAtr > 0.0) safeAtr / safePrice else 0.0
        val isExtremeVolatility = atrPct.isFinite() && atrPct > EXTREME_VOLATILITY_ATR_PCT

        val hasFlashWick = snap.hasFlashWick
        val hasMidBarRepaintFlip = snap.hasMidBarRepaintFlip

        val isDeadChop = snap.adxVal.isFinite() &&
            snap.bbWidth.isFinite() &&
            snap.rvolVal.isFinite() &&
            snap.adxVal < DEAD_CHOP_MAX_ADX &&
            snap.bbWidth < DEAD_CHOP_MAX_BB_WIDTH &&
            snap.rvolVal < DEAD_CHOP_MAX_RVOL

        val (baseRegime, regimeAdj) = classifyMarketRegime(snap)
        val marketRegime = if (isExtremeVolatility) {
            "BIẾN ĐỘNG BƠM XẢ CỰC ĐOAN (ATR ${String.format(Locale.US, "%.1f", atrPct * 100.0)}%)"
        } else {
            baseRegime
        }
        rawScore += regimeAdj

        if (hasFlashWick) {
            rawScore -= FLASH_WICK_SCORE_PENALTY
        }
        if (hasMidBarRepaintFlip) {
            rawScore -= MID_BAR_REPAINT_PENALTY
        }
        if (isExtremeVolatility) {
            rawScore -= EXTREME_VOLATILITY_SCORE_PENALTY
        }

        var isOverextended = false
        var isSpotDowntrend = false
        if (recommendedSide == TradeSide.LONG) {
            if (snap.rsiCurr > 73.0 || snap.bbPctB > 1.05 || distEma21Atr > 2.4) {
                isOverextended = true
                rawScore -= 9.0
            }
            if (marketMode == MarketMode.SPOT &&
                (bearPts > bullPts + 8.0 || (snap.currentPrice < snap.ema50 && snap.ema50 < snap.ema200))
            ) {
                isSpotDowntrend = true
                rawScore = min(rawScore, max(18.0, bullPts - 10.0))
            }
        } else {
            if (snap.rsiCurr < 27.0 || snap.bbPctB < -0.05 || distEma21Atr > 2.4) {
                isOverextended = true
                rawScore -= 9.0
            }
        }

        val safeRawScore = if (rawScore.isFinite()) rawScore else 15.0
        val score = round(safeRawScore.coerceIn(15.0, 98.0)).toInt()
        var winProbability = round((42.0 + score * 0.48).coerceIn(45.0, 89.0)).toInt()
        if (isTugOfWar) {
            winProbability = min(winProbability, TUG_OF_WAR_WIN_CAP)
        }
        if (hasFlashWick) {
            winProbability = min(winProbability, FLASH_WICK_WIN_CAP)
        }
        if (isExtremeVolatility) {
            winProbability = min(winProbability, EXTREME_VOLATILITY_WIN_CAP)
        }
        val signalGrade = scoreToGrade(score)
        val trendStatus = classifyTrendStatus(snap, bullPts, bearPts)

        val pillars = if (recommendedSide == TradeSide.LONG) {
            PillarScores(
                trendPts = bd.p1Bull,
                adxDiPts = bd.p2Bull,
                momentumPts = bd.p3Bull,
                volumeVwapPts = bd.p4Bull,
                ictPts = bd.p5Bull,
                bullTotal = bullPts,
                bearTotal = bearPts
            )
        } else {
            PillarScores(
                trendPts = bd.p1Bear,
                adxDiPts = bd.p2Bear,
                momentumPts = bd.p3Bear,
                volumeVwapPts = bd.p4Bear,
                ictPts = bd.p5Bear,
                bullTotal = bullPts,
                bearTotal = bearPts
            )
        }

        val reasons = buildReasons(
            s = snap,
            symbol = symbol,
            side = recommendedSide,
            marketMode = marketMode,
            leverage = leverage,
            isExtremeVolatility = isExtremeVolatility,
            atrPct = atrPct,
            isDeadChop = isDeadChop,
            isTugOfWar = isTugOfWar,
            directionalEdge = directionalEdge
        )

        return ScoredSignal(
            recommendedSide = recommendedSide,
            confluenceScore = score,
            winProbability = winProbability,
            signalGrade = signalGrade,
            trendStatus = trendStatus,
            marketRegime = marketRegime,
            isOverextended = isOverextended,
            isSpotDowntrend = isSpotDowntrend,
            distEma21Atr = distEma21Atr,
            pillars = pillars,
            reasons = reasons
        )
    }

    private fun computeDirectionalPoints(s: IndicatorSnapshot): DirectionalBreakdown {
        var bullPts = 0.0
        var bearPts = 0.0
        val priceEps = max(1e-18, abs(s.currentPrice) * 1e-12)
        val macdEps = max(1e-20, abs(s.currentPrice) * 1e-13)

        // ------------------------------------------------------------------
        // Pillar 1 — Structural Trend Alignment (max 26.0 pts: EMA 17 + ST 9)
        // ------------------------------------------------------------------
        var p1Bull = 0.0
        var p1Bear = 0.0

        if (s.currentPrice > s.ema200 + priceEps) {
            p1Bull += 7.0
        } else if (s.currentPrice < s.ema200 - priceEps) {
            p1Bear += 7.0
        }

        if (s.ema50 > s.ema200 + priceEps) {
            p1Bull += 4.0 + (if (s.ema200Rising) 2.0 else 0.0)
        } else if (s.ema50 < s.ema200 - priceEps) {
            p1Bear += 4.0 + (if (s.ema200Falling) 2.0 else 0.0)
        }

        if (s.currentPrice > s.ema21 + priceEps && s.ema21 >= s.ema50 - priceEps) {
            p1Bull += 4.0
        } else if (s.currentPrice < s.ema21 - priceEps && s.ema21 <= s.ema50 + priceEps) {
            p1Bear += 4.0
        } else if (s.currentPrice > s.ema21 + priceEps) {
            p1Bull += 2.0
        } else if (s.currentPrice < s.ema21 - priceEps) {
            p1Bear += 2.0
        }

        if (abs(s.stLine - s.currentPrice) > priceEps) {
            if (s.stDir == 1) {
                p1Bull += 9.0
            } else {
                p1Bear += 9.0
            }
        }
        bullPts += p1Bull
        bearPts += p1Bear

        // ------------------------------------------------------------------
        // Pillar 2 — Trend Strength & Directional Pressure (max 14.0 pts)
        // ------------------------------------------------------------------
        var p2Bull = 0.0
        var p2Bear = 0.0
        val adxBonus = when {
            s.adxVal >= 27.0 -> 6.0
            s.adxVal >= 21.0 -> 3.5
            else -> 0.0
        }
        if (s.plusDi > s.minusDi + 1e-9) {
            p2Bull = 8.0 + adxBonus
        } else if (s.minusDi > s.plusDi + 1e-9) {
            p2Bear = 8.0 + adxBonus
        }
        bullPts += p2Bull
        bearPts += p2Bear

        // ------------------------------------------------------------------
        // Pillar 3 — Momentum & Mean-Reversion Timing (max 20.0 pts)
        // ------------------------------------------------------------------
        var p3Bull = 0.0
        var p3Bear = 0.0

        // 3a. MACD (max 10.0 pts)
        if (s.macdLine > s.macdSig + macdEps) {
            p3Bull += 6.0
        } else if (s.macdLine < s.macdSig - macdEps) {
            p3Bear += 6.0
        }
        if (s.macdHist > s.macdHistPrev + macdEps) {
            p3Bull += 4.0
        } else if (s.macdHist < s.macdHistPrev - macdEps) {
            p3Bear += 4.0
        }

        // 3b. RSI(14) & StochRSI (max 10.0 pts per side, 100% symmetric)
        var bullRsi = 0.0
        var bearRsi = 0.0

        if (s.rsiCurr <= 34.0 && s.rsiCurr > s.rsiPrev && s.stochK > s.stochD) {
            bullRsi += 7.0
        } else if ((s.rsiCurr > 50.0 && s.rsiCurr <= 68.0 && s.rsiCurr >= s.rsiPrev) ||
            (s.rsiCurr == 50.0 && s.rsiCurr > s.rsiPrev)
        ) {
            bullRsi += 6.5
        } else if (s.rsiCurr > 68.0 && s.rsiCurr <= 74.0 && s.rsiCurr >= s.rsiPrev) {
            bullRsi += 4.0
        }

        if (s.rsiCurr >= 66.0 && s.rsiCurr < s.rsiPrev && s.stochK < s.stochD) {
            bearRsi += 7.0
        } else if ((s.rsiCurr >= 32.0 && s.rsiCurr < 50.0 && s.rsiCurr <= s.rsiPrev) ||
            (s.rsiCurr == 50.0 && s.rsiCurr < s.rsiPrev)
        ) {
            bearRsi += 6.5
        } else if (s.rsiCurr >= 26.0 && s.rsiCurr < 32.0 && s.rsiCurr <= s.rsiPrev) {
            bearRsi += 4.0
        }

        if (s.stochK > s.stochD && s.stochK < 82.0) {
            bullRsi += 3.0
        } else if (s.stochK < s.stochD && s.stochK > 18.0) {
            bearRsi += 3.0
        }

        p3Bull += min(10.0, bullRsi)
        p3Bear += min(10.0, bearRsi)
        bullPts += p3Bull
        bearPts += p3Bear

        // ------------------------------------------------------------------
        // Pillar 4 — Institutional Volume & VWAP Value (max 14.0 pts)
        // ------------------------------------------------------------------
        var p4Bull = 0.0
        var p4Bear = 0.0
        val rvolAdj = when {
            s.rvolVal >= 1.35 -> 7.0
            s.rvolVal >= 1.0 -> 4.5
            s.rvolVal >= 0.75 -> 1.5
            s.rvolVal < 0.60 -> -2.5
            else -> 0.0
        }

        if (s.currentPrice > s.vwapVal + priceEps) {
            p4Bull = 7.0 + rvolAdj
            bullPts = max(0.0, bullPts + p4Bull)
        } else if (s.currentPrice < s.vwapVal - priceEps) {
            p4Bear = 7.0 + rvolAdj
            bearPts = max(0.0, bearPts + p4Bear)
        } else if (rvolAdj < 0.0) {
            p4Bull = rvolAdj
            p4Bear = rvolAdj
            bullPts = max(0.0, bullPts + rvolAdj)
            bearPts = max(0.0, bearPts + rvolAdj)
        }

        // ------------------------------------------------------------------
        // Pillar 5 — Audited ICT Smart Money Layer 8 (max 26.0 pts + Veto)
        // ------------------------------------------------------------------
        val ict: IctAnalysis = s.ict
        var p5Bull = 0.0
        var p5Bear = 0.0

        val dealingPct = finiteOr(ict.dealingRangePct, 50.0)

        // 5a. Dealing Range Discount/Premium & OTE (max 8.0 pts + Wrong-Zone FOMO Penalty -6.0)
        if (ict.inBullOte) {
            bullPts += 8.0
            p5Bull += 8.0
        } else if (ict.priceZone == "DISCOUNT" || dealingPct <= 45.0) {
            bullPts += 5.0
            p5Bull += 5.0
        } else if (dealingPct >= 82.0 && s.rvolVal < 1.5) {
            bullPts = max(0.0, bullPts - 6.0)
            p5Bull -= 6.0
        }

        if (ict.inBearOte) {
            bearPts += 8.0
            p5Bear += 8.0
        } else if (ict.priceZone == "PREMIUM" || dealingPct >= 55.0) {
            bearPts += 5.0
            p5Bear += 5.0
        } else if (dealingPct <= 18.0 && s.rvolVal < 1.5) {
            bearPts = max(0.0, bearPts - 6.0)
            p5Bear -= 6.0
        }

        // 5b. Independent ATR-Proximity FVG & Order Block Check (max 7.0 pts)
        val atr = max(1e-12, s.atrVal)
        val p = s.currentPrice

        val fvgActBull = ict.hasBullFvg &&
            ict.bullFvgHigh > 0.0 &&
            p >= (ict.bullFvgLow - 0.35 * atr) &&
            p <= (ict.bullFvgHigh + 2.5 * atr)
        val fvgTestBull = fvgActBull && p <= (ict.bullFvgHigh + 0.8 * atr)

        val obActBull = ict.hasBullOb &&
            ict.bullObHigh > 0.0 &&
            p >= (ict.bullObLow - 0.35 * atr) &&
            p <= (ict.bullObHigh + 2.5 * atr)
        val obTestBull = obActBull && p <= (ict.bullObHigh + 0.8 * atr)

        var bullPdPts = 0.0
        if (fvgTestBull || obTestBull) {
            bullPdPts += 4.0
        } else if (fvgActBull || obActBull) {
            bullPdPts += 2.5
        }
        if (fvgActBull && obActBull) {
            bullPdPts += 3.0
        }
        val cappedBullPd = min(7.0, bullPdPts)
        bullPts += cappedBullPd
        p5Bull += cappedBullPd

        val fvgActBear = ict.hasBearFvg &&
            ict.bearFvgHigh > 0.0 &&
            p >= (ict.bearFvgLow - 2.5 * atr) &&
            p <= (ict.bearFvgHigh + 0.35 * atr)
        val fvgTestBear = fvgActBear && p >= (ict.bearFvgLow - 0.8 * atr)

        val obActBear = ict.hasBearOb &&
            ict.bearObHigh > 0.0 &&
            p >= (ict.bearObLow - 2.5 * atr) &&
            p <= (ict.bearObHigh + 0.35 * atr)
        val obTestBear = obActBear && p >= (ict.bearObLow - 0.8 * atr)

        var bearPdPts = 0.0
        if (fvgTestBear || obTestBear) {
            bearPdPts += 4.0
        } else if (fvgActBear || obActBear) {
            bearPdPts += 2.5
        }
        if (fvgActBear && obActBear) {
            bearPdPts += 3.0
        }
        val cappedBearPd = min(7.0, bearPdPts)
        bearPts += cappedBearPd
        p5Bear += cappedBearPd

        // 5c. Liquidity Sweep + MSS / Displacement (max 8.0 pts, Trap Veto -7.0 pts)
        if (ict.liquidityEvent == "SSL_SWEEP" && (ict.mssBullish || ict.hasBullFvg)) {
            bullPts += 8.0
            p5Bull += 8.0
            bearPts = max(0.0, bearPts - 7.0)
            p5Bear -= 7.0
        } else if (ict.liquidityEvent == "SSL_SWEEP" || ict.mssBullish) {
            bullPts += 3.5
            p5Bull += 3.5
        }

        if (ict.liquidityEvent == "BSL_SWEEP" && (ict.mssBearish || ict.hasBearFvg)) {
            bearPts += 8.0
            p5Bear += 8.0
            bullPts = max(0.0, bullPts - 7.0)
            p5Bull -= 7.0
        } else if (ict.liquidityEvent == "BSL_SWEEP" || ict.mssBearish) {
            bearPts += 3.5
            p5Bear += 3.5
        }

        // 5d. Killzone / Macro / NY Lunch Timing (max +3.0 / -3.0 pts)
        val timeBonus = when {
            ict.isMacroWindow -> 3.0
            ict.isKillzoneActive -> 2.0
            else -> 0.0
        }
        if (timeBonus > 0.0) {
            if (bullPts > bearPts) {
                bullPts += timeBonus
                p5Bull += timeBonus
            } else if (bearPts > bullPts) {
                bearPts += timeBonus
                p5Bear += timeBonus
            }
        }
        if (ict.isNyLunch) {
            bullPts = max(0.0, bullPts - 3.0)
            bearPts = max(0.0, bearPts - 3.0)
            p5Bull -= 3.0
            p5Bear -= 3.0
        }

        return DirectionalBreakdown(
            bullPts = bullPts,
            bearPts = bearPts,
            p1Bull = p1Bull,
            p1Bear = p1Bear,
            p2Bull = p2Bull,
            p2Bear = p2Bear,
            p3Bull = p3Bull,
            p3Bear = p3Bear,
            p4Bull = p4Bull,
            p4Bear = p4Bear,
            p5Bull = p5Bull,
            p5Bear = p5Bear
        )
    }

    private fun classifyMarketRegime(s: IndicatorSnapshot): Pair<String, Double> {
        val adxStr = String.format(Locale.US, "%.1f", finiteOr(s.adxVal, 15.0))
        val bbStr = String.format(Locale.US, "%.1f", finiteOr(s.bbWidth, 4.0))
        return when {
            s.adxVal >= 27.0 -> "SÓNG DÀI HẠN RẤT MẠNH (ADX $adxStr)" to 0.0
            s.adxVal >= 21.0 -> "XU HƯỚNG DÀI HẠN RÕ RÀNG (ADX $adxStr)" to 0.0
            s.adxVal < DEAD_CHOP_MAX_ADX && s.bbWidth < DEAD_CHOP_MAX_BB_WIDTH && s.rvolVal < DEAD_CHOP_MAX_RVOL ->
                "SIDEWAYS CHẾT / THIẾU DÒNG TIỀN (ADX $adxStr | BB $bbStr%)" to DEAD_CHOP_SCORE_PENALTY
            s.bbWidth < 2.5 -> "TÍCH LŨY NÉN CHẶT CHỜ BÙNG NỔ SÓNG LỚN (BB $bbStr%)" to 0.0
            s.adxVal < 18.0 -> "SIDEWAYS / NHIỄU BIÊN ĐỘ RỘNG (ADX $adxStr)" to -5.0
            else -> "CHUYỂN GIAO XU HƯỚNG (ADX $adxStr)" to 0.0
        }
    }

    private fun scoreToGrade(score: Int): String = when {
        score >= 78 -> "A+"
        score >= 66 -> "A"
        score >= 55 -> "B"
        else -> "C"
    }

    private fun classifyTrendStatus(s: IndicatorSnapshot, bullPts: Double, bearPts: Double): String {
        if (abs(bullPts - bearPts) < TUG_OF_WAR_AMBIGUOUS_GAP) {
            return "GIẰNG CO / CHUYỂN GIAO XU HƯỚNG (SIDEWAYS)"
        }
        if (bullPts >= 62.0 && s.currentPrice > s.ema50 && s.ema50 >= s.ema200) {
            return "UPTREND DÀI HẠN MẠNH (MACRO BULL)"
        }
        if (bullPts > bearPts && s.currentPrice > s.ema200) {
            return "XU HƯỚNG TĂNG DÀI HẠN (BULLISH)"
        }
        if (bearPts >= 62.0 && s.currentPrice < s.ema50 && s.ema50 <= s.ema200) {
            return "DOWNTREND DÀI HẠN MẠNH (MACRO BEAR)"
        }
        if (bearPts > bullPts && s.currentPrice < s.ema200) {
            return "XU HƯỚNG GIẢM DÀI HẠN (BEARISH)"
        }
        return "CHUYỂN GIAO / TÍCH LŨY DÀI HẠN (SIDEWAYS)"
    }

    private fun fmtPrice(symbol: String, value: Double): String {
        if (!value.isFinite()) return "--"
        val rounded = PriceFormatter.roundPrice(symbol, value)
        val display = if (rounded > 0.0) rounded else value
        return PriceFormatter.formatSmartPrice(display)
    }

    private fun buildReasons(
        s: IndicatorSnapshot,
        symbol: String,
        side: TradeSide,
        marketMode: MarketMode,
        leverage: Int,
        isExtremeVolatility: Boolean = false,
        atrPct: Double = 0.0,
        isDeadChop: Boolean = false,
        isTugOfWar: Boolean = false,
        directionalEdge: Double = 100.0
    ): List<String> {
        val reasons = ArrayList<String>()
        val modeTag = if (marketMode == MarketMode.SPOT) {
            "GIAO NGAY (SPOT - MUA NẮM GIỮ 1X)"
        } else {
            "TƯƠNG LAI (FUTURES - ĐÒN BẨY ${max(1, leverage)}X)"
        }
        val adxStr = String.format(Locale.US, "%.1f", s.adxVal)
        val pDiStr = String.format(Locale.US, "%.1f", s.plusDi)
        val mDiStr = String.format(Locale.US, "%.1f", s.minusDi)
        val rsiStr = String.format(Locale.US, "%.1f", s.rsiCurr)
        val kStr = String.format(Locale.US, "%.0f", s.stochK)
        val dStr = String.format(Locale.US, "%.0f", s.stochD)

        if (side == TradeSide.LONG) {
            when {
                s.currentPrice > s.ema21 && s.ema21 >= s.ema50 && s.ema50 > s.ema200 -> {
                    reasons.add(
                        "[$modeTag] Cấu trúc Dài Hạn Tăng Chuẩn: Giá > EMA21 (${fmtPrice(symbol, s.ema21)}) > " +
                            "EMA50 (${fmtPrice(symbol, s.ema50)}) > EMA200 (${fmtPrice(symbol, s.ema200)})."
                    )
                }
                s.currentPrice > s.ema200 -> {
                    reasons.add(
                        "[$modeTag] Xu hướng vĩ mô giữ vững trên trục EMA200 (${fmtPrice(symbol, s.ema200)}), " +
                            "hỗ trợ gom hàng tại EMA50 (${fmtPrice(symbol, s.ema50)})."
                    )
                }
                else -> {
                    reasons.add(
                        "[$modeTag] Giá đang nằm dưới trục dài hạn EMA200 (${fmtPrice(symbol, s.ema200)}); " +
                            "kháng cự trung hạn tại EMA50 (${fmtPrice(symbol, s.ema50)})."
                    )
                }
            }

            val stText = if (s.stDir == 1) "XANH (Thuận sóng Tăng)" else "ĐỎ (Chưa xác nhận đảo chiều tăng)"
            reasons.add(
                "Chỉ báo Sóng Dài Hạn: Supertrend $stText (${fmtPrice(symbol, s.stLine)}) | " +
                    "Độ mạnh ADX: $adxStr (+DI $pDiStr vs -DI $mDiStr)."
            )

            val macdDesc = when {
                s.macdHist > 0.0 && s.macdHist >= s.macdHistPrev -> "Xung lực mua mở rộng"
                s.macdHist > s.macdHistPrev -> "Đang tạo đáy phục hồi"
                else -> "Tích lũy"
            }
            reasons.add("Động lượng: MACD ($macdDesc) | RSI(14): $rsiStr | StochRSI: K=$kStr/D=$dStr.")

            val vwapRel = if (s.currentPrice >= s.vwapVal) {
                "trên VWAP (Dòng tiền lớn gom mua)"
            } else {
                "dưới VWAP (Chờ vượt VWAP hoặc canh nhịp rũ)"
            }
            reasons.add(
                "Cấu trúc Đỉnh/Đáy 55 phiên: Đáy vĩ mô ${fmtPrice(symbol, s.macroLow)} - " +
                    "Đỉnh ${fmtPrice(symbol, s.macroHigh)} | Giá $vwapRel (${fmtPrice(symbol, s.vwapVal)})."
            )
        } else {
            when {
                s.currentPrice < s.ema21 && s.ema21 <= s.ema50 && s.ema50 < s.ema200 -> {
                    reasons.add(
                        "[$modeTag] Cấu trúc Dài Hạn Giảm Mạnh (Death Cross): Giá < EMA21 (${fmtPrice(symbol, s.ema21)}) < " +
                            "EMA50 (${fmtPrice(symbol, s.ema50)}) < EMA200 (${fmtPrice(symbol, s.ema200)})."
                    )
                }
                s.currentPrice < s.ema200 -> {
                    reasons.add(
                        "[$modeTag] Xu hướng vĩ mô nằm dưới trục EMA200 (${fmtPrice(symbol, s.ema200)}), " +
                            "kháng cự động đè giá tại EMA50 (${fmtPrice(symbol, s.ema50)})."
                    )
                }
                else -> {
                    reasons.add(
                        "[$modeTag] Suy yếu cấu trúc từ đỉnh ${fmtPrice(symbol, s.swingHigh)}, " +
                            "hướng về kiểm định lại EMA50 (${fmtPrice(symbol, s.ema50)})."
                    )
                }
            }

            val stText = if (s.stDir == -1) "ĐỎ (Thuận sóng Giảm)" else "XANH (Chưa gãy hẳn hỗ trợ)"
            reasons.add(
                "Chỉ báo Sóng Dài Hạn: Supertrend $stText (${fmtPrice(symbol, s.stLine)}) | " +
                    "Độ mạnh ADX: $adxStr (-DI $mDiStr vs +DI $pDiStr)."
            )

            val macdDesc = when {
                s.macdHist < 0.0 && s.macdHist <= s.macdHistPrev -> "Áp lực Bán mở rộng"
                s.macdHist < s.macdHistPrev -> "Đà tăng suy kiệt"
                else -> "Giằng co"
            }
            reasons.add("Động lượng: MACD ($macdDesc) | RSI(14): $rsiStr | StochRSI: K=$kStr/D=$dStr.")

            val vwapRel = if (s.currentPrice <= s.vwapVal) {
                "dưới VWAP (Phe Bán kiểm soát xu hướng)"
            } else {
                "trên VWAP (Canh nhịp hồi kỹ thuật để Short)"
            }
            reasons.add(
                "Cấu trúc Đỉnh/Đáy 55 phiên: Đỉnh kháng cự ${fmtPrice(symbol, s.macroHigh)} - " +
                    "Đáy ${fmtPrice(symbol, s.macroLow)} | Giá $vwapRel (${fmtPrice(symbol, s.vwapVal)})."
            )
        }

        // Layer 8 ICT Smart Money Narrative Reason
        val ict = s.ict
        val drPctStr = String.format(Locale.US, "%.0f", ict.dealingRangePct)
        val eqStr = fmtPrice(symbol, if (ict.equilibrium50 > 0.0) ict.equilibrium50 else s.currentPrice)
        val dolPrice = if (side == TradeSide.LONG) {
            if (ict.eqhPrice > 0.0) ict.eqhPrice else if (ict.dolPrice > 0.0) ict.dolPrice else s.swingHigh
        } else {
            if (ict.eqlPrice > 0.0) ict.eqlPrice else if (ict.dolPrice > 0.0) ict.dolPrice else s.swingLow
        }
        val dolDesc = if (side == TradeSide.LONG) "BSL (Đỉnh Thanh Khoản)" else "SSL (Đáy Thanh Khoản)"

        val fvgTxt: String
        val obTxt: String
        val ote705: Double
        val inOte: Boolean
        if (side == TradeSide.LONG) {
            fvgTxt = if (ict.hasBullFvg) {
                "có Bullish FVG tại [${fmtPrice(symbol, ict.bullFvgLow)} ~ ${fmtPrice(symbol, ict.bullFvgHigh)}]"
            } else {
                "vùng OTE mua [${fmtPrice(symbol, ict.bullOte79)} ~ ${fmtPrice(symbol, ict.bullOte62)}]"
            }
            obTxt = if (ict.hasBullOb && ict.bullObHigh > 0.0) {
                " & Order Block đỡ tại ${fmtPrice(symbol, ict.bullObHigh)} (MT 50%: ${fmtPrice(symbol, ict.bullObMt)})"
            } else {
                ""
            }
            ote705 = ict.bullOte705
            inOte = ict.inBullOte
        } else {
            fvgTxt = if (ict.hasBearFvg) {
                "có Bearish FVG tại [${fmtPrice(symbol, ict.bearFvgLow)} ~ ${fmtPrice(symbol, ict.bearFvgHigh)}]"
            } else {
                "vùng OTE bán [${fmtPrice(symbol, ict.bearOte62)} ~ ${fmtPrice(symbol, ict.bearOte79)}]"
            }
            obTxt = if (ict.hasBearOb && ict.bearObLow > 0.0) {
                " & Order Block đè tại ${fmtPrice(symbol, ict.bearObLow)} (MT 50%: ${fmtPrice(symbol, ict.bearObMt)})"
            } else {
                ""
            }
            ote705 = ict.bearOte705
            inOte = ict.inBearOte
        }

        reasons.add(
            "🏦 Cấu trúc ICT (Lớp 8): Giá đang ở vùng ${ict.priceZoneLabel} ($drPctStr% Dealing Range, EQ $eqStr), " +
                "$fvgTxt$obTxt -> Mục tiêu hút thanh khoản (DOL): $dolDesc @ ${fmtPrice(symbol, dolPrice)}."
        )

        val is2022 = (ict.liquidityEvent == "SSL_SWEEP" && (ict.mssBullish || ict.hasBullFvg)) ||
            (ict.liquidityEvent == "BSL_SWEEP" && (ict.mssBearish || ict.hasBearFvg))
        if (is2022 || ict.liquidityEvent != "NONE" || inOte) {
            reasons.add(
                "🎯 Dòng tiền Tổ chức ICT: ${ict.liquidityEventLabel} | ${ict.mssLabel} | " +
                    "OTE 0.705: ${fmtPrice(symbol, ote705)} | Phiên: ${ict.killzoneLabel}."
            )
        }

        if (s.hasFlashWick) {
            val wickRatio = finiteOr(s.liveFlashWickRatio, FLASH_WICK_ATR_THRESHOLD)
            reasons.add(
                "⚠️ Cảnh báo nến biến động đột biến (> 3.5x ATR) — giảm điểm tránh quét râu " +
                    "(biên độ ${String.format(Locale.US, "%.1fx", wickRatio)} ATR)."
            )
        }
        if (s.hasMidBarRepaintFlip) {
            reasons.add(
                "⚠️ Nến hiện tại chưa đóng cửa đang đảo pha tạm thời so với nến đã đóng — giảm nhẹ điểm chống repaint."
            )
        }
        if (isExtremeVolatility) {
            reasons.add(
                "🚨 Cảnh báo biến động bơm xả cực đoan (ATR ${String.format(Locale.US, "%.1f", atrPct * 100.0)}% > 7%/nến) — " +
                    "giảm mạnh điểm & xác suất thắng để tránh coin rác."
            )
        }
        if (isDeadChop) {
            reasons.add(
                "⚠️ Vùng Sideways nén chết thiếu dòng tiền (ADX $adxStr < 16, BB ${String.format(Locale.US, "%.1f", finiteOr(s.bbWidth, 0.0))}% < 2.2%, " +
                    "RVOL ${String.format(Locale.US, "%.2fx", finiteOr(s.rvolVal, 1.0))} < 1.3x) — hạn chế vào lệnh tránh quét hai đầu."
            )
        }
        if (isTugOfWar) {
            reasons.add(
                "⚖️ Phe Mua/Bán giằng co chưa rõ lợi thế (chênh lệch ${String.format(Locale.US, "%.1f", directionalEdge)} điểm < 10.0) — " +
                    "giới hạn xác suất thắng ≤ $TUG_OF_WAR_WIN_CAP%."
            )
        }

        return reasons
    }
}
