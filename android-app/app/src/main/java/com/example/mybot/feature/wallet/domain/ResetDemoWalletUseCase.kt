package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.PortfolioRepository

class ResetDemoWalletUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    operator fun invoke(targetBalance: Double = 10000.0): AppResult<String> =
        portfolioRepository.resetDemoWallet(targetBalance)
}
