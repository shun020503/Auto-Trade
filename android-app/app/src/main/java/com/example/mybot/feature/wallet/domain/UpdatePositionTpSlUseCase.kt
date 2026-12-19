package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.PortfolioRepository

class UpdatePositionTpSlUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    operator fun invoke(positionId: String, newSl: Double, newTp: Double): AppResult<String> =
        portfolioRepository.updatePositionTpSl(positionId, newSl, newTp)
}
