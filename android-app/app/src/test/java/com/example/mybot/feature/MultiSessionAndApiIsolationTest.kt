package com.example.mybot.feature

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.StopLossHistoryEntry
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.MiniTickerTick
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.PersistedBotState
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.trade.presentation.TradeUiEvent
import com.example.mybot.feature.trade.presentation.TradeViewModel
import com.example.mybot.feature.wallet.presentation.WalletUiEvent
import com.example.mybot.feature.wallet.presentation.WalletViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive 100% offline JUnit 4 unit & integration test suite for v5.4
 * Multi-Session Background Supervision & API-Key SHA-256 Scope Isolation.
 *
 * Covers:
 *  1. `AccountScopeKey` deterministic SHA-256 hashing, sanitization & zero raw-secret persistence
 *  2. `BotStateStore` multi-account file isolation & safe 1-time legacy migration
 *  3. Foreground/background session switching (`BINANCE TESTNET <-> MAINNET`, `BINANCE <-> MT5`)
 *  4. Live background SL/TP & Auto-BE supervision (`monitorBackgroundSessionsPrices` + Binance WS piggyback)
 *  5. Live background Structure Trailing SL (`monitorBackgroundSessionsTrailingStops`) + exchange `STOP_MARKET` sync
 *  6. Cold-start app relaunch hydrating both active and background sessions from disk
 *  7. Full `API A -> API B -> API A` round-trip isolation & recovery on the same `(BINANCE, MAINNET)` (Choice A1)
 *  8. `clearCredentials` isolation & round-trip recovery + background credential replacement
 *  9. Choice A3 real-money safety: AutoBot disables on switch while background positions stay supervised
 * 10. Mid-flight `syncWalletAndLivePositions` concurrency/race safety during API key replacement
 * 11. `UiExtensions.formatBackgroundSessionsBannerText` + `TradeViewModel` / `WalletViewModel` quick-switch flows
 */
class MultiSessionAndApiIsolationTest {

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

    private data class CapturedCall(
        val method: String,
        val host: String,
        val path: String,
        val params: Map<String, String>,
        val apiKeyHeader: String
    )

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

    private fun buildExchangeInfoJson(
        rawSymbol: String = "BTCUSDT",
        tickSize: String = "0.10",
        stepSize: String = "0.001",
        minNotional: String = "5"
    ): String = """
        {
          "symbols": [
            {
              "symbol": "$rawSymbol",
              "filters": [
                {"filterType": "PRICE_FILTER", "minPrice": "$tickSize", "maxPrice": "10000000", "tickSize": "$tickSize"},
                {"filterType": "LOT_SIZE", "minQty": "$stepSize", "stepSize": "$stepSize"},
                {"filterType": "MARKET_LOT_SIZE", "minQty": "$stepSize", "stepSize": "$stepSize"},
                {"filterType": "MIN_NOTIONAL", "notional": "$minNotional"}
              ]
            }
          ]
        }
    """.trimIndent()

    /**
     * Generates deterministic Binance-format OHLCV klines array JSON trending upward smoothly
     * from [startPrice] to [endPrice] so real `DefaultAnalysisEngine.enrichCandles` produces
     * stable ATR, bullish Supertrend, and confirmed swing structure.
     */
    private fun buildTrendingKlinesJson(
        count: Int = 70,
        startPrice: Double = 87_500.0,
        endPrice: Double = 92_200.0,
        barRange: Double = 260.0
    ): String {
        val baseTs = 1_700_000_000_000L
        val stepMs = 4L * 3_600_000L
        val sb = StringBuilder("[")
        for (i in 0 until count) {
            val frac = if (count <= 1) 1.0 else i.toDouble() / (count - 1).toDouble()
            val close = startPrice + (endPrice - startPrice) * frac
            val open = (close - 45.0).coerceAtLeast(1.0)
            val high = close + barRange * 0.45
            val low = (open - barRange * 0.45).coerceAtLeast(1.0)
            val openTs = baseTs + i * stepMs
            val closeTs = openTs + stepMs - 1L
            if (i > 0) sb.append(',')
            sb.append(
                String.format(
                    Locale.US,
                    "[%d,\"%.2f\",\"%.2f\",\"%.2f\",\"%.2f\",\"120.5\",%d,\"10000000\",500,\"75.0\",\"6200000\",\"0\"]",
                    openTs, open, high, low, close, closeTs
                )
            )
        }
        sb.append(']')
        return sb.toString()
    }

