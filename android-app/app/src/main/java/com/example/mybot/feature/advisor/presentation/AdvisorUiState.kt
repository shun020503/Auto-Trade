package com.example.mybot.feature.advisor.presentation

import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform

data class AdvisorUiState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val activeSymbol: String = "BTC/USDT",
    val timeframe: String = "4h",
    val marketMode: MarketMode = MarketMode.FUTURES,
    val quoteCurrency: String = "USDT",
    val selectedTab: Int = 0, // 0 = Narrative, 1 = 8 Layers & ICT
    val recommendation: TradeRecommendation? = null,
    val narrative: AdvisorNarrative? = null,
    val isLoading: Boolean = false
)

sealed interface AdvisorUiEvent {
    data class SelectTab(val tabIndex: Int) : AdvisorUiEvent
    data object RefreshAnalysis : AdvisorUiEvent
    data class ApplyPlanToTrade(val tpTier: Int) : AdvisorUiEvent
}

sealed interface AdvisorUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : AdvisorUiEffect
}
