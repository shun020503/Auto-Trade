package com.example.mybot.core.config

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Compile-safe feature flag keys controlling dynamic feature registration, AutoBot execution,
 * TradingView WebView availability, and first-launch onboarding.
 */
enum class FeatureFlagKey {
    MARKETS_ENABLED,
    TRADE_ENABLED,
    ADVISOR_ENABLED,
    AUTOBOT_ENABLED,
    WALLET_ENABLED,
    SETTINGS_ENABLED,
    TECH_DOCS_ENABLED,
    LOGS_ENABLED,
    NOTIFICATIONS_ENABLED,
    TRADINGVIEW_WEBVIEW_ENABLED,
    ONBOARDING_ENABLED,
    UPDATES_LOG_ENABLED
}

data class FeatureFlagConfig(
    val marketsEnabled: Boolean = true,
    val tradeEnabled: Boolean = true,
    val advisorEnabled: Boolean = true,
    val autoBotEnabled: Boolean = true,
    val walletEnabled: Boolean = true,
    val settingsEnabled: Boolean = true,
    val techDocsEnabled: Boolean = true,
    val logsEnabled: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val tradingViewWebViewEnabled: Boolean = true,
    val onboardingEnabled: Boolean = true,
    val updatesLogEnabled: Boolean = true
) {
    fun isEnabled(key: FeatureFlagKey): Boolean = when (key) {
        FeatureFlagKey.MARKETS_ENABLED -> marketsEnabled
        FeatureFlagKey.TRADE_ENABLED -> tradeEnabled
        FeatureFlagKey.ADVISOR_ENABLED -> advisorEnabled
        FeatureFlagKey.AUTOBOT_ENABLED -> autoBotEnabled
        FeatureFlagKey.WALLET_ENABLED -> walletEnabled
        FeatureFlagKey.SETTINGS_ENABLED -> settingsEnabled
        FeatureFlagKey.TECH_DOCS_ENABLED -> techDocsEnabled
        FeatureFlagKey.LOGS_ENABLED -> logsEnabled
        FeatureFlagKey.NOTIFICATIONS_ENABLED -> notificationsEnabled
        FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED -> tradingViewWebViewEnabled
        FeatureFlagKey.ONBOARDING_ENABLED -> onboardingEnabled
        FeatureFlagKey.UPDATES_LOG_ENABLED -> updatesLogEnabled
    }

    fun withOverride(key: FeatureFlagKey, enabled: Boolean): FeatureFlagConfig = when (key) {
        FeatureFlagKey.MARKETS_ENABLED -> copy(marketsEnabled = enabled)
        FeatureFlagKey.TRADE_ENABLED -> copy(tradeEnabled = enabled)
        FeatureFlagKey.ADVISOR_ENABLED -> copy(advisorEnabled = enabled)
        FeatureFlagKey.AUTOBOT_ENABLED -> copy(autoBotEnabled = enabled)
        FeatureFlagKey.WALLET_ENABLED -> copy(walletEnabled = enabled)
        FeatureFlagKey.SETTINGS_ENABLED -> copy(settingsEnabled = enabled)
        FeatureFlagKey.TECH_DOCS_ENABLED -> copy(techDocsEnabled = enabled)
        FeatureFlagKey.LOGS_ENABLED -> copy(logsEnabled = enabled)
        FeatureFlagKey.NOTIFICATIONS_ENABLED -> copy(notificationsEnabled = enabled)
        FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED -> copy(tradingViewWebViewEnabled = enabled)
        FeatureFlagKey.ONBOARDING_ENABLED -> copy(onboardingEnabled = enabled)
        FeatureFlagKey.UPDATES_LOG_ENABLED -> copy(updatesLogEnabled = enabled)
    }
}

/**
 * Injected reactive feature flag holder with runtime/test override capability and safe `true` defaults.
 */
class FeatureFlags(
    initial: FeatureFlagConfig = FeatureFlagConfig()
) {
    private val _config = MutableStateFlow(initial)
    val config: StateFlow<FeatureFlagConfig> = _config.asStateFlow()

    fun isEnabled(key: FeatureFlagKey): Boolean = _config.value.isEnabled(key)

    fun setFlag(key: FeatureFlagKey, enabled: Boolean) {
        _config.update { it.withOverride(key, enabled) }
    }
}
