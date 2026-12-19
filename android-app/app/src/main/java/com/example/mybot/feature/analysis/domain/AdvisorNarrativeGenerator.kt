package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Generates the 4 plain-language Vietnamese narrative chapters for AI Quant Advisor
 * with 100% parity to `advisor_narrative.js`:
 * 1. Xu hướng thực tế, các mốc cản & bức tranh dòng tiền (EMA / VWAP / RVOL / ICT)
 * 2. Các cản đã phá, vùng chờ hồi & cách chia vốn 2 nhịp (55% / 45%)
 * 3. Phân tích & so sánh 3 mốc TP1 / TP2 / TP3 theo đúng USD / USDT
 * 4. 3 kịch bản xử lý thực tế sau khi vào lệnh
 */
object AdvisorNarrativeGenerator {

    private data class TpRecommendation(
        val tier: Int,
        val summaryText: String
    )

    private fun absPctDiff(a: Double, b: Double): Double {
        if (!a.isFinite() || !b.isFinite() || a <= 0.0 || b <= 0.0) return 0.0
        return abs(((a - b) / b) * 100.0)
    }

    private fun formatQty(amount: Double, isLotUnit: Boolean): String {
        if (!amount.isFinite() || amount <= 0.0) return "0"
        if (isLotUnit) return String.format(Locale.US, "%.2f", amount)
        return when {
            amount >= 100.0 -> String.format(Locale.US, "%.1f", amount)
            amount >= 1.0 -> String.format(Locale.US, "%.3f", amount)
            amount >= 0.01 -> String.format(Locale.US, "%.4f", amount)
            else -> String.format(Locale.US, "%.5f", amount)
        }
    }

    private fun evaluateBestTpChoice(rec: TradeRecommendation, quoteUnit: String): TpRecommendation {
        val tp1Str = PriceFormatter.formatSmartPrice(rec.tp1Price)
        val tp2Str = PriceFormatter.formatSmartPrice(rec.tp2Price)
        val tp3Str = PriceFormatter.formatSmartPrice(rec.tp3Price)
        val p1 = PriceFormatter.formatUsdt(rec.expectedProfitTp1)
        val p2 = PriceFormatter.formatUsdt(rec.expectedProfitTp2)
        val p3 = PriceFormatter.formatUsdt(rec.expectedProfitTp3)

        if (rec.isSpotDowntrend) {
            return TpRecommendation(
                tier = 1,
                summaryText = "💡 Khuyên chọn cho kèo này: Ưu tiên đứng ngoài hoặc chỉ đặt mục tiêu ngắn tại TP1 ($tp1Str • +$p1 $quoteUnit) — " +
                    "Vì xu hướng chung đang đi xuống trong khi chế độ Giao Ngay (Spot) chỉ có chiều Mua lên, các nhịp tăng lúc này chủ yếu là nhịp hồi ngắn. " +
                    "Nếu bạn gom thăm dò ở vùng giá thấp thì nên chọn TP1 để thu tiền về nhanh ngay khi giá vừa nảy lên, không nên kỳ vọng gồng xa."
            )
        }

        if (rec.isOverextended || rec.adx < 20.0 || rec.confluenceScore < 60) {
            val reasonPhrase = when {
                rec.isOverextended -> "giá vừa chạy một mạch khá căng nên dễ có nhịp rung lắc giật ngược"
                rec.adx < 20.0 -> "lực sóng hiện tại còn yếu và thiên về đi ngang giằng co"
                else -> "độ đồng thuận của xu hướng mới ở mức trung bình"
            }
            return TpRecommendation(
                tier = 1,
                summaryText = "💡 Khuyên chọn cho kèo này: Nên ưu tiên mốc an toàn TP1 ($tp1Str • lãi dự kiến +$p1 $quoteUnit) — " +
                    "Do hiện tại $reasonPhrase, giá sẽ khó chạy thẳng một mạch quá xa ngay lập tức. " +
                    "Chọn TP1 giúp bạn có xác suất chạm đích cao nhất, lấy tiền lãi bỏ túi an toàn trước khi thị trường quay lại giằng co."
            )
        }

        if (rec.confluenceScore >= 78 && rec.adx >= 28.0 && rec.rvol >= 1.15 && !rec.isOverextended) {
            return TpRecommendation(
                tier = 3,
                summaryText = "💡 Khuyên chọn cho kèo này: Tự tin hướng tới TP2 ($tp2Str • +$p2 $quoteUnit) và nuôi phần lệnh cuối lên tận TP3 ($tp3Str • +$p3 $quoteUnit) — " +
                    "Hiện tại con sóng đang hội tụ lực đẩy rất mạnh, dòng tiền giao dịch đổ vào sôi động và giá chưa bị quá nóng. " +
                    "Đây là thời điểm lý tưởng để bạn kiên nhẫn giữ lệnh ăn trọn con sóng dài thay vì chốt non quá sớm ở TP1."
            )
        }

        return TpRecommendation(
            tier = 2,
            summaryText = "💡 Khuyên chọn cho kèo này: Nên chọn mốc tiêu chuẩn TP2 ($tp2Str • lãi dự kiến +$p2 $quoteUnit) — " +
                "Xu hướng hiện tại đã hình thành rõ hướng đi với lực đẩy ổn định. Nếu bạn chốt hết ngay ở TP1 (+$p1 $quoteUnit) thì khá tiếc vì bỏ lỡ phần thân sóng chính, " +
                "còn TP3 cần đợi lâu hơn. TP2 chính là điểm cân bằng tối ưu nhất giữa số tiền lãi thu về và xác suất giá chạm đích."
        )
    }

