package com.example.mybot.feature.advisor.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.feature.advisor.domain.ApplyAdvisorPlanToTradeUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class AdvisorViewModel(
    marketRepository: MarketRepository,
    portfolioRepository: PortfolioRepository,
    private val applyAdvisorPlanToTradeUseCase: ApplyAdvisorPlanToTradeUseCase
) : ViewModel() {

    private val selectedTab = MutableStateFlow(0)

    private val quoteCurrencyFlow = portfolioRepository.accountSummary
        .map { it.quoteCurrency }
        .distinctUntilChanged()

    val uiState: StateFlow<AdvisorUiState> = combine(
        marketRepository.session,
        marketRepository.recommendation,
        marketRepository.narrative,
        quoteCurrencyFlow,
        selectedTab
    ) { sess, rec, nar, quoteCurrency, tab ->
        AdvisorUiState(
            platform = sess.platform,
            activeSymbol = sess.activeSymbol,
            timeframe = sess.timeframe,
            marketMode = sess.marketMode,
            quoteCurrency = quoteCurrency,
            selectedTab = tab,
            recommendation = rec,
            narrative = nar
        )
    }.distinctUntilChanged().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AdvisorUiState()
    )

    fun onEvent(event: AdvisorUiEvent) {
        when (event) {
            is AdvisorUiEvent.SelectTab -> {
                selectedTab.value = event.tabIndex.coerceIn(0, 1)
            }
            is AdvisorUiEvent.ApplyPlanToTrade -> {
                applyAdvisorPlanToTradeUseCase(tpTier = event.tpTier)
            }
        }
    }
}
