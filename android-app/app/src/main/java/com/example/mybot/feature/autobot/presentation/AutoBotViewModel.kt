package com.example.mybot.feature.autobot.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.autobot.domain.SaveAutoBotConfigUseCase
import com.example.mybot.feature.autobot.domain.ToggleAutoBotUseCase
import com.example.mybot.feature.autobot.domain.TradingDisciplineGuard
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AutoBotViewModel(
    private val marketRepository: MarketRepository,
    private val portfolioRepository: PortfolioRepository,
    private val autoBotRepository: AutoBotRepository,
    private val navigationBus: AppNavigationBus,
    private val saveAutoBotConfigUseCase: SaveAutoBotConfigUseCase,
    private val toggleAutoBotUseCase: ToggleAutoBotUseCase,
    private val logger: AppLogger
) : ViewModel() {

    private val exceptionHandler = createSafeExceptionHandler(logger, "AUTOBOT", "VM") { err ->
        _effects.tryEmit(AutoBotUiEffect.ShowMessage(err.message ?: "Lỗi Auto Bot", true))
    }

    private val _effects = MutableSharedFlow<AutoBotUiEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<AutoBotUiEffect> = _effects.asSharedFlow()

    val uiState: StateFlow<AutoBotUiState> = combine(
        marketRepository.session,
        autoBotRepository.status,
        portfolioRepository.accountSummary,
        portfolioRepository.history,
        marketRepository.isScanning
    ) { sess, status, account, history, scanning ->
        val budget = status.config.resolveCapitalBudget(
            walletEquityUsd = maxOf(account.totalEquity, account.walletBalance),
            walletAvailableUsd = account.availableBalance,
            openMarginUsedUsd = account.marginUsed
        )
        val discipline = TradingDisciplineGuard.evaluate(
            history = history,
            config = status.config,
            effectiveEquityUsd = budget.effectiveEquityUsd
        )
        AutoBotUiState(
            platform = sess.platform,
            env = sess.env,
            marketMode = sess.marketMode,
            status = status,
            account = account,
            discipline = discipline,
            isScanning = scanning
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AutoBotUiState()
    )

    fun onEvent(event: AutoBotUiEvent) {
        when (event) {
            AutoBotUiEvent.ToggleMaster -> {
                when (val res = toggleAutoBotUseCase()) {
                    is AppResult.Success -> {
                        val msg = if (res.data.enabled) "⚡ Đã BẬT Auto Bot tự động!" else "⏹ Đã TẮT Auto Bot (về đánh tay)"
                        _effects.tryEmit(AutoBotUiEffect.ShowMessage(msg, false))
                    }
                    is AppResult.Failure -> {
                        logger.w("AUTOBOT", "VM", "Toggle failed: ${res.error.technicalMessage}")
                        _effects.tryEmit(AutoBotUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            AutoBotUiEvent.ScanNow -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.scanMarket(walletOnly = false)) {
                        is AppResult.Success -> {
                            _effects.tryEmit(
                                AutoBotUiEffect.ShowMessage(
                                    "🔍 Đã quét & đánh giá ${res.data.size} cặp trên thị trường!",
                                    false
                                )
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("AUTOBOT", "VM", "Manual scan failed: ${res.error.technicalMessage}")
                            _effects.tryEmit(AutoBotUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is AutoBotUiEvent.SaveConfig -> {
                when (val res = saveAutoBotConfigUseCase(event.config, enable = event.enable)) {
                    is AppResult.Success -> {
                        val msg = if (res.data.enabled) {
                            "🚀 Đã lưu tham số & BẬT Auto Bot!"
                        } else {
                            "💾 Đã lưu tham số Auto Bot thành công!"
                        }
                        _effects.tryEmit(AutoBotUiEffect.ShowMessage(msg, false))
                    }
                    is AppResult.Failure -> {
                        logger.w("AUTOBOT", "VM", "Save config failed: ${res.error.technicalMessage}")
                        _effects.tryEmit(AutoBotUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is AutoBotUiEvent.InspectCandidate -> {
                viewModelScope.launch(exceptionHandler) {
                    marketRepository.selectSymbol(event.symbol)
                    navigationBus.emit(
                        AppNavCommand.OpenTrade(
                            symbol = event.symbol,
                            tpTier = 2,
                            autoFillPlan = true
                        )
                    )
                }
            }
        }
    }
}
