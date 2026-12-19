package com.example.mybot.feature.settings.domain

import com.example.mybot.core.contracts.SettingsRepository

class CheckOnboardingUseCase(
    private val settingsRepository: SettingsRepository
) {
    /** Returns `true` when first-launch onboarding has NOT yet been completed. */
    operator fun invoke(): Boolean = !settingsRepository.isOnboardingCompleted()
}
