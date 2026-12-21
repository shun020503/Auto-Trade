package com.example.mybot.feature.trade.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform

/**
 * Single-purpose domain use cases for the Trade feature.
 * Depends strictly on `core/contracts` — ZERO cross-feature imports.
 */

class SelectTradingSettingsUseCase(
    private val marketRepository: MarketRepository
) {
    suspend operator fun invoke(
        symbol: String? = null,
        timeframe: String? = null,
        marketMode: MarketMode? = null,
        leverage: Int? = null
    ): AppResult<Unit> = marketRepository.updateTradingSettings(
        symbol = symbol,
        timeframe = timeframe,
        marketMode = marketMode,
        leverage = leverage
    )
}

class PlaceManualOrderUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    suspend operator fun invoke(
        side: TradeSide,
        amount: Double,
        stopLoss: Double,
        takeProfit: Double,
        priceOverride: Double = 0.0,
        reason: String = "Đặt lệnh tay trên Android",
        entryTimeframeOverride: String? = null
    ): AppResult<PositionItem> = portfolioRepository.openPosition(
        side = side,
        amount = amount,
        stopLoss = stopLoss,
        takeProfit = takeProfit,
        priceOverride = priceOverride,
        reason = reason,
        entryTimeframeOverride = entryTimeframeOverride
    )
}

class ManageTradePositionUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    suspend fun close(positionId: String): AppResult<TradeHistoryItem> =
        portfolioRepository.closePosition(positionId, "Đóng lệnh từ màn hình Trade")

    fun moveSlToBreakeven(positionId: String): AppResult<String> =
        portfolioRepository.moveSlToBreakeven(positionId)

    fun updateTpSl(positionId: String, newSl: Double, newTp: Double): AppResult<String> =
        portfolioRepository.updatePositionTpSl(positionId, newSl, newTp)
}

class ResolveTradeChartSymbolUseCase(
    private val marketRepository: MarketRepository,
    private val exchangeStrategyRegistry: ExchangeStrategyRegistry? = null
) {
    fun getMarketLimits(symbol: String, refPrice: Double, mode: MarketMode): MarketLimits =
        marketRepository.getMarketLimits(symbol, refPrice, mode)

    fun isExnessLiveFeedActive(platform: TradingPlatform = TradingPlatform.MT5): Boolean =
        exchangeStrategyRegistry?.get(platform)?.isExnessLiveFeedActive() == true

    fun getExnessQuoteSnapshot(
        symbol: String,
        platform: TradingPlatform = TradingPlatform.MT5
    ): ExnessQuoteSnapshot? =
        exchangeStrategyRegistry?.get(platform)?.getExnessQuoteSnapshot(symbol)
}
