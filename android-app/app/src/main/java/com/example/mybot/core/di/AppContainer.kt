package com.example.mybot.core.di

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.mybot.BuildConfig
import com.example.mybot.core.common.DefaultDispatcherProvider
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureRegistry
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.OnboardingEntry
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionEnginePort
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.HttpClientProvider
import com.example.mybot.core.network.RemoteCloudEngineClient
import com.example.mybot.core.notifications.TradeNotificationController
import com.example.mybot.core.notifications.TradeNotificationModule
import com.example.mybot.core.service.BotGuardianService
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.advisor.domain.ApplyAdvisorPlanToTradeUseCase
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.SaveAutoBotConfigUseCase
import com.example.mybot.feature.autobot.domain.ToggleAutoBotUseCase
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.ExnessExchangeStrategy
import com.example.mybot.feature.exchange.data.MarketSizingParams
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.TrackedPositionRef
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.logs.domain.ClearLogsUseCase
import com.example.mybot.feature.logs.domain.ObserveLogsUseCase
import com.example.mybot.feature.markets.domain.OpenSymbolTradeUseCase
import com.example.mybot.feature.markets.domain.RefreshMarketsUseCase
import com.example.mybot.feature.markets.domain.ScanMarketUseCase
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.settings.domain.CheckOnboardingUseCase
import com.example.mybot.feature.settings.domain.ClearExchangeApiUseCase
import com.example.mybot.feature.settings.domain.CompleteOnboardingUseCase
import com.example.mybot.feature.settings.domain.SaveExchangeApiUseCase
import com.example.mybot.feature.settings.domain.VerifyExchangeApiUseCase
import com.example.mybot.feature.techdocs.domain.BuildTechDocsTelemetryUseCase
import com.example.mybot.feature.trade.domain.ManageTradePositionUseCase
import com.example.mybot.feature.trade.domain.PlaceManualOrderUseCase
import com.example.mybot.feature.trade.domain.ResolveTradeChartSymbolUseCase
import com.example.mybot.feature.trade.domain.SelectTradingSettingsUseCase
import com.example.mybot.feature.wallet.domain.CloseAllPositionsUseCase
import com.example.mybot.feature.wallet.domain.ClosePositionUseCase
import com.example.mybot.feature.wallet.domain.MoveSlToBreakevenUseCase
import com.example.mybot.feature.wallet.domain.PositionManager
import com.example.mybot.feature.wallet.domain.ResetDemoWalletUseCase
import com.example.mybot.feature.wallet.domain.SyncWalletUseCase
import com.example.mybot.feature.wallet.domain.UpdatePositionTpSlUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/**
 * Type-safe generic ViewModel factory helper allowing every Feature Fragment to create its own
 * scoped ViewModel cleanly with Manual DI (zero Hilt/Koin reflection overhead).
 */
inline fun <reified VM : ViewModel> viewModelFactory(
    crossinline creator: () -> VM
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(VM::class.java)) {
            return creator() as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}

/**
 * Application Composition Root (Manual Dependency Injection Container).
 *
 * Owns all application-scoped singletons, wires cross-repository coordination hooks without
 * circular constructor dependencies, and exposes feature use cases & [FeatureRegistry].
 */
