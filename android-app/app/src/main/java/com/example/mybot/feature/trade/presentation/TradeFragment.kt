package com.example.mybot.feature.trade.presentation

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TimeframeBiasSnapshot
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.VolumeDominanceSide
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentTradeBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class TradeFragment : Fragment() {

    private var _binding: FragmentTradeBinding? = null
    private val binding get() = _binding!!

    private val viewModel: TradeViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            TradeViewModel(
                marketRepository = c.marketRepository,
                portfolioRepository = c.portfolioRepository,
                autoBotRepository = c.autoBotRepository,
                featureFlags = c.featureFlags,
                navigationBus = c.navigationBus,
                selectTradingSettingsUseCase = c.selectTradingSettingsUseCase,
                placeManualOrderUseCase = c.placeManualOrderUseCase,
                manageTradePositionUseCase = c.manageTradePositionUseCase,
                resolveTradeChartSymbolUseCase = c.resolveTradeChartSymbolUseCase,
                logger = c.logger
            )
        }
    }

    private var positionsAdapter: TradePositionsAdapter? = null
    private var backgroundSessionsDialog: AlertDialog? = null

    // Lazy TradingView WebView instantiated only when TRADINGVIEW_WEBVIEW_ENABLED is true
    private var lazyWebView: WebView? = null
    private var loadedMode: ChartRenderMode? = null
    private var botHtmlReady: Boolean = false
    private var lastTvKey: String = ""
    private var lastStructureFullKey: String = ""
    private var lastStructureTickKey: String = ""
    private var fullscreenDialogOpen: Boolean = false

    private var latestState: TradeUiState = TradeUiState()
    private var lastRenderedSymbolTf: String = ""
    private var isProgrammaticTicketUpdate: Boolean = false
    private var userEditedTicketForKey: String? = null
    private var clearTicketHighlightRunnable: Runnable? = null
    private var scrollToTicketRunnable: Runnable? = null

    private val leverageOptions = listOf(1, 3, 5, 10, 20, 50)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTradeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fullscreenDialogOpen = parentFragmentManager.findFragmentByTag(FullscreenChartDialog.TAG) != null

        setupHeaderActions()
        setupChartActions()
        setupPlanActions()
        setupOrderTicket()
        setupInlinePositions()
        observeViewModel()
    }

    private fun setupHeaderActions() {
        binding.btnSymbolPicker.setOnClickListener {
            clearTicketInputFocus()
            SymbolPickerDialog().show(childFragmentManager, SymbolPickerDialog.TAG)
        }
        binding.btnModeFutures.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.SelectMarketMode(MarketMode.FUTURES))
        }
        binding.btnModeSpot.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.SelectMarketMode(MarketMode.SPOT))
        }
        binding.btnLeveragePicker.setOnClickListener {
            if (latestState.marketMode == MarketMode.SPOT) return@setOnClickListener
            val labels = leverageOptions.map { "${it}x" }.toTypedArray()
            val checked = leverageOptions.indexOf(latestState.leverage).coerceAtLeast(0)
            MaterialAlertDialogBuilder(requireContext(), R.style.QuantAlertDialog)
                .setTitle("Chọn Đòn Bẩy (Leverage)")
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    viewModel.onEvent(TradeUiEvent.SelectLeverage(leverageOptions[which]))
                    dialog.dismiss()
                }
                .setNegativeButton("Đóng", null)
                .show()
        }
        binding.btnMt5QuickGuide.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.OpenMt5Settings)
        }
        binding.btnRefreshChart.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.RefreshChart)
        }

        listOf(
            "1m" to binding.chipTf1m,
            "5m" to binding.chipTf5m,
            "15m" to binding.chipTf15m,
            "30m" to binding.chipTf30m,
            "1h" to binding.chipTf1h,
            "4h" to binding.chipTf4h,
            "1d" to binding.chipTf1d
        ).forEach { (tf, chip) ->
            chip.setOnClickListener {
                clearTicketInputFocus()
                viewModel.onEvent(TradeUiEvent.SelectTimeframe(tf))
            }
        }
    }

    private fun setupChartActions() {
        parentFragmentManager.setFragmentResultListener(
            FullscreenChartDialog.RESULT_DISMISSED,
            viewLifecycleOwner
        ) { _, bundle ->
            fullscreenDialogOpen = false
            val returnedMode = bundle.getString(FullscreenChartDialog.EXTRA_CHART_MODE)
                ?.let { ChartRenderMode.fromId(it) }
            if (returnedMode != null && !latestState.platform.isMt5) {
                viewModel.onEvent(TradeUiEvent.SetChartMode(returnedMode))
                latestState = latestState.copy(chartMode = returnedMode)
            }
            if (_binding != null && latestState.tradingViewAllowed) {
                renderChartSection(latestState)
            }
        }
        binding.btnChartModeToggle.setOnClickListener {
            if (latestState.platform.isMt5) {
                if (!latestState.isExnessLiveFeed) {
                    viewModel.onEvent(TradeUiEvent.OpenMt5Settings)
                } else {
                    viewModel.onEvent(TradeUiEvent.ToggleChartMode)
                }
            } else {
                viewModel.onEvent(TradeUiEvent.ToggleChartMode)
            }
        }
        binding.tvChartSourceBadge.setOnClickListener {
            if (latestState.platform.isMt5 && !latestState.isExnessLiveFeed) {
                viewModel.onEvent(TradeUiEvent.OpenMt5Settings)
            }
        }
        binding.btnEnableTvFromChart.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.EnableTradingViewChart)
        }
        binding.btnChartFullscreen.setOnClickListener {
            if (fullscreenDialogOpen || parentFragmentManager.findFragmentByTag(FullscreenChartDialog.TAG) != null) {
                return@setOnClickListener
            }
            fullscreenDialogOpen = true
            destroyLazyWebView()
            val modeToOpen = if (latestState.platform.isMt5) ChartRenderMode.BOT_STRUCTURE else latestState.chartMode
            FullscreenChartDialog.newInstance(modeToOpen)
                .show(parentFragmentManager, FullscreenChartDialog.TAG)
        }
    }

    private fun setupPlanActions() {
        binding.btnSelectTp1.setOnClickListener { viewModel.onEvent(TradeUiEvent.SelectTpTier(1)) }
        binding.btnSelectTp2.setOnClickListener { viewModel.onEvent(TradeUiEvent.SelectTpTier(2)) }
        binding.btnSelectTp3.setOnClickListener { viewModel.onEvent(TradeUiEvent.SelectTpTier(3)) }
        binding.btnApplyBotPlan.setOnClickListener {
            clearTicketInputFocus()
            val tier = latestState.selectedTpTier.coerceIn(1, 3)
            viewModel.onEvent(TradeUiEvent.ApplyBotPlanNow(tpTier = tier))
        }
        binding.btnOpenAdvisorDetail.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.OpenAdvisorDetail)
        }
    }

    private fun setupOrderTicket() {
        listOf(
            "1m" to binding.chipOrderTf1m,
            "5m" to binding.chipOrderTf5m,
            "15m" to binding.chipOrderTf15m,
            "30m" to binding.chipOrderTf30m,
            "1h" to binding.chipOrderTf1h,
            "4h" to binding.chipOrderTf4h,
            "1d" to binding.chipOrderTf1d
        ).forEach { (tf, chip) ->
            chip.setOnClickListener {
                clearTicketInputFocus()
                viewModel.onEvent(TradeUiEvent.SelectManualOrderTimeframe(tf))
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                if (!isProgrammaticTicketUpdate) {
                    userEditedTicketForKey = ticketKey(
                        latestState.platform,
                        latestState.activeSymbol,
                        latestState.timeframe
                    )
                }
                recalculateRiskPreview()
            }
        }
        binding.etAmount.addTextChangedListener(watcher)
        binding.etStopLoss.addTextChangedListener(watcher)
        binding.etTakeProfit.addTextChangedListener(watcher)

        binding.btnPct10.setOnClickListener { fillAmountByBalancePct(0.10) }
        binding.btnPct25.setOnClickListener { fillAmountByBalancePct(0.25) }
        binding.btnPct50.setOnClickListener { fillAmountByBalancePct(0.50) }
        binding.btnPct75.setOnClickListener { fillAmountByBalancePct(0.75) }

        binding.btnOpenLong.setOnClickListener { submitOrder(TradeSide.LONG) }
        binding.btnOpenShort.setOnClickListener { submitOrder(TradeSide.SHORT) }
    }

    private fun setupInlinePositions() {
        val adapter = TradePositionsAdapter(
            onBreakeven = { pos -> viewModel.onEvent(TradeUiEvent.BreakevenPosition(pos.id)) },
            onEditTpSl = { pos ->
                UiExtensions.showEditPositionTpSlDialog(
                    context = requireContext(),
                    inflater = layoutInflater,
                    pos = pos
                ) { newSl, newTp ->
                    viewModel.onEvent(TradeUiEvent.UpdatePositionTpSl(pos.id, newSl, newTp))
                }
            },
            onViewSlHistory = { pos ->
                UiExtensions.showStopLossHistoryDialog(
                    context = requireContext(),
                    inflater = layoutInflater,
                    symbol = pos.symbol,
                    side = pos.side,
                    entryPrice = pos.entryPrice,
                    currentSl = pos.stopLoss,
                    quoteCurrency = pos.quoteCurrency,
                    exchangeStopOrderId = pos.exchangeStopOrderId,
                    history = pos.slHistory
                )
            },
            onClose = { pos -> confirmClosePosition(pos) },
            onInspectSymbol = { pos ->
                viewModel.onEvent(TradeUiEvent.SelectSymbol(pos.symbol))
            }
        )
        positionsAdapter = adapter
        binding.rvTradePositions.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTradePositions.adapter = adapter
        binding.rvTradePositions.itemAnimator = null

        binding.btnViewFullWallet.setOnClickListener {
            viewModel.onEvent(TradeUiEvent.OpenWalletFull)
        }

        binding.tvTradeBgSessionsBanner.setOnClickListener {
            val bg = latestState.backgroundSessions
            if (bg.isEmpty()) return@setOnClickListener
            if (bg.size == 1) {
                val only = bg[0]
                viewModel.onEvent(TradeUiEvent.SwitchBackgroundSession(only.platform, only.env))
            } else {
                backgroundSessionsDialog?.dismiss()
                backgroundSessionsDialog = UiExtensions.showBackgroundSessionsDialog(requireContext(), bg) { p, e ->
                    if (isAdded && _binding != null) {
                        viewModel.onEvent(TradeUiEvent.SwitchBackgroundSession(p, e))
                    }
                }?.also { dlg ->
                    dlg.setOnDismissListener {
                        if (backgroundSessionsDialog === dlg) {
                            backgroundSessionsDialog = null
                        }
                    }
                }
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        latestState = state
                        render(state)
                    }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is TradeUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                            is TradeUiEffect.ApplyPlanToTicket -> {
                                handleApplyPlanToTicketEffect(effect)
                            }
                            is TradeUiEffect.ApplyTpOnlyToTicket -> {
                                applyTpOnly(effect.recommendation, effect.tpTier)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleApplyPlanToTicketEffect(effect: TradeUiEffect.ApplyPlanToTicket) {
        val b = _binding ?: return
        val newKey = ticketKey(latestState.platform, effect.symbol, effect.timeframe)
        val frameChanged = newKey != lastRenderedSymbolTf
        if (!effect.isManualApply && !frameChanged && hasAnyTicketFocus()) {
            return
        }

        clearTicketInputFocus()
        userEditedTicketForKey = null
        lastRenderedSymbolTf = newKey

        val effectiveSide = effect.side
        latestState = latestState.copy(
            selectedTpTier = effect.tpTier,
            selectedSide = effectiveSide
        )
        updateTpSelectionVisuals(effect.tpTier)
        updateSelectedSideVisuals(effectiveSide, isSpot = latestState.marketMode == MarketMode.SPOT)

        val fallbackMinAmount = latestState.marketLimits.minAmount
            .takeIf { latestState.marketLimits.isLotUnit == effect.isLotUnit && it.isFinite() && it > 0.0 }
            ?: if (effect.isLotUnit) 0.01 else 0.001
        val safeAmount = if (effect.amount.isFinite() && effect.amount > 0.0) {
            effect.amount
        } else {
            fallbackMinAmount
        }

        isProgrammaticTicketUpdate = true
        try {
            b.etAmount.error = null
            b.etAmount.setText(formatInputAmount(safeAmount, effect.isLotUnit))
            b.etStopLoss.setText(formatInputPrice(effect.stopLoss))
            b.etTakeProfit.setText(formatInputPrice(effect.takeProfit))
        } finally {
            isProgrammaticTicketUpdate = false
        }
        recalculateRiskPreview()

        if (effect.isManualApply) {
            scrollToOrderTicketAndHighlight()
            val slStr = if (effect.stopLoss.isFinite() && effect.stopLoss > 0.0) {
                PriceFormatter.formatSmartPrice(effect.stopLoss)
            } else {
                "--"
            }
            val tpStr = if (effect.takeProfit.isFinite() && effect.takeProfit > 0.0) {
                PriceFormatter.formatSmartPrice(effect.takeProfit)
            } else {
                "--"
            }
            val rrStr = if (effect.rrRatio.isFinite() && effect.rrRatio > 0.0) {
                String.format(Locale.US, "%.2f", effect.rrRatio)
            } else {
                "--"
            }
            val msg = "⚡ Đã nạp chuẩn Bot ${effect.symbol} (${effectiveSide.id} • ${effect.timeframe.uppercase(Locale.US)}): " +
                "SL $slStr • TP${effect.tpTier} $tpStr (R:R 1:$rrStr)"
            UiExtensions.showQuantSnackbar(b.root, msg, isError = false)
        }
    }

    private fun scrollToOrderTicketAndHighlight() {
        val b = _binding ?: return
        scrollToTicketRunnable?.let { b.scrollTradeRoot.removeCallbacks(it) }
        val scrollTask = Runnable {
            scrollToTicketRunnable = null
            val liveBinding = _binding ?: return@Runnable
            val ctx = context ?: return@Runnable
            val targetY = (liveBinding.cardOrderTicket.top - dpToPx(8f)).coerceAtLeast(0)
            liveBinding.scrollTradeRoot.smoothScrollTo(0, targetY)

            clearTicketHighlightRunnable?.let { liveBinding.cardOrderTicket.removeCallbacks(it) }
            liveBinding.cardOrderTicket.animate().withEndAction(null).cancel()

            liveBinding.cardOrderTicket.setStrokeColor(
                ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.binance_gold))
            )
            liveBinding.cardOrderTicket.strokeWidth = dpToPx(2f)
            liveBinding.cardOrderTicket.alpha = 1.0f
            liveBinding.cardOrderTicket.animate()
                .alpha(0.76f)
                .setDuration(110L)
                .withEndAction {
                    val endBinding = _binding ?: return@withEndAction
                    endBinding.cardOrderTicket.animate()
                        .alpha(1.0f)
                        .setDuration(180L)
                        .start()
                }
                .start()

            val restoreTask = Runnable {
                val restoreBinding = _binding ?: return@Runnable
                val restoreCtx = context ?: return@Runnable
                restoreBinding.cardOrderTicket.setStrokeColor(
                    ColorStateList.valueOf(ContextCompat.getColor(restoreCtx, R.color.border_subtle))
                )
                restoreBinding.cardOrderTicket.strokeWidth = dpToPx(1f)
                clearTicketHighlightRunnable = null
            }
            clearTicketHighlightRunnable = restoreTask
            liveBinding.cardOrderTicket.postDelayed(restoreTask, 950L)
        }
        scrollToTicketRunnable = scrollTask
        b.scrollTradeRoot.post(scrollTask)
    }

    private fun hasAnyTicketFocus(): Boolean {
        val b = _binding ?: return false
        return b.etAmount.hasFocus() || b.etStopLoss.hasFocus() || b.etTakeProfit.hasFocus()
    }

    private fun clearTicketInputFocus() {
        val b = _binding ?: return
        val hadFocus = hasAnyTicketFocus()
        b.etAmount.clearFocus()
        b.etStopLoss.clearFocus()
        b.etTakeProfit.clearFocus()
        b.etAmount.error = null
        if (hadFocus) {
            val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(b.root.windowToken, 0)
        }
    }

    private fun dpToPx(dp: Float): Int =
        (dp * resources.displayMetrics.density + 0.5f).toInt()

    private fun formatInputPrice(price: Double): String =
        PriceFormatter.formatRawPrice(price)

    private fun formatInputAmount(amount: Double, isLotUnit: Boolean): String =
        PriceFormatter.formatAmount(amount, isLotUnit)

    private fun ticketKey(platform: TradingPlatform, symbol: String, timeframe: String): String =
        "${platform.id}|${symbol.trim().uppercase(Locale.US)}|${timeframe.trim().lowercase(Locale.US)}"

    private fun render(state: TradeUiState) {
        val ctx = requireContext()
        val rec = state.recommendation
        val price = state.livePrice
        val pct24h = state.change24h

        // 1. Header
        binding.btnSymbolPicker.text = "${state.activeSymbol} ▾"
        UiExtensions.applySelectablePill(binding.btnModeFutures, state.marketMode == MarketMode.FUTURES)
        UiExtensions.applySelectablePill(binding.btnModeSpot, state.marketMode == MarketMode.SPOT)
        binding.btnLeveragePicker.text = if (state.marketMode == MarketMode.SPOT) "1x" else "${state.leverage}x ▾"
        binding.btnLeveragePicker.alpha = if (state.marketMode == MarketMode.SPOT) 0.5f else 1.0f

        binding.tvTradeLivePrice.text = PriceFormatter.formatSmartPrice(price)
        val priceColor = when {
            state.priceDirection > 0 -> ContextCompat.getColor(ctx, R.color.bull_green)
            state.priceDirection < 0 -> ContextCompat.getColor(ctx, R.color.bear_red)
            else -> UiExtensions.pnlColor(ctx, pct24h)
        }
        binding.tvTradeLivePrice.setTextColor(priceColor)
        binding.tvTradeChangePct.text = UiExtensions.formatSignedPct(pct24h)
        if (pct24h >= 0.0) {
            binding.tvTradeChangePct.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvTradeChangePct.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            binding.tvTradeChangePct.setBackgroundResource(R.drawable.bg_pill_bear)
            binding.tvTradeChangePct.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }

        binding.tvTradeTierBadge.text = "${state.capTierLabel} • ${state.account.quoteCurrency}"
        binding.tvTrade24hHigh.text = "Cao 24h: ${PriceFormatter.formatSmartPrice(state.high24h)}"
        binding.tvTrade24hLow.text = "Thấp 24h: ${PriceFormatter.formatSmartPrice(state.low24h)}"
        binding.tvTrade24hVol.text = if (state.volumeUsdt > 0.0) {
            "KL 24h: $${PriceFormatter.formatCompactUsd(state.volumeUsdt)}"
        } else {
            "Nguồn: ${state.platform.shortBadge}"
        }
        binding.btnMt5QuickGuide.visibility = if (state.platform.isMt5) View.VISIBLE else View.GONE

        listOf(
            "1m" to binding.chipTf1m,
            "5m" to binding.chipTf5m,
            "15m" to binding.chipTf15m,
            "30m" to binding.chipTf30m,
            "1h" to binding.chipTf1h,
            "4h" to binding.chipTf4h,
            "1d" to binding.chipTf1d
        ).forEach { (tf, chip) ->
            UiExtensions.applySelectablePill(chip, state.timeframe.equals(tf, ignoreCase = true))
        }

        // 2. Dual-Mode Live TradingView Chart + EMA legend + RAM Saver Fallback
        renderChartSection(state)

        // 3. AI Plan Quick Strip
        if (rec != null) {
            UiExtensions.applyGradeBadge(binding.tvPlanGradeBadge, rec.signalGrade)
            UiExtensions.applySideBadge(
                binding.tvPlanSideBadge,
                rec.recommendedSide,
                if (rec.recommendedSide == TradeSide.LONG) "▲ " else "▼ "
            )
            binding.tvPlanVerdict.text = String.format(
                Locale.US,
                "%d/100 điểm • Thắng %d%% • R:R 1:%.2f • %s",
                rec.confluenceScore,
                rec.winProbability,
                rec.rrRatio,
                rec.actionVerdict
            )
            val unitText = if (rec.isLotUnit) "Lot" else state.platform.unitLabel
            binding.tvPlanEntryMeta.text =
                "Entry: ${PriceFormatter.formatSmartPrice(rec.recommendedEntry)} • " +
                    "SL: ${PriceFormatter.formatSmartPrice(rec.stopLoss)} • " +
                    "Đề xuất: ${PriceFormatter.formatAmount(rec.suggestedAmount, rec.isLotUnit)} $unitText"
            val vf = rec.volumeFlow
            val vfBuy = vf.buyVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 50.0
            val vfSell = vf.sellVolumePct.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: (100.0 - vfBuy)
            val vfCmf = vf.cmf20.takeIf { it.isFinite() } ?: 0.0
            val vfRvol = vf.rvol.takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
            val domShort = when (vf.dominanceSide) {
                VolumeDominanceSide.BUYERS -> "Phe Mua ưu thế"
                VolumeDominanceSide.SELLERS -> "Phe Bán ưu thế"
                VolumeDominanceSide.BALANCED -> "Mua-Bán cân bằng"
            }
            binding.tvTradeVolumeFlowStrip.text = String.format(
                Locale.US,
                "📊 Volume: Mua %.0f%% / Bán %.0f%% (%s) • Dòng tiền: %s (%+.2f CMF) • Thanh khoản: %s (RVOL %.1fx)",
                vfBuy,
                vfSell,
                domShort,
                vf.moneyFlowPhaseVi,
                vfCmf,
                vf.liquidityTierVi,
                vfRvol
            )
            val stripColorRes = when (vf.dominanceSide) {
                VolumeDominanceSide.BUYERS -> R.color.bull_green
                VolumeDominanceSide.SELLERS -> R.color.bear_red
                VolumeDominanceSide.BALANCED -> R.color.binance_gold
            }
            binding.tvTradeVolumeFlowStrip.setTextColor(ContextCompat.getColor(ctx, stripColorRes))
            renderMtfStrip(rec.mtf)
            renderPlaybookStrip(rec)
            binding.tvQuickTp1.text = "${PriceFormatter.formatSmartPrice(rec.tp1Price)} (${UiExtensions.formatSignedPct(rec.tp1Pct)})"
            binding.tvQuickTp2.text = "${PriceFormatter.formatSmartPrice(rec.tp2Price)} (${UiExtensions.formatSignedPct(rec.tp2Pct)})"
            binding.tvQuickTp3.text = "${PriceFormatter.formatSmartPrice(rec.tp3Price)} (${UiExtensions.formatSignedPct(rec.tp3Pct)})"

            val currentKey = ticketKey(state.platform, rec.symbol, rec.timeframe)
            if (lastRenderedSymbolTf != currentKey &&
                !hasAnyTicketFocus() &&
                userEditedTicketForKey != currentKey
            ) {
                applyRecommendationToTicket(rec, state.selectedTpTier)
                lastRenderedSymbolTf = currentKey
            }
        } else {
            binding.tvPlanVerdict.text = "Đang phân tích 8 Lớp & Smart Money ICT cho ${state.activeSymbol} (${state.timeframe.uppercase(Locale.US)})..."
            binding.tvPlanEntryMeta.text = "Vui lòng đợi tín hiệu hoàn tất trong giây lát."
            binding.tvTradeVolumeFlowStrip.text = "📊 Đang đồng bộ Volume Mua/Bán, dòng tiền CMF/MFI & thanh khoản..."
            binding.tvTradeVolumeFlowStrip.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            binding.tvTradeMtfStrip.visibility = View.GONE
            binding.tvTradePlaybookStrip.visibility = View.GONE
            binding.tvQuickTp1.text = "--"
            binding.tvQuickTp2.text = "--"
            binding.tvQuickTp3.text = "--"
        }
        updateTpSelectionVisuals(state.selectedTpTier)
        binding.btnApplyBotPlan.isEnabled = !state.isApplyingBotPlan
        binding.btnApplyBotPlan.alpha = if (state.isApplyingBotPlan) 0.72f else 1.0f
        binding.btnApplyBotPlan.text = if (state.isApplyingBotPlan) {
            "⏳ Đang nạp..."
        } else {
            "⚡ Nạp Chuẩn Bot"
        }

        // 4. Order Ticket (Clean label-above-input + inline timeframe selector across all 5 platforms)
        listOf(
            "1m" to binding.chipOrderTf1m,
            "5m" to binding.chipOrderTf5m,
            "15m" to binding.chipOrderTf15m,
            "30m" to binding.chipOrderTf30m,
            "1h" to binding.chipOrderTf1h,
            "4h" to binding.chipOrderTf4h,
            "1d" to binding.chipOrderTf1d
        ).forEach { (tf, chip) ->
            UiExtensions.applySelectablePill(chip, state.timeframe.equals(tf, ignoreCase = true))
        }
        renderManualOrderTfSuggestionHint(state, rec)
        val isLot = state.marketLimits.isLotUnit || state.platform.isMt5
        val amountLabel = if (isLot) "Khối lượng (Lot)" else "Khối lượng (${state.platform.unitLabel})"
        if (binding.tvAmountLabel.text?.toString() != amountLabel) {
            binding.tvAmountLabel.text = amountLabel
        }
        if (state.allocatedCapitalUsd > 0.0) {
            binding.tvTicketAvail.text =
                "Khả dụng (Vốn cấp): ${PriceFormatter.formatUsdt(state.effectiveAvailableUsd)} / Ví ${PriceFormatter.formatUsdt(state.account.availableBalance)} ${state.account.quoteCurrency}"
            binding.tvTicketAvail.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            binding.tvTicketAvail.text =
                "Khả dụng: ${PriceFormatter.formatUsdt(state.account.availableBalance)} ${state.account.quoteCurrency}"
            binding.tvTicketAvail.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }

        val isSpot = state.marketMode == MarketMode.SPOT
        binding.tvSpotHint.visibility = if (isSpot) View.VISIBLE else View.GONE
        updateSelectedSideVisuals(state.selectedSide, isSpot = isSpot)

        recalculateRiskPreview()

        // 5. Inline Open Positions Card
        val posCount = state.positions.size
        binding.tvInlinePosTitle.text = "📌 Lệnh Đang Vào ($posCount)"
        val pnlStr = PriceFormatter.formatUsdt(state.account.unrealizedPnl, signed = true)
        binding.tvInlinePosPnl.text = "PnL: $pnlStr ${state.account.quoteCurrency}"
        binding.tvInlinePosPnl.setTextColor(UiExtensions.pnlColor(ctx, state.account.unrealizedPnl))

        if (state.backgroundSessions.isNotEmpty()) {
            binding.tvTradeBgSessionsBanner.visibility = View.VISIBLE
            binding.tvTradeBgSessionsBanner.text =
                UiExtensions.formatBackgroundSessionsBannerText(state.backgroundSessions)
        } else {
            binding.tvTradeBgSessionsBanner.visibility = View.GONE
            backgroundSessionsDialog?.dismiss()
            backgroundSessionsDialog = null
        }

        positionsAdapter?.submitList(state.positions)
        binding.tvTradePosEmpty.visibility = if (state.positions.isEmpty()) View.VISIBLE else View.GONE
        if (state.positions.isEmpty()) {
            binding.tvTradePosEmpty.text = if (state.backgroundSessions.isNotEmpty()) {
                "Phiên hiện tại chưa có vị thế mở (xem banner vàng bên trên để chuyển qua phiên đang có lệnh chạy nền)."
            } else {
                "Chưa có lệnh đang mở. Đặt lệnh ở phiếu trên hoặc bật Auto Bot."
            }
        }
        binding.rvTradePositions.visibility = if (state.positions.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun renderChartSection(state: TradeUiState) {
        val rec = state.recommendation
        val lastCandle = state.candles.lastOrNull()
        val e21 = rec?.ema21?.takeIf { it > 0.0 } ?: lastCandle?.ema21?.takeIf { it.isFinite() } ?: 0.0
        val e50 = rec?.ema50?.takeIf { it > 0.0 } ?: lastCandle?.ema50?.takeIf { it.isFinite() } ?: 0.0
        val e200 = rec?.ema200?.takeIf { it > 0.0 } ?: lastCandle?.ema200?.takeIf { it.isFinite() } ?: 0.0
        binding.tvLegendEma21.text = "● E21: ${PriceFormatter.formatSmartPrice(e21)}"
        binding.tvLegendEma50.text = "● E50: ${PriceFormatter.formatSmartPrice(e50)}"
        binding.tvLegendEma200.text = "● E200: ${PriceFormatter.formatSmartPrice(e200)}"

        if (state.platform.isMt5) {
            UiExtensions.applyExnessChartPill(binding.btnChartModeToggle, state.isExnessLiveFeed)
        } else {
            UiExtensions.applyChartModePill(binding.btnChartModeToggle, state.chartMode)
        }
        renderTradingViewChart(state, e21, e50, e200)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderTradingViewChart(
        state: TradeUiState,
        ema21: Double,
        ema50: Double,
        ema200: Double
    ) {
        val isMt5 = state.platform.isMt5
        val effectiveMode = if (isMt5) ChartRenderMode.BOT_STRUCTURE else state.chartMode
        val exnessQuote = if (isMt5) state.exnessQuote else null

        if (isMt5) {
            val tfUpper = state.timeframe.uppercase(Locale.US)
            binding.tvChartSourceBadge.text = when {
                state.isExnessLiveFeed && exnessQuote != null &&
                    exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0 ->
                    "⚡ Exness MT5 • ${state.activeSymbol} $tfUpper • Bid ${PriceFormatter.formatSmartPrice(exnessQuote.bid)} / Ask ${PriceFormatter.formatSmartPrice(exnessQuote.ask)}"
                state.isExnessLiveFeed ->
                    "⚡ Exness MT5 • ${state.activeSymbol} $tfUpper"
                exnessQuote != null && exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0 ->
                    "📡 Spot BBO • ${state.activeSymbol} $tfUpper • Bid ${PriceFormatter.formatSmartPrice(exnessQuote.bid)} / Ask ${PriceFormatter.formatSmartPrice(exnessQuote.ask)}"
                else ->
                    "⚡ Biểu Đồ Exness MT5 • ${state.activeSymbol} $tfUpper (Chạm kết nối Bridge)"
            }
        } else {
            val syncSource = when (state.platform) {
                TradingPlatform.BINANCE -> "Đồng bộ 100% Binance"
                else -> "Đồng bộ ${state.platform.shortBadge}"
            }
            binding.tvChartSourceBadge.text = if (effectiveMode == ChartRenderMode.BOT_STRUCTURE) {
                "📊 ${state.activeSymbol} • ${state.timeframe.uppercase(Locale.US)} ($syncSource)"
            } else {
                "📊 ${state.tradingViewSymbol} ($syncSource)"
            }
        }

        if (!state.tradingViewAllowed) {
            binding.tradingViewContainer.visibility = View.GONE
            binding.layoutRamSaverChart.visibility = View.VISIBLE
            binding.tvRamSaverTitle.text = if (isMt5) {
                "⚡ Chế Độ Tiết Kiệm RAM (Biểu Đồ Exness MT5 Tạm Tắt)"
            } else {
                "⚡ Chế Độ Tiết Kiệm RAM (TradingView Tạm Tắt)"
            }
            binding.btnEnableTvFromChart.text = if (isMt5) {
                "⚡ Bật Lại Biểu Đồ Exness MT5"
            } else {
                "📈 Bật Lại Biểu Đồ TradingView"
            }
            destroyLazyWebView()

            binding.tvRamSaverPriceEma.text =
                "Giá: ${PriceFormatter.formatSmartPrice(state.livePrice)} • " +
                    "E21: ${PriceFormatter.formatSmartPrice(ema21)} • " +
                    "E50: ${PriceFormatter.formatSmartPrice(ema50)} • " +
                    "E200: ${PriceFormatter.formatSmartPrice(ema200)}"

            val activePos = state.positions.firstOrNull { it.symbol.equals(state.activeSymbol, ignoreCase = true) }
            val rec = state.recommendation
            binding.tvRamSaverLevels.text = when {
                activePos != null -> {
                    val slTag = if (activePos.trailingActivated) "Trail SL" else "SL"
                    "Vị thế ${activePos.side.id}: Entry ${PriceFormatter.formatSmartPrice(activePos.entryPrice)} • " +
                        "$slTag ${PriceFormatter.formatSmartPrice(activePos.stopLoss)} • " +
                        "TP ${PriceFormatter.formatSmartPrice(activePos.takeProfit)}"
                }
                rec != null -> {
                    "Bot ${rec.recommendedSide.id}: Entry ${PriceFormatter.formatSmartPrice(rec.recommendedEntry)} • " +
                        "SL ${PriceFormatter.formatSmartPrice(rec.stopLoss)} • " +
                        "TP2 ${PriceFormatter.formatSmartPrice(rec.tp2Price)}"
                }
                else -> "Đang tải kế hoạch giao dịch 8 Lớp & ICT cho ${state.activeSymbol}..."
            }
            return
        }

        binding.layoutRamSaverChart.visibility = View.GONE
        binding.tradingViewContainer.visibility = View.VISIBLE

        if (fullscreenDialogOpen) {
            destroyLazyWebView()
            return
        }

        val web = lazyWebView ?: WebView(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = UiExtensions.createSafeTradingViewWebViewClient(
                onPageReady = { url -> onWebViewPageReady(url) }
            )
            setBackgroundColor(0xFF0B0E11.toInt())
            binding.tradingViewContainer.removeAllViews()
            binding.tradingViewContainer.addView(this)
            lazyWebView = this
        }

        if (effectiveMode == ChartRenderMode.BOT_STRUCTURE) {
            lastTvKey = ""
            if (loadedMode != ChartRenderMode.BOT_STRUCTURE) {
                loadedMode = ChartRenderMode.BOT_STRUCTURE
                botHtmlReady = false
                lastStructureFullKey = ""
                lastStructureTickKey = ""
                val activePos = state.positions.firstOrNull {
                    it.symbol.equals(state.activeSymbol, ignoreCase = true)
                }
                val initialJson = ChartStructureOverlayBuilder.buildPayloadJson(
                    symbol = state.activeSymbol,
                    timeframe = state.timeframe,
                    candles = state.candles,
                    livePrice = state.livePrice,
                    recommendation = state.recommendation,
                    activePosition = activePos,
                    exnessQuote = exnessQuote
                )
                val html = TradingViewLightweightHtml.buildHtml(requireContext(), initialJson)
                web.loadDataWithBaseURL(
                    TradingViewLightweightHtml.BASE_URL,
                    html,
                    "text/html",
                    "UTF-8",
                    null
                )
            } else if (botHtmlReady) {
                pushBotStructureToWebView(web, state)
            }
        } else {
            // Binance platform (Spot & Futures)
            botHtmlReady = false
            lastStructureFullKey = ""
            lastStructureTickKey = ""
            val tvKey = "TV_WEB|${state.tradingViewSymbol}|${state.timeframe}"
            if (loadedMode != ChartRenderMode.TV_WEB || tvKey != lastTvKey) {
                loadedMode = ChartRenderMode.TV_WEB
                lastTvKey = tvKey
                val html = UiExtensions.buildTradingViewEmbedHtml(
                    tvSymbol = state.tradingViewSymbol,
                    timeframe = state.timeframe,
                    showSideToolbar = false
                )
                web.loadDataWithBaseURL("https://s3.tradingview.com", html, "text/html", "UTF-8", null)
            }
        }
    }

    private fun onWebViewPageReady(url: String?) {
        val web = lazyWebView ?: return
        if (_binding == null || fullscreenDialogOpen || !latestState.tradingViewAllowed) return
        if (loadedMode == ChartRenderMode.BOT_STRUCTURE) {
            if (url != null && url.contains("tradingview.com", ignoreCase = true)) return
            botHtmlReady = true
            lastStructureFullKey = ""
            lastStructureTickKey = ""
            pushBotStructureToWebView(web, latestState)
        }
    }

    private fun pushBotStructureToWebView(web: WebView, state: TradeUiState) {
        val activePos = state.positions.firstOrNull {
            it.symbol.equals(state.activeSymbol, ignoreCase = true)
        }
        val rec = state.recommendation
        val lastCandle = state.candles.lastOrNull()
        val exnessQuote = if (state.platform.isMt5) state.exnessQuote else null

        val recKey = if (rec == null) {
            "none"
        } else {
            "${rec.symbol}|${rec.timeframe}|${rec.recommendedSide.id}|${rec.recommendedEntry}|" +
                "${rec.pullbackEntry}|${rec.stopLoss}|${rec.tp2Price}|${rec.trendStatus}|" +
                "${rec.ict.bullObLow}|${rec.ict.bullObHigh}|${rec.ict.bearObLow}|${rec.ict.bearObHigh}|" +
                "${rec.ict.bullFvgLow}|${rec.ict.bullFvgHigh}|${rec.ict.bearFvgLow}|${rec.ict.bearFvgHigh}|" +
                "${rec.ict.bullOte62}|${rec.ict.bullOte79}|${rec.ict.bearOte62}|${rec.ict.bearOte79}"
        }
        val posKey = if (activePos == null) {
            "none"
        } else {
            "${activePos.id}|${activePos.side.id}|${activePos.entryPrice}|${activePos.takeProfit}"
        }
        val fullKey = "${state.platform.id}|${state.isExnessLiveFeed}|${state.activeSymbol}|${state.timeframe}|${state.candles.size}|" +
            "${lastCandle?.timestampMs ?: 0L}|$recKey|$posKey"
        val exnessKey = if (exnessQuote != null && exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0) {
            "${exnessQuote.isLiveExness}|${PriceFormatter.formatRawPrice(exnessQuote.bid)}|${PriceFormatter.formatRawPrice(exnessQuote.ask)}"
        } else {
            "none"
        }
        val tickKey = "${PriceFormatter.formatRawPrice(state.livePrice)}|" +
            "${PriceFormatter.formatRawPrice(activePos?.stopLoss ?: 0.0)}|" +
            "${activePos?.breakevenActivated ?: false}|${activePos?.trailingActivated ?: false}|" +
            "${activePos?.trailingReason.orEmpty()}|$exnessKey"

        if (fullKey != lastStructureFullKey) {
            lastStructureFullKey = fullKey
            lastStructureTickKey = tickKey
            val json = ChartStructureOverlayBuilder.buildPayloadJson(
                symbol = state.activeSymbol,
                timeframe = state.timeframe,
                candles = state.candles,
                livePrice = state.livePrice,
                recommendation = rec,
                activePosition = activePos,
                exnessQuote = exnessQuote
            )
            val safeJson = TradingViewLightweightHtml.sanitizeJsonForJs(json)
            web.evaluateJavascript("window.quantSetFullData && window.quantSetFullData($safeJson);", null)
        } else if (tickKey != lastStructureTickKey) {
            lastStructureTickKey = tickKey
            val tickJson = ChartStructureOverlayBuilder.buildLiveTickJson(
                candles = state.candles,
                livePrice = state.livePrice,
                recommendation = rec,
                activePosition = activePos,
                exnessQuote = exnessQuote,
                timeframe = state.timeframe,
                chartKey = ChartStructureOverlayBuilder.buildChartKey(state.activeSymbol, state.timeframe)
            )
            val safeTickJson = TradingViewLightweightHtml.sanitizeJsonForJs(tickJson)
            web.evaluateJavascript("window.quantUpdateLiveTick && window.quantUpdateLiveTick($safeTickJson);", null)
        }
    }

    private fun destroyLazyWebView() {
        val web = lazyWebView
        lazyWebView = null
        loadedMode = null
        botHtmlReady = false
        lastTvKey = ""
        lastStructureFullKey = ""
        lastStructureTickKey = ""
        if (web == null) return
        web.stopLoading()
        web.loadUrl("about:blank")
        web.clearHistory()
        web.clearCache(false)
        web.removeAllViews()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        _binding?.tradingViewContainer?.removeAllViews()
    }

    private fun renderMtfStrip(mtf: MultiTimeframeAnalysis) {
        val ctx = requireContext()
        if (mtf.snapshots.isEmpty()) {
            binding.tvTradeMtfStrip.visibility = View.GONE
            return
        }
        val snapsText = mtf.snapshots.joinToString(" • ") { formatMtfSnapshotShort(it) }
        val alignUpper = mtf.htfAlignment.uppercase(Locale.US)
        val alignIcon = when (alignUpper) {
            "ALIGNED" -> "✅"
            "COUNTER_TREND" -> "⚠️"
            else -> "⚖️"
        }
        val alignLabel = when (alignUpper) {
            "ALIGNED" -> "Đồng pha khung lớn"
            "COUNTER_TREND" -> "Ngược sóng khung lớn"
            else -> "Khung lớn trung tính"
        }
        val stylePart = if (mtf.entryStyleVi.isNotBlank()) " • ${mtf.entryStyleVi}" else ""
        binding.tvTradeMtfStrip.visibility = View.VISIBLE
        binding.tvTradeMtfStrip.text = "🧭 MTF: $snapsText | $alignIcon $alignLabel$stylePart"
        val colorRes = when (alignUpper) {
            "ALIGNED" -> R.color.bull_green
            "COUNTER_TREND" -> R.color.bear_red
            else -> R.color.text_muted
        }
        binding.tvTradeMtfStrip.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }

    private fun formatMtfSnapshotShort(snap: TimeframeBiasSnapshot): String {
        val tfUpper = snap.timeframe.uppercase(Locale.US)
        val biasUpper = snap.bias.uppercase(Locale.US)
        return when (biasUpper) {
            "BULLISH", "UP", "LONG" -> "$tfUpper ▲ Tăng"
            "BEARISH", "DOWN", "SHORT" -> "$tfUpper ▼ Giảm"
            else -> "$tfUpper ▬ ${snap.trendLabelVi.ifBlank { "Đi ngang" }}"
        }
    }

    private fun renderPlaybookStrip(rec: TradeRecommendation) {
        val ctx = requireContext()
        val pb = rec.playbook
        if (pb.summaryVi.isBlank()) {
            binding.tvTradePlaybookStrip.visibility = View.GONE
            return
        }
        val srPart = if (pb.hardSupport > 0.0 && pb.hardResistance > 0.0) {
            " • Cản cứng ${PriceFormatter.formatSmartPrice(pb.hardSupport)} / ${PriceFormatter.formatSmartPrice(pb.hardResistance)}"
        } else {
            ""
        }
        val ma200Part = if (pb.ma200DynamicZoneVi.isNotBlank()) " • ${pb.ma200DynamicZoneVi}" else ""
        val firstWarn = pb.warningsVi.firstOrNull()
        val text = if (firstWarn != null && (pb.isM1EarlySignalOnly || pb.isFakeBreakTrapFor(rec.recommendedSide) || pb.chartPattern == "BROADENING_LOA")) {
            "📘 ${pb.summaryVi}$srPart\n$firstWarn"
        } else {
            "📘 Playbook: ${pb.summaryVi}$srPart$ma200Part"
        }
        binding.tvTradePlaybookStrip.visibility = View.VISIBLE
        binding.tvTradePlaybookStrip.text = text
        val colorRes = when {
            pb.isFakeBreakTrapFor(rec.recommendedSide) || (pb.chartPattern == "BROADENING_LOA" && !pb.patternCompleted) -> R.color.bear_red
            pb.isM1EarlySignalOnly || pb.isMidRangeChop -> R.color.binance_gold
            pb.hasDinosaurVolume || pb.candleSignalType.startsWith("REVERSAL_") || pb.candleSignalType.startsWith("CONTINUATION_") -> R.color.bull_green
            else -> R.color.text_secondary
        }
        binding.tvTradePlaybookStrip.setTextColor(ContextCompat.getColor(ctx, colorRes))
    }

    private fun renderManualOrderTfSuggestionHint(state: TradeUiState, rec: TradeRecommendation?) {
        val ctx = requireContext()
        val tfUpper = state.timeframe.uppercase(Locale.US)
        if (rec == null) {
            binding.tvTicketTfSuggestionHint.text = "⏳ Đang tính SL/TP theo khung $tfUpper..."
            binding.tvTicketTfSuggestionHint.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            return
        }
        val (tpLabel, tpPrice, tpPct) = when (state.selectedTpTier) {
            1 -> Triple("TP1", rec.tp1Price, rec.tp1Pct)
            3 -> Triple("TP3", rec.tp3Price, rec.tp3Pct)
            else -> Triple("TP2", rec.tp2Price, rec.tp2Pct)
        }
        val style = UiExtensions.timeframeStyleLabel(rec.timeframe)
        val slPctAbs = abs(rec.slPct)
        val tpPctAbs = abs(tpPct)
        val rrDisplay = if (slPctAbs > 0.0001) tpPctAbs / slPctAbs else rec.rrRatio
        binding.tvTicketTfSuggestionHint.text = String.format(
            Locale.US,
            "✨ Gợi ý khung %s (%s): SL %s (-%.2f%%) • %s %s (+%.2f%%) • R:R 1:%.2f",
            tfUpper,
            style,
            PriceFormatter.formatSmartPrice(rec.stopLoss),
            slPctAbs,
            tpLabel,
            PriceFormatter.formatSmartPrice(tpPrice),
            tpPctAbs,
            rrDisplay
        )
        binding.tvTicketTfSuggestionHint.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
    }

    private fun updateTpSelectionVisuals(tier: Int) {
        binding.btnSelectTp1.setBackgroundResource(if (tier == 1) R.drawable.bg_card_selected_gold else R.drawable.bg_input_box)
        binding.btnSelectTp2.setBackgroundResource(if (tier == 2) R.drawable.bg_card_selected_gold else R.drawable.bg_input_box)
        binding.btnSelectTp3.setBackgroundResource(if (tier == 3) R.drawable.bg_card_selected_gold else R.drawable.bg_input_box)
    }

    private fun updateSelectedSideVisuals(selectedSide: TradeSide, isSpot: Boolean) {
        val ctx = context ?: return
        val b = _binding ?: return
        val effectiveSide = if (isSpot) TradeSide.LONG else selectedSide
        val goldStroke = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.binance_gold))
        val transparentStroke = ColorStateList.valueOf(ContextCompat.getColor(ctx, android.R.color.transparent))
        val strokePx = dpToPx(2f)

        UiExtensions.applySideBadge(
            b.tvTicketSideBadge,
            effectiveSide,
            if (effectiveSide == TradeSide.LONG) "⚡ Bot: ▲ " else "⚡ Bot: ▼ "
        )

        val isLongSelected = effectiveSide == TradeSide.LONG
        b.btnOpenLong.strokeColor = if (isLongSelected) goldStroke else transparentStroke
        b.btnOpenLong.strokeWidth = if (isLongSelected) strokePx else 0
        b.btnOpenLong.alpha = if (isLongSelected) 1.0f else 0.72f
        b.btnOpenLong.text = if (isLongSelected) "⚡ VÀO LỆNH LONG" else "▲ VÀO LỆNH LONG"

        b.btnOpenShort.isEnabled = !isSpot
        b.btnOpenShort.strokeColor = if (!isLongSelected && !isSpot) goldStroke else transparentStroke
        b.btnOpenShort.strokeWidth = if (!isLongSelected && !isSpot) strokePx else 0
        b.btnOpenShort.alpha = when {
            isSpot -> 0.38f
            !isLongSelected -> 1.0f
            else -> 0.72f
        }
        b.btnOpenShort.text = if (!isLongSelected && !isSpot) "⚡ VÀO LỆNH SHORT" else "▼ VÀO LỆNH SHORT"
    }

    private fun applyTpOnly(rec: TradeRecommendation, tier: Int) {
        val tp = when (tier) {
            1 -> rec.tp1Price
            3 -> rec.tp3Price
            else -> rec.tp2Price
        }
        binding.etTakeProfit.clearFocus()
        isProgrammaticTicketUpdate = true
        try {
            binding.etTakeProfit.setText(formatInputPrice(tp))
        } finally {
            isProgrammaticTicketUpdate = false
        }
        recalculateRiskPreview()
    }

    private fun applyRecommendationToTicket(rec: TradeRecommendation, tier: Int) {
        val tp = when (tier) {
            1 -> rec.tp1Price
            3 -> rec.tp3Price
            else -> rec.tp2Price
        }
        val isLot = rec.isLotUnit || latestState.marketLimits.isLotUnit || latestState.platform.isMt5
        val safeAmount = if (rec.suggestedAmount.isFinite() && rec.suggestedAmount > 0.0) {
            rec.suggestedAmount
        } else {
            latestState.marketLimits.minAmount.takeIf { it.isFinite() && it > 0.0 }
                ?: if (isLot) 0.01 else 0.001
        }
        isProgrammaticTicketUpdate = true
        try {
            binding.etAmount.error = null
            binding.etAmount.setText(formatInputAmount(safeAmount, isLot))
            binding.etStopLoss.setText(formatInputPrice(rec.stopLoss))
            binding.etTakeProfit.setText(formatInputPrice(tp))
        } finally {
            isProgrammaticTicketUpdate = false
        }
        recalculateRiskPreview()
    }

    private fun fillAmountByBalancePct(pct: Double) {
        val state = latestState
        val limits = state.marketLimits
        val avail = (if (state.allocatedCapitalUsd > 0.0) state.effectiveAvailableUsd else state.account.availableBalance)
            .coerceAtLeast(0.0)
        val price = if (state.livePrice > 0.0) state.livePrice else (state.recommendation?.currentPrice ?: 0.0)
        if (avail <= 0.0 || price <= 0.0) {
            if (avail <= 0.0 && state.allocatedCapitalUsd > 0.0) {
                UiExtensions.showQuantSnackbar(
                    binding.root,
                    "Vốn cấp khả dụng hiện tại đã dùng hết (${PriceFormatter.formatUsdt(state.effectiveAvailableUsd)} ${state.account.quoteCurrency}).",
                    isError = true
                )
            }
            return
        }

        val lev = if (state.marketMode == MarketMode.SPOT) 1 else state.leverage.coerceAtLeast(1)
        val isLot = limits.isLotUnit || state.platform.isMt5
        val marginBudget = avail * pct

        val contractSize = limits.contractSize.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val rawMarginPerUnit = limits.marginPerUnit.takeIf { it.isFinite() && it > 0.0 } ?: (price * contractSize)
        val unitMargin = (rawMarginPerUnit / lev).coerceAtLeast(1e-8)

        val rawAmount = marginBudget / unitMargin
        val floored = PriceFormatter.floorAmount(rawAmount, isLot)
        if (floored <= 0.0) {
            val unitLabel = if (isLot) "Lot" else state.platform.unitLabel
            UiExtensions.showQuantSnackbar(
                binding.root,
                "Số dư khả dụng chưa đủ ký quỹ cho khối lượng tối thiểu (${PriceFormatter.formatAmount(limits.minAmount, isLot)} $unitLabel).",
                isError = true
            )
            return
        }
        isProgrammaticTicketUpdate = true
        try {
            binding.etAmount.setText(PriceFormatter.formatAmount(floored, isLot))
            userEditedTicketForKey = ticketKey(
                latestState.platform,
                latestState.activeSymbol,
                latestState.timeframe
            )
        } finally {
            isProgrammaticTicketUpdate = false
        }
        recalculateRiskPreview()
    }

    private fun recalculateRiskPreview() {
        val state = latestState
        val limits = state.marketLimits
        val quote = state.account.quoteCurrency
        val price = if (state.livePrice > 0.0) state.livePrice else (state.recommendation?.currentPrice ?: 0.0)
        val amount = UiExtensions.parseDecimalAmount(binding.etAmount.text?.toString()) ?: 0.0
        val sl = UiExtensions.parseDecimalAmount(binding.etStopLoss.text?.toString()) ?: 0.0
        val tp = UiExtensions.parseDecimalAmount(binding.etTakeProfit.text?.toString()) ?: 0.0

        val lev = if (state.marketMode == MarketMode.SPOT) 1 else state.leverage.coerceAtLeast(1)
        val contractSize = limits.contractSize.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val vpp = limits.valuePerPoint.takeIf { it.isFinite() && it > 0.0 } ?: contractSize
        val rawMarginPerUnit = limits.marginPerUnit.takeIf { it.isFinite() && it > 0.0 } ?: (contractSize * price)
        val margin = if (amount > 0.0 && price > 0.0) {
            (amount * rawMarginPerUnit) / lev
        } else {
            0.0
        }
        val risk = if (amount > 0.0 && price > 0.0 && sl > 0.0) abs(price - sl) * amount * vpp else 0.0
        val reward = if (amount > 0.0 && price > 0.0 && tp > 0.0) abs(tp - price) * amount * vpp else 0.0
        val rr = if (risk > 0.0001) reward / risk else 0.0
        val isLot = limits.isLotUnit || state.platform.isMt5

        binding.tvPreviewMargin.text = "${PriceFormatter.formatUsdt(margin)} $quote"
        if (isLot && price > 0.0) {
            val slPips = if (sl > 0.0) PriceFormatter.priceDeltaToPips(state.activeSymbol, abs(price - sl)) else 0.0
            val tpPips = if (tp > 0.0) PriceFormatter.priceDeltaToPips(state.activeSymbol, abs(tp - price)) else 0.0
            binding.tvPreviewRisk.text = if (risk > 0.0) {
                "-${PriceFormatter.formatUsdt(risk)} $quote (${PriceFormatter.formatPips(-slPips)})"
            } else {
                "--"
            }
            binding.tvPreviewReward.text = if (reward > 0.0) {
                "+${PriceFormatter.formatUsdt(reward)} $quote (${PriceFormatter.formatPips(tpPips)})"
            } else {
                "--"
            }
        } else {
            binding.tvPreviewRisk.text = if (risk > 0.0) "-${PriceFormatter.formatUsdt(risk)} $quote" else "--"
            binding.tvPreviewReward.text = if (reward > 0.0) "+${PriceFormatter.formatUsdt(reward)} $quote" else "--"
        }
        binding.tvPreviewRr.text = if (rr > 0.0) String.format(Locale.US, "1 : %.2f", rr) else "--"
    }

    private fun submitOrder(side: TradeSide) {
        val state = latestState
        if (state.marketMode == MarketMode.SPOT && side == TradeSide.SHORT) return

        val amount = UiExtensions.parseDecimalAmount(binding.etAmount.text?.toString()) ?: 0.0
        val sl = UiExtensions.parseDecimalAmount(binding.etStopLoss.text?.toString()) ?: 0.0
        val tp = UiExtensions.parseDecimalAmount(binding.etTakeProfit.text?.toString()) ?: 0.0

        if (!amount.isFinite() || amount <= 0.0) {
            binding.etAmount.error = "Nhập khối lượng hợp lệ"
            return
        }

        val isLot = state.marketLimits.isLotUnit || state.platform.isMt5
        val unitLabel = if (isLot) "Lot" else state.platform.unitLabel
        val executeOrder = {
            if (isAdded) {
                viewModel.onEvent(TradeUiEvent.PlaceOrder(side = side, amount = amount, stopLoss = sl, takeProfit = tp))
            }
        }

        if (state.env == AccountEnv.MAINNET) {
            val sideText = if (side == TradeSide.LONG) "MUA / LONG" else "BÁN / SHORT"
            UiExtensions.showConfirmDialog(
                context = requireContext(),
                title = "⚠️ Xác Nhận Giao Dịch TIỀN THẬT (MAINNET)",
                message = "Bạn đang ở môi trường ${state.env.labelFor(state.platform)}.\n\n" +
                    "• Cặp: ${state.activeSymbol} (${state.marketMode.id} ${state.leverage}x)\n" +
                    "• Khung thời gian: ${state.timeframe.uppercase(Locale.US)}\n" +
                    "• Chiều: $sideText\n" +
                    "• Khối lượng: ${PriceFormatter.formatAmount(amount, isLot)} $unitLabel\n" +
                    "• Stop-Loss: ${if (sl > 0.0) PriceFormatter.formatSmartPrice(sl) else "Không đặt"}\n" +
                    "• Take-Profit: ${if (tp > 0.0) PriceFormatter.formatSmartPrice(tp) else "Không đặt"}\n\n" +
                    "Xác nhận gửi lệnh trực tiếp lên sàn?",
                positiveText = "Xác Nhận Gửi Lệnh",
                onConfirm = executeOrder
            )
        } else {
            executeOrder()
        }
    }

    private fun confirmClosePosition(pos: PositionItem) {
        val pnl = pos.unrealizedPnl()
        UiExtensions.showConfirmDialog(
            context = requireContext(),
            title = "Đóng Vị Thế ${pos.symbol}?",
            message = "Đóng lệnh ${pos.side.id} ${pos.symbol} theo giá thị trường hiện tại?\n" +
                "PnL ước tính: ${PriceFormatter.formatUsdt(pnl, signed = true)} ${pos.quoteCurrency}",
            positiveText = "✖ Đóng Ngay",
            negativeText = "Giữ Lệnh",
            onConfirm = {
                if (isAdded) {
                    viewModel.onEvent(TradeUiEvent.ClosePosition(pos.id))
                }
            }
        )
    }

    override fun onResume() {
        super.onResume()
        if (!fullscreenDialogOpen) {
            lazyWebView?.onResume()
        }
    }

    override fun onPause() {
        lazyWebView?.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        fullscreenDialogOpen = false
        scrollToTicketRunnable?.let { _binding?.scrollTradeRoot?.removeCallbacks(it) }
        scrollToTicketRunnable = null
        clearTicketHighlightRunnable?.let { _binding?.cardOrderTicket?.removeCallbacks(it) }
        clearTicketHighlightRunnable = null
        _binding?.cardOrderTicket?.animate()?.withEndAction(null)?.cancel()
        backgroundSessionsDialog?.dismiss()
        backgroundSessionsDialog = null
        destroyLazyWebView()
        binding.rvTradePositions.adapter = null
        positionsAdapter = null
        _binding = null
        super.onDestroyView()
    }
}
