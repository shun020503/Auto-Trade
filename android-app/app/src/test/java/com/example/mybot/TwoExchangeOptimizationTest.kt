package com.example.mybot

import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.ExnessExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Independent audit & verification suite for Track 3:
 * 2-Exchange Optimization (Binance + MT5 only) and v5.8 Core Contracts.
 */
class TwoExchangeOptimizationTest {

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

    private fun resolveAppDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            cwd,
            File(cwd, "app"),
            File(cwd.parentFile ?: cwd, "app")
        )
        return candidates.firstOrNull { File(it, "src/main").isDirectory }
            ?: error("Unable to locate app/ directory from working directory: ${cwd.absolutePath}")
    }

    @Test
    fun tradingPlatform_containsExactlyThreeCorePlatforms_binanceExnessAndMt5() {
        val entries = TradingPlatform.entries
        assertEquals("TradingPlatform must have exactly 3 platforms (BINANCE, EXNESS, MT5)", 3, entries.size)
        assertEquals(listOf(TradingPlatform.BINANCE, TradingPlatform.EXNESS, TradingPlatform.MT5), entries)
        assertFalse(TradingPlatform.BINANCE.isMt5)
        assertFalse(TradingPlatform.BINANCE.isExness)
        assertFalse(TradingPlatform.BINANCE.isLotBased)
        assertTrue(TradingPlatform.EXNESS.isExness)
        assertFalse(TradingPlatform.EXNESS.isMt5)
        assertTrue(TradingPlatform.EXNESS.isLotBased)
        assertTrue(TradingPlatform.MT5.isMt5)
        assertFalse(TradingPlatform.MT5.isExness)
        assertTrue(TradingPlatform.MT5.isLotBased)
        assertFalse(TradingPlatform.BINANCE.needsPassphrase)
        assertFalse(TradingPlatform.EXNESS.needsPassphrase)
        assertFalse(TradingPlatform.MT5.needsPassphrase)
    }

    @Test
    fun tradingPlatform_fromId_mapsLegacyAndUnknownIdsSafelyToBinance() {
        val legacyAndUnknown = listOf("BYBIT", "OKX", "BITGET", "bybit", "okx", "bitget", "unknown", "", "   ", null)
        for (raw in legacyAndUnknown) {
            assertEquals(
                "TradingPlatform.fromId($raw) must safely fall back to BINANCE",
                TradingPlatform.BINANCE,
                TradingPlatform.fromId(raw)
            )
        }
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId("BINANCE"))
        assertEquals(TradingPlatform.BINANCE, TradingPlatform.fromId(" binance "))
        assertEquals(TradingPlatform.EXNESS, TradingPlatform.fromId("EXNESS"))
        assertEquals(TradingPlatform.EXNESS, TradingPlatform.fromId("  exness  "))
        assertEquals(TradingPlatform.MT5, TradingPlatform.fromId("MT5"))
        assertEquals(TradingPlatform.MT5, TradingPlatform.fromId("  mt5  "))

        // Also verify BotStateStore session metadata handles legacy Bybit/OKX/Bitget gracefully
        val tempDir = Files.createTempDirectory("mybot_legacy_meta_test").toFile()
        try {
            val store = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
            for (legacyPlat in listOf("BYBIT", "OKX", "BITGET")) {
                File(tempDir, "bot_session_meta.json").writeText(
                    """{"platform":"$legacyPlat","env":"MAINNET"}""",
                    Charsets.UTF_8
                )
                val meta = store.loadSessionMeta()
                assertEquals(TradingPlatform.BINANCE, meta.platform)
                assertEquals(AccountEnv.MAINNET, meta.env)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun multiCryptoExchangeStrategy_isArchived_absentFromMain_andNotCompiledIntoApp() {
        val appDir = resolveAppDir()
        val archivedStrategy = File(
            appDir,
            "src/archived_exchanges/java/com/example/mybot/feature/exchange/data/MultiCryptoExchangeStrategy.kt"
        )
        val archiveReadme = File(appDir, "src/archived_exchanges/ARCHIVE_README.md")
        val mainStrategy = File(
            appDir,
            "src/main/java/com/example/mybot/feature/exchange/data/MultiCryptoExchangeStrategy.kt"
        )

        assertTrue(
            "Archived MultiCryptoExchangeStrategy.kt must exist at ${archivedStrategy.absolutePath}",
            archivedStrategy.isFile
        )
        assertTrue(
            "Archived MultiCryptoExchangeStrategy.kt must preserve class source",
            archivedStrategy.readText(Charsets.UTF_8).contains("class MultiCryptoExchangeStrategy")
        )
        assertTrue(
            "ARCHIVE_README.md must exist in app/src/archived_exchanges/",
            archiveReadme.isFile && archiveReadme.readText(Charsets.UTF_8).isNotBlank()
        )
        assertFalse(
            "MultiCryptoExchangeStrategy.kt must NOT exist under app/src/main/",
            mainStrategy.exists()
        )

        val anyInMain = File(appDir, "src/main").walkTopDown()
            .filter { it.isFile && it.name == "MultiCryptoExchangeStrategy.kt" }
            .toList()
        assertTrue(
            "No MultiCryptoExchangeStrategy.kt may exist anywhere under app/src/main/: $anyInMain",
            anyInMain.isEmpty()
        )

        // Prove the archived class is NOT compiled onto the runtime/test classpath
        try {
            Class.forName("com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy")
            fail("MultiCryptoExchangeStrategy must NOT be compiled into the app classpath!")
        } catch (_: ClassNotFoundException) {
            // Expected
        }
    }

    @Test
    fun appContainer_registersOnlyBinanceExnessAndMt5Strategies() {
        val tempDir = Files.createTempDirectory("mybot_container_3ex_test").toFile()
        val offlineClient = buildOfflineClient()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = TestDispatcherProvider(),
            httpClient = offlineClient
        )
        try {
            val registry = container.exchangeStrategyRegistry
            val registeredPlatforms = registry.allPlatforms()
            assertEquals("AppContainer must register exactly 3 exchange strategies", 3, registeredPlatforms.size)
            assertEquals(listOf(TradingPlatform.BINANCE, TradingPlatform.EXNESS, TradingPlatform.MT5), registeredPlatforms)

            val binance = registry.get(TradingPlatform.BINANCE)
            val exness = registry.get(TradingPlatform.EXNESS)
            val mt5 = registry.get(TradingPlatform.MT5)
            assertTrue("BINANCE strategy must be BinanceExchangeStrategy", binance is BinanceExchangeStrategy)
            assertTrue("EXNESS strategy must be ExnessExchangeStrategy", exness is ExnessExchangeStrategy)
            assertTrue("MT5 strategy must be Mt5ExchangeStrategy", mt5 is Mt5ExchangeStrategy)
            assertEquals(TradingPlatform.BINANCE, binance.platform)
            assertEquals(TradingPlatform.EXNESS, exness.platform)
            assertEquals(TradingPlatform.MT5, mt5.platform)

            // Verify backing strategyMap contains strictly 3 entries (no hidden/archived strategies)
            val defaultReg = registry as DefaultExchangeStrategyRegistry
            val mapField = DefaultExchangeStrategyRegistry::class.java.getDeclaredField("strategyMap")
            mapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val internalMap = mapField.get(defaultReg) as Map<TradingPlatform, Any>
            assertEquals(3, internalMap.size)
            assertEquals(setOf(TradingPlatform.BINANCE, TradingPlatform.EXNESS, TradingPlatform.MT5), internalMap.keys)
        } finally {
            container.shutdown()
            offlineClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun credentialVault_encryptsSavesLoadsExnessDirectApiAndMt5BridgeFields_andHandlesLegacyJsonWithoutCrashing() {
        val logger = DefaultAppLogger(isDebugBuild = true)
        val vault = CredentialVault.inMemory(logger)

        val rawApiKey = "exn_live_api_key_998877"
        val rawHexSeed = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60"
        val rawAccountId = "102938475"
        val exnessCreds = PlatformCredentials(
            apiKey = "  \"$rawApiKey\u200B\"  ",
            apiSecret = "  $rawHexSeed  ",
            exnessAccountId = "  $rawAccountId  ",
            exnessBaseUrl = "  https://api.exness.com  ",
            exnessWsBaseUrl = "  wss://ws.api.exness.com  "
        )

        vault.saveCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET, exnessCreds)

        // Verify stored ciphertext is genuinely encrypted (no plaintext key, secret, or accountId)
        val memField = CredentialVault::class.java.getDeclaredField("memoryStore")
        memField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val memStore = memField.get(vault) as ConcurrentHashMap<String, String>
        val encryptedBlob = memStore["cred_EXNESS_MAINNET"]
        assertTrue("Encrypted blob must exist in vault", !encryptedBlob.isNullOrBlank())
        assertFalse("Ciphertext must NEVER contain plaintext apiKey", encryptedBlob!!.contains(rawApiKey))
        assertFalse("Ciphertext must NEVER contain plaintext apiSecret", encryptedBlob.contains(rawHexSeed))
        assertFalse("Ciphertext must NEVER contain plaintext exnessAccountId", encryptedBlob.contains(rawAccountId))

        // Verify clean round-trip load + sanitization
        val loaded = vault.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
        assertEquals(rawApiKey, loaded.apiKey)
        assertEquals(rawHexSeed, loaded.apiSecret)
        assertEquals(rawAccountId, loaded.exnessAccountId)
        assertEquals("https://api.exness.com", loaded.exnessBaseUrl)
        assertEquals("wss://ws.api.exness.com", loaded.exnessWsBaseUrl)
        assertTrue(vault.isConfigured(TradingPlatform.EXNESS, AccountEnv.MAINNET))

        // Verify partial Exness credentials are NOT considered configured
        assertFalse(vault.isConfigured(TradingPlatform.EXNESS, PlatformCredentials(apiKey = rawApiKey, apiSecret = rawHexSeed)))
        assertFalse(vault.isConfigured(TradingPlatform.EXNESS, PlatformCredentials(exnessAccountId = rawAccountId)))

        // Verify blank exnessBaseUrl defaults safely to DEFAULT_EXNESS_API_URL
        vault.saveCredentials(
            TradingPlatform.EXNESS,
            AccountEnv.TESTNET,
            PlatformCredentials(apiKey = rawApiKey, apiSecret = rawHexSeed, exnessAccountId = "99887766", exnessBaseUrl = "   ")
        )
        assertEquals(
            PlatformCredentials.DEFAULT_EXNESS_API_URL,
            vault.loadCredentials(TradingPlatform.EXNESS, AccountEnv.TESTNET).exnessBaseUrl
        )

        // Verify auth snapshot masks key/accountId and never leaks raw secret
        val snapshot = vault.getAuthSnapshot(TradingPlatform.EXNESS, AccountEnv.MAINNET)
        val exnessMainInfo = snapshot.envMap[TradingPlatform.EXNESS to AccountEnv.MAINNET]!!
        assertTrue(exnessMainInfo.configured)
        assertTrue("Source label must identify Exness Direct Ed25519", exnessMainInfo.sourceLabel.contains("Exness Direct Ed25519"))
        assertFalse(exnessMainInfo.maskedKey.contains(rawApiKey))
        assertFalse(exnessMainInfo.maskedKey.contains(rawHexSeed))
        assertFalse(exnessMainInfo.maskedKey.contains(rawAccountId))

        // Verify legacy encrypted JSON (containing old v5.8 MetaApi fields & missing v5.9 Exness fields) loads without crashing
        val legacyJson = JSONObject().apply {
            put("apiKey", "")
            put("apiSecret", "")
            put("passphrase", "")
            put("mt5Login", "77889900")
            put("mt5Password", "legacyMt5Pass")
            put("mt5Server", "Exness-MT5Trial7")
            put("mt5BridgeUrl", "")
            put("mt5ApiToken", "legacy_removed_token")
            put("mt5AccountId", "legacy_removed_acc")
            put("mt5Region", "london")
        }.toString()

        val encryptMethod = CredentialVault::class.java.getDeclaredMethod("encrypt", ByteArray::class.java)
        encryptMethod.isAccessible = true
        val legacyEncrypted = encryptMethod.invoke(vault, legacyJson.toByteArray(Charsets.UTF_8)) as String
        memStore["cred_MT5_TESTNET"] = legacyEncrypted

        val loadedLegacy = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.TESTNET)
        assertEquals("77889900", loadedLegacy.mt5Login)
        assertEquals("legacyMt5Pass", loadedLegacy.mt5Password)
        assertEquals("Exness-MT5Trial7", loadedLegacy.mt5Server)
        assertEquals("", loadedLegacy.exnessAccountId)
        assertEquals(PlatformCredentials.DEFAULT_EXNESS_API_URL, loadedLegacy.exnessBaseUrl)
        assertEquals("", loadedLegacy.exnessWsBaseUrl)
        assertEquals("m", loadedLegacy.exnessSymbolSuffix)
    }

    @Test
    fun accountScopeKey_exnessAndMt5_produceDistinctDeterministicHashes_andNeverLeakSecrets() {
        val emptyMt5Scope = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials()
        )
        val emptyExnessScope = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials()
        )
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, emptyMt5Scope)
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, emptyExnessScope)

        val keyA = "SUPER_SECRET_EXNESS_KEY_ALPHA_123456"
        val keyB = "SUPER_SECRET_EXNESS_KEY_BETA_987654"
        val accA = "100200300"
        val accB = "900800700"

        val scopeExA1 = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = keyA, exnessAccountId = accA)
        )
        val scopeExA1Repeat = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = "  $keyA  ", exnessAccountId = "  $accA  ")
        )
        val scopeExDiffAcc = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = keyA, exnessAccountId = accB)
        )
        val scopeExDiffKey = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.MAINNET,
            PlatformCredentials(apiKey = keyB, exnessAccountId = accA)
        )
        val scopeExTestnet = AccountScopeKey.resolveAccountId(
            TradingPlatform.EXNESS,
            AccountEnv.TESTNET,
            PlatformCredentials(apiKey = keyA, exnessAccountId = accA)
        )
        val scopeMt5Bridge = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5Login = accA, mt5Server = "Exness-MT5Real7", mt5BridgeUrl = "http://127.0.0.1:8787")
        )

        // Deterministic
        assertEquals("Identical credentials must hash deterministically", scopeExA1, scopeExA1Repeat)

        // Distinct across accountId, apiKey, env, and platform (EXNESS vs MT5)
        assertNotEquals("Different exnessAccountId must yield distinct scope hash", scopeExA1, scopeExDiffAcc)
        assertNotEquals("Different apiKey must yield distinct scope hash", scopeExA1, scopeExDiffKey)
        assertNotEquals("Different AccountEnv must yield distinct scope hash", scopeExA1, scopeExTestnet)
        assertNotEquals("EXNESS vs MT5 scopes must remain strictly isolated", scopeExA1, scopeMt5Bridge)
        assertNotEquals(scopeExDiffAcc, scopeExDiffKey)

        // Format strictly acc_<12 lowercase hex> and NEVER leaks raw key or accountId text
        val hashRegex = Regex("^acc_[0-9a-f]{12}$")
        val allScopes = listOf(scopeExA1, scopeExDiffAcc, scopeExDiffKey, scopeExTestnet, scopeMt5Bridge)
        for (scope in allScopes) {
            assertTrue("Scope ID must match ^acc_[0-9a-f]{12}$ but was: $scope", hashRegex.matches(scope))
            assertFalse(scope.contains(keyA, ignoreCase = true))
            assertFalse(scope.contains(keyB, ignoreCase = true))
            assertFalse(scope.contains("EXNESS", ignoreCase = true))
            assertFalse(scope.contains("SUPER_SECRET", ignoreCase = true))
            assertFalse(scope.contains(accA, ignoreCase = true))
            assertFalse(scope.contains(accB, ignoreCase = true))
        }
    }

    @Test
    fun credentialSanitizerAndDefaultAppLogger_maskMt5ApiTokenAuthTokenAndBearerSecrets() {
        val mt5Secret = "MT5_SECRET_TOK_111"
        val authSecret = "AUTH_HDR_SECRET_222"
        val bearerSecret = "BEARER_JWT_SECRET_333"
        val ctxMt5Secret = "CTX_MT5_SECRET_444"
        val ctxAuthSecret = "CTX_AUTH_SECRET_555"

        val sample = "mt5ApiToken=$mt5Secret auth-token: $authSecret Bearer $bearerSecret"

        val sanitized = CredentialSanitizer.maskSensitiveText(sample)
        assertFalse("CredentialSanitizer leaked mt5ApiToken: $sanitized", sanitized.contains(mt5Secret))
        assertFalse("CredentialSanitizer leaked auth-token: $sanitized", sanitized.contains(authSecret))
        assertFalse("CredentialSanitizer leaked Bearer token: $sanitized", sanitized.contains(bearerSecret))
        assertTrue(sanitized.contains(CredentialSanitizer.REDACTED_MASK))

        val logger = DefaultAppLogger(isDebugBuild = true)
        logger.e(
            feature = "MT5",
            layer = "CLOUD",
            message = sample,
            context = mapOf(
                "mt5ApiToken" to ctxMt5Secret,
                "auth-token" to ctxAuthSecret,
                "region" to "london"
            ),
            throwable = IllegalStateException("Failed with auth-token=$authSecret and Bearer $bearerSecret")
        )
        val rendered = logger.logs.value.first().message
        assertFalse("DefaultAppLogger leaked mt5ApiToken: $rendered", rendered.contains(mt5Secret))
        assertFalse("DefaultAppLogger leaked auth-token: $rendered", rendered.contains(authSecret))
        assertFalse("DefaultAppLogger leaked Bearer token: $rendered", rendered.contains(bearerSecret))
        assertFalse("DefaultAppLogger leaked context mt5ApiToken: $rendered", rendered.contains(ctxMt5Secret))
        assertFalse("DefaultAppLogger leaked context auth-token: $rendered", rendered.contains(ctxAuthSecret))
        assertTrue(rendered.contains("region=london"))
        assertTrue(rendered.contains(DefaultAppLogger.REDACTED_MASK))
    }

    @Test
    fun credentialSanitizerAndDefaultAppLogger_mustNotLeakAuthorizationBearerHeaderSecrets() {
        // Standard HTTP Authorization: Bearer <token> header format
        val bearerJwt = "eyJhbG.eyJzdWI.sig789"
        val httpHeaderLine = "HTTP 401 Authorization: Bearer $bearerJwt"

        val sanitizedHeader = CredentialSanitizer.maskSensitiveText(httpHeaderLine)
        assertFalse(
            "CredentialSanitizer leaked Bearer token after Authorization header: $sanitizedHeader",
            sanitizedHeader.contains(bearerJwt)
        )

        val logger = DefaultAppLogger(isDebugBuild = true)
        logger.w(
            feature = "MT5",
            layer = "HTTP",
            message = httpHeaderLine
        )
        val logged = logger.logs.value.first().message
        assertFalse(
            "DefaultAppLogger leaked Bearer token after Authorization header: $logged",
            logged.contains(bearerJwt)
        )
    }

    @Test
    fun credentialSanitizerAndDefaultAppLogger_mustNotLeakJsonMt5ApiTokenOrAuthTokenSecrets() {
        // Real-world JSON payload format with quoted keys
        val jsonMt5Tok = "jsonMt5Sec99"
        val jsonAuthTok = "jsonAuthSec88"
        val jsonPayloadLine = """{"mt5ApiToken":"$jsonMt5Tok","auth-token":"$jsonAuthTok"}"""

        val sanitizedJson = CredentialSanitizer.maskSensitiveText(jsonPayloadLine)
        assertFalse(
            "CredentialSanitizer leaked JSON mt5ApiToken: $sanitizedJson",
            sanitizedJson.contains(jsonMt5Tok)
        )
        assertFalse(
            "CredentialSanitizer leaked JSON auth-token: $sanitizedJson",
            sanitizedJson.contains(jsonAuthTok)
        )

        val logger = DefaultAppLogger(isDebugBuild = true)
        logger.w(
            feature = "MT5",
            layer = "HTTP",
            message = "body=$jsonPayloadLine"
        )
        val logged = logger.logs.value.first().message
        assertFalse("DefaultAppLogger leaked JSON mt5ApiToken: $logged", logged.contains(jsonMt5Tok))
        assertFalse("DefaultAppLogger leaked JSON auth-token: $logged", logged.contains(jsonAuthTok))
    }

    @Test
    fun featureFlagKey_updatesLogEnabled_defaultsTrueAndTogglesCleanly() {
        val defaultConfig = FeatureFlagConfig()
        assertTrue(defaultConfig.updatesLogEnabled)
        assertTrue(defaultConfig.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))

        val flags = FeatureFlags()
        assertTrue("UPDATES_LOG_ENABLED must default to true", flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertTrue(flags.config.value.updatesLogEnabled)

        flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, false)
        assertFalse(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertFalse(flags.config.value.updatesLogEnabled)
        // Toggling UPDATES_LOG_ENABLED must not mutate unrelated flags
        assertTrue(flags.isEnabled(FeatureFlagKey.MARKETS_ENABLED))
        assertTrue(flags.isEnabled(FeatureFlagKey.SETTINGS_ENABLED))
        assertTrue(flags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED))

        flags.setFlag(FeatureFlagKey.UPDATES_LOG_ENABLED, true)
        assertTrue(flags.isEnabled(FeatureFlagKey.UPDATES_LOG_ENABLED))
        assertTrue(flags.config.value.updatesLogEnabled)
    }

    @Test
    fun botStateStore_persistsBreakevenPromptDeclined_andDefaultsLegacyPositionsToFalse() {
        val tempDir = Files.createTempDirectory("mybot_be_declined_test").toFile()
        try {
            val store = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
            val declinedPos = PositionItem(
                id = "pos_declined",
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 0.05,
                entryPrice = 90_000.0,
                markPrice = 91_500.0,
                liqPrice = 72_000.0,
                stopLoss = 88_000.0,
                initialStopLoss = 88_000.0,
                tp1Price = 92_000.0,
                takeProfit = 94_000.0,
                tp3Price = 96_000.0,
                marginUsed = 900.0,
                notionalValue = 4_500.0,
                breakevenPromptDeclined = true
            )
            val activePos = declinedPos.copy(id = "pos_not_declined", breakevenPromptDeclined = false)

            store.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PersistedBotState(walletBalance = 10_000.0, positions = listOf(declinedPos, activePos))
            )

            val restored = store.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertEquals(2, restored.positions.size)
            assertTrue(
                "breakevenPromptDeclined=true must be persisted & restored",
                restored.positions.first { it.id == "pos_declined" }.breakevenPromptDeclined
            )
            assertFalse(
                "breakevenPromptDeclined=false must be persisted & restored",
                restored.positions.first { it.id == "pos_not_declined" }.breakevenPromptDeclined
            )

            // Write legacy position JSON missing "breakevenPromptDeclined" completely
            val legacyStateFile = store.stateFileFor(TradingPlatform.MT5, AccountEnv.TESTNET)
            val legacyJson = JSONObject().apply {
                put("walletBalance", 10_000.0)
                put("activeSymbol", "XAU/USD")
                put(
                    "positions",
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", "legacy_pos_1")
                            put("symbol", "XAU/USD")
                            put("side", "LONG")
                            put("marketMode", "FUTURES")
                            put("leverage", 20)
                            put("amount", 0.1)
                            put("entryPrice", 2900.0)
                            put("markPrice", 2910.0)
                            put("stopLoss", 2880.0)
                            put("takeProfit", 2960.0)
                        }
                    )
                )
            }
            legacyStateFile.writeText(legacyJson.toString(2), Charsets.UTF_8)

            val loadedLegacy = store.loadState(TradingPlatform.MT5, AccountEnv.TESTNET)
            assertEquals(1, loadedLegacy.positions.size)
            assertEquals("legacy_pos_1", loadedLegacy.positions.single().id)
            assertFalse(
                "Legacy positions missing breakevenPromptDeclined must default to false",
                loadedLegacy.positions.single().breakevenPromptDeclined
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun auditedUiLayoutsMenusAndBuildGradle_haveZeroLeftoverBybitOkxBitgetControlsOrBrokenIds() {
        val appDir = resolveAppDir()
        val auditedFiles = listOf(
            "src/main/java/com/example/mybot/MainActivity.kt",
            "src/main/res/menu/drawer_nav_menu.xml",
            "src/main/res/layout/fragment_settings.xml",
            "src/main/java/com/example/mybot/feature/settings/presentation/SettingsFragment.kt",
            "src/main/res/layout/fragment_onboarding_setup.xml",
            "src/main/java/com/example/mybot/feature/settings/presentation/FirstLaunchSetupFragment.kt",
            "build.gradle.kts"
        )

        val forbiddenPatterns = listOf(
            Regex("""(?i)\b(bybit|okx|bitget)\b"""),
            Regex("""\b(pillPlatBybit|pillPlatOkx|pillPlatBitget|onbPlatBybit|onbPlatOkx|onbPlatBitget)\b"""),
            Regex("""\b(drawer_platform_bybit|drawer_platform_okx|drawer_platform_bitget)\b"""),
            Regex("""\b(groupPassphrase|etPassphrase|onbGroupPassphrase|onbEtPassphrase)\b"""),
            Regex("""archived_exchanges""")
        )

        val violations = mutableListOf<String>()
        for (relPath in auditedFiles) {
            val file = File(appDir, relPath)
            assertTrue("Expected audited file to exist: ${file.absolutePath}", file.isFile)
            file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                for (pattern in forbiddenPatterns) {
                    if (pattern.containsMatchIn(line)) {
                        violations.add("$relPath:${idx + 1} matched ${pattern.pattern} -> ${line.trim()}")
                    }
                }
            }
        }

        assertTrue(
            "Found leftover Bybit/OKX/Bitget UI controls, broken passphrase IDs, or archived_exchanges in Gradle:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }
}
