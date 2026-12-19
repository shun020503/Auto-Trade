package com.example.mybot.feature.markets.presentation

import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform

data class MarketsUiState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val timeframe: String = "4h",
    val marketMode: MarketMode = MarketMode.FUTURES,
    val lastSyncTime: String = "--:--:--",
    val currentTab: Int = 0, // 0 = Markets, 1 = Radar Scanner
    val marketFilter: Int = 0, // 0 = Popular, 1 = All, 2 = Gainers, 3 = Losers
    val radarFilter: Int = 0, // 0 = All, 1 = Grade A+/A, 2 = LONG, 3 = SHORT
    val searchQuery: String = "",
    val totalTickersCount: Int = 0,
    val filteredTickers: List<MarketPairTicker> = emptyList(),
    val filteredScannerResults: List<TradeRecommendation> = emptyList(),
    val isLoading: Boolean = false,
    val isScanning: Boolean = false
)

sealed interface MarketsUiEvent {
    data class SelectTab(val tabIndex: Int) : MarketsUiEvent
    data class SelectFilter(val filterIndex: Int) : MarketsUiEvent
    data class UpdateSearchQuery(val query: String) : MarketsUiEvent
    data object RefreshMarkets : MarketsUiEvent
    data class ScanMarket(val walletOnly: Boolean) : MarketsUiEvent
    data class OpenSymbolTrade(val symbol: String) : MarketsUiEvent
}

sealed interface MarketsUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : MarketsUiEffect
}
