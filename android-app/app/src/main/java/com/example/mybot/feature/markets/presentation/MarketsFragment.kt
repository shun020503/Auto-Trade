package com.example.mybot.feature.markets.presentation

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.mybot.appContainer
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentMarketsBinding
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.launch
import java.util.Locale

class MarketsFragment : Fragment() {

    private var _binding: FragmentMarketsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: MarketsViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            MarketsViewModel(
                marketRepository = c.marketRepository,
                refreshMarketsUseCase = c.refreshMarketsUseCase,
                scanMarketUseCase = c.scanMarketUseCase,
                openSymbolTradeUseCase = c.openSymbolTradeUseCase,
                logger = c.logger
            )
        }
    }

    private var marketAdapter: MarketPairAdapter? = null
    private var scannerAdapter: ScannerSignalAdapter? = null
    private var lastRenderedTab: Int = -1
    private var lastRenderedFilter: Int = -1

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentMarketsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val mAdapter = MarketPairAdapter { pair ->
            viewModel.onEvent(MarketsUiEvent.OpenSymbolTrade(pair.symbol))
        }
        val sAdapter = ScannerSignalAdapter { rec ->
            viewModel.onEvent(MarketsUiEvent.OpenSymbolTrade(rec.symbol))
        }
        marketAdapter = mAdapter
        scannerAdapter = sAdapter

        binding.rvMarkets.layoutManager = LinearLayoutManager(requireContext())
        binding.rvMarkets.adapter = mAdapter
        binding.rvMarkets.itemAnimator = null

        setupTabs()
        setupSearchAndFilters()
        setupActions()
        observeState()
    }

    private fun setupTabs() {
        binding.tabMarkets.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                viewModel.onEvent(MarketsUiEvent.SelectTab(tab?.position ?: 0))
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) = Unit
            override fun onTabReselected(tab: TabLayout.Tab?) = Unit
        })
    }

    private fun setupSearchAndFilters() {
        binding.etMarketSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (_binding == null) return
                val q = s?.toString()?.trim().orEmpty()
                binding.btnClearSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                viewModel.onEvent(MarketsUiEvent.UpdateSearchQuery(q))
            }
        })
        binding.btnClearSearch.setOnClickListener {
            binding.etMarketSearch.setText("")
        }

        val chips = listOf(binding.chipFilter1, binding.chipFilter2, binding.chipFilter3, binding.chipFilter4)
        chips.forEachIndexed { idx, chip ->
            chip.setOnClickListener {
                viewModel.onEvent(MarketsUiEvent.SelectFilter(idx))
            }
        }
    }

    private fun setupActions() {
        binding.btnScanAll.setOnClickListener {
            viewModel.onEvent(MarketsUiEvent.ScanMarket(walletOnly = false))
        }
        binding.btnScanWallet.setOnClickListener {
            viewModel.onEvent(MarketsUiEvent.ScanMarket(walletOnly = true))
        }
        binding.swipeMarkets.setOnRefreshListener {
            if (viewModel.uiState.value.currentTab == 0) {
                viewModel.onEvent(MarketsUiEvent.RefreshMarkets)
            } else {
                viewModel.onEvent(MarketsUiEvent.ScanMarket(walletOnly = false))
            }
        }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { render(it) }
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            is MarketsUiEffect.ShowMessage -> {
                                UiExtensions.showQuantSnackbar(binding.root, effect.message, effect.isError)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun render(state: MarketsUiState) {
        binding.swipeMarkets.isRefreshing = false
        binding.progressScan.visibility = if (state.isScanning || state.isLoading) View.VISIBLE else View.GONE
        binding.btnScanAll.isEnabled = !state.isScanning
        binding.btnScanWallet.isEnabled = !state.isScanning

        val activeFilter = if (state.currentTab == 0) state.marketFilter else state.radarFilter

        if (binding.tabMarkets.selectedTabPosition != state.currentTab) {
            binding.tabMarkets.getTabAt(state.currentTab)?.select()
        }

        if (lastRenderedTab != state.currentTab) {
            lastRenderedTab = state.currentTab
            lastRenderedFilter = -1
            if (state.currentTab == 0) {
                binding.layoutRadarActions.visibility = View.GONE
                binding.layoutMarketColumns.visibility = View.VISIBLE
                binding.chipFilter1.text = "Phổ Biến"
                binding.chipFilter2.text = "Tất Cả"
                binding.chipFilter3.text = "Top Tăng"
                binding.chipFilter4.text = "Top Giảm"
                val mAdapter = marketAdapter
                if (mAdapter != null && binding.rvMarkets.adapter !== mAdapter) {
                    binding.rvMarkets.adapter = mAdapter
                }
            } else {
                binding.layoutRadarActions.visibility = View.VISIBLE
                binding.layoutMarketColumns.visibility = View.GONE
                binding.chipFilter1.text = "Tất Cả"
                binding.chipFilter2.text = "Hạng A+/A"
                binding.chipFilter3.text = "▲ LONG"
                binding.chipFilter4.text = "▼ SHORT"
                val sAdapter = scannerAdapter
                if (sAdapter != null && binding.rvMarkets.adapter !== sAdapter) {
                    binding.rvMarkets.adapter = sAdapter
                }
            }
        }

        if (lastRenderedFilter != activeFilter) {
            lastRenderedFilter = activeFilter
            UiExtensions.applySelectablePill(binding.chipFilter1, activeFilter == 0)
            UiExtensions.applySelectablePill(binding.chipFilter2, activeFilter == 1)
            UiExtensions.applySelectablePill(binding.chipFilter3, activeFilter == 2)
            UiExtensions.applySelectablePill(binding.chipFilter4, activeFilter == 3)
        }

        if (state.currentTab == 0) {
            marketAdapter?.submitList(state.filteredTickers)
            binding.tvMarketsSummary.text =
                "${state.platform.shortBadge} • ${state.filteredTickers.size}/${state.totalTickersCount} cặp • Đồng bộ ${state.lastSyncTime}"
            binding.layoutEmptyMarkets.visibility = if (state.filteredTickers.isEmpty()) View.VISIBLE else View.GONE
            binding.tvEmptyTitle.text = if (state.isLoading) "Đang tải bảng giá sàn..." else "Không tìm thấy cặp phù hợp"
            binding.tvEmptyDesc.text = "Kéo xuống để làm mới dữ liệu trực tiếp từ ${state.platform.displayName}."
        } else {
            scannerAdapter?.submitList(state.filteredScannerResults)
            binding.tvMarketsSummary.text = if (state.isScanning) {
                "Radar AI đang quét 8 Lớp & ICT đa cặp..."
            } else {
                "Radar AI: ${state.filteredScannerResults.size} tín hiệu • Khung ${state.timeframe.uppercase(Locale.US)} • ${state.marketMode.id}"
            }
            binding.layoutEmptyMarkets.visibility = if (state.filteredScannerResults.isEmpty()) View.VISIBLE else View.GONE
            binding.tvEmptyTitle.text = if (state.isScanning) "Đang quét Radar AI..." else "Chưa có tín hiệu Radar"
            binding.tvEmptyDesc.text = "Nhấn '🔍 Quét Ngay' để hệ thống chấm điểm 5 trụ cột & ICT cho toàn thị trường."
        }
    }

    override fun onDestroyView() {
        lastRenderedTab = -1
        lastRenderedFilter = -1
        binding.rvMarkets.adapter = null
        marketAdapter = null
        scannerAdapter = null
        _binding = null
        super.onDestroyView()
    }
}