class AppContainer(
    appContext: Context?,
    stateDirOverride: File? = null,
    initialFlags: FeatureFlagConfig = FeatureFlagConfig(),
    isDebugBuild: Boolean = BuildConfig.DEBUG,
    val dispatchers: DispatcherProvider = DefaultDispatcherProvider(),
    val httpClient: OkHttpClient = HttpClientProvider.client
) {
    val logger: AppLogger = DefaultAppLogger(isDebugBuild = isDebugBuild)
    val featureFlags: FeatureFlags = FeatureFlags(initialFlags)
    val navigationBus: AppNavigationBus = DefaultAppNavigationBus()
    val featureRegistry: FeatureRegistry = FeatureRegistry(featureFlags)
    val tradeNotificationController: TradeNotificationController =
        TradeNotificationModule.createController(appContext, logger)
    private val appContextRef: Context? = appContext?.applicationContext

    @Volatile
    var isUiInForeground: Boolean = false

    private val appExceptionHandler = createSafeExceptionHandler(logger, "APP", "CONTAINER")
    val applicationScope: CoroutineScope = CoroutineScope(
        SupervisorJob() + dispatchers.io + appExceptionHandler
    )

    val credentialVault: CredentialVault = CredentialVault(appContext, logger)
    val botStateStore: BotStateStore = when {
        stateDirOverride != null -> BotStateStore(stateDirOverride, logger)
        appContext != null -> BotStateStore(appContext.applicationContext, logger)
        else -> BotStateStore(File(System.getProperty("java.io.tmpdir", "."), "mybot_test_state"), logger)
    }

    val analysisEngine: AnalysisEnginePort = DefaultAnalysisEngine()

    private val binanceStrategy = BinanceExchangeStrategy(httpClient, dispatchers, logger, analysisEngine)
    private val mt5Strategy = Mt5ExchangeStrategy(binanceStrategy, httpClient, dispatchers, logger, analysisEngine)
    private val exnessStrategy = ExnessExchangeStrategy(mt5Strategy, httpClient, dispatchers, logger, analysisEngine)

    val exchangeStrategyRegistry: ExchangeStrategyRegistry = DefaultExchangeStrategyRegistry(
        listOf(binanceStrategy, exnessStrategy, mt5Strategy)
    )

    val remoteCloudClient: RemoteCloudEngineClient = RemoteCloudEngineClient(httpClient, dispatchers, logger)

    private val settingsRepoImpl = DefaultSettingsRepository(
        vault = credentialVault,
        strategyRegistry = exchangeStrategyRegistry,
        dispatchers = dispatchers,
        logger = logger,
        remoteCloudClient = remoteCloudClient
    )
    val settingsRepository: SettingsRepository = settingsRepoImpl

    private val marketRepoImpl = DefaultMarketRepository(
        scope = applicationScope,
        strategyRegistry = exchangeStrategyRegistry,
        analysisEngine = analysisEngine,
        stateStore = botStateStore,
        settingsRepository = settingsRepository,
        navigationBus = navigationBus,
        httpClient = httpClient,
        dispatchers = dispatchers,
        logger = logger
    )
    val marketRepository: MarketRepository = marketRepoImpl

    private val positionEngine: PositionEnginePort = PositionManager(initialBalance = 10000.0)

    private val portfolioRepoImpl = DefaultPortfolioRepository(
        scope = applicationScope,
        positionEngine = positionEngine,
        strategyRegistry = exchangeStrategyRegistry,
        marketRepository = marketRepository,
        settingsRepository = settingsRepository,
        analysisEngine = analysisEngine,
        stateStore = botStateStore,
        navigationBus = navigationBus,
        dispatchers = dispatchers,
        logger = logger
    )
    val portfolioRepository: PortfolioRepository = portfolioRepoImpl

    private val autoTraderEngine = AutoTraderEngine(analysisEngine)

    private val autoBotRepoImpl = DefaultAutoBotRepository(
        engine = autoTraderEngine,
        marketRepository = marketRepository,
        portfolioRepository = portfolioRepository,
        analysisEngine = analysisEngine,
        stateStore = botStateStore,
        featureFlags = featureFlags,
        navigationBus = navigationBus,
        dispatchers = dispatchers,
        logger = logger,
        strategyRegistry = exchangeStrategyRegistry
    )
    val autoBotRepository: AutoBotRepository = autoBotRepoImpl

    // Feature UseCases
    val scanMarketUseCase by lazy { ScanMarketUseCase(marketRepository) }
    val refreshMarketsUseCase by lazy { RefreshMarketsUseCase(marketRepository) }
    val openSymbolTradeUseCase by lazy { OpenSymbolTradeUseCase(marketRepository, navigationBus) }

    val selectTradingSettingsUseCase by lazy { SelectTradingSettingsUseCase(marketRepository) }
    val placeManualOrderUseCase by lazy { PlaceManualOrderUseCase(portfolioRepository) }
    val manageTradePositionUseCase by lazy { ManageTradePositionUseCase(portfolioRepository) }
    val resolveTradeChartSymbolUseCase by lazy {
        ResolveTradeChartSymbolUseCase(marketRepository, exchangeStrategyRegistry)
    }

    val applyAdvisorPlanToTradeUseCase by lazy { ApplyAdvisorPlanToTradeUseCase(marketRepository, navigationBus) }

    val closePositionUseCase by lazy { ClosePositionUseCase(portfolioRepository) }
    val closeAllPositionsUseCase by lazy { CloseAllPositionsUseCase(portfolioRepository) }
    val moveSlToBreakevenUseCase by lazy { MoveSlToBreakevenUseCase(portfolioRepository) }
    val updatePositionTpSlUseCase by lazy { UpdatePositionTpSlUseCase(portfolioRepository) }
    val syncWalletUseCase by lazy { SyncWalletUseCase(portfolioRepository) }
    val resetDemoWalletUseCase by lazy { ResetDemoWalletUseCase(portfolioRepository) }

    val saveAutoBotConfigUseCase by lazy { SaveAutoBotConfigUseCase(autoBotRepository) }
    val toggleAutoBotUseCase by lazy { ToggleAutoBotUseCase(autoBotRepository) }

    val checkOnboardingUseCase by lazy { CheckOnboardingUseCase(settingsRepository) }
    val completeOnboardingUseCase by lazy { CompleteOnboardingUseCase(settingsRepository) }
    val verifyExchangeApiUseCase by lazy { VerifyExchangeApiUseCase(settingsRepository) }
    val saveExchangeApiUseCase by lazy { SaveExchangeApiUseCase(settingsRepository) }
    val clearExchangeApiUseCase by lazy { ClearExchangeApiUseCase(settingsRepository) }

    val buildTechDocsTelemetryUseCase by lazy {
        BuildTechDocsTelemetryUseCase(marketRepository, autoBotRepository, portfolioRepository)
    }

    val observeLogsUseCase by lazy { ObserveLogsUseCase(logger) }
    val clearLogsUseCase by lazy { ClearLogsUseCase(logger) }

    init {
        wireRepositoryHooks()
        syncMt5LiveFeedBridgeConfig()
        syncExnessCredentials()
        settingsRepoImpl.refreshAuthSnapshot()
    }

    fun shouldKeepGuardianAlive(): Boolean =
        settingsRepository.guardianKeepAliveEnabled.value &&
            (portfolioRepository.hasAnyOpenPositionsAcrossAllSessions() || autoBotRepository.status.value.enabled)

    private fun syncMt5LiveFeedBridgeConfig() {
        val mainCreds = settingsRepoImpl.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
        val effective = if (mainCreds.mt5BridgeUrl.isNotBlank()) {
            mainCreds
        } else {
            settingsRepoImpl.loadCredentials(TradingPlatform.MT5, AccountEnv.TESTNET)
        }
        mt5Strategy.configureLiveFeedBridge(
            bridgeUrl = effective.mt5BridgeUrl,
            exnessSuffix = effective.exnessSymbolSuffix
        )
    }

    private fun syncExnessCredentials(targetEnv: AccountEnv? = null) {
        val activeSess = marketRepoImpl.session.value
        val envToLoad = targetEnv ?: if (activeSess.platform.isExness) activeSess.env else AccountEnv.MAINNET
        val creds = settingsRepoImpl.loadCredentials(TradingPlatform.EXNESS, envToLoad)
        exnessStrategy.configureCredentials(creds)
    }

    private fun syncGuardianServiceIfAndroid() {
        val ctx = appContextRef ?: return
        BotGuardianService.syncWithContainer(ctx)
    }

    private fun wireRepositoryHooks() {
        val resolveAccountId: (TradingPlatform, AccountEnv) -> String = { platform, env ->
            AccountScopeKey.resolveAccountId(
                platform,
                env,
                settingsRepoImpl.loadCredentials(platform, env)
            )
        }
        marketRepoImpl.accountIdProvider = resolveAccountId
        autoBotRepoImpl.accountIdProvider = resolveAccountId

        // Reload AutoBotConfig on cold start if initial session already has saved API credentials
        val initialSess = marketRepoImpl.session.value
        if (resolveAccountId(initialSess.platform, initialSess.env) != AccountScopeKey.DEFAULT_ACCOUNT_ID) {
            autoBotRepoImpl.loadConfigForSession(initialSess.platform, initialSess.env)
        }

        settingsRepoImpl.activeSessionProvider = {
            marketRepoImpl.session.value.let { it.platform to it.env }
        }
        settingsRepoImpl.demoBalanceProvider = {
            portfolioRepoImpl.currentWalletBalance()
        }
        settingsRepoImpl.onCredentialsChanged = { platform, env, willActivate ->
            if (platform.isMt5) {
                syncMt5LiveFeedBridgeConfig()
            } else if (platform.isExness) {
                syncExnessCredentials(targetEnv = env)
            }
            val activeSess = marketRepoImpl.session.value
            val isActiveSession = activeSess.platform == platform && activeSess.env == env
            if (!willActivate && isActiveSession) {
                marketRepoImpl.syncActiveAccountScopeWithoutSwitching()
                if (platform.isLotBased) {
                    marketRepoImpl.reconnectRealtimeStreamsIfRunning()
                }
            }
            portfolioRepoImpl.onCredentialsChanged(platform, env)
            if (!willActivate && isActiveSession) {
                autoBotRepoImpl.loadConfigForSession(platform, env)
                marketRepoImpl.recalculateActiveAnalysisFromCache()
                applicationScope.launch(dispatchers.io + appExceptionHandler) {
                    portfolioRepoImpl.syncWalletAndLivePositions()
                }
            }
        }
        settingsRepoImpl.onGuardianKeepAliveChanged = {
            syncGuardianServiceIfAndroid()
        }
        settingsRepoImpl.onActivatePlatform = { platform, env ->
            marketRepoImpl.switchPlatform(platform, envOverride = env)
        }

        marketRepoImpl.onSessionSwitched = { platform, env ->
            if (platform.isExness) {
                syncExnessCredentials(targetEnv = env)
            } else if (platform.isMt5) {
                syncMt5LiveFeedBridgeConfig()
            }
            portfolioRepoImpl.loadSession(platform, env)
            autoBotRepoImpl.loadConfigForSession(platform, env)
            settingsRepoImpl.refreshAuthSnapshot()
            portfolioRepoImpl.syncWalletAndLivePositions()
        }
        marketRepoImpl.onLoopsStarted = {
            portfolioRepoImpl.syncWalletAndLivePositions()
        }
        marketRepoImpl.onFastTickPrices = { prices ->
            portfolioRepoImpl.onLivePricesUpdated(prices)
        }
        marketRepoImpl.onBackgroundPriceMonitorTick = { sharedPrices ->
            portfolioRepoImpl.monitorBackgroundSessionsPrices(sharedPrices)
        }
        marketRepoImpl.onBackgroundTrailingTick = {
            portfolioRepoImpl.monitorBackgroundSessionsTrailingStops()
        }
        marketRepoImpl.onSymbolCandlesUpdated = { symbol, enrichedCandles, livePrice, marketMode, timeframe ->
            portfolioRepoImpl.evaluateStructureTrailingStops(
                symbol = symbol,
                enrichedCandles = enrichedCandles,
                livePrice = livePrice,
                marketMode = marketMode,
                timeframe = timeframe
            )
        }
        marketRepoImpl.onScanCompleted = { scanned ->
            autoBotRepoImpl.evaluateCycle(scanned)
        }
        marketRepoImpl.openPositionSymbolsProvider = {
            val activePosPlatform = portfolioRepoImpl.accountSummary.value.platform
            portfolioRepoImpl.positions.value.map {
                TrackedPositionRef(
                    symbol = it.symbol,
                    marketMode = it.marketMode,
                    entryTimeframe = it.entryTimeframe,
                    platform = activePosPlatform
                )
            }
        }
        marketRepoImpl.backgroundOpenSymbolsProvider = { platform ->
            portfolioRepoImpl.getBackgroundOpenSymbolsForPlatform(platform)
        }
        marketRepoImpl.sizingParamsProvider = {
            val cfg = autoBotRepoImpl.status.value.config
            val acc = portfolioRepoImpl.accountSummary.value
            val rawEquity = maxOf(acc.totalEquity, portfolioRepoImpl.currentWalletBalance())
            val walletAvailable = acc.availableBalance.takeIf { it.isFinite() && it >= 0.0 } ?: rawEquity
            val budget = cfg.resolveCapitalBudget(
                walletEquityUsd = rawEquity,
                walletAvailableUsd = walletAvailable,
                openMarginUsedUsd = acc.marginUsed
            )
            MarketSizingParams(
                balanceUsd = budget.effectiveEquityUsd,
                riskPerTrade = cfg.riskPerTradePct / 100.0,
                maxExposure = cfg.capitalPerTradePct / 100.0,
                allowedSymbols = cfg.allowedSymbols,
                maxScanCoins = cfg.maxCoins,
                tradingTimeframe = cfg.tradingTimeframe,
                minVolume24hUsd = cfg.minVolume24hUsd,
                enforceLiquidityFilter = cfg.enforceLiquidityFilter,
                mtfFilterMode = cfg.mtfFilterMode
            )
        }
        marketRepoImpl.heldAssetsProvider = {
            portfolioRepoImpl.getCachedWalletAssets()
        }
        marketRepoImpl.isAutoBotEnabledProvider = {
            autoBotRepoImpl.status.value.enabled
        }

        portfolioRepoImpl.onSymbolClosed = { sym ->
            autoBotRepoImpl.recordSymbolClosed(sym)
        }
        portfolioRepoImpl.onPositionsCountChanged = { count ->
            autoBotRepoImpl.syncOpenPositionsCount(count)
            syncGuardianServiceIfAndroid()
        }
        portfolioRepoImpl.onWalletAssetsUpdated = {
            marketRepoImpl.refreshTickerHeldBalances()
            marketRepoImpl.recalculateActiveAnalysisFromCache()
        }
        portfolioRepoImpl.onTradeAlert = { ev ->
            tradeNotificationController.onTradeEvent(ev)
        }

        autoBotRepoImpl.onConfigUpdated = {
            marketRepoImpl.recalculateActiveAnalysisFromCache()
            syncGuardianServiceIfAndroid()
        }

        autoBotRepoImpl.onEnabledTriggered = {
            syncGuardianServiceIfAndroid()
            applicationScope.launch(dispatchers.io + appExceptionHandler) {
                marketRepoImpl.scanMarket(walletOnly = false)
            }
        }
    }

    /**
     * Registers all pluggable [FeatureEntry] screens and optional [OnboardingEntry] into [featureRegistry].
     */
    fun registerFeatures(
        entries: List<FeatureEntry>,
        onboardingEntry: OnboardingEntry? = null
    ) {
        featureRegistry.register(entries, onboardingEntry)
    }

    fun shutdown() {
        marketRepository.stopRealtimeLoops()
        applicationScope.cancel()
    }
}
