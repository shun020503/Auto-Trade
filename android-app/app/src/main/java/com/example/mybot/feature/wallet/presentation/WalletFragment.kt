package com.example.mybot.feature.wallet.presentation

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentWalletBinding
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch

class WalletFragment : Fragment() {

    private var _binding: FragmentWalletBinding? = null
    private val binding get() = _binding!!

    private val viewModel: WalletViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            WalletViewModel(
                marketRepository = c.marketRepository,
                portfolioRepository = c.portfolioRepository,
                navigationBus = c.navigationBus,
                syncWalletUseCase = c.syncWalletUseCase,
                resetDemoWalletUseCase = c.resetDemoWalletUseCase,
                moveSlToBreakevenUseCase = c.moveSlToBreakevenUseCase,
                updatePositionTpSlUseCase = c.updatePositionTpSlUseCase,
                closePositionUseCase = c.closePositionUseCase,
                closeAllPositionsUseCase = c.closeAllPositionsUseCase,
                logger = c.logger
            )
        }
    }

    private var positionAdapter: PositionAdapter? = null
    private var assetAdapter: WalletAssetAdapter? = null
    private var historyAdapter: TradeHistoryAdapter? = null
    private var backgroundSessionsDialog: AlertDialog? = null

    private var latestState: WalletUiState = WalletUiState()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentWalletBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val posAdapter = PositionAdapter(
            onBreakeven = { pos -> viewModel.onEvent(WalletUiEvent.BreakevenPosition(pos.id)) },
            onEditTpSl = { pos ->
                UiExtensions.showEditPositionTpSlDialog(
                    context = requireContext(),
                    inflater = layoutInflater,
                    pos = pos
                ) { newSl, newTp ->
                    viewModel.onEvent(WalletUiEvent.UpdatePositionTpSl(pos.id, newSl, newTp))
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
            onInspectSymbol = { pos -> viewModel.onEvent(WalletUiEvent.InspectPosition(pos.symbol)) }
        )
        val aAdapter = WalletAssetAdapter { asset ->
            viewModel.onEvent(WalletUiEvent.InspectAsset(asset.tradeSymbol))
        }
        val hAdapter = TradeHistoryAdapter { hist ->
            val lastSl = hist.slHistory.lastOrNull()?.newStopLoss ?: 0.0
            UiExtensions.showStopLossHistoryDialog(
                context = requireContext(),
                inflater = layoutInflater,
                symbol = hist.symbol,
                side = hist.side,
                entryPrice = hist.entryPrice,
                currentSl = lastSl,
                quoteCurrency = hist.quoteCurrency,
                exchangeStopOrderId = "",
                history = hist.slHistory
            )
        }
        positionAdapter = posAdapter
        assetAdapter = aAdapter
        historyAdapter = hAdapter

        binding.rvWalletContent.layoutManager = LinearLayoutManager(requireContext())
        binding.rvWalletContent.adapter = posAdapter
        binding.rvWalletContent.itemAnimator = null

        binding.tabWallet.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                viewModel.onEvent(WalletUiEvent.SelectTab(tab?.position ?: 0))
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) = Unit
            override fun onTabReselected(tab: TabLayout.Tab?) = Unit
        })

        binding.chipWalletAll.setOnClickListener {
            viewModel.onEvent(WalletUiEvent.SelectAssetCategory(null))
        }
        binding.chipWalletFutures.setOnClickListener {
            viewModel.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.FUTURES))
        }
        binding.chipWalletSpot.setOnClickListener {
            viewModel.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.SPOT))
        }
        binding.chipWalletEarn.setOnClickListener {
            viewModel.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.EARN))
        }
        binding.chipWalletFunding.setOnClickListener {
            viewModel.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.FUNDING))
        }

        binding.btnSyncWallet.setOnClickListener { viewModel.onEvent(WalletUiEvent.SyncWallet) }
        binding.btnResetDemo.setOnClickListener { confirmResetDemo() }
        binding.btnCloseAllPositions.setOnClickListener { confirmCloseAll() }
        binding.tvWalletBgSessionsBanner.setOnClickListener {
            val bg = latestState.backgroundSessions
            if (bg.isEmpty()) return@setOnClickListener
            if (bg.size == 1) {
                val only = bg[0]
                viewModel.onEvent(WalletUiEvent.SwitchBackgroundSession(only.platform, only.env))
            } else {
                backgroundSessionsDialog?.dismiss()
                backgroundSessionsDialog = UiExtensions.showBackgroundSessionsDialog(requireContext(), bg) { p, e ->
                    if (isAdded && _binding != null) {
                        viewModel.onEvent(WalletUiEvent.SwitchBackgroundSession(p, e))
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
                            is WalletUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun render(state: WalletUiState) {
        val ctx = requireContext()
        val acc = state.account
        val quote = acc.quoteCurrency

        // Hero Equity Card
        binding.tvWalletEnvBadge.text = "${state.platform.shortBadge} • ${if (state.env.isTestnet) "DEMO" else "MAINNET"}"
        if (state.env.isTestnet) {
            binding.tvWalletEnvBadge.setBackgroundResource(R.drawable.bg_pill_gold)
            binding.tvWalletEnvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            binding.tvWalletEnvBadge.setBackgroundResource(R.drawable.bg_pill_bear)
            binding.tvWalletEnvBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }

        binding.tvWalletEquity.text = "${PriceFormatter.formatUsdt(acc.totalEquity)} $quote"
        val roePct = if (acc.walletBalance.isFinite() && acc.walletBalance > 0.0 && acc.unrealizedPnl.isFinite()) {
            (acc.unrealizedPnl / acc.walletBalance) * 100.0
        } else {
            0.0
        }
        binding.tvWalletUnrealizedPill.text =
            "${PriceFormatter.formatUsdt(acc.unrealizedPnl, signed = true)} (${UiExtensions.formatSignedPct(roePct)})"
        if (acc.unrealizedPnl >= 0.0) {
            binding.tvWalletUnrealizedPill.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvWalletUnrealizedPill.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            binding.tvWalletUnrealizedPill.setBackgroundResource(R.drawable.bg_pill_bear)
            binding.tvWalletUnrealizedPill.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }

        binding.tvWalletAvail.text = "${PriceFormatter.formatUsdt(acc.availableBalance)} $quote"
        binding.tvWalletMargin.text = "${PriceFormatter.formatUsdt(acc.marginUsed)} $quote"
        binding.tvWalletRealized.text = "${PriceFormatter.formatUsdt(acc.realizedPnlTotal, signed = true)} $quote"
        binding.tvWalletRealized.setTextColor(UiExtensions.pnlColor(ctx, acc.realizedPnlTotal))
        binding.tvWalletBalance.text = "${PriceFormatter.formatUsdt(acc.walletBalance)} $quote"
        binding.btnResetDemo.visibility = if (state.env.isTestnet) View.VISIBLE else View.GONE

        // Multi-Wallet Breakdown Strip
        val showMultiBreakdown = acc.spotUsdTotal > 0.0 ||
            acc.earnUsdTotal > 0.0 ||
            acc.fundingUsdTotal > 0.0 ||
            (state.platform == TradingPlatform.BINANCE && !state.env.isTestnet)
        if (showMultiBreakdown) {
            val futuresUsd = if (acc.assets.isNotEmpty()) acc.futuresUsdTotal else acc.totalEquity
            val portfolioUsd = if (acc.totalPortfolioUsd > 0.0) {
                acc.totalPortfolioUsd
            } else {
                futuresUsd + acc.spotUsdTotal + acc.earnUsdTotal + acc.fundingUsdTotal
            }
            val fundingPart = if (acc.fundingUsdTotal > 0.0) {
                " • Funding: $${PriceFormatter.formatUsdt(acc.fundingUsdTotal)}"
            } else {
                ""
            }
            binding.tvWalletMultiBreakdown.visibility = View.VISIBLE
            binding.tvWalletMultiBreakdown.text =
                "Tổng Danh Mục (Đa Ví): $${PriceFormatter.formatUsdt(portfolioUsd)} • " +
                    "Futures: $${PriceFormatter.formatUsdt(futuresUsd)} • " +
                    "Spot: $${PriceFormatter.formatUsdt(acc.spotUsdTotal)} • " +
                    "Earn: $${PriceFormatter.formatUsdt(acc.earnUsdTotal)}$fundingPart"
        } else {
            binding.tvWalletMultiBreakdown.visibility = View.GONE
        }

        val tab0Text = "📌 Vị Thế (${state.positions.size})"
        val tab1Text = "💼 Tài Sản (${acc.assets.size})"
        val tab2Text = "📜 Lịch Sử (${state.history.size})"
        binding.tabWallet.getTabAt(0)?.let { if (it.text != tab0Text) it.text = tab0Text }
        binding.tabWallet.getTabAt(1)?.let { if (it.text != tab1Text) it.text = tab1Text }
        binding.tabWallet.getTabAt(2)?.let { if (it.text != tab2Text) it.text = tab2Text }

        if (binding.tabWallet.selectedTabPosition != state.currentTab) {
            binding.tabWallet.getTabAt(state.currentTab)?.select()
        }

        // Category Filter Pills (Visible strictly on Assets tab == 1)
        val allCount = acc.assets.size
        val futuresCount = acc.assets.count { it.category == WalletCategory.FUTURES }
        val spotCount = acc.assets.count { it.category == WalletCategory.SPOT }
        val earnCount = acc.assets.count { it.category == WalletCategory.EARN }
        val fundingCount = acc.assets.count { it.category == WalletCategory.FUNDING }

        binding.chipWalletAll.text = "Tất Cả ($allCount)"
        binding.chipWalletFutures.text = "Futures ($futuresCount)"
        binding.chipWalletSpot.text = "Spot ($spotCount)"
        binding.chipWalletEarn.text = "Earn ($earnCount)"
        binding.chipWalletFunding.text = "Funding ($fundingCount)"
        binding.chipWalletFunding.visibility =
            if (fundingCount > 0 || !state.env.isTestnet) View.VISIBLE else View.GONE

        UiExtensions.applySelectablePill(binding.chipWalletAll, state.selectedAssetCategory == null)
        UiExtensions.applySelectablePill(binding.chipWalletFutures, state.selectedAssetCategory == WalletCategory.FUTURES)
        UiExtensions.applySelectablePill(binding.chipWalletSpot, state.selectedAssetCategory == WalletCategory.SPOT)
        UiExtensions.applySelectablePill(binding.chipWalletEarn, state.selectedAssetCategory == WalletCategory.EARN)
        UiExtensions.applySelectablePill(binding.chipWalletFunding, state.selectedAssetCategory == WalletCategory.FUNDING)

        binding.scrollAssetCategories.visibility = if (state.currentTab == 1) View.VISIBLE else View.GONE

        val targetAdapter = when (state.currentTab) {
            0 -> positionAdapter
            1 -> assetAdapter
            else -> historyAdapter
        }
        if (targetAdapter != null && binding.rvWalletContent.adapter !== targetAdapter) {
            binding.rvWalletContent.adapter = targetAdapter
        }

        if (state.currentTab == 0 && state.backgroundSessions.isNotEmpty()) {
            binding.tvWalletBgSessionsBanner.visibility = View.VISIBLE
            binding.tvWalletBgSessionsBanner.text =
                UiExtensions.formatBackgroundSessionsBannerText(state.backgroundSessions)
        } else {
            binding.tvWalletBgSessionsBanner.visibility = View.GONE
            backgroundSessionsDialog?.dismiss()
            backgroundSessionsDialog = null
        }

        when (state.currentTab) {
            0 -> {
                positionAdapter?.submitList(state.positions)
                binding.layoutCloseAllBar.visibility = if (state.positions.isNotEmpty()) View.VISIBLE else View.GONE
                binding.tvOpenPosSummary.text = "Đang mở ${state.positions.size} vị thế • Tự động theo dõi SL/TP"
                binding.layoutWalletEmpty.visibility = if (state.positions.isEmpty()) View.VISIBLE else View.GONE
                binding.tvWalletEmptyTitle.text = "Chưa có vị thế đang mở"
                binding.tvWalletEmptyDesc.text = if (state.backgroundSessions.isNotEmpty()) {
                    "Phiên hiện tại chưa có vị thế mở. Chạm banner vàng bên trên để chuyển qua phiên đang có lệnh chạy nền, hoặc vào tab Giao Dịch để đặt lệnh."
                } else {
                    "Chuyển sang tab Giao Dịch để đặt lệnh tay hoặc bật Auto Bot."
                }
            }
            1 -> {
                binding.layoutCloseAllBar.visibility = View.GONE
                assetAdapter?.submitList(state.filteredAssets)
                binding.layoutWalletEmpty.visibility = if (state.filteredAssets.isEmpty()) View.VISIBLE else View.GONE
                if (acc.assets.isEmpty()) {
                    binding.tvWalletEmptyTitle.text = "Chưa có tài sản nào được đồng bộ"
                    binding.tvWalletEmptyDesc.text = "Nhấn '🔄 Đồng Bộ Ví' để tải danh mục tài sản từ sàn."
                } else {
                    val catName = state.selectedAssetCategory?.labelVi ?: "đã chọn"
                    binding.tvWalletEmptyTitle.text = "Chưa có tài sản trong ví $catName"
                    binding.tvWalletEmptyDesc.text = "Chọn 'Tất Cả' hoặc chuyển sang ví khác để xem danh mục."
                }
            }
            else -> {
                binding.layoutCloseAllBar.visibility = View.GONE
                historyAdapter?.submitList(state.history)
                binding.layoutWalletEmpty.visibility = if (state.history.isEmpty()) View.VISIBLE else View.GONE
                binding.tvWalletEmptyTitle.text = "Chưa có lịch sử giao dịch"
                binding.tvWalletEmptyDesc.text = "Các lệnh đã đóng sẽ tự động được lưu nhật ký chi tiết tại đây."
            }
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
                    viewModel.onEvent(WalletUiEvent.ClosePosition(pos.id))
                }
            }
        )
    }

    private fun confirmCloseAll() {
        UiExtensions.showConfirmDialog(
            context = requireContext(),
            title = "Đóng Toàn Bộ ${latestState.positions.size} Vị Thế?",
            message = "Tất cả các vị thế đang mở sẽ được chốt ngay theo giá thị trường.",
            positiveText = "✖ Đóng Tất Cả",
            onConfirm = {
                if (isAdded) {
                    viewModel.onEvent(WalletUiEvent.CloseAllPositions)
                }
            }
        )
    }

    private fun confirmResetDemo() {
        val acc = latestState.account
        val currentBal = acc.walletBalance.takeIf { it.isFinite() && it >= 10.0 } ?: 10000.0
        UiExtensions.showCustomDemoBalanceDialog(
            context = requireContext(),
            quoteCurrency = acc.quoteCurrency,
            currentBalance = currentBal
        ) { enteredAmount ->
            if (!isAdded) return@showCustomDemoBalanceDialog
            viewModel.onEvent(
                WalletUiEvent.ResetDemoWallet(enteredAmount.coerceIn(10.0, 100_000_000.0))
            )
        }
    }

    override fun onDestroyView() {
        backgroundSessionsDialog?.dismiss()
        backgroundSessionsDialog = null
        binding.rvWalletContent.adapter = null
        positionAdapter = null
        assetAdapter = null
        historyAdapter = null
        _binding = null
        super.onDestroyView()
    }
}
