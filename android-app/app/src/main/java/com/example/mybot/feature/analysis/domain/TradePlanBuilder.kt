package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.ScoredSignal
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * Builds institutional-grade, strictly monotonic non-overlapping Trade Plans with 100% parity
 * to the audited v3.4 Python Engine:
 * - Structural Stop-Loss (ICT SSL/BSL Sweep Wick / OB Invalidation / FVG Creating Candle + Swing + Supertrend + ATR)
 * - Strictly monotonic levels:
 *     LONG:  0 < stopLoss < deepPullback <= pullback < marketEntry < tp1 < tp2 < tp3
 *     SHORT: 0 < tp3 < tp2 < tp1 < marketEntry < pullback <= deepPullback < stopLoss
 * - 3-Tier Take-Profit Ladder (40% / 40% / 20%) aligned with ICT Draw on Liquidity (DOL)
 * - Multi-platform Risk Sizing (Crypto Coin & MT5 Lot / Contract Size / Dynamic USD/JPY & Crosses)
 */
object TradePlanBuilder {

    private const val ATR_SL_MULTIPLIER = 1.8
    private const val RR_TP1 = 1.6
    private const val RR_TP2_STRONG = 2.6
    private const val RR_TP2_NORMAL = 2.3
    private const val RR_TP3_STRONG = 4.2
    private const val RR_TP3_NORMAL = 3.6
    private const val MIN_SL_ATR_FLOOR = 0.35
    private const val MIN_SL_NOISE_FLOOR_CRYPTO_PCT = 0.0025
    private const val MIN_SL_NOISE_FLOOR_FX_GOLD_PCT = 0.0008
    private const val HARD_MAX_SL_ATR_CAP = 4.5

    data class TimeframePlanProfile(
        val timeframe: String,
        val atrSlMult: Double,
        val minSlAtr: Double,
        val maxSlAtr: Double,
        val rrTp1: Double,
        val rrTp2Strong: Double,
        val rrTp2Normal: Double,
        val rrTp3Strong: Double,
        val rrTp3Normal: Double,
        val styleLabel: String,
        val minAtrFloorPct: Double,
        val minStepFloorPct: Double
    )

    fun resolveTimeframeProfile(timeframe: String): TimeframePlanProfile {
        val tf = timeframe.trim().lowercase(Locale.US)
        return when (tf) {
            "1m" -> TimeframePlanProfile(
                timeframe = "1m",
                atrSlMult = 1.35,
                minSlAtr = 1.05,
                maxSlAtr = 2.40,
                rrTp1 = 1.30,
                rrTp2Strong = 2.00,
                rrTp2Normal = 1.80,
                rrTp3Strong = 3.00,
                rrTp3Normal = 2.60,
                styleLabel = "Scalp 1M",
                minAtrFloorPct = 0.0004,
                minStepFloorPct = 0.0003
            )
            "3m", "5m" -> TimeframePlanProfile(
                timeframe = tf,
                atrSlMult = 1.50,
                minSlAtr = 1.15,
                maxSlAtr = 2.65,
                rrTp1 = 1.40,
                rrTp2Strong = 2.20,
                rrTp2Normal = 1.95,
                rrTp3Strong = 3.30,
                rrTp3Normal = 2.90,
                styleLabel = "Scalp ${tf.uppercase(Locale.US)}",
                minAtrFloorPct = 0.0006,
                minStepFloorPct = 0.0005
            )
            "15m", "30m" -> TimeframePlanProfile(
                timeframe = tf,
                atrSlMult = 1.65,
                minSlAtr = 1.25,
                maxSlAtr = 3.00,
                rrTp1 = 1.50,
                rrTp2Strong = 2.40,
                rrTp2Normal = 2.15,
                rrTp3Strong = 3.75,
                rrTp3Normal = 3.25,
                styleLabel = "Intraday ${tf.uppercase(Locale.US)}",
                minAtrFloorPct = 0.0010,
                minStepFloorPct = 0.0008
            )
            "1h" -> TimeframePlanProfile(
                timeframe = "1h",
                atrSlMult = 1.75,
                minSlAtr = 1.30,
                maxSlAtr = 3.20,
                rrTp1 = 1.55,
                rrTp2Strong = 2.50,
                rrTp2Normal = 2.25,
                rrTp3Strong = 4.00,
                rrTp3Normal = 3.45,
                styleLabel = "Intraday 1H",
                minAtrFloorPct = 0.0012,
                minStepFloorPct = 0.0010
            )
            "1d", "1w" -> TimeframePlanProfile(
                timeframe = tf,
                atrSlMult = 2.00,
                minSlAtr = 1.50,
                maxSlAtr = 3.80,
                rrTp1 = 1.70,
                rrTp2Strong = 2.85,
                rrTp2Normal = 2.50,
                rrTp3Strong = 4.60,
                rrTp3Normal = 4.00,
                styleLabel = "Macro ${tf.uppercase(Locale.US)}",
                minAtrFloorPct = 0.0015,
                minStepFloorPct = 0.0012
            )
            else -> TimeframePlanProfile(
                timeframe = if (tf.isBlank()) "4h" else tf,
                atrSlMult = ATR_SL_MULTIPLIER,
                minSlAtr = 1.35,
                maxSlAtr = 3.30,
                rrTp1 = RR_TP1,
                rrTp2Strong = RR_TP2_STRONG,
                rrTp2Normal = RR_TP2_NORMAL,
                rrTp3Strong = RR_TP3_STRONG,
                rrTp3Normal = RR_TP3_NORMAL,
                styleLabel = "Swing ${tf.ifBlank { "4h" }.uppercase(Locale.US)}",
                minAtrFloorPct = 0.0015,
                minStepFloorPct = 0.0012
            )
        }
    }

    private val USD_BASE_FX_SUFFIXES = listOf(
        "/JPY", "/CAD", "/CHF", "/CNH", "/SGD", "/HKD", "/MXN", "/ZAR", "/NOK", "/SEK"
    )

    private val CRYPTO_CFD_BASES = setOf(
        "BTC", "ETH", "SOL", "BNB", "XRP", "DOGE", "ADA", "LTC", "AVAX", "DOT"
    )

    private data class StopLossResult(
        val stopLoss: Double,
        val slPct: Double,
        val slReason: String
    )

    private data class EntryPlanResult(
        val entryType: String,
        val recommendedEntry: Double,
        val marketEntry: Double,
        val pullbackEntry: Double,
        val deepPullbackEntry: Double,
        val entryZoneText: String,
        val actionVerdict: String,
        val entryGuide: String
    )

    private data class TakeProfitResult(
        val tp1Price: Double,
        val tp2Price: Double,
        val tp3Price: Double,
        val tp1Pct: Double,
        val tp2Pct: Double,
        val tp3Pct: Double,
        val rrRatio: Double,
        val tpStrategyGuide: String
    )

    private data class SizingResult(
        val suggestedAmount: Double,
        val contractSize: Double,
        val valuePerPoint: Double,
        val marginPerUnit: Double,
        val marginRequired: Double,
        val maxLossUsd: Double,
        val expectedProfitTp1: Double,
        val expectedProfitTp2: Double,
        val expectedProfitTp3: Double
    )

