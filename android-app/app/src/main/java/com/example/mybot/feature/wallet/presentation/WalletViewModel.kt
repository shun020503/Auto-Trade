package com.example.mybot.feature.wallet.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.wallet.domain.CloseAllPositionsUseCase
import com.example.mybot.feature.wallet.domain.ClosePositionUseCase
import com.example.mybot.feature.wallet.domain.MoveSlToBreakevenUseCase
import com.example.mybot.feature.wallet.domain.ResetDemoWalletUseCase
import com.example.mybot.feature.wallet.domain.SyncWalletUseCase
import com.example.mybot.feature.wallet.domain.UpdatePositionTpSlUseCase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class WalletViewModel(
    private val marketRepository: MarketRepository,
    private val portfolioRepository: PortfolioRepository,
    private val navigationBus: AppNavigationBus,
    private val syncWalletUseCase: SyncWalletUseCase,
    private val resetDemoWalletUseCase: ResetDemoWalletUseCase,
    private val moveSlToBreakevenUseCase: MoveSlToBreakevenUseCase,
    private val updatePositionTpSlUseCase: UpdatePositionTpSlUseCase,
    private val closePositionUseCase: ClosePositionUseCase,
    private val closeAllPositionsUseCase: CloseAllPositionsUseCase,
    private val logger: AppLogger
) : ViewModel() {

    private data class PortfolioSlices(
        val positions: List<PositionItem>,
        val history: List<TradeHistoryItem>,
        val backgroundSessions: List<BackgroundSessionSummary>
    )

    private data class LocalWalletControls(
        val currentTab: Int = 0,
        val selectedAssetCategory: WalletCategory? = null
    )

    private val exceptionHandler = createSafeExceptionHandler(logger, "WALLET", "VM") { err ->
        _effects.tryEmit(WalletUiEffect.ShowMessage(err.message ?: "Lỗi quản lý ví", true))
    }

    private val controls = MutableStateFlow(LocalWalletControls())
    private val _effects = MutableSharedFlow<WalletUiEffect>(extraBufferCapacity = 10)
    val effects: SharedFlow<WalletUiEffect> = _effects.asSharedFlow()

    private val portfolioSlicesFlow = combine(
        portfolioRepository.positions,
        portfolioRepository.history,
        portfolioRepository.backgroundSessions
    ) { positions, history, backgroundSessions ->
        PortfolioSlices(positions, history, backgroundSessions)
    }

    val uiState: StateFlow<WalletUiState> = combine(
        marketRepository.session,
        portfolioRepository.accountSummary,
        portfolioSlicesFlow,
        controls
    ) { sess, acc, slices, ctrl ->
        val filtered = if (ctrl.selectedAssetCategory == null) {
            acc.assets
        } else {
            acc.assets.filter { it.category == ctrl.selectedAssetCategory }
        }
        WalletUiState(
            platform = sess.platform,
            env = sess.env,
            account = acc,
            positions = slices.positions,
            history = slices.history,
            backgroundSessions = slices.backgroundSessions,
            currentTab = ctrl.currentTab,
            selectedAssetCategory = ctrl.selectedAssetCategory,
            filteredAssets = filtered
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WalletUiState()
    )

    fun onEvent(event: WalletUiEvent) {
        when (event) {
            is WalletUiEvent.SelectTab -> {
                controls.value = controls.value.copy(currentTab = event.tabIndex.coerceIn(0, 2))
            }
            is WalletUiEvent.SelectAssetCategory -> {
                controls.value = controls.value.copy(selectedAssetCategory = event.category)
            }
            WalletUiEvent.SyncWallet -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = syncWalletUseCase()) {
                        is AppResult.Success -> {
                            _effects.emit(WalletUiEffect.ShowMessage("🔄 Đã đồng bộ số dư & vị thế từ sàn!", false))
                        }
                        is AppResult.Failure -> {
                            logger.w("WALLET", "VM", "Wallet sync failed: ${res.error.technicalMessage}")
                            _effects.emit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is WalletUiEvent.ResetDemoWallet -> {
                when (val res = resetDemoWalletUseCase(event.targetBalance)) {
                    is AppResult.Success -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is WalletUiEvent.BreakevenPosition -> {
                when (val res = moveSlToBreakevenUseCase(event.positionId)) {
                    is AppResult.Success -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is WalletUiEvent.UpdatePositionTpSl -> {
                when (val res = updatePositionTpSlUseCase(event.positionId, event.newSl, event.newTp)) {
                    is AppResult.Success -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.tryEmit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is WalletUiEvent.ClosePosition -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = closePositionUseCase(event.positionId)) {
                        is AppResult.Success -> {
                            _effects.emit(WalletUiEffect.ShowMessage("✅ Đã đóng lệnh ${res.data.symbol}", false))
                        }
                        is AppResult.Failure -> {
                            _effects.emit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            WalletUiEvent.CloseAllPositions -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = closeAllPositionsUseCase()) {
                        is AppResult.Success -> _effects.emit(WalletUiEffect.ShowMessage(res.data, false))
                        is AppResult.Failure -> _effects.emit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is WalletUiEvent.InspectPosition -> {
                viewModelScope.launch(exceptionHandler) {
                    marketRepository.selectSymbol(event.symbol)
                    navigationBus.emit(
                        AppNavCommand.OpenTrade(
                            symbol = event.symbol,
                            tpTier = 2,
                            autoFillPlan = false
                        )
                    )
                }
            }
            is WalletUiEvent.InspectAsset -> {
                if (event.tradeSymbol.isBlank()) return
                viewModelScope.launch(exceptionHandler) {
                    marketRepository.selectSymbol(event.tradeSymbol)
                    navigationBus.emit(
                        AppNavCommand.OpenTrade(
                            symbol = event.tradeSymbol,
                            tpTier = 2,
                            autoFillPlan = true
                        )
                    )
                }
            }
            is WalletUiEvent.SwitchBackgroundSession -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.switchPlatform(event.platform, envOverride = event.env)) {
                        is AppResult.Success -> Unit
                        is AppResult.Failure -> {
                            logger.w("WALLET", "VM", "Switch background session failed: ${res.error.technicalMessage}")
                            _effects.emit(WalletUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
        }
    }
}
