package com.example.mybot.feature.settings.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform

class VerifyExchangeApiUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>> =
        settingsRepository.verifyCredentials(platform, env, creds)
}
