package com.example.mybot.feature.settings.domain

import com.example.mybot.core.contracts.SettingsRepository

class CompleteOnboardingUseCase(
    private val settingsRepository: SettingsRepository
) {
    operator fun invoke() = settingsRepository.markOnboardingCompleted()
}
