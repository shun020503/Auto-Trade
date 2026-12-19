package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.PortfolioRepository

class MoveSlToBreakevenUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    operator fun invoke(positionId: String): AppResult<String> =
        portfolioRepository.moveSlToBreakeven(positionId)
}