    private fun finiteOr(value: Double, fallback: Double): Double =
        if (value.isFinite()) value else fallback

    private fun finitePositiveOr(value: Double, fallback: Double): Double =
        if (value.isFinite() && value > 0.0) value else fallback

    private fun finiteNonNeg(value: Double): Double =
        if (value.isFinite() && value >= 0.0) value else 0.0

    private fun roundDecimals(value: Double, decimals: Int): Double {
        if (!value.isFinite()) return 0.0
        val factor = 10.0.pow(decimals)
        val res = round(value * factor) / factor
        return if (res.isFinite()) res else 0.0
    }

    private fun roundMetric(value: Double): Double {
        if (!value.isFinite() || value == 0.0) return 0.0
        val absV = abs(value)
        return when {
            absV < 0.0001 -> roundDecimals(value, 12)
            absV < 0.001 -> roundDecimals(value, 10)
            absV < 1.0 -> roundDecimals(value, 6)
            else -> roundDecimals(value, 5)
        }
    }

    private fun formatPlanPrice(symbol: String, price: Double): Double {
        if (!price.isFinite() || price <= 0.0) return 0.0
        val rounded = PriceFormatter.roundPrice(symbol, price)
        if (rounded > 0.0 && abs(price) >= 1e-4) return rounded
        // Micro-cap precision guard (e.g., PEPE/USDT ~ 0.0000085): preserve >= 5 sig figs so levels never collide or hit 0
        val mag = floor(log10(abs(price))).toInt()
        val sigDecimals = (4 - mag).coerceIn(7, 12)
        val fine = roundDecimals(price, sigDecimals)
        return if (fine > 0.0) fine else price
    }

    private fun displayPrice(symbol: String, price: Double): String {
        if (!price.isFinite() || price <= 0.0) return "--"
        val a = abs(price)
        if (a < 1e-4) {
            val mag = floor(log10(a)).toInt()
            val sigDecimals = (4 - mag).coerceIn(7, 10)
            return String.format(Locale.US, "%.${sigDecimals}f", price)
        }
        val rounded = PriceFormatter.roundPrice(symbol, price)
        val upper = symbol.uppercase(Locale.US)
        return when {
            upper.endsWith("/JPY") -> String.format(Locale.US, "%.3f", rounded)
            upper.startsWith("EUR/") || upper.startsWith("GBP/") || upper.startsWith("AUD/") ||
                upper.startsWith("NZD/") || upper.startsWith("USD/CAD") || upper.startsWith("USD/CHF") ->
                String.format(Locale.US, "%.5f", rounded)
            upper == "XAG/USD" -> String.format(Locale.US, "%.3f", rounded)
            else -> PriceFormatter.formatSmartPrice(rounded)
        }
    }

    private fun inferMinTick(symbol: String, refPrice: Double): Double {
        val base = formatPlanPrice(symbol, refPrice)
        var probe = max(abs(base) * 1e-7, 1e-12)
        for (i in 0 until 32) {
            val cand = formatPlanPrice(symbol, base + probe)
            if (cand > base) return cand - base
            probe *= 2.0
        }
        return max(abs(base) * 1e-4, 1e-10)
    }

    private fun stepAbove(symbol: String, basePrice: Double, minDelta: Double): Double {
        var step = max(minDelta, max(abs(basePrice) * 1e-7, 1e-12))
        for (i in 0 until 32) {
            val cand = formatPlanPrice(symbol, basePrice + step)
            if (cand > basePrice) return cand
            step *= 2.0
        }
        return basePrice + max(step, 1e-10)
    }

    private fun stepBelow(symbol: String, basePrice: Double, minDelta: Double): Double {
        val floorVal = max(1e-12, basePrice * 1e-4)
        var step = max(minDelta, max(abs(basePrice) * 1e-7, 1e-12))
        for (i in 0 until 32) {
            val raw = max(floorVal, basePrice - step)
            val cand = formatPlanPrice(symbol, raw)
            if (cand > 0.0 && cand < basePrice) return cand
            if (raw <= floorVal) break
            step *= 2.0
        }
        // Fallback: bisect below basePrice while staying strictly positive
        val fallback = formatPlanPrice(symbol, basePrice * 0.995)
        if (fallback > 0.0 && fallback < basePrice) return fallback
        return max(1e-12, basePrice * 0.999)
    }

