package com.example.mybot.feature.settings.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.OnboardingEntry
import com.example.mybot.feature.settings.domain.CheckOnboardingUseCase

class SettingsOnboardingEntry(
    private val checkOnboardingUseCase: CheckOnboardingUseCase
) : OnboardingEntry {

    override val flagKey: FeatureFlagKey = FeatureFlagKey.ONBOARDING_ENABLED

    override fun isRequired(): Boolean = checkOnboardingUseCase()

    override fun createFragment(onCompleted: () -> Unit): Fragment =
        FirstLaunchSetupFragment.newInstance(onCompleted)
}
