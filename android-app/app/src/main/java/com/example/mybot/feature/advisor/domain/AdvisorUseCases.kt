package com.example.mybot.feature.advisor.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.MarketRepository

/**
 * Single-purpose domain use cases for the AI Quant Advisor feature.
 * Depends strictly on `core/contracts` — ZERO cross-feature imports.
 */

class RefreshAdvisorAnalysisUseCase(
    private val marketRepository: MarketRepository
) {
    suspend operator fun invoke(): AppResult<Unit> =
        marketRepository.refreshNow(forceOhlcv = true)
}

class ApplyAdvisorPlanToTradeUseCase(
    private val marketRepository: MarketRepository,
    private val navigationBus: AppNavigationBus
) {
    operator fun invoke(tpTier: Int = 2) {
        val sym = marketRepository.session.value.activeSymbol
        navigationBus.emit(
            AppNavCommand.OpenTrade(
                symbol = sym,
                tpTier = tpTier.coerceIn(1, 3),
                autoFillPlan = true
            )
        )
    }
}