    fun buildPlan(
        symbol: String,
        timeframe: String,
        snap: IndicatorSnapshot,
        signal: ScoredSignal,
        balanceUsd: Double,
        leverage: Int,
        marketMode: MarketMode,
        limits: MarketLimits,
        quoteCurrency: String = "USDT",
        riskPerTrade: Double = 0.015,
        maxExposure: Double = 0.30
    ): TradeRecommendation {
        val safeCurrPrice = if (snap.currentPrice.isFinite() && snap.currentPrice > 0.0) snap.currentPrice else 1.0
        val marketEntry = formatPlanPrice(symbol, safeCurrPrice).let { if (it.isFinite() && it > 0.0) it else safeCurrPrice }
        val profile = resolveTimeframeProfile(timeframe)
        val safeBalance = finiteNonNeg(balanceUsd)
        val safeRisk = finitePositiveOr(riskPerTrade, 0.015)
        val safeMaxExposure = finitePositiveOr(maxExposure, 0.30)

        val slRes = buildStopLoss(
            symbol = symbol,
            s = snap,
            side = signal.recommendedSide,
            marketMode = marketMode,
            marketEntry = marketEntry,
            profile = profile,
            isLotUnit = limits.isLotUnit
        )
        val slDistance = abs(marketEntry - slRes.stopLoss).let {
            if (it.isFinite() && it > 0.0) it else max(marketEntry * 0.0025, inferMinTick(symbol, marketEntry) * 6.0)
        }

        val entryRes = buildEntryPlan(
            symbol = symbol,
            s = snap,
            sig = signal,
            marketMode = marketMode,
            marketEntry = marketEntry,
            stopLoss = slRes.stopLoss,
            slDistance = slDistance
        )

        val tpRes = buildTakeProfits(
            symbol = symbol,
            s = snap,
            side = signal.recommendedSide,
            slDistance = slDistance,
            stopLoss = slRes.stopLoss,
            marketEntry = entryRes.marketEntry,
            profile = profile
        )

        val sizingSlDist = abs(safeCurrPrice - slRes.stopLoss).let { if (it.isFinite() && it > 0.0) it else slDistance }
        val sizing = buildPositionSizing(
            symbol = symbol,
            currentPrice = safeCurrPrice,
            slDistance = sizingSlDist,
            tp1Price = tpRes.tp1Price,
            tp2Price = tpRes.tp2Price,
            tp3Price = tpRes.tp3Price,
            balanceUsd = safeBalance,
            leverage = leverage,
            marketMode = marketMode,
            limits = limits,
            riskPerTrade = safeRisk,
            maxExposure = safeMaxExposure
        )

        val safeSwingHigh = finitePositiveOr(snap.swingHigh, marketEntry + slDistance)
        val safeSwingLow = finitePositiveOr(snap.swingLow, max(1e-12, marketEntry - slDistance))
        val alignedIct = alignIctForSide(snap.ict, signal.recommendedSide, safeSwingHigh, safeSwingLow)

        val effQuote = quoteCurrency.ifBlank { if (limits.isLotUnit) "USD" else "USDT" }

        val rec = TradeRecommendation(
            symbol = symbol,
            timeframe = timeframe,
            marketMode = marketMode,
            currentPrice = safeCurrPrice,
            trendStatus = signal.trendStatus,
            marketRegime = signal.marketRegime,
            recommendedSide = signal.recommendedSide,
            actionVerdict = entryRes.actionVerdict,
            signalGrade = signal.signalGrade,
            confluenceScore = signal.confluenceScore,
            winProbability = signal.winProbability,
            isSpotDowntrend = signal.isSpotDowntrend,
            isOverextended = signal.isOverextended,
            entryType = entryRes.entryType,
            recommendedEntry = finitePositiveOr(entryRes.recommendedEntry, marketEntry),
            marketEntry = marketEntry,
            pullbackEntry = finitePositiveOr(entryRes.pullbackEntry, marketEntry),
            deepPullbackEntry = finitePositiveOr(entryRes.deepPullbackEntry, marketEntry),
            entryZoneText = entryRes.entryZoneText,
            entryGuide = entryRes.entryGuide,
            stopLoss = slRes.stopLoss,
            slPct = roundDecimals(finiteNonNeg(slRes.slPct), 2),
            slReason = slRes.slReason,
            tp1Price = tpRes.tp1Price,
            tp2Price = tpRes.tp2Price,
            tp3Price = tpRes.tp3Price,
            tp1Pct = finiteNonNeg(tpRes.tp1Pct),
            tp2Pct = finiteNonNeg(tpRes.tp2Pct),
            tp3Pct = finiteNonNeg(tpRes.tp3Pct),
            rrRatio = finiteNonNeg(tpRes.rrRatio),
            tpStrategyGuide = tpRes.tpStrategyGuide,
            suggestedAmount = finiteNonNeg(sizing.suggestedAmount),
            marginRequired = finiteNonNeg(sizing.marginRequired),
            maxLossUsd = finiteNonNeg(sizing.maxLossUsd),
            expectedProfitTp1 = finiteNonNeg(sizing.expectedProfitTp1),
            expectedProfitTp2 = finiteNonNeg(sizing.expectedProfitTp2),
            expectedProfitTp3 = finiteNonNeg(sizing.expectedProfitTp3),
            contractSize = finitePositiveOr(sizing.contractSize, 1.0),
            valuePerPoint = finitePositiveOr(sizing.valuePerPoint, 1.0),
            marginPerUnit = finiteNonNeg(sizing.marginPerUnit),
            quoteCurrency = effQuote,
            isLotUnit = limits.isLotUnit,
            ema21 = roundMetric(finitePositiveOr(snap.ema21, safeCurrPrice)),
            ema50 = roundMetric(finitePositiveOr(snap.ema50, safeCurrPrice)),
            ema200 = roundMetric(finitePositiveOr(snap.ema200, safeCurrPrice)),
            supertrendLine = formatPlanPrice(symbol, finitePositiveOr(snap.stLine, safeCurrPrice)),
            supertrendDir = if (snap.stDir == 1) "BULLISH" else "BEARISH",
            adx = roundDecimals(finiteNonNeg(snap.adxVal), 1),
            plusDi = roundDecimals(finiteNonNeg(snap.plusDi), 1),
            minusDi = roundDecimals(finiteNonNeg(snap.minusDi), 1),
            rsi = roundDecimals(finiteOr(snap.rsiCurr, 50.0).coerceIn(0.0, 100.0), 1),
            stochK = roundDecimals(finiteOr(snap.stochK, 50.0).coerceIn(0.0, 100.0), 1),
            stochD = roundDecimals(finiteOr(snap.stochD, 50.0).coerceIn(0.0, 100.0), 1),
            macdHist = roundMetric(finiteOr(snap.macdHist, 0.0)),
            vwap = formatPlanPrice(symbol, finitePositiveOr(snap.vwapVal, safeCurrPrice)),
            rvol = roundDecimals(finiteNonNeg(snap.rvolVal), 2),
            bbPctB = roundDecimals(finiteOr(snap.bbPctB, 0.5), 2),
            swingHigh = formatPlanPrice(symbol, safeSwingHigh),
            swingLow = formatPlanPrice(symbol, safeSwingLow),
            atr = roundMetric(finiteNonNeg(snap.atrVal)),
            pillars = signal.pillars,
            ict = alignedIct,
            reasons = signal.reasons
        )
        return MarketCapRanker.attachRank(rec)
    }

    private fun alignIctForSide(
        ict: IctAnalysis,
        side: TradeSide,
        swingHigh: Double,
        swingLow: Double
    ): IctAnalysis {
        return if (side == TradeSide.LONG) {
            val target = when {
                ict.eqhPrice > 0.0 -> ict.eqhPrice
                ict.dolSide == "BSL" && ict.dolPrice > 0.0 -> ict.dolPrice
                else -> swingHigh
            }
            val label = if (ict.dolSide == "BSL" && ict.dolLabel.isNotBlank()) {
                ict.dolLabel
            } else {
                "BSL (Đỉnh Thanh Khoản)"
            }
            ict.copy(dolPrice = target, dolSide = "BSL", dolLabel = label)
        } else {
            val target = when {
                ict.eqlPrice > 0.0 -> ict.eqlPrice
                ict.dolSide == "SSL" && ict.dolPrice > 0.0 -> ict.dolPrice
                else -> swingLow
            }
            val label = if (ict.dolSide == "SSL" && ict.dolLabel.isNotBlank()) {
                ict.dolLabel
            } else {
                "SSL (Đáy Thanh Khoản)"
            }
            ict.copy(dolPrice = target, dolSide = "SSL", dolLabel = label)
        }
    }

