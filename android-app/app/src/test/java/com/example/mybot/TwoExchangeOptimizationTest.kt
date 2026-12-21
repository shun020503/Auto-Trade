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
    fun tradingPlatform_containsOnlyBinanceAndMt5() {
        val entries = TradingPlatform.entries
        assertEquals("TradingPlatform must have exactly 2 exchanges", 2, entries.size)
        assertEquals(listOf(TradingPlatform.BINANCE, TradingPlatform.MT5), entries)
        assertFalse(TradingPlatform.BINANCE.isMt5)
        assertTrue(TradingPlatform.MT5.isMt5)
        assertFalse(TradingPlatform.BINANCE.needsPassphrase)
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
    fun appContainer_registersOnlyBinanceAndMt5Strategies() {
        val tempDir = Files.createTempDirectory("mybot_container_2ex_test").toFile()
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
            assertEquals("AppContainer must register exactly 2 exchange strategies", 2, registeredPlatforms.size)
            assertEquals(listOf(TradingPlatform.BINANCE, TradingPlatform.MT5), registeredPlatforms)

            val binance = registry.get(TradingPlatform.BINANCE)
            val mt5 = registry.get(TradingPlatform.MT5)
            assertTrue("BINANCE strategy must be BinanceExchangeStrategy", binance is BinanceExchangeStrategy)
            assertTrue("MT5 strategy must be Mt5ExchangeStrategy", mt5 is Mt5ExchangeStrategy)
            assertEquals(TradingPlatform.BINANCE, binance.platform)
            assertEquals(TradingPlatform.MT5, mt5.platform)

            // Verify backing strategyMap contains strictly 2 entries (no hidden strategies)
            val defaultReg = registry as DefaultExchangeStrategyRegistry
            val mapField = DefaultExchangeStrategyRegistry::class.java.getDeclaredField("strategyMap")
            mapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val internalMap = mapField.get(defaultReg) as Map<TradingPlatform, Any>
            assertEquals(2, internalMap.size)
            assertEquals(setOf(TradingPlatform.BINANCE, TradingPlatform.MT5), internalMap.keys)
        } finally {
            container.shutdown()
            offlineClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun credentialVault_encryptsSavesLoadsMetaApiFields_andHandlesLegacyJsonWithoutCrashing() {
        val logger = DefaultAppLogger(isDebugBuild = true)
        val vault = CredentialVault.inMemory(logger)

        val rawToken = "metaapi_live_secret_token_998877"
        val rawAccountId = "e2f4a6b8-1122-3344-5566-778899aabbcc"
        val creds = PlatformCredentials(
            mt5ApiToken = "  \"$rawToken\u200B\"  ",
            mt5AccountId = "  $rawAccountId  ",
            mt5Region = "  NEW-YORK  "
        )

        vault.saveCredentials(TradingPlatform.MT5, AccountEnv.MAINNET, creds)

        // Verify stored ciphertext is genuinely encrypted (no plaintext token or accountId)
        val memField = CredentialVault::class.java.getDeclaredField("memoryStore")
        memField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val memStore = memField.get(vault) as ConcurrentHashMap<String, String>
        val encryptedBlob = memStore["cred_MT5_MAINNET"]
        assertTrue("Encrypted blob must exist in vault", !encryptedBlob.isNullOrBlank())
        assertFalse("Ciphertext must NEVER contain plaintext mt5ApiToken", encryptedBlob!!.contains(rawToken))
        assertFalse("Ciphertext must NEVER contain plaintext mt5AccountId", encryptedBlob.contains(rawAccountId))

        // Verify clean round-trip load + sanitization + lowercased region
        val loaded = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
        assertEquals(rawToken, loaded.mt5ApiToken)
        assertEquals(rawAccountId, loaded.mt5AccountId)
        assertEquals("new-york", loaded.mt5Region)
        assertTrue(vault.isConfigured(TradingPlatform.MT5, AccountEnv.MAINNET))

        // Verify partial MetaApi credentials are NOT considered configured
        assertFalse(vault.isConfigured(TradingPlatform.MT5, PlatformCredentials(mt5ApiToken = rawToken)))
        assertFalse(vault.isConfigured(TradingPlatform.MT5, PlatformCredentials(mt5AccountId = rawAccountId)))

        // Verify blank region defaults safely to "london"
        vault.saveCredentials(
            TradingPlatform.MT5,
            AccountEnv.TESTNET,
            PlatformCredentials(mt5ApiToken = "tok_demo_1234", mt5AccountId = "acc_demo_5678", mt5Region = "   ")
        )
        assertEquals("london", vault.loadCredentials(TradingPlatform.MT5, AccountEnv.TESTNET).mt5Region)

        // Verify auth snapshot masks accountId and never leaks raw token
        val snapshot = vault.getAuthSnapshot(TradingPlatform.MT5, AccountEnv.MAINNET)
        val mt5MainInfo = snapshot.envMap[TradingPlatform.MT5 to AccountEnv.MAINNET]!!
        assertTrue(mt5MainInfo.configured)
        assertEquals("MetaApi Cloud Direct (Keystore AES-256)", mt5MainInfo.sourceLabel)
        assertTrue(mt5MainInfo.maskedKey.endsWith("@new-york"))
        assertFalse(mt5MainInfo.maskedKey.contains(rawToken))
        assertFalse(mt5MainInfo.maskedKey.contains(rawAccountId))

        // Verify legacy encrypted JSON missing mt5ApiToken, mt5AccountId, mt5Region loads without crashing
        val legacyJson = JSONObject().apply {
            put("apiKey", "")
            put("apiSecret", "")
            put("passphrase", "")
            put("mt5Login", "77889900")
            put("mt5Password", "legacyMt5Pass")
            put("mt5Server", "Exness-MT5Trial7")
            put("mt5BridgeUrl", "")
        }.toString()

        val encryptMethod = CredentialVault::class.java.getDeclaredMethod("encrypt", ByteArray::class.java)
        encryptMethod.isAccessible = true
        val legacyEncrypted = encryptMethod.invoke(vault, legacyJson.toByteArray(Charsets.UTF_8)) as String
        memStore["cred_MT5_TESTNET"] = legacyEncrypted

        val loadedLegacy = vault.loadCredentials(TradingPlatform.MT5, AccountEnv.TESTNET)
        assertEquals("77889900", loadedLegacy.mt5Login)
        assertEquals("legacyMt5Pass", loadedLegacy.mt5Password)
        assertEquals("Exness-MT5Trial7", loadedLegacy.mt5Server)
        assertEquals("", loadedLegacy.mt5ApiToken)
        assertEquals("", loadedLegacy.mt5AccountId)
        assertEquals("london", loadedLegacy.mt5Region)
        assertEquals("m", loadedLegacy.exnessSymbolSuffix)
    }

    @Test
    fun accountScopeKey_mt5_producesDistinctDeterministicHashes_andNeverLeaksRawToken() {
        val emptyScope = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials()
        )
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, emptyScope)

        val tokenA = "SUPER_SECRET_METAAPI_TOKEN_ALPHA_123456"
        val tokenB = "SUPER_SECRET_METAAPI_TOKEN_BETA_987654"
        val accA = "meta-account-uuid-aaaa-1111"
        val accB = "meta-account-uuid-bbbb-2222"

        val scopeA1 = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = accA, mt5ApiToken = tokenA)
        )
        val scopeA1Repeat = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = "  ${accA.uppercase()}  ", mt5ApiToken = "  $tokenA  ")
        )
        val scopeDiffAcc = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = accB, mt5ApiToken = tokenA)
        )
        val scopeDiffToken = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = accA, mt5ApiToken = tokenB)
        )
        val scopeTestnet = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.TESTNET,
            PlatformCredentials(mt5AccountId = accA, mt5ApiToken = tokenA)
        )

        // Deterministic
        assertEquals("Identical credentials must hash deterministically", scopeA1, scopeA1Repeat)

        // Distinct across accountId, token, and env
        assertNotEquals("Different mt5AccountId must yield distinct scope hash", scopeA1, scopeDiffAcc)
        assertNotEquals("Different mt5ApiToken must yield distinct scope hash", scopeA1, scopeDiffToken)
        assertNotEquals("Different AccountEnv must yield distinct scope hash", scopeA1, scopeTestnet)
        assertNotEquals(scopeDiffAcc, scopeDiffToken)

        // Format strictly acc_<12 lowercase hex> and NEVER leaks raw token or accountId text
        val hashRegex = Regex("^acc_[0-9a-f]{12}$")
        val allScopes = listOf(scopeA1, scopeDiffAcc, scopeDiffToken, scopeTestnet)
        for (scope in allScopes) {
            assertTrue("Scope ID must match ^acc_[0-9a-f]{12}$ but was: $scope", hashRegex.matches(scope))
            assertFalse(scope.contains(tokenA, ignoreCase = true))
            assertFalse(scope.contains(tokenB, ignoreCase = true))
            assertFalse(scope.contains("METAAPI", ignoreCase = true))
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
