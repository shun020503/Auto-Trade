package com.example.mybot.feature

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.config.FeatureFlagConfig
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.autobot.data.DefaultAutoBotRepository
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.DefaultPortfolioRepository
import com.example.mybot.feature.exchange.data.MarketSizingParams
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import com.example.mybot.feature.wallet.domain.PositionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Exhaustive, 100% deterministic offline verification suite covering every AutoBot & Exchange
 * pipeline fix end-to-end with mocked OkHttp [Interceptor] responses (zero real network calls).
 */
class AutoBotPipelineVerificationTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private class MultiThreadDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Default
        override val io: CoroutineDispatcher = Dispatchers.Default
        override val default: CoroutineDispatcher = Dispatchers.Default
    }

    private data class PipelineStack(
        val tempDir: File,
        val client: OkHttpClient,
        val scope: CoroutineScope,
        val logger: DefaultAppLogger,
        val flags: FeatureFlags,
        val vault: CredentialVault,
        val store: BotStateStore,
        val analysisEngine: DefaultAnalysisEngine,
        val binanceStrategy: BinanceExchangeStrategy,
        val settingsRepo: DefaultSettingsRepository,
        val marketRepo: DefaultMarketRepository,
        val positionManager: PositionManager,
        val portfolioRepo: DefaultPortfolioRepository,
        val autoTraderEngine: AutoTraderEngine,
        val autoBotRepo: DefaultAutoBotRepository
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

    private fun buildExchangeInfoJson(vararg entries: Triple<String, String, String>): String {
        val symbolsJson = entries.joinToString(",") { (sym, step, minNotional) ->
            """
            {
              "symbol": "$sym",
              "filters": [
                {"filterType": "LOT_SIZE", "minQty": "$step", "stepSize": "$step"},
                {"filterType": "MARKET_LOT_SIZE", "minQty": "$step", "stepSize": "$step"},
                {"filterType": "MIN_NOTIONAL", "notional": "$minNotional"}
              ]
            }
            """.trimIndent()
        }
        return """{"symbols":[$symbolsJson]}"""
    }

    private fun buildPipelineStack(
        interceptor: Interceptor,
        dispatchers: DispatcherProvider = UnconfinedDispatchers(),
        customBinanceStrategy: ExchangeStrategy? = null
    ): PipelineStack {
        val tempDir = Files.createTempDirectory("mybot_autobot_pipeline_verify").toFile()
        val client = OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()
        val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
        val logger = DefaultAppLogger(isDebugBuild = true)
        val flags = FeatureFlags(FeatureFlagConfig())
        val navBus = DefaultAppNavigationBus()
        val vault = CredentialVault.inMemory(logger)
        val store = BotStateStore(tempDir, logger)
        val analysisEngine = DefaultAnalysisEngine()

        val realBinance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val activeBinance: ExchangeStrategy = customBinanceStrategy ?: realBinance
        val mt5 = Mt5ExchangeStrategy(activeBinance, client, dispatchers, logger, analysisEngine)
        val strategyRegistry = DefaultExchangeStrategyRegistry(
            listOf(
                activeBinance,
                mt5,
                MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, activeBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.OKX, activeBinance, client, dispatchers, logger, analysisEngine),
                MultiCryptoExchangeStrategy(TradingPlatform.BITGET, activeBinance, client, dispatchers, logger, analysisEngine)
            )
        )

        val settingsRepo = DefaultSettingsRepository(vault, strategyRegistry, dispatchers, logger)
        val marketRepo = DefaultMarketRepository(
            scope = scope,
            strategyRegistry = strategyRegistry,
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
            strategyRegistry = strategyRegistry,
            marketRepository = marketRepo,
            settingsRepository = settingsRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )
        val autoTraderEngine = AutoTraderEngine(analysisEngine)
        val autoBotRepo = DefaultAutoBotRepository(
            engine = autoTraderEngine,
            marketRepository = marketRepo,
            portfolioRepository = portfolioRepo,
            analysisEngine = analysisEngine,
            stateStore = store,
            featureFlags = flags,
            navigationBus = navBus,
            dispatchers = dispatchers,
            logger = logger
        )

        settingsRepo.activeSessionProvider = { marketRepo.session.value.let { it.platform to it.env } }
        settingsRepo.demoBalanceProvider = { portfolioRepo.currentWalletBalance() }
        settingsRepo.onActivatePlatform = { platform, env -> marketRepo.switchPlatform(platform, envOverride = env) }
        marketRepo.onSessionSwitched = { platform, env ->
            portfolioRepo.loadSession(platform, env)
            autoBotRepo.loadConfigForSession(platform, env)
            settingsRepo.refreshAuthSnapshot()
            portfolioRepo.syncWalletAndLivePositions()
        }
        marketRepo.sizingParamsProvider = {
            val cfg = autoBotRepo.status.value.config
            MarketSizingParams(
                balanceUsd = portfolioRepo.currentWalletBalance(),
                riskPerTrade = cfg.riskPerTradePct / 100.0,
                maxExposure = cfg.capitalPerTradePct / 100.0,
                allowedSymbols = cfg.allowedSymbols,
                maxScanCoins = cfg.maxCoins
            )
        }
        portfolioRepo.onSymbolClosed = { sym -> autoBotRepo.recordSymbolClosed(sym) }
        portfolioRepo.onPositionsCountChanged = { count -> autoBotRepo.syncOpenPositionsCount(count) }

        return PipelineStack(
            tempDir = tempDir,
            client = client,
            scope = scope,
            logger = logger,
            flags = flags,
            vault = vault,
            store = store,
            analysisEngine = analysisEngine,
            binanceStrategy = realBinance,
            settingsRepo = settingsRepo,
            marketRepo = marketRepo,
            positionManager = positionManager,
            portfolioRepo = portfolioRepo,
            autoTraderEngine = autoTraderEngine,
            autoBotRepo = autoBotRepo
        )
    }

    private fun buildCandidate(
        symbol: String,
        side: TradeSide,
        price: Double,
        sl: Double,
        tp1: Double,
        tp2: Double,
        tp3: Double,
        score: Int,
        winProb: Int,
        marketMode: MarketMode = MarketMode.FUTURES,
        autoRank: Double = 85.0,
        overextended: Boolean = false
    ): TradeRecommendation = TradeRecommendation(
        symbol = symbol,
        timeframe = "4h",
        marketMode = marketMode,
        currentPrice = price,
        trendStatus = if (side == TradeSide.LONG) "TĂNG MẠNH (BULLISH)" else "GIẢM MẠNH (BEARISH)",
        marketRegime = "XU HƯỚNG DÀI HẠN RÕ RÀNG",
        recommendedSide = side,
        actionVerdict = "VÀO LỆNH",
        signalGrade = if (score >= 66) "A" else "B",
        confluenceScore = score,
        winProbability = winProb,
        isSpotDowntrend = false,
        isOverextended = overextended,
        entryType = "MARKET",
        recommendedEntry = price,
        marketEntry = price,
        pullbackEntry = price,
        deepPullbackEntry = price,
        entryZoneText = "$price",
        entryGuide = "Verification signal",
        stopLoss = sl,
        slPct = abs(price - sl) / price * 100.0,
        slReason = "ATR",
        tp1Price = tp1,
        tp2Price = tp2,
        tp3Price = tp3,
        tp1Pct = abs(tp1 - price) / price * 100.0,
        tp2Pct = abs(tp2 - price) / price * 100.0,
        tp3Pct = abs(tp3 - price) / price * 100.0,
        rrRatio = 2.0,
        tpStrategyGuide = "TP",
        suggestedAmount = 1.0,
        marginRequired = 500.0,
        maxLossUsd = 150.0,
        expectedProfitTp1 = 150.0,
        expectedProfitTp2 = 300.0,
        expectedProfitTp3 = 450.0,
        autoRankScore = autoRank
    )

    private fun buildNonOverextendedBullCandles(count: Int = 120, basePrice: Double): List<Candle> {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            clear()
            set(2026, 4, 1, 0, 0, 0)
        }
        val startMs = cal.timeInMillis
        val candles = ArrayList<Candle>(count)
        var prevClose = basePrice
        val unit = basePrice * 0.0022
        for (i in 0 until count) {
            val step = when {
                // Healthy shallow pullback toward EMA21 right before continuation so RSI stays ~58-65 (not overextended)
                i in (count - 7)..(count - 4) -> -unit * 0.85
                i == count - 3 -> unit * 0.45
                i == count - 2 -> unit * 0.70
                i == count - 1 -> unit * 0.95
                else -> unit * (0.55 + 0.35 * sin(i * 0.27))
            }
            val open = prevClose
            val close = (open + step).coerceAtLeast(basePrice * 0.25)
            val body = abs(close - open)
            val high = max(open, close) + unit * 0.50 + body * 0.20
            val low = min(open, close) - unit * 0.45 - body * 0.15
            val vol = 1000.0 + 250.0 * abs(sin(i * 0.31)) + if (i >= count - 2) 950.0 else 0.0
            candles.add(
                Candle(
                    timestampMs = startMs + i * 14_400_000L,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = vol
                )
            )
            prevClose = close
        }
        return candles
    }

    @Test
    fun binanceSpotOnlyTestnetKey_inFuturesMode_fallsBackToPaperAndOpensAutoBotOrders() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(
            Triple("BNBUSDT", "0.01", "5"),
            Triple("DOGEUSDT", "1", "5")
        )
        val permDeniedBody = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""

        val stack = buildPipelineStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 401, permDeniedBody)
                    path.endsWith("/fapi/v1/order") -> jsonResponse(req, 401, permDeniedBody)
                    else -> throw IOException("Unexpected network path in test: $path")
                }
            }
        )
        try {
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials(
                    apiKey = "TESTNET_SPOT_ONLY_KEY_1234",
                    apiSecret = "TESTNET_SPOT_ONLY_SECRET_5678"
                )
            )
            assertEquals(TradingPlatform.BINANCE, stack.marketRepo.session.value.platform)
            assertEquals(AccountEnv.TESTNET, stack.marketRepo.session.value.env)
            assertEquals(MarketMode.FUTURES, stack.marketRepo.session.value.marketMode)

            val saveRes = stack.autoBotRepo.saveConfig(AutoBotConfig(), enable = true)
            assertTrue("AutoBot must enable cleanly", saveRes.isSuccess)

            val bnbShort = buildCandidate(
                symbol = "BNB/USDT",
                side = TradeSide.SHORT,
                price = 600.0,
                sl = 615.0,
                tp1 = 585.0,
                tp2 = 570.0,
                tp3 = 555.0,
                score = 60,
                winProb = 71,
                autoRank = 88.0
            )
            val dogeShort = buildCandidate(
                symbol = "DOGE/USDT",
                side = TradeSide.SHORT,
                price = 0.25,
                sl = 0.26,
                tp1 = 0.24,
                tp2 = 0.23,
                tp3 = 0.22,
                score = 60,
                winProb = 71,
                autoRank = 85.0
            )

            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(bnbShort, dogeShort))
            assertTrue("evaluateCycle should succeed", evalRes.isSuccess)

            val positions = stack.portfolioRepo.positions.value
            assertEquals("Both SHORT signals must open via Paper Futures fallback", 2, positions.size)
            assertTrue(
                "Opened positions should be tagged PAPER_FALLBACK",
                positions.all { it.entryOrderId.startsWith("PAPER_FALLBACK") }
            )

            val status = stack.autoBotRepo.status.value
            assertEquals(2, status.openPositionsCount)
            assertTrue("lastDecision must start with ✅, got: ${status.lastDecision}", status.lastDecision.startsWith("✅"))
            assertTrue(
                "lastDecision must mention Ví Ảo Futures Testnet, got: ${status.lastDecision}",
                status.lastDecision.contains("Ví Ảo Futures Testnet")
            )
            assertEquals(2, status.topCandidates.size)
            for (cand in status.topCandidates) {
                assertTrue("Candidate ${cand.symbol} must be eligible", cand.eligible)
                assertEquals("Đã mở lệnh thành công", cand.skipReason)
            }
        } finally {
            stack.close()
        }
    }

    @Test
    fun binanceSpotTestnet_2015PermissionError_fallsBackToPaperSpotMessage() = runBlocking {
        val spotExchangeInfo = buildExchangeInfoJson(Triple("BNBUSDT", "0.01", "5"))
        val permDeniedBody = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""

        val stack = buildPipelineStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/api/v3/exchangeInfo") -> jsonResponse(req, 200, spotExchangeInfo)
                    path.endsWith("/api/v3/order") -> jsonResponse(req, 401, permDeniedBody)
                    else -> throw IOException("Offline test path: $path")
                }
            }
        )
        try {
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials(
                    apiKey = "TESTNET_NON_SPOT_KEY_1234",
                    apiSecret = "TESTNET_NON_SPOT_SECRET_5678"
                )
            )
            stack.marketRepo.updateTradingSettings(marketMode = MarketMode.SPOT)
            assertEquals(MarketMode.SPOT, stack.marketRepo.session.value.marketMode)

            assertTrue(stack.autoBotRepo.saveConfig(AutoBotConfig(), enable = true).isSuccess)
            val bnbLong = buildCandidate(
                symbol = "BNB/USDT",
                side = TradeSide.LONG,
                price = 600.0,
                sl = 585.0,
                tp1 = 615.0,
                tp2 = 630.0,
                tp3 = 645.0,
                score = 65,
                winProb = 73,
                marketMode = MarketMode.SPOT,
                autoRank = 86.0
            )

            assertTrue(stack.autoBotRepo.evaluateCycle(listOf(bnbLong)).isSuccess)
            assertEquals(1, stack.portfolioRepo.positions.value.size)
            val decision = stack.autoBotRepo.status.value.lastDecision
            assertTrue("Expected ✅ prefix, got: $decision", decision.startsWith("✅"))
            assertTrue(
                "Expected Spot Testnet fallback copy, got: $decision",
                decision.contains("Ví Ảo Spot Testnet — Key hiện tại chưa hỗ trợ Spot")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun binanceMainnet_2015PermissionError_neverFallsBackToPaperAndSurfacesErrorExplicitly() = runBlocking {
        val exchangeInfoBody = buildExchangeInfoJson(Triple("ETHUSDT", "0.001", "5"))
        val permDeniedBody = """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action"}"""
        val spotAccountBody = """{"balances":[{"asset":"USDT","free":"10000.0","locked":"0.0"}]}"""
        val mainnetOrderCalls = AtomicInteger(0)

        val stack = buildPipelineStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/api/v3/account") -> jsonResponse(req, 200, spotAccountBody)
                    path.endsWith("/fapi/v2/balance") -> jsonResponse(req, 401, permDeniedBody)
                    path.endsWith("/fapi/v2/positionRisk") -> jsonResponse(req, 401, permDeniedBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 401, permDeniedBody)
                    path.endsWith("/fapi/v1/order") -> {
                        mainnetOrderCalls.incrementAndGet()
                        jsonResponse(req, 401, permDeniedBody)
                    }
                    else -> throw IOException("Offline test path: $path")
                }
            }
        )
        try {
            stack.vault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials(
                    apiKey = "MAINNET_DUMMY_KEY_9999",
                    apiSecret = "MAINNET_DUMMY_SECRET_9999"
                )
            )
            val switchRes = stack.marketRepo.switchEnvironment(AccountEnv.MAINNET)
            assertTrue("Switching to MAINNET session must succeed", switchRes.isSuccess)
            assertEquals(AccountEnv.MAINNET, stack.marketRepo.session.value.env)
            assertEquals(10_000.0, stack.portfolioRepo.accountSummary.value.walletBalance, 1e-6)

            assertTrue(stack.autoBotRepo.saveConfig(AutoBotConfig(), enable = true).isSuccess)

            val ethCandidate = buildCandidate(
                symbol = "ETH/USDT",
                side = TradeSide.LONG,
                price = 3_200.0,
                sl = 3_120.0,
                tp1 = 3_280.0,
                tp2 = 3_360.0,
                tp3 = 3_440.0,
                score = 72,
                winProb = 77,
                autoRank = 90.0
            )
            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(ethCandidate))
            assertTrue(evalRes.isSuccess)
            assertEquals("Expected exact 1 mocked MAINNET /fapi/v1/order call", 1, mainnetOrderCalls.get())

            // CRITICAL real-money safety invariant: NEVER paper fallback on MAINNET!
            assertTrue("MAINNET must NEVER open paper fallback positions", stack.portfolioRepo.positions.value.isEmpty())
            val status = stack.autoBotRepo.status.value
            assertEquals(0, status.openPositionsCount)
            assertTrue("lastDecision must start with ❌, got: ${status.lastDecision}", status.lastDecision.startsWith("❌"))
            assertTrue("lastDecision must surface -2015, got: ${status.lastDecision}", status.lastDecision.contains("-2015"))
            assertFalse(
                "lastDecision must NEVER falsely claim 'AutoBot chọn mở'",
                status.lastDecision.contains("AutoBot chọn mở")
            )

            val cand = status.topCandidates.single()
            assertFalse("Failed MAINNET candidate must be marked eligible=false", cand.eligible)
            assertTrue("Candidate skipReason must start with ❌, got: ${cand.skipReason}", cand.skipReason.startsWith("❌"))
            assertTrue("Candidate skipReason must expose -2015, got: ${cand.skipReason}", cand.skipReason.contains("-2015"))
        } finally {
            stack.close()
        }
    }

    @Test
    fun binanceLotSizeQuantization_exactStepSizeAndMinNotionalEnforcement() = runBlocking {
        // 1. Direct unit tests for quantizeQuantity across BTC, ETH, SOL, DOGE, PEPE & sub-minQty
        val (btcQty, btcStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 0.023456,
            stepSize = BigDecimal("0.001"),
            minQty = BigDecimal("0.001")
        )
        assertEquals(0.023, btcQty, 1e-12)
        assertEquals("0.023", btcStr)

        val (ethQty, ethStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 1.2349,
            stepSize = BigDecimal("0.001"),
            minQty = BigDecimal("0.001")
        )
        assertEquals(1.234, ethQty, 1e-12)
        assertEquals("1.234", ethStr)

        val (solQty, solStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 15.987,
            stepSize = BigDecimal("0.01"),
            minQty = BigDecimal("0.01")
        )
        assertEquals(15.98, solQty, 1e-12)
        assertEquals("15.98", solStr)

        val (dogeQty, dogeStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 1234.567,
            stepSize = BigDecimal("1"),
            minQty = BigDecimal("1")
        )
        assertEquals(1234.0, dogeQty, 1e-12)
        assertEquals("1234", dogeStr)

        val (pepeQty, pepeStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 987654.99,
            stepSize = BigDecimal("1"),
            minQty = BigDecimal("1")
        )
        assertEquals(987654.0, pepeQty, 1e-12)
        assertEquals("987654", pepeStr)

        val (subMinQty, subMinStr) = BinanceExchangeStrategy.quantizeQuantity(
            rawAmount = 0.0005,
            stepSize = BigDecimal("0.001"),
            minQty = BigDecimal("0.001")
        )
        assertEquals(0.0, subMinQty, 1e-12)
        assertEquals("0", subMinStr)

        // 2. End-to-end executeOrder() query capture & pre-flight minNotional validation
        val exchangeInfoBody = buildExchangeInfoJson(
            Triple("DOGEUSDT", "1", "5"),
            Triple("BTCUSDT", "0.001", "5")
        )
        val capturedOrderQueries = CopyOnWriteArrayList<String>()

        val stack = buildPipelineStack(
            interceptor = Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoBody)
                    path.endsWith("/fapi/v1/leverage") -> jsonResponse(req, 200, """{"leverage":5}""")
                    path.endsWith("/fapi/v1/order") -> {
                        capturedOrderQueries.add(req.url.encodedQuery.orEmpty())
                        jsonResponse(req, 200, """{"orderId":998877}""")
                    }
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val creds = PlatformCredentials(apiKey = "TEST_KEY_1234", apiSecret = "TEST_SECRET_5678")

            val dogeRes = stack.binanceStrategy.executeOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "DOGE/USDT",
                side = TradeSide.LONG,
                amount = 1234.567,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                livePrice = 0.25,
                isClose = false
            )
            assertTrue("DOGE order must succeed", dogeRes.isSuccess)
            assertEquals(1, capturedOrderQueries.size)
            val dogeQuery = capturedOrderQueries[0]
            assertTrue("Expected symbol=DOGEUSDT in query: $dogeQuery", dogeQuery.contains("symbol=DOGEUSDT"))
            assertTrue("Expected exact integer quantity=1234 in query: $dogeQuery", dogeQuery.contains("quantity=1234&"))

            val btcRes = stack.binanceStrategy.executeOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "BTC/USDT",
                side = TradeSide.SHORT,
                amount = 0.023456,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                livePrice = 90_000.0,
                isClose = false
            )
            assertTrue("BTC order must succeed", btcRes.isSuccess)
            assertEquals(2, capturedOrderQueries.size)
            val btcQuery = capturedOrderQueries[1]
            assertTrue("Expected symbol=BTCUSDT in query: $btcQuery", btcQuery.contains("symbol=BTCUSDT"))
            assertTrue("Expected exact quantity=0.023 in query: $btcQuery", btcQuery.contains("quantity=0.023&"))

            // 3. Notional below minNotional ($5) MUST fail with ValidationError BEFORE hitting /fapi/v1/order
            val tinyNotionalRes = stack.binanceStrategy.executeOrder(
                env = AccountEnv.TESTNET,
                creds = creds,
                symbol = "DOGE/USDT",
                side = TradeSide.LONG,
                amount = 10.9, // quantizes to 10 DOGE * $0.25 = $2.50 < $5 minNotional
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                livePrice = 0.25,
                isClose = false
            )
            assertTrue("Sub-minNotional order must fail", tinyNotionalRes.isFailure)
            assertTrue(
                "Expected AppError.ValidationError, got: ${tinyNotionalRes.errorOrNull()}",
                tinyNotionalRes.errorOrNull() is AppError.ValidationError
            )
            assertEquals(
                "Sub-minNotional validation must block BEFORE sending HTTP /fapi/v1/order",
                2,
                capturedOrderQueries.size
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun winProbabilityAndConfluenceScoreAlignment_defaultAndDiagnosticSkipReason() = runBlocking {
        // 1. Default AutoBotConfig alignment invariants
        val defaultCfg = AutoBotConfig()
        assertEquals(55, defaultCfg.minConfluenceScore)
        assertEquals(68, defaultCfg.minWinProbability)
        assertEquals(68, AutoTraderEngine.winProbabilityForScore(55))
        assertTrue(
            "scoreForWinProbability(68) must be 54 or 55",
            AutoTraderEngine.scoreForWinProbability(68) in 54..55
        )

        val stack = buildPipelineStack(
            interceptor = Interceptor { throw IOException("Offline paper mode") }
        )
        try {
            // 2. Candidate with score=58, winProb=70% (> default 55 & 68%) MUST qualify & open under default config
            assertTrue(stack.autoBotRepo.saveConfig(AutoBotConfig(), enable = true).isSuccess)
            val qualifyingRec = buildCandidate(
                symbol = "SOL/USDT",
                side = TradeSide.LONG,
                price = 200.0,
                sl = 192.0,
                tp1 = 208.0,
                tp2 = 216.0,
                tp3 = 224.0,
                score = 58,
                winProb = 70,
                autoRank = 82.0
            )
            val openEval = stack.autoBotRepo.evaluateCycle(listOf(qualifyingRec))
            assertTrue(openEval.isSuccess)
            assertEquals("Score 58 / Win 70% must open under default config", 1, stack.portfolioRepo.positions.value.size)
            assertTrue(stack.autoBotRepo.status.value.lastDecision.startsWith("✅"))
            assertTrue(stack.autoBotRepo.status.value.topCandidates.single().eligible)

            // 3. Explicit stricter config (minConfluenceScore=62, minWinProbability=68) rejects score=59, winProb=70%
            //    with diagnostic skipReason mentioning BOTH "59 < 62" AND "70%"
            val strictCfg = AutoBotConfig(minConfluenceScore = 62, minWinProbability = 68)
            val borderlineRec = buildCandidate(
                symbol = "AVAX/USDT",
                side = TradeSide.LONG,
                price = 40.0,
                sl = 38.0,
                tp1 = 42.0,
                tp2 = 44.0,
                tp3 = 46.0,
                score = 59,
                winProb = 70,
                autoRank = 80.0
            )
            val strictEval = stack.autoTraderEngine.evaluate(
                scannerResults = listOf(borderlineRec),
                openPositions = emptyList(),
                config = strictCfg,
                platform = TradingPlatform.BINANCE,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0,
                limitsProvider = { sym, ref -> stack.marketRepo.getMarketLimits(sym, ref, MarketMode.FUTURES) },
                autoEnabled = true
            )
            assertTrue("Score 59 < 62 must be rejected", strictEval.ordersToOpen.isEmpty())
            val cand = strictEval.topCandidates.single()
            assertFalse(cand.eligible)
            assertTrue("skipReason must contain '59 < 62', got: ${cand.skipReason}", cand.skipReason.contains("59 < 62"))
            assertTrue("skipReason must contain '70%', got: ${cand.skipReason}", cand.skipReason.contains("70%"))
        } finally {
            stack.close()
        }
    }

    @Test
    fun scannerSelectSymbolDoesNotCancelScan_andEnableEvaluatesCachedResultsImmediately() = runBlocking {
        val btcCandles = buildNonOverextendedBullCandles(count = 120, basePrice = 90_000.0)
        val ethCandles = buildNonOverextendedBullCandles(count = 120, basePrice = 3_200.0)
        val scanEnteredLatch = CompletableDeferred<Unit>()
        val releaseScanLatch = CompletableDeferred<Unit>()
        val scanCompletedCount = AtomicInteger(0)

        val mockStrategy = object : ExchangeStrategy {
            override val platform: TradingPlatform = TradingPlatform.BINANCE

            override suspend fun fetchCandles(
                symbol: String,
                timeframe: String,
                limit: Int,
                marketMode: MarketMode
            ): AppResult<List<Candle>> {
                if (symbol.equals("BTC/USDT", ignoreCase = true)) {
                    scanEnteredLatch.complete(Unit)
                    releaseScanLatch.await()
                    return AppResult.Success(btcCandles)
                }
                if (symbol.equals("ETH/USDT", ignoreCase = true)) {
                    return AppResult.Success(ethCandles)
                }
                return AppResult.Failure(AppError.NetworkError(technicalMessage = "Symbol not mocked: $symbol"))
            }

            override suspend fun fetchAllTickers(marketMode: MarketMode): AppResult<List<MarketPairTicker>> =
                AppResult.Success(
                    listOf(
                        MarketPairTicker("BTC/USDT", btcCandles.last().close, 2.5, btcCandles.last().high, btcCandles.last().low, 5_000_000_000.0, "USDT", 1, "Bluechip"),
                        MarketPairTicker("ETH/USDT", ethCandles.last().close, 3.1, ethCandles.last().high, ethCandles.last().low, 2_500_000_000.0, "USDT", 1, "Bluechip")
                    )
                )

            override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> =
                AppResult.Success(if (symbol.startsWith("ETH")) ethCandles.last().close else btcCandles.last().close)

            override fun getMarketLimits(symbol: String, refPrice: Double, marketMode: MarketMode): MarketLimits =
                MarketLimits(
                    minAmount = 0.001,
                    minCost = 5.0,
                    contractSize = 1.0,
                    valuePerPoint = 1.0,
                    marginPerUnit = refPrice,
                    isLotUnit = false
                )

            override fun getAvailableSymbols(): List<String> = listOf("BTC/USDT", "ETH/USDT")

            override suspend fun fetchWalletAssets(
                env: AccountEnv,
                creds: PlatformCredentials,
                fallbackBalance: Double
            ): AppResult<Pair<Double, List<WalletAsset>>> =
                AppResult.Success(fallbackBalance to listOf(WalletAsset("USDT", fallbackBalance, 0.0, fallbackBalance)))

            override suspend fun fetchOpenPositions(
                env: AccountEnv,
                creds: PlatformCredentials
            ): AppResult<List<PositionItem>> = AppResult.Success(emptyList())

            override suspend fun verifyCredentials(
                env: AccountEnv,
                creds: PlatformCredentials
            ): AppResult<Pair<String, Double?>> = AppResult.Success("OK" to 10_000.0)

            override suspend fun executeOrder(
                env: AccountEnv,
                creds: PlatformCredentials,
                symbol: String,
                side: TradeSide,
                amount: Double,
                marketMode: MarketMode,
                leverage: Int,
                livePrice: Double,
                isClose: Boolean
            ): AppResult<String> = AppResult.Success("PAPER_MOCK_$symbol")
        }

        val stack = buildPipelineStack(
            interceptor = Interceptor { throw IOException("Offline test") },
            dispatchers = MultiThreadDispatchers(),
            customBinanceStrategy = mockStrategy
        )
        try {
            // Restrict scan universe strictly to BTC/USDT & ETH/USDT while keeping AutoBot disabled
            assertTrue(
                stack.autoBotRepo.saveConfig(
                    AutoBotConfig(
                        maxPositions = 2,
                        maxCoins = 2,
                        allowedSymbols = listOf("BTC/USDT", "ETH/USDT")
                    ),
                    enable = false
                ).isSuccess
            )
            stack.marketRepo.onScanCompleted = { scanned ->
                scanCompletedCount.incrementAndGet()
                stack.autoBotRepo.evaluateCycle(scanned)
            }

            // Launch scanMarket in background, wait until BTC/USDT analysis is in-flight,
            // then invoke selectSymbol("ETH/USDT") mid-scan!
            val scanDeferred = async(Dispatchers.Default) {
                stack.marketRepo.scanMarket(walletOnly = false)
            }
            withTimeout(5_000L) { scanEnteredLatch.await() }

            val selectRes = stack.marketRepo.selectSymbol("ETH/USDT")
            assertTrue("selectSymbol('ETH/USDT') must succeed during scan", selectRes.isSuccess)
            assertEquals("ETH/USDT", stack.marketRepo.session.value.activeSymbol)

            // Let the in-flight scan complete
            releaseScanLatch.complete(Unit)
            val scanRes = withTimeout(5_000L) { scanDeferred.await() }

            assertTrue("In-flight scan must NOT be cancelled by selectSymbol", scanRes.isSuccess)
            val cachedResults = stack.marketRepo.scannerResults.value
            assertEquals(
                "Both BTC/USDT and ETH/USDT must populate scannerResults despite mid-scan selectSymbol",
                2,
                cachedResults.size
            )
            assertEquals("onScanCompleted callback must fire once", 1, scanCompletedCount.get())
            assertTrue(
                "AutoBot is still OFF during initial scan, so 0 positions opened yet",
                stack.portfolioRepo.positions.value.isEmpty()
            )
            assertTrue(
                "Deterministic bull candles must score >= 55 & winProb >= 68 without overextension: $cachedResults",
                cachedResults.all { it.confluenceScore >= 55 && it.winProbability >= 68 && !it.isOverextended }
            )

            // Now enable AutoBot and immediately evaluate cached scannerResults
            val enableRes = stack.autoBotRepo.saveConfig(stack.autoBotRepo.status.value.config, enable = true)
            assertTrue(enableRes.isSuccess)
            val immediateEval = stack.autoBotRepo.evaluateCycle(stack.marketRepo.scannerResults.value)
            assertTrue(immediateEval.isSuccess)

            assertEquals(
                "Enabling AutoBot & evaluating cached scannerResults must immediately open both positions",
                2,
                stack.portfolioRepo.positions.value.size
            )
            assertEquals(2, stack.autoBotRepo.status.value.openPositionsCount)
            assertTrue(
                "Expected ✅ decision after immediate evaluation, got: ${stack.autoBotRepo.status.value.lastDecision}",
                stack.autoBotRepo.status.value.lastDecision.startsWith("✅")
            )
        } finally {
            stack.close()
        }
    }

    @Test
    fun mt5DemoEndToEnd_autoBotOpensLotPositionsAccurately() = runBlocking {
        val stack = buildPipelineStack(
            interceptor = Interceptor { throw IOException("Offline MT5 demo mode") }
        )
        try {
            val switchRes = stack.marketRepo.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET)
            assertTrue(switchRes.isSuccess)
            assertEquals(TradingPlatform.MT5, stack.marketRepo.session.value.platform)
            assertEquals(AccountEnv.TESTNET, stack.marketRepo.session.value.env)
            assertEquals(10_000.0, stack.portfolioRepo.accountSummary.value.walletBalance, 1e-6)
            assertEquals("USD", stack.portfolioRepo.accountSummary.value.quoteCurrency)

            val cfg = AutoBotConfig()
            assertTrue(stack.autoBotRepo.saveConfig(cfg, enable = true).isSuccess)

            val xauRec = buildCandidate(
                symbol = "XAU/USD",
                side = TradeSide.LONG,
                price = 2_650.0,
                sl = 2_620.0,
                tp1 = 2_680.0,
                tp2 = 2_710.0,
                tp3 = 2_740.0,
                score = 74,
                winProb = 78,
                autoRank = 92.0
            )
            val eurRec = buildCandidate(
                symbol = "EUR/USD",
                side = TradeSide.LONG,
                price = 1.0850,
                sl = 1.0800,
                tp1 = 1.0900,
                tp2 = 1.0950,
                tp3 = 1.1000,
                score = 72,
                winProb = 77,
                autoRank = 88.0
            )

            // Compute expected Dual-Cap Lot sizes & margins before running AutoBot
            val sess = stack.marketRepo.session.value
            val xauLimits = stack.marketRepo.getMarketLimits("XAU/USD", 2_650.0, sess.marketMode)
            val (expectedXauLots, expectedXauMargin) = AutoTraderEngine.computeDualCapAmount(
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0,
                entryPrice = 2_650.0,
                stopLoss = 2_620.0,
                leverage = sess.leverage,
                marketMode = sess.marketMode,
                limits = xauLimits,
                riskPerTradePct = cfg.riskPerTradePct,
                capitalPerTradePct = cfg.capitalPerTradePct
            )
            val eurLimits = stack.marketRepo.getMarketLimits("EUR/USD", 1.0850, sess.marketMode)
            val (expectedEurLots, expectedEurMargin) = AutoTraderEngine.computeDualCapAmount(
                totalEquityUsd = 10_000.0,
                availableBalanceUsd = 10_000.0 - expectedXauMargin,
                entryPrice = 1.0850,
                stopLoss = 1.0800,
                leverage = sess.leverage,
                marketMode = sess.marketMode,
                limits = eurLimits,
                riskPerTradePct = cfg.riskPerTradePct,
                capitalPerTradePct = cfg.capitalPerTradePct
            )

            val evalRes = stack.autoBotRepo.evaluateCycle(listOf(xauRec, eurRec))
            assertTrue(evalRes.isSuccess)

            val positions = stack.portfolioRepo.positions.value
            assertEquals("Both XAU/USD and EUR/USD MT5 Lot positions must open", 2, positions.size)
            assertTrue("All MT5 positions must have isLotUnit=true", positions.all { it.isLotUnit })

            val xauPos = positions.firstOrNull { it.symbol == "XAU/USD" }
            val eurPos = positions.firstOrNull { it.symbol == "EUR/USD" }
            assertNotNull("Expected XAU/USD open position", xauPos)
            assertNotNull("Expected EUR/USD open position", eurPos)

            assertEquals(expectedXauLots, xauPos!!.amount, 1e-6)
            assertEquals(expectedXauMargin, xauPos.marginUsed, 1e-4)
            assertEquals(expectedEurLots, eurPos!!.amount, 1e-6)
            assertEquals(expectedEurMargin, eurPos.marginUsed, 1e-4)

            val expectedTotalMargin = expectedXauMargin + expectedEurMargin
            val expectedAvail = 10_000.0 - expectedTotalMargin
            val summary = stack.portfolioRepo.accountSummary.value
            assertEquals(expectedTotalMargin, summary.marginUsed, 1e-4)
            assertEquals(expectedAvail, summary.availableBalance, 1e-4)

            val status = stack.autoBotRepo.status.value
            assertEquals(2, status.openPositionsCount)
            assertTrue("Expected ✅ lastDecision on MT5 Demo, got: ${status.lastDecision}", status.lastDecision.startsWith("✅"))
        } finally {
            stack.close()
        }
    }
}
