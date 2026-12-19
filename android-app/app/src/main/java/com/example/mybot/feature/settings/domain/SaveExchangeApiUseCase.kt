package com.example.mybot.feature.settings.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform

class SaveExchangeApiUseCase(
    private val settingsRepository: SettingsRepository
) {
    suspend operator fun invoke(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials,
        activate: Boolean = true
    ): AppResult<String> =
        settingsRepository.saveAndActivateCredentials(platform, env, creds, activate)
}