    private fun buildStopLoss(
        symbol: String,
        s: IndicatorSnapshot,
        side: TradeSide,
        marketMode: MarketMode,
        marketEntry: Double,
        profile: TimeframePlanProfile,
        isLotUnit: Boolean
    ): StopLossResult {
        val atrMult = if (marketMode == MarketMode.SPOT) profile.atrSlMult + 0.25 else profile.atrSlMult
        val minTick = inferMinTick(symbol, marketEntry)
        val rawAtr = finiteNonNeg(s.atrVal)
        val effAtr = max(rawAtr, max(marketEntry * profile.minAtrFloorPct, minTick * 6.0))
        val upperSym = symbol.trim().uppercase(Locale.US)
        val isCryptoQuote = upperSym.endsWith("/USDT") ||
            upperSym.endsWith("/USDC") ||
            upperSym.endsWith("/BUSD") ||
            upperSym.endsWith("/FDUSD")
        val isKnownMt5 = !isCryptoQuote && Mt5SymbolMapper.isKnownMt5Symbol(upperSym)
        val isMt5CryptoCfd = (isKnownMt5 && Mt5SymbolMapper.getContractSpec(upperSym).assetClass == "CRYPTO_CFD") ||
            (upperSym.endsWith("/USD") && upperSym.substringBefore("/") in CRYPTO_CFD_BASES)
        val isFxOrMetal = !isCryptoQuote && !isMt5CryptoCfd && (isLotUnit || isKnownMt5)
        val noiseFloorPct = if (isFxOrMetal) MIN_SL_NOISE_FLOOR_FX_GOLD_PCT else MIN_SL_NOISE_FLOOR_CRYPTO_PCT
        val spreadNoiseFloor = max(MIN_SL_ATR_FLOOR * effAtr, marketEntry * noiseFloorPct)
        val minSlDist = max(max(profile.minSlAtr * effAtr, spreadNoiseFloor), minTick * 6.0)
        val cappedMaxAtrMult = min(profile.maxSlAtr, HARD_MAX_SL_ATR_CAP)
        val maxSlDist = max(minSlDist + minTick * 4.0, cappedMaxAtrMult * effAtr)
        val safeSwingLow = finitePositiveOr(s.swingLow, max(1e-12, marketEntry - atrMult * effAtr))
        val safeSwingHigh = finitePositiveOr(s.swingHigh, marketEntry + atrMult * effAtr)
        val safeStLine = finitePositiveOr(s.stLine, marketEntry)
        val safeCurrPrice = finitePositiveOr(s.currentPrice, marketEntry)
        val ict = s.ict

        val stopLoss: Double
        val slReason: String

        if (side == TradeSide.LONG) {
            val ictCandidates = ArrayList<Pair<Double, String>>()
            if (ict.liquidityEvent == "SSL_SWEEP") {
                val wickRef = if (ict.sweepWickPrice.isFinite() && ict.sweepWickPrice > 0.0) {
                    min(safeSwingLow, ict.sweepWickPrice)
                } else {
                    safeSwingLow
                }
                ictCandidates.add(
                    (wickRef - 0.25 * effAtr) to
                        "Đặt dưới râu quét thanh khoản SSL (${displayPrice(symbol, wickRef)}) + đệm 0.25 ATR"
                )
            }
            if (ict.hasBullOb && ict.bullObWick.isFinite() && ict.bullObWick > 0.0) {
                ictCandidates.add(
                    (ict.bullObWick - 0.25 * effAtr) to
                        "Đặt dưới điểm mất hiệu lực Bullish Order Block (${displayPrice(symbol, ict.bullObWick)}) + đệm 0.25 ATR"
                )
            } else if (ict.hasBullFvg && ict.bullFvgCreatingLow.isFinite() && ict.bullFvgCreatingLow > 0.0) {
                ictCandidates.add(
                    (ict.bullFvgCreatingLow - 0.25 * effAtr) to
                        "Đặt dưới đáy nến tạo Bullish FVG (${displayPrice(symbol, ict.bullFvgCreatingLow)}) + đệm 0.25 ATR"
                )
            }

            val validIct = ictCandidates.filter { (lvl, _) ->
                val dist = marketEntry - lvl
                lvl.isFinite() && lvl > 0.0 && dist >= minSlDist && dist <= maxSlDist
            }

            val atrSl = marketEntry - (atrMult * effAtr)
            val swingSl = safeSwingLow - (0.35 * effAtr)
            val stSl = if (s.stDir == 1 && safeStLine < marketEntry) safeStLine - 0.25 * effAtr else atrSl
            val structuralAnchor = min(atrSl, swingSl)

            var rawSl: Double
            if (validIct.isNotEmpty()) {
                val chosen = validIct.maxBy { it.first }
                rawSl = chosen.first
                slReason = chosen.second
            } else if ((marketEntry - structuralAnchor) <= maxSlDist) {
                rawSl = structuralAnchor
                slReason = "Đặt dưới đáy cấu trúc dài hạn (${displayPrice(symbol, safeSwingLow)}) + đệm 0.35 ATR chống quét râu"
            } else if (s.stDir == 1 && (marketEntry - stSl) in minSlDist..maxSlDist) {
                rawSl = stSl
                slReason = "Đặt dưới nền hỗ trợ xu hướng Supertrend (${displayPrice(symbol, safeStLine)})"
            } else {
                rawSl = marketEntry - max(minSlDist, atrMult * effAtr)
                slReason = "Đặt theo biên độ biến động dài hạn (${String.format(Locale.US, "%.1f", atrMult)}x ATR dưới giá vào)"
            }

            rawSl = min(marketEntry - minSlDist, max(marketEntry - maxSlDist, rawSl))
            rawSl = max(marketEntry * 0.05, rawSl)
            var fmtSl = formatPlanPrice(symbol, rawSl)
            if (!fmtSl.isFinite() || fmtSl <= 0.0 || fmtSl >= marketEntry) {
                fmtSl = stepBelow(symbol, marketEntry, minSlDist)
            }
            stopLoss = fmtSl
        } else {
            val ictCandidates = ArrayList<Pair<Double, String>>()
            if (ict.liquidityEvent == "BSL_SWEEP") {
                val wickRef = if (ict.sweepWickPrice.isFinite() && ict.sweepWickPrice > 0.0) {
                    max(safeSwingHigh, ict.sweepWickPrice)
                } else {
                    safeSwingHigh
                }
                ictCandidates.add(
                    (wickRef + 0.25 * effAtr) to
                        "Đặt trên râu quét thanh khoản BSL (${displayPrice(symbol, wickRef)}) + đệm 0.25 ATR"
                )
            }
            if (ict.hasBearOb && ict.bearObWick.isFinite() && ict.bearObWick > 0.0) {
                ictCandidates.add(
                    (ict.bearObWick + 0.25 * effAtr) to
                        "Đặt trên điểm mất hiệu lực Bearish Order Block (${displayPrice(symbol, ict.bearObWick)}) + đệm 0.25 ATR"
                )
            } else if (ict.hasBearFvg && ict.bearFvgCreatingHigh.isFinite() && ict.bearFvgCreatingHigh > 0.0) {
                ictCandidates.add(
                    (ict.bearFvgCreatingHigh + 0.25 * effAtr) to
                        "Đặt trên đỉnh nến tạo Bearish FVG (${displayPrice(symbol, ict.bearFvgCreatingHigh)}) + đệm 0.25 ATR"
                )
            }

            val validIct = ictCandidates.filter { (lvl, _) ->
                val dist = lvl - marketEntry
                lvl.isFinite() && dist >= minSlDist && dist <= maxSlDist
            }

            val atrSl = marketEntry + (atrMult * effAtr)
            val swingSl = safeSwingHigh + (0.35 * effAtr)
            val stSl = if (s.stDir == -1 && safeStLine > marketEntry) safeStLine + 0.25 * effAtr else atrSl
            val structuralAnchor = max(atrSl, swingSl)

            var rawSl: Double
            if (validIct.isNotEmpty()) {
                val chosen = validIct.minBy { it.first }
                rawSl = chosen.first
                slReason = chosen.second
            } else if ((structuralAnchor - marketEntry) <= maxSlDist) {
                rawSl = structuralAnchor
                slReason = "Đặt trên đỉnh cấu trúc dài hạn (${displayPrice(symbol, safeSwingHigh)}) + đệm 0.35 ATR chống quét râu"
            } else if (s.stDir == -1 && (stSl - marketEntry) in minSlDist..maxSlDist) {
                rawSl = stSl
                slReason = "Đặt trên kháng cự xu hướng Supertrend (${displayPrice(symbol, safeStLine)})"
            } else {
                rawSl = marketEntry + max(minSlDist, atrMult * effAtr)
                slReason = "Đặt theo biên độ biến động dài hạn (${String.format(Locale.US, "%.1f", atrMult)}x ATR trên giá vào)"
            }

            rawSl = max(marketEntry + minSlDist, min(marketEntry + maxSlDist, rawSl))
            var fmtSl = formatPlanPrice(symbol, rawSl)
            if (!fmtSl.isFinite() || fmtSl <= marketEntry) {
                fmtSl = stepAbove(symbol, marketEntry, minSlDist)
            }
            stopLoss = fmtSl
        }

        val slPct = if (safeCurrPrice > 0.0) {
            finiteNonNeg((abs(safeCurrPrice - stopLoss) / safeCurrPrice) * 100.0)
        } else {
            0.0
        }
        val taggedSlReason = "[${profile.styleLabel}] $slReason"
        return StopLossResult(stopLoss = stopLoss, slPct = slPct, slReason = taggedSlReason)
    }

