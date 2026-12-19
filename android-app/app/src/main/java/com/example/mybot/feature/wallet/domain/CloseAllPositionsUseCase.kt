package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.PortfolioRepository

class CloseAllPositionsUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    suspend operator fun invoke(
        reason: String = "Đóng tất cả vị thế"
    ): AppResult<String> = portfolioRepository.closeAllPositions(reason)
}
