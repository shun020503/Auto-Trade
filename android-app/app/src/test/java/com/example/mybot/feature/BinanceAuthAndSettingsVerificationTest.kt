package com.example.mybot.feature

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.CredentialSanitizer
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic offline verification suite for Binance Testnet/Demo authentication (-2015),
 * multi-host routing (`testnet.binance.vision`, `demo-api.binance.com`,
 * `testnet.binancefuture.com`, `demo-fapi.binance.com`), automatic `-1021` serverTime sync,
 * error-masking prevention, clipboard sanitization, and safe Keystore vault updates.
 */
class BinanceAuthAndSettingsVerificationTest {

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun buildClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun buildBinance(client: OkHttpClient): BinanceExchangeStrategy =
        BinanceExchangeStrategy(
            client = client,
            dispatchers = UnconfinedDispatchers(),
            logger = DefaultAppLogger(isDebugBuild = true),
            analysisEngine = DefaultAnalysisEngine()
        )

    @Test
    fun demoSpotTestnetKey_fallsThroughToDemoApiBinanceCom_andSucceedsForVerifyWalletAndOrder() = runBlocking {
        val hitUrls = mutableListOf<String>()
        val client = buildClient { req ->
            val url = req.url.toString()
            hitUrls.add(url)
            when {
                url.contains("testnet.binancefuture.com") || url.contains("demo-fapi.binance.com") ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
                url.contains("testnet.binance.vision/api/v3/account") ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
                url.contains("demo-api.binance.com/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"10149.25","locked":"0.00"}]}""")
                url.contains("/api/v3/exchangeInfo") ->
                    jsonResponse(
                        req,
                        200,
                        """{"symbols":[{"symbol":"BTCUSDT","filters":[{"filterType":"LOT_SIZE","minQty":"0.0001","stepSize":"0.0001"},{"filterType":"NOTIONAL","minNotional":"5.0"}]}]}"""
                    )
                url.contains("demo-api.binance.com/api/v3/order") ->
                    jsonResponse(req, 200, """{"orderId":998877}""")
                else ->
                    jsonResponse(req, 404, """{"code":-1100,"msg":"Unexpected path $url"}""")
            }
        }
        try {
            val strategy = buildBinance(client)
            val creds = PlatformCredentials(apiKey = "DEMO_SPOT_KEY_123456", apiSecret = "DEMO_SPOT_SECRET_123456")

            val verify = strategy.verifyCredentials(AccountEnv.TESTNET, creds)
            assertTrue("demo-api.binance.com Spot key MUST verify successfully: $verify", verify.isSuccess)
            val (msg, bal) = verify.getOrNull()!!
            assertTrue("Message should identify Binance Demo Spot: $msg", msg.contains("Binance Demo Spot"))
            assertEquals(10149.25, bal!!, 1e-4)

            val wallet = strategy.fetchWalletAssets(AccountEnv.TESTNET, creds, fallbackBalance = 0.0)
            assertTrue("fetchWalletAssets must succeed on cached demo-api host", wallet.isSuccess)
            assertEquals(10149.25, wallet.getOrNull()!!.first, 1e-4)

            val order = strategy.executeOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                amount = 0.01567,
                marketMode = MarketMode.SPOT,
                leverage = 1,
                livePrice = 90_000.0,
                isClose = false
            )
            assertTrue("Spot order must route to demo-api.binance.com cleanly: $order", order.isSuccess)
            assertTrue(order.getOrNull()!!.contains("#998877"))
            assertTrue(hitUrls.any { it.contains("demo-api.binance.com/api/v3/order") && it.contains("quantity=0.0156") })
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun timestampDrift1021_autoSyncsServerTimeAndRetriesToSuccess() = runBlocking {
        val spotAttempts = AtomicInteger(0)
        val syncedServerTimeMs = System.currentTimeMillis() - 45_000L // simulate 45s emulator drift ahead
        val observedTimestamps = mutableListOf<Long>()

        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("testnet.binancefuture.com") || url.contains("demo-fapi.binance.com") ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
                url.contains("testnet.binance.vision/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":$syncedServerTimeMs}""")
                url.contains("testnet.binance.vision/api/v3/account") -> {
                    req.url.queryParameter("timestamp")?.toLongOrNull()?.let { observedTimestamps.add(it) }
                    if (spotAttempts.incrementAndGet() == 1) {
                        jsonResponse(req, 400, """{"code":-1021,"msg":"Timestamp for this request was 1000ms ahead of the server's time."}""")
                    } else {
                        jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"5432.10","locked":"0.00"}]}""")
                    }
                }
                else -> jsonResponse(req, 404, """{"code":-1100,"msg":"Unexpected $url"}""")
            }
        }
        try {
            val strategy = buildBinance(client)
            val res = strategy.verifyCredentials(
                AccountEnv.TESTNET,
                PlatformCredentials(apiKey = "VALID_SPOT_KEY_99", apiSecret = "VALID_SPOT_SECRET_99")
            )
            assertTrue("Auto -1021 serverTime sync retry MUST succeed instead of failing as -2015: $res", res.isSuccess)
            assertEquals(2, spotAttempts.get())
            assertEquals(2, observedTimestamps.size)
            assertTrue(
                "Retried timestamp must be shifted backward by ~45s server offset",
                observedTimestamps[0] - observedTimestamps[1] >= 40_000L
            )
            assertEquals(5432.10, res.getOrNull()!!.second!!, 1e-4)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun futures2015NeverMasksSpecificSpotError1022() = runBlocking {
        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("testnet.binancefuture.com") || url.contains("demo-fapi.binance.com") ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
                url.contains("testnet.binance.vision/api/v3/account") ->
                    jsonResponse(req, 400, """{"code":-1022,"msg":"Signature for this request is not valid."}""")
                else ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
            }
        }
        try {
            val strategy = buildBinance(client)
            val res = strategy.verifyCredentials(
                AccountEnv.TESTNET,
                PlatformCredentials(apiKey = "REAL_SPOT_KEY", apiSecret = "TYPO_SECRET")
            )
            assertTrue(res.isFailure)
            val err = res.errorOrNull()!!
            assertTrue(
                "Must surface real Spot -1022 error rather than masking it as Futures -2015: ${err.userMessage}",
                err.userMessage.contains("-1022") && !err.userMessage.contains("-2015")
            )
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun credentialSanitizer_stripsInvisibleCharsAndRejectsPemOrDuplicateKeys() = runBlocking {
        val dirtyKey = "  \"abcDEF123\r\n\u200B\uFEFF\u00A0456xyz\"  "
        val dirtySecret = " 'secRET987\n\t\u200C654uvw' "
        assertEquals("abcDEF123456xyz", CredentialSanitizer.sanitizeToken(dirtyKey))
        assertEquals("secRET987654uvw", CredentialSanitizer.sanitizeToken(dirtySecret))

        var capturedHeaderKey: String? = null
        val client = buildClient { req ->
            val url = req.url.toString()
            when {
                url.contains("testnet.binancefuture.com") || url.contains("demo-fapi.binance.com") ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
                url.contains("testnet.binance.vision/api/v3/account") -> {
                    capturedHeaderKey = req.header("X-MBX-APIKEY")
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"1000.00","locked":"0"}]}""")
                }
                else -> jsonResponse(req, 404, """{}""")
            }
        }
        try {
            val strategy = buildBinance(client)

            // 1. Dirty clipboard paste succeeds cleanly after sanitization
            val ok = strategy.verifyCredentials(
                AccountEnv.TESTNET,
                PlatformCredentials(apiKey = dirtyKey, apiSecret = dirtySecret)
            )
            assertTrue("Sanitized dirty clipboard key must succeed: $ok", ok.isSuccess)
            assertEquals("abcDEF123456xyz", capturedHeaderKey)

            // 2. PEM RSA/Ed25519 key produces clear HMAC-SHA256 guidance (no network hit needed)
            val pemRes = strategy.verifyCredentials(
                AccountEnv.TESTNET,
                PlatformCredentials(
                    apiKey = "ED25519_PUB_KEY",
                    apiSecret = "-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIE...\n-----END PRIVATE KEY-----"
                )
            )
            assertTrue(pemRes.isFailure)
            assertTrue(pemRes.errorOrNull() is AppError.ValidationError)
            assertTrue(pemRes.errorOrNull()!!.userMessage.contains("HMAC-SHA256"))

            // 3. Duplicate apiKey == apiSecret caught immediately
            val dupRes = strategy.verifyCredentials(
                AccountEnv.TESTNET,
                PlatformCredentials(apiKey = "SAME_VALUE_123", apiSecret = "SAME_VALUE_123")
            )
            assertTrue(dupRes.isFailure)
            assertTrue(dupRes.errorOrNull() is AppError.ValidationError)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun settingsRepository_preservesValidVaultOnFailedSave_andVerifiesStoredKeyWhenBlank() = runBlocking {
        val validKey = "GOOD_SAVED_KEY_001"
        val validSecret = "GOOD_SAVED_SECRET_001"
        val client = buildClient { req ->
            val url = req.url.toString()
            val headerKey = req.header("X-MBX-APIKEY")
            when {
                url.contains("testnet.binance.vision/api/v3/account") && headerKey == validKey ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"8888.00","locked":"0"}]}""")
                else ->
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""")
            }
        }
        try {
            val logger = DefaultAppLogger(isDebugBuild = true)
            val dispatchers = UnconfinedDispatchers()
            val analysis = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysis)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysis)
            val registry = DefaultExchangeStrategyRegistry(
                listOf(
                    binance,
                    mt5,
                    MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, binance, client, dispatchers, logger, analysis),
                    MultiCryptoExchangeStrategy(TradingPlatform.OKX, binance, client, dispatchers, logger, analysis),
                    MultiCryptoExchangeStrategy(TradingPlatform.BITGET, binance, client, dispatchers, logger, analysis)
                )
            )
            val vault = CredentialVault.inMemory(logger)
            val repo = DefaultSettingsRepository(vault, registry, dispatchers, logger)

            // 1. Save valid key -> succeeds & stores in vault
            val firstSave = repo.saveAndActivateCredentials(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.TESTNET,
                creds = PlatformCredentials(apiKey = validKey, apiSecret = validSecret),
                activate = false
            )
            assertTrue(firstSave.isSuccess)
            assertEquals(validKey, repo.loadCredentials(TradingPlatform.BINANCE, AccountEnv.TESTNET).apiKey)

            // 2. Attempting to save a bad key fails AND MUST NOT overwrite the good key in vault
            val badSave = repo.saveAndActivateCredentials(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.TESTNET,
                creds = PlatformCredentials(apiKey = "BROKEN_KEY", apiSecret = "BROKEN_SECRET"),
                activate = false
            )
            assertTrue(badSave.isFailure)
            assertEquals(
                "Failed verification MUST NOT overwrite previously valid Keystore credentials",
                validKey,
                repo.loadCredentials(TradingPlatform.BINANCE, AccountEnv.TESTNET).apiKey
            )

            // 3. Verifying with blank inputs automatically tests the stored Keystore key
            val blankVerify = repo.verifyCredentials(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.TESTNET,
                creds = PlatformCredentials()
            )
            assertTrue("Blank verify should fall back to saved Vault credentials: $blankVerify", blankVerify.isSuccess)
            assertEquals(8888.0, blankVerify.getOrNull()!!.second!!, 1e-4)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