    private fun buildEntryPlan(
        symbol: String,
        s: IndicatorSnapshot,
        sig: ScoredSignal,
        marketMode: MarketMode,
        marketEntry: Double,
        stopLoss: Double,
        slDistance: Double
    ): EntryPlanResult {
        val ict = s.ict
        val minTick = inferMinTick(symbol, marketEntry)
        val safeAtr = finiteNonNeg(s.atrVal)
        val effAtr = max(safeAtr, max(marketEntry * 0.0012, minTick * 4.0))
        val safeEma21 = finitePositiveOr(s.ema21, marketEntry)
        val safeEma50 = finitePositiveOr(s.ema50, marketEntry)
        val safeSwingHigh = finitePositiveOr(s.swingHigh, marketEntry + effAtr)
        val safeSwingLow = finitePositiveOr(s.swingLow, max(1e-12, marketEntry - effAtr))
        val safeMacroHigh = finitePositiveOr(s.macroHigh, safeSwingHigh)
        val safeMacroLow = finitePositiveOr(s.macroLow, safeSwingLow)
        val safeFibRange = finitePositiveOr(s.fibRange, max(effAtr * 0.5, abs(safeSwingHigh - safeSwingLow)))

        var pullbackEntry: Double
        var deepPullback: Double
        val entryZoneLow: Double
        val entryZoneHigh: Double

        if (sig.recommendedSide == TradeSide.LONG) {
            val fib382 = safeSwingHigh - 0.382 * safeFibRange
            var anchorPullback = safeEma21 * 0.45 + safeEma50 * 0.30 + fib382 * 0.25

            val pdCandidates = listOf(ict.bullFvgHigh, ict.bullObHigh, ict.bullOte62)
                .filter { it.isFinite() && it > stopLoss && it < marketEntry }
            if (pdCandidates.isNotEmpty()) {
                anchorPullback = anchorPullback * 0.50 + pdCandidates.max() * 0.50
            }

            val pbFloor = stopLoss + 0.45 * slDistance
            val pbCeil = max(pbFloor, marketEntry - max(0.15 * effAtr, max(0.12 * slDistance, minTick)))
            val swingSupport = if (safeSwingLow > stopLoss) safeSwingLow + 0.20 * effAtr else pbFloor
            var rawPullback = min(pbCeil, max(pbFloor, max(swingSupport, anchorPullback)))
            rawPullback = min(pbCeil, max(pbFloor, rawPullback))

            pullbackEntry = formatPlanPrice(symbol, rawPullback)
            if (!pullbackEntry.isFinite() || pullbackEntry >= marketEntry) {
                pullbackEntry = stepBelow(symbol, marketEntry, max(0.12 * slDistance, minTick))
            }
            if (!pullbackEntry.isFinite() || pullbackEntry <= stopLoss) {
                pullbackEntry = stepAbove(symbol, stopLoss, max(0.45 * slDistance, minTick))
                if (pullbackEntry >= marketEntry) {
                    pullbackEntry = formatPlanPrice(symbol, (stopLoss + marketEntry) / 2.0)
                }
            }

            val deepFloor = stopLoss + 0.22 * slDistance
            var rawDeep = min(rawPullback, max(deepFloor, max(safeMacroLow, min(safeEma50, safeSwingLow))))
            for (deepPd in listOf(ict.bullOte705, ict.bullObMt)) {
                if (deepPd.isFinite() && deepPd >= deepFloor && deepPd < rawPullback) {
                    rawDeep = rawDeep * 0.45 + deepPd * 0.55
                    break
                }
            }
            rawDeep = min(rawPullback, max(deepFloor, rawDeep))

            deepPullback = formatPlanPrice(symbol, rawDeep)
            if (!deepPullback.isFinite() || deepPullback <= stopLoss) {
                deepPullback = stepAbove(symbol, stopLoss, max(0.22 * slDistance, minTick))
            }
            if (deepPullback > pullbackEntry) {
                deepPullback = pullbackEntry
            }
            // Final strict safety guard: stopLoss < deepPullback <= pullbackEntry < marketEntry
            if (deepPullback <= stopLoss) deepPullback = pullbackEntry

            var zoneLow = max(deepPullback, formatPlanPrice(symbol, min(rawPullback, marketEntry - 0.40 * effAtr)))
            if (!zoneLow.isFinite() || zoneLow <= stopLoss || zoneLow > marketEntry) zoneLow = deepPullback
            entryZoneLow = zoneLow
            entryZoneHigh = marketEntry
        } else {
            val fib382 = safeSwingLow + 0.382 * safeFibRange
            var anchorPullback = safeEma21 * 0.45 + safeEma50 * 0.30 + fib382 * 0.25

            val pdCandidatesShort = listOf(ict.bearFvgLow, ict.bearObLow, ict.bearOte62)
                .filter { it.isFinite() && it > marketEntry && it < stopLoss }
            if (pdCandidatesShort.isNotEmpty()) {
                anchorPullback = anchorPullback * 0.50 + pdCandidatesShort.min() * 0.50
            }

            val pbCeilShort = stopLoss - 0.45 * slDistance
            val pbFloorShort = min(pbCeilShort, marketEntry + max(0.15 * effAtr, max(0.12 * slDistance, minTick)))
            val swingRes = if (safeSwingHigh < stopLoss) safeSwingHigh - 0.20 * effAtr else pbCeilShort
            var rawPullback = max(pbFloorShort, min(pbCeilShort, min(swingRes, anchorPullback)))
            rawPullback = max(pbFloorShort, min(pbCeilShort, rawPullback))

            pullbackEntry = formatPlanPrice(symbol, rawPullback)
            if (!pullbackEntry.isFinite() || pullbackEntry <= marketEntry) {
                pullbackEntry = stepAbove(symbol, marketEntry, max(0.12 * slDistance, minTick))
            }
            if (!pullbackEntry.isFinite() || pullbackEntry >= stopLoss) {
                pullbackEntry = stepBelow(symbol, stopLoss, max(0.45 * slDistance, minTick))
                if (pullbackEntry <= marketEntry) {
                    pullbackEntry = formatPlanPrice(symbol, (marketEntry + stopLoss) / 2.0)
                }
            }

            val deepCeilShort = stopLoss - 0.22 * slDistance
            var rawDeep = max(rawPullback, min(deepCeilShort, min(safeMacroHigh, max(safeEma50, safeSwingHigh))))
            for (deepPd in listOf(ict.bearOte705, ict.bearObMt)) {
                if (deepPd.isFinite() && deepPd > rawPullback && deepPd <= deepCeilShort) {
                    rawDeep = rawDeep * 0.45 + deepPd * 0.55
                    break
                }
            }
            rawDeep = max(rawPullback, min(deepCeilShort, rawDeep))

            deepPullback = formatPlanPrice(symbol, rawDeep)
            if (!deepPullback.isFinite() || deepPullback >= stopLoss) {
                deepPullback = stepBelow(symbol, stopLoss, max(0.22 * slDistance, minTick))
            }
            if (deepPullback < pullbackEntry) {
                deepPullback = pullbackEntry
            }
            if (deepPullback >= stopLoss) deepPullback = pullbackEntry

            entryZoneLow = marketEntry
            var zoneHigh = min(deepPullback, formatPlanPrice(symbol, max(rawPullback, marketEntry + 0.40 * effAtr)))
            if (!zoneHigh.isFinite() || zoneHigh >= stopLoss || zoneHigh < pullbackEntry) zoneHigh = pullbackEntry
            entryZoneHigh = zoneHigh
        }

        val mktStr = displayPrice(symbol, marketEntry)
        val pbStr = displayPrice(symbol, pullbackEntry)
        val deepStr = displayPrice(symbol, deepPullback)
        val entryZoneText = "${displayPrice(symbol, entryZoneLow)} ~ ${displayPrice(symbol, entryZoneHigh)}"
        val sideId = sig.recommendedSide.id

        val entryType: String
        val recommendedEntry: Double
        val actionVerdict: String
        val entryGuide: String

        if (marketMode == MarketMode.SPOT) {
            when {
                sig.isSpotDowntrend -> {
                    entryType = "ĐỨNG NGOÀI GIỮ USDT / CHỜ ĐÁY DÀI HẠN"
                    recommendedEntry = deepPullback
                    actionVerdict = "XU HƯỚNG DÀI HẠN ĐANG GIẢM (${sig.signalGrade}): CHƯA NÊN MUA SPOT " +
                        "(Đứng ngoài hoặc chuyển sang Mode Tương Lai FUTURES để đánh SHORT)"
                    entryGuide = "[CHẾ ĐỘ GIAO NGAY - SPOT] $symbol đang nằm trong xu hướng giảm dài hạn (dưới EMA50/EMA200). " +
                        "Không nên mua đuổi lúc này; chỉ đặt Limit gom tích sản thăm dò nếu giá rũ sâu về vùng hỗ trợ cứng $pbStr - $deepStr."
                }
                sig.confluenceScore >= 72 && !sig.isOverextended -> {
                    entryType = "GOM MUA NẮM GIỮ DÀI HẠN (SPOT BUY)"
                    recommendedEntry = marketEntry
                    actionVerdict = "UPTREND DÀI HẠN (${sig.signalGrade}): MUA NẮM GIỮ SPOT @ $mktStr"
                    entryGuide = "[CHẾ ĐỘ GIAO NGAY - SPOT] Mua nắm giữ tài sản thật (1x, không phí Funding, không lo cháy tài khoản): " +
                        "Giải ngân 60% tại $mktStr và đặt Limit DCA 40% tại vùng hỗ trợ EMA21/EMA50 ($pbStr)."
                }
                else -> {
                    entryType = "CHIA VỐN GOM DCA KHI ĐIỀU CHỈNH (SPOT LIMIT)"
                    recommendedEntry = pullbackEntry
                    actionVerdict = "KHUYẾN NGHỊ SPOT (${sig.signalGrade}): CANH GOM VÙNG $pbStr ~ $mktStr"
                    entryGuide = "[CHẾ ĐỘ GIAO NGAY - SPOT] Ưu tiên chia vốn gom dần (DCA) khi giá điều chỉnh về vùng hỗ trợ " +
                        "$pbStr - $deepStr để có vị thế nắm giữ dài hạn tốt nhất."
                }
            }
        } else {
            when {
                sig.confluenceScore >= 74 && !sig.isOverextended -> {
                    entryType = "VÀO LỆNH THEO SÓNG DÀI HẠN (MARKET + LIMIT)"
                    recommendedEntry = marketEntry
                    actionVerdict = "SÓNG DÀI HẠN MẠNH (${sig.signalGrade}): ĐÁNH $sideId FUTURES NGAY @ $mktStr"
                    entryGuide = "[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Vào 60% khối lượng $sideId ngay tại giá thị trường " +
                        "($mktStr) thuận xu hướng dài hạn, đặt Limit 40% còn lại đón nhịp retest EMA21/EMA50 tại $pbStr."
                }
                sig.confluenceScore >= 58 || sig.isOverextended -> {
                    entryType = "CHỜ NHỊP HỒI VỀ HỖ TRỢ/KHÁNG CỰ DÀI HẠN (LIMIT)"
                    recommendedEntry = if (sig.isOverextended) pullbackEntry else marketEntry
                    if (sig.isOverextended) {
                        val distStr = String.format(Locale.US, "%.1f", sig.distEma21Atr)
                        actionVerdict = "GIÁ ĐANG KÉO CĂNG (${sig.signalGrade}): CHỜ HỒI VỀ $pbStr ĐỂ $sideId DÀI HẠN"
                        entryGuide = "[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Giá hiện tại ($mktStr) đã chạy xa khỏi trục EMA21 " +
                            "(${distStr}x ATR). Kiên nhẫn chờ giá hồi về vùng $pbStr - $deepStr mới vào $sideId để tối ưu R:R dài hạn."
                    } else {
                        actionVerdict = "XU HƯỚNG DÀI HẠN (${sig.signalGrade}): CANH $sideId VÙNG $entryZoneText"
                        entryGuide = "[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Có thể vào thăm dò vị thế $sideId tại $mktStr " +
                            "và gia tăng khi giá kiểm định vùng $pbStr."
                    }
                }
                else -> {
                    entryType = "QUAN SÁT / CHỜ XÁC NHẬN SÓNG LỚN"
                    recommendedEntry = pullbackEntry
                    actionVerdict = "ĐỘ HỘI TỤ THẤP (${sig.signalGrade}): ƯU TIÊN CHỜ TÍN HIỆU TẠI $pbStr"
                    entryGuide = "Cấu trúc dài hạn đang tích lũy (Điểm hợp lưu ${sig.confluenceScore}/100). " +
                        "Chỉ cân nhắc vào vị thế nhỏ nếu giá về vùng biên an toàn $deepStr."
                }
            }
        }

        return EntryPlanResult(
            entryType = entryType,
            recommendedEntry = recommendedEntry,
            marketEntry = marketEntry,
            pullbackEntry = pullbackEntry,
            deepPullbackEntry = deepPullback,
            entryZoneText = entryZoneText,
            actionVerdict = actionVerdict,
            entryGuide = entryGuide
        )
    }

