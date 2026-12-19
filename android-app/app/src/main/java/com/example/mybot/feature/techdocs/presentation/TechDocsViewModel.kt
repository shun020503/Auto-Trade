package com.example.mybot.feature.techdocs.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.feature.techdocs.domain.BuildTechDocsTelemetryUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class TechDocsViewModel(
    marketRepository: MarketRepository,
    autoBotRepository: AutoBotRepository,
    portfolioRepository: PortfolioRepository,
    private val buildTechDocsTelemetryUseCase: BuildTechDocsTelemetryUseCase
) : ViewModel() {

    private val selectedTopic = MutableStateFlow(0)

    private val openPositionsCountFlow = portfolioRepository.positions
        .map { it.size }
        .distinctUntilChanged()

    val uiState: StateFlow<TechDocsUiState> = combine(
        marketRepository.session,
        marketRepository.recommendation,
        autoBotRepository.status,
        openPositionsCountFlow,
        selectedTopic
    ) { _, _, _, _, topic ->
        TechDocsUiState(
            selectedTopic = topic,
            telemetrySummary = buildTechDocsTelemetryUseCase().formatSummaryText()
        )
    }.distinctUntilChanged().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TechDocsUiState(
            telemetrySummary = buildTechDocsTelemetryUseCase().formatSummaryText()
        )
    )

    fun onEvent(event: TechDocsUiEvent) {
        when (event) {
            is TechDocsUiEvent.SelectTopic -> {
                selectedTopic.value = event.topicIndex.coerceIn(0, 6)
            }
        }
    }
}
