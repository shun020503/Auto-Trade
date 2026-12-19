package com.example.mybot.feature.settings.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform

class ClearExchangeApiUseCase(
    private val settingsRepository: SettingsRepository
) {
    operator fun invoke(platform: TradingPlatform, env: AccountEnv): AppResult<String> =
        settingsRepository.clearCredentials(platform, env)
}
