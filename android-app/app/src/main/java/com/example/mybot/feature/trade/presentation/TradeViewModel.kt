package com.example.mybot.feature.trade.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.AutoBotStatus
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.trade.domain.ManageTradePositionUseCase
import com.example.mybot.feature.trade.domain.PlaceManualOrderUseCase
import com.example.mybot.feature.trade.domain.ResolveTradeChartSymbolUseCase
import com.example.mybot.feature.trade.domain.SelectTradingSettingsUseCase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

class TradeViewModel(
    private val marketRepository: MarketRepository,
    private val portfolioRepository: PortfolioRepository,
    private val autoBotRepository: AutoBotRepository,
    private val featureFlags: FeatureFlags,
    private val navigationBus: AppNavigationBus,
    private val selectTradingSettingsUseCase: SelectTradingSettingsUseCase,
    private val placeManualOrderUseCase: PlaceManualOrderUseCase,
    private val manageTradePositionUseCase: ManageTradePositionUseCase,
    private val resolveTradeChartSymbolUseCase: ResolveTradeChartSymbolUseCase,
    private val logger: AppLogger
) : ViewModel() {

    private data class MarketCore(
        val session: TradingSessionState,
        val live: LivePriceState,
        val candles: List<Candle>,
        val tickers: List<MarketPairTicker>,
        val recommendation: TradeRecommendation?
    )

    private data class PortfolioCore(
        val positions: List<PositionItem>,
        val account: AccountSummary,
        val autoStatus: AutoBotStatus,
        val backgroundSessions: List<BackgroundSessionSummary>
    )

    private data class LocalTradeControls(
        val selectedTpTier: Int = 2,
        val chartMode: ChartRenderMode = ChartRenderMode.BOT_STRUCTURE
    )

    private val exceptionHandler = createSafeExceptionHandler(logger, "TRADE", "VM") { err ->
        _effects.tryEmit(TradeUiEffect.ShowMessage(err.message ?: "Lỗi xử lý giao dịch", true))
    }

    private val controls = MutableStateFlow(LocalTradeControls())
    private var pendingAutoFillKey: Pair<String, String?>? = null

    private val _effects = MutableSharedFlow<TradeUiEffect>(extraBufferCapacity = 12)
    val effects: SharedFlow<TradeUiEffect> = _effects.asSharedFlow()

    private val marketCoreFlow = combine(
        marketRepository.session,
        marketRepository.livePrice,
        marketRepository.candles,
        marketRepository.tickers,
        marketRepository.recommendation
    ) { sess, live, candles, tickers, rec ->
        MarketCore(sess, live, candles, tickers, rec)
    }

    private val portfolioCoreFlow = combine(
        portfolioRepository.positions,
        portfolioRepository.accountSummary,
        autoBotRepository.status,
        portfolioRepository.backgroundSessions
    ) { positions, account, autoStatus, backgroundSessions ->
        PortfolioCore(positions, account, autoStatus, backgroundSessions)
    }

    val uiState: StateFlow<TradeUiState> = combine(
        marketCoreFlow,
        portfolioCoreFlow,
        featureFlags.config,
        controls
    ) { m, p, flags, ctrl ->
        val positions = p.positions
        val account = p.account
        val budget = p.autoStatus.config.resolveCapitalBudget(
            walletEquityUsd = account.totalEquity,
            walletAvailableUsd = account.availableBalance,
            openMarginUsedUsd = account.marginUsed
        )
        val ticker = m.tickers.firstOrNull { it.symbol.equals(m.session.activeSymbol, ignoreCase = true) }
        val rec = m.recommendation?.takeIf {
            it.symbol.equals(m.session.activeSymbol, ignoreCase = true) &&
                it.timeframe.equals(m.session.timeframe, ignoreCase = true)
        }
        val price = when {
            m.live.price > 0.0 -> m.live.price
            ticker != null && ticker.price > 0.0 -> ticker.price
            rec != null && rec.currentPrice > 0.0 -> rec.currentPrice
            else -> 0.0
        }
        val isMt5 = m.session.platform.isMt5
        val effectiveChartMode = if (isMt5) ChartRenderMode.BOT_STRUCTURE else ctrl.chartMode
        val isExnessLive = if (isMt5) resolveTradeChartSymbolUseCase.isExnessLiveFeedActive() else false
        val exnessQuote = if (isMt5) {
            resolveTradeChartSymbolUseCase.getExnessQuoteSnapshot(m.session.activeSymbol)
        } else {
            null
        }
        val tvAllowed = flags.isEnabled(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED)
        val tvSym = resolveTradeChartSymbolUseCase.toTradingViewSymbol(
            symbol = m.session.activeSymbol,
            platform = m.session.platform,
            marketMode = m.session.marketMode
        )
        val limits = resolveTradeChartSymbolUseCase.getMarketLimits(
            symbol = m.session.activeSymbol,
            refPrice = price,
            mode = m.session.marketMode
        )

        TradeUiState(
            platform = m.session.platform,
            env = m.session.env,
            activeSymbol = m.session.activeSymbol,
            timeframe = m.session.timeframe,
            marketMode = m.session.marketMode,
            leverage = m.session.leverage,
            livePrice = price,
            priceDirection = m.live.direction,
            change24h = ticker?.change24h ?: rec?.change24h ?: 0.0,
            high24h = ticker?.high24h ?: rec?.swingHigh ?: 0.0,
            low24h = ticker?.low24h ?: rec?.swingLow ?: 0.0,
            volumeUsdt = ticker?.volumeUsdt ?: rec?.volumeUsdt ?: 0.0,
            capTierLabel = ticker?.capTierLabel ?: rec?.capTierLabel ?: m.session.platform.shortBadge,
            candles = m.candles,
            recommendation = rec,
            positions = positions,
            backgroundSessions = p.backgroundSessions,
            account = account,
            selectedTpTier = ctrl.selectedTpTier,
            marketLimits = limits,
            tradingViewAllowed = tvAllowed,
            tradingViewSymbol = tvSym,
            chartMode = effectiveChartMode,
            exnessQuote = exnessQuote,
            isExnessLiveFeed = isExnessLive,
            allocatedCapitalUsd = budget.allocatedCapUsd,
            effectiveAvailableUsd = budget.effectiveAvailableUsd
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TradeUiState()
    )

    init {
        observePendingTradePlans()
    }

    private fun observePendingTradePlans() {
        viewModelScope.launch(exceptionHandler) {
            navigationBus.pendingTradePlan.collect { cmd ->
                if (cmd != null) {
                    val tier = cmd.tpTier.coerceIn(1, 3)
                    controls.value = controls.value.copy(selectedTpTier = tier)
                    if (cmd.autoFillPlan) {
                        val activeTf = marketRepository.session.value.timeframe.lowercase(Locale.US)
                        val currentRec = marketRepository.recommendation.value
                        if (currentRec != null &&
                            currentRec.symbol.equals(cmd.symbol, ignoreCase = true) &&
                            currentRec.timeframe.equals(activeTf, ignoreCase = true)
                        ) {
                            pendingAutoFillKey = null
                            _effects.emit(TradeUiEffect.ApplyPlanToTicket(currentRec, tier))
                        } else {
                            pendingAutoFillKey = cmd.symbol.uppercase(Locale.US) to null
                        }
                    }
                    navigationBus.consumePendingTradePlan()
                }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            marketRepository.recommendation.collect { rec ->
                val target = pendingAutoFillKey
                if (target != null && rec != null) {
                    val symbolMatches = rec.symbol.equals(target.first, ignoreCase = true)
                    val tfMatches = target.second == null || rec.timeframe.equals(target.second, ignoreCase = true)
                    if (symbolMatches && tfMatches) {
                        pendingAutoFillKey = null
                        _effects.emit(TradeUiEffect.ApplyPlanToTicket(rec, controls.value.selectedTpTier))
                    }
                }
            }
        }
    }

    fun onEvent(event: TradeUiEvent) {
        when (event) {
            is TradeUiEvent.SelectSymbol -> {
                viewModelScope.launch(exceptionHandler) {
                    val res = selectTradingSettingsUseCase(symbol = event.symbol)
                    if (res is AppResult.Failure) {
                        _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is TradeUiEvent.SelectTimeframe -> handleSelectTimeframe(event.timeframe)
            is TradeUiEvent.SelectManualOrderTimeframe -> handleSelectTimeframe(event.timeframe)
            is TradeUiEvent.SelectMarketMode -> {
                viewModelScope.launch(exceptionHandler) {
                    val lev = if (event.mode == MarketMode.SPOT) 1 else null
                    val res = selectTradingSettingsUseCase(marketMode = event.mode, leverage = lev)
                    if (res is AppResult.Failure) {
                        _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is TradeUiEvent.SelectLeverage -> {
                viewModelScope.launch(exceptionHandler) {
                    val res = selectTradingSettingsUseCase(leverage = event.leverage)
                    if (res is AppResult.Failure) {
                        _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            TradeUiEvent.RefreshChart -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.refreshNow(forceOhlcv = true)) {
                        is AppResult.Success -> Unit
                        is AppResult.Failure -> _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            TradeUiEvent.EnableTradingViewChart -> {
                featureFlags.setFlag(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED, true)
                val msg = if (marketRepository.session.value.platform.isMt5) {
                    "⚡ Đã bật lại biểu đồ Exness MT5 trực tiếp."
                } else {
                    "📈 Đã bật lại biểu đồ TradingView trực tiếp."
                }
                _effects.tryEmit(TradeUiEffect.ShowMessage(msg, false))
            }
            TradeUiEvent.ToggleChartMode -> {
                if (marketRepository.session.value.platform.isMt5) {
                    _effects.tryEmit(
                        TradeUiEffect.ShowMessage(
                            "⚡ MetaTrader 5 sử dụng biểu đồ nến trực tiếp từ Exness MT5 API (không dùng TradingView).",
                            false
                        )
                    )
                    return
                }
                val next = if (controls.value.chartMode == ChartRenderMode.BOT_STRUCTURE) {
                    ChartRenderMode.TV_WEB
                } else {
                    ChartRenderMode.BOT_STRUCTURE
                }
                controls.value = controls.value.copy(chartMode = next)
            }
            is TradeUiEvent.SetChartMode -> {
                if (marketRepository.session.value.platform.isMt5 && event.mode == ChartRenderMode.TV_WEB) {
                    _effects.tryEmit(
                        TradeUiEffect.ShowMessage(
                            "⚡ MetaTrader 5 sử dụng biểu đồ nến trực tiếp từ Exness MT5 API (không dùng TradingView).",
                            false
                        )
                    )
                    if (controls.value.chartMode != ChartRenderMode.BOT_STRUCTURE) {
                        controls.value = controls.value.copy(chartMode = ChartRenderMode.BOT_STRUCTURE)
                    }
                    return
                }
                if (controls.value.chartMode != event.mode) {
                    controls.value = controls.value.copy(chartMode = event.mode)
                }
            }
            is TradeUiEvent.SelectTpTier -> {
                val tier = event.tier.coerceIn(1, 3)
                controls.value = controls.value.copy(selectedTpTier = tier)
                val sess = marketRepository.session.value
                marketRepository.recommendation.value
                    ?.takeIf {
                        it.symbol.equals(sess.activeSymbol, ignoreCase = true) &&
                            it.timeframe.equals(sess.timeframe, ignoreCase = true)
                    }
                    ?.let { rec ->
                        _effects.tryEmit(TradeUiEffect.ApplyTpOnlyToTicket(rec, tier))
                    }
            }
            is TradeUiEvent.PlaceOrder -> {
                val activeTf = marketRepository.session.value.timeframe.trim().lowercase(Locale.US).ifBlank { "4h" }
                viewModelScope.launch(exceptionHandler) {
                    val res = placeManualOrderUseCase(
                        side = event.side,
                        amount = event.amount,
                        stopLoss = event.stopLoss,
                        takeProfit = event.takeProfit,
                        reason = "Đặt lệnh tay (${event.side.id} • ${activeTf.uppercase(Locale.US)}) trên Quant Android",
                        entryTimeframeOverride = activeTf
                    )
                    when (res) {
                        is AppResult.Success -> {
                            _effects.emit(
                                TradeUiEffect.ShowMessage(
                                    "✅ Đã mở lệnh ${res.data.side.id} ${res.data.symbol}",
                                    false
                                )
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("TRADE", "VM", "Place order failed: ${res.error.technicalMessage}")
                            _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is TradeUiEvent.BreakevenPosition -> {
                when (val res = manageTradePositionUseCase.moveSlToBreakeven(event.positionId)) {
                    is AppResult.Success -> _effects.tryEmit(TradeUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.tryEmit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is TradeUiEvent.UpdatePositionTpSl -> {
                when (val res = manageTradePositionUseCase.updateTpSl(event.positionId, event.newSl, event.newTp)) {
                    is AppResult.Success -> _effects.tryEmit(TradeUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.tryEmit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is TradeUiEvent.ClosePosition -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = manageTradePositionUseCase.close(event.positionId)) {
                        is AppResult.Success -> {
                            _effects.emit(TradeUiEffect.ShowMessage("✅ Đã đóng lệnh ${res.data.symbol}", false))
                        }
                        is AppResult.Failure -> {
                            _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is TradeUiEvent.SwitchBackgroundSession -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.switchPlatform(event.platform, envOverride = event.env)) {
                        is AppResult.Success -> Unit
                        is AppResult.Failure -> {
                            logger.w("TRADE", "VM", "Switch background session failed: ${res.error.technicalMessage}")
                            _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            TradeUiEvent.OpenAdvisorDetail -> {
                navigationBus.emit(AppNavCommand.OpenAdvisor)
            }
            TradeUiEvent.OpenWalletFull -> {
                navigationBus.emit(AppNavCommand.OpenWallet)
            }
            TradeUiEvent.OpenMt5Settings -> {
                navigationBus.emit(AppNavCommand.OpenSettings(focusPlatform = TradingPlatform.MT5))
            }
        }
    }

    private fun handleSelectTimeframe(rawTimeframe: String) {
        val tf = rawTimeframe.trim().lowercase(Locale.US).ifBlank { return }
        val curSess = marketRepository.session.value
        val curSym = curSess.activeSymbol
        val curRec = marketRepository.recommendation.value

        if (curSess.timeframe.equals(tf, ignoreCase = true) &&
            curRec != null &&
            curRec.symbol.equals(curSym, ignoreCase = true) &&
            curRec.timeframe.equals(tf, ignoreCase = true)
        ) {
            pendingAutoFillKey = null
            _effects.tryEmit(TradeUiEffect.ApplyPlanToTicket(curRec, controls.value.selectedTpTier))
            return
        }

        pendingAutoFillKey = curSym.uppercase(Locale.US) to tf
        viewModelScope.launch(exceptionHandler) {
            val res = selectTradingSettingsUseCase(timeframe = tf)
            if (res is AppResult.Failure) {
                if (pendingAutoFillKey?.second == tf) {
                    pendingAutoFillKey = null
                }
                _effects.emit(TradeUiEffect.ShowMessage(res.error.userMessage, true))
            } else {
                val latestRec = marketRepository.recommendation.value
                val target = pendingAutoFillKey
                if (target != null &&
                    latestRec != null &&
                    latestRec.symbol.equals(target.first, ignoreCase = true) &&
                    (target.second == null || latestRec.timeframe.equals(target.second, ignoreCase = true))
                ) {
                    pendingAutoFillKey = null
                    _effects.emit(TradeUiEffect.ApplyPlanToTicket(latestRec, controls.value.selectedTpTier))
                }
            }
        }
    }
}