    fun generate(rec: TradeRecommendation, livePrice: Double = rec.currentPrice): AdvisorNarrative {
        val price = if (livePrice.isFinite() && livePrice > 0.0) livePrice else rec.currentPrice
        val sym = rec.symbol.ifBlank { "--" }
        val quoteUnit = rec.quoteCurrency.ifBlank { if (rec.isLotUnit) "USD" else "USDT" }
        val baseCoin = if (rec.isLotUnit) "Lot" else sym.substringBefore("/")
        val tfLabel = rec.timeframe.ifBlank { "4h" }.uppercase(Locale.US)
        val isSpot = rec.marketMode == MarketMode.SPOT
        val isLong = rec.recommendedSide == TradeSide.LONG
        val isSpotDown = rec.isSpotDowntrend
        val isOverext = rec.isOverextended

        val ema21 = if (rec.ema21 > 0.0) rec.ema21 else price
        val ema50 = if (rec.ema50 > 0.0) rec.ema50 else price
        val ema200 = if (rec.ema200 > 0.0) rec.ema200 else price
        val stLine = if (rec.supertrendLine > 0.0) rec.supertrendLine else price
        val vwap = if (rec.vwap > 0.0) rec.vwap else price
        val swingHigh = if (rec.swingHigh > 0.0) rec.swingHigh else price * 1.02
        val swingLow = if (rec.swingLow > 0.0) rec.swingLow else price * 0.98
        val atr = if (rec.atr > 0.0) rec.atr else price * 0.01

        val priceStr = PriceFormatter.formatSmartPrice(price)
        val ema21Str = PriceFormatter.formatSmartPrice(ema21)
        val ema50Str = PriceFormatter.formatSmartPrice(ema50)
        val ema200Str = PriceFormatter.formatSmartPrice(ema200)
        val stLineStr = PriceFormatter.formatSmartPrice(stLine)
        val vwapStr = PriceFormatter.formatSmartPrice(vwap)
        val swingHighStr = PriceFormatter.formatSmartPrice(swingHigh)
        val swingLowStr = PriceFormatter.formatSmartPrice(swingLow)
        val pullbackStr = PriceFormatter.formatSmartPrice(rec.pullbackEntry)
        val deepPullbackStr = PriceFormatter.formatSmartPrice(rec.deepPullbackEntry)
        val slStr = PriceFormatter.formatSmartPrice(rec.stopLoss)
        val tp1Str = PriceFormatter.formatSmartPrice(rec.tp1Price)
        val tp2Str = PriceFormatter.formatSmartPrice(rec.tp2Price)
        val tp3Str = PriceFormatter.formatSmartPrice(rec.tp3Price)

        val p1Str = PriceFormatter.formatUsdt(rec.expectedProfitTp1)
        val p2Str = PriceFormatter.formatUsdt(rec.expectedProfitTp2)
        val p3Str = PriceFormatter.formatUsdt(rec.expectedProfitTp3)
        val maxLossStr = PriceFormatter.formatUsdt(rec.maxLossUsd)

        val totalAmtStr = formatQty(rec.suggestedAmount, rec.isLotUnit)
        val firstHalfAmt = formatQty(rec.suggestedAmount * 0.55, rec.isLotUnit)
        val secondHalfAmt = formatQty(rec.suggestedAmount * 0.45, rec.isLotUnit)
        val totalMarginStr = PriceFormatter.formatUsdt(rec.marginRequired)
        val firstHalfMargin = PriceFormatter.formatUsdt(rec.marginRequired * 0.55)
        val secondHalfMargin = PriceFormatter.formatUsdt(rec.marginRequired * 0.45)

        val tpChoice = evaluateBestTpChoice(rec, quoteUnit)

        // =====================================================================
        // CHAPTER 1: XU HƯỚNG THỰC TẾ & BỨC TRANH DÒNG TIỀN
        // =====================================================================
        val actionVerb = when {
            isSpot -> "gom MUA tích sản (Spot)"
            isLong -> "vào lệnh MUA (LONG)"
            else -> "vào lệnh BÁN KHỐNG (SHORT)"
        }

        val brokenBarrierDesc = if (isLong) {
            when {
                price >= stLine && price >= ema21 ->
                    "đã phá và vượt lên trên mốc cản xu hướng ngắn hạn $stLineStr cùng vùng giá trung bình $ema21Str"
                price >= ema200 ->
                    "đang giữ vững trên nền hỗ trợ dài hạn $ema200Str và kiểm định lại ngưỡng cản ngắn hạn $ema21Str"
                else ->
                    "đang trong nhịp hồi phục từ vùng đáy gần nhất $swingLowStr hướng lên thử thách mốc cản $ema21Str"
            }
        } else {
            if (price <= stLine && price <= ema21) {
                "đã phá thủng xuống dưới mốc hỗ trợ xu hướng $stLineStr và bị vùng cản ngắn hạn $ema21Str đè xuống"
            } else {
                "đang chịu áp lực bán ép xuống từ vùng đỉnh cản gần nhất $swingHighStr và nền giá dài hạn $ema200Str"
            }
        }

        val waitWaveDesc = when {
            isSpotDown ->
                "kiên nhẫn đứng ngoài giữ tiền mặt ($quoteUnit), hoặc nếu bắt đáy thăm dò thì phải đợi giá rũ sâu về vùng hỗ trợ cứng $pullbackStr ~ $deepPullbackStr"
            isOverext ->
                "không vào lệnh đuổi ngay ở giá hiện tại vì giá vừa chạy quá căng, mà cần đợi giá điều chỉnh hồi về nhịp $pullbackStr (hoặc sâu hơn tại $deepPullbackStr)"
            else ->
                "canh nhịp giá lùi nhẹ về vùng đón tối ưu $pullbackStr (hoặc chia vốn vào trước ~55% quanh $priceStr và treo 45% còn lại ở $pullbackStr)"
        }

        val targetTpSummary = when (tpChoice.tier) {
            1 -> "mốc chốt lời an toàn TP1 ($tp1Str • +$p1Str $quoteUnit)"
            3 -> "mốc chốt lời chuẩn TP2 ($tp2Str) và nuôi sóng lớn tới TP3 ($tp3Str • +$p3Str $quoteUnit)"
            else -> "mốc chốt lời chuẩn TP2 ($tp2Str • +$p2Str $quoteUnit)"
        }

        val leadParagraph = "📌 Tóm tắt 30 giây ($sym • Khung $tfLabel): Hiện tại giá đang ở $priceStr $quoteUnit, $brokenBarrierDesc. " +
            "Theo kịch bản an toàn nhất, bạn $waitWaveDesc để $actionVerb, đặt mốc cắt lỗ bảo hiểm tại $slStr (-${rec.slPct}%) và hướng tới $targetTpSummary."

        val rangeSpan = max(1e-9, swingHigh - swingLow)
        val rangePosPct = (((price - swingLow) / rangeSpan) * 100.0).roundToInt().coerceIn(0, 100)
        val distToHighPct = String.format(Locale.US, "%.2f", absPctDiff(swingHigh, price))
        val distToLowPct = String.format(Locale.US, "%.2f", absPctDiff(price, swingLow))

        val diTotal = max(0.01, rec.plusDi + rec.minusDi)
        val buyForcePct = ((rec.plusDi / diTotal) * 100.0).roundToInt().coerceIn(0, 100)
        val sellForcePct = 100 - buyForcePct

        val barrierStory = if (isLong) {
            when {
                price > ema21 && ema21 >= ema50 && ema50 >= ema200 ->
                    "Giá hiện tại ($priceStr) đã vượt lên trên cả 3 tầng cản quan trọng: ngắn hạn ($ema21Str), trung hạn ($ema50Str) và trục dài hạn ($ema200Str). " +
                        "Các trần cản trước đây đã chuyển thành tầng sàn đỡ nâng giá đi lên; rào cản đỉnh gần nhất phía trước nằm tại $swingHighStr (cách khoảng $distToHighPct%)."
                price >= ema200 ->
                    "Về bức tranh lớn, giá ($priceStr) vẫn đứng vững trên trục dài hạn $ema200Str nên xu hướng gốc nghiêng về chiều Tăng, " +
                        "ngắn hạn đang kiểm định vùng cân bằng $ema21Str ~ $ema50Str giữa đáy hỗ trợ $swingLowStr (cách $distToLowPct%) và đỉnh cản $swingHighStr (vị trí $rangePosPct% biên độ)."
                else ->
                    "Hiện tại giá ($priceStr) vẫn nằm dưới mốc dài hạn $ema200Str nên vùng $ema50Str ~ $ema200Str phía trên vẫn là bức tường cản dày; " +
                        "nhịp tăng hiện tại mang tính hồi phục từ vùng đáy $swingLowStr (mức $rangePosPct% trong biên độ $swingLowStr ~ $swingHighStr)."
            }
        } else {
            if (price < ema21 && ema21 <= ema50 && ema50 <= ema200) {
                "Giá hiện tại ($priceStr) đã đánh mất toàn bộ cả 3 tầng đỡ: thủng mốc dài hạn ($ema200Str), mốc trung hạn ($ema50Str) và đường cản ngắn hạn ($ema21Str). " +
                    "Mỗi nhịp nảy lên vùng $ema21Str ~ $stLineStr đều dễ bị lực bán dội xuống kiểm tra lại đáy gần nhất $swingLowStr (cách khoảng $distToLowPct%)."
            } else {
                "Giá hiện tại ($priceStr) đang chịu sức ép đi xuống sau khi không vượt qua được vùng đỉnh cản $swingHighStr (cách phía trên $distToHighPct%). " +
                    "Ngưỡng cản động Supertrend tại $stLineStr cùng vùng $ema21Str ~ $ema50Str đang đóng vai trò trần ép giá lùi về đáy hỗ trợ $swingLowStr."
            }
        }

        val adxStr = String.format(Locale.US, "%.1f", rec.adx)
        val rvolStr = String.format(Locale.US, "%.2f", rec.rvol)
        val rsiStr = String.format(Locale.US, "%.1f", rec.rsi)

        val waveStrengthText = when {
            rec.adx >= 28.0 -> "đang chạy rất khỏe và dứt khoát (cường độ ADX $adxStr điểm)"
            rec.adx >= 21.0 -> "đã hình thành hướng đi rõ ràng và ổn định (cường độ ADX $adxStr điểm)"
            else -> "còn yếu và thiên về đi ngang tích lũy giằng co (cường độ ADX chỉ $adxStr điểm)"
        }

        val volumePlainText = when {
            rec.rvol >= 1.25 -> "dòng tiền thực tế đang đổ vào rất mạnh (cao gấp $rvolStr lần trung bình)"
            rec.rvol >= 0.85 -> "lượng tiền giao dịch ở mức ổn định ($rvolStr lần trung bình)"
            else -> "khối lượng giao dịch khá mỏng và trầm lắng (chỉ bằng $rvolStr lần trung bình)"
        }

        val heatPlainText = when {
            isOverext -> "⚠️ Cảnh báo độ nóng: Giá vừa chạy quá nhanh trong thời gian ngắn (RSI $rsiStr), dễ có nhịp co giật hồi ngược trước khi đi tiếp."
            rec.rsi > 65.0 -> "Sức mua đang hưng phấn (RSI $rsiStr/100), còn đà nhưng nên ưu tiên đón nhịp lùi nhẹ thay vì mua đuổi giá cao."
            rec.rsi < 35.0 -> "Lực bán vừa ép giá xuống vùng thấp (RSI $rsiStr/100), dễ xuất hiện các nhịp nảy hồi kỹ thuật ngắn hạn."
            else -> "Độ nóng của giá ở mức rất cân bằng (RSI $rsiStr/100), dư địa chạy tiếp theo xu hướng vẫn còn rộng."
        }

        val ict = rec.ict
        val ictEqStr = PriceFormatter.formatSmartPrice(if (ict.equilibrium50 > 0.0) ict.equilibrium50 else (swingLow + swingHigh) / 2.0)
        val ictDrPctInt = ict.dealingRangePct.roundToInt().coerceIn(0, 100)
        val ictZonePlain = when (ict.priceZone.uppercase(Locale.US)) {
            "DISCOUNT" -> "vùng giá rẻ chiết khấu (Discount — mức $ictDrPctInt% < 50% biên độ, dưới trục EQ $ictEqStr), thuận lợi để dòng tiền lớn gom Mua"
            "PREMIUM" -> "vùng giá đắt (Premium — mức $ictDrPctInt% > 50% biên độ, trên trục EQ $ictEqStr), nơi tổ chức thường chốt lời hoặc canh Bán"
            else -> "vùng cân bằng giữa sóng (Equilibrium ~50% quanh mốc $ictEqStr)"
        }
        val ictSweepPlain = when (ict.liquidityEvent) {
            "SSL_SWEEP" -> "Vừa xuất hiện cú quét râu săn cắt lỗ đáy (SSL Liquidity Sweep) gom thanh khoản phe Bán muộn"
            "BSL_SWEEP" -> "Vừa xuất hiện cú quét râu săn cắt lỗ đỉnh (BSL Liquidity Sweep) gom thanh khoản phe Mua đuổi"
            else -> "Chưa có cú quét râu săn cắt lỗ đột biến mới ở hai đầu biên độ"
        }
        val ictDolPrice = if (ict.dolPrice > 0.0) ict.dolPrice else if (isLong) swingHigh else swingLow
        val ictDolStr = PriceFormatter.formatSmartPrice(ictDolPrice)
        val ictDolLabel = ict.dolLabel.ifBlank { if (isLong) "bể thanh khoản đỉnh cũ (BSL)" else "bể thanh khoản đáy cũ (SSL)" }

        val trendTag = when {
            isSpotDown -> "Xu hướng giảm (Cẩn trọng Spot)"
            isLong -> "Phe Mua thắng thế ($buyForcePct%)"
            else -> "Phe Bán thắng thế ($sellForcePct%)"
        }

        val vf = rec.volumeFlow
        val volumeFlowLine = if (vf.moneyFlowSummaryVi.isNotBlank()) {
            "• Áp lực Mua/Bán, Dòng tiền & Thanh khoản: ${vf.dominanceVerdictVi} — ${vf.moneyFlowSummaryVi} Thanh khoản: ${vf.liquidityTierVi} (${vf.liquidityPoolVi})."
        } else {
            ""
        }
        val mtf = rec.mtf
        val mtfLine = if (mtf.snapshots.isNotEmpty()) {
            "• Đa khung thời gian (MTF • ${mtf.entryStyleVi}): ${mtf.alignmentLabelVi}. ${mtf.summaryVi}"
        } else {
            ""
        }
        val pb = rec.playbook
        val playbookLine = if (pb.summaryVi.isNotBlank()) {
            val srDetail = if (pb.hardSupport > 0.0 && pb.hardResistance > 0.0) {
                " Cản cứng: hỗ trợ ${PriceFormatter.formatSmartPrice(pb.hardSupport)} / kháng cự ${PriceFormatter.formatSmartPrice(pb.hardResistance)}."
            } else {
                ""
            }
            "• Cấu trúc & Price Action chuẩn Playbook (${pb.tradingStyleLabelVi}): ${pb.summaryVi}.$srDetail"
        } else {
            ""
        }

        val trendBody = buildString {
            appendLine(leadParagraph)
            appendLine()
            appendLine("• Vị trí giá & các mốc cản vừa phá / đang gặp: $barrierStory")
            appendLine("• Tương quan lực Mua/Bán & dòng tiền: Phe Mua chiếm $buyForcePct% so với $sellForcePct% của phe Bán; con sóng $waveStrengthText. Đồng thời, $volumePlainText quanh trục dòng tiền lớn VWAP $vwapStr $quoteUnit.")
            if (volumeFlowLine.isNotEmpty()) {
                appendLine(volumeFlowLine)
            }
            if (mtfLine.isNotEmpty()) {
                appendLine(mtfLine)
            }
            if (playbookLine.isNotEmpty()) {
                appendLine(playbookLine)
            }
            for (w in pb.warningsVi) {
                appendLine("• $w")
            }
            appendLine("• Góc nhìn Dòng Tiền Tổ Chức (ICT): Trong cấu trúc Dealing Range $swingLowStr ~ $swingHighStr, giá đang nằm ở $ictZonePlain. $ictSweepPlain, lực hút thanh khoản (DOL) hướng về $ictDolLabel tại $ictDolStr.")
            append("• Dư địa chạy tiếp: $heatPlainText Tổng hợp 5 trụ cột định lượng đạt ${rec.confluenceScore}/100 (Hạng ${rec.signalGrade}), xác suất đi đúng kịch bản ~${rec.winProbability}%.")
        }

        // =====================================================================
        // CHAPTER 2: CÁC CẢN ĐÃ PHÁ & VÙNG CHỜ HỒI / CHIA VỐN
        // =====================================================================
        val pullbackDiffPct = String.format(Locale.US, "%.2f", absPctDiff(price, rec.pullbackEntry))
        val deepDiffPct = String.format(Locale.US, "%.2f", absPctDiff(price, rec.deepPullbackEntry))
        val dirWaitWord = if (isLong) "lùi nhẹ xuống" else "nảy hồi nhẹ lên"
        val dirBounceWord = if (isLong) "chững đà giảm và có lực mua đỡ lại" else "chững đà tăng và bị bán dội xuống trở lại"

        val levelsTag = when {
            isSpotDown -> "Đứng ngoài / Đợi đáy sâu"
            isOverext -> "Bắt buộc đợi hồi về $pullbackStr"
            else -> "Chia 2 nhịp: $priceStr & $pullbackStr"
        }

        val oteA = if (isLong) ict.bullOte62 else ict.bearOte62
        val oteB = if (isLong) ict.bullOte79 else ict.bearOte79
        val ictOteLowStr = PriceFormatter.formatSmartPrice(if (oteA > 0.0 && oteB > 0.0) min(oteA, oteB) else rec.deepPullbackEntry)
        val ictOteHighStr = PriceFormatter.formatSmartPrice(if (oteA > 0.0 && oteB > 0.0) max(oteA, oteB) else rec.pullbackEntry)
        val ictFvgText = when {
            isLong && ict.hasBullFvg -> "vùng trống mất cân bằng Bullish FVG (${PriceFormatter.formatSmartPrice(ict.bullFvgLow)} ~ ${PriceFormatter.formatSmartPrice(ict.bullFvgHigh)})"
            !isLong && ict.hasBearFvg -> "vùng trống mất cân bằng Bearish FVG (${PriceFormatter.formatSmartPrice(ict.bearFvgLow)} ~ ${PriceFormatter.formatSmartPrice(ict.bearFvgHigh)})"
            else -> "vùng đón hồi cân bằng $pullbackStr"
        }

        val levelsBody = if (isSpotDown) {
            buildString {
                appendLine("• Vì sao chưa nên mua ngay lúc này? Chế độ Giao Ngay (Spot) chỉ có lời khi giá tăng, nhưng $sym đang nằm dưới cả mốc trung hạn $ema50Str và dài hạn $ema200Str. Mua vội tại $priceStr rất dễ bị kẹp hàng.")
                appendLine("1️⃣ Lựa chọn 1 — Đợi đáy hỗ trợ cứng $pullbackStr ~ $deepPullbackStr: Đợi giá giảm thêm khoảng $pullbackDiffPct% – $deepDiffPct% và tạo nền vững rồi mới giải ngân thăm dò ($secondHalfAmt $baseCoin ~ $secondHalfMargin $quoteUnit).")
                appendLine("2️⃣ Lựa chọn 2 — Đợi phá cản xác nhận đảo chiều: Chờ giá vượt dứt khoát lên trên Supertrend $stLineStr và EMA50 $ema50Str, hoặc chuyển sang FUTURES để đánh SHORT thuận xu hướng.")
                append("• Mốc hủy kịch bản (Cắt lỗ bảo hiểm): Nếu giá đục thủng $slStr (-${rec.slPct}%) thì thoát ngay để bảo toàn $quoteUnit.")
            }
        } else {
            buildString {
                appendLine("1️⃣ Cách 1 — Đợi nhịp hồi để có giá đẹp nhất (An toàn tối đa): Đợi giá $dirWaitWord nhịp hồi chuẩn tại $pullbackStr (cách $pullbackDiffPct%) hoặc tầng cản sâu $deepPullbackStr (cách $deepDiffPct%). Khi giá chạm vùng này và $dirBounceWord, bấm $actionVerb sẽ có R:R cực tốt.")
                if (isOverext) {
                    appendLine("2️⃣ Cách 2 — Chia vốn rải lệnh (Lưu ý giá đang căng): Không khuyến khích vào lớn ngay tại $priceStr. Chia tổng khối lượng gợi ý ($totalAmtStr $baseCoin ~ ký quỹ $totalMarginStr $quoteUnit) làm 2 phần đón hồi: $firstHalfAmt $baseCoin (~$firstHalfMargin $quoteUnit) tại $pullbackStr và $secondHalfAmt $baseCoin (~$secondHalfMargin $quoteUnit) tại $deepPullbackStr.")
                } else {
                    appendLine("2️⃣ Cách 2 — Chia vốn 2 nhịp (55% / 45% từ tổng $totalAmtStr $baseCoin ~ ký quỹ $totalMarginStr $quoteUnit):")
                    appendLine("   • Nhịp 1 (55%): Mở trước $firstHalfAmt $baseCoin (~$firstHalfMargin $quoteUnit) quanh $priceStr để có sẵn vị thế nếu sóng chạy thẳng.")
                    appendLine("   • Nhịp 2 (45%): Treo Limit $secondHalfAmt $baseCoin (~$secondHalfMargin $quoteUnit) đón giá $dirWaitWord mốc $pullbackStr.")
                }
                appendLine("• Điểm hội tụ ICT: Vùng OTE 0.62–0.79 nằm tại $ictOteLowStr ~ $ictOteHighStr kết hợp $ictFvgText, hướng về bể thanh khoản $ictDolStr.")
                if (pb.ma200DynamicZoneVi.isNotBlank()) {
                    appendLine("• ${pb.ma200DynamicZoneVi}.")
                }
                if (pb.hasUnfilledGap && pb.gapLow > 0.0 && pb.gapHigh > 0.0) {
                    val gapType = if (pb.gapDirection == "BULL_GAP") "Gap Tăng" else "Gap Giảm"
                    appendLine("• $gapType chưa lấp: ${PriceFormatter.formatSmartPrice(pb.gapLow)} ~ ${PriceFormatter.formatSmartPrice(pb.gapHigh)} (coi như cản tĩnh — xóa khi đã lấp).")
                }
                if (pb.tradingStyle == "SWING") {
                    appendLine("• Kỷ luật Vol Swing: Đánh khung lớn bắt buộc đi khối lượng nhỏ hơn Scalp để chịu được rung lắc và gồng hết sóng.")
                }
                append("3️⃣ Điểm gãy kịch bản (Tuyệt đối không vào): Nếu giá xuyên thủng thẳng qua mốc bảo hiểm $slStr với lực mạnh thì xu hướng dự kiến đã gãy — đứng ngoài hoàn toàn.")
            }
        }

        // =====================================================================
        // CHAPTER 3: PHÂN TÍCH & SO SÁNH 3 MỐC TP1 / TP2 / TP3
        // =====================================================================
        val tp1Body = "Mục tiêu: $tp1Str (+${rec.tp1Pct}% • +$p1Str $quoteUnit)\n" +
            "• Khi nào chọn TP1? Phù hợp khi ưu tiên chắc chắn, thu tiền về ví nhanh gọn, hoặc khi sóng đang yếu (ADX < 21).\n" +
            "• Hành động khi chạm TP1: Chốt 40% (hoặc toàn bộ nếu đánh ngắn) và kéo ngay SL về Hòa Vốn ($priceStr) để triệt tiêu hoàn toàn rủi ro mất tiền."

        val tp2Body = "Mục tiêu: $tp2Str (+${rec.tp2Pct}% • +$p2Str $quoteUnit • R:R 1:${rec.rrRatio})\n" +
            "• Khi nào chọn TP2? Lựa chọn chuẩn tối ưu nhất khi xu hướng đã rõ ràng: lãi cao gần gấp đôi TP1 mà quãng đường (+${rec.tp2Pct}%) vẫn nằm trọn trong tầm sóng.\n" +
            "• Cách đợi tới TP2: Sau khi vượt TP1 ($tp1Str) giá thường nghỉ 1–2 nhịp; vì đã có SL Hòa Vốn bảo vệ nên hãy giữ vững kỷ luật, tránh chốt non trước khi cán đích $tp2Str."

        val tp3Body = "Mục tiêu: $tp3Str (+${rec.tp3Pct}% • +$p3Str $quoteUnit)\n" +
            "• Khi nào chọn TP3? Dành cho sóng lớn bứt phá cực mạnh (ADX >= 28, RVOL >= 1.15) hoặc gồng 20% khối lượng cuối sau khi đã thu lời ở TP1 và TP2.\n" +
            "• Cách khóa lãi lên TP3: Khi giá vượt qua TP2 ($tp2Str), nâng điểm chặn lãi lên vùng TP1 ($tp1Str) hoặc trượt theo Supertrend ($stLineStr) để khóa chắc phần thưởng lớn."

        // =====================================================================
        // CHAPTER 4: 3 KỊCH BẢN XỬ LÝ THỰC TẾ SAU KHI VÀO LỆNH
        // =====================================================================
        val atrNoiseStr = PriceFormatter.formatSmartPrice(atr)
        val atrNoisePct = if (price > 0.0) String.format(Locale.US, "%.2f", (atr / price) * 100.0) else "1.00"
        val manageTag = "Rủi ro khóa chặt: -$maxLossStr $quoteUnit (${rec.slPct}%)"

        val manageBody = buildString {
            appendLine("✅ Tình huống 1 — Giá đi đúng hướng (Bắt đầu có lãi): Theo dõi mốc đầu tiên TP1 ($tp1Str). Khi chạm TP1, chốt trước 40% và kéo SL về Hòa Vốn ($priceStr), tiếp tục gồng 40% tới TP2 ($tp2Str) và 20% cuối lên TP3 ($tp3Str).")
            appendLine()
            appendLine("⏳ Tình huống 2 — Giá đi ngang hoặc âm nhẹ quanh điểm vào: Trên khung $tfLabel, độ rung lắc tự nhiên mỗi nến của $sym khoảng ±$atrNoiseStr $quoteUnit (~$atrNoisePct%). Việc giá dao động quanh $pullbackStr ~ $priceStr vài nến trước khi chạy là hoàn toàn bình thường — chưa chạm SL $slStr thì không cần hoảng loạn cắt sớm.")
            appendLine()
            append("🛡️ Tình huống 3 — Thị trường đảo chiều chạm Cắt Lỗ ($slStr): Mốc SL (-${rec.slPct}%) đã có đệm chống quét râu cấu trúc. Nếu chạm mốc này nghĩa là xu hướng đã thực sự đổi chiều; để hệ thống cắt lỗ tự động gọn trong -$maxLossStr $quoteUnit. Tuyệt đối KHÔNG DCA âm (nhồi lệnh gồng lỗ); nếu có DCA dương khi xu hướng rõ thì Vol DCA phải ≤ Vol lệnh chính, và nghỉ ngắn sau chuỗi thắng/thua liên tiếp để giữ tâm lý vững.")
        }

        return AdvisorNarrative(
            trendTag = trendTag,
            trendBody = trendBody,
            levelsTag = levelsTag,
            levelsBody = levelsBody,
            tpAdvice = tpChoice.summaryText,
            tp1Body = tp1Body,
            tp2Body = tp2Body,
            tp3Body = tp3Body,
            manageTag = manageTag,
            manageBody = manageBody
        )
    }
}
