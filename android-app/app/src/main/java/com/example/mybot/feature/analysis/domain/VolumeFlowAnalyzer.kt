package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.VolumeDominanceSide
import com.example.mybot.core.contracts.VolumeFlowAnalysis
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Institutional-grade, pure-Kotlin Buy/Sell Volume Dominance, Smart-Money Flow (CMF-20, MFI-14,
 * CVD/OBV Slope & Divergence, VWAP Institutional Bias), and Market/ICT Liquidity Analyzer.
 *
 * Guarantees:
 * - 100% Bull/Bear mirror-symmetric math around 50.0% / 0.0 delta.
 * - Real Taker Buy Orderflow mode when exchange candles carry `takerBuyVolume` (e.g. Binance),
 *   with deterministic OHLCV intra-bar CLV + Body decomposition fallback for MT5/synthetic feeds.
 * - Strictly NaN/Infinity-free across empty, 1-bar, zero-volume, flat-price, and micro-cap inputs.
 */
object VolumeFlowAnalyzer {

    private const val EPS = 1e-12

    private val MAJOR_MT5_INSTRUMENTS: Set<String> = setOf(
        "XAU/USD", "XAUUSD", "XAG/USD", "XAGUSD",
        "EUR/USD", "EURUSD", "GBP/USD", "GBPUSD", "USD/JPY", "USDJPY",
        "USD/CHF", "USDCHF", "AUD/USD", "AUDUSD", "USD/CAD", "USDCAD", "NZD/USD", "NZDUSD",
        "EUR/JPY", "EURJPY", "GBP/JPY", "GBPJPY",
        "US30", "NAS100", "SPX500", "WTI/USD", "WTIUSD"
    )

