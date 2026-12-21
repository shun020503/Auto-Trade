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
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.trade.domain.ManageTradePositionUseCase
import com.example.mybot.feature.trade.domain.PlaceManualOrderUseCase
import com.example.mybot.feature.trade.domain.ResolveTradeChartSymbolUseCase
import com.example.mybot.feature.trade.domain.SelectTradingSettingsUseCase
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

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
        val chartMode: ChartRenderMode = ChartRenderMode.BOT_STRUCTURE,
        val selectedSide: TradeSide? = null,
        val isApplyingBotPlan: Boolean = false
    )

    private data class PendingPlanTarget(
        val symbol: String,
        val timeframe: String?,
        val tpTier: Int,
        val isManualApply: Boolean
    )

    private val exceptionHandler = createSafeExceptionHandler(logger, "TRADE", "VM") { err ->
        controls.value = controls.value.copy(isApplyingBotPlan = false)
        _effects.trySend(TradeUiEffect.ShowMessage(err.message ?: "Lỗi xử lý giao dịch", true))
    }

    private val controls = MutableStateFlow(LocalTradeControls())
    private var pendingPlanTarget: PendingPlanTarget? = null

    private val _effects = Channel<TradeUiEffect>(Channel.BUFFERED)
    val effects: Flow<TradeUiEffect> = _effects.receiveAsFlow()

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
                it.timeframe.equals(m.session.timeframe, ignoreCase = true) &&
                it.marketMode == m.session.marketMode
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

        val resolvedSide = when {
            m.session.marketMode == MarketMode.SPOT -> TradeSide.LONG
            ctrl.selectedSide != null -> ctrl.selectedSide
            rec != null -> rec.recommendedSide
            else -> TradeSide.LONG
        }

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
            effectiveAvailableUsd = budget.effectiveAvailableUsd,
            selectedSide = resolvedSide,
            isApplyingBotPlan = ctrl.isApplyingBotPlan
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
                        val sess = marketRepository.session.value
                        val targetSymbol = cmd.symbol.trim().ifBlank { sess.activeSymbol }
                        val activeTf = sess.timeframe.lowercase(Locale.US)
                        val currentRec = marketRepository.recommendation.value
                        if (currentRec != null &&
                            currentRec.symbol.equals(targetSymbol, ignoreCase = true) &&
                            currentRec.timeframe.equals(activeTf, ignoreCase = true) &&
                            currentRec.marketMode == sess.marketMode
                        ) {
                            pendingPlanTarget = null
                            emitPlanToTicket(
                                rec = currentRec,
                                tpTier = tier,
                                session = sess,
                                isManualApply = true
                            )
                        } else {
                            pendingPlanTarget = PendingPlanTarget(
                                symbol = targetSymbol.uppercase(Locale.US),
                                timeframe = null,
                                tpTier = tier,
                                isManualApply = true
                            )
                            if (!sess.activeSymbol.equals(targetSymbol, ignoreCase = true)) {
                                viewModelScope.launch(exceptionHandler) {
                                    val res = selectTradingSettingsUseCase(symbol = targetSymbol)
                                    if (res is AppResult.Failure) {
                                        if (pendingPlanTarget?.symbol.equals(targetSymbol, ignoreCase = true)) {
                                            pendingPlanTarget = null
                                        }
                                        _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                                    } else {
                                        val normalizedActive = marketRepository.session.value.activeSymbol
                                        val currentTarget = pendingPlanTarget
                                        if (currentTarget != null &&
                                            currentTarget.symbol.equals(targetSymbol, ignoreCase = true) &&
                                            normalizedActive.isNotBlank()
                                        ) {
                                            pendingPlanTarget = currentTarget.copy(
                                                symbol = normalizedActive.uppercase(Locale.US)
                                            )
                                        }
                                        tryDeliverPendingPlan(marketRepository.recommendation.value)
                                    }
                                }
                            } else if (!marketRepository.isLoading.value) {
                                viewModelScope.launch(exceptionHandler) {
                                    val firstRes = marketRepository.refreshNow(forceOhlcv = false)
                                    tryDeliverPendingPlan(marketRepository.recommendation.value)
                                    var retryRes: AppResult<Unit>? = null
                                    if (pendingPlanTarget?.symbol.equals(targetSymbol, ignoreCase = true) &&
                                        marketRepository.recommendation.value == null
                                    ) {
                                        retryRes = marketRepository.refreshNow(forceOhlcv = true)
                                        tryDeliverPendingPlan(marketRepository.recommendation.value)
                                    }
                                    if (pendingPlanTarget?.symbol.equals(targetSymbol, ignoreCase = true) &&
                                        !marketRepository.isLoading.value &&
                                        marketRepository.recommendation.value == null
                                    ) {
                                        pendingPlanTarget = null
                                        val err = (retryRes as? AppResult.Failure)?.error
                                            ?: (firstRes as? AppResult.Failure)?.error
                                        val detail = if (err != null && err.userMessage.isNotBlank()) {
                                            " (${err.userMessage})"
                                        } else {
                                            ""
                                        }
                                        _effects.send(
                                            TradeUiEffect.ShowMessage(
                                                "Chưa có dữ liệu phân tích cho $targetSymbol — hãy kiểm tra kết nối và thử lại!$detail",
                                                true
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                    navigationBus.consumePendingTradePlan()
                }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            marketRepository.recommendation.collect { rec ->
                tryDeliverPendingPlan(rec)
            }
        }

        viewModelScope.launch(exceptionHandler) {
            var wasLoading = false
            marketRepository.isLoading.collect { loading ->
                if (wasLoading && !loading) {
                    val target = pendingPlanTarget
                    val currentRec = marketRepository.recommendation.value
                    if (target != null && currentRec == null) {
                        pendingPlanTarget = null
                        _effects.send(
                            TradeUiEffect.ShowMessage(
                                "Chưa có dữ liệu phân tích cho ${target.symbol} — hãy kiểm tra kết nối và thử lại!",
                                true
                            )
                        )
                    }
                }
                wasLoading = loading
            }
        }
    }

    private suspend fun tryDeliverPendingPlan(rec: TradeRecommendation?) {
        val target = pendingPlanTarget ?: return
        if (rec == null) return
        val currentSess = marketRepository.session.value
        val symbolMatches = rec.symbol.equals(target.symbol, ignoreCase = true)
        val tfMatches = target.timeframe == null || rec.timeframe.equals(target.timeframe, ignoreCase = true)
        val modeMatches = rec.marketMode == currentSess.marketMode
        if (symbolMatches && tfMatches && modeMatches) {
            pendingPlanTarget = null
            emitPlanToTicket(
                rec = rec,
                tpTier = target.tpTier,
                session = currentSess,
                isManualApply = target.isManualApply
            )
        }
    }

    private fun buildApplyPlanEffect(
        rec: TradeRecommendation,
        tpTier: Int,
        session: TradingSessionState,
        isManualApply: Boolean
    ): TradeUiEffect.ApplyPlanToTicket {
        val safeTier = tpTier.coerceIn(1, 3)
        val effectiveMode = if (session.marketMode == MarketMode.SPOT || rec.marketMode == MarketMode.SPOT) {
            MarketMode.SPOT
        } else {
            session.marketMode
        }
        val resolvedSide = if (effectiveMode == MarketMode.SPOT) {
            TradeSide.LONG
        } else {
            rec.recommendedSide
        }
        val livePx = marketRepository.livePrice.value.price
        val entryPrice = when {
            rec.recommendedEntry.isFinite() && rec.recommendedEntry > 0.0 -> rec.recommendedEntry
            rec.currentPrice.isFinite() && rec.currentPrice > 0.0 -> rec.currentPrice
            livePx.isFinite() && livePx > 0.0 -> livePx
            else -> 0.0
        }
        val refPrice = when {
            rec.currentPrice.isFinite() && rec.currentPrice > 0.0 -> rec.currentPrice
            entryPrice > 0.0 -> entryPrice
            else -> 0.0
        }
        val limits = marketRepository.getMarketLimits(
            symbol = rec.symbol,
            refPrice = refPrice,
            mode = effectiveMode
        )
        val isLotUnit = rec.isLotUnit || limits.isLotUnit || session.platform.isMt5
        val safeMinAmount = limits.minAmount.takeIf { it.isFinite() && it > 0.0 }
            ?: if (isLotUnit) 0.01 else 0.001
        val resolvedAmount = if (rec.suggestedAmount.isFinite() && rec.suggestedAmount > 0.0) {
            rec.suggestedAmount
        } else {
            safeMinAmount
        }
        val stopLoss = rec.stopLoss.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val rawTp = when (safeTier) {
            1 -> rec.tp1Price
            3 -> rec.tp3Price
            else -> rec.tp2Price
        }
        val takeProfit = rawTp.takeIf { it.isFinite() && it > 0.0 }
            ?: rec.tp2Price.takeIf { it.isFinite() && it > 0.0 }
            ?: 0.0

        val lev = if (effectiveMode == MarketMode.SPOT) 1 else session.leverage.coerceAtLeast(1)
        val contractSize = limits.contractSize.takeIf { it.isFinite() && it > 0.0 }
            ?: rec.contractSize.takeIf { it.isFinite() && it > 0.0 }
            ?: 1.0
        val rawMarginPerUnit = limits.marginPerUnit.takeIf { it.isFinite() && it > 0.0 }
            ?: rec.marginPerUnit.takeIf { it.isFinite() && it > 0.0 }
            ?: (refPrice * contractSize)
        val computedMargin = if (resolvedAmount > 0.0 && rawMarginPerUnit > 0.0) {
            (resolvedAmount * rawMarginPerUnit) / lev
        } else {
            0.0
        }
        val marginRequired = if (rec.suggestedAmount.isFinite() && rec.suggestedAmount > 0.0 &&
            rec.marginRequired.isFinite() && rec.marginRequired > 0.0
        ) {
            rec.marginRequired
        } else {
            computedMargin
        }

        val slDist = if (entryPrice > 0.0 && stopLoss > 0.0) abs(entryPrice - stopLoss) else 0.0
        val tpDist = if (entryPrice > 0.0 && takeProfit > 0.0) abs(takeProfit - entryPrice) else 0.0
        val rrRatio = when {
            slDist > 1e-12 && tpDist > 0.0 -> (tpDist / slDist).takeIf { it.isFinite() && it > 0.0 } ?: rec.rrRatio
            rec.rrRatio.isFinite() && rec.rrRatio > 0.0 -> rec.rrRatio
            else -> 0.0
        }

        return TradeUiEffect.ApplyPlanToTicket(
            recommendation = rec,
            tpTier = safeTier,
            symbol = rec.symbol,
            side = resolvedSide,
            timeframe = rec.timeframe.ifBlank { session.timeframe },
            entryPrice = entryPrice,
            amount = resolvedAmount,
            stopLoss = stopLoss,
            takeProfit = takeProfit,
            marginRequired = marginRequired,
            rrRatio = rrRatio,
            isLotUnit = isLotUnit,
            isManualApply = isManualApply
        )
    }

    private suspend fun emitPlanToTicket(
        rec: TradeRecommendation,
        tpTier: Int,
        session: TradingSessionState,
        isManualApply: Boolean
    ) {
        val effect = buildApplyPlanEffect(
            rec = rec,
            tpTier = tpTier,
            session = session,
            isManualApply = isManualApply
        )
        controls.value = controls.value.copy(
            selectedTpTier = effect.tpTier,
            selectedSide = effect.side
        )
        _effects.send(effect)
    }

    private fun handleApplyBotPlanNow(rawTpTier: Int) {
        val tier = rawTpTier.coerceIn(1, 3)
        val sess = marketRepository.session.value
        val existingRec = marketRepository.recommendation.value?.takeIf {
            it.symbol.equals(sess.activeSymbol, ignoreCase = true) &&
                it.timeframe.equals(sess.timeframe, ignoreCase = true) &&
                it.marketMode == sess.marketMode
        }

        if (existingRec != null) {
            pendingPlanTarget = null
            val effect = buildApplyPlanEffect(
                rec = existingRec,
                tpTier = tier,
                session = sess,
                isManualApply = true
            )
            controls.value = controls.value.copy(
                selectedTpTier = effect.tpTier,
                selectedSide = effect.side,
                isApplyingBotPlan = false
            )
            _effects.trySend(effect)
            return
        }

        if (controls.value.isApplyingBotPlan) return
        pendingPlanTarget = null
        controls.value = controls.value.copy(
            selectedTpTier = tier,
            isApplyingBotPlan = true
        )
        viewModelScope.launch(exceptionHandler) {
            try {
                _effects.send(
                    TradeUiEffect.ShowMessage(
                        "⏳ Đang tính lại kế hoạch chuẩn Bot...",
                        false
                    )
                )
                val refreshRes = marketRepository.refreshNow(forceOhlcv = false)
                val latestSess = marketRepository.session.value
                var freshRec = marketRepository.recommendation.value?.takeIf {
                    it.symbol.equals(latestSess.activeSymbol, ignoreCase = true) &&
                        it.timeframe.equals(latestSess.timeframe, ignoreCase = true) &&
                        it.marketMode == latestSess.marketMode
                }
                var retryRes: AppResult<Unit>? = null
                if (freshRec == null) {
                    retryRes = marketRepository.refreshNow(forceOhlcv = true)
                    val retrySess = marketRepository.session.value
                    freshRec = marketRepository.recommendation.value?.takeIf {
                        it.symbol.equals(retrySess.activeSymbol, ignoreCase = true) &&
                            it.timeframe.equals(retrySess.timeframe, ignoreCase = true) &&
                            it.marketMode == retrySess.marketMode
                    } ?: marketRepository.recommendation.value?.takeIf {
                        it.symbol.equals(retrySess.activeSymbol, ignoreCase = true) &&
                            it.marketMode == retrySess.marketMode
                    }
                }
                if (freshRec != null) {
                    emitPlanToTicket(
                        rec = freshRec,
                        tpTier = tier,
                        session = marketRepository.session.value,
                        isManualApply = true
                    )
                } else {
                    val activeSym = marketRepository.session.value.activeSymbol
                    val err = (retryRes as? AppResult.Failure)?.error
                        ?: (refreshRes as? AppResult.Failure)?.error
                    val detail = if (err != null && err.userMessage.isNotBlank()) {
                        " (${err.userMessage})"
                    } else {
                        ""
                    }
                    _effects.send(
                        TradeUiEffect.ShowMessage(
                            "Chưa có dữ liệu phân tích cho $activeSym — hãy kiểm tra kết nối và thử lại!$detail",
                            true
                        )
                    )
                }
            } finally {
                controls.value = controls.value.copy(isApplyingBotPlan = false)
            }
        }
    }

    fun onEvent(event: TradeUiEvent) {
        when (event) {
            is TradeUiEvent.SelectSymbol -> {
                pendingPlanTarget = null
                controls.value = controls.value.copy(selectedSide = null)
                viewModelScope.launch(exceptionHandler) {
                    val res = selectTradingSettingsUseCase(symbol = event.symbol)
                    if (res is AppResult.Failure) {
                        _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is TradeUiEvent.SelectTimeframe -> handleSelectTimeframe(event.timeframe)
            is TradeUiEvent.SelectManualOrderTimeframe -> handleSelectTimeframe(event.timeframe)
            is TradeUiEvent.SelectMarketMode -> {
                controls.value = controls.value.copy(
                    selectedSide = if (event.mode == MarketMode.SPOT) TradeSide.LONG else null
                )
                viewModelScope.launch(exceptionHandler) {
                    val lev = if (event.mode == MarketMode.SPOT) 1 else null
                    val res = selectTradingSettingsUseCase(marketMode = event.mode, leverage = lev)
                    if (res is AppResult.Failure) {
                        _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            is TradeUiEvent.SelectLeverage -> {
                viewModelScope.launch(exceptionHandler) {
                    val res = selectTradingSettingsUseCase(leverage = event.leverage)
                    if (res is AppResult.Failure) {
                        _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                    }
                }
            }
            TradeUiEvent.RefreshChart -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = marketRepository.refreshNow(forceOhlcv = true)) {
                        is AppResult.Success -> Unit
                        is AppResult.Failure -> _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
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
                _effects.trySend(TradeUiEffect.ShowMessage(msg, false))
            }
            TradeUiEvent.ToggleChartMode -> {
                if (marketRepository.session.value.platform.isMt5) {
                    _effects.trySend(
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
                    _effects.trySend(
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
                pendingPlanTarget = pendingPlanTarget?.copy(tpTier = tier)
                val sess = marketRepository.session.value
                marketRepository.recommendation.value
                    ?.takeIf {
                        it.symbol.equals(sess.activeSymbol, ignoreCase = true) &&
                            it.timeframe.equals(sess.timeframe, ignoreCase = true) &&
                            it.marketMode == sess.marketMode
                    }
                    ?.let { rec ->
                        _effects.trySend(TradeUiEffect.ApplyTpOnlyToTicket(rec, tier))
                    }
            }
            is TradeUiEvent.ApplyBotPlanNow -> handleApplyBotPlanNow(event.tpTier)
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
                            _effects.send(
                                TradeUiEffect.ShowMessage(
                                    "✅ Đã mở lệnh ${res.data.side.id} ${res.data.symbol}",
                                    false
                                )
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("TRADE", "VM", "Place order failed: ${res.error.technicalMessage}")
                            _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is TradeUiEvent.BreakevenPosition -> {
                when (val res = manageTradePositionUseCase.moveSlToBreakeven(event.positionId)) {
                    is AppResult.Success -> _effects.trySend(TradeUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.trySend(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is TradeUiEvent.UpdatePositionTpSl -> {
                when (val res = manageTradePositionUseCase.updateTpSl(event.positionId, event.newSl, event.newTp)) {
                    is AppResult.Success -> _effects.trySend(TradeUiEffect.ShowMessage(res.data, false))
                    is AppResult.Failure -> _effects.trySend(TradeUiEffect.ShowMessage(res.error.userMessage, true))
                }
            }
            is TradeUiEvent.ClosePosition -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = manageTradePositionUseCase.close(event.positionId)) {
                        is AppResult.Success -> {
                            _effects.send(TradeUiEffect.ShowMessage("✅ Đã đóng lệnh ${res.data.symbol}", false))
                        }
                        is AppResult.Failure -> {
                            _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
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
                            _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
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
        val tier = controls.value.selectedTpTier

        if (curSess.timeframe.equals(tf, ignoreCase = true) &&
            curRec != null &&
            curRec.symbol.equals(curSym, ignoreCase = true) &&
            curRec.timeframe.equals(tf, ignoreCase = true) &&
            curRec.marketMode == curSess.marketMode
        ) {
            pendingPlanTarget = null
            val effect = buildApplyPlanEffect(
                rec = curRec,
                tpTier = tier,
                session = curSess,
                isManualApply = false
            )
            controls.value = controls.value.copy(selectedSide = effect.side)
            _effects.trySend(effect)
            return
        }

        pendingPlanTarget = PendingPlanTarget(
            symbol = curSym.uppercase(Locale.US),
            timeframe = tf,
            tpTier = tier,
            isManualApply = false
        )
        controls.value = controls.value.copy(selectedSide = null)
        viewModelScope.launch(exceptionHandler) {
            val res = selectTradingSettingsUseCase(timeframe = tf)
            if (res is AppResult.Failure) {
                if (pendingPlanTarget?.timeframe == tf) {
                    pendingPlanTarget = null
                }
                _effects.send(TradeUiEffect.ShowMessage(res.error.userMessage, true))
            } else {
                tryDeliverPendingPlan(marketRepository.recommendation.value)
            }
        }
    }
}
