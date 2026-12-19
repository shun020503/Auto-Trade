package com.example.mybot.feature.advisor.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.advisor.domain.ApplyAdvisorPlanToTradeUseCase
import com.example.mybot.feature.advisor.domain.RefreshAdvisorAnalysisUseCase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AdvisorViewModel(
    marketRepository: MarketRepository,
    portfolioRepository: PortfolioRepository,
    private val refreshAdvisorAnalysisUseCase: RefreshAdvisorAnalysisUseCase,
    private val applyAdvisorPlanToTradeUseCase: ApplyAdvisorPlanToTradeUseCase,
    private val logger: AppLogger
) : ViewModel() {

    private val exceptionHandler = createSafeExceptionHandler(logger, "ADVISOR", "VM") { err ->
        _effects.tryEmit(AdvisorUiEffect.ShowMessage(err.message ?: "Lỗi phân tích AI Advisor", true))
    }

    private val selectedTab = MutableStateFlow(0)
    private val _effects = MutableSharedFlow<AdvisorUiEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<AdvisorUiEffect> = _effects.asSharedFlow()

    private val quoteCurrencyFlow = portfolioRepository.accountSummary
        .map { it.quoteCurrency }
        .distinctUntilChanged()

    val uiState: StateFlow<AdvisorUiState> = combine(
        marketRepository.session,
        marketRepository.recommendation,
        marketRepository.narrative,
        quoteCurrencyFlow,
        combine(marketRepository.isLoading, selectedTab) { l, t -> l to t }
    ) { sess, rec, nar, quoteCurrency, (loading, tab) ->
        AdvisorUiState(
            platform = sess.platform,
            activeSymbol = sess.activeSymbol,
            timeframe = sess.timeframe,
            marketMode = sess.marketMode,
            quoteCurrency = quoteCurrency,
            selectedTab = tab,
            recommendation = rec,
            narrative = nar,
            isLoading = loading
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
            AdvisorUiEvent.RefreshAnalysis -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = refreshAdvisorAnalysisUseCase()) {
                        is AppResult.Success -> _effects.emit(AdvisorUiEffect.ShowMessage("Đã cập nhật phân tích AI 8 Lớp & ICT", false))
                        is AppResult.Failure -> {
                            logger.w("ADVISOR", "VM", "Advisor refresh failed: ${res.error.technicalMessage}")
                            _effects.emit(AdvisorUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is AdvisorUiEvent.ApplyPlanToTrade -> {
                applyAdvisorPlanToTradeUseCase(tpTier = event.tpTier)
            }
        }
    }
}
