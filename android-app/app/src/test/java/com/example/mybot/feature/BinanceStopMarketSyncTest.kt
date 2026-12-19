package com.example.mybot.feature

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic, 100% offline JUnit 4 verification suite for Binance Futures server-side
 * `STOP_MARKET` (`closePosition=true`) protective stop-loss quantization, placement/replacement,
 * `-4130` & `-2011` recovery, `-2015` Testnet/Mainnet safety boundaries, `BotStateStore`
 * persistence, `DefaultPortfolioRepository` lifecycle integration, and non-Binance strategy
 * no-op compatibility.
 */
class BinanceStopMarketSyncTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private class IoDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.IO
        override val default: CoroutineDispatcher = Dispatchers.Default
    }

    private data class SymbolFilterSpec(
        val rawSymbol: String,
        val tickSize: String,
        val stepSize: String = "0.001",
        val minNotional: String = "5"
    )

    private data class CapturedCall(
        val method: String,
        val host: String,
        val path: String,
        val params: Map<String, String>,
        val apiKeyHeader: String
    )

    private data class PortfolioTestStack(
        val tempDir: File,
        val client: OkHttpClient,
        val scope: CoroutineScope,
        val logger: DefaultAppLogger,
        val navBus: DefaultAppNavigationBus,
        val vault: CredentialVault,
        val store: BotStateStore,
        val analysisEngine: DefaultAnalysisEngine,
        val binanceStrategy: BinanceExchangeStrategy,
        val mt5Strategy: Mt5ExchangeStrategy,
        val bybitStrategy: MultiCryptoExchangeStrategy,
        val settingsRepo: DefaultSettingsRepository,
        val marketRepo: DefaultMarketRepository,
        val positionManager: PositionManager,
        val portfolioRepo: DefaultPortfolioRepository
    ) {
        fun close() {
            marketRepo.stopRealtimeLoops()
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun captureCall(request: Request): CapturedCall {
        val url = request.url
        val paramMap = LinkedHashMap<String, String>()
        for (name in url.queryParameterNames) {
            paramMap[name] = url.queryParameter(name).orEmpty()
        }
        return CapturedCall(
            method = request.method,
            host = url.host,
            path = url.encodedPath,
            params = paramMap,
            apiKeyHeader = request.header("X-MBX-APIKEY").orEmpty()
        )
    }

    private fun buildExchangeInfoJson(vararg specs: SymbolFilterSpec): String {
        val symbolsJson = specs.joinToString(",") { s ->
            """
            {
              "symbol": "${s.rawSymbol}",
              "filters": [
                {"filterType": "PRICE_FILTER", "minPrice": "${s.tickSize}", "maxPrice": "10000000", "tickSize": "${s.tickSize}"},
                {"filterType": "LOT_SIZE", "minQty": "${s.stepSize}", "stepSize": "${s.stepSize}"},
                {"filterType": "MARKET_LOT_SIZE", "minQty": "${s.stepSize}", "stepSize": "${s.stepSize}"},
                {"filterType": "MIN_NOTIONAL", "notional": "${s.minNotional}"}
              ]
            }
            """.trimIndent()
        }
        return """{"symbols":[$symbolsJson]}"""
    }

    private fun buildOfflineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()

    private fun buildBinanceStrategy(interceptor: Interceptor): Pair<OkHttpClient, BinanceExchangeStrategy> {
        val client = buildOfflineClient(interceptor)
        val dispatchers = UnconfinedDispatchers()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val analysisEngine = DefaultAnalysisEngine()
        return client to BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
    }

    private fun buildPortfolioStack(
        interceptor: Interceptor,
        dispatchers: DispatcherProvider = UnconfinedDispatchers()
    ): PortfolioTestStack {
        val tempDir = Files.createTempDirectory("mybot_stop_market_sync_test").toFile()
        val client = buildOfflineClient(interceptor)
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()

        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
        val bybit = MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, binance, client, dispatchers, logger, analysisEngine)
        val okx = MultiCryptoExchangeStrategy(TradingPlatform.OKX, binance, client, dispatchers, logger, analysisEngine)
        val bitget = MultiCryptoExchangeStrategy(TradingPlatform.BITGET, binance, client, dispatchers, logger, analysisEngine)
        val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5, bybit, okx, bitget))

        val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)
        val marketRepo = DefaultMarketRepository(
            scope = scope,
            strategyRegistry = registry,
            analysisEngine = analysisEngine,
            stateStore = store,
            settingsRepository = settingsRepo,
            navigationBus = navBus,
            httpClient = client,
            dispatchers = dispatchers,
            logger = logger
        )
        val positionManager = PositionManager(initialBalance = 10_000.0)
        val portfolioRepo = DefaultPortfolioRepository(
            scope = scope,
            positionEngine = positionManager,
            strategyRegistry = registry,
            marketRepository = marketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )

        settingsRepo.activeSessionProvider = { marketRepo.session.value.let { it.platform to it.env } }
        settingsRepo.demoBalanceProvider = { portfolioRepo.currentWalletBalance() }
        marketRepo.onSessionSwitched = { platform, env ->
            portfolioRepo.loadSession(platform, env)
            settingsRepo.refreshAuthSnapshot()
        }

        return PortfolioTestStack(
            tempDir = tempDir,
            client = client,
            scope = scope,
            logger = logger,
            navBus = navBus,
            vault = vault,
            store = store,
            analysisEngine = analysisEngine,
            binanceStrategy = binance,
            mt5Strategy = mt5,
            bybitStrategy = bybit,
            settingsRepo = settingsRepo,
            marketRepo = marketRepo,
            positionManager = positionManager,
            portfolioRepo = portfolioRepo
        )
    }

    private fun buildEnrichedCandles(
        count: Int = 15,
        basePrice: Double = 90_500.0,
        atr: Double = 400.0,
        supertrendDir: Int = 1,
        supertrendLine: Double = 89_200.0
    ): List<Candle> {
        val baseTs = 1_750_000_000_000L
        return (0 until count).map { i ->
            Candle(
                timestampMs = baseTs + i * 14_400_000L,
                open = basePrice,
                high = basePrice + 100.0,
                low = basePrice - 100.0,
                close = basePrice + 50.0,
                volume = 1_500.0,
                ema21 = basePrice - 200.0,
                ema50 = basePrice - 500.0,
                ema200 = basePrice - 1_200.0,
                atr = atr,
                supertrendLine = supertrendLine,
                supertrendDir = supertrendDir,
                rvol = 1.2
            )
        }
    }

    @Test
    fun quantizeStopPrice_exactTickSizeFloorLongAndCeilingShort_zeroScientificNotation() {
        // BTCUSDT (tickSize = 0.10): LONG floors down, SHORT ceilings up
        val (btcLongVal, btcLongStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 90123.49,
            tickSize = BigDecimal("0.10"),
            isLong = true
        )
        assertEquals(90123.4, btcLongVal, 1e-12)
        assertEquals("90123.4", btcLongStr)

        val (btcShortVal, btcShortStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 90123.41,
            tickSize = BigDecimal("0.10"),
            isLong = false
        )
        assertEquals(90123.5, btcShortVal, 1e-12)
        assertEquals("90123.5", btcShortStr)

        // Exact tick boundary remains invariant for both directions
        val (btcExactLongVal, btcExactLongStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 90123.5,
            tickSize = BigDecimal("0.10"),
            isLong = true
        )
        assertEquals(90123.5, btcExactLongVal, 1e-12)
        assertEquals("90123.5", btcExactLongStr)

        val (btcExactShortVal, btcExactShortStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 90123.5,
            tickSize = BigDecimal("0.10"),
            isLong = false
        )
        assertEquals(90123.5, btcExactShortVal, 1e-12)
        assertEquals("90123.5", btcExactShortStr)

        // DOGEUSDT (tickSize = 0.0001)
        val (dogeLongVal, dogeLongStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 0.15439,
            tickSize = BigDecimal("0.0001"),
            isLong = true
        )
        assertEquals(0.1543, dogeLongVal, 1e-12)
        assertEquals("0.1543", dogeLongStr)

        val (dogeShortVal, dogeShortStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 0.15431,
            tickSize = BigDecimal("0.0001"),
            isLong = false
        )
        assertEquals(0.1544, dogeShortVal, 1e-12)
        assertEquals("0.1544", dogeShortStr)

        // PEPEUSDT (tickSize = 0.0000001): MUST use plain decimal string, zero scientific notation
        val (pepeLongVal, pepeLongStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 0.000008569,
            tickSize = BigDecimal("0.0000001"),
            isLong = true
        )
        assertEquals(0.0000085, pepeLongVal, 1e-14)
        assertEquals("0.0000085", pepeLongStr)
        assertFalse("PEPE stopPrice MUST NOT contain scientific notation: $pepeLongStr", pepeLongStr.contains("E", ignoreCase = true))

        val (pepeShortVal, pepeShortStr) = BinanceExchangeStrategy.quantizeStopPrice(
            rawStop = 0.000008511,
            tickSize = BigDecimal("0.0000001"),
            isLong = false
        )
        assertEquals(0.0000086, pepeShortVal, 1e-14)
        assertEquals("0.0000086", pepeShortStr)
        assertFalse("PEPE SHORT stopPrice MUST NOT contain scientific notation: $pepeShortStr", pepeShortStr.contains("E", ignoreCase = true))

        // Invalid / degenerate / sub-tick inputs safely return (0.0, "0")
        assertEquals(0.0 to "0", BinanceExchangeStrategy.quantizeStopPrice(0.05, BigDecimal("0.10"), isLong = true))
        assertEquals(0.0 to "0", BinanceExchangeStrategy.quantizeStopPrice(0.0, BigDecimal("0.10"), isLong = true))
        assertEquals(0.0 to "0", BinanceExchangeStrategy.quantizeStopPrice(-10.0, BigDecimal("0.10"), isLong = false))
        assertEquals(0.0 to "0", BinanceExchangeStrategy.quantizeStopPrice(Double.NaN, BigDecimal("0.10"), isLong = true))
        assertEquals(0.0 to "0", BinanceExchangeStrategy.quantizeStopPrice(Double.POSITIVE_INFINITY, BigDecimal("0.10"), isLong = true))
    }

    @Test
    fun syncProtectiveStopOrder_placesStopMarketClosePosition_andCancelsPreviousOrder() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val capturedOrderCalls = CopyOnWriteArrayList<CapturedCall>()
        val postOrderIds = listOf(555001, 555002, 555003, 555004)
        val postIdx = AtomicInteger(0)
        val deleteIdx = AtomicInteger(0)

        val (client, strategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        capturedOrderCalls.add(captureCall(req))
                        val orderId = postOrderIds[postIdx.getAndIncrement()]
                        jsonResponse(req, 200, """{"orderId":$orderId,"status":"NEW"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        capturedOrderCalls.add(captureCall(req))
                        val attempt = deleteIdx.getAndIncrement()
                        if (attempt == 0) {
                            jsonResponse(req, 200, """{"orderId":555001,"status":"CANCELED"}""")
                        } else {
                            // Simulate already-filled / unknown order (-2011) on subsequent DELETE calls
                            jsonResponse(req, 400, """{"code":-2011,"msg":"Unknown order sent."}""")
                        }
                    }
                    else -> throw IOException("Unexpected network path: ${req.method} $path")
                }
            }
        )
        try {
            val creds = PlatformCredentials(
                apiKey = "TESTNET_FUTURES_KEY_001",
                apiSecret = "TESTNET_FUTURES_SECRET_001"
            )

            // 1. Initial placement (existingStopOrderId = "")
            val firstRes = strategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89543.49,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = ""
            )
            assertEquals(AppResult.Success("555001"), firstRes)
            assertEquals("Initial sync must emit exactly 1 POST /fapi/v1/order (no DELETE)", 1, capturedOrderCalls.size)

            val firstPost = capturedOrderCalls[0]
            assertEquals("POST", firstPost.method)
            assertEquals("BTCUSDT", firstPost.params["symbol"])
            assertEquals("SELL", firstPost.params["side"])
            assertEquals("STOP_MARKET", firstPost.params["type"])
            assertEquals("true", firstPost.params["closePosition"])
            assertEquals("MARK_PRICE", firstPost.params["workingType"])
            assertEquals("true", firstPost.params["priceProtect"])
            assertEquals("89543.4", firstPost.params["stopPrice"])
            assertTrue("Signed request must include HMAC signature", !firstPost.params["signature"].isNullOrBlank())
            assertEquals(creds.apiKey, firstPost.apiKeyHeader)

            // 2. Replace existing stop order #555001 with higher SL -> DELETE #555001 then POST #555002
            val secondRes = strategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 90123.49,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = "555001"
            )
            assertEquals(AppResult.Success("555002"), secondRes)
            assertEquals("Replace must emit DELETE then POST", 3, capturedOrderCalls.size)

            val replaceDelete = capturedOrderCalls[1]
            assertEquals("DELETE", replaceDelete.method)
            assertEquals("BTCUSDT", replaceDelete.params["symbol"])
            assertEquals("555001", replaceDelete.params["orderId"])

            val secondPost = capturedOrderCalls[2]
            assertEquals("POST", secondPost.method)
            assertEquals("BTCUSDT", secondPost.params["symbol"])
            assertEquals("SELL", secondPost.params["side"])
            assertEquals("STOP_MARKET", secondPost.params["type"])
            assertEquals("90123.4", secondPost.params["stopPrice"])
            assertEquals("true", secondPost.params["closePosition"])

            // 3. Replace when prior order #555002 returns -2011 (Unknown order sent) -> safely tolerated & places #555003
            val thirdRes = strategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 90500.78,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = "555002"
            )
            assertEquals(AppResult.Success("555003"), thirdRes)
            assertEquals(5, capturedOrderCalls.size)
            assertEquals("DELETE", capturedOrderCalls[3].method)
            assertEquals("555002", capturedOrderCalls[3].params["orderId"])
            assertEquals("POST", capturedOrderCalls[4].method)
            assertEquals("90500.7", capturedOrderCalls[4].params["stopPrice"])

            // 4. Direct cancelProtectiveStopOrder with -2011 is also safely tolerated as Success(Unit)
            val cancelUnknownRes = strategy.cancelProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                marketMode = MarketMode.FUTURES,
                stopOrderId = "555003"
            )
            assertEquals(AppResult.Success(Unit), cancelUnknownRes)
            assertEquals(6, capturedOrderCalls.size)
            assertEquals("DELETE", capturedOrderCalls[5].method)
            assertEquals("555003", capturedOrderCalls[5].params["orderId"])

            // 5. SHORT symmetry check: side=BUY and CEILING quantization (91234.41 -> "91234.5")
            val shortRes = strategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.SHORT,
                stopPrice = 91234.41,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = ""
            )
            assertEquals(AppResult.Success("555004"), shortRes)
            val shortPost = capturedOrderCalls.last()
            assertEquals("POST", shortPost.method)
            assertEquals("BUY", shortPost.params["side"])
            assertEquals("STOP_MARKET", shortPost.params["type"])
            assertEquals("91234.5", shortPost.params["stopPrice"])
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun syncProtectiveStopOrder_error4130_queriesOpenOrdersCancelsExistingClosePositionStopAndRetries() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val error4130Body =
            """{"code":-4130,"msg":"An open stop or take profit order with closePosition in the GTE direction is existing."}"""
        val openOrdersBody = """
            [
              {"orderId":444999,"symbol":"BTCUSDT","side":"SELL","type":"STOP_MARKET","closePosition":true},
              {"orderId":444888,"symbol":"BTCUSDT","side":"SELL","type":"LIMIT","closePosition":false},
              {"orderId":444777,"symbol":"BTCUSDT","side":"BUY","type":"STOP_MARKET","closePosition":true},
              {"orderId":444666,"symbol":"BTCUSDT","side":"SELL","type":"TAKE_PROFIT_MARKET","closePosition":true},
              {"orderId":444555,"symbol":"BTCUSDT","side":"SELL","type":"STOP_MARKET","closePosition":false}
            ]
        """.trimIndent()

        val signedSequence = CopyOnWriteArrayList<CapturedCall>()
        val deletedOrderIds = CopyOnWriteArrayList<String>()
        val postAttempts = AtomicInteger(0)

        val (client, strategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        signedSequence.add(captureCall(req))
                        if (postAttempts.getAndIncrement() == 0) {
                            jsonResponse(req, 400, error4130Body)
                        } else {
                            jsonResponse(req, 200, """{"orderId":555777,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/openOrders") && req.method == "GET" -> {
                        signedSequence.add(captureCall(req))
                        jsonResponse(req, 200, openOrdersBody)
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        signedSequence.add(call)
                        deletedOrderIds.add(call.params["orderId"].orEmpty())
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> throw IOException("Unexpected network path: ${req.method} $path")
                }
            }
        )
        try {
            val creds = PlatformCredentials(
                apiKey = "TESTNET_4130_KEY",
                apiSecret = "TESTNET_4130_SECRET"
            )
            val res = strategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89500.09,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = ""
            )

            assertEquals("Recovery after -4130 must return retried orderId 555777", AppResult.Success("555777"), res)
            assertEquals("Expected exact 2 POST attempts", 2, postAttempts.get())
            assertEquals(
                "ONLY matching closePosition SELL STOP_MARKET #444999 must be canceled (NEVER LIMIT #444888 or opposite/TP/non-closePosition orders)",
                listOf("444999"),
                deletedOrderIds
            )
            assertFalse("Unrelated LIMIT #444888 must NEVER be canceled", deletedOrderIds.contains("444888"))

            assertEquals(4, signedSequence.size)
            assertEquals("POST", signedSequence[0].method)
            assertEquals("/fapi/v1/order", signedSequence[0].path)

            assertEquals("GET", signedSequence[1].method)
            assertEquals("/fapi/v1/openOrders", signedSequence[1].path)
            assertEquals("BTCUSDT", signedSequence[1].params["symbol"])

            assertEquals("DELETE", signedSequence[2].method)
            assertEquals("/fapi/v1/order", signedSequence[2].path)
            assertEquals("444999", signedSequence[2].params["orderId"])

            assertEquals("POST", signedSequence[3].method)
            assertEquals("/fapi/v1/order", signedSequence[3].path)
            assertEquals("89500", signedSequence[3].params["stopPrice"])
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun syncProtectiveStopOrder_spotOnlyTestnetKey2015_fallsBackGracefully_whileMainnetFailsLoudly() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val permDenied2015Body = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""

        // 1. SPOT mode and blank API keys MUST return Success("") with ZERO signed HTTP calls
        val zeroNetCounter = AtomicInteger(0)
        val (zeroClient, zeroStrategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                zeroNetCounter.incrementAndGet()
                throw IOException("Zero network requests allowed for SPOT or blank keys: ${chain.request().url}")
            }
        )
        try {
            val validCreds = PlatformCredentials("KEY_SPOT_TEST", "SECRET_SPOT_TEST")
            val spotSyncRes = zeroStrategy.syncProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = validCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89000.0,
                marketMode = MarketMode.SPOT,
                existingStopOrderId = "12345"
            )
            assertEquals(AppResult.Success(""), spotSyncRes)
            assertEquals(
                AppResult.Success(Unit),
                zeroStrategy.cancelProtectiveStopOrder(
                    env = AccountEnv.MAINNET,
                    creds = validCreds,
                    symbol = "BTC/USDT",
                    marketMode = MarketMode.SPOT,
                    stopOrderId = "12345"
                )
            )

            val blankCreds = PlatformCredentials("   ", "")
            val blankTestnetRes = zeroStrategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = blankCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89000.0,
                marketMode = MarketMode.FUTURES
            )
            val blankMainnetRes = zeroStrategy.syncProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = blankCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89000.0,
                marketMode = MarketMode.FUTURES
            )
            assertEquals(AppResult.Success(""), blankTestnetRes)
            assertEquals(AppResult.Success(""), blankMainnetRes)
            assertEquals(
                AppResult.Success(Unit),
                zeroStrategy.cancelProtectiveStopOrder(
                    env = AccountEnv.TESTNET,
                    creds = blankCreds,
                    symbol = "BTC/USDT",
                    marketMode = MarketMode.FUTURES,
                    stopOrderId = "12345"
                )
            )
            assertEquals("SPOT mode and blank keys must emit 0 network calls", 0, zeroNetCounter.get())
        } finally {
            zeroClient.dispatcher.executorService.shutdownNow()
        }

        // 2. TESTNET with HTTP 401 -2015 -> graceful local fallback Success("") / cancel Success(Unit)
        val testnetSignedCalls = CopyOnWriteArrayList<CapturedCall>()
        val (testnetClient, testnetStrategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") -> {
                        testnetSignedCalls.add(captureCall(req))
                        jsonResponse(req, 401, permDenied2015Body)
                    }
                    else -> throw IOException("Unexpected TESTNET path: $path")
                }
            }
        )
        try {
            val spotOnlyCreds = PlatformCredentials("TESTNET_SPOT_ONLY_KEY", "TESTNET_SPOT_ONLY_SECRET")
            val testnetSyncRes = testnetStrategy.syncProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = spotOnlyCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 88500.0,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = ""
            )
            assertEquals(
                "TESTNET -2015 spot-only key must fall back gracefully with Success(\"\")",
                AppResult.Success(""),
                testnetSyncRes
            )
            assertTrue("TESTNET must have attempted signed POST /fapi/v1/order", testnetSignedCalls.any { it.method == "POST" })

            val testnetCancelRes = testnetStrategy.cancelProtectiveStopOrder(
                env = AccountEnv.TESTNET,
                creds = spotOnlyCreds,
                symbol = "BTC/USDT",
                marketMode = MarketMode.FUTURES,
                stopOrderId = "99001"
            )
            assertEquals("TESTNET -2015 cancel must fall back safely", AppResult.Success(Unit), testnetCancelRes)
        } finally {
            testnetClient.dispatcher.executorService.shutdownNow()
        }

        // 3. MAINNET with HTTP 401 -2015 -> MUST fail loudly with BotExecutionError (NEVER silent fallback!)
        val mainnetSignedCalls = CopyOnWriteArrayList<CapturedCall>()
        val (mainnetClient, mainnetStrategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") -> {
                        mainnetSignedCalls.add(captureCall(req))
                        jsonResponse(req, 401, permDenied2015Body)
                    }
                    else -> throw IOException("Unexpected MAINNET path: $path")
                }
            }
        )
        try {
            val mainnetCreds = PlatformCredentials("MAINNET_NO_FUTURES_KEY", "MAINNET_NO_FUTURES_SECRET")
            val mainnetSyncRes = mainnetStrategy.syncProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = mainnetCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 88500.0,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = ""
            )
            assertTrue("MAINNET -2015 MUST return Failure, got: $mainnetSyncRes", mainnetSyncRes.isFailure)
            val syncErr = mainnetSyncRes.errorOrNull()
            assertTrue("Expected AppError.BotExecutionError, got: $syncErr", syncErr is AppError.BotExecutionError)
            assertTrue(
                "Error technicalMessage should preserve -2015 detail: ${syncErr?.technicalMessage}",
                syncErr?.technicalMessage?.contains("-2015") == true
            )
            assertEquals(1, mainnetSignedCalls.count { it.method == "POST" })
            assertEquals("fapi.binance.com", mainnetSignedCalls.first().host)

            val mainnetCancelRes = mainnetStrategy.cancelProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = mainnetCreds,
                symbol = "BTC/USDT",
                marketMode = MarketMode.FUTURES,
                stopOrderId = "99001"
            )
            assertTrue("MAINNET -2015 cancel MUST also fail loudly", mainnetCancelRes.isFailure)
            assertTrue(mainnetCancelRes.errorOrNull() is AppError.BotExecutionError)
        } finally {
            mainnetClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun defaultPortfolioRepository_endToEnd_syncsStopMarketOnOpenTrailingAndCancelsOnClose_andPersistsOrderId() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val orderEvents = CopyOnWriteArrayList<CapturedCall>()
        val marketOrderSeq = AtomicInteger(10_000)
        val stopOrderSeq = AtomicInteger(7_000)
        val tpOrderSeq = AtomicInteger(17_000)

        val stack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v1/ticker/price") -> jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"92100.0"}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        val orderType = call.params["type"].orEmpty()
                        val orderId = when (orderType) {
                            "STOP_MARKET" -> stopOrderSeq.incrementAndGet()
                            "TAKE_PROFIT_MARKET" -> tpOrderSeq.incrementAndGet()
                            else -> marketOrderSeq.incrementAndGet()
                        }
                        jsonResponse(req, 200, """{"orderId":$orderId,"status":"NEW"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> throw IOException("Unexpected network path: ${req.method} $path")
                }
            }
        )
        try {
            val testnetCreds = PlatformCredentials(
                apiKey = "FUTURES_TESTNET_E2E_KEY",
                apiSecret = "FUTURES_TESTNET_E2E_SECRET"
            )
            val testnetAccountId = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                testnetCreds
            )
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                testnetCreds
            )
            assertEquals(TradingPlatform.BINANCE, stack.marketRepo.session.value.platform)
            assertEquals(AccountEnv.TESTNET, stack.marketRepo.session.value.env)
            assertEquals(MarketMode.FUTURES, stack.marketRepo.session.value.marketMode)

            // 1. Open BTC/USDT LONG -> MARKET entry + STOP_MARKET #7001 synced & persisted
            val openRes = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 96_000.0,
                priceOverride = 90_000.0,
                reason = "E2E STOP_MARKET open test",
                symbolOverride = "BTC/USDT",
                tp1Override = 92_000.0,
                tp3Override = 98_000.0
            )
            assertTrue("openPosition must succeed, got: $openRes", openRes.isSuccess)
            val posAfterOpen = stack.portfolioRepo.positions.value.single()
            assertEquals("7001", posAfterOpen.exchangeStopOrderId)
            assertEquals("17001", posAfterOpen.exchangeTakeProfitOrderId)
            assertEquals(88_000.0, posAfterOpen.stopLoss, 1e-6)

            val firstStopPost = orderEvents.firstOrNull { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertNotNull("Expected STOP_MARKET POST on openPosition", firstStopPost)
            assertEquals("BTCUSDT", firstStopPost!!.params["symbol"])
            assertEquals("SELL", firstStopPost.params["side"])
            assertEquals("88000", firstStopPost.params["stopPrice"])
            assertEquals("true", firstStopPost.params["closePosition"])
            assertEquals("MARK_PRICE", firstStopPost.params["workingType"])
            assertEquals("true", firstStopPost.params["priceProtect"])

            val firstTpPost = orderEvents.firstOrNull { it.method == "POST" && it.params["type"] == "TAKE_PROFIT_MARKET" }
            assertNotNull("Expected TAKE_PROFIT_MARKET POST on openPosition", firstTpPost)
            assertEquals("BTCUSDT", firstTpPost!!.params["symbol"])
            assertEquals("SELL", firstTpPost.params["side"])
            assertEquals("96000", firstTpPost.params["stopPrice"])
            assertEquals("true", firstTpPost.params["closePosition"])
            assertEquals("MARK_PRICE", firstTpPost.params["workingType"])
            assertEquals("true", firstTpPost.params["priceProtect"])

            // Verify exchangeStopOrderId == "7001" & exchangeTakeProfitOrderId == "17001" persisted to disk
            val reloadedAfterOpen = BotStateStore(stack.tempDir, stack.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId = testnetAccountId)
            assertEquals(1, reloadedAfterOpen.positions.size)
            assertEquals("7001", reloadedAfterOpen.positions.single().exchangeStopOrderId)
            assertEquals("17001", reloadedAfterOpen.positions.single().exchangeTakeProfitOrderId)

            // 2. Simulate reload from disk after anti-spike guard (> 3s) and run Stage 1 trailing stop
            stack.store.updateState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId = testnetAccountId) { prev ->
                prev.copy(
                    positions = prev.positions.map { p ->
                        p.copy(entryTimestampMs = p.entryTimestampMs - 15_000L)
                    }
                )
            }
            stack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            val posReloaded = stack.portfolioRepo.positions.value.single()
            assertEquals("Reloaded position must preserve exchangeStopOrderId=7001", "7001", posReloaded.exchangeStopOrderId)

            // livePrice=92_100 (+1.05R & >= TP1=92_000) -> Stage 1 Auto-BE + Fee = 90_000 + max(72, 32) = 90_072.0
            val stage1Candles = buildEnrichedCandles(count = 15, basePrice = 91_800.0, atr = 400.0)
            val movedEvents = stack.portfolioRepo.evaluateStructureTrailingStops(
                symbol = "BTC/USDT",
                enrichedCandles = stage1Candles,
                livePrice = 92_100.0,
                marketMode = MarketMode.FUTURES,
                timeframe = "4h"
            )
            assertEquals("Stage 1 trailing stop must trigger once", 1, movedEvents.size)
            assertEquals(90_072.0, movedEvents.single().newStopLoss, 1e-6)
            assertFalse("Stage 1 locks profit (not risk-reduction-only)", movedEvents.single().isRiskReductionOnly)

            val posAfterTrail = stack.portfolioRepo.positions.value.single()
            assertEquals("7002", posAfterTrail.exchangeStopOrderId)
            assertEquals(90_072.0, posAfterTrail.stopLoss, 1e-6)

            val reloadedAfterTrail = BotStateStore(stack.tempDir, stack.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId = testnetAccountId)
            assertEquals("7002", reloadedAfterTrail.positions.single().exchangeStopOrderId)
            assertEquals(90_072.0, reloadedAfterTrail.positions.single().stopLoss, 1e-6)

            val delete7001Index = orderEvents.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "7001" }
            val post7002Index = orderEvents.indexOfLast { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertTrue("Prior STOP_MARKET #7001 must be deleted on trailing update", delete7001Index >= 0)
            assertTrue("New STOP_MARKET #7002 must be placed AFTER deleting #7001", post7002Index > delete7001Index)
            assertEquals("90072", orderEvents[post7002Index].params["stopPrice"])

            // 3. Close position -> cancels BOTH active STOP_MARKET #7002 and TAKE_PROFIT_MARKET #17001 via DELETE /fapi/v1/order
            val closeRes = stack.portfolioRepo.closePosition(posAfterTrail.id, "E2E test close")
            assertTrue("closePosition must succeed, got: $closeRes", closeRes.isSuccess)
            assertTrue("Positions must be empty after close", stack.portfolioRepo.positions.value.isEmpty())

            val deletedIds = orderEvents
                .filter { it.method == "DELETE" && it.path.endsWith("/fapi/v1/order") }
                .map { it.params["orderId"].orEmpty() }
            assertEquals(
                "Expected exact STOP_MARKET DELETE sequence [#7001 on trail, #7002 on close]",
                listOf("7001", "7002"),
                deletedIds.filter { it.startsWith("70") }
            )
            assertEquals(
                "Expected TAKE_PROFIT_MARKET DELETE [#17001] on close",
                listOf("17001"),
                deletedIds.filter { it.startsWith("170") }
            )
            assertEquals(3, deletedIds.size)

            val reloadedAfterClose = BotStateStore(stack.tempDir, stack.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId = testnetAccountId)
            assertTrue(reloadedAfterClose.positions.isEmpty())
            assertEquals(1, reloadedAfterClose.history.size)
        } finally {
            stack.close()
        }
    }

    @Test
    fun nonBinancePlatforms_mt5AndBybit_defaultOrderExecutionPortNoOpCompatibility() = runBlocking {
        // 1. Direct strategy contract verification: ZERO network calls for MT5, Bybit, OKX, Bitget
        val directNetCalls = AtomicInteger(0)
        val client = buildOfflineClient(
            interceptor = Interceptor { chain ->
                directNetCalls.incrementAndGet()
                throw IOException("Non-Binance default protective stop methods must never hit network: ${chain.request().url}")
            }
        )
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val analysisEngine = DefaultAnalysisEngine()
            val binanceFeed = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)

            val nonBinanceStrategies = listOf(
                Mt5ExchangeStrategy(binanceFeed, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, binanceFeed, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.OKX, binanceFeed, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BITGET, binanceFeed, client, dispatchers, logger, analysisEngine)
            )
            val creds = PlatformCredentials(
                apiKey = "NON_BINANCE_KEY",
                apiSecret = "NON_BINANCE_SECRET",
                passphrase = "PASS",
                mt5BridgeUrl = "http://127.0.0.1:5000"
            )

            for (strategy in nonBinanceStrategies) {
                for (env in listOf(AccountEnv.TESTNET, AccountEnv.MAINNET)) {
                    for (mode in listOf(MarketMode.FUTURES, MarketMode.SPOT)) {
                        val syncRes = strategy.syncProtectiveStopOrder(
                            env = env,
                            creds = creds,
                            symbol = strategy.platform.defaultSymbol,
                            side = TradeSide.LONG,
                            stopPrice = 2_600.0,
                            marketMode = mode,
                            existingStopOrderId = "EX_999"
                        )
                        assertEquals(
                            "${strategy.platform.id} ($env/$mode) must inherit default syncProtectiveStopOrder -> Success(\"\")",
                            AppResult.Success(""),
                            syncRes
                        )
                        val cancelRes = strategy.cancelProtectiveStopOrder(
                            env = env,
                            creds = creds,
                            symbol = strategy.platform.defaultSymbol,
                            marketMode = mode,
                            stopOrderId = "EX_999"
                        )
                        assertEquals(
                            "${strategy.platform.id} ($env/$mode) must inherit default cancelProtectiveStopOrder -> Success(Unit)",
                            AppResult.Success(Unit),
                            cancelRes
                        )
                    }
                }
            }
            assertEquals("Default OrderExecutionPort no-op implementations must make 0 HTTP calls", 0, directNetCalls.get())
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }

        // 2. End-to-end DefaultPortfolioRepository non-regression on MT5 Demo & Bybit Testnet
        val orderPathCalls = AtomicInteger(0)
        val stack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val path = chain.request().url.encodedPath
                if (path.contains("/order", ignoreCase = true) || path.contains("/trade/", ignoreCase = true)) {
                    orderPathCalls.incrementAndGet()
                }
                throw IOException("Offline non-Binance demo mode")
            }
        )
        try {
            // MT5 Demo lifecycle: open -> edit SL -> close (derive relative SL/TP from live MT5 fallback price)
            assertTrue(stack.marketRepo.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            val mt5Live = stack.marketRepo.getLatestPriceMap()["XAU/USD"]?.takeIf { it > 0.0 } ?: 2_650.0
            val mt5Open = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.10,
                stopLoss = mt5Live - 30.0,
                takeProfit = mt5Live + 60.0,
                priceOverride = mt5Live,
                reason = "MT5 non-regression",
                symbolOverride = "XAU/USD"
            )
            assertTrue("MT5 openPosition must succeed", mt5Open.isSuccess)
            val mt5Pos = stack.portfolioRepo.positions.value.single()
            assertEquals("", mt5Pos.exchangeStopOrderId)
            val mt5EditRes = stack.portfolioRepo.updatePositionTpSl(mt5Pos.id, mt5Live - 20.0, mt5Live + 70.0)
            assertTrue("MT5 updatePositionTpSl must succeed, got: $mt5EditRes", mt5EditRes.isSuccess)
            assertEquals("", stack.portfolioRepo.positions.value.single().exchangeStopOrderId)
            assertTrue(stack.portfolioRepo.closePosition(mt5Pos.id, "MT5 close").isSuccess)
            assertTrue(stack.portfolioRepo.positions.value.isEmpty())

            // Bybit Testnet lifecycle: open -> edit SL -> close
            assertTrue(stack.marketRepo.switchPlatform(TradingPlatform.BYBIT, AccountEnv.TESTNET).isSuccess)
            val bybitOpen = stack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 95_000.0,
                priceOverride = 90_000.0,
                reason = "Bybit non-regression",
                symbolOverride = "BTC/USDT"
            )
            assertTrue("Bybit openPosition must succeed", bybitOpen.isSuccess)
            val bybitPos = stack.portfolioRepo.positions.value.single()
            assertEquals("", bybitPos.exchangeStopOrderId)
            assertTrue(stack.portfolioRepo.updatePositionTpSl(bybitPos.id, 88_500.0, 95_000.0).isSuccess)
            assertTrue(stack.portfolioRepo.closePosition(bybitPos.id, "Bybit close").isSuccess)
            assertTrue(stack.portfolioRepo.positions.value.isEmpty())

            assertEquals("MT5 & Bybit lifecycles must trigger 0 exchange order/stop HTTP requests", 0, orderPathCalls.get())
        } finally {
            stack.close()
        }
    }

    @Test
    fun defaultPortfolioRepository_stage0PreBeRiskTightening_replacesExchangeStopMarketOrder() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val orderEvents = CopyOnWriteArrayList<CapturedCall>()
        val marketOrderSeq = AtomicInteger(20_000)
        val stopOrderSeq = AtomicInteger(9_000)

        val stack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        val orderId = if (call.params["type"] == "STOP_MARKET") {
                            stopOrderSeq.incrementAndGet()
                        } else {
                            marketOrderSeq.incrementAndGet()
                        }
                        jsonResponse(req, 200, """{"orderId":$orderId,"status":"NEW"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> throw IOException("Unexpected network path: ${req.method} $path")
                }
            }
        )
        try {
            val stage0Creds = PlatformCredentials("FUTURES_STAGE0_KEY", "FUTURES_STAGE0_SECRET")
            val stage0AccountId = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                stage0Creds
            )
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                stage0Creds
            )
            assertTrue(
                stack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    reason = "Stage 0 test open",
                    symbolOverride = "BTC/USDT",
                    tp1Override = 92_000.0
                ).isSuccess
            )
            assertEquals("9001", stack.portfolioRepo.positions.value.single().exchangeStopOrderId)

            stack.store.updateState(TradingPlatform.BINANCE, AccountEnv.TESTNET, accountId = stage0AccountId) { prev ->
                prev.copy(positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 15_000L) })
            }
            stack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // livePrice = 91_000 (+0.50R, below TP1=92_000) with Supertrend=89_200, ATR=400 -> anchor = 89_160.0 (Stage 0)
            val stage0Candles = buildEnrichedCandles(
                count = 15,
                basePrice = 90_500.0,
                atr = 400.0,
                supertrendDir = 1,
                supertrendLine = 89_200.0
            )
            val moved = stack.portfolioRepo.evaluateStructureTrailingStops(
                symbol = "BTC/USDT",
                enrichedCandles = stage0Candles,
                livePrice = 91_000.0,
                marketMode = MarketMode.FUTURES,
                timeframe = "4h"
            )
            assertEquals(1, moved.size)
            assertTrue("Stage 0 must be marked isRiskReductionOnly=true", moved.single().isRiskReductionOnly)
            assertEquals(89_160.0, moved.single().newStopLoss, 1e-6)

            val updatedPos = stack.portfolioRepo.positions.value.single()
            assertEquals("9002", updatedPos.exchangeStopOrderId)
            assertEquals(89_160.0, updatedPos.stopLoss, 1e-6)

            val deletedIds = orderEvents.filter { it.method == "DELETE" }.map { it.params["orderId"].orEmpty() }
            assertEquals(listOf("9001"), deletedIds)
            val latestStopPost = orderEvents.last { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertEquals("89160", latestStopPost.params["stopPrice"])
        } finally {
            stack.close()
        }
    }

    @Test
    fun defaultPortfolioRepository_editSlMoveBeCloseAll_andPaperFallbackSkipsExchangeStop() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val orderEvents = CopyOnWriteArrayList<CapturedCall>()
        val marketOrderSeq = AtomicInteger(30_000)
        val stopOrderSeq = AtomicInteger(8_000)
        val tpOrderSeq = AtomicInteger(18_000)

        // Part A: Manual SL edit -> Move SL to Breakeven -> Close All positions
        val liveStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v1/ticker/price") -> jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"91000.0"}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        val orderId = when (call.params["type"]) {
                            "STOP_MARKET" -> stopOrderSeq.incrementAndGet()
                            "TAKE_PROFIT_MARKET" -> tpOrderSeq.incrementAndGet()
                            else -> marketOrderSeq.incrementAndGet()
                        }
                        jsonResponse(req, 200, """{"orderId":$orderId,"status":"NEW"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        orderEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> throw IOException("Unexpected network path: ${req.method} $path")
                }
            }
        )
        try {
            liveStack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("FUTURES_MANUAL_KEY", "FUTURES_MANUAL_SECRET")
            )
            assertTrue(
                liveStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    reason = "Manual SL/BE test",
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            val posId = liveStack.portfolioRepo.positions.value.single().id
            assertEquals("8001", liveStack.portfolioRepo.positions.value.single().exchangeStopOrderId)

            // Edit SL to 89_000.55 -> quantized FLOOR to 89000.5, deletes #8001, places #8002
            assertTrue(liveStack.portfolioRepo.updatePositionTpSl(posId, newSl = 89_000.55, newTp = 96_000.0).isSuccess)
            assertEquals("8002", liveStack.portfolioRepo.positions.value.single().exchangeStopOrderId)
            val editStopPost = orderEvents.last { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertEquals("89000.5", editStopPost.params["stopPrice"])

            // Update markPrice above entry so Move-BE is allowed, then invoke moveSlToBreakeven
            liveStack.portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 91_000.0))
            assertTrue(liveStack.portfolioRepo.moveSlToBreakeven(posId).isSuccess)
            assertEquals("8003", liveStack.portfolioRepo.positions.value.single().exchangeStopOrderId)
            val beStopPost = orderEvents.last { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertEquals("90000", beStopPost.params["stopPrice"])

            // closeAllPositions must cancel BOTH STOP_MARKET #8003 and TAKE_PROFIT_MARKET #18001
            assertTrue(liveStack.portfolioRepo.closeAllPositions("Manual close all").isSuccess)
            assertTrue(liveStack.portfolioRepo.positions.value.isEmpty())
            val deletedIds = orderEvents.filter { it.method == "DELETE" }.map { it.params["orderId"].orEmpty() }
            assertEquals(listOf("8001", "8002", "8003"), deletedIds.filter { it.startsWith("80") })
            assertEquals(listOf("18001"), deletedIds.filter { it.startsWith("180") })
            assertEquals(4, deletedIds.size)
        } finally {
            liveStack.close()
        }

        // Part B: PAPER_FALLBACK position (Spot-only Testnet key -2015) MUST skip STOP_MARKET sync completely
        val permDeniedBody = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""
        val stopMarketAttempts = AtomicInteger(0)
        val fallbackStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 401, permDeniedBody)
                    path.endsWith("/fapi/v1/order") -> {
                        if (req.url.queryParameter("type") == "STOP_MARKET") {
                            stopMarketAttempts.incrementAndGet()
                        }
                        jsonResponse(req, 401, permDeniedBody)
                    }
                    else -> throw IOException("Unexpected fallback path: $path")
                }
            }
        )
        try {
            fallbackStack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("SPOT_ONLY_KEY", "SPOT_ONLY_SECRET")
            )
            val openRes = fallbackStack.portfolioRepo.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 96_000.0,
                priceOverride = 90_000.0,
                reason = "Paper fallback open",
                symbolOverride = "BTC/USDT"
            )
            assertTrue("Spot-only Testnet open must fall back to paper", openRes.isSuccess)
            val pos = fallbackStack.portfolioRepo.positions.value.single()
            assertTrue("Expected PAPER_FALLBACK entryOrderId, got: ${pos.entryOrderId}", pos.entryOrderId.startsWith("PAPER_FALLBACK"))
            assertEquals("", pos.exchangeStopOrderId)

            // Subsequent SL edit on PAPER_FALLBACK position must ALSO skip exchange STOP_MARKET sync
            assertTrue(fallbackStack.portfolioRepo.updatePositionTpSl(pos.id, newSl = 88_500.0, newTp = 96_000.0).isSuccess)
            assertEquals("PAPER_FALLBACK positions must trigger 0 STOP_MARKET requests", 0, stopMarketAttempts.get())
            assertEquals("", fallbackStack.portfolioRepo.positions.value.single().exchangeStopOrderId)
        } finally {
            fallbackStack.close()
        }
    }

    @Test
    fun onLivePricesUpdated_mainnetAutoClose_cancelAfterClose_and2022PositionRiskVerification() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val mainnetCreds = PlatformCredentials("MAINNET_LIVE_KEY", "MAINNET_LIVE_SECRET")
        val mainnetAccountId = AccountScopeKey.resolveAccountId(
            TradingPlatform.BINANCE,
            AccountEnv.MAINNET,
            mainnetCreds
        )

        // Part A: MAINNET auto-close where POST MARKET reduceOnly=true fails (502) -> MUST NOT cancel STOP_MARKET!
        val failOrderEvents = CopyOnWriteArrayList<CapturedCall>()
        val failNavEvents = CopyOnWriteArrayList<AppNavCommand>()
        val failStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v2/balance") -> jsonResponse(req, 200, """[{"asset":"USDT","balance":"10000.0","availableBalance":"10000.0"}]""")
                    path.endsWith("/fapi/v2/positionRisk") -> jsonResponse(req, 200, """[{"symbol":"BTCUSDT","positionAmt":"0.05","entryPrice":"90000.0","markPrice":"87900.0","leverage":"5"}]""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        failOrderEvents.add(call)
                        if (call.params["reduceOnly"] == "true") {
                            jsonResponse(req, 502, """{"code":-1001,"msg":"Internal error"}""")
                        } else if (call.params["type"] == "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":71001,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":11001,"status":"FILLED"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        failOrderEvents.add(captureCall(req))
                        jsonResponse(req, 200, """{"orderId":71001,"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        val failNavJob = failStack.scope.launch { failStack.navBus.commands.collect { failNavEvents.add(it) } }
        try {
            failStack.vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, mainnetCreds)
            failStack.marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            failStack.positionManager.setWalletBalance(10_000.0)
            assertTrue(
                failStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    reason = "Mainnet fail-close safety",
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertEquals("71001", failStack.portfolioRepo.positions.value.single().exchangeStopOrderId)

            // Bypass 3s anti-spike guard and trigger local SL hit at 87,900
            failStack.store.updateState(TradingPlatform.BINANCE, AccountEnv.MAINNET, accountId = mainnetAccountId) { prev ->
                prev.copy(positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 10_000L) })
            }
            failStack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            failStack.portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 87_900.0))

            assertTrue(
                "POST MARKET reduceOnly=true must have been attempted",
                failOrderEvents.any { it.method == "POST" && it.params["reduceOnly"] == "true" }
            )
            assertEquals(
                "CRITICAL: Failed MAINNET close MUST NEVER cancel active STOP_MARKET!",
                0,
                failOrderEvents.count { it.method == "DELETE" }
            )
            assertTrue(
                "MAINNET close failure must emit red error Snackbar",
                failNavEvents.any { it is AppNavCommand.ShowSnackbar && it.isError && it.message.contains("MAINNET") }
            )
        } finally {
            failNavJob.cancel()
            failStack.close()
        }

        // Part B: MAINNET auto-close gets -2022 AND positionRisk verifies LONG is flat (even with opposite SHORT hedge open!)
        // -> reconciles cleanly with 0 red snackbars and cancels/cleans up STOP_MARKET after close confirmation!
        val flatOrderEvents = CopyOnWriteArrayList<CapturedCall>()
        val flatNavEvents = CopyOnWriteArrayList<AppNavCommand>()
        val hedgeFlatRiskJson = """
            [
              {"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"0.000","entryPrice":"0.0"},
              {"symbol":"BTCUSDT","positionSide":"SHORT","positionAmt":"-0.050","entryPrice":"91000.0"}
            ]
        """.trimIndent()
        val flatStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                    path.endsWith("/fapi/v2/positionRisk") -> jsonResponse(req, 200, hedgeFlatRiskJson)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        flatOrderEvents.add(call)
                        if (call.params["reduceOnly"] == "true") {
                            jsonResponse(req, 400, """{"code":-2022,"msg":"ReduceOnly Order is rejected."}""")
                        } else if (call.params["type"] == "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":72001,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":12001,"status":"FILLED"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        flatOrderEvents.add(captureCall(req))
                        jsonResponse(req, 400, """{"code":-2011,"msg":"Unknown order sent."}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        val flatNavJob = flatStack.scope.launch { flatStack.navBus.commands.collect { flatNavEvents.add(it) } }
        try {
            flatStack.vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, mainnetCreds)
            flatStack.marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            flatStack.positionManager.setWalletBalance(10_000.0)
            assertTrue(
                flatStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    reason = "Mainnet -2022 flat reconciliation",
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            flatStack.store.updateState(TradingPlatform.BINANCE, AccountEnv.MAINNET, accountId = mainnetAccountId) { prev ->
                prev.copy(positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 10_000L) })
            }
            flatStack.portfolioRepo.loadSession(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            flatStack.portfolioRepo.onLivePricesUpdated(mapOf("BTC/USDT" to 87_900.0))

            val closeIdx = flatOrderEvents.indexOfFirst { it.method == "POST" && it.params["reduceOnly"] == "true" }
            val deleteIdx = flatOrderEvents.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "72001" }
            assertTrue("Close POST must precede STOP_MARKET DELETE", closeIdx >= 0 && deleteIdx > closeIdx)
            assertEquals(
                "Flat-verified -2022 MUST emit 0 red error Snackbars",
                0,
                flatNavEvents.count { it is AppNavCommand.ShowSnackbar && it.isError }
            )
        } finally {
            flatNavJob.cancel()
            flatStack.close()
        }

        // Part C: -2022 when same-side LONG is STILL OPEN (e.g., partial qty remaining) MUST FAIL loudly!
        val (stillOpenClient, stillOpenStrategy) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" ->
                        jsonResponse(req, 400, """{"code":-2022,"msg":"ReduceOnly Order is rejected."}""")
                    path.endsWith("/fapi/v2/positionRisk") ->
                        jsonResponse(req, 200, """[{"symbol":"BTCUSDT","positionSide":"LONG","positionAmt":"0.020","entryPrice":"90000.0"}]""")
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val res = stillOpenStrategy.executeOrder(
                env = AccountEnv.MAINNET,
                creds = mainnetCreds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                amount = 0.05,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                livePrice = 88_000.0,
                isClose = true
            )
            assertTrue("Non-flat -2022 MUST return Failure (never hide still-open MAINNET position!)", res.isFailure)
            assertTrue(res.errorOrNull() is AppError.BotExecutionError)
        } finally {
            stillOpenClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun closeAllPositions_mainnetPartialFailurePreservesFailedStop_andTestnetLiveCloseBeforeCancel() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5"),
            SymbolFilterSpec(rawSymbol = "ETHUSDT", tickSize = "0.01", stepSize = "0.001", minNotional = "5")
        )

        // Part A: MAINNET closeAllPositions partial failure (BTC succeeds, ETH fails)
        val mainnetEvents = CopyOnWriteArrayList<CapturedCall>()
        val stopSeq = AtomicInteger(81_000)
        val tpSeq = AtomicInteger(91_000)
        val mainnetStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/ticker/price") -> {
                        val sym = req.url.queryParameter("symbol")
                        val p = if (sym == "ETHUSDT") "3000.0" else "90000.0"
                        jsonResponse(req, 200, """{"symbol":"$sym","price":"$p"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        mainnetEvents.add(call)
                        if (call.params["reduceOnly"] == "true" && call.params["symbol"] == "ETHUSDT") {
                            jsonResponse(req, 500, """{"code":-1001,"msg":"ETH close rejected"}""")
                        } else if (call.params["type"] == "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":${stopSeq.incrementAndGet()},"status":"NEW"}""")
                        } else if (call.params["type"] == "TAKE_PROFIT_MARKET") {
                            jsonResponse(req, 200, """{"orderId":${tpSeq.incrementAndGet()},"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":15001,"status":"FILLED"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        mainnetEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        try {
            mainnetStack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("MAINNET_CLOSEALL_KEY", "MAINNET_CLOSEALL_SECRET")
            )
            mainnetStack.marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            mainnetStack.positionManager.setWalletBalance(20_000.0)

            assertTrue(
                mainnetStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertTrue(
                mainnetStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 1.0,
                    stopLoss = 2_850.0,
                    takeProfit = 3_300.0,
                    priceOverride = 3_000.0,
                    symbolOverride = "ETH/USDT"
                ).isSuccess
            )
            assertEquals(2, mainnetStack.portfolioRepo.positions.value.size)
            val btcPos = mainnetStack.portfolioRepo.positions.value.first { it.symbol == "BTC/USDT" }
            val ethPos = mainnetStack.portfolioRepo.positions.value.first { it.symbol == "ETH/USDT" }
            val btcStopId = btcPos.exchangeStopOrderId
            val btcTpId = btcPos.exchangeTakeProfitOrderId
            val ethStopId = ethPos.exchangeStopOrderId
            val ethTpId = ethPos.exchangeTakeProfitOrderId
            assertTrue(btcStopId.isNotBlank() && ethStopId.isNotBlank())
            assertTrue(btcTpId.isNotBlank() && ethTpId.isNotBlank())

            val closeAllRes = mainnetStack.portfolioRepo.closeAllPositions("Emergency close all")
            assertTrue("Partial MAINNET closeAll failure MUST return Failure", closeAllRes.isFailure)
            assertTrue(closeAllRes.errorOrNull()?.userMessage?.contains("ETH/USDT") == true)

            // BTC closed locally + BOTH STOP_MARKET & TAKE_PROFIT_MARKET deleted; ETH REMAINS open locally + BOTH SL & TP NEVER deleted!
            val remaining = mainnetStack.portfolioRepo.positions.value
            assertEquals("ETH/USDT must remain open locally after MAINNET close failure", 1, remaining.size)
            assertEquals("ETH/USDT", remaining.single().symbol)
            assertEquals(ethStopId, remaining.single().exchangeStopOrderId)
            assertEquals(ethTpId, remaining.single().exchangeTakeProfitOrderId)

            val deletedIds = mainnetEvents.filter { it.method == "DELETE" }.map { it.params["orderId"].orEmpty() }
            assertEquals(
                "ONLY succeeded BTC stop & take-profit must be deleted; ETH SL & TP must remain protected!",
                setOf(btcStopId, btcTpId),
                deletedIds.toSet()
            )
            assertEquals(2, deletedIds.size)
        } finally {
            mainnetStack.close()
        }

        // Part B: Live-keyed TESTNET closeAllPositions sends POST MARKET reduceOnly=true BEFORE DELETE STOP_MARKET
        val testnetEvents = CopyOnWriteArrayList<CapturedCall>()
        val testnetStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/ticker/price") -> jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"90500.0"}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        testnetEvents.add(call)
                        val id = when (call.params["type"]) {
                            "STOP_MARKET" -> 82_001
                            "TAKE_PROFIT_MARKET" -> 92_001
                            else -> 16_001
                        }
                        jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        testnetEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        try {
            testnetStack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("TESTNET_CLOSEALL_KEY", "TESTNET_CLOSEALL_SECRET")
            )
            assertTrue(
                testnetStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertTrue(testnetStack.portfolioRepo.closeAllPositions("Testnet symmetry close all").isSuccess)
            val reduceCloseIdx = testnetEvents.indexOfFirst { it.method == "POST" && it.params["reduceOnly"] == "true" }
            val stopDeleteIdx = testnetEvents.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "82001" }
            val tpDeleteIdx = testnetEvents.indexOfFirst { it.method == "DELETE" && it.params["orderId"] == "92001" }
            assertTrue("Live Testnet closeAllPositions MUST close exchange position BEFORE canceling STOP_MARKET", reduceCloseIdx >= 0 && stopDeleteIdx > reduceCloseIdx)
            assertTrue("Live Testnet closeAllPositions MUST close exchange position BEFORE canceling TAKE_PROFIT_MARKET", tpDeleteIdx > reduceCloseIdx)
        } finally {
            testnetStack.close()
        }
    }

    @Test
    fun syncProtectiveStopOrder_deleteSucceededPostFailed_rollsBackFallbackStopOrClearsStaleId() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )
        val creds = PlatformCredentials("MAINNET_ROLLBACK_KEY", "MAINNET_ROLLBACK_SECRET")

        // Part A: DELETE #7001 ok -> POST @ 89500 fails with -2021 -> rollback POST @ 88000 succeeds (#7099)
        // Repository reconciles & persists exchangeStopOrderId = "7099"
        val rollbackEvents = CopyOnWriteArrayList<CapturedCall>()
        val rollbackNav = CopyOnWriteArrayList<AppNavCommand>()
        val rollbackFailNew = AtomicBoolean(false)
        val rollbackStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        rollbackEvents.add(call)
                        if (call.params["type"] != "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":20001,"status":"FILLED"}""")
                        } else if (rollbackFailNew.get() && call.params["stopPrice"] == "89500") {
                            jsonResponse(req, 400, """{"code":-2021,"msg":"Order would immediately trigger."}""")
                        } else if (rollbackFailNew.get() && call.params["stopPrice"] == "88000") {
                            jsonResponse(req, 200, """{"orderId":7099,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":7001,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        rollbackEvents.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        val rollbackNavJob = rollbackStack.scope.launch { rollbackStack.navBus.commands.collect { rollbackNav.add(it) } }
        try {
            rollbackStack.vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, creds)
            rollbackStack.marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            rollbackStack.positionManager.setWalletBalance(10_000.0)

            assertTrue(
                rollbackStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            val posId = rollbackStack.portfolioRepo.positions.value.single().id
            assertEquals("7001", rollbackStack.portfolioRepo.positions.value.single().exchangeStopOrderId)

            // Trigger SL edit to 89,500 where POST fails with -2021 -> rolls back to 88,000 (#7099)
            rollbackFailNew.set(true)
            assertTrue(rollbackStack.portfolioRepo.updatePositionTpSl(posId, newSl = 89_500.0, newTp = 96_000.0).isSuccess)
            assertEquals(
                "Repository MUST reconcile restored rollback STOP_MARKET #7099 (never keeping dead #7001)",
                "7099",
                rollbackStack.portfolioRepo.positions.value.single().exchangeStopOrderId
            )
            val rollbackAccountId = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                creds
            )
            val persistedAfterRollback = BotStateStore(rollbackStack.tempDir, rollbackStack.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, accountId = rollbackAccountId)
            assertEquals("7099", persistedAfterRollback.positions.single().exchangeStopOrderId)
            assertTrue(
                "MAINNET alert must inform user that old SL #7099 was restored",
                rollbackNav.any { it is AppNavCommand.ShowSnackbar && it.isError && it.message.contains("7099") }
            )
        } finally {
            rollbackNavJob.cancel()
            rollbackStack.close()
        }

        // Part B: DELETE ok + POST new fails (502) + rollback POST fails (502) -> survivingStopOrderId == ""
        // Repository clears stale exchangeStopOrderId to "" and emits naked-position MAINNET warning!
        val clearNav = CopyOnWriteArrayList<AppNavCommand>()
        val failAllStops = AtomicBoolean(false)
        val clearStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        if (call.params["type"] != "STOP_MARKET") {
                            jsonResponse(req, 200, """{"orderId":20002,"status":"FILLED"}""")
                        } else if (failAllStops.get()) {
                            jsonResponse(req, 502, "Bad Gateway")
                        } else {
                            jsonResponse(req, 200, """{"orderId":7002,"status":"NEW"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                        jsonResponse(req, 200, """{"orderId":7002,"status":"CANCELED"}""")
                    else -> jsonResponse(req, 200, "[]")
                }
            }
        )
        val clearNavJob = clearStack.scope.launch { clearStack.navBus.commands.collect { clearNav.add(it) } }
        try {
            clearStack.vault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, creds)
            clearStack.marketRepo.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            clearStack.positionManager.setWalletBalance(10_000.0)

            assertTrue(
                clearStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            val posId = clearStack.portfolioRepo.positions.value.single().id
            assertEquals("7002", clearStack.portfolioRepo.positions.value.single().exchangeStopOrderId)

            failAllStops.set(true)
            assertTrue(clearStack.portfolioRepo.updatePositionTpSl(posId, newSl = 89_500.0, newTp = 96_000.0).isSuccess)
            assertEquals(
                "Stale dead stopOrderId MUST be cleared to empty string when rollback fails",
                "",
                clearStack.portfolioRepo.positions.value.single().exchangeStopOrderId
            )
            assertTrue(
                "MAINNET naked-position warning must fire when survivingStopOrderId is blank",
                clearNav.any { it is AppNavCommand.ShowSnackbar && it.isError && it.message.contains("KHÔNG có SL") }
            )
        } finally {
            clearNavJob.cancel()
            clearStack.close()
        }

        // Part C: DELETE returns -2011 (already gone) + POST fails (502) -> NO bogus rollback POST, survivingStopOrderId == ""
        val postAttempts2011 = AtomicInteger(0)
        val (c2011, s2011) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                        jsonResponse(req, 400, """{"code":-2011,"msg":"Unknown order sent."}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        postAttempts2011.incrementAndGet()
                        jsonResponse(req, 502, "Bad Gateway")
                    }
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val res = s2011.syncProtectiveStopOrder(
                env = AccountEnv.MAINNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                stopPrice = 89_500.0,
                marketMode = MarketMode.FUTURES,
                existingStopOrderId = "7003",
                fallbackStopPrice = 88_000.0
            )
            assertTrue(res.isFailure)
            assertEquals("Must NOT attempt rollback when DELETE returned -2011 (not actively deleted)", 1, postAttempts2011.get())
            val err = res.errorOrNull() as AppError.BotExecutionError
            assertEquals("", err.survivingStopOrderId)
        } finally {
            c2011.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun defaultPortfolioRepository_canonicalKeySurvivesExchangeMergeRename_atomicLongCoalescing_andNoCrossAttachOrphan() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )

        // Part A & B: Real background Dispatchers.IO with CountDownLatch proving:
        // (1) mergeSyncedExchangePositions renaming pos.id ("pos_..." -> "exch_binance_...") preserves stop sync!
        // (2) Rapid A (88,500) -> B (89,000) -> A (88,500) coalesces via AtomicLong (skips stale intermediates, zero duplicate A!)
        val enteredFirstStopPost = CountDownLatch(1)
        val releaseFirstStopPost = CountDownLatch(1)
        val coalescedDone = CountDownLatch(2) // expect exactly 2 STOP_MARKET POSTs: initial open (#6001) + final coalesced (#6002)
        val stopPosts = CopyOnWriteArrayList<CapturedCall>()
        val stopDeletes = CopyOnWriteArrayList<CapturedCall>()
        val stopIdSeq = AtomicInteger(6_000)
        val firstStopHeld = AtomicBoolean(true)

        val stack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        if (call.params["type"] == "STOP_MARKET") {
                            stopPosts.add(call)
                            val id = stopIdSeq.incrementAndGet()
                            if (firstStopHeld.compareAndSet(true, false)) {
                                enteredFirstStopPost.countDown()
                                releaseFirstStopPost.await(5, TimeUnit.SECONDS)
                            }
                            coalescedDone.countDown()
                            jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":30001,"status":"FILLED"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        stopDeletes.add(call)
                        jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            },
            dispatchers = IoDispatchers()
        )
        try {
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("COALESCE_KEY", "COALESCE_SECRET")
            )
            assertTrue(
                stack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertTrue("First STOP_MARKET POST must enter flight", enteredFirstStopPost.await(5, TimeUnit.SECONDS))

            // While #6001 is in flight, simulate exchange position merge renaming pos.id ("pos_..." -> "exch_binance_...")
            val originalPos = stack.positionManager.snapshotPositions().single()
            stack.positionManager.mergeSyncedExchangePositions(
                listOf(
                    originalPos.copy(
                        id = "exch_binance_testnet_BTCUSDT_LONG",
                        stopLoss = 0.0,
                        initialStopLoss = 0.0,
                        exchangeStopOrderId = "",
                        syncedFromExchange = true
                    )
                )
            )
            val renamedPos = stack.positionManager.snapshotPositions().single()
            assertEquals("exch_binance_testnet_BTCUSDT_LONG", renamedPos.id)

            // Enqueue rapid A (88,500) -> B (89,000) -> A (88,500) on the renamed position while Mutex is held!
            assertTrue(stack.portfolioRepo.updatePositionTpSl(renamedPos.id, 88_500.0, 96_000.0).isSuccess)
            assertTrue(stack.portfolioRepo.updatePositionTpSl(renamedPos.id, 89_000.0, 96_000.0).isSuccess)
            assertTrue(stack.portfolioRepo.updatePositionTpSl(renamedPos.id, 88_500.0, 96_000.0).isSuccess)

            // Release the first STOP_MARKET POST -> only the single latest sequence (88,500) should execute!
            releaseFirstStopPost.countDown()
            assertTrue("Expected coalesced STOP_MARKET sync to finish", coalescedDone.await(5, TimeUnit.SECONDS))
            // Brief settle for post-response state update
            var settled = false
            for (attempt in 0 until 50) {
                if (stack.portfolioRepo.positions.value.singleOrNull()?.exchangeStopOrderId == "6002") {
                    settled = true
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("Renamed position must receive final stopOrderId #6002", settled)
            assertEquals(
                "AtomicLong coalescing must execute ONLY initial (88000) + final latest (88500), skipping intermediate A/B",
                listOf("88000", "88500"),
                stopPosts.map { it.params["stopPrice"] }
            )
            assertEquals(listOf("6001"), stopDeletes.map { it.params["orderId"] })
        } finally {
            releaseFirstStopPost.countDown()
            stack.close()
        }

        // Part C: Rapid close-and-reopen on same (BTC/USDT, LONG) while old STOP_MARKET POST is in flight
        // -> old stop MUST be treated as orphan & canceled, NEVER cross-attached onto the new position!
        val oldPostInFlight = CountDownLatch(1)
        val releaseOldPost = CountDownLatch(1)
        val orphanCanceled = CountDownLatch(1)
        val orphanPostSeq = AtomicInteger(6_500)
        val orphanDeletedIds = CopyOnWriteArrayList<String>()
        val holdFirst = AtomicBoolean(true)

        val orphanStack = buildPortfolioStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        val call = captureCall(req)
                        if (call.params["type"] == "STOP_MARKET") {
                            val id = orphanPostSeq.incrementAndGet()
                            if (holdFirst.compareAndSet(true, false)) {
                                oldPostInFlight.countDown()
                                releaseOldPost.await(5, TimeUnit.SECONDS)
                            }
                            jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                        } else {
                            jsonResponse(req, 200, """{"orderId":31001,"status":"FILLED"}""")
                        }
                    }
                    path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                        val call = captureCall(req)
                        val delId = call.params["orderId"].orEmpty()
                        orphanDeletedIds.add(delId)
                        if (delId == "6501") orphanCanceled.countDown()
                        jsonResponse(req, 200, """{"orderId":$delId,"status":"CANCELED"}""")
                    }
                    else -> jsonResponse(req, 200, "[]")
                }
            },
            dispatchers = IoDispatchers()
        )
        try {
            orphanStack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("ORPHAN_KEY", "ORPHAN_SECRET")
            )
            assertTrue(
                orphanStack.portfolioRepo.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            val oldPos = orphanStack.positionManager.snapshotPositions().single()
            assertTrue(oldPostInFlight.await(5, TimeUnit.SECONDS))

            // Close old position directly in PositionManager and reopen brand-new BTC/USDT LONG with strictly newer timestamp
            assertTrue(orphanStack.positionManager.closePosition(oldPos.id, 90_100.0, "Rapid close", oldPos.entryTimestampMs + 100L).isSuccess)
            val newPos = orphanStack.positionManager.openPosition(
                symbol = "BTC/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 0.05,
                entryPrice = 90_200.0,
                stopLoss = 88_500.0,
                takeProfit = 96_000.0,
                limits = orphanStack.marketRepo.getMarketLimits("BTC/USDT", 90_200.0, MarketMode.FUTURES),
                entryOrderId = "Binance Futures TESTNET khớp lệnh #31002",
                nowMs = oldPos.entryTimestampMs + 5_000L
            ).let { (it as AppResult.Success).data }

            // Release old POST (#6501): MUST detect entryTimestampMs mismatch and cancel #6501 as orphan!
            releaseOldPost.countDown()
            assertTrue("Orphan stop #6501 from closed position must be canceled automatically", orphanCanceled.await(5, TimeUnit.SECONDS))
            assertTrue("Deleted IDs must contain orphan #6501", orphanDeletedIds.contains("6501"))
            assertEquals(
                "Brand-new position MUST NEVER receive closed position's stale stopOrderId #6501",
                "",
                orphanStack.positionManager.getPositionById(newPos.id)?.exchangeStopOrderId
            )
        } finally {
            releaseOldPost.countDown()
            orphanStack.close()
        }
    }

    @Test
    fun syncProtectiveStopOrder_dualHostTestnet2015And503Fallback_vsAuthenticatedHost2Rejection_andLotFilterEnvIsolation() = runBlocking {
        val perm2015 = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""
        val trig2021 = """{"code":-2021,"msg":"Order would immediately trigger."}"""
        val testnetExInfo = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "1.00", stepSize = "0.001", minNotional = "5")
        )
        val mainnetExInfo = buildExchangeInfoJson(
            SymbolFilterSpec(rawSymbol = "BTCUSDT", tickSize = "0.10", stepSize = "0.001", minNotional = "5")
        )

        // Part A (A3-5): Host 1 returns -2015, Host 2 returns 503 -> Testnet still falls back gracefully
        val (c1, s1) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, mainnetExInfo)
                    path.endsWith("/fapi/v1/order") && req.url.host == "testnet.binancefuture.com" ->
                        jsonResponse(req, 401, perm2015)
                    path.endsWith("/fapi/v1/order") && req.url.host == "demo-fapi.binance.com" ->
                        jsonResponse(req, 503, "Service Temporarily Unavailable")
                    else -> throw IOException("Unexpected: ${req.url}")
                }
            }
        )
        try {
            val creds = PlatformCredentials("DUAL_HOST_KEY", "DUAL_HOST_SECRET")
            assertEquals(
                "Testnet -2015 on host 1 + 503 on host 2 must fall back gracefully on sync",
                AppResult.Success(""),
                s1.syncProtectiveStopOrder(AccountEnv.TESTNET, creds, "BTC/USDT", TradeSide.LONG, 88_000.0, MarketMode.FUTURES)
            )
            assertEquals(
                "Testnet -2015 on host 1 + 503 on host 2 must fall back gracefully on cancel",
                AppResult.Success(Unit),
                s1.cancelProtectiveStopOrder(AccountEnv.TESTNET, creds, "BTC/USDT", MarketMode.FUTURES, "99001")
            )
        } finally {
            c1.dispatcher.executorService.shutdownNow()
        }

        // Part B (A3-5 safety): Host 1 returns -2015, authenticated Host 2 rejects with -2021 -> MUST NOT swallow -2021!
        val (c2, s2) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, mainnetExInfo)
                    path.endsWith("/fapi/v1/order") && req.url.host == "testnet.binancefuture.com" ->
                        jsonResponse(req, 401, perm2015)
                    path.endsWith("/fapi/v1/order") && req.url.host == "demo-fapi.binance.com" ->
                        jsonResponse(req, 400, trig2021)
                    else -> throw IOException("Unexpected: ${req.url}")
                }
            }
        )
        try {
            val creds = PlatformCredentials("DEMO_HOST_KEY", "DEMO_HOST_SECRET")
            val res = s2.syncProtectiveStopOrder(AccountEnv.TESTNET, creds, "BTC/USDT", TradeSide.LONG, 88_000.0, MarketMode.FUTURES)
            assertTrue("Authenticated host-2 business rejection (-2021) MUST NOT be swallowed", res.isFailure)
            assertTrue(res.errorOrNull()?.technicalMessage?.contains("-2021") == true)
        } finally {
            c2.dispatcher.executorService.shutdownNow()
        }

        // Part C (A3-6): Same BinanceExchangeStrategy isolates lotFilters between TESTNET (tick=1.00) and MAINNET (tick=0.10)
        val envPosts = CopyOnWriteArrayList<CapturedCall>()
        val (c3, s3) = buildBinanceStrategy(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") && req.url.host == "testnet.binancefuture.com" ->
                        jsonResponse(req, 200, testnetExInfo)
                    path.endsWith("/fapi/v1/exchangeInfo") && req.url.host == "fapi.binance.com" ->
                        jsonResponse(req, 200, mainnetExInfo)
                    path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                        envPosts.add(captureCall(req))
                        jsonResponse(req, 200, """{"orderId":55001,"status":"NEW"}""")
                    }
                    else -> throw IOException("Unexpected: ${req.url}")
                }
            }
        )
        try {
            val creds = PlatformCredentials("ISOLATION_KEY", "ISOLATION_SECRET")
            assertEquals(
                AppResult.Success("55001"),
                s3.syncProtectiveStopOrder(AccountEnv.TESTNET, creds, "BTC/USDT", TradeSide.LONG, 90_123.49, MarketMode.FUTURES)
            )
            assertEquals(
                AppResult.Success("55001"),
                s3.syncProtectiveStopOrder(AccountEnv.MAINNET, creds, "BTC/USDT", TradeSide.LONG, 90_123.49, MarketMode.FUTURES)
            )
            assertEquals(2, envPosts.size)
            assertEquals("TESTNET must use TESTNET tickSize=1.00 -> 90123", "90123", envPosts[0].params["stopPrice"])
            assertEquals("MAINNET must NOT reuse TESTNET cache; must fetch MAINNET tickSize=0.10 -> 90123.4", "90123.4", envPosts[1].params["stopPrice"])
        } finally {
            c3.dispatcher.executorService.shutdownNow()
        }
    }
}
