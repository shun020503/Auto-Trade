package com.example.mybot

import android.app.Application
import android.content.Context
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.notifications.NotificationFeatureEntry
import com.example.mybot.core.updates.AppUpdatesFeatureEntry
import com.example.mybot.feature.advisor.presentation.AdvisorFeatureEntry
import com.example.mybot.feature.autobot.presentation.AutoBotFeatureEntry
import com.example.mybot.feature.logs.presentation.LogsFeatureEntry
import com.example.mybot.feature.markets.presentation.MarketsFeatureEntry
import com.example.mybot.feature.settings.presentation.SettingsFeatureEntry
import com.example.mybot.feature.settings.presentation.SettingsOnboardingEntry
import com.example.mybot.feature.techdocs.presentation.TechDocsFeatureEntry
import com.example.mybot.feature.trade.presentation.TradeFeatureEntry
import com.example.mybot.feature.wallet.presentation.WalletFeatureEntry

/**
 * Single Application Composition Root.
 * Initializes Manual DI [AppContainer] and registers all 10 isolated [com.example.mybot.core.contracts.FeatureEntry]
 * plugins plus [SettingsOnboardingEntry] into [AppContainer.featureRegistry].
 */
class MyBotApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(appContext = this)
        container.registerFeatures(
            entries = listOf(
                MarketsFeatureEntry(),
                TradeFeatureEntry(),
                AdvisorFeatureEntry(),
                AutoBotFeatureEntry(),
                WalletFeatureEntry(),
                SettingsFeatureEntry(),
                TechDocsFeatureEntry(),
                AppUpdatesFeatureEntry(),
                LogsFeatureEntry(),
                NotificationFeatureEntry()
            ),
            onboardingEntry = SettingsOnboardingEntry(container.checkOnboardingUseCase)
        )
    }
}

val Context.appContainer: AppContainer
    get() = (applicationContext as MyBotApplication).container
