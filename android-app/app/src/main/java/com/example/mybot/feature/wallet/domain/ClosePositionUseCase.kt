package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.TradeHistoryItem

class ClosePositionUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    suspend operator fun invoke(
        positionId: String,
        reason: String = "Đóng thủ công trên Android"
    ): AppResult<TradeHistoryItem> = portfolioRepository.closePosition(positionId, reason)
}
