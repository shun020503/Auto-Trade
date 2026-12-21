package com.example.mybot.feature.settings.presentation

import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AuthStatusSnapshot
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.RemoteCloudConfig
import com.example.mybot.core.contracts.RemoteCloudStatus
import com.example.mybot.core.contracts.TradingPlatform

data class SettingsUiState(
    val activePlatform: TradingPlatform = TradingPlatform.BINANCE,
    val activeEnv: AccountEnv = AccountEnv.TESTNET,
    val selectedPlatform: TradingPlatform = TradingPlatform.BINANCE,
    val selectedEnv: AccountEnv = AccountEnv.TESTNET,
    val authStatus: AuthStatusSnapshot = AuthStatusSnapshot(),
    val isBusy: Boolean = false,
    val feedbackMessage: String? = null,
    val feedbackIsSuccess: Boolean = true,
    val ramSaverEnabled: Boolean = false,
    val updatesLogEnabled: Boolean = true,
    val guardianKeepAliveEnabled: Boolean = true,
    val remoteCloudConfig: RemoteCloudConfig = RemoteCloudConfig(),
    val remoteCloudStatus: RemoteCloudStatus = RemoteCloudStatus(),
    val isCloudBusy: Boolean = false
)

sealed interface SettingsUiEvent {
    data class SelectPlatform(val platform: TradingPlatform) : SettingsUiEvent
    data class SelectEnv(val env: AccountEnv) : SettingsUiEvent
    data object QuickActivateSelected : SettingsUiEvent
    data class VerifyCredentials(val creds: PlatformCredentials) : SettingsUiEvent
    data class SaveAndActivate(
        val creds: PlatformCredentials,
        val completeOnboarding: Boolean = false
    ) : SettingsUiEvent
    data object SkipOnboardingDemo : SettingsUiEvent
    data object ClearCredentials : SettingsUiEvent
    data object ActivateInstantMt5Demo : SettingsUiEvent
    data class SetRamSaverMode(val enabled: Boolean) : SettingsUiEvent
    data class SetGuardianKeepAlive(val enabled: Boolean) : SettingsUiEvent
    data class SaveRemoteCloudConfig(val serverUrl: String, val apiToken: String) : SettingsUiEvent
    data class TestRemoteCloudConnection(val serverUrl: String, val apiToken: String) : SettingsUiEvent
}

sealed interface SettingsUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : SettingsUiEffect
    data object ClearInputFields : SettingsUiEffect
    data object OnboardingCompleted : SettingsUiEffect
}
