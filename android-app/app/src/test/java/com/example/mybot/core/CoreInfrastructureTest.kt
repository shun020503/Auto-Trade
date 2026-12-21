package com.example.mybot.core

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.flatMap
import com.example.mybot.core.common.fold
import com.example.mybot.core.common.getOrDefault
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.common.map
import com.example.mybot.core.common.onFailure
import com.example.mybot.core.common.onSuccess
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.FeatureRegistry
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.Mt5Diagnostics
import com.example.mybot.core.contracts.PendingBreakevenRequest
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.feature.advisor.presentation.AdvisorFeatureEntry
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.presentation.AutoBotFeatureEntry
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.logs.presentation.LogsFeatureEntry
import com.example.mybot.feature.markets.presentation.MarketsFeatureEntry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.settings.presentation.SettingsFeatureEntry
import com.example.mybot.feature.techdocs.presentation.TechDocsFeatureEntry
import com.example.mybot.feature.trade.presentation.TradeFeatureEntry
import com.example.mybot.feature.wallet.domain.PositionManager
import com.example.mybot.feature.wallet.presentation.WalletFeatureEntry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class CoreInfrastructureTest {

    private class TestDispatcherProvider : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun buildOfflineClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(250, TimeUnit.MILLISECONDS)
        .readTimeout(250, TimeUnit.MILLISECONDS)
        .addInterceptor(Interceptor { throw IOException("Offline unit test client") })
        .build()

    @Test
    fun appResultAndAllAppErrorSubtypes_workConsistently() {
        val cause = IllegalStateException("root cause")
        val allErrors: List<AppError> = listOf(
            AppError.NetworkError(technicalMessage = "timeout", httpCode = 504, cause = cause),
            AppError.SerializationError(technicalMessage = "malformed json", cause = cause),
            AppError.AuthError(technicalMessage = "bad signature", autoFallbackToDemo = true),
            AppError.BotExecutionError(technicalMessage = "rejected", autoFallbackToDemo = true),
            AppError.ValidationError(technicalMessage = "invalid sl", userMessage = "SL không hợp lệ"),
            AppError.StorageError(technicalMessage = "disk full", cause = cause),
            AppError.UnknownError(technicalMessage = "unexpected", cause = cause)
        )

        assertEquals(7, allErrors.size)
        for (err in allErrors) {
            assertTrue(err.errorCode.isNotBlank())
            assertTrue(err.technicalMessage.isNotBlank())
            assertTrue(err.userMessage.isNotBlank())
        }
        assertEquals(504, (allErrors[0] as AppError.NetworkError).httpCode)
        assertTrue((allErrors[2] as AppError.AuthError).autoFallbackToDemo)
        assertTrue((allErrors[3] as AppError.BotExecutionError).autoFallbackToDemo)

        // Success monad operators
        var successHookCalled = false
        var failureHookCalled = false
        val ok: AppResult<Int> = AppResult.Success(21)
        val mapped = ok
            .map { it * 2 }
            .flatMap { AppResult.Success("val=$it") }
            .onSuccess { successHookCalled = (it == "val=42") }
            .onFailure { failureHookCalled = true }

        assertTrue(mapped.isSuccess)
        assertFalse(mapped.isFailure)
        assertTrue(successHookCalled)
        assertFalse(failureHookCalled)
        assertEquals("val=42", mapped.getOrNull())
        assertEquals("val=42", mapped.getOrDefault("fallback"))
        assertNull(mapped.errorOrNull())
        assertEquals("OK:val=42", mapped.fold(onSuccess = { "OK:$it" }, onFailure = { "ERR:${it.errorCode}" }))

        // Failure monad operators short-circuit map/flatMap
        val err = AppError.ValidationError(technicalMessage = "qty<=0", userMessage = "Khối lượng <= 0")
        val fail: AppResult<Int> = AppResult.Failure(err)
        var capturedErr: AppError? = null
        val mappedFail = fail
            .map { it * 10 }
            .flatMap { AppResult.Success("never") }
            .onSuccess { error("onSuccess must not run for Failure") }
            .onFailure { capturedErr = it }

        assertTrue(mappedFail.isFailure)
        assertFalse(mappedFail.isSuccess)
        assertNull(mappedFail.getOrNull())
        assertEquals("default", mappedFail.getOrDefault("default"))
        assertEquals(err, mappedFail.errorOrNull())
        assertEquals(err, capturedErr)
        assertEquals("ERR:VALIDATION_ERROR", mappedFail.fold(onSuccess = { it }, onFailure = { "ERR:${it.errorCode}" }))
    }

    @Test
    fun defaultAppLogger_formatsTagsRedactsAllSecretsAndSuppressesDebugInRelease() {
        // 1. Debug build logger emits d() + formats [FEATURE][LAYER] + redacts every secret kind
        val debugLogger = DefaultAppLogger(isDebugBuild = true, maxEntries = 20)
        assertEquals("QuantBot", DefaultAppLogger.LOGCAT_TAG)

        val longHexToken = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val longMixedToken = "Xk9mPq7rSt2vWx4yZb8nCd1fGh3jKl5m"
        debugLogger.d(
            feature = "trade",
            layer = "data",
            message = "Headers apiKey=MY_KEY_123 apiSecret=TOP_SECRET_999 passphrase=PASS_88 password=PWD_77 signature=SIG_66 token=TOK_55 raw=$longHexToken mixed=$longMixedToken Bearer $longMixedToken",
            context = mapOf(
                "symbol" to "BTC/USDT",
                "apiKey" to "LIVE_KEY_SHOULD_HIDE",
                "apiSecret" to "LIVE_SECRET_SHOULD_HIDE",
                "passphrase" to "OKX_PASS_HIDE",
                "password" to "MT5_PWD_HIDE",
                "signature" to "HMAC_SIG_HIDE",
                "token" to "JWT_TOKEN_HIDE",
                "note" to "unlabeled=$longHexToken"
            )
        )

        assertEquals(1, debugLogger.logs.value.size)
        val entry = debugLogger.logs.value.first()
        assertEquals("DEBUG", entry.level)
        assertEquals("TRADE", entry.tag)
        assertTrue("Must start with [TRADE][DATA]", entry.message.startsWith("[TRADE][DATA] "))

        // Confirm zero secret leakage anywhere in rendered log line
        val forbiddenLeaks = listOf(
            "MY_KEY_123",
            "TOP_SECRET_999",
            "PASS_88",
            "PWD_77",
            "SIG_66",
            "TOK_55",
            longHexToken,
            longMixedToken,
            "LIVE_KEY_SHOULD_HIDE",
            "LIVE_SECRET_SHOULD_HIDE",
            "OKX_PASS_HIDE",
            "MT5_PWD_HIDE",
            "HMAC_SIG_HIDE",
            "JWT_TOKEN_HIDE"
        )
        for (secret in forbiddenLeaks) {
            assertFalse("Secret leaked into log output: $secret -> ${entry.message}", entry.message.contains(secret))
        }
        assertTrue(entry.message.contains(DefaultAppLogger.REDACTED_MASK))
        assertTrue(entry.message.contains("symbol=BTC/USDT"))

        // Throwable cause redaction + clear()
        debugLogger.e(
            feature = "settings",
            layer = "vault",
            message = "Auth failed",
            throwable = RuntimeException("rejected signature=$longHexToken")
        )
        val errLine = debugLogger.logs.value.first().message
        assertTrue(errLine.startsWith("[SETTINGS][VAULT] "))
        assertFalse(errLine.contains(longHexToken))
        assertTrue(errLine.contains(DefaultAppLogger.REDACTED_MASK))

        debugLogger.clear()
        assertTrue(debugLogger.logs.value.isEmpty())

        // 2. Release build logger (isDebugBuild = false) MUST NOT emit d(...)
        val releaseLogger = DefaultAppLogger(isDebugBuild = false, maxEntries = 20)
        releaseLogger.d("AUTOBOT", "DOMAIN", "Verbose debug trace that must be suppressed in release")
        assertTrue("Debug log must NOT be emitted when isDebugBuild=false", releaseLogger.logs.value.isEmpty())

        releaseLogger.i("AUTOBOT", "DOMAIN", "Info log still allowed in release")
        releaseLogger.success("AUTOBOT", "DOMAIN", "Success log allowed")
        releaseLogger.w("AUTOBOT", "DOMAIN", "Warn log allowed")
        releaseLogger.e("AUTOBOT", "DOMAIN", "Error log allowed")
        assertEquals(4, releaseLogger.logs.value.size)
        assertTrue(releaseLogger.logs.value.none { it.level == "DEBUG" })
    }

    @Test
    fun featureFlagsAndRegistryKillSwitch_removesAutoBotTabAndBlocksRepositoryExecution() = runBlocking {
        val flags = FeatureFlags(FeatureFlagConfig())
        val registry = FeatureRegistry(
            flags = flags,
            initialEntries = listOf(
                MarketsFeatureEntry(),
                TradeFeatureEntry(),
                AdvisorFeatureEntry(),
                AutoBotFeatureEntry(),
                WalletFeatureEntry(),
                SettingsFeatureEntry(),
                TechDocsFeatureEntry(),
                LogsFeatureEntry()
            )
        )

        // Initially all 5 bottom tabs & 3 drawer entries are active and ordered
        val initialBottom = registry.bottomTabEntries()
        assertEquals(listOf("markets", "trade", "advisor", "autobot", "wallet"), initialBottom.map { it.id })
        assertEquals(listOf("settings", "techdocs", "logs"), registry.drawerEntries().map { it.id })
        assertNotNull(registry.findById("autobot"))

        // Flip Kill Switch: AUTOBOT_ENABLED = false
        flags.setFlag(FeatureFlagKey.AUTOBOT_ENABLED, false)
        assertFalse(flags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED))

        val afterKillBottom = registry.bottomTabEntries()
        assertEquals(listOf("markets", "trade", "advisor", "wallet"), afterKillBottom.map { it.id })
        assertTrue(afterKillBottom.zipWithNext().all { (a, b) -> a.meta.order < b.meta.order })
        assertNull("Disabled AutoBot must not be resolvable via findById", registry.findById("autobot"))

        // Verify DefaultAutoBotRepository ALSO enforces kill switch on enable & evaluateCycle
        val tempDir = Files.createTempDirectory("mybot_killswitch_test").toFile()
        val offlineClient = buildOfflineClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val logger = DefaultAppLogger(isDebugBuild = false)
            val dispatchers = TestDispatcherProvider()
            val navBus = DefaultAppNavigationBus()
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(offlineClient, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, offlineClient, dispatchers, logger, analysisEngine)
            val strategyRegistry = DefaultExchangeStrategyRegistry(
                listOf(
                    binance,
                    mt5
                )
            )
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
            val settingsRepo = DefaultSettingsRepository(vault, strategyRegistry, dispatchers, logger)
            val marketRepo = DefaultMarketRepository(
                scope, strategyRegistry, analysisEngine, store, settingsRepo, navBus, offlineClient, dispatchers, logger
            )
            val portfolioRepo = DefaultPortfolioRepository(
                scope, PositionManager(10_000.0), strategyRegistry, marketRepo, settingsRepo, analysisEngine, store, navBus, dispatchers, logger
            )
            val autoBotRepo = DefaultAutoBotRepository(
                engine = AutoTraderEngine(analysisEngine),
                marketRepository = marketRepo,
                portfolioRepository = portfolioRepo,
                analysisEngine = analysisEngine,
                stateStore = store,
                featureFlags = flags,
                navigationBus = navBus,
                dispatchers = dispatchers,
                logger = logger
            )

            // Attempting to enable AutoBot while flag is false must fail & keep enabled=false
            val toggleRes = autoBotRepo.toggleEnabled()
            assertTrue("toggleEnabled must fail when AUTOBOT_ENABLED=false", toggleRes.isFailure)
            assertTrue(toggleRes.errorOrNull() is AppError.ValidationError)
            assertFalse(autoBotRepo.status.value.enabled)

            val saveEnableRes = autoBotRepo.saveConfig(AutoBotConfig(maxPositions = 3), enable = true)
            assertTrue(saveEnableRes.isFailure)
            assertFalse(autoBotRepo.status.value.enabled)

            // Even with a perfect candidate, evaluateCycle must NOT open any position
            val strongCandidate = TradeRecommendation(
                symbol = "BTC/USDT",
                timeframe = "4h",
                marketMode = MarketMode.FUTURES,
                currentPrice = 90_000.0,
                trendStatus = "TĂNG MẠNH (BULLISH)",
                marketRegime = "TRENDING",
                recommendedSide = TradeSide.LONG,
                actionVerdict = "VÀO LỆNH",
                signalGrade = "A+",
                confluenceScore = 90,
                winProbability = 85,
                isSpotDowntrend = false,
                isOverextended = false,
                entryType = "MARKET",
                recommendedEntry = 90_000.0,
                marketEntry = 90_000.0,
                pullbackEntry = 89_500.0,
                deepPullbackEntry = 89_000.0,
                entryZoneText = "90,000",
                entryGuide = "Test",
                stopLoss = 88_000.0,
                slPct = 2.22,
                slReason = "ATR",
                tp1Price = 92_000.0,
                tp2Price = 94_000.0,
                tp3Price = 96_000.0,
                tp1Pct = 2.22,
                tp2Pct = 4.44,
                tp3Pct = 6.67,
                rrRatio = 2.0,
                tpStrategyGuide = "TP",
                suggestedAmount = 0.05,
                marginRequired = 900.0,
                maxLossUsd = 100.0,
                expectedProfitTp1 = 100.0,
                expectedProfitTp2 = 200.0,
                expectedProfitTp3 = 300.0,
                autoRankScore = 95.0
            )
            val cycleRes = autoBotRepo.evaluateCycle(listOf(strongCandidate))
            assertTrue(cycleRes.isSuccess)
            assertFalse(autoBotRepo.status.value.enabled)
            assertTrue(portfolioRepo.positions.value.isEmpty())
            assertTrue(autoBotRepo.status.value.lastDecision.contains("Feature Flag"))
        } finally {
            scope.cancel()
            offlineClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun priceFormatter_handlesBtcEurUsdPepeLotsAndSignedPnl() {
        // BTC (>= 1000 -> thousands separator + 2 decimals)
        assertEquals("95,123.45", PriceFormatter.formatSmartPrice(95_123.45))
        assertEquals(95_123.45, PriceFormatter.roundPrice("BTC/USDT", 95_123.454), 1e-6)

        // EUR/USD (4-decimal display, 5-decimal pipette rounding)
        assertEquals("1.0854", PriceFormatter.formatSmartPrice(1.08540))
        assertEquals(1.08543, PriceFormatter.roundPrice("EUR/USD", 1.085432), 1e-7)
        assertEquals(149.425, PriceFormatter.roundPrice("USD/JPY", 149.4254), 1e-6)

        // PEPE micro-cap (< 0.01 -> 7 decimals)
        assertEquals("0.0000123", PriceFormatter.formatSmartPrice(0.0000123))
        assertEquals(0.0000123, PriceFormatter.roundPrice("PEPE/USDT", 0.00001234), 1e-9)

        // Lot rounding & amount formatting
        assertEquals(0.01, PriceFormatter.roundAmount(0.003, isLotUnit = true), 1e-6)
        assertEquals(0.05, PriceFormatter.roundAmount(0.054, isLotUnit = true), 1e-6)
        assertEquals("0.05", PriceFormatter.formatAmount(0.05, isLotUnit = true))
        assertEquals("0.00250", PriceFormatter.formatAmount(0.0025, isLotUnit = false))

        // Signed PnL
        assertEquals("+50.00", PriceFormatter.formatUsdt(50.0, signed = true))
        assertEquals("-12.35", PriceFormatter.formatUsdt(-12.35, signed = true))
        assertEquals("0.00", PriceFormatter.formatUsdt(0.0, signed = true))
        assertEquals("1,250.50", PriceFormatter.formatUsdt(1_250.50, signed = false))

        // Compact USD & edge cases
        assertEquals("1.25B", PriceFormatter.formatCompactUsd(1_250_000_000.0))
        assertEquals("35.50M", PriceFormatter.formatCompactUsd(35_500_000.0))
        assertEquals("12.5K", PriceFormatter.formatCompactUsd(12_500.0))
        assertEquals("--", PriceFormatter.formatSmartPrice(Double.NaN))
        assertEquals("0.00", PriceFormatter.formatSmartPrice(0.0))
        assertEquals("", PriceFormatter.formatRawPrice(Double.NaN))
    }

    @Test
    fun v59Contracts_threePlatformArchitecture_exnessVault_redaction_andBreakevenDeclinedPersistence() {
        // 1. Clean 3-platform TradingPlatform (BINANCE, EXNESS, MT5) + safe legacy fromId fallback
        assertEquals(
            listOf(TradingPlatform.BINANCE, TradingPlatform.EXNESS, TradingPlatform.MT5),
            TradingPlatform.entries
        )
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BYBIT"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("OKX"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BITGET"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("UNKNOWN_EXCHANGE"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId(null))
        assertEquals(TradingPlatform.EXNESS, TradingPlatform.fromId("exness"))
        assertEquals(TradingPlatform.MT5, TradingPlatform.fromId("mt5"))
        assertTrue(TradingPlatform.EXNESS.isExness && TradingPlatform.EXNESS.isLotBased)
        assertTrue(TradingPlatform.MT5.isMt5 && TradingPlatform.MT5.isLotBased)
        assertFalse(TradingPlatform.BINANCE.isLotBased)

        // 2. FeatureFlagKey.UPDATES_LOG_ENABLED & AppNavCommand.OpenUpdates
        val flags = FeatureFlags()
        assertTrue(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, false)
        assertFalse(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        val navCmd: AppNavCommand = AppNavCommand.OpenUpdates
        assertEquals(AppNavCommand.OpenUpdates, navCmd)

        // 3. Exness Direct API & MT5 Bridge CredentialVault persistence + AccountScopeKey hashing + Mt5Diagnostics defaults
        val logger = DefaultAppLogger(isDebugBuild = true)
        val vault = CredentialVault.inMemory(logger)
        val hexSeed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
        val exnessCreds = PlatformCredentials(
            apiKey = "  \"exn_live_key_999\"  ",
            apiSecret = "  $hexSeed  ",
            exnessAccountId = "  123456789  ",
            exnessBaseUrl = "  https://api.exness.com  ",
            exnessWsBaseUrl = "  wss://ws.api.exness.com  "
        )
        vault.saveCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET, exnessCreds)
        val loaded = vault.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
        assertEquals("exn_live_key_999", loaded.apiKey)
        assertEquals(hexSeed, loaded.apiSecret)
        assertEquals("123456789", loaded.exnessAccountId)
        assertEquals("https://api.exness.com", loaded.exnessBaseUrl)
        assertEquals("wss://ws.api.exness.com", loaded.exnessWsBaseUrl)
        assertTrue(vault.isConfigured(TradingPlatform.EXNESS, AccountEnv.MAINNET))
        val exnessScopeId = AccountScopeKey.resolveAccountId(TradingPlatform.EXNESS, AccountEnv.MAINNET, loaded)
        assertTrue(Regex("^acc_[0-9a-f]{12}$").matches(exnessScopeId))
        assertFalse(exnessScopeId.contains("exn_live_key"))

        val mt5BridgeCreds = PlatformCredentials(
            mt5Login = "88990011",
            mt5Server = "Exness-MT5Real7",
            mt5BridgeUrl = "http://127.0.0.1:8787"
        )
        vault.saveCredentials(TradingPlatform.MT5, AccountEnv.MAINNET, mt5BridgeCreds)
        val loadedMt5 = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
        assertTrue(vault.isConfigured(TradingPlatform.MT5, AccountEnv.MAINNET))
        val mt5ScopeId = AccountScopeKey.resolveAccountId(TradingPlatform.MT5, AccountEnv.MAINNET, loadedMt5)
        assertTrue(Regex("^acc_[0-9a-f]{12}$").matches(mt5ScopeId))
        assertNotEquals(exnessScopeId, mt5ScopeId)

        val defaultDiag = Mt5Diagnostics()
        assertFalse(defaultDiag.bridgeConnected)
        assertFalse(defaultDiag.bridgeWsConnected)
        assertFalse(defaultDiag.exnessLiveFeedActive)
        assertEquals("m", defaultDiag.exnessSymbolSuffix)

        // 4. CredentialSanitizer + DefaultAppLogger mask EXN-* / private_key / auth-token / Bearer / PEM secrets
        val rawLine = "EXN-API-KEY: EXN_KEY_XYZ EXN-SIGN: EXN_SIG_123 EXN-DATA: EXN_DAT_456 auth-token: AUTH_HDR_123 Bearer jwt_secret_token_456"
        val maskedSanitizer = CredentialSanitizer.maskSensitiveText(rawLine)
        assertFalse(maskedSanitizer.contains("EXN_KEY_XYZ"))
        assertFalse(maskedSanitizer.contains("EXN_SIG_123"))
        assertFalse(maskedSanitizer.contains("EXN_DAT_456"))
        assertFalse(maskedSanitizer.contains("AUTH_HDR_123"))
        assertFalse(maskedSanitizer.contains("jwt_secret_token_456"))
        logger.w(
            feature = "EXNESS",
            layer = "API",
            message = rawLine,
            context = mapOf(
                "EXN-API-KEY" to "CTX_EXN_KEY",
                "EXN-SIGN" to "CTX_EXN_SIGN",
                "auth-token" to "CTX_AUTH_HIDE"
            )
        )
        val logged = logger.logs.value.first().message
        assertFalse(logged.contains("EXN_KEY_XYZ"))
        assertFalse(logged.contains("EXN_SIG_123"))
        assertFalse(logged.contains("EXN_DAT_456"))
        assertFalse(logged.contains("AUTH_HDR_123"))
        assertFalse(logged.contains("jwt_secret_token_456"))
        assertFalse(logged.contains("CTX_EXN_KEY"))
        assertFalse(logged.contains("CTX_EXN_SIGN"))
        assertFalse(logged.contains("CTX_AUTH_HIDE"))

        // 5. PendingBreakevenRequest + BreakevenRequested + breakevenPromptDeclined persistence
        val req = PendingBreakevenRequest(
            positionId = "pos_1",
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            entryPrice = 90_000.0,
            currentStopLoss = 88_000.0,
            proposedBreakevenSl = 90_000.0,
            triggerPrice = 92_000.0,
            currentR = 1.0,
            createdAtMs = 1_000L,
            expiresAtMs = 16_000L
        )
        val ev: PositionMonitorEvent = PositionMonitorEvent.BreakevenRequested(req)
        assertTrue(ev is PositionMonitorEvent.BreakevenRequested)

        val pm = PositionManager(10_000.0)
        val opened = (pm.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.05,
            entryPrice = 90_000.0,
            stopLoss = 88_000.0,
            takeProfit = 96_000.0,
            limits = MarketLimits()
        ) as AppResult.Success).data
        assertFalse(opened.breakevenPromptDeclined)
        assertTrue(pm.markBreakevenPromptDeclined(opened.id).isSuccess)
        assertTrue(pm.getPositionById(opened.id)!!.breakevenPromptDeclined)

        val tempDir = Files.createTempDirectory("mybot_v58_contracts_test").toFile()
        try {
            val store = BotStateStore(tempDir, logger)
            store.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PersistedBotState(walletBalance = 10_000.0, positions = pm.snapshotPositions())
            )
            val reloaded = store.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(reloaded.positions.single().breakevenPromptDeclined)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
