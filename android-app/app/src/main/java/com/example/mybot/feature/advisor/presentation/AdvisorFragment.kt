package com.example.mybot.feature.advisor.presentation

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.TimeframeBiasSnapshot
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.VolumeDominanceSide
import com.example.mybot.core.contracts.VolumeFlowAnalysis
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentAdvisorBinding
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class AdvisorFragment : Fragment() {

    private var _binding: FragmentAdvisorBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AdvisorViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            AdvisorViewModel(
                marketRepository = c.marketRepository,
                portfolioRepository = c.portfolioRepository,
                refreshAdvisorAnalysisUseCase = c.refreshAdvisorAnalysisUseCase,
                applyAdvisorPlanToTradeUseCase = c.applyAdvisorPlanToTradeUseCase,
                logger = c.logger
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAdvisorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tabAdvisor.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                viewModel.onEvent(AdvisorUiEvent.SelectTab(tab?.position ?: 0))
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) = Unit
            override fun onTabReselected(tab: TabLayout.Tab?) = Unit
        })

        binding.btnAdvLoadTp1.setOnClickListener { viewModel.onEvent(AdvisorUiEvent.ApplyPlanToTrade(1)) }
        binding.btnAdvLoadTp2.setOnClickListener { viewModel.onEvent(AdvisorUiEvent.ApplyPlanToTrade(2)) }
        binding.btnAdvLoadTp3.setOnClickListener { viewModel.onEvent(AdvisorUiEvent.ApplyPlanToTrade(3)) }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { render(it) }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is AdvisorUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun render(state: AdvisorUiState) {
        if (binding.tabAdvisor.selectedTabPosition != state.selectedTab) {
            binding.tabAdvisor.getTabAt(state.selectedTab)?.select()
        }
        binding.layoutNarrativeTab.visibility = if (state.selectedTab == 0) View.VISIBLE else View.GONE
        binding.layoutQuantTab.visibility = if (state.selectedTab == 1) View.VISIBLE else View.GONE

        val rec = state.recommendation
        val nar = state.narrative
        val quote = state.quoteCurrency

        binding.tvAdvSymbolHeader.text =
            "${state.activeSymbol} • ${state.timeframe.uppercase(Locale.US)} • ${state.marketMode.id}"

        if (rec == null) {
            val ctx = requireContext()
            binding.tvAdvTierBadge.text = state.platform.shortBadge
            binding.tvAdvBigScore.text = "--/100"
            binding.tvAdvVerdict.text = "Đang tải phân tích AI 8 Lớp & ICT cho ${state.activeSymbol}..."
            renderMtfPlaceholder(state.timeframe)
            binding.tvAdvVolDominanceBadge.text = "ĐANG TẢI"
            binding.tvAdvVolDominanceBadge.setBackgroundResource(R.drawable.bg_pill_muted)
            binding.tvAdvVolDominanceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            binding.tvAdvBuyVolPct.text = "🟢 Mua chủ động: --%"
            binding.tvAdvSellVolPct.text = "Bán chủ động: --% 🔴"
            updateVolumeBarWeights(50f, 50f)
            binding.tvAdvVolVerdict.text = "Đang đồng bộ khối lượng Mua/Bán, dòng tiền CMF/MFI và thanh khoản..."
            binding.tvAdvMoneyFlowPhase.text = "Đang tính"
            binding.tvAdvMoneyFlowPhase.setBackgroundResource(R.drawable.bg_pill_muted)
            binding.tvAdvMoneyFlowPhase.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            binding.tvAdvMoneyFlowMetrics.text = "CMF(20): -- • MFI(14): -- • CVD: --"
            binding.tvAdvMoneyFlowDetail.text = "Đang tổng hợp dữ liệu dòng tiền từ nến sàn..."
            binding.tvAdvLiquidityMetrics.text = "Thanh khoản: -- • RVOL: --"
            binding.tvAdvLiquidityDetail.text = "• Đang kiểm tra độ sâu thanh khoản và bể thanh khoản gần nhất..."
            return
        }

        // Hero Signal
        binding.tvAdvTierBadge.text = rec.capTierLabel
        binding.tvAdvBigScore.text = "${rec.confluenceScore}/100"
        UiExtensions.applyGradeBadge(binding.tvAdvGrade, rec.signalGrade)
        UiExtensions.applySideBadge(
            binding.tvAdvSide,
            rec.recommendedSide,
            if (rec.recommendedSide == TradeSide.LONG) "▲ " else "▼ "
        )
        binding.tvAdvWinProb.text = String.format(
            Locale.US,
            "Xác suất thắng: %d%% • R:R 1:%.2f",
            rec.winProbability,
            rec.rrRatio
        )
        binding.tvAdvVerdict.text =
            "Kết luận: ${rec.actionVerdict} • Trạng thái: ${rec.trendStatus} (${rec.marketRegime})"

        // 5-Pillar Orthogonal Breakdown
        val p = rec.pillars
        binding.tvPillarTrend.text = String.format(Locale.US, "%.0f/26", p.trendPts)
        binding.tvPillarAdx.text = String.format(Locale.US, "%.0f/14", p.adxDiPts)
        binding.tvPillarMom.text = String.format(Locale.US, "%.0f/20", p.momentumPts)
        binding.tvPillarVol.text = String.format(Locale.US, "%.0f/14", p.volumeVwapPts)
        binding.tvPillarIct.text = String.format(Locale.US, "%.0f/26", p.ictPts)

        // Multi-Timeframe Top-Down Matrix Card
        renderMtfMatrixSection(rec.mtf, rec.timeframe)

        // Volume Dominance, Money Flow & Liquidity Card
        val vf = rec.volumeFlow
        renderVolumeFlowSection(vf)

        // 4 Narrative Chapters
        binding.tvCh1Tag.text = nar?.trendTag ?: rec.trendStatus
        binding.tvCh1Body.text = nar?.trendBody ?: rec.entryGuide.ifBlank { "Đang tổng hợp diễn giải dòng tiền..." }

        binding.tvCh2Tag.text = nar?.levelsTag ?: rec.ict.priceZoneLabel
        binding.tvCh2Body.text = nar?.levelsBody ?: "${rec.entryZoneText}\n${rec.slReason}".trim()

        binding.tvCh3Advice.text = nar?.tpAdvice ?: rec.tpStrategyGuide
        binding.tvAdvTp1Header.text =
            "TP1 (40%): ${PriceFormatter.formatSmartPrice(rec.tp1Price)} (${UiExtensions.formatSignedPct(rec.tp1Pct)} • +${PriceFormatter.formatUsdt(rec.expectedProfitTp1)} $quote)"
        binding.tvAdvTp1Body.text = nar?.tp1Body
            ?: "Mốc chốt lời an toàn đầu tiên, giúp thu lợi nhuận sớm và dời Stop-Loss về Hòa Vốn."

        binding.tvAdvTp2Header.text =
            "TP2 (40% Chuẩn): ${PriceFormatter.formatSmartPrice(rec.tp2Price)} (${UiExtensions.formatSignedPct(rec.tp2Pct)} • +${PriceFormatter.formatUsdt(rec.expectedProfitTp2)} $quote)"
        binding.tvAdvTp2Body.text = nar?.tp2Body
            ?: "Mục tiêu cân bằng R:R tiêu chuẩn, phù hợp với phần lớn tín hiệu xu hướng."

        binding.tvAdvTp3Header.text =
            "TP3 (20% Gồng): ${PriceFormatter.formatSmartPrice(rec.tp3Price)} (${UiExtensions.formatSignedPct(rec.tp3Pct)} • +${PriceFormatter.formatUsdt(rec.expectedProfitTp3)} $quote)"
        binding.tvAdvTp3Body.text = nar?.tp3Body
            ?: "Mục tiêu gồng lãi theo sóng mở rộng khi dòng tiền duy trì động lượng mạnh."

        binding.tvCh4Tag.text = nar?.manageTag ?: "Kỷ Luật Rủi Ro"
        binding.tvCh4Body.text = nar?.manageBody
            ?: "• Đạt TP1 → Chốt 40% & bấm Hòa Vốn.\n• Thị trường đi ngang → Tuyệt đối không nới rộng SL.\n• Dính SL → Chấp nhận mức lỗ tối đa đã tính trước."

        // Tab 2: 8 Quant Layers
        binding.tvLayer1Ema.text = "Lớp 1 • EMA 21 / 50 / 200\n" +
            "EMA21: ${PriceFormatter.formatSmartPrice(rec.ema21)} | " +
            "EMA50: ${PriceFormatter.formatSmartPrice(rec.ema50)} | " +
            "EMA200: ${PriceFormatter.formatSmartPrice(rec.ema200)}"

        binding.tvLayer2St.text = "Lớp 2 • Supertrend (10, 3.0)\n" +
            "Chiều: ${rec.supertrendDir} • Đường bám đuôi: ${PriceFormatter.formatSmartPrice(rec.supertrendLine)}"

        binding.tvLayer3Adx.text = String.format(
            Locale.US,
            "Lớp 3 • ADX 14 & ±DI\nADX: %.1f | +DI: %.1f | -DI: %.1f",
            rec.adx, rec.plusDi, rec.minusDi
        )

        binding.tvLayer4Rsi.text = String.format(
            Locale.US,
            "Lớp 4 • RSI 14 & StochRSI\nRSI 14: %.1f | Stoch K/D: %.1f / %.1f",
            rec.rsi, rec.stochK, rec.stochD
        )

        val macdTone = if (rec.macdHist >= 0.0) "Động lượng dương" else "Động lượng âm"
        binding.tvLayer5Macd.text = String.format(
            Locale.US,
            "Lớp 5 • MACD Histogram (12, 26, 9)\nHistogram: %+.5f (%s)",
            rec.macdHist, macdTone
        )

        val safeBuyPct = vf.buyVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 50.0
        val safeSellPct = vf.sellVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: (100.0 - safeBuyPct)
        val safeCmf20 = vf.cmf20.takeIf { it.isFinite() } ?: 0.0
        val safeMfi14 = vf.mfi14.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 50.0
        binding.tvLayer6Vol.text = String.format(
            Locale.US,
            "Lớp 6 • VWAP / RVOL / Bollinger %%B & Dòng Tiền\nVWAP: %s | RVOL: %.2fx | BB %%B: %.2f\nMua/Bán: %.1f%% / %.1f%% | CMF20: %+.2f | MFI14: %.1f",
            PriceFormatter.formatSmartPrice(rec.vwap),
            rec.rvol.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0,
            rec.bbPctB.takeIf { it.isFinite() } ?: 0.5,
            safeBuyPct,
            safeSellPct,
            safeCmf20,
            safeMfi14
        )

        binding.tvLayer7Swing.text = "Lớp 7 • Swing High-Low & ATR 14\n" +
            "Swing High: ${PriceFormatter.formatSmartPrice(rec.swingHigh)} | " +
            "Swing Low: ${PriceFormatter.formatSmartPrice(rec.swingLow)} | " +
            "ATR: ${PriceFormatter.formatSmartPrice(rec.atr)}"

        // Layer 8: Audited ICT
        val ict = rec.ict
        val rangePct = ict.dealingRangePct.takeIf { it.isFinite() }?.roundToInt()?.coerceIn(0, 100) ?: 50
        binding.tvIctZoneBadge.text = "${ict.priceZoneLabel} ($rangePct%)"
        binding.tvIctRangeLow.text = "0% Low: ${PriceFormatter.formatSmartPrice(ict.dealingLow)}"
        binding.tvIctRangeEq.text = "EQ 50%: ${PriceFormatter.formatSmartPrice(ict.equilibrium50)}"
        binding.tvIctRangeHigh.text = "100% High: ${PriceFormatter.formatSmartPrice(ict.dealingHigh)}"
        binding.progressDealingRange.progress = rangePct

        val oteStatus = when {
            ict.inBullOte -> "ĐANG TRONG VÙNG BULLISH OTE (62%–79%)"
            ict.inBearOte -> "ĐANG TRONG VÙNG BEARISH OTE (62%–79%)"
            else -> "Ngoài vùng OTE trực tiếp"
        }
        binding.tvIctOte.text = "🎯 Vùng OTE (62%–79%): $oteStatus\n" +
            "• Bull OTE: ${PriceFormatter.formatSmartPrice(ict.bullOte79)} – ${PriceFormatter.formatSmartPrice(ict.bullOte62)}\n" +
            "• Bear OTE: ${PriceFormatter.formatSmartPrice(ict.bearOte62)} – ${PriceFormatter.formatSmartPrice(ict.bearOte79)}"

        binding.tvIctFvgOb.text = buildString {
            append("🧱 Unmitigated FVG & Order Block:\n")
            append("• Bull FVG: ")
            if (ict.hasBullFvg) {
                append("${PriceFormatter.formatSmartPrice(ict.bullFvgLow)} – ${PriceFormatter.formatSmartPrice(ict.bullFvgHigh)}")
            } else {
                append("Không có FVG tăng chưa lấp")
            }
            append("\n• Bull OB: ")
            if (ict.hasBullOb) {
                append("${PriceFormatter.formatSmartPrice(ict.bullObLow)} – ${PriceFormatter.formatSmartPrice(ict.bullObHigh)} (MT: ${PriceFormatter.formatSmartPrice(ict.bullObMt)})")
            } else {
                append("Không có OB tăng")
            }
            append("\n• Bear FVG: ")
            if (ict.hasBearFvg) {
                append("${PriceFormatter.formatSmartPrice(ict.bearFvgLow)} – ${PriceFormatter.formatSmartPrice(ict.bearFvgHigh)}")
            } else {
                append("Không có FVG giảm chưa lấp")
            }
            append("\n• Bear OB: ")
            if (ict.hasBearOb) {
                append("${PriceFormatter.formatSmartPrice(ict.bearObLow)} – ${PriceFormatter.formatSmartPrice(ict.bearObHigh)} (MT: ${PriceFormatter.formatSmartPrice(ict.bearObMt)})")
            } else {
                append("Không có OB giảm")
            }
        }

        val dolText = if (ict.dolPrice > 0.0) {
            "${PriceFormatter.formatSmartPrice(ict.dolPrice)} (${ict.dolLabel})"
        } else {
            ict.dolLabel
        }
        binding.tvIctSweepMss.text = "💧 Thanh khoản & Cấu trúc Thị Trường:\n" +
            "• Quét thanh khoản: ${ict.liquidityEventLabel}\n" +
            "• Đảo cấu trúc (MSS): ${ict.mssLabel}\n" +
            "• Mục tiêu DOL: $dolText"

        val kzActive = if (ict.isKillzoneActive) "ĐANG HOẠT ĐỘNG" else "Ngoài khung chính"
        val macroPart = if (ict.isMacroWindow && ict.macroWindowLabel.isNotBlank()) " • Macro: ${ict.macroWindowLabel}" else ""
        val lunchPart = if (ict.isNyLunch) " • ⚠️ NY Lunch" else ""
        binding.tvIctKillzone.text =
            "🕒 Giờ NY: ${ict.nyTimeStr} • ${ict.killzoneLabel} ($kzActive)$macroPart$lunchPart" +
                if (ict.summaryVi.isNotBlank()) "\n${ict.summaryVi}" else ""

        binding.tvQuantReasons.text = if (rec.reasons.isEmpty()) {
            "• Đang tổng hợp danh sách lý do hợp lưu..."
        } else {
            rec.reasons.joinToString("\n") { "• $it" }
        }
    }

    private fun renderMtfPlaceholder(executionTimeframe: String) {
        val ctx = requireContext()
        binding.cardAdvMtfMatrix.visibility = View.VISIBLE
        binding.tvAdvMtfAlignBadge.text = "ĐANG TẢI"
        binding.tvAdvMtfAlignBadge.setBackgroundResource(R.drawable.bg_pill_muted)
        binding.tvAdvMtfAlignBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        binding.tvAdvMtfHtf1.visibility = View.VISIBLE
        binding.tvAdvMtfHtf1.text = "HTF: --"
        binding.tvAdvMtfHtf1.setBackgroundResource(R.drawable.bg_pill_muted)
        binding.tvAdvMtfHtf1.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        binding.tvAdvMtfHtf2.visibility = View.GONE
        binding.tvAdvMtfHtf3.visibility = View.GONE
        binding.tvAdvMtfLtfStyle.text = "Entry: ${executionTimeframe.uppercase(Locale.US)}"
        binding.tvAdvMtfSummary.text = "Đang đồng bộ xu hướng khung thời gian lớn (HTF) để kiểm tra độ đồng pha..."
    }

    private fun renderMtfMatrixSection(mtf: MultiTimeframeAnalysis, fallbackTf: String) {
        val ctx = requireContext()
        val snapshots = mtf.snapshots
        if (snapshots.isEmpty() && mtf.summaryVi.isBlank()) {
            binding.cardAdvMtfMatrix.visibility = View.GONE
            return
        }
        binding.cardAdvMtfMatrix.visibility = View.VISIBLE

        when (mtf.htfAlignment.uppercase(Locale.US)) {
            "ALIGNED" -> {
                binding.tvAdvMtfAlignBadge.text = "✅ ĐỒNG PHA"
                binding.tvAdvMtfAlignBadge.setBackgroundResource(R.drawable.bg_pill_bull)
                binding.tvAdvMtfAlignBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            "COUNTER_TREND" -> {
                binding.tvAdvMtfAlignBadge.text = "⚠️ NGƯỢC SÓNG HTF"
                binding.tvAdvMtfAlignBadge.setBackgroundResource(R.drawable.bg_pill_bear)
                binding.tvAdvMtfAlignBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
            }
            else -> {
                binding.tvAdvMtfAlignBadge.text = "⚖️ TRUNG TÍNH"
                binding.tvAdvMtfAlignBadge.setBackgroundResource(R.drawable.bg_pill_muted)
                binding.tvAdvMtfAlignBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }

        val htfPills = listOf(binding.tvAdvMtfHtf1, binding.tvAdvMtfHtf2, binding.tvAdvMtfHtf3)
        if (snapshots.isEmpty()) {
            binding.tvAdvMtfHtf1.visibility = View.VISIBLE
            binding.tvAdvMtfHtf1.text = "HTF: Chưa có dữ liệu"
            binding.tvAdvMtfHtf1.setBackgroundResource(R.drawable.bg_pill_muted)
            binding.tvAdvMtfHtf1.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            binding.tvAdvMtfHtf2.visibility = View.GONE
            binding.tvAdvMtfHtf3.visibility = View.GONE
        } else {
            htfPills.forEachIndexed { idx, pill ->
                val snap = snapshots.getOrNull(idx)
                if (snap == null) {
                    pill.visibility = View.GONE
                } else {
                    pill.visibility = View.VISIBLE
                    applyMtfBiasPill(pill, snap)
                }
            }
        }

        val execTf = mtf.executionTimeframe.ifBlank { fallbackTf }.uppercase(Locale.US)
        val styleLabel = mtf.entryStyleVi.ifBlank { execTf }
        binding.tvAdvMtfLtfStyle.text = if (styleLabel.contains(execTf, ignoreCase = true)) {
            "Entry: $styleLabel"
        } else {
            "Entry: $styleLabel ($execTf)"
        }

        binding.tvAdvMtfSummary.text = mtf.summaryVi.ifBlank {
            mtf.alignmentLabelVi.ifBlank { "Đang phân tích đồng thuận đa khung thời gian (Top-Down)." }
        }
    }

    private fun applyMtfBiasPill(pill: TextView, snap: TimeframeBiasSnapshot) {
        val ctx = requireContext()
        val tfUpper = snap.timeframe.uppercase(Locale.US)
        val score = snap.score.coerceIn(0, 100)
        when (snap.bias.uppercase(Locale.US)) {
            "BULLISH", "UP", "LONG" -> {
                pill.text = "$tfUpper: ▲ Tăng ($score)"
                pill.setBackgroundResource(R.drawable.bg_pill_bull)
                pill.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            "BEARISH", "DOWN", "SHORT" -> {
                pill.text = "$tfUpper: ▼ Giảm ($score)"
                pill.setBackgroundResource(R.drawable.bg_pill_bear)
                pill.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
            }
            else -> {
                val label = snap.trendLabelVi.ifBlank { "Đi ngang" }
                pill.text = "$tfUpper: ▬ $label ($score)"
                pill.setBackgroundResource(R.drawable.bg_pill_muted)
                pill.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }
    }

    private fun renderVolumeFlowSection(vf: VolumeFlowAnalysis) {
        val ctx = requireContext()
        when (vf.dominanceSide) {
            VolumeDominanceSide.BUYERS -> {
                binding.tvAdvVolDominanceBadge.text = "▲ PHE MUA CHIẾM ƯU THẾ"
                binding.tvAdvVolDominanceBadge.setBackgroundResource(R.drawable.bg_pill_bull)
                binding.tvAdvVolDominanceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            VolumeDominanceSide.SELLERS -> {
                binding.tvAdvVolDominanceBadge.text = "▼ PHE BÁN CHIẾM ƯU THẾ"
                binding.tvAdvVolDominanceBadge.setBackgroundResource(R.drawable.bg_pill_bear)
                binding.tvAdvVolDominanceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
            }
            VolumeDominanceSide.BALANCED -> {
                binding.tvAdvVolDominanceBadge.text = "⚖️ GIẰNG CO"
                binding.tvAdvVolDominanceBadge.setBackgroundResource(R.drawable.bg_pill_gold)
                binding.tvAdvVolDominanceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
            }
        }

        val buyPct = vf.buyVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 50.0
        val sellPct = vf.sellVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: (100.0 - buyPct)
        binding.tvAdvBuyVolPct.text = String.format(Locale.US, "🟢 Mua chủ động: %.1f%%", buyPct)
        binding.tvAdvSellVolPct.text = String.format(Locale.US, "Bán chủ động: %.1f%% 🔴", sellPct)

        val buyWeight = buyPct.toFloat().coerceIn(2f, 98f)
        val sellWeight = (100f - buyWeight).coerceIn(2f, 98f)
        updateVolumeBarWeights(buyWeight, sellWeight)

        val sourceTag = if (vf.isRealTakerFlow) "[Taker Thực Sàn]" else "[Áp Lực Nến OHLCV]"
        binding.tvAdvVolVerdict.text = "${vf.dominanceVerdictVi} • $sourceTag"

        val safeCmf = vf.cmf20.takeIf { it.isFinite() } ?: 0.0
        val safeMfi = vf.mfi14.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 50.0
        val safeCvd = vf.cvdSlopePct.takeIf { it.isFinite() } ?: 0.0
        val safeRvol = vf.rvol.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
        val safeVol24h = vf.quoteVolume24hUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0

        binding.tvAdvMoneyFlowPhase.text = vf.moneyFlowPhaseVi
        when {
            safeCmf >= 0.05 -> {
                binding.tvAdvMoneyFlowPhase.setBackgroundResource(R.drawable.bg_pill_bull)
                binding.tvAdvMoneyFlowPhase.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            safeCmf <= -0.05 -> {
                binding.tvAdvMoneyFlowPhase.setBackgroundResource(R.drawable.bg_pill_bear)
                binding.tvAdvMoneyFlowPhase.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
            }
            else -> {
                binding.tvAdvMoneyFlowPhase.setBackgroundResource(R.drawable.bg_pill_info)
                binding.tvAdvMoneyFlowPhase.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
        }

        binding.tvAdvMoneyFlowMetrics.text = String.format(
            Locale.US,
            "CMF(20): %+.2f • MFI(14): %.1f • CVD: %+.1f%%",
            safeCmf,
            safeMfi,
            safeCvd
        )
        binding.tvAdvMoneyFlowDetail.text = buildString {
            append("${vf.obvTrendVi} • ${vf.vwapFlowBiasVi}")
            if (vf.moneyFlowSummaryVi.isNotBlank()) {
                append("\n")
                append(vf.moneyFlowSummaryVi)
            }
        }

        val vol24hPart = if (safeVol24h > 0.0) {
            " • KL 24h: $${PriceFormatter.formatCompactUsd(safeVol24h)}"
        } else {
            ""
        }
        binding.tvAdvLiquidityMetrics.text = String.format(
            Locale.US,
            "%s • RVOL: %.2fx%s",
            vf.liquidityTierVi,
            safeRvol,
            vol24hPart
        )
        binding.tvAdvLiquidityDetail.text = buildString {
            append("• ${vf.slippageRiskVi}\n• Bể thanh khoản: ${vf.liquidityPoolVi}")
            if (vf.liquiditySummaryVi.isNotBlank()) {
                append("\n• ${vf.liquiditySummaryVi}")
            }
        }
    }

    private fun updateVolumeBarWeights(buyWeight: Float, sellWeight: Float) {
        val safeBuy = if (buyWeight.isFinite()) buyWeight.coerceIn(2f, 98f) else 50f
        val safeSell = if (sellWeight.isFinite()) sellWeight.coerceIn(2f, 98f) else (100f - safeBuy)
        (binding.viewAdvBuyBar.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (abs(lp.weight - safeBuy) > 0.05f) {
                lp.weight = safeBuy
                binding.viewAdvBuyBar.layoutParams = lp
            }
        }
        (binding.viewAdvSellBar.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (abs(lp.weight - safeSell) > 0.05f) {
                lp.weight = safeSell
                binding.viewAdvSellBar.layoutParams = lp
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