    fun analyze(
        symbol: String,
        candles: List<Candle>,
        snap: IndicatorSnapshot,
        quoteVolume24hUsd: Double = 0.0,
        isLotUnit: Boolean = false
    ): VolumeFlowAnalysis {
        val n = candles.size
        val fallbackPrice = snap.currentPrice.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        val opens = DoubleArray(n)
        val highs = DoubleArray(n)
        val lows = DoubleArray(n)
        val closes = DoubleArray(n)
        val vols = DoubleArray(n)
        val rawTakers = DoubleArray(n)

        var lastValidClose = fallbackPrice
        for (i in 0 until n) {
            val c = candles[i]
            val cl = c.close.takeIf { it.isFinite() && it > 0.0 } ?: lastValidClose
            if (cl > 0.0) lastValidClose = cl
            val op = c.open.takeIf { it.isFinite() && it > 0.0 } ?: cl
            val hiRaw = c.high.takeIf { it.isFinite() && it > 0.0 } ?: max(op, cl)
            val loRaw = c.low.takeIf { it.isFinite() && it > 0.0 } ?: min(op, cl)
            opens[i] = op
            highs[i] = max(hiRaw, max(op, cl))
            lows[i] = min(loRaw, min(op, cl))
            closes[i] = cl
            vols[i] = c.volume.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            rawTakers[i] = c.takerBuyVolume
        }

        // ---------------------------------------------------------------------
        // 1. Real Taker Flow Detection & Per-Bar Buy vs Sell Volume Split
        // ---------------------------------------------------------------------
        val start20 = max(0, n - 20)
        var nonZeroBars20 = 0
        var positiveTakerBars20 = 0
        for (i in start20 until n) {
            val v = vols[i]
            if (v > 0.0) {
                nonZeroBars20++
                val tb = rawTakers[i]
                if (tb.isFinite() && tb > 0.0 && tb <= v * 1.0001) {
                    positiveTakerBars20++
                }
            }
        }
        val isRealTakerFlow = nonZeroBars20 > 0 && (positiveTakerBars20 * 2 >= nonZeroBars20)

        val buyVols = DoubleArray(n)
        val sellVols = DoubleArray(n)
        for (i in 0 until n) {
            val v = vols[i]
            if (v <= 0.0) {
                buyVols[i] = 0.0
                sellVols[i] = 0.0
                continue
            }
            val tb = rawTakers[i]
            val hasMissingTakerOnNonLowClose = tb <= 0.0 && closes[i] > lows[i] + EPS
            val useBarTaker = isRealTakerFlow &&
                tb.isFinite() &&
                tb >= 0.0 &&
                tb <= v * 1.0001 &&
                !hasMissingTakerOnNonLowClose
            if (useBarTaker) {
                val bVol = tb.coerceIn(0.0, v)
                buyVols[i] = bVol
                sellVols[i] = (v - bVol).coerceAtLeast(0.0)
            } else {
                val h = highs[i]
                val l = lows[i]
                val o = opens[i]
                val c = closes[i]
                val range = h - l
                val buyRatio = if (range > EPS) {
                    val clvRatio = ((c - l) / range).coerceIn(0.0, 1.0)
                    val bodyRatio = (0.5 + 0.5 * ((c - o) / range)).coerceIn(0.0, 1.0)
                    (0.65 * clvRatio + 0.35 * bodyRatio).coerceIn(0.0, 1.0)
                } else {
                    val refPrice = if (i > 0) closes[i - 1] else o
                    when {
                        c > refPrice + EPS -> 0.75
                        c < refPrice - EPS -> 0.25
                        else -> 0.50
                    }
                }
                val bVol = (v * buyRatio).coerceIn(0.0, v)
                buyVols[i] = bVol
                sellVols[i] = (v - bVol).coerceAtLeast(0.0)
            }
        }

        // ---------------------------------------------------------------------
        // 2. Buy vs Sell Dominance (20-bar Institutional + 5-bar Micro Blend)
        // ---------------------------------------------------------------------
        var buy20 = 0.0
        var sell20 = 0.0
        for (i in start20 until n) {
            buy20 += buyVols[i]
            sell20 += sellVols[i]
        }
        val total20 = buy20 + sell20

        val start5 = max(0, n - 5)
        var buy5 = 0.0
        var sell5 = 0.0
        for (i in start5 until n) {
            buy5 += buyVols[i]
            sell5 += sellVols[i]
        }
        val total5 = buy5 + sell5

        val pct20 = if (total20 > EPS) ((buy20 / total20) * 100.0).coerceIn(0.0, 100.0) else 50.0
        val pct5 = if (total5 > EPS) ((buy5 / total5) * 100.0).coerceIn(0.0, 100.0) else pct20
        val buyPct = safeFinite((0.70 * pct20 + 0.30 * pct5).coerceIn(0.0, 100.0), 50.0)
        val sellPct = safeFinite((100.0 - buyPct).coerceIn(0.0, 100.0), 50.0)
        val netDeltaPct = safeFinite((buyPct - sellPct).coerceIn(-100.0, 100.0), 0.0)

        val dominanceSide: VolumeDominanceSide
        val dominanceVerdictVi: String
        when {
            buyPct >= 60.0 -> {
                dominanceSide = VolumeDominanceSide.BUYERS
                dominanceVerdictVi = "Phe Mua áp đảo mạnh (${fmt1(buyPct)}% vs ${fmt1(sellPct)}%)"
            }
            sellPct >= 60.0 -> {
                dominanceSide = VolumeDominanceSide.SELLERS
                dominanceVerdictVi = "Phe Bán xả áp đảo mạnh (${fmt1(sellPct)}% vs ${fmt1(buyPct)}%)"
            }
            buyPct >= 53.5 -> {
                dominanceSide = VolumeDominanceSide.BUYERS
                dominanceVerdictVi = "Phe Mua đang chiếm ưu thế (${fmt1(buyPct)}%)"
            }
            sellPct >= 53.5 -> {
                dominanceSide = VolumeDominanceSide.SELLERS
                dominanceVerdictVi = "Phe Bán đang chiếm ưu thế (${fmt1(sellPct)}%)"
            }
            else -> {
                dominanceSide = VolumeDominanceSide.BALANCED
                dominanceVerdictVi = "Mua – Bán đang giằng co cân bằng"
            }
        }

        // ---------------------------------------------------------------------
        // 3. Money Flow (CMF-20, MFI-14, CVD Slope, OBV Divergence, VWAP Bias)
        // ---------------------------------------------------------------------
        var adSum20 = 0.0
        var volSum20 = 0.0
        for (i in start20 until n) {
            val h = highs[i]
            val l = lows[i]
            val c = closes[i]
            val v = vols[i]
            val range = h - l
            val mfMult = if (range > EPS) {
                (((c - l) - (h - c)) / range).coerceIn(-1.0, 1.0)
            } else {
                0.0
            }
            adSum20 += mfMult * v
            volSum20 += v
        }
        val cmf20 = safeFinite(
            if (volSum20 > EPS) (adSum20 / volSum20).coerceIn(-1.0, 1.0) else 0.0,
            0.0
        )

        val typicalPrices = DoubleArray(n) { i ->
            closes[i] + ((highs[i] - closes[i]) + (lows[i] - closes[i])) / 3.0
        }
        var posMf = 0.0
        var negMf = 0.0
        val mfiStart = max(1, n - 14)
        for (i in mfiStart until n) {
            val tpCurr = typicalPrices[i]
            val tpPrev = typicalPrices[i - 1]
            val rmf = tpCurr * vols[i]
            if (!rmf.isFinite() || rmf <= 0.0) continue
            if (tpCurr > tpPrev + EPS) {
                posMf += rmf
            } else if (tpCurr < tpPrev - EPS) {
                negMf += rmf
            }
        }
        val mfTotal = posMf + negMf
        val mfi14 = safeFinite(
            if (mfTotal <= EPS) 50.0 else ((posMf / mfTotal) * 100.0).coerceIn(0.0, 100.0),
            50.0
        )

        val start10 = max(0, n - 10)
        var buy10 = 0.0
        var sell10 = 0.0
        for (i in start10 until n) {
            buy10 += buyVols[i]
            sell10 += sellVols[i]
        }
        val vol10 = buy10 + sell10
        val cvdSlopePct = safeFinite(
            if (vol10 > EPS) (((buy10 - sell10) / vol10) * 100.0).coerceIn(-100.0, 100.0) else 0.0,
            0.0
        )

        val currentPrice = snap.currentPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: (if (n > 0) closes[n - 1] else 0.0)
        val atr = snap.atrVal.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val vwapVal = snap.vwapVal.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        val priceChg10 = if (n >= 2) {
            val refIdx = max(0, (n - 1) - 10)
            closes[n - 1] - closes[refIdx]
        } else {
            0.0
        }

        val obvTrendVi = when {
            n >= 2 && priceChg10 < -0.15 * atr && (cmf20 > 0.06 || cvdSlopePct > 8.0) ->
                "Phân kỳ Dương (Hấp thụ lực bán / Gom ngầm)"
            n >= 2 && priceChg10 > 0.15 * atr && (cmf20 < -0.06 || cvdSlopePct < -8.0) ->
                "Phân kỳ Âm (Lực mua suy yếu / Xả ngầm)"
            cvdSlopePct >= 7.0 ->
                "OBV/CVD dốc lên (Dòng tiền bơm vào)"
            cvdSlopePct <= -7.0 ->
                "OBV/CVD dốc xuống (Dòng tiền rút ra)"
            else ->
                "OBV/CVD đi ngang tích lũy"
        }

        val vwapFlowBiasVi = when {
            vwapVal > 0.0 && currentPrice > vwapVal + 0.15 * atr ->
                "Trên VWAP (Dòng tiền định chế nâng đỡ)"
            vwapVal > 0.0 && currentPrice < vwapVal - 0.15 * atr ->
                "Dưới VWAP (Áp lực cung đè giá)"
            else ->
                "Dao động sát trục cân bằng VWAP"
        }

        val isMarkupInflow = cmf20 >= 0.08 && cvdSlopePct >= 6.0 && (vwapVal <= 0.0 || currentPrice >= vwapVal)
        val isMarkdownOutflow = cmf20 <= -0.08 && cvdSlopePct <= -6.0 && (vwapVal <= 0.0 || currentPrice <= vwapVal)
        val isAccumulation = (cmf20 >= 0.05 && cvdSlopePct > -6.0) ||
            (cvdSlopePct >= 6.0 && cmf20 > -0.05 && mfi14 < 55.0)
        val isDistribution = (cmf20 <= -0.05 && cvdSlopePct < 6.0) ||
            (cvdSlopePct <= -6.0 && cmf20 < 0.05 && mfi14 > 45.0)

        val moneyFlowPhaseVi = when {
            isMarkupInflow -> "Đẩy giá dòng tiền vào (Markup Inflow)"
            isMarkdownOutflow -> "Xả hàng dòng tiền rút (Markdown Outflow)"
            isAccumulation -> "Tích lũy gom hàng (Smart Money Accumulation)"
            isDistribution -> "Phân phối xả ngầm (Distribution)"
            else -> "Luân chuyển trung tính / Chờ đột biến dòng tiền"
        }

        val flowSourceVi = if (isRealTakerFlow) {
            "Taker Orderflow thực"
        } else {
            "Áp lực nến OHLCV"
        }
        val moneyFlowSummaryVi = "$moneyFlowPhaseVi — CMF(20) ${fmtSigned2(cmf20)}, MFI(14) ${fmt1(mfi14)}/100, " +
            "xung lượng CVD ${fmtSigned1(cvdSlopePct)}% ($flowSourceVi). $obvTrendVi; $vwapFlowBiasVi."

        // ---------------------------------------------------------------------
        // 4. Liquidity Depth, Slippage Risk & ICT Liquidity Pools
        // ---------------------------------------------------------------------
        val rvol = safeFinite(snap.rvolVal.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0, 1.0)
        val atrPct = safeFinite(
            if (currentPrice > EPS) (atr / currentPrice) * 100.0 else 0.0,
            0.0
        ).coerceAtLeast(0.0)

        val cleanInputQuoteVol = quoteVolume24hUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val effQuoteVol24h = if (cleanInputQuoteVol > 0.0) {
            cleanInputQuoteVol
        } else if (!isLotUnit && n > 0) {
            val start24 = max(0, n - 24)
            var sumQuote = 0.0
            for (i in start24 until n) {
                val barUsd = vols[i] * closes[i]
                if (barUsd.isFinite() && barUsd > 0.0) {
                    sumQuote += barUsd
                }
            }
            safeFinite(sumQuote, 0.0)
        } else {
            0.0
        }

        val upperSym = symbol.trim().uppercase(Locale.US)
        val baseTier: String
        val baseSlippage: String
        if (isLotUnit) {
            val isMajorMt5 = upperSym in MAJOR_MT5_INSTRUMENTS ||
                upperSym.contains("XAU") ||
                upperSym.contains("US30") ||
                upperSym.contains("NAS100") ||
                upperSym.contains("SPX500")
            when {
                isMajorMt5 && rvol >= 0.75 -> {
                    baseTier = "Thanh khoản Liên Ngân Hàng / Sâu"
                    baseSlippage = "Độ trượt giá thấp (Spread ổn định)"
                }
                rvol < 0.65 -> {
                    baseTier = "Phiên trầm lắng (RVOL thấp)"
                    baseSlippage = "Lưu ý giãn Spread ngoài phiên chính"
                }
                else -> {
                    baseTier = "Thanh khoản Tiêu chuẩn"
                    baseSlippage = "Khớp lệnh ổn định"
                }
            }
        } else {
            when {
                effQuoteVol24h >= 300_000_000.0 || (effQuoteVol24h <= 0.0 && rvol >= 1.3) -> {
                    baseTier = "Thanh khoản Cực Sâu (Tổ chức)"
                    baseSlippage = "Trượt giá (Slippage) rất thấp"
                }
                effQuoteVol24h >= 50_000_000.0 -> {
                    baseTier = "Thanh khoản Dồi Dào"
                    baseSlippage = "Trượt giá thấp — Khớp lệnh mượt"
                }
                effQuoteVol24h >= 10_000_000.0 || effQuoteVol24h <= 0.0 -> {
                    baseTier = "Thanh khoản Tiêu Chuẩn"
                    baseSlippage = "Trượt giá vừa phải"
                }
                else -> {
                    baseTier = "Thanh khoản Mỏng (Cảnh báo râu nến)"
                    baseSlippage = "Rủi ro trượt giá cao khi vào volume lớn"
                }
            }
        }

        val liquidityTierVi = if (rvol >= 1.8) {
            "$baseTier • Đột biến Volume (${fmt2(rvol)}x)"
        } else {
            baseTier
        }
        val slippageRiskVi = if (rvol < 0.60) {
            "$baseSlippage • Volume hiện tại thấp hơn trung bình (${fmt2(rvol)}x)"
        } else {
            baseSlippage
        }

        val ict = snap.ict
        val bslPrice = when {
            ict.eqhPrice.isFinite() && ict.eqhPrice > 0.0 -> ict.eqhPrice
            ict.dealingHigh.isFinite() && ict.dealingHigh > 0.0 -> ict.dealingHigh
            snap.swingHigh.isFinite() && snap.swingHigh > 0.0 -> snap.swingHigh
            else -> 0.0
        }
        val sslPrice = when {
            ict.eqlPrice.isFinite() && ict.eqlPrice > 0.0 -> ict.eqlPrice
            ict.dealingLow.isFinite() && ict.dealingLow > 0.0 -> ict.dealingLow
            snap.swingLow.isFinite() && snap.swingLow > 0.0 -> snap.swingLow
            else -> 0.0
        }
        val bslLabel = if (ict.eqhPrice.isFinite() && ict.eqhPrice > 0.0) "BSL/EQH" else "BSL Đỉnh"
        val sslLabel = if (ict.eqlPrice.isFinite() && ict.eqlPrice > 0.0) "SSL/EQL" else "SSL Đáy"

        val sweepEvent = ict.liquidityEvent.trim().uppercase(Locale.US)
        val sweepDesc = when {
            sweepEvent == "SSL_SWEEP" -> {
                val wPrice = ict.sweepWickPrice.takeIf { it.isFinite() && it > 0.0 } ?: sslPrice
                if (wPrice > 0.0) {
                    "Vừa quét thanh khoản đáy SSL @ ${PriceFormatter.formatSmartPrice(wPrice)}"
                } else {
                    "Vừa quét thanh khoản đáy SSL"
                }
            }
            sweepEvent == "BSL_SWEEP" -> {
                val wPrice = ict.sweepWickPrice.takeIf { it.isFinite() && it > 0.0 } ?: bslPrice
                if (wPrice > 0.0) {
                    "Vừa quét thanh khoản đỉnh BSL @ ${PriceFormatter.formatSmartPrice(wPrice)}"
                } else {
                    "Vừa quét thanh khoản đỉnh BSL"
                }
            }
            sweepEvent.isNotEmpty() && sweepEvent != "NONE" ->
                ict.liquidityEventLabel.ifBlank { "Vừa quét thanh khoản biên độ" }
            else -> ""
        }

        val poolLevelsText = when {
            bslPrice > 0.0 && sslPrice > 0.0 ->
                "$bslLabel ${PriceFormatter.formatSmartPrice(bslPrice)} | $sslLabel ${PriceFormatter.formatSmartPrice(sslPrice)}"
            bslPrice > 0.0 ->
                "$bslLabel ${PriceFormatter.formatSmartPrice(bslPrice)}"
            sslPrice > 0.0 ->
                "$sslLabel ${PriceFormatter.formatSmartPrice(sslPrice)}"
            else -> ""
        }

        val dolText = if (ict.dolPrice.isFinite() && ict.dolPrice > 0.0) {
            val dLabel = ict.dolLabel.ifBlank { "DOL" }
            "Hút về $dLabel (${PriceFormatter.formatSmartPrice(ict.dolPrice)})"
        } else {
            ""
        }

        val liquidityPoolVi = when {
            sweepDesc.isNotEmpty() && poolLevelsText.isNotEmpty() -> "$sweepDesc • $poolLevelsText"
            sweepDesc.isNotEmpty() -> sweepDesc
            poolLevelsText.isNotEmpty() && dolText.isNotEmpty() -> "$poolLevelsText • $dolText"
            poolLevelsText.isNotEmpty() -> poolLevelsText
            else -> "Chưa có bể thanh khoản gần"
        }

        val vol24Prefix = if (!isLotUnit && effQuoteVol24h > 0.0) {
            "KL 24h ~\$${PriceFormatter.formatCompactUsd(effQuoteVol24h)}, "
        } else {
            ""
        }
        val sweepOrDolSentence = when {
            sweepDesc.isNotEmpty() && dolText.isNotEmpty() -> "$sweepDesc; $dolText."
            sweepDesc.isNotEmpty() -> "$sweepDesc."
            dolText.isNotEmpty() -> "$dolText."
            poolLevelsText.isNotEmpty() -> "Bể thanh khoản hai đầu: $poolLevelsText."
            else -> "Chưa ghi nhận cú quét râu thanh khoản đột biến."
        }
        val liquiditySummaryVi = "$liquidityTierVi (${vol24Prefix}RVOL ${fmt2(rvol)}x, biên độ ATR ${fmt2(atrPct)}%). " +
            "$slippageRiskVi. $sweepOrDolSentence"

        return VolumeFlowAnalysis(
            buyVolumePct = buyPct,
            sellVolumePct = sellPct,
            netDeltaPct = netDeltaPct,
            dominanceSide = dominanceSide,
            dominanceVerdictVi = dominanceVerdictVi,
            isRealTakerFlow = isRealTakerFlow,
            recentBuyVolume = safeFinite(buy20, 0.0),
            recentSellVolume = safeFinite(sell20, 0.0),
            cmf20 = cmf20,
            mfi14 = mfi14,
            cvdSlopePct = cvdSlopePct,
            obvTrendVi = obvTrendVi,
            vwapFlowBiasVi = vwapFlowBiasVi,
            moneyFlowPhaseVi = moneyFlowPhaseVi,
            moneyFlowSummaryVi = moneyFlowSummaryVi,
            rvol = rvol,
            quoteVolume24hUsd = safeFinite(effQuoteVol24h, 0.0),
            atrPct = atrPct,
            liquidityTierVi = liquidityTierVi,
            slippageRiskVi = slippageRiskVi,
            liquidityPoolVi = liquidityPoolVi,
            liquiditySummaryVi = liquiditySummaryVi
        )
    }

    private fun safeFinite(value: Double, fallback: Double): Double =
        if (value.isFinite()) value else fallback

    private fun fmt1(value: Double): String =
        String.format(Locale.US, "%.1f", safeFinite(value, 0.0))

    private fun fmt2(value: Double): String =
        String.format(Locale.US, "%.2f", safeFinite(value, 0.0))

    private fun fmtSigned1(value: Double): String {
        val v = safeFinite(value, 0.0)
        return if (v >= 0.0) String.format(Locale.US, "+%.1f", v) else String.format(Locale.US, "%.1f", v)
    }

    private fun fmtSigned2(value: Double): String {
        val v = safeFinite(value, 0.0)
        return if (v >= 0.0) String.format(Locale.US, "+%.2f", v) else String.format(Locale.US, "%.2f", v)
    }
}
