package com.example.mybot.feature.markets.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.TradeRecommendation

/**
 * Single-purpose domain use cases for the Markets feature.
 * Depends strictly on `core/contracts` — ZERO cross-feature imports.
 */

class ScanMarketUseCase(
    private val marketRepository: MarketRepository
) {
    suspend operator fun invoke(walletOnly: Boolean = false): AppResult<List<TradeRecommendation>> =
        marketRepository.scanMarket(walletOnly)
}

class RefreshMarketsUseCase(
    private val marketRepository: MarketRepository
) {
    suspend operator fun invoke(forceOhlcv: Boolean = false): AppResult<Unit> =
        marketRepository.refreshNow(forceOhlcv)
}

class OpenSymbolTradeUseCase(
    private val marketRepository: MarketRepository,
    private val navigationBus: AppNavigationBus
) {
    suspend operator fun invoke(
        symbol: String,
        tpTier: Int = 2,
        autoFillPlan: Boolean = true
    ) {
        if (symbol.isNotBlank() && !symbol.equals(marketRepository.session.value.activeSymbol, ignoreCase = true)) {
            marketRepository.selectSymbol(symbol)
        }
        navigationBus.emit(
            AppNavCommand.OpenTrade(
                symbol = symbol.ifBlank { marketRepository.session.value.activeSymbol },
                tpTier = tpTier.coerceIn(1, 3),
                autoFillPlan = autoFillPlan
            )
        )
    }
}