    private fun buildTakeProfits(
        symbol: String,
        s: IndicatorSnapshot,
        side: TradeSide,
        slDistance: Double,
        stopLoss: Double,
        marketEntry: Double,
        profile: TimeframePlanProfile
    ): TakeProfitResult {
        val safeAdx = finiteNonNeg(s.adxVal)
        val rrTp1 = profile.rrTp1
        val rrTp2 = if (safeAdx >= 23.0) profile.rrTp2Strong else profile.rrTp2Normal
        val rrTp3 = if (safeAdx >= 23.0) profile.rrTp3Strong else profile.rrTp3Normal

        val minTick = inferMinTick(symbol, marketEntry)
        val safeAtr = finiteNonNeg(s.atrVal)
        val safeCurrPrice = finitePositiveOr(s.currentPrice, marketEntry)
        val safeSlDist = finitePositiveOr(slDistance, max(minTick * 6.0, marketEntry * profile.minAtrFloorPct))
        val minStep = max(safeAtr * 0.45, max(safeCurrPrice * profile.minStepFloorPct, minTick))
        val dolMaxRr = max(profile.rrTp2Strong, profile.rrTp3Normal - 0.2)
        val ict = s.ict

        val tp1Price: Double
        val tp2Price: Double
        val tp3Price: Double

        if (side == TradeSide.LONG) {
            var rawTp1 = marketEntry + safeSlDist * rrTp1
            var rawTp2 = marketEntry + safeSlDist * rrTp2
            var rawTp3 = marketEntry + safeSlDist * rrTp3

            val dolPrice = if (ict.dolSide == "BSL" && ict.dolPrice.isFinite() && ict.dolPrice > 0.0) {
                ict.dolPrice
            } else if (ict.eqhPrice.isFinite() && ict.eqhPrice > 0.0) {
                ict.eqhPrice
            } else {
                0.0
            }
            if (dolPrice > marketEntry && (dolPrice - marketEntry) in (rrTp1 * safeSlDist)..(dolMaxRr * safeSlDist)) {
                if (abs(dolPrice - rawTp2) <= abs(dolPrice - rawTp3)) {
                    rawTp2 = 0.40 * rawTp2 + 0.60 * dolPrice
                } else {
                    rawTp3 = 0.40 * rawTp3 + 0.60 * dolPrice
                }
            }

            val tp1Floor = formatPlanPrice(symbol, max(marketEntry, safeCurrPrice) + minStep)
            var t1 = max(formatPlanPrice(symbol, rawTp1), tp1Floor)
            if (!t1.isFinite() || t1 <= marketEntry) t1 = stepAbove(symbol, marketEntry, minStep)

            val tp2Floor = formatPlanPrice(symbol, t1 + minStep)
            var t2 = max(formatPlanPrice(symbol, rawTp2), tp2Floor)
            if (!t2.isFinite() || t2 <= t1) t2 = stepAbove(symbol, t1, minStep)

            val tp3Floor = formatPlanPrice(symbol, t2 + minStep)
            var t3 = max(formatPlanPrice(symbol, rawTp3), tp3Floor)
            if (!t3.isFinite() || t3 <= t2) t3 = stepAbove(symbol, t2, minStep)

            // Final strict monotonicity guard: entry < tp1 < tp2 < tp3
            if (t1 <= marketEntry) t1 = stepAbove(symbol, marketEntry, minTick)
            if (t2 <= t1) t2 = stepAbove(symbol, t1, minTick)
            if (t3 <= t2) t3 = stepAbove(symbol, t2, minTick)

            tp1Price = t1
            tp2Price = t2
            tp3Price = t3
        } else {
            var rawTp1 = max(marketEntry * 0.05, marketEntry - safeSlDist * rrTp1)
            var rawTp2 = max(marketEntry * 0.05, marketEntry - safeSlDist * rrTp2)
            var rawTp3 = max(marketEntry * 0.05, marketEntry - safeSlDist * rrTp3)

            val dolPrice = if (ict.dolSide == "SSL" && ict.dolPrice.isFinite() && ict.dolPrice > 0.0) {
                ict.dolPrice
            } else if (ict.eqlPrice.isFinite() && ict.eqlPrice > 0.0) {
                ict.eqlPrice
            } else {
                0.0
            }
            if (dolPrice > 0.0 && dolPrice < marketEntry && (marketEntry - dolPrice) in (rrTp1 * safeSlDist)..(dolMaxRr * safeSlDist)) {
                if (abs(dolPrice - rawTp2) <= abs(dolPrice - rawTp3)) {
                    rawTp2 = 0.40 * rawTp2 + 0.60 * dolPrice
                } else {
                    rawTp3 = 0.40 * rawTp3 + 0.60 * dolPrice
                }
            }

            val tp1Ceil = formatPlanPrice(symbol, max(marketEntry * 0.05, min(marketEntry, safeCurrPrice) - minStep))
            var t1 = min(formatPlanPrice(symbol, rawTp1), tp1Ceil)
            if (!t1.isFinite() || t1 <= 0.0 || t1 >= marketEntry) t1 = stepBelow(symbol, marketEntry, minStep)

            val tp2Ceil = formatPlanPrice(symbol, max(marketEntry * 0.02, t1 - minStep))
            var t2 = min(formatPlanPrice(symbol, rawTp2), tp2Ceil)
            if (!t2.isFinite() || t2 <= 0.0 || t2 >= t1) t2 = stepBelow(symbol, t1, minStep)

            val tp3Ceil = formatPlanPrice(symbol, max(marketEntry * 0.01, t2 - minStep))
            var t3 = min(formatPlanPrice(symbol, rawTp3), tp3Ceil)
            if (!t3.isFinite() || t3 <= 0.0 || t3 >= t2) t3 = stepBelow(symbol, t2, minStep)

            // Final strict monotonicity guard: 0 < tp3 < tp2 < tp1 < entry
            if (t1 <= 0.0 || t1 >= marketEntry) t1 = stepBelow(symbol, marketEntry, minTick)
            if (t2 <= 0.0 || t2 >= t1) t2 = stepBelow(symbol, t1, minTick)
            if (t3 <= 0.0 || t3 >= t2) t3 = stepBelow(symbol, t2, minTick)

            tp1Price = t1
            tp2Price = t2
            tp3Price = t3
        }

        val denom = safeCurrPrice
        val tp1Pct = roundDecimals(finiteNonNeg((abs(tp1Price - safeCurrPrice) / denom) * 100.0), 2)
        val tp2Pct = roundDecimals(finiteNonNeg((abs(tp2Price - safeCurrPrice) / denom) * 100.0), 2)
        val tp3Pct = roundDecimals(finiteNonNeg((abs(tp3Price - safeCurrPrice) / denom) * 100.0), 2)

        val actualRisk = abs(marketEntry - stopLoss)
        val actualReward = abs(tp2Price - marketEntry)
        val hasValidActualRr = marketEntry.isFinite() &&
            stopLoss.isFinite() &&
            tp2Price.isFinite() &&
            actualRisk.isFinite() &&
            actualRisk > 1e-12 &&
            actualReward.isFinite() &&
            actualReward > 0.0
        val effectiveRr = if (hasValidActualRr) {
            roundDecimals(actualReward / actualRisk, 2)
        } else {
            roundDecimals(rrTp2, 2)
        }
        val safeRrRatio = when {
            hasValidActualRr && effectiveRr.isFinite() -> effectiveRr.coerceAtLeast(0.01)
            effectiveRr.isFinite() && effectiveRr > 0.0 -> effectiveRr
            else -> roundDecimals(rrTp2, 2)
        }

        val tpStrategyGuide = "[${profile.styleLabel}] ① Chốt 40% tại TP1 (${displayPrice(symbol, tp1Price)}, +$tp1Pct%) và dời SL về Entry (${displayPrice(symbol, marketEntry)}) để bảo toàn vốn • " +
            "② Chốt 40% tại TP2 (${displayPrice(symbol, tp2Price)}, +$tp2Pct%, R:R 1:$safeRrRatio) • " +
            "③ Gồng 20% cuối tới TP3 (${displayPrice(symbol, tp3Price)}, +$tp3Pct%) hoặc trượt theo đường Supertrend (${displayPrice(symbol, finitePositiveOr(s.stLine, marketEntry))})."

        return TakeProfitResult(
            tp1Price = tp1Price,
            tp2Price = tp2Price,
            tp3Price = tp3Price,
            tp1Pct = tp1Pct,
            tp2Pct = tp2Pct,
            tp3Pct = tp3Pct,
            rrRatio = safeRrRatio,
            tpStrategyGuide = tpStrategyGuide
        )
    }