    private fun buildOfflineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(250, TimeUnit.MILLISECONDS)
            .readTimeout(250, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()

    /**
     * Fast offline client that cleanly handles public market endpoints (`/klines`, `/ticker/24hr`,
     * `/ticker/price`, `/exchangeInfo`, Yahoo Finance) without ever touching the internet.
     */
    private fun buildSimpleOfflineClient(
        btcPrice: AtomicReference<Double> = AtomicReference(90_000.0),
        xauPrice: AtomicReference<Double> = AtomicReference(2_650.0),
        extraHandler: ((Request) -> Response?)? = null
    ): OkHttpClient = buildOfflineClient { chain ->
        val req = chain.request()
        extraHandler?.invoke(req)?.let { return@buildOfflineClient it }
        val path = req.url.encodedPath
        when {
            path.endsWith("/fapi/v1/exchangeInfo") || path.endsWith("/api/v3/exchangeInfo") ->
                jsonResponse(req, 200, buildExchangeInfoJson())
            path.endsWith("/fapi/v1/klines") || path.endsWith("/api/v3/klines") -> {
                val p = btcPrice.get()
                jsonResponse(req, 200, buildTrendingKlinesJson(startPrice = p * 0.96, endPrice = p))
            }
            path.endsWith("/fapi/v1/ticker/price") || path.endsWith("/api/v3/ticker/price") -> {
                val sym = req.url.queryParameter("symbol").orEmpty()
                val px = if (sym.contains("ETH")) 3_000.0 else btcPrice.get()
                jsonResponse(req, 200, """{"symbol":"$sym","price":"$px"}""")
            }
            path.endsWith("/fapi/v1/ticker/24hr") || path.endsWith("/api/v3/ticker/24hr") -> {
                val p = btcPrice.get()
                jsonResponse(
                    req,
                    200,
                    """[{"symbol":"BTCUSDT","lastPrice":"$p","priceChangePercent":"2.5","highPrice":"${p * 1.02}","lowPrice":"${p * 0.98}","quoteVolume":"500000000"}]"""
                )
            }
            path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
            req.url.host.contains("yahoo", ignoreCase = true) -> {
                val p = xauPrice.get()
                jsonResponse(
                    req,
                    200,
                    """{"chart":{"result":[{"meta":{"regularMarketPrice":$p},"timestamp":[1700000000,1700014400],"indicators":{"quote":[{"open":[$p,$p],"high":[${p + 5},${p + 5}],"low":[${p - 5},${p - 5}],"close":[$p,$p],"volume":[1000,1000]}]}}]}}"""
                )
            }
            else -> jsonResponse(req, 200, "[]")
        }
    }

    private fun createContainer(
        tempDir: File,
        httpClient: OkHttpClient,
        dispatchers: DispatcherProvider = UnconfinedDispatchers()
    ): AppContainer = AppContainer(
        appContext = null,
        stateDirOverride = tempDir,
        isDebugBuild = false,
        dispatchers = dispatchers,
        httpClient = httpClient
    )

    private fun makeSamplePosition(
        id: String = "pos_1",
        symbol: String = "BTC/USDT",
        side: TradeSide = TradeSide.LONG,
        entryPrice: Double = 90_000.0,
        stopLoss: Double = 88_000.0,
        initialStopLoss: Double = 87_500.0,
        tp1Price: Double = 92_000.0,
        takeProfit: Double = 95_000.0,
        tp3Price: Double = 98_000.0,
        syncedFromExchange: Boolean = false,
        exchangeStopOrderId: String = "",
        slHistory: List<StopLossHistoryEntry> = listOf(
            StopLossHistoryEntry(
                timestampMs = 1_700_000_000_000L,
                timeText = "01/01 00:00:00",
                oldStopLoss = 0.0,
                newStopLoss = initialStopLoss,
                triggerPrice = entryPrice,
                stageLabel = "SL Khởi Tạo",
                reasonVi = "Mức cắt lỗ ban đầu khi mở vị thế",
                residualRiskUsd = 125.0,
                isRiskReductionOnly = true
            ),
            StopLossHistoryEntry(
                timestampMs = 1_700_000_060_000L,
                timeText = "01/01 00:01:00",
                oldStopLoss = initialStopLoss,
                newStopLoss = stopLoss,
                triggerPrice = 91_000.0,
                stageLabel = "Sửa SL Thủ Công",
                reasonVi = "Người dùng cập nhật Stop-Loss thủ công",
                residualRiskUsd = 100.0,
                isRiskReductionOnly = true
            )
        )
    ): PositionItem = PositionItem(
        id = id,
        symbol = symbol,
        side = side,
        marketMode = MarketMode.FUTURES,
        leverage = 5,
        amount = 0.05,
        entryPrice = entryPrice,
        markPrice = entryPrice,
        liqPrice = 75_000.0,
        stopLoss = stopLoss,
        initialStopLoss = initialStopLoss,
        tp1Price = tp1Price,
        takeProfit = takeProfit,
        tp3Price = tp3Price,
        marginUsed = 900.0,
        notionalValue = 4_500.0,
        contractSize = 1.0,
        valuePerPoint = 1.0,
        quoteCurrency = "USDT",
        isLotUnit = false,
        breakevenActivated = false,
        trailingActivated = false,
        entryOrderId = "ORD_$id",
        entryTime = "01/01 00:00:00",
        entryTimestampMs = System.currentTimeMillis() - 30_000L,
        syncedFromExchange = syncedFromExchange,
        entryTimeframe = "4h",
        exchangeStopOrderId = exchangeStopOrderId,
        slHistory = slHistory
    )

    private fun shiftPositionTimestampsPastAntiSpike(
        container: AppContainer,
        platform: TradingPlatform,
        env: AccountEnv
    ) {
        val creds = container.settingsRepository.loadCredentials(platform, env)
        val accountId = AccountScopeKey.resolveAccountId(platform, env, creds)
        container.botStateStore.updateState(platform, env, accountId) { prev ->
            prev.copy(
                positions = prev.positions.map { it.copy(entryTimestampMs = it.entryTimestampMs - 20_000L) }
            )
        }
        container.portfolioRepository.loadSession(platform, env)
    }

    // ============================================================================================
    // 1. AccountScopeKey Deterministic SHA-256 & Privacy
    // ============================================================================================

    @Test
    fun accountScopeKey_deterministicSha256_isolationAndZeroRawSecretLeak() {
        val rawApiKeyA = "BINANCE_REAL_API_KEY_ALPHA_987654321"
        val rawApiSecretA = "SUPER_TOP_SECRET_ALPHA_DO_NOT_WRITE_TO_DISK"
        val rawApiKeyB = "BINANCE_REAL_API_KEY_BETA_123456789"

        val credsA1 = PlatformCredentials(apiKey = rawApiKeyA, apiSecret = rawApiSecretA)
        val credsA2 = PlatformCredentials(apiKey = "  $rawApiKeyA  ", apiSecret = "DIFFERENT_SECRET_IGNORED_FOR_HASH")
        val credsB = PlatformCredentials(apiKey = rawApiKeyB, apiSecret = "SECRET_B")
        val blankCreds = PlatformCredentials(apiKey = "   ", apiSecret = "SECRET_IGNORED")

        val hashA1 = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA1)
        val hashA2 = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA2)
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)
        val hashATestnet = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA1)
        val hashMt5CloudA = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = "meta-acc-111", mt5ApiToken = "META_SECRET_TOKEN_111")
        )
        val hashMt5CloudB = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5AccountId = "meta-acc-222", mt5ApiToken = "META_SECRET_TOKEN_222")
        )
        val hashBlank = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, blankCreds)

        val hashRegex = Regex("^acc_[0-9a-f]{12}$")
        assertTrue("Expected acc_<12hex>, got $hashA1", hashRegex.matches(hashA1))
        assertTrue("Expected acc_<12hex> for MT5 Cloud A, got $hashMt5CloudA", hashRegex.matches(hashMt5CloudA))
        assertEquals("Identical API key (trimmed) must always resolve identical hash", hashA1, hashA2)
        assertNotEquals("Distinct API keys must yield distinct hashes", hashA1, hashB)
        assertNotEquals("Same API key on TESTNET vs MAINNET must yield distinct hashes", hashA1, hashATestnet)
        assertNotEquals("Distinct MT5 MetaApi accounts must yield distinct hashes", hashMt5CloudA, hashMt5CloudB)
        assertNotEquals("BINANCE vs MT5 Cloud hashes must be distinct", hashA1, hashMt5CloudA)
        assertFalse("MT5 accountId must never leak raw token", hashMt5CloudA.contains("META_SECRET_TOKEN"))
        assertEquals("Blank API key must resolve to default_demo", AccountScopeKey.DEFAULT_ACCOUNT_ID, hashBlank)

        // MT5 Demo vs Live vs different logins/bridges
        val mt5EmptyDemo = AccountScopeKey.resolveAccountId(TradingPlatform.MT5, AccountEnv.TESTNET, PlatformCredentials())
        val mt5ServerOnlyDemo = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.TESTNET,
            PlatformCredentials(mt5Server = "MetaQuotes-Demo")
        )
        val mt5LoginDemo = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.TESTNET,
            PlatformCredentials(mt5Server = "MetaQuotes-Demo", mt5Login = "112233")
        )
        val mt5Live = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5Server = "MetaQuotes-Live", mt5Login = "112233", mt5BridgeUrl = "http://127.0.0.1:5000")
        )
        val mt5LiveOtherLogin = AccountScopeKey.resolveAccountId(
            TradingPlatform.MT5,
            AccountEnv.MAINNET,
            PlatformCredentials(mt5Server = "MetaQuotes-Live", mt5Login = "998877", mt5BridgeUrl = "http://127.0.0.1:5000")
        )
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, mt5EmptyDemo)
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, mt5ServerOnlyDemo)
        assertTrue(hashRegex.matches(mt5LoginDemo))
        assertTrue(hashRegex.matches(mt5Live))
        assertNotEquals("MT5 Demo vs MT5 Live must be distinct", mt5LoginDemo, mt5Live)
        assertNotEquals("Distinct MT5 logins must be distinct", mt5Live, mt5LiveOtherLogin)

        // Sanitization strips path traversal and caps length
        assertEquals(AccountScopeKey.DEFAULT_ACCOUNT_ID, AccountScopeKey.sanitizeAccountId("   "))
        assertEquals("etcpasswd", AccountScopeKey.sanitizeAccountId("../etc/passwd"))
        assertTrue(AccountScopeKey.sanitizeAccountId("a".repeat(80)).length <= 32)

        // Privacy invariant: raw API key and secret NEVER appear in filename OR persisted JSON
        val tempDir = Files.createTempDirectory("mybot_v54_privacy").toFile()
        try {
            val store = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
            val stateFile = store.stateFileFor(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA1)
            assertEquals("bot_state_binance_mainnet_${hashA1}.json", stateFile.name)
            assertFalse("Filename must NEVER contain raw API key", stateFile.name.contains(rawApiKeyA, ignoreCase = true))
            assertFalse("Filename must NEVER contain raw API secret", stateFile.name.contains(rawApiSecretA, ignoreCase = true))

            store.saveState(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.MAINNET,
                state = PersistedBotState(
                    walletBalance = 1234.56,
                    positions = listOf(makeSamplePosition()),
                    autoBotConfig = AutoBotConfig(allocatedCapitalUsd = 250.0)
                ),
                accountId = hashA1
            )
            val rawJson = stateFile.readText(Charsets.UTF_8)
            assertFalse("Saved JSON must NEVER contain raw API key", rawJson.contains(rawApiKeyA))
            assertFalse("Saved JSON must NEVER contain raw API secret", rawJson.contains(rawApiSecretA))
            assertEquals("MT5 • DEMO", AccountScopeKey(TradingPlatform.MT5, AccountEnv.TESTNET).shortLabel())
            assertEquals("BINANCE • MAINNET", AccountScopeKey(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA1).shortLabel())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 2. BotStateStore Multi-Account File Isolation + Safe 1-Time Legacy Migration
    // ============================================================================================

    @Test
    fun botStateStore_multiAccountFileIsolation_onSamePlatformAndEnv() {
        val tempDir = Files.createTempDirectory("mybot_v54_isolation").toFile()
        try {
            val logger = DefaultAppLogger(isDebugBuild = false)
            val store = BotStateStore(tempDir, logger)

            for (env in listOf(AccountEnv.MAINNET, AccountEnv.TESTNET)) {
                val idDemo = AccountScopeKey.DEFAULT_ACCOUNT_ID
                val idA = AccountScopeKey.resolveAccountId(
                    TradingPlatform.BINANCE,
                    env,
                    PlatformCredentials("KEY_A_${env.id}", "SEC_A")
                )
                val idB = AccountScopeKey.resolveAccountId(
                    TradingPlatform.BINANCE,
                    env,
                    PlatformCredentials("KEY_B_${env.id}", "SEC_B")
                )

                val posDemo = makeSamplePosition(
                    id = "pos_demo_${env.id}",
                    symbol = "SOL/USDT",
                    entryPrice = 150.0,
                    stopLoss = 142.0,
                    initialStopLoss = 140.0,
                    tp1Price = 160.0,
                    takeProfit = 170.0,
                    tp3Price = 185.0
                )
                val posA = makeSamplePosition(
                    id = "pos_a_${env.id}",
                    symbol = "BTC/USDT",
                    entryPrice = 90_000.0,
                    stopLoss = 89_100.0,
                    initialStopLoss = 88_000.0,
                    tp1Price = 92_000.0,
                    takeProfit = 95_000.0,
                    tp3Price = 99_000.0,
                    syncedFromExchange = true,
                    exchangeStopOrderId = "STOP_A_1"
                )
                val posB = makeSamplePosition(
                    id = "pos_b_${env.id}",
                    symbol = "ETH/USDT",
                    side = TradeSide.SHORT,
                    entryPrice = 3_200.0,
                    stopLoss = 3_260.0,
                    initialStopLoss = 3_300.0,
                    tp1Price = 3_100.0,
                    takeProfit = 3_000.0,
                    tp3Price = 2_900.0,
                    syncedFromExchange = true,
                    exchangeStopOrderId = "STOP_B_2"
                )
                val histA = TradeHistoryItem(
                    id = "hist_a_${env.id}",
                    symbol = "BTC/USDT",
                    side = TradeSide.LONG,
                    marketMode = MarketMode.FUTURES,
                    leverage = 5,
                    amount = 0.02,
                    marginUsed = 360.0,
                    entryPrice = 89_000.0,
                    exitPrice = 91_000.0,
                    pnlUsd = 40.0,
                    roePct = 11.11,
                    balanceAfter = 2_040.0,
                    quoteCurrency = "USDT",
                    isLotUnit = false,
                    entryTime = "01/01 00:00:00",
                    closeTime = "01/01 01:00:00",
                    reason = "TP Hit",
                    slHistory = posA.slHistory
                )

                store.saveState(
                    TradingPlatform.BINANCE,
                    env,
                    PersistedBotState(
                        walletBalance = 10_000.0,
                        positions = listOf(posDemo),
                        autoBotConfig = AutoBotConfig(allocatedCapitalUsd = 50.0, maxPositions = 1)
                    ),
                    accountId = idDemo
                )
                store.saveState(
                    TradingPlatform.BINANCE,
                    env,
                    PersistedBotState(
                        walletBalance = 2_040.0,
                        realizedPnlTotal = 40.0,
                        positions = listOf(posA),
                        history = listOf(histA),
                        autoBotConfig = AutoBotConfig(allocatedCapitalUsd = 300.0, maxPositions = 3)
                    ),
                    accountId = idA
                )
                store.saveState(
                    TradingPlatform.BINANCE,
                    env,
                    PersistedBotState(
                        walletBalance = 750.0,
                        realizedPnlTotal = -25.0,
                        positions = listOf(posB),
                        history = emptyList(),
                        autoBotConfig = AutoBotConfig(allocatedCapitalUsd = 150.0, maxPositions = 2)
                    ),
                    accountId = idB
                )

                // Reload with a brand-new BotStateStore instance to prove full disk independence
                val reader = BotStateStore(tempDir, logger)
                val rDemo = reader.loadState(TradingPlatform.BINANCE, env, idDemo)
                val rA = reader.loadState(TradingPlatform.BINANCE, env, idA)
                val rB = reader.loadState(TradingPlatform.BINANCE, env, idB)

                assertEquals("SOL/USDT", rDemo.positions.single().symbol)
                assertEquals(10_000.0, rDemo.walletBalance, 1e-6)
                assertEquals(50.0, rDemo.autoBotConfig.allocatedCapitalUsd, 1e-6)

                assertEquals("BTC/USDT", rA.positions.single().symbol)
                assertEquals(2, rA.positions.single().slHistory.size)
                assertEquals(88_000.0, rA.positions.single().initialStopLoss, 1e-6)
                assertEquals(92_000.0, rA.positions.single().tp1Price, 1e-6)
                assertEquals(99_000.0, rA.positions.single().tp3Price, 1e-6)
                assertEquals("STOP_A_1", rA.positions.single().exchangeStopOrderId)
                assertEquals(1, rA.history.size)
                assertEquals(2_040.0, rA.walletBalance, 1e-6)
                assertEquals(300.0, rA.autoBotConfig.allocatedCapitalUsd, 1e-6)

                assertEquals("ETH/USDT", rB.positions.single().symbol)
                assertEquals(TradeSide.SHORT, rB.positions.single().side)
                assertEquals(3_300.0, rB.positions.single().initialStopLoss, 1e-6)
                assertEquals(3_100.0, rB.positions.single().tp1Price, 1e-6)
                assertEquals(2_900.0, rB.positions.single().tp3Price, 1e-6)
                assertEquals(0, rB.history.size)
                assertEquals(750.0, rB.walletBalance, 1e-6)
                assertEquals(150.0, rB.autoBotConfig.allocatedCapitalUsd, 1e-6)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun botStateStore_oneTimeLegacyMigration_claimsOnceForApiA_neverLeaksToApiB_andProtectsPureDemoTestnet() {
        val tempDir = Files.createTempDirectory("mybot_v54_migration").toFile()
        try {
            val logger = DefaultAppLogger(isDebugBuild = false)
            val store = BotStateStore(tempDir, logger)

            // Part A: Legacy MAINNET bot_state_binance_mainnet.json migrates ONCE to API A, NEVER to API B or C
            val legacyMainnetPos = makeSamplePosition(
                id = "legacy_mainnet_1",
                symbol = "BTC/USDT",
                entryPrice = 90_000.0,
                stopLoss = 88_500.0,
                initialStopLoss = 87_500.0,
                tp1Price = 92_000.0,
                takeProfit = 95_000.0,
                tp3Price = 99_000.0,
                syncedFromExchange = true,
                exchangeStopOrderId = "LEGACY_STOP_1"
            )
            store.saveState(
                platform = TradingPlatform.BINANCE,
                env = AccountEnv.MAINNET,
                state = PersistedBotState(
                    walletBalance = 3_400.0,
                    realizedPnlTotal = 120.0,
                    positions = listOf(legacyMainnetPos),
                    autoBotConfig = AutoBotConfig(allocatedCapitalUsd = 400.0, maxPositions = 4),
                    autoTrading = true
                ),
                accountId = AccountScopeKey.DEFAULT_ACCOUNT_ID
            )

            val idA = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("LEGACY_OWNER_A", "SEC_A")
            )
            val idB = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("SECOND_ACCOUNT_B", "SEC_B")
            )
            val idC = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("THIRD_ACCOUNT_C", "SEC_C")
            )

            val migratedA = store.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, idA)
            assertEquals("API A must receive 1 migrated legacy position", 1, migratedA.positions.size)
            assertEquals("legacy_mainnet_1", migratedA.positions.single().id)
            assertEquals(2, migratedA.positions.single().slHistory.size)
            assertEquals(3_400.0, migratedA.walletBalance, 1e-6)
            assertEquals(400.0, migratedA.autoBotConfig.allocatedCapitalUsd, 1e-6)
            assertFalse("Cold-start safety must keep autoTrading=false", migratedA.autoTrading)
            assertTrue(store.hasStateFile(TradingPlatform.BINANCE, AccountEnv.MAINNET, idA))

            // Legacy file must be stamped with claimedByAccountId = idA
            val legacyJson = JSONObject(
                store.stateFileFor(TradingPlatform.BINANCE, AccountEnv.MAINNET, AccountScopeKey.DEFAULT_ACCOUNT_ID)
                    .readText(Charsets.UTF_8)
            )
            assertEquals(idA, legacyJson.optString("claimedByAccountId"))

            // Subsequent API B MUST start cleanly empty (never inheriting API A's legacy positions)
            val stateB = store.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, idB)
            assertTrue("API B must NOT inherit API A's migrated legacy positions", stateB.positions.isEmpty())
            assertEquals(0.0, stateB.walletBalance, 1e-6)
            assertEquals(0.0, stateB.autoBotConfig.allocatedCapitalUsd, 1e-6)

            // Even after saving default_demo again, claimedByAccountId is preserved so API C also starts empty
            store.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PersistedBotState(walletBalance = 0.0),
                AccountScopeKey.DEFAULT_ACCOUNT_ID
            )
            val stateC = store.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, idC)
            assertTrue("API C must NOT re-claim already migrated legacy file", stateC.positions.isEmpty())

            // Part B: Pure-Demo TESTNET (syncedFromExchange == false) is NEVER stolen when Testnet API key is added
            val pureDemoPos = makeSamplePosition(
                id = "demo_paper_1",
                symbol = "ETH/USDT",
                syncedFromExchange = false
            )
            store.saveState(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PersistedBotState(walletBalance = 9_650.0, positions = listOf(pureDemoPos)),
                AccountScopeKey.DEFAULT_ACCOUNT_ID
            )
            val testnetApiId = AccountScopeKey.resolveAccountId(
                TradingPlatform.BINANCE,
                AccountEnv.TESTNET,
                PlatformCredentials("TESTNET_API_KEY_1", "TESTNET_API_SEC_1")
            )
            val testnetApiState = store.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, testnetApiId)
            assertTrue("Pure-Demo Testnet position MUST NOT be stolen by Testnet API key", testnetApiState.positions.isEmpty())
            assertEquals(10_000.0, testnetApiState.walletBalance, 1e-6)
            assertFalse(store.hasStateFile(TradingPlatform.BINANCE, AccountEnv.TESTNET, testnetApiId))

            val pureDemoReloaded = store.loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, AccountScopeKey.DEFAULT_ACCOUNT_ID)
            assertEquals(1, pureDemoReloaded.positions.size)
            assertEquals("demo_paper_1", pureDemoReloaded.positions.single().id)

            // Part C: Exchange-synced TESTNET legacy (syncedFromExchange == true) DOES migrate once to first MT5 Demo account
            val syncedTestnetPos = makeSamplePosition(
                id = "synced_testnet_1",
                symbol = "XAU/USD",
                syncedFromExchange = true
            )
            store.saveState(
                TradingPlatform.MT5,
                AccountEnv.TESTNET,
                PersistedBotState(walletBalance = 4_200.0, positions = listOf(syncedTestnetPos)),
                AccountScopeKey.DEFAULT_ACCOUNT_ID
            )
            val mt5ApiA = AccountScopeKey.resolveAccountId(
                TradingPlatform.MT5,
                AccountEnv.TESTNET,
                PlatformCredentials(mt5Login = "550001", mt5Server = "Exness-MT5Trial7")
            )
            val mt5ApiB = AccountScopeKey.resolveAccountId(
                TradingPlatform.MT5,
                AccountEnv.TESTNET,
                PlatformCredentials(mt5Login = "550002", mt5Server = "Exness-MT5Trial7")
            )
            assertEquals(1, store.loadState(TradingPlatform.MT5, AccountEnv.TESTNET, mt5ApiA).positions.size)
            assertTrue(store.loadState(TradingPlatform.MT5, AccountEnv.TESTNET, mt5ApiB).positions.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 3. Switch BINANCE TESTNET <-> BINANCE MAINNET Preserves Positions + Background Summary
    // ============================================================================================

    @Test
    fun switchBinanceTestnetToMainnetAndBack_preservesPositionsSlHistoryAndEmitsBackgroundSummary() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_env_switch").toFile()
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        try {
            assertEquals(TradingPlatform.BINANCE, container.marketRepository.session.value.platform)
            assertEquals(AccountEnv.TESTNET, container.marketRepository.session.value.env)

            val openRes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 96_000.0,
                priceOverride = 90_000.0,
                reason = "Testnet BTC LONG",
                symbolOverride = "BTC/USDT",
                tp1Override = 92_000.0,
                tp3Override = 99_000.0
            )
            assertTrue("Expected openPosition Success, got $openRes", openRes.isSuccess)
            val openedId = container.portfolioRepository.positions.value.single().id

            // Edit SL to create 2nd slHistory entry
            assertTrue(
                container.portfolioRepository.updatePositionTpSl(openedId, newSl = 88_800.0, newTp = 96_000.0).isSuccess
            )
            val beforeSwitch = container.portfolioRepository.positions.value.single()
            assertEquals(2, beforeSwitch.slHistory.size)
            assertEquals(88_000.0, beforeSwitch.initialStopLoss, 1e-6)
            assertEquals(88_800.0, beforeSwitch.stopLoss, 1e-6)

            // Switch to BINANCE MAINNET -> foreground is clean/empty, backgroundSessions emits BINANCE • TESTNET
            val swMain = container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            assertTrue(swMain.isSuccess)
            assertEquals(AccountEnv.MAINNET, container.marketRepository.session.value.env)
            assertTrue("Mainnet foreground must be cleanly empty", container.portfolioRepository.positions.value.isEmpty())

            val bgList = container.portfolioRepository.backgroundSessions.value
            assertEquals("Expected exactly 1 background session", 1, bgList.size)
            val bg = bgList.single()
            assertEquals(TradingPlatform.BINANCE, bg.platform)
            assertEquals(AccountEnv.TESTNET, bg.env)
            assertEquals("BINANCE • TESTNET", bg.label)
            assertEquals(1, bg.openPositionsCount)
            assertEquals("BTC", bg.symbolsPreview)

            // Switch back to BINANCE TESTNET -> BTC/USDT LONG intact with full slHistory/SL/TP
            val swBack = container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(swBack.isSuccess)
            assertTrue("No background sessions remain once back on Testnet", container.portfolioRepository.backgroundSessions.value.isEmpty())

            val restored = container.portfolioRepository.positions.value.single()
            assertEquals("BTC/USDT", restored.symbol)
            assertEquals(TradeSide.LONG, restored.side)
            assertEquals(88_000.0, restored.initialStopLoss, 1e-6)
            assertEquals(88_800.0, restored.stopLoss, 1e-6)
            assertEquals(92_000.0, restored.tp1Price, 1e-6)
            assertEquals(96_000.0, restored.takeProfit, 1e-6)
            assertEquals(99_000.0, restored.tp3Price, 1e-6)
            assertEquals(2, restored.slHistory.size)
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 4. Switch Across Multiple Sessions (BINANCE TESTNET <-> MT5 DEMO <-> BINANCE MAINNET)
    // ============================================================================================

    @Test
    fun switchAcrossThreeSessions_tracksBothBackgroundSessionsWithoutDataLoss() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_multi_platform").toFile()
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        try {
            // 1. Open BTC/USDT on BINANCE TESTNET
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )

            // 2. Switch to MT5 DEMO & open XAU/USD
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertEquals(TradingPlatform.MT5, container.marketRepository.session.value.platform)
            assertEquals(AccountEnv.TESTNET, container.marketRepository.session.value.env)
            assertTrue(container.portfolioRepository.positions.value.isEmpty())
            assertEquals(1, container.portfolioRepository.backgroundSessions.value.size)

            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 2_620.0,
                    takeProfit = 2_720.0,
                    priceOverride = 2_650.0,
                    symbolOverride = "XAU/USD"
                ).isSuccess
            )
            assertEquals("XAU/USD", container.portfolioRepository.positions.value.single().symbol)

            // 3. Switch to BINANCE MAINNET -> backgroundSessions lists BOTH BINANCE • TESTNET and MT5 • DEMO
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertTrue(container.portfolioRepository.positions.value.isEmpty())

            val bg = container.portfolioRepository.backgroundSessions.value
            assertEquals("Expected 2 active background sessions", 2, bg.size)
            assertEquals("Expected 2 open positions total in background", 2, bg.sumOf { it.openPositionsCount })
            assertEquals(setOf("BINANCE • TESTNET", "MT5 • DEMO"), bg.map { it.label }.toSet())
            assertEquals("BTC", bg.first { it.platform == TradingPlatform.BINANCE }.symbolsPreview)
            assertEquals("XAU", bg.first { it.platform == TradingPlatform.MT5 }.symbolsPreview)

            // 4. Return to MT5 DEMO & BINANCE TESTNET to confirm zero data loss on either
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertEquals("XAU/USD", container.portfolioRepository.positions.value.single().symbol)
            assertEquals(listOf("BINANCE • TESTNET"), container.portfolioRepository.backgroundSessions.value.map { it.label })

            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
            assertEquals("BTC/USDT", container.portfolioRepository.positions.value.single().symbol)
            assertEquals(listOf("MT5 • DEMO"), container.portfolioRepository.backgroundSessions.value.map { it.label })
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 5. Live Background SL/TP & Auto-BE Execution (monitorBackgroundSessionsPrices + WS Piggyback)
    // ============================================================================================

    @Test
    fun backgroundSessionPriceMonitor_executesAutoBeAndTpCloseWhileForegroundMt5Untouched() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_bg_sltp").toFile()
        val liveBtcRef = AtomicReference(90_000.0)
        val liveXauRef = AtomicReference(2_650.0)
        val client = buildSimpleOfflineClient(btcPrice = liveBtcRef, xauPrice = liveXauRef)
        val container = createContainer(tempDir, client)
        val navEvents = CopyOnWriteArrayList<AppNavCommand>()
        val navJob = container.applicationScope.launch {
            container.navigationBus.commands.collect { navEvents.add(it) }
        }
        try {
            // Open BTC/USDT LONG on BINANCE TESTNET with TP1=92_000, TP2=95_000, SL=88_000
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 95_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT",
                    tp1Override = 92_000.0,
                    tp3Override = 98_000.0
                ).isSuccess
            )
            shiftPositionTimestampsPastAntiSpike(container, TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // Switch foreground to MT5 DEMO & open XAU/USD LONG
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 2_620.0,
                    takeProfit = 2_720.0,
                    priceOverride = 2_650.0,
                    symbolOverride = "XAU/USD"
                ).isSuccess
            )
            val mt5BalanceBefore = container.portfolioRepository.accountSummary.value.walletBalance
            val mt5PosBefore = container.portfolioRepository.positions.value.single()
            navEvents.clear()

            // Step 1: Price hits TP1 (92_500) via strategy REST fallback (shared map only has MT5)
            liveBtcRef.set(92_500.0)
            val beMessages = container.portfolioRepository.monitorBackgroundSessionsPrices(
                mapOf(TradingPlatform.MT5 to mapOf("XAU/USD" to 2_655.0))
            )
            assertTrue(
                "Expected [BINANCE • TESTNET] Auto-BE message, got $beMessages",
                beMessages.any { it.contains("[BINANCE • TESTNET]") && it.contains("Auto-BE") }
            )
            assertTrue(
                "Expected [BINANCE • TESTNET] Snackbar on NavigationBus",
                navEvents.any { it is AppNavCommand.ShowSnackbar && it.message.contains("[BINANCE • TESTNET]") && it.message.contains("Auto-BE") }
            )

            // Verify persisted BINANCE TESTNET file has BE SL = 90_000 & slHistory.size == 2
            val persistedAfterBe = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            val bgPosAfterBe = persistedAfterBe.positions.single()
            assertEquals(90_000.0, bgPosAfterBe.stopLoss, 1e-6)
            assertTrue(bgPosAfterBe.breakevenActivated)
            assertEquals(2, bgPosAfterBe.slHistory.size)

            // Foreground MT5 DEMO must be 100% untouched
            assertEquals(mt5PosBefore.id, container.portfolioRepository.positions.value.single().id)
            assertEquals(2_620.0, container.portfolioRepository.positions.value.single().stopLoss, 1e-6)
            assertEquals(mt5BalanceBefore, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)

            // Step 2: Price hits TP2 (95_500) -> background position closes, settles PnL, and drops from backgroundSessions
            liveBtcRef.set(95_500.0)
            val closeMessages = container.portfolioRepository.monitorBackgroundSessionsPrices(
                mapOf(TradingPlatform.BINANCE to mapOf("BTC/USDT" to 95_500.0))
            )
            assertTrue(
                "Expected [BINANCE • TESTNET] close message, got $closeMessages",
                closeMessages.any { it.contains("[BINANCE • TESTNET]") && it.contains("BTC/USDT") }
            )
            assertTrue(
                "BINANCE TESTNET must be removed from backgroundSessions after closing",
                container.portfolioRepository.backgroundSessions.value.isEmpty()
            )

            val persistedAfterClose = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(persistedAfterClose.positions.isEmpty())
            assertEquals(1, persistedAfterClose.history.size)
            assertTrue(
                "Expected positive settled PnL on BINANCE TESTNET (+275 USD), got balance=${persistedAfterClose.walletBalance}",
                persistedAfterClose.walletBalance > 10_200.0
            )
            assertEquals(2, persistedAfterClose.history.single().slHistory.size)

            // Foreground MT5 DEMO still completely untouched
            assertEquals(1, container.portfolioRepository.positions.value.size)
            assertEquals("XAU/USD", container.portfolioRepository.positions.value.single().symbol)
            assertEquals(mt5BalanceBefore, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
        } finally {
            navJob.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun binanceWsPiggyback_onLivePricesUpdated_executesBackgroundAutoBeAndSlCloseOnSiblingBinanceEnv() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_ws_piggyback").toFile()
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        val navEvents = CopyOnWriteArrayList<AppNavCommand>()
        val navJob = container.applicationScope.launch {
            container.navigationBus.commands.collect { navEvents.add(it) }
        }
        try {
            // Open BTC/USDT LONG on BINANCE TESTNET
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT",
                    tp1Override = 92_000.0
                ).isSuccess
            )
            shiftPositionTimestampsPastAntiSpike(container, TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // Switch foreground to BINANCE MAINNET (same platform, sibling env!)
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertTrue(container.portfolioRepository.positions.value.isEmpty())
            assertEquals(1, container.portfolioRepository.backgroundSessions.value.size)
            navEvents.clear()

            // Feed Binance WS tick hitting TP1 (92_100) via foreground onLivePricesUpdated -> piggybacks to Testnet!
            val beMsgs = container.portfolioRepository.onLivePricesUpdated(mapOf("BTC/USDT" to 92_100.0))
            assertTrue(
                "Binance WS piggyback must fire [BINANCE • TESTNET] Auto-BE, got $beMsgs",
                beMsgs.any { it.contains("[BINANCE • TESTNET]") && it.contains("Auto-BE") }
            )
            assertTrue(
                navEvents.any { it is AppNavCommand.ShowSnackbar && it.message.contains("[BINANCE • TESTNET]") }
            )
            val afterBe = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertEquals(90_000.0, afterBe.positions.single().stopLoss, 1e-6)
            assertTrue(afterBe.positions.single().breakevenActivated)
            assertTrue("Foreground Mainnet must stay empty", container.portfolioRepository.positions.value.isEmpty())

            // Feed Binance WS tick hitting new BE SL (89_950) -> closes background Testnet position cleanly!
            val slMsgs = container.portfolioRepository.onLivePricesUpdated(mapOf("BTC/USDT" to 89_950.0))
            assertTrue(
                "Binance WS piggyback must close background Testnet position on BE SL, got $slMsgs",
                slMsgs.any { it.contains("[BINANCE • TESTNET]") && it.contains("BTC/USDT") }
            )
            assertTrue(container.portfolioRepository.backgroundSessions.value.isEmpty())
            val afterSl = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(afterSl.positions.isEmpty())
            assertEquals(1, afterSl.history.size)
        } finally {
            navJob.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 6. Live Background Structure Trailing SL + Exchange STOP_MARKET Sync
    // ============================================================================================

    @Test
    fun backgroundSessionTrailingStops_ratchetsSlPersistsToApiScopedFileAndSyncsExchangeStopMarket() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_bg_trailing").toFile()
        val stopCalls = CopyOnWriteArrayList<CapturedCall>()
        val stopSeq = AtomicInteger(8_000)
        val testnetCreds = PlatformCredentials(apiKey = "BG_TRAIL_TESTNET_KEY", apiSecret = "BG_TRAIL_TESTNET_SECRET")
        val testnetAccountId = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.TESTNET, testnetCreds)

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, buildExchangeInfoJson("BTCUSDT", tickSize = "0.10"))
                path.endsWith("/fapi/v1/leverage") ->
                    jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                path.endsWith("/fapi/v2/balance") ->
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"10000.0","availableBalance":"10000.0"}]""")
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"10000.0","locked":"0.0"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/klines") ->
                    // 70 smoothly trending bullish candles ending at 92_200 -> triggers Stage 1 (+1.1R)
                    jsonResponse(req, 200, buildTrendingKlinesJson(count = 70, startPrice = 87_200.0, endPrice = 92_200.0, barRange = 240.0))
                path.endsWith("/fapi/v1/ticker/price") ->
                    jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"92200.0"}""")
                path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                    val call = captureCall(req)
                    if (call.params["type"] == "STOP_MARKET") {
                        stopCalls.add(call)
                        val id = stopSeq.incrementAndGet()
                        jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                    } else {
                        jsonResponse(req, 200, """{"orderId":50001,"status":"FILLED"}""")
                    }
                }
                path.endsWith("/fapi/v1/order") && req.method == "DELETE" -> {
                    val call = captureCall(req)
                    stopCalls.add(call)
                    jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                }
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                req.url.host.contains("yahoo", ignoreCase = true) ->
                    jsonResponse(
                        req,
                        200,
                        """{"chart":{"result":[{"meta":{"regularMarketPrice":2650.0},"timestamp":[1700000000,1700014400],"indicators":{"quote":[{"open":[2650,2650],"high":[2655,2655],"low":[2645,2645],"close":[2650,2650],"volume":[1000,1000]}]}}]}}"""
                    )
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        val navEvents = CopyOnWriteArrayList<AppNavCommand>()
        val navJob = container.applicationScope.launch {
            container.navigationBus.commands.collect { navEvents.add(it) }
        }
        try {
            // Configure Binance Testnet API & open BTC/USDT LONG (entry=90_000, sl=88_000, tp1=93_500 so Stage 1 trails via candles)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE,
                    AccountEnv.TESTNET,
                    testnetCreds,
                    activate = true
                ).isSuccess
            )
            val openRes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 98_000.0,
                priceOverride = 90_000.0,
                symbolOverride = "BTC/USDT",
                tp1Override = 93_500.0
            )
            assertTrue("Expected openPosition Success, got $openRes", openRes.isSuccess)
            assertEquals("8001", container.portfolioRepository.positions.value.single().exchangeStopOrderId)

            shiftPositionTimestampsPastAntiSpike(container, TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // Switch foreground to MT5 DEMO so BINANCE TESTNET moves into background supervision
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertEquals(1, container.portfolioRepository.backgroundSessions.value.size)
            assertEquals("BINANCE • TESTNET", container.portfolioRepository.backgroundSessions.value.single().label)
            navEvents.clear()

            // Feed live price 92_200 (+1.10R, below tp1=93_500 so Auto-BE doesn't preempt Structure Trailing)
            container.portfolioRepository.monitorBackgroundSessionsPrices(
                mapOf(TradingPlatform.BINANCE to mapOf("BTC/USDT" to 92_200.0))
            )

            // Run background Structure Trailing SL monitor
            val moved = container.portfolioRepository.monitorBackgroundSessionsTrailingStops()
            assertEquals("Expected 1 background trailing stop ratchet", 1, moved.size)
            val ev = moved.single()
            assertTrue(
                "Expected ratcheted SL strictly above entry (90_000), got ${ev.newStopLoss}",
                ev.newStopLoss > 90_000.0
            )
            assertTrue(
                "Background trailing SL must emit [BINANCE • TESTNET] Snackbar",
                navEvents.any { it is AppNavCommand.ShowSnackbar && it.message.contains("[BINANCE • TESTNET]") && it.message.contains("Trailing SL") }
            )

            // Verify API-scoped JSON file persisted updated SL, slHistory (size >= 2), and new exchangeStopOrderId #8002
            val persistedApi = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, testnetAccountId)
            val persistedPos = persistedApi.positions.single()
            assertEquals(ev.newStopLoss, persistedPos.stopLoss, 1e-6)
            assertEquals("8002", persistedPos.exchangeStopOrderId)
            assertTrue("Expected >= 2 slHistory entries, got ${persistedPos.slHistory.size}", persistedPos.slHistory.size >= 2)

            // Default demo file must remain completely empty (zero cross-pollution!)
            val persistedDemo = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, AccountScopeKey.DEFAULT_ACCOUNT_ID)
            assertTrue("default_demo file must not be polluted by API-keyed trailing SL", persistedDemo.positions.isEmpty())

            // Exchange STOP_MARKET sync must have deleted #8001 and placed #8002 using Binance Testnet's API key!
            val delCall = stopCalls.firstOrNull { it.method == "DELETE" && it.params["orderId"] == "8001" }
            val postCalls = stopCalls.filter { it.method == "POST" && it.params["type"] == "STOP_MARKET" }
            assertNotNull("Expected DELETE #8001 for background trailing replacement", delCall)
            assertEquals(testnetCreds.apiKey, delCall!!.apiKeyHeader)
            assertEquals("Expected 2 STOP_MARKET POST calls (open + bg trail)", 2, postCalls.size)
            assertEquals(testnetCreds.apiKey, postCalls.last().apiKeyHeader)
            assertTrue(postCalls.last().host.contains("testnet") || postCalls.last().host.contains("demo"))
        } finally {
            navJob.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 7. Cold-Start App Relaunch Hydrates Active + Background Sessions
    // ============================================================================================

    @Test
    fun coldStartAppRelaunch_hydratesActiveAndBackgroundSessionsFromDisk() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_coldstart").toFile()
        val client = buildSimpleOfflineClient()
        val container1 = createContainer(tempDir, client)
        try {
            // Session 1: Open BTC/USDT on BINANCE TESTNET
            assertTrue(
                container1.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            // Switch to MT5 DEMO & open XAU/USD (MT5 DEMO becomes persisted active session)
            assertTrue(container1.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertTrue(
                container1.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 2_620.0,
                    takeProfit = 2_720.0,
                    priceOverride = 2_650.0,
                    symbolOverride = "XAU/USD"
                ).isSuccess
            )
            container1.shutdown()

            // Relaunch brand-new AppContainer pointing at the SAME state directory!
            val container2 = createContainer(tempDir, client)
            try {
                assertEquals(TradingPlatform.MT5, container2.marketRepository.session.value.platform)
                assertEquals(AccountEnv.TESTNET, container2.marketRepository.session.value.env)
                assertEquals(1, container2.portfolioRepository.positions.value.size)
                assertEquals("XAU/USD", container2.portfolioRepository.positions.value.single().symbol)

                val bg = container2.portfolioRepository.backgroundSessions.value
                assertEquals("Cold start must immediately hydrate background session from disk", 1, bg.size)
                assertEquals("BINANCE • TESTNET", bg.single().label)
                assertEquals(1, bg.single().openPositionsCount)
                assertEquals("BTC", bg.single().symbolsPreview)

                // Switching to hydrated background session restores its full position immediately
                assertTrue(container2.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
                assertEquals("BTC/USDT", container2.portfolioRepository.positions.value.single().symbol)
                assertEquals(listOf("MT5 • DEMO"), container2.portfolioRepository.backgroundSessions.value.map { it.label })
            } finally {
                container2.shutdown()
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 8. Full API A -> API B -> API A Round-Trip on SAME (BINANCE, MAINNET) (User Choice A1)
    // ============================================================================================

    @Test
    fun apiKeyRotation_apiAToApiBToApiA_fullIsolationAnd100PercentRecoveryOnSamePlatformEnv() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_api_roundtrip").toFile()
        val credsA = PlatformCredentials(apiKey = "MAINNET_KEY_ACCOUNT_A_1111", apiSecret = "MAINNET_SEC_A_1111")
        val credsB = PlatformCredentials(apiKey = "MAINNET_KEY_ACCOUNT_B_2222", apiSecret = "MAINNET_SEC_B_2222")
        val hashA = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)
        assertNotEquals(hashA, hashB)

        val apiAHasLivePos = AtomicBoolean(false)
        val stopSeq = AtomicInteger(7_000)
        val callsDuringApiB = CopyOnWriteArrayList<CapturedCall>()
        val recordingForB = AtomicBoolean(false)

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val call = captureCall(req)
            if (recordingForB.get()) {
                callsDuringApiB.add(call)
            }
            val key = call.apiKeyHeader
            val path = call.path
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, buildExchangeInfoJson("BTCUSDT", tickSize = "0.10"))
                path.endsWith("/fapi/v1/leverage") ->
                    jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                path.endsWith("/fapi/v2/balance") -> {
                    val bal = if (key == credsA.apiKey) "2500.00" else "800.00"
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"$bal","availableBalance":"$bal"}]""")
                }
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.00","locked":"0.00"}]}""")
                path.endsWith("/fapi/v2/positionRisk") -> {
                    if (key == credsA.apiKey && apiAHasLivePos.get()) {
                        jsonResponse(
                            req,
                            200,
                            """[{"symbol":"BTCUSDT","positionAmt":"0.05","entryPrice":"90000.0","markPrice":"90500.0","leverage":"5","liquidationPrice":"75000.0"}]"""
                        )
                    } else {
                        jsonResponse(req, 200, "[]")
                    }
                }
                path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                    if (call.params["type"] == "STOP_MARKET") {
                        val id = stopSeq.incrementAndGet()
                        jsonResponse(req, 200, """{"orderId":$id,"status":"NEW"}""")
                    } else {
                        jsonResponse(req, 200, """{"orderId":55001,"status":"FILLED"}""")
                    }
                }
                path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                    jsonResponse(req, 200, """{"orderId":${call.params["orderId"]},"status":"CANCELED"}""")
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson(startPrice = 88_000.0, endPrice = 90_500.0))
                path.endsWith("/fapi/v1/ticker/price") ->
                    jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"90500.0"}""")
                path.endsWith("/fapi/v1/ticker/24hr") ->
                    jsonResponse(req, 200, """[{"symbol":"BTCUSDT","lastPrice":"90500.0","priceChangePercent":"1.2","highPrice":"91000","lowPrice":"89000","quoteVolume":"100000000"}]""")
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        try {
            // STEP 1: Save & activate API A on (BINANCE, MAINNET)
            val saveARes = container.settingsRepository.saveAndActivateCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                credsA,
                activate = true
            )
            assertTrue("API A activation must succeed, got $saveARes", saveARes.isSuccess)
            assertEquals(TradingPlatform.BINANCE, container.marketRepository.session.value.platform)
            assertEquals(AccountEnv.MAINNET, container.marketRepository.session.value.env)
            assertEquals(2_500.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)

            // Save custom AutoBotConfig on API A (allocatedCapitalUsd = 100.0)
            assertTrue(
                container.autoBotRepository.saveConfig(
                    AutoBotConfig(allocatedCapitalUsd = 100.0, maxPositions = 3, riskPerTradePct = 2.0),
                    enable = false
                ).isSuccess
            )

            // Open position on API A with custom TP1/TP2/TP3 and move SL to create >= 2 slHistory entries
            val openARes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 96_000.0,
                priceOverride = 90_000.0,
                symbolOverride = "BTC/USDT",
                tp1Override = 92_000.0,
                tp3Override = 99_500.0
            )
            assertTrue("API A openPosition must succeed, got $openARes", openARes.isSuccess)
            val posAId = container.portfolioRepository.positions.value.single().id
            assertTrue(container.portfolioRepository.updatePositionTpSl(posAId, newSl = 89_000.0, newTp = 96_000.0).isSuccess)
            apiAHasLivePos.set(true)
            assertTrue(container.portfolioRepository.syncWalletAndLivePositions().isSuccess)

            val posABeforeSwap = container.portfolioRepository.positions.value.single()
            assertTrue(posABeforeSwap.slHistory.size >= 2)
            assertEquals(88_000.0, posABeforeSwap.initialStopLoss, 1e-6)
            assertEquals(89_000.0, posABeforeSwap.stopLoss, 1e-6)
            assertEquals(92_000.0, posABeforeSwap.tp1Price, 1e-6)
            assertEquals(96_000.0, posABeforeSwap.takeProfit, 1e-6)
            assertEquals(99_500.0, posABeforeSwap.tp3Price, 1e-6)

            // STEP 2: Replace with API B on SAME (BINANCE, MAINNET) where API B has 0 open positions!
            val saveBRes = container.settingsRepository.saveAndActivateCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                credsB,
                activate = true
            )
            assertTrue("API B activation must succeed, got $saveBRes", saveBRes.isSuccess)

            // Assert API B is 100% clean: ZERO mixing of API A's positions, balance, or AutoBotConfig!
            assertTrue("API B foreground positions must be empty", container.portfolioRepository.positions.value.isEmpty())
            assertEquals(800.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertEquals(0.0, container.autoBotRepository.status.value.config.allocatedCapitalUsd, 1e-6)

            // Choice A1: Replaced API A MUST NOT be in backgroundSessions and MUST NOT run unauthorized background calls!
            assertTrue(
                "Choice A1: replaced API A must NOT run in backgroundSessions",
                container.portfolioRepository.backgroundSessions.value.isEmpty()
            )
            recordingForB.set(true)
            container.portfolioRepository.monitorBackgroundSessionsPrices(
                mapOf(TradingPlatform.BINANCE to mapOf("BTC/USDT" to 93_000.0))
            )
            container.portfolioRepository.monitorBackgroundSessionsTrailingStops()
            recordingForB.set(false)
            assertEquals(
                "Choice A1: ZERO exchange calls may use replaced API A credentials",
                0,
                callsDuringApiB.count { it.apiKeyHeader == credsA.apiKey }
            )

            // Verify API A's file on disk (acc_<hashA>) STILL holds 100% of API A's state completely untouched!
            val diskAWhileOnB = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA)
            assertEquals(1, diskAWhileOnB.positions.size)
            val diskPosA = diskAWhileOnB.positions.single()
            assertTrue(diskPosA.slHistory.size >= 2)
            assertEquals(88_000.0, diskPosA.initialStopLoss, 1e-6)
            assertEquals(89_000.0, diskPosA.stopLoss, 1e-6)
            assertEquals(92_000.0, diskPosA.tp1Price, 1e-6)
            assertEquals(96_000.0, diskPosA.takeProfit, 1e-6)
            assertEquals(99_500.0, diskPosA.tp3Price, 1e-6)
            assertEquals(100.0, diskAWhileOnB.autoBotConfig.allocatedCapitalUsd, 1e-6)
            assertEquals(3, diskAWhileOnB.autoBotConfig.maxPositions)

            // STEP 3: Paste API A back -> 100% of API A's position, slHistory, initialStopLoss, tp1/tp3, wallet & AutoBotConfig restored!
            val restoreARes = container.settingsRepository.saveAndActivateCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                credsA,
                activate = true
            )
            assertTrue("API A re-activation must succeed, got $restoreARes", restoreARes.isSuccess)

            assertEquals(1, container.portfolioRepository.positions.value.size)
            val restoredPosA = container.portfolioRepository.positions.value.single()
            assertEquals("BTC/USDT", restoredPosA.symbol)
            assertTrue("slHistory must survive full API A -> B -> A round-trip", restoredPosA.slHistory.size >= 2)
            assertEquals(88_000.0, restoredPosA.initialStopLoss, 1e-6)
            assertEquals(89_000.0, restoredPosA.stopLoss, 1e-6)
            assertEquals(92_000.0, restoredPosA.tp1Price, 1e-6)
            assertEquals(96_000.0, restoredPosA.takeProfit, 1e-6)
            assertEquals(99_500.0, restoredPosA.tp3Price, 1e-6)
            assertEquals(2_500.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertEquals(100.0, container.autoBotRepository.status.value.config.allocatedCapitalUsd, 1e-6)
            assertEquals(3, container.autoBotRepository.status.value.config.maxPositions)
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun apiKeyRotation_paperPositionsAlsoSurviveApiAToApiBToApiARoundTripOnTestnet() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_paper_roundtrip").toFile()
        val credsA = PlatformCredentials(apiKey = "TESTNET_PAPER_KEY_A", apiSecret = "TESTNET_PAPER_SEC_A")
        val credsB = PlatformCredentials(apiKey = "TESTNET_PAPER_KEY_B", apiSecret = "TESTNET_PAPER_SEC_B")
        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, buildExchangeInfoJson("BTCUSDT"))
                path.endsWith("/fapi/v2/balance") ->
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"10000.0","availableBalance":"10000.0"}]""")
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"10000.0","locked":"0.0"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/leverage") || path.endsWith("/fapi/v1/order") ->
                    // Spot-only testnet key (-2015) triggers Paper Futures fallback (syncedFromExchange = false)
                    jsonResponse(req, 401, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions"}""")
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        try {
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA, activate = true
                ).isSuccess
            )
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertTrue(container.portfolioRepository.positions.value.single().entryOrderId.startsWith("PAPER_FALLBACK"))

            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.TESTNET, credsB, activate = true
                ).isSuccess
            )
            assertTrue("API B must not see API A's paper position", container.portfolioRepository.positions.value.isEmpty())

            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA, activate = true
                ).isSuccess
            )
            assertEquals(1, container.portfolioRepository.positions.value.size)
            assertEquals("BTC/USDT", container.portfolioRepository.positions.value.single().symbol)
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 9. clearCredentials Isolation & Round-Trip Recovery (+ Background Credential Replacement)
    // ============================================================================================

    @Test
    fun clearCredentials_flushesApiStateSwitchesToDefaultDemoAndRecoversOnReSave() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_clear_creds").toFile()
        val credsA = PlatformCredentials(apiKey = "TESTNET_CLEAR_KEY_A", apiSecret = "TESTNET_CLEAR_SEC_A")
        val hashA = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA)
        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, buildExchangeInfoJson("BTCUSDT"))
                path.endsWith("/fapi/v1/leverage") ->
                    jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                path.endsWith("/fapi/v2/balance") ->
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"5000.0","availableBalance":"5000.0"}]""")
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"5000.0","locked":"0.0"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/order") && req.method == "POST" ->
                    jsonResponse(req, 200, """{"orderId":91001,"status":"FILLED"}""")
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        try {
            // 1. Open ETH/USDT LONG in default_demo on BINANCE TESTNET
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.5,
                    stopLoss = 2_900.0,
                    takeProfit = 3_300.0,
                    priceOverride = 3_000.0,
                    symbolOverride = "ETH/USDT"
                ).isSuccess
            )
            assertEquals("ETH/USDT", container.portfolioRepository.positions.value.single().symbol)

            // 2. Save API A on BINANCE TESTNET -> isolates away from default_demo (ETH/USDT not mixed!)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA, activate = true
                ).isSuccess
            )
            assertTrue("API A must start clean without default_demo's ETH/USDT", container.portfolioRepository.positions.value.isEmpty())
            assertTrue("default_demo on same (platform, env) must not appear in backgroundSessions", container.portfolioRepository.backgroundSessions.value.isEmpty())

            assertTrue(
                container.autoBotRepository.saveConfig(AutoBotConfig(allocatedCapitalUsd = 250.0), enable = false).isSuccess
            )
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            assertEquals("BTC/USDT", container.portfolioRepository.positions.value.single().symbol)

            // 3. Clear credentials -> flushes API A's file, switches back to default_demo (ETH/USDT restored!)
            val clearRes = container.settingsRepository.clearCredentials(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(clearRes.isSuccess)
            assertEquals(1, container.portfolioRepository.positions.value.size)
            assertEquals("ETH/USDT", container.portfolioRepository.positions.value.single().symbol)
            assertTrue("Cleared API A must NOT remain in backgroundSessions", container.portfolioRepository.backgroundSessions.value.isEmpty())
            assertEquals(0.0, container.autoBotRepository.status.value.config.allocatedCapitalUsd, 1e-6)

            // Verify API A's disk file is preserved intact
            val diskA = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET, hashA)
            assertEquals("BTC/USDT", diskA.positions.single().symbol)
            assertEquals(250.0, diskA.autoBotConfig.allocatedCapitalUsd, 1e-6)

            // 4. Re-save API A -> restores API A's BTC/USDT + AutoBotConfig(250.0) completely!
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.TESTNET, credsA, activate = true
                ).isSuccess
            )
            assertEquals(1, container.portfolioRepository.positions.value.size)
            assertEquals("BTC/USDT", container.portfolioRepository.positions.value.single().symbol)
            assertEquals(250.0, container.autoBotRepository.status.value.config.allocatedCapitalUsd, 1e-6)
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun replacingCredentialsOnBackgroundSession_evictsOldApiFromBackgroundWithoutTouchingForeground() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_bg_cred_replace").toFile()
        val credsA = PlatformCredentials(apiKey = "BG_MAINNET_KEY_A", apiSecret = "BG_MAINNET_SEC_A")
        val credsB = PlatformCredentials(apiKey = "BG_MAINNET_KEY_B", apiSecret = "BG_MAINNET_SEC_B")
        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, buildExchangeInfoJson("BTCUSDT"))
                path.endsWith("/fapi/v1/leverage") ->
                    jsonResponse(req, 200, """{"leverage":5,"symbol":"BTCUSDT"}""")
                path.endsWith("/fapi/v2/balance") ->
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"4000.0","availableBalance":"4000.0"}]""")
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.0","locked":"0.0"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/order") && req.method == "POST" ->
                    jsonResponse(req, 200, """{"orderId":92001,"status":"FILLED"}""")
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                req.url.host.contains("yahoo", ignoreCase = true) ->
                    jsonResponse(
                        req,
                        200,
                        """{"chart":{"result":[{"meta":{"regularMarketPrice":2650.0},"timestamp":[1700000000,1700014400],"indicators":{"quote":[{"open":[2650,2650],"high":[2655,2655],"low":[2645,2645],"close":[2650,2650],"volume":[1000,1000]}]}}]}}"""
                    )
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        try {
            // Open BTC/USDT on BINANCE MAINNET with API A
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA, activate = true
                ).isSuccess
            )
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT"
                ).isSuccess
            )
            // Switch foreground to MT5 DEMO -> BINANCE MAINNET (API A) runs in background
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 2_620.0,
                    takeProfit = 2_720.0,
                    priceOverride = 2_650.0,
                    symbolOverride = "XAU/USD"
                ).isSuccess
            )
            assertEquals(listOf("BINANCE • MAINNET"), container.portfolioRepository.backgroundSessions.value.map { it.label })

            // Replace BINANCE MAINNET credentials with API B WITHOUT activating (foreground stays MT5 DEMO!)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB, activate = false
                ).isSuccess
            )
            assertEquals(TradingPlatform.MT5, container.marketRepository.session.value.platform)
            assertEquals("XAU/USD", container.portfolioRepository.positions.value.single().symbol)
            assertTrue(
                "Choice A1: replaced background API A must immediately be evicted from backgroundSessions",
                container.portfolioRepository.backgroundSessions.value.isEmpty()
            )
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 10. Choice A3 Safety — AutoBot Disables on Switch While Background Positions Stay Monitored
    // ============================================================================================

    @Test
    fun choiceA3Safety_autoBotForceDisablesOnSwitch_whileBackgroundPositionsStayMonitored() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_choice_a3").toFile()
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        try {
            // Enable AutoBot on BINANCE TESTNET + open position
            assertTrue(
                container.autoBotRepository.saveConfig(
                    AutoBotConfig(maxPositions = 2, allocatedCapitalUsd = 500.0),
                    enable = true
                ).isSuccess
            )
            assertTrue("AutoBot must be enabled on Testnet", container.autoBotRepository.status.value.enabled)
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT",
                    tp1Override = 92_000.0
                ).isSuccess
            )
            shiftPositionTimestampsPastAntiSpike(container, TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // Switch to BINANCE MAINNET -> AutoBot MUST force-disable immediately!
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertFalse(
                "CRITICAL Choice A3: AutoBot MUST disable on switching to MAINNET!",
                container.autoBotRepository.status.value.enabled
            )

            // Meanwhile BINANCE TESTNET open position stays alive in backgroundSessions & executes Auto-BE!
            assertEquals(listOf("BINANCE • TESTNET"), container.portfolioRepository.backgroundSessions.value.map { it.label })
            val msgs = container.portfolioRepository.onLivePricesUpdated(mapOf("BTC/USDT" to 92_200.0))
            assertTrue(msgs.any { it.contains("[BINANCE • TESTNET]") && it.contains("Auto-BE") })
            assertFalse("AutoBot must remain disabled on MAINNET", container.autoBotRepository.status.value.enabled)

            val persistedTestnet = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            assertTrue(persistedTestnet.positions.single().breakevenActivated)
            assertEquals(90_000.0, persistedTestnet.positions.single().stopLoss, 1e-6)

            // Switching back to BINANCE TESTNET ALSO keeps AutoBot disabled until user explicitly toggles ON
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
            assertFalse(
                "AutoBot must remain OFF after switching back to TESTNET",
                container.autoBotRepository.status.value.enabled
            )
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 11. Mid-Flight syncWalletAndLivePositions Race Safety
    // ============================================================================================

    @Test
    fun midFlightSyncWalletAndLivePositions_raceWhenReplacingApiAWithApiB_neverCrossWritesSlotsOrDisk() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_sync_race").toFile()
        val credsA = PlatformCredentials(apiKey = "RACE_MAINNET_KEY_A", apiSecret = "RACE_MAINNET_SEC_A")
        val credsB = PlatformCredentials(apiKey = "RACE_MAINNET_KEY_B", apiSecret = "RACE_MAINNET_SEC_B")
        val hashA = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)

        val holdApiAPosRisk = AtomicBoolean(false)
        val apiAEnteredPosRisk = CountDownLatch(1)
        val releaseApiAPosRisk = CountDownLatch(1)

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val key = req.header("X-MBX-APIKEY").orEmpty()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v2/balance") -> {
                    val bal = if (key == credsA.apiKey) "99999.00" else "500.00"
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"$bal","availableBalance":"$bal"}]""")
                }
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.00","locked":"0.00"}]}""")
                path.endsWith("/fapi/v2/positionRisk") -> {
                    if (key == credsA.apiKey) {
                        if (holdApiAPosRisk.compareAndSet(true, false)) {
                            apiAEnteredPosRisk.countDown()
                            releaseApiAPosRisk.await(5, TimeUnit.SECONDS)
                        }
                        jsonResponse(
                            req,
                            200,
                            """[{"symbol":"ETHUSDT","positionAmt":"1.50","entryPrice":"3000.0","markPrice":"3100.0","leverage":"5","liquidationPrice":"2400.0"}]"""
                        )
                    } else {
                        jsonResponse(req, 200, "[]")
                    }
                }
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client, dispatchers = IoDispatchers())
        try {
            // Seed API A on (BINANCE, MAINNET) cleanly first
            container.credentialVault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertEquals(99_999.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)

            // Arm latch on API A's /fapi/v2/positionRisk (AFTER fetchWalletAssets has already succeeded for API A!)
            holdApiAPosRisk.set(true)
            val inFlightSyncA = async(Dispatchers.IO) {
                container.portfolioRepository.syncWalletAndLivePositions()
            }
            assertTrue("API A sync must enter /fapi/v2/positionRisk", apiAEnteredPosRisk.await(5, TimeUnit.SECONDS))

            // While API A's sync is suspended mid-flight, replace credentials with API B!
            val switchToB = container.settingsRepository.saveAndActivateCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                credsB,
                activate = true
            )
            assertTrue("Switching to API B mid-flight must succeed, got $switchToB", switchToB.isSuccess)
            assertEquals(500.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertTrue("API B must have 0 open positions", container.portfolioRepository.positions.value.isEmpty())

            // Release API A's late /fapi/v2/positionRisk response and await completion!
            releaseApiAPosRisk.countDown()
            inFlightSyncA.await()
            // Brief settle for any background coroutine launched by onCredentialsChanged
            Thread.sleep(150)

            // CRITICAL INVARIANT: API A's late response MUST NEVER pollute API B's slot, StateFlows, or disk file!
            assertEquals(
                "API B walletBalance must remain 500.0 (never overwritten by API A's 99_999.0)",
                500.0,
                container.portfolioRepository.accountSummary.value.walletBalance,
                1e-6
            )
            assertTrue(
                "API B positions must remain empty (never polluted by API A's ETH/USDT)",
                container.portfolioRepository.positions.value.isEmpty()
            )
            assertTrue(
                "Replaced API A must NOT sneak into backgroundSessions",
                container.portfolioRepository.backgroundSessions.value.isEmpty()
            )

            val diskB = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashB)
            assertEquals(500.0, diskB.walletBalance, 1e-6)
            assertTrue("API B disk file must remain completely empty", diskB.positions.isEmpty())

            val diskA = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA)
            assertEquals("API A disk file must keep its own state isolated", 99_999.0, diskA.walletBalance, 1e-6)
        } finally {
            releaseApiAPosRisk.countDown()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun midFlightSyncWallet_holdingFetchWalletAssets_neverCrossWritesApiBWhenSwapped() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_wallet_race").toFile()
        val credsA = PlatformCredentials(apiKey = "WALLET_RACE_KEY_A", apiSecret = "WALLET_RACE_SEC_A")
        val credsB = PlatformCredentials(apiKey = "WALLET_RACE_KEY_B", apiSecret = "WALLET_RACE_SEC_B")
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)

        val holdApiABalance = AtomicBoolean(false)
        val enteredApiABalance = CountDownLatch(1)
        val releaseApiABalance = CountDownLatch(1)

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val key = req.header("X-MBX-APIKEY").orEmpty()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v2/balance") -> {
                    if (key == credsA.apiKey && holdApiABalance.compareAndSet(true, false)) {
                        enteredApiABalance.countDown()
                        releaseApiABalance.await(5, TimeUnit.SECONDS)
                    }
                    val bal = if (key == credsA.apiKey) "88888.00" else "333.00"
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"$bal","availableBalance":"$bal"}]""")
                }
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.00","locked":"0.00"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client, dispatchers = IoDispatchers())
        try {
            container.credentialVault.saveCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)

            holdApiABalance.set(true)
            val syncAJob = async(Dispatchers.IO) { container.portfolioRepository.syncWalletAndLivePositions() }
            assertTrue(enteredApiABalance.await(5, TimeUnit.SECONDS))

            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB, activate = true
                ).isSuccess
            )

            releaseApiABalance.countDown()
            syncAJob.await()
            Thread.sleep(150)

            assertEquals(333.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            val diskB = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashB)
            assertEquals(333.0, diskB.walletBalance, 1e-6)
        } finally {
            releaseApiABalance.countDown()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // ============================================================================================
    // 12. UI Formatting Helper & ViewModel SwitchBackgroundSession Flow
    // ============================================================================================

    @Test
    fun uiExtensions_formatBackgroundSessionsBannerText_handles0_1_2_and4SessionsWithTruncation() {
        assertEquals("", UiExtensions.formatBackgroundSessionsBannerText(emptyList()))

        val s1 = BackgroundSessionSummary(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.TESTNET,
            openPositionsCount = 2,
            unrealizedPnlUsd = 45.5,
            symbolsPreview = "BTC, ETH"
        )
        assertEquals(
            "🔄 Còn 2 lệnh đang chạy nền (BINANCE • TESTNET: 2) — Chạm để xem ▸",
            UiExtensions.formatBackgroundSessionsBannerText(listOf(s1))
        )

        val s2 = BackgroundSessionSummary(
            platform = TradingPlatform.MT5,
            env = AccountEnv.TESTNET,
            openPositionsCount = 1,
            unrealizedPnlUsd = -12.0,
            symbolsPreview = "XAU"
        )
        assertEquals(
            "🔄 Còn 3 lệnh đang chạy nền (BINANCE • TESTNET: 2, MT5 • DEMO: 1) — Chạm để xem ▸",
            UiExtensions.formatBackgroundSessionsBannerText(listOf(s1, s2))
        )

        val s3 = BackgroundSessionSummary(
            platform = TradingPlatform.BINANCE,
            env = AccountEnv.MAINNET,
            openPositionsCount = 1,
            symbolsPreview = "SOL"
        )
        val s4 = BackgroundSessionSummary(
            platform = TradingPlatform.MT5,
            env = AccountEnv.MAINNET,
            openPositionsCount = 3,
            symbolsPreview = "XAU, EUR, GBP"
        )
        assertEquals(
            "🔄 Còn 7 lệnh đang chạy nền (BINANCE • TESTNET: 2, MT5 • DEMO: 1, +2 phiên) — Chạm để xem ▸",
            UiExtensions.formatBackgroundSessionsBannerText(listOf(s1, s2, s3, s4))
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tradeViewModel_andWalletViewModel_exposeBackgroundSessionsAndHandleSwitchBackgroundSessionEvent() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("mybot_v54_vm_bg").toFile()
        val vmCollectScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        try {
            val tradeVm = TradeViewModel(
                marketRepository = container.marketRepository,
                portfolioRepository = container.portfolioRepository,
                autoBotRepository = container.autoBotRepository,
                featureFlags = FeatureFlags(),
                navigationBus = container.navigationBus,
                selectTradingSettingsUseCase = container.selectTradingSettingsUseCase,
                placeManualOrderUseCase = container.placeManualOrderUseCase,
                manageTradePositionUseCase = container.manageTradePositionUseCase,
                resolveTradeChartSymbolUseCase = container.resolveTradeChartSymbolUseCase,
                logger = container.logger
            )
            val walletVm = WalletViewModel(
                marketRepository = container.marketRepository,
                portfolioRepository = container.portfolioRepository,
                navigationBus = container.navigationBus,
                syncWalletUseCase = container.syncWalletUseCase,
                resetDemoWalletUseCase = container.resetDemoWalletUseCase,
                moveSlToBreakevenUseCase = container.moveSlToBreakevenUseCase,
                updatePositionTpSlUseCase = container.updatePositionTpSlUseCase,
                closePositionUseCase = container.closePositionUseCase,
                closeAllPositionsUseCase = container.closeAllPositionsUseCase,
                logger = container.logger
            )
            val tradeJob = vmCollectScope.launch { tradeVm.uiState.collect {} }
            val walletJob = vmCollectScope.launch { walletVm.uiState.collect {} }
            try {
                // Open BTC/USDT on BINANCE TESTNET, then switch to MT5 DEMO
                assertTrue(
                    container.portfolioRepository.openPosition(
                        side = TradeSide.LONG,
                        amount = 0.05,
                        stopLoss = 88_000.0,
                        takeProfit = 96_000.0,
                        priceOverride = 90_000.0,
                        symbolOverride = "BTC/USDT"
                    ).isSuccess
                )
                assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)

                // Both ViewModels expose backgroundSessions cleanly
                assertEquals(1, tradeVm.uiState.value.backgroundSessions.size)
                assertEquals("BINANCE • TESTNET", tradeVm.uiState.value.backgroundSessions.single().label)
                assertEquals(1, walletVm.uiState.value.backgroundSessions.size)
                assertEquals("BINANCE • TESTNET", walletVm.uiState.value.backgroundSessions.single().label)

                // Open XAU/USD on MT5 DEMO, then fire TradeUiEvent.SwitchBackgroundSession -> BINANCE TESTNET
                assertTrue(
                    container.portfolioRepository.openPosition(
                        side = TradeSide.LONG,
                        amount = 0.05,
                        stopLoss = 2_620.0,
                        takeProfit = 2_720.0,
                        priceOverride = 2_650.0,
                        symbolOverride = "XAU/USD"
                    ).isSuccess
                )
                tradeVm.onEvent(TradeUiEvent.SwitchBackgroundSession(TradingPlatform.BINANCE, AccountEnv.TESTNET))
                assertEquals(TradingPlatform.BINANCE, tradeVm.uiState.value.platform)
                assertEquals(AccountEnv.TESTNET, tradeVm.uiState.value.env)
                assertEquals("BTC/USDT", tradeVm.uiState.value.positions.single().symbol)
                assertEquals(listOf("MT5 • DEMO"), tradeVm.uiState.value.backgroundSessions.map { it.label })

                // Fire WalletUiEvent.SwitchBackgroundSession -> MT5 DEMO
                walletVm.onEvent(WalletUiEvent.SwitchBackgroundSession(TradingPlatform.MT5, AccountEnv.TESTNET))
                assertEquals(TradingPlatform.MT5, walletVm.uiState.value.platform)
                assertEquals(AccountEnv.TESTNET, walletVm.uiState.value.env)
                assertEquals("XAU/USD", walletVm.uiState.value.positions.single().symbol)
                assertEquals(listOf("BINANCE • TESTNET"), walletVm.uiState.value.backgroundSessions.map { it.label })
            } finally {
                tradeJob.cancel()
                walletJob.cancel()
            }
        } finally {
            vmCollectScope.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
            Dispatchers.resetMain()
        }
    }

    // ============================================================================================
    // 13. Targeted Regression Tests (v5.4 Adversarial Audit Fixes)
    // ============================================================================================

    @Test
    fun apiKeyRotation_preservesPerAccountMarketSettingsWithoutBleed_andAvoidsDuplicateSync() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_market_bleed_reg").toFile()
        val credsA = PlatformCredentials(apiKey = "BLEED_MAINNET_KEY_A", apiSecret = "BLEED_MAINNET_SEC_A")
        val credsB = PlatformCredentials(apiKey = "BLEED_MAINNET_KEY_B", apiSecret = "BLEED_MAINNET_SEC_B")
        val hashA = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)

        val balanceCallsByKey = HashMap<String, AtomicInteger>().apply {
            put(credsA.apiKey, AtomicInteger(0))
            put(credsB.apiKey, AtomicInteger(0))
        }
        val posRiskCallsByKey = HashMap<String, AtomicInteger>().apply {
            put(credsA.apiKey, AtomicInteger(0))
            put(credsB.apiKey, AtomicInteger(0))
        }

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val key = req.header("X-MBX-APIKEY").orEmpty()
            val path = req.url.encodedPath
            when {
                path.endsWith("/fapi/v2/balance") -> {
                    balanceCallsByKey[key]?.incrementAndGet()
                    val bal = if (key == credsA.apiKey) "3200.00" else "1400.00"
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"$bal","availableBalance":"$bal"}]""")
                }
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.00","locked":"0.00"}]}""")
                path.endsWith("/fapi/v2/positionRisk") -> {
                    posRiskCallsByKey[key]?.incrementAndGet()
                    jsonResponse(req, 200, "[]")
                }
                path.endsWith("/fapi/v1/klines") || path.endsWith("/api/v3/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson(startPrice = 140.0, endPrice = 155.0))
                path.endsWith("/fapi/v1/ticker/24hr") || path.endsWith("/api/v3/ticker/24hr") ->
                    jsonResponse(
                        req,
                        200,
                        """[
                            {"symbol":"BTCUSDT","lastPrice":"90000.0","priceChangePercent":"1.0","highPrice":"91000","lowPrice":"89000","quoteVolume":"100000000"},
                            {"symbol":"ETHUSDT","lastPrice":"3000.0","priceChangePercent":"1.5","highPrice":"3050","lowPrice":"2950","quoteVolume":"80000000"},
                            {"symbol":"SOLUSDT","lastPrice":"155.0","priceChangePercent":"2.2","highPrice":"160","lowPrice":"150","quoteVolume":"60000000"}
                        ]""".trimIndent()
                    )
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client)
        try {
            // 1. Activate API A on (BINANCE, MAINNET) and configure SOL/USDT, 1h, FUTURES, 10x
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA, activate = true
                ).isSuccess
            )
            assertTrue(
                container.marketRepository.updateTradingSettings(
                    symbol = "SOL/USDT",
                    timeframe = "1h",
                    marketMode = MarketMode.FUTURES,
                    leverage = 10
                ).isSuccess
            )
            val sessA = container.marketRepository.session.value
            assertEquals("SOL/USDT", sessA.activeSymbol)
            assertEquals("1h", sessA.timeframe)
            assertEquals(MarketMode.FUTURES, sessA.marketMode)
            assertEquals(10, sessA.leverage)

            // 2. Replace with API B (activate = true) on SAME (BINANCE, MAINNET)
            balanceCallsByKey[credsB.apiKey]?.set(0)
            posRiskCallsByKey[credsB.apiKey]?.set(0)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB, activate = true
                ).isSuccess
            )

            // ZERO bleed: API B must NOT inherit API A's SOL/USDT, 1h, 10x!
            val sessBInitial = container.marketRepository.session.value
            assertEquals("API B must start on default BTC/USDT, never bled SOL/USDT", "BTC/USDT", sessBInitial.activeSymbol)
            assertEquals("API B must start on default 4h timeframe, never bled 1h", "4h", sessBInitial.timeframe)
            assertEquals("API B must start on default 5x leverage, never bled 10x", 5, sessBInitial.leverage)

            // ZERO duplicate sync: exactly 1 /fapi/v2/positionRisk sync and 2 /fapi/v2/balance calls (1 verify + 1 sync)
            assertEquals(
                "Expected exactly 1 positionRisk sync (no duplicate onCredentialsChanged + onSessionSwitched race)",
                1,
                posRiskCallsByKey[credsB.apiKey]?.get()
            )
            assertEquals(
                "Expected exactly 2 balance calls (1 verify + 1 sync, never 3)",
                2,
                balanceCallsByKey[credsB.apiKey]?.get()
            )

            // Configure API B to ETH/USDT, 15m, FUTURES, 3x
            assertTrue(
                container.marketRepository.updateTradingSettings(
                    symbol = "ETH/USDT",
                    timeframe = "15m",
                    marketMode = MarketMode.FUTURES,
                    leverage = 3
                ).isSuccess
            )
            assertEquals("ETH/USDT", container.marketRepository.session.value.activeSymbol)
            assertEquals("15m", container.marketRepository.session.value.timeframe)
            assertEquals(3, container.marketRepository.session.value.leverage)

            // 3. Switch back to API A (activate = true) -> restores SOL/USDT, 1h, 10x while API B keeps ETH/USDT, 15m, 3x!
            balanceCallsByKey[credsA.apiKey]?.set(0)
            posRiskCallsByKey[credsA.apiKey]?.set(0)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA, activate = true
                ).isSuccess
            )

            val sessARestored = container.marketRepository.session.value
            assertEquals("SOL/USDT", sessARestored.activeSymbol)
            assertEquals("1h", sessARestored.timeframe)
            assertEquals(MarketMode.FUTURES, sessARestored.marketMode)
            assertEquals(10, sessARestored.leverage)
            assertEquals(
                "Expected exactly 1 positionRisk sync on switching back to API A",
                1,
                posRiskCallsByKey[credsA.apiKey]?.get()
            )
            assertEquals(
                "Expected exactly 2 balance calls on switching back to API A (1 verify + 1 sync)",
                2,
                balanceCallsByKey[credsA.apiKey]?.get()
            )

            // Verify disk files for BOTH API A and API B have 100% isolated market settings!
            val readerStore = BotStateStore(tempDir, container.logger)
            val diskA = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA)
            assertEquals("SOL/USDT", diskA.activeSymbol)
            assertEquals("1h", diskA.timeframe)
            assertEquals(10, diskA.leverage)

            val diskB = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashB)
            assertEquals("API B JSON file must keep ETH/USDT (zero bleed)", "ETH/USDT", diskB.activeSymbol)
            assertEquals("API B JSON file must keep 15m (zero bleed)", "15m", diskB.timeframe)
            assertEquals("API B JSON file must keep 3x leverage (zero bleed)", 3, diskB.leverage)

            // 4. clearCredentials (willActivate = false) flushes API A strictly to hashA and loads default_demo cleanly
            assertTrue(container.settingsRepository.clearCredentials(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertEquals("BTC/USDT", container.marketRepository.session.value.activeSymbol)
            assertEquals("4h", container.marketRepository.session.value.timeframe)
            assertEquals(5, container.marketRepository.session.value.leverage)
            val diskAAfterClear = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA)
            assertEquals("SOL/USDT", diskAAfterClear.activeSymbol)
            assertEquals("1h", diskAAfterClear.timeframe)
            assertEquals(10, diskAAfterClear.leverage)
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun binanceWs400msPiggyback_triggersBackgroundAutoBeEvenWhenForegroundViewsDifferentSymbol() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_ws_diff_sym").toFile()
        val client = buildSimpleOfflineClient()
        val container = createContainer(tempDir, client)
        val navEvents = CopyOnWriteArrayList<AppNavCommand>()
        val navJob = container.applicationScope.launch {
            container.navigationBus.commands.collect { navEvents.add(it) }
        }
        try {
            // 1. Open BTC/USDT LONG on BINANCE TESTNET (entry=90_000, SL=88_000, TP1=92_000)
            assertTrue(
                container.portfolioRepository.openPosition(
                    side = TradeSide.LONG,
                    amount = 0.05,
                    stopLoss = 88_000.0,
                    takeProfit = 96_000.0,
                    priceOverride = 90_000.0,
                    symbolOverride = "BTC/USDT",
                    tp1Override = 92_000.0
                ).isSuccess
            )
            shiftPositionTimestampsPastAntiSpike(container, TradingPlatform.BINANCE, AccountEnv.TESTNET)

            // 2. Switch foreground to BINANCE MAINNET and navigate to a DIFFERENT symbol (ETH/USDT) with 0 open positions!
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET).isSuccess)
            assertTrue(container.marketRepository.selectSymbol("ETH/USDT").isSuccess)
            assertEquals("ETH/USDT", container.marketRepository.session.value.activeSymbol)
            assertTrue("Foreground BINANCE MAINNET must have 0 open positions", container.portfolioRepository.positions.value.isEmpty())
            assertEquals(listOf("BINANCE • TESTNET"), container.portfolioRepository.backgroundSessions.value.map { it.label })
            navEvents.clear()

            // 3. Inject Binance !miniTicker@arr frame directly via DefaultMarketRepository.ingestMiniTickersBatch
            //    WITHOUT calling monitorBackgroundSessionsPrices() — BTC/USDT hits TP1 (92_150)!
            val marketRepo = container.marketRepository as DefaultMarketRepository
            marketRepo.ingestMiniTickersBatch(
                mapOf(
                    "ETH/USDT" to MiniTickerTick(
                        symbol = "ETH/USDT",
                        price = 3_050.0,
                        open24h = 3_000.0,
                        high24h = 3_060.0,
                        low24h = 2_980.0,
                        quoteVolume = 90_000_000.0
                    ),
                    "BTC/USDT" to MiniTickerTick(
                        symbol = "BTC/USDT",
                        price = 92_150.0,
                        open24h = 89_500.0,
                        high24h = 92_200.0,
                        low24h = 89_000.0,
                        quoteVolume = 250_000_000.0
                    )
                )
            )

            // Assert background BINANCE TESTNET triggered Auto-BE instantaneously via WS piggybacking!
            val persistedTestnet = BotStateStore(tempDir, container.logger)
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
            val bgPos = persistedTestnet.positions.single()
            assertTrue(
                "Background BINANCE TESTNET position must trigger Auto-BE instantaneously via 400ms WS piggybacking",
                bgPos.breakevenActivated
            )
            assertEquals(90_000.0, bgPos.stopLoss, 1e-6)
            assertEquals(2, bgPos.slHistory.size)
            assertTrue(
                "Expected [BINANCE • TESTNET] Auto-BE snackbar from WS piggyback",
                navEvents.any { it is AppNavCommand.ShowSnackbar && it.message.contains("[BINANCE • TESTNET]") && it.message.contains("Auto-BE") }
            )

            // Foreground remains completely isolated on ETH/USDT with 0 positions
            assertEquals("ETH/USDT", container.marketRepository.session.value.activeSymbol)
            assertTrue(container.portfolioRepository.positions.value.isEmpty())
        } finally {
            navJob.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun midFlightClosePosition_whenCredentialsReplacedMidNetwork_neverCorruptsNewApiSlot() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_v54_close_race").toFile()
        val credsA = PlatformCredentials(apiKey = "CLOSE_RACE_KEY_A", apiSecret = "CLOSE_RACE_SEC_A")
        val credsB = PlatformCredentials(apiKey = "CLOSE_RACE_KEY_B", apiSecret = "CLOSE_RACE_SEC_B")
        val hashA = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA)
        val hashB = AccountScopeKey.resolveAccountId(TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB)

        val holdApiAClose = AtomicBoolean(false)
        val apiAEnteredClose = CountDownLatch(1)
        val releaseApiAClose = CountDownLatch(1)
        val orderSeq = AtomicInteger(60_000)

        val multiSymbolExchangeInfo = """
            {
              "symbols": [
                {
                  "symbol": "BTCUSDT",
                  "filters": [
                    {"filterType": "PRICE_FILTER", "minPrice": "0.10", "maxPrice": "10000000", "tickSize": "0.10"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MARKET_LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                },
                {
                  "symbol": "ETHUSDT",
                  "filters": [
                    {"filterType": "PRICE_FILTER", "minPrice": "0.01", "maxPrice": "10000000", "tickSize": "0.01"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MARKET_LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                }
              ]
            }
        """.trimIndent()

        val client = buildOfflineClient { chain ->
            val req = chain.request()
            val call = captureCall(req)
            val key = call.apiKeyHeader
            val path = call.path
            when {
                path.endsWith("/fapi/v1/exchangeInfo") ->
                    jsonResponse(req, 200, multiSymbolExchangeInfo)
                path.endsWith("/fapi/v1/leverage") ->
                    jsonResponse(req, 200, """{"leverage":5,"symbol":"${call.params["symbol"] ?: "BTCUSDT"}"}""")
                path.endsWith("/fapi/v2/balance") -> {
                    val bal = if (key == credsA.apiKey) "5000.00" else "777.00"
                    jsonResponse(req, 200, """[{"asset":"USDT","balance":"$bal","availableBalance":"$bal"}]""")
                }
                path.endsWith("/api/v3/account") ->
                    jsonResponse(req, 200, """{"balances":[{"asset":"USDT","free":"0.00","locked":"0.00"}]}""")
                path.endsWith("/fapi/v2/positionRisk") ->
                    jsonResponse(req, 200, "[]")
                path.endsWith("/fapi/v1/order") && req.method == "POST" -> {
                    val isCloseReq = call.params["reduceOnly"].equals("true", ignoreCase = true)
                    if (key == credsA.apiKey && isCloseReq && holdApiAClose.compareAndSet(true, false)) {
                        apiAEnteredClose.countDown()
                        releaseApiAClose.await(5, TimeUnit.SECONDS)
                    }
                    val id = orderSeq.incrementAndGet()
                    val status = if (call.params["type"] == "STOP_MARKET") "NEW" else "FILLED"
                    jsonResponse(req, 200, """{"orderId":$id,"status":"$status"}""")
                }
                path.endsWith("/fapi/v1/order") && req.method == "DELETE" ->
                    jsonResponse(req, 200, """{"orderId":${call.params["orderId"] ?: "0"},"status":"CANCELED"}""")
                path.endsWith("/fapi/v1/ticker/price") -> {
                    val sym = call.params["symbol"].orEmpty()
                    val px = if (sym.contains("ETH")) "3000.0" else "91000.0"
                    jsonResponse(req, 200, """{"symbol":"$sym","price":"$px"}""")
                }
                path.endsWith("/fapi/v1/klines") ->
                    jsonResponse(req, 200, buildTrendingKlinesJson())
                path.endsWith("/fapi/v1/time") || path.endsWith("/api/v3/time") ->
                    jsonResponse(req, 200, """{"serverTime":${System.currentTimeMillis()}}""")
                else -> jsonResponse(req, 200, "[]")
            }
        }
        val container = createContainer(tempDir, client, dispatchers = IoDispatchers())
        try {
            // 1. Activate API A and open BTC/USDT LONG (uses primary positionEngine!)
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsA, activate = true
                ).isSuccess
            )
            val openARes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.05,
                stopLoss = 88_000.0,
                takeProfit = 96_000.0,
                priceOverride = 90_000.0,
                symbolOverride = "BTC/USDT"
            )
            assertTrue("API A openPosition must succeed, got $openARes", openARes.isSuccess)
            val posAId = container.portfolioRepository.positions.value.single().id

            // 2. Start closePosition(posAId) and hold API A's executeOrder(isClose = true) mid-network!
            holdApiAClose.set(true)
            val inFlightCloseA = async(Dispatchers.IO) {
                container.portfolioRepository.closePosition(posAId, "Mid-flight API A close")
            }
            assertTrue("API A closePosition must enter POST /fapi/v1/order(reduceOnly=true)", apiAEnteredClose.await(5, TimeUnit.SECONDS))

            // 3. While API A close is suspended mid-flight, swap to API B (reclaiming primary positionEngine!)
            //    and open API B's own ETH/USDT position!
            assertTrue(
                container.settingsRepository.saveAndActivateCredentials(
                    TradingPlatform.BINANCE, AccountEnv.MAINNET, credsB, activate = true
                ).isSuccess
            )
            val openBRes = container.portfolioRepository.openPosition(
                side = TradeSide.LONG,
                amount = 0.2,
                stopLoss = 2_900.0,
                takeProfit = 3_300.0,
                priceOverride = 3_000.0,
                symbolOverride = "ETH/USDT"
            )
            assertTrue("API B openPosition must succeed, got $openBRes", openBRes.isSuccess)
            val posBId = container.portfolioRepository.positions.value.single().id

            // 4. Release API A's late executeOrder(isClose = true) response and await completion!
            releaseApiAClose.countDown()
            val closeARes = inFlightCloseA.await()
            assertTrue("API A mid-flight close must complete cleanly without crashing, got $closeARes", closeARes.isSuccess)
            Thread.sleep(100)

            // 5. CRITICAL INVARIANT: API B's positionEngine, StateFlows, and disk file are 100% uncorrupted!
            assertEquals(1, container.portfolioRepository.positions.value.size)
            assertEquals(posBId, container.portfolioRepository.positions.value.single().id)
            assertEquals("ETH/USDT", container.portfolioRepository.positions.value.single().symbol)
            assertTrue("API B history must stay empty (API A close must NEVER leak into API B)", container.portfolioRepository.history.value.isEmpty())
            assertEquals(777.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertTrue("Replaced API A must NOT sneak into backgroundSessions", container.portfolioRepository.backgroundSessions.value.isEmpty())

            val readerStore = BotStateStore(tempDir, container.logger)
            val diskB = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashB)
            assertEquals(777.0, diskB.walletBalance, 1e-6)
            assertEquals(1, diskB.positions.size)
            assertEquals("ETH/USDT", diskB.positions.single().symbol)
            assertTrue("API B disk history must stay empty", diskB.history.isEmpty())

            // API A's own isolated disk file accurately recorded its closed BTC/USDT trade!
            val diskA = readerStore.loadState(TradingPlatform.BINANCE, AccountEnv.MAINNET, hashA)
            assertTrue("API A disk positions must now be empty after confirmed exchange close", diskA.positions.isEmpty())
            assertEquals(1, diskA.history.size)
            assertEquals("BTC/USDT", diskA.history.single().symbol)
        } finally {
            releaseApiAClose.countDown()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }
}
