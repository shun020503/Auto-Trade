package com.example.mybot.feature.trade.presentation

import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform

data class TradeUiState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET,
    val activeSymbol: String = "BTC/USDT",
    val timeframe: String = "4h",
    val marketMode: MarketMode = MarketMode.FUTURES,
    val leverage: Int = 5,
    val livePrice: Double = 0.0,
    val priceDirection: Int = 0,
    val change24h: Double = 0.0,
    val high24h: Double = 0.0,
    val low24h: Double = 0.0,
    val volumeUsdt: Double = 0.0,
    val capTierLabel: String = "Top Cap",
    val candles: List<Candle> = emptyList(),
    val recommendation: TradeRecommendation? = null,
    val positions: List<PositionItem> = emptyList(),
    val backgroundSessions: List<BackgroundSessionSummary> = emptyList(),
    val account: AccountSummary = AccountSummary(),
    val selectedTpTier: Int = 2,
    val marketLimits: MarketLimits = MarketLimits(),
    val tradingViewAllowed: Boolean = true,
    val tradingViewSymbol: String = "BINANCE:BTCUSDT.P",
    val chartMode: ChartRenderMode = ChartRenderMode.BOT_STRUCTURE,
    val exnessQuote: ExnessQuoteSnapshot? = null,
    val isExnessLiveFeed: Boolean = false,
    val allocatedCapitalUsd: Double = 0.0,
    val effectiveAvailableUsd: Double = 10000.0,
    val selectedSide: TradeSide = TradeSide.LONG,
    val isApplyingBotPlan: Boolean = false
)

sealed interface TradeUiEvent {
    data class SelectSymbol(val symbol: String) : TradeUiEvent
    data class SelectTimeframe(val timeframe: String) : TradeUiEvent
    data class SelectManualOrderTimeframe(val timeframe: String) : TradeUiEvent
    data class SelectMarketMode(val mode: MarketMode) : TradeUiEvent
    data class SelectLeverage(val leverage: Int) : TradeUiEvent
    data object RefreshChart : TradeUiEvent
    data object EnableTradingViewChart : TradeUiEvent
    data object ToggleChartMode : TradeUiEvent
    data class SetChartMode(val mode: ChartRenderMode) : TradeUiEvent
    data class SelectTpTier(val tier: Int) : TradeUiEvent
    data class ApplyBotPlanNow(val tpTier: Int = 2) : TradeUiEvent
    data class PlaceOrder(
        val side: TradeSide,
        val amount: Double,
        val stopLoss: Double,
        val takeProfit: Double
    ) : TradeUiEvent
    data class BreakevenPosition(val positionId: String) : TradeUiEvent
    data class UpdatePositionTpSl(
        val positionId: String,
        val newSl: Double,
        val newTp: Double
    ) : TradeUiEvent
    data class ClosePosition(val positionId: String) : TradeUiEvent
    data class SwitchBackgroundSession(val platform: TradingPlatform, val env: AccountEnv) : TradeUiEvent
    data object OpenAdvisorDetail : TradeUiEvent
    data object OpenWalletFull : TradeUiEvent
    data object OpenMt5Settings : TradeUiEvent
}

sealed interface TradeUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : TradeUiEffect
    data class ApplyPlanToTicket(
        val recommendation: TradeRecommendation,
        val tpTier: Int,
        val symbol: String = recommendation.symbol,
        val side: TradeSide = recommendation.recommendedSide,
        val timeframe: String = recommendation.timeframe,
        val entryPrice: Double = recommendation.recommendedEntry,
        val amount: Double = recommendation.suggestedAmount,
        val stopLoss: Double = recommendation.stopLoss,
        val takeProfit: Double = when (tpTier) {
            1 -> recommendation.tp1Price
            3 -> recommendation.tp3Price
            else -> recommendation.tp2Price
        },
        val marginRequired: Double = recommendation.marginRequired,
        val rrRatio: Double = recommendation.rrRatio,
        val isLotUnit: Boolean = recommendation.isLotUnit,
        val isManualApply: Boolean = false
    ) : TradeUiEffect
    data class ApplyTpOnlyToTicket(
        val recommendation: TradeRecommendation,
        val tpTier: Int
    ) : TradeUiEffect
}