    private fun buildPositionSizing(
        symbol: String,
        currentPrice: Double,
        slDistance: Double,
        tp1Price: Double,
        tp2Price: Double,
        tp3Price: Double,
        balanceUsd: Double,
        leverage: Int,
        marketMode: MarketMode,
        limits: MarketLimits,
        riskPerTrade: Double,
        maxExposure: Double
    ): SizingResult {
        val normSym = symbol.trim().uppercase(Locale.US)
        var cSize = if (limits.contractSize.isFinite() && limits.contractSize > 0.0) limits.contractSize else 1.0
        var effValuePerPoint = if (limits.valuePerPoint.isFinite() && limits.valuePerPoint > 0.0) limits.valuePerPoint else 0.0
        var effMarginPerUnit = if (limits.marginPerUnit.isFinite() && limits.marginPerUnit > 0.0) limits.marginPerUnit else 0.0

        if (limits.isLotUnit && currentPrice > 0.0 && Mt5SymbolMapper.isKnownMt5Symbol(normSym)) {
            val econ = Mt5SymbolMapper.computeMt5UnitEconomics(normSym, currentPrice)
            val callerProvidedCustom = limits.marginPerUnit > 0.0 && limits.valuePerPoint > 0.0 &&
                abs(cSize - econ.contractSize) >= 1e-6
            if (!callerProvidedCustom) {
                val canonical = Mt5SymbolMapper.normalizeCanonical(normSym)
                cSize = econ.contractSize
                // Respect caller-provided cross-pair live rate if explicitly populated, otherwise use canonical economics
                if (canonical.endsWith("/JPY") && !canonical.startsWith("USD/") &&
                    limits.valuePerPoint > 1.0 && limits.marginPerUnit > 0.0
                ) {
                    effValuePerPoint = limits.valuePerPoint
                    effMarginPerUnit = limits.marginPerUnit
                } else {
                    effValuePerPoint = econ.valuePerPoint
                    effMarginPerUnit = econ.marginPerUnit
                }
            }
        }

        if (effValuePerPoint <= 0.0) {
            effValuePerPoint = if (normSym.startsWith("USD/") &&
                USD_BASE_FX_SUFFIXES.any { normSym.endsWith(it) } &&
                currentPrice > 0.0
            ) {
                cSize / currentPrice
            } else {
                cSize
            }
        }

        if (effMarginPerUnit <= 0.0) {
            effMarginPerUnit = if (normSym.startsWith("USD/") && cSize >= 1000.0) {
                cSize
            } else {
                cSize * currentPrice
            }
        }

        val effLeverage = if (marketMode == MarketMode.FUTURES) max(1, leverage) else 1
        val safeSlDist = finiteNonNeg(slDistance)
        val safeBalance = finiteNonNeg(balanceUsd)
        val lossPerUnitAtSl = safeSlDist * effValuePerPoint
        val suggestedAmount = if (lossPerUnitAtSl.isFinite() && lossPerUnitAtSl > 0.0 &&
            effMarginPerUnit.isFinite() && effMarginPerUnit > 0.0 &&
            safeBalance > 0.0 && currentPrice.isFinite() && currentPrice > 0.0
        ) {
            val riskUsd = safeBalance * finitePositiveOr(riskPerTrade, 0.015).coerceIn(0.001, 0.20)
            val rawAmt = riskUsd / lossPerUnitAtSl
            val maxAmt = (safeBalance * finitePositiveOr(maxExposure, 0.30).coerceIn(0.01, 1.0) * effLeverage) / effMarginPerUnit
            val targetAmt = min(rawAmt, maxAmt)
            if (targetAmt.isFinite() && targetAmt > 0.0) PriceFormatter.roundAmount(targetAmt, limits.isLotUnit) else 0.0
        } else {
            0.0
        }

        val safeAmt = finiteNonNeg(suggestedAmount)
        val marginRequired = finiteNonNeg((safeAmt * effMarginPerUnit) / effLeverage)
        val maxLossUsd = finiteNonNeg(safeAmt * safeSlDist * effValuePerPoint)

        return SizingResult(
            suggestedAmount = safeAmt,
            contractSize = cSize,
            valuePerPoint = roundDecimals(finitePositiveOr(effValuePerPoint, 1.0), 6),
            marginPerUnit = roundDecimals(finiteNonNeg(effMarginPerUnit), 4),
            marginRequired = roundDecimals(marginRequired, 2),
            maxLossUsd = roundDecimals(maxLossUsd, 2),
            expectedProfitTp1 = roundDecimals(finiteNonNeg(safeAmt * abs(tp1Price - currentPrice) * effValuePerPoint), 2),
            expectedProfitTp2 = roundDecimals(finiteNonNeg(safeAmt * abs(tp2Price - currentPrice) * effValuePerPoint), 2),
            expectedProfitTp3 = roundDecimals(finiteNonNeg(safeAmt * abs(tp3Price - currentPrice) * effValuePerPoint), 2)
        )
    }
}
