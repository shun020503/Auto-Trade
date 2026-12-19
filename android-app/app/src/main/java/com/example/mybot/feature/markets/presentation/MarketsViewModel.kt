package com.example.mybot.feature.markets.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.feature.markets.domain.OpenSymbolTradeUseCase
import com.example.mybot.feature.markets.domain.RefreshMarketsUseCase
import com.example.mybot.feature.markets.domain.ScanMarketUseCase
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

class MarketsViewModel(
    private val marketRepository: MarketRepository,
    private val refreshMarketsUseCase: RefreshMarketsUseCase,
    private val scanMarketUseCase: ScanMarketUseCase,
    private val openSymbolTradeUseCase: OpenSymbolTradeUseCase,
    private val logger: AppLogger
) : ViewModel() {

    private data class FilterState(
        val currentTab: Int = 0,
        val marketFilter: Int = 0,
        val radarFilter: Int = 0,
        val searchQuery: String = ""
    )

    private val exceptionHandler = createSafeExceptionHandler(logger, "MARKETS", "VM") { err ->
        _effects.tryEmit(MarketsUiEffect.ShowMessage(err.message ?: "Lỗi xử lý thị trường", true))
    }

    private val filterState = MutableStateFlow(FilterState())

    private val _effects = MutableSharedFlow<MarketsUiEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<MarketsUiEffect> = _effects.asSharedFlow()

    private val lastSyncTimeFlow = marketRepository.livePrice
        .map { it.lastSyncTime }
        .distinctUntilChanged()

    private val marketDataFlow = combine(
        marketRepository.session,
        lastSyncTimeFlow,
        marketRepository.tickers,
        marketRepository.scannerResults,
        combine(marketRepository.isLoading, marketRepository.isScanning) { l, s -> l to s }
    ) { session, lastSyncTime, tickers, scanner, flags ->
        MarketSnapshot(session, lastSyncTime, tickers, scanner, flags.first, flags.second)
    }

    private data class MarketSnapshot(
        val session: TradingSessionState,
        val lastSyncTime: String,
        val tickers: List<MarketPairTicker>,
        val scanner: List<TradeRecommendation>,
        val isLoading: Boolean,
        val isScanning: Boolean
    )

    val uiState: StateFlow<MarketsUiState> = combine(
        marketDataFlow,
        filterState
    ) { snap, filter ->
        val q = filter.searchQuery.trim()

        val filteredTickers: List<MarketPairTicker> = if (snap.tickers.isEmpty()) {
            emptyList()
        } else {
            val out = ArrayList<MarketPairTicker>(snap.tickers.size)
            for (ticker in snap.tickers) {
                if (q.isEmpty() ||
                    ticker.symbol.contains(q, ignoreCase = true) ||
                    ticker.capTierLabel.contains(q, ignoreCase = true)
                ) {
                    out.add(ticker)
                }
            }
            val comparator = when (filter.marketFilter) {
                0 -> if (snap.session.platform == TradingPlatform.BINANCE) {
                    TICKER_BINANCE_LIQUIDITY_COMPARATOR
                } else {
                    TICKER_POPULAR_COMPARATOR
                }
                1 -> TICKER_VOLUME_DESC_COMPARATOR
                2 -> TICKER_CHANGE_DESC_COMPARATOR
                else -> TICKER_CHANGE_ASC_COMPARATOR
            }
            out.sortWith(comparator)
            if (filter.marketFilter == 0 && out.size > POPULAR_LIMIT) {
                out.subList(POPULAR_LIMIT, out.size).clear()
            }
            out
        }

        val filteredScanner: List<TradeRecommendation> = if (snap.scanner.isEmpty()) {
            emptyList()
        } else {
            val out = ArrayList<TradeRecommendation>(snap.scanner.size)
            for (rec in snap.scanner) {
                if (q.isNotEmpty() &&
                    !rec.symbol.contains(q, ignoreCase = true) &&
                    !rec.signalGrade.contains(q, ignoreCase = true)
                ) {
                    continue
                }
                val passesRadar = when (filter.radarFilter) {
                    1 -> rec.signalGrade.startsWith("A", ignoreCase = true)
                    2 -> rec.recommendedSide == TradeSide.LONG
                    3 -> rec.recommendedSide == TradeSide.SHORT
                    else -> true
                }
                if (passesRadar) {
                    out.add(rec)
                }
            }
            out.sortWith(SCANNER_SCORE_DESC_COMPARATOR)
            out
        }

        MarketsUiState(
            platform = snap.session.platform,
            timeframe = snap.session.timeframe,
            marketMode = snap.session.marketMode,
            lastSyncTime = snap.lastSyncTime,
            currentTab = filter.currentTab,
            marketFilter = filter.marketFilter,
            radarFilter = filter.radarFilter,
            searchQuery = filter.searchQuery,
            totalTickersCount = snap.tickers.size,
            filteredTickers = filteredTickers,
            filteredScannerResults = filteredScanner,
            isLoading = snap.isLoading,
            isScanning = snap.isScanning
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MarketsUiState()
    )

    fun onEvent(event: MarketsUiEvent) {
        when (event) {
            is MarketsUiEvent.SelectTab -> {
                filterState.value = filterState.value.copy(currentTab = event.tabIndex.coerceIn(0, 1))
            }
            is MarketsUiEvent.SelectFilter -> {
                val cur = filterState.value
                filterState.value = if (cur.currentTab == 0) {
                    cur.copy(marketFilter = event.filterIndex.coerceIn(0, 3))
                } else {
                    cur.copy(radarFilter = event.filterIndex.coerceIn(0, 3))
                }
            }
            is MarketsUiEvent.UpdateSearchQuery -> {
                filterState.value = filterState.value.copy(searchQuery = event.query)
            }
            MarketsUiEvent.RefreshMarkets -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = refreshMarketsUseCase(forceOhlcv = false)) {
                        is AppResult.Success -> Unit
                        is AppResult.Failure -> {
                            logger.w("MARKETS", "VM", "Refresh failed: ${res.error.technicalMessage}")
                            _effects.emit(MarketsUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is MarketsUiEvent.ScanMarket -> {
                viewModelScope.launch(exceptionHandler) {
                    when (val res = scanMarketUseCase(walletOnly = event.walletOnly)) {
                        is AppResult.Success -> {
                            _effects.emit(
                                MarketsUiEffect.ShowMessage(
                                    "Radar AI đã quét xong ${res.data.size} tín hiệu!",
                                    false
                                )
                            )
                        }
                        is AppResult.Failure -> {
                            logger.w("MARKETS", "VM", "Scan failed: ${res.error.technicalMessage}")
                            _effects.emit(MarketsUiEffect.ShowMessage(res.error.userMessage, true))
                        }
                    }
                }
            }
            is MarketsUiEvent.OpenSymbolTrade -> {
                viewModelScope.launch(exceptionHandler) {
                    openSymbolTradeUseCase(symbol = event.symbol, tpTier = 2, autoFillPlan = true)
                }
            }
        }
    }

    companion object {
        private const val POPULAR_LIMIT = 25

        private val TICKER_POPULAR_COMPARATOR: Comparator<MarketPairTicker> =
            compareBy<MarketPairTicker> { it.capTier }.thenByDescending { it.volumeUsdt }
        private val TICKER_BINANCE_LIQUIDITY_COMPARATOR: Comparator<MarketPairTicker> =
            compareByDescending<MarketPairTicker> { it.volumeUsdt }.thenBy { it.capTier }
        private val TICKER_VOLUME_DESC_COMPARATOR: Comparator<MarketPairTicker> =
            compareByDescending { it.volumeUsdt }
        private val TICKER_CHANGE_DESC_COMPARATOR: Comparator<MarketPairTicker> =
            compareByDescending { it.change24h }
        private val TICKER_CHANGE_ASC_COMPARATOR: Comparator<MarketPairTicker> =
            compareBy { it.change24h }
        private val SCANNER_SCORE_DESC_COMPARATOR: Comparator<TradeRecommendation> =
            compareByDescending { it.confluenceScore }
    }
}
