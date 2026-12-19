package com.example.mybot.feature.techdocs.presentation

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.appContainer
import com.example.mybot.core.di.viewModelFactory
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.FragmentTechdocsBinding
import kotlinx.coroutines.launch

class TechDocsFragment : Fragment() {

    private var _binding: FragmentTechdocsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: TechDocsViewModel by viewModels {
        val c = requireContext().appContainer
        viewModelFactory {
            TechDocsViewModel(
                marketRepository = c.marketRepository,
                autoBotRepository = c.autoBotRepository,
                portfolioRepository = c.portfolioRepository,
                buildTechDocsTelemetryUseCase = c.buildTechDocsTelemetryUseCase
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTechdocsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val chips = listOf(
            binding.chipDocAll,
            binding.chipDocArch,
            binding.chipDocLayers,
            binding.chipDocScore,
            binding.chipDocPlan,
            binding.chipDocAuto,
            binding.chipDocSec
        )
        val cards = listOf<View>(
            binding.cardDocArch,
            binding.cardDocLayers,
            binding.cardDocScore,
            binding.cardDocPlan,
            binding.cardDocAuto,
            binding.cardDocSec
        )
        chips.forEachIndexed { idx, chip ->
            chip.setOnClickListener {
                viewModel.onEvent(TechDocsUiEvent.SelectTopic(idx))
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    render(state, chips, cards)
                }
            }
        }
    }

    private fun render(state: TechDocsUiState, chips: List<TextView>, cards: List<View>) {
        chips.forEachIndexed { idx, chip ->
            UiExtensions.applySelectablePill(chip, idx == state.selectedTopic)
        }
        cards.forEachIndexed { idx, card ->
            card.visibility = if (state.selectedTopic == 0 || state.selectedTopic == idx + 1) View.VISIBLE else View.GONE
        }
        binding.tvDocsTelemetry.text = state.telemetrySummary
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
