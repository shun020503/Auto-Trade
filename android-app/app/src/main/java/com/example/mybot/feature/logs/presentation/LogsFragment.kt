package com.example.mybot.feature.logs.presentation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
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
import com.example.mybot.databinding.FragmentLogsBinding
import kotlinx.coroutines.launch

class LogsFragment : Fragment() {

    private var _binding: FragmentLogsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: LogsViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            LogsViewModel(
                observeLogsUseCase = c.observeLogsUseCase,
                clearLogsUseCase = c.clearLogsUseCase
            )
        }
    }

    private var logAdapter: LogAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val adapter = LogAdapter()
        logAdapter = adapter
        binding.rvLogs.layoutManager = LinearLayoutManager(requireContext())
        binding.rvLogs.adapter = adapter
        binding.rvLogs.itemAnimator = null

        val chips = listOf(
            binding.chipLogAll,
            binding.chipLogTrade,
            binding.chipLogAuto,
            binding.chipLogError
        )
        chips.forEachIndexed { idx, chip ->
            chip.setOnClickListener {
                viewModel.onEvent(LogsUiEvent.SelectFilter(idx))
            }
        }

        binding.btnCopyLogs.setOnClickListener {
            val filtered = viewModel.uiState.value.filteredLogs
            val text = filtered.joinToString("\n") { "[${it.timestamp}] [${it.level}] [${it.tag}] ${it.message}" }
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("QuantTerminalLogs", text))
            UiExtensions.showQuantSnackbar(binding.root, "Đã sao chép ${filtered.size} dòng nhật ký", false)
        }

        binding.btnClearLogs.setOnClickListener {
            viewModel.onEvent(LogsUiEvent.ClearLogs)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastRenderedFilter = -1
                viewModel.uiState.collect { state ->
                    if (lastRenderedFilter != state.selectedFilter) {
                        lastRenderedFilter = state.selectedFilter
                        chips.forEachIndexed { idx, chip ->
                            UiExtensions.applySelectablePill(chip, idx == state.selectedFilter)
                        }
                    }
                    logAdapter?.submitList(state.filteredLogs)
                    binding.tvLogCount.text = "Hiển thị ${state.filteredLogs.size}/${state.totalCount} dòng nhật ký"
                    binding.tvLogsEmpty.visibility = if (state.filteredLogs.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onDestroyView() {
        binding.rvLogs.adapter = null
        logAdapter = null
        _binding = null
        super.onDestroyView()
    }
}
