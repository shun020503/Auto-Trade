package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.PortfolioRepository

class SyncWalletUseCase(
    private val portfolioRepository: PortfolioRepository
) {
    suspend operator fun invoke(): AppResult<AccountSummary> =
        portfolioRepository.syncWalletAndLivePositions()
}
