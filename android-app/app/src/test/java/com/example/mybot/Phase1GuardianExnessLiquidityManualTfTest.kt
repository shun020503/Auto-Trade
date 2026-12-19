package com.example.mybot

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.ScoredSignal
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.service.GuardianWatchdogPolicy
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.MarketCapRanker
import com.example.mybot.feature.analysis.domain.TradePlanBuilder
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.markets.domain.OpenSymbolTradeUseCase
import com.example.mybot.feature.markets.domain.RefreshMarketsUseCase
import com.example.mybot.feature.markets.domain.ScanMarketUseCase
import com.example.mybot.feature.markets.presentation.MarketsViewModel
import com.example.mybot.feature.trade.presentation.TradeUiEffect
import com.example.mybot.feature.trade.presentation.TradeUiEvent
import com.example.mybot.feature.trade.presentation.TradeViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Comprehensive 100% offline JVM unit test suite for Phase 1 upgrades:
 * 1. [GuardianWatchdogPolicy] background watchdog, wake-lock renewal, network handoff debounce,
 *    and safety-net trailing sweep cadence.
 * 2. Binance pure-crypto filtering (`MarketCapRanker.isNonCryptoStockOrIndex`, `BinanceExchangeStrategy`
 *    `exchangeInfo` + `parseTickers`), 24h liquidity-first sorting, and MT5 preservation.
 * 3. MT5 Exness Bid/Ask/Spread chart overlay (`ChartStructureOverlayBuilder`, `Mt5ExchangeStrategy`)
 *    and `TradeViewModel` anti-TradingView guard on MT5 vs full toggle on all 4 crypto exchanges.
 * 4. Manual order inline timeframe calibration (`TradePlanBuilder.resolveTimeframeProfile`),
 *    `TradeViewModel` same-symbol timeframe auto-fill (`ApplyPlanToTicket`), and
 *    `PlaceManualOrderUseCase` / `DefaultPortfolioRepository.openPosition(entryTimeframeOverride)`
 *    across ALL 5 platforms (BINANCE, MT5, BYBIT, OKX, BITGET).
 */
class Phase1GuardianExnessLiquidityManualTfTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMedia))
            .build()

    private fun buildOfflineClient(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()

    private fun buildTrendCandles(
        count: Int = 80,
        startPrice: Double = 90_000.0,
        stepPerBar: Double = 80.0,
        volume: Double = 2_500.0,
        startTsMs: Long = 1_700_000_000_000L,
        intervalMs: Long = 300_000L
    ): List<Candle> {
        val out = ArrayList<Candle>(count)
        var px = startPrice
        for (i in 0 until count) {
            val open = px
            val close = (px + stepPerBar).coerceAtLeast(1.0)
            val hi = maxOf(open, close) + abs(stepPerBar) * 0.40 + 0.05
            val lo = (minOf(open, close) - abs(stepPerBar) * 0.35 - 0.05).coerceAtLeast(0.5)
            out.add(
                Candle(
                    timestampMs = startTsMs + i * intervalMs,
                    open = open,
                    high = hi,
                    low = lo,
                    close = close,
                    volume = volume
                )
            )
            px = close
        }
        return out
    }

    private fun buildBinanceKlinesJson(candles: List<Candle>): String {
        val arr = JSONArray()
        for (c in candles) {
            arr.put(
                JSONArray().apply {
                    put(c.timestampMs)
                    put(c.open.toString())
                    put(c.high.toString())
                    put(c.low.toString())
                    put(c.close.toString())
                    put(c.volume.toString())
                    put(c.timestampMs + 60_000L)
                    put((c.volume * c.close).toString())
                    put(120)
                    put((c.volume * 0.6).toString())
                }
            )
        }
        return arr.toString()
    }

    private fun buildStandardOfflineMarketClient(
        btcPrice: Double = 92_000.0
    ): OkHttpClient {
        val klines5m = buildBinanceKlinesJson(buildTrendCandles(80, btcPrice - 400.0, 5.0, intervalMs = 300_000L))
        val klines15m = buildBinanceKlinesJson(buildTrendCandles(80, btcPrice - 900.0, 11.25, intervalMs = 900_000L))
        val klines4h = buildBinanceKlinesJson(buildTrendCandles(80, btcPrice - 4_000.0, 50.0, intervalMs = 14_400_000L))
        val tickersJson = """
            [
              {"symbol":"BTCUSDT","lastPrice":"$btcPrice","quoteVolume":"2500000000","priceChangePercent":"2.4","highPrice":"${btcPrice * 1.02}","lowPrice":"${btcPrice * 0.98}"},
              {"symbol":"ETHUSDT","lastPrice":"3200","quoteVolume":"1400000000","priceChangePercent":"1.8","highPrice":"3280","lowPrice":"3120"},
              {"symbol":"SOLUSDT","lastPrice":"185","quoteVolume":"650000000","priceChangePercent":"3.1","highPrice":"192","lowPrice":"178"}
            ]
        """.trimIndent()
        val exchangeInfoJson = """
            {
              "symbols": [
                {
                  "symbol": "BTCUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": ["Layer-1"],
                  "filters": [
                    {"filterType": "PRICE_FILTER", "tickSize": "0.10"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                }
              ]
            }
        """.trimIndent()

        return buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                when {
                    host.contains("binance") && path.endsWith("/exchangeInfo") ->
                        jsonResponse(req, 200, exchangeInfoJson)
                    host.contains("binance") && path.endsWith("/ticker/24hr") ->
                        jsonResponse(req, 200, tickersJson)
                    host.contains("binance") && path.endsWith("/ticker/price") ->
                        jsonResponse(req, 200, """{"symbol":"BTCUSDT","price":"$btcPrice"}""")
                    host.contains("binance") && path.endsWith("/klines") -> {
                        val interval = req.url.queryParameter("interval").orEmpty()
                        val body = when (interval) {
                            "5m" -> klines5m
                            "15m" -> klines15m
                            else -> klines4h
                        }
                        jsonResponse(req, 200, body)
                    }
                    else -> throw IOException("Offline test fallback for $host$path")
                }
            }
        )
    }

    private fun buildSyntheticSnapshot(
        price: Double,
        atr: Double,
        side: TradeSide,
        adxVal: Double = 28.0
    ): IndicatorSnapshot {
        val isLong = side == TradeSide.LONG
        val ema21 = if (isLong) price - atr * 0.6 else price + atr * 0.6
        val ema50 = if (isLong) price - atr * 1.4 else price + atr * 1.4
        val ema200 = if (isLong) price - atr * 2.8 else price + atr * 2.8
        val swingLow = price - atr * 5.0
        val swingHigh = price + atr * 5.0
        val stLine = if (isLong) price - atr * 4.5 else price + atr * 4.5
        return IndicatorSnapshot(
            currentPrice = price,
            ema21 = ema21,
            ema50 = ema50,
            ema200 = ema200,
            ema200Rising = isLong,
            ema200Falling = !isLong,
            rsiCurr = if (isLong) 60.0 else 40.0,
            rsiPrev = if (isLong) 56.0 else 44.0,
            stochK = if (isLong) 62.0 else 38.0,
            stochD = if (isLong) 55.0 else 45.0,
            macdLine = if (isLong) atr * 0.2 else -atr * 0.2,
            macdSig = if (isLong) atr * 0.1 else -atr * 0.1,
            macdHist = if (isLong) atr * 0.1 else -atr * 0.1,
            macdHistPrev = if (isLong) atr * 0.05 else -atr * 0.05,
            atrVal = atr,
            adxVal = adxVal,
            plusDi = if (isLong) 30.0 else 15.0,
            minusDi = if (isLong) 15.0 else 30.0,
            stDir = if (isLong) 1 else -1,
            stLine = stLine,
            vwapVal = price,
            rvolVal = 1.35,
            bbWidth = 4.5,
            bbPctB = if (isLong) 0.65 else 0.35,
            swingHigh = swingHigh,
            swingLow = swingLow,
            macroHigh = price + atr * 8.0,
            macroLow = price - atr * 8.0,
            fibRange = (swingHigh - swingLow).coerceAtLeast(1e-6),
            ict = IctAnalysis()
        )
    }

    private fun buildSyntheticSignal(side: TradeSide): ScoredSignal = ScoredSignal(
        recommendedSide = side,
        confluenceScore = 80,
        winProbability = 76,
        signalGrade = "A",
        trendStatus = if (side == TradeSide.LONG) "Tăng mạnh" else "Giảm mạnh",
        marketRegime = "TRENDING",
        isOverextended = false,
        isSpotDowntrend = false,
        distEma21Atr = 0.5
    )

    private class FakeMarketRepository(
        initialSession: TradingSessionState,
        initialTickers: List<MarketPairTicker>
    ) : MarketRepository {
        val mutableSession = MutableStateFlow(initialSession)
        val mutableLivePrice = MutableStateFlow(LivePriceState(symbol = initialSession.activeSymbol))
        val mutableCandles = MutableStateFlow<List<Candle>>(emptyList())
        val mutableTickers = MutableStateFlow(initialTickers)
        val mutableRec = MutableStateFlow<TradeRecommendation?>(null)
        val mutableNarrative = MutableStateFlow<AdvisorNarrative?>(null)
        val mutableScanner = MutableStateFlow<List<TradeRecommendation>>(emptyList())
        val mutableLoading = MutableStateFlow(false)
        val mutableScanning = MutableStateFlow(false)

        override val session: StateFlow<TradingSessionState> = mutableSession.asStateFlow()
        override val livePrice: StateFlow<LivePriceState> = mutableLivePrice.asStateFlow()
        override val candles: StateFlow<List<Candle>> = mutableCandles.asStateFlow()
        override val tickers: StateFlow<List<MarketPairTicker>> = mutableTickers.asStateFlow()
        override val recommendation: StateFlow<TradeRecommendation?> = mutableRec.asStateFlow()
        override val narrative: StateFlow<AdvisorNarrative?> = mutableNarrative.asStateFlow()
        override val scannerResults: StateFlow<List<TradeRecommendation>> = mutableScanner.asStateFlow()
        override val isLoading: StateFlow<Boolean> = mutableLoading.asStateFlow()
        override val isScanning: StateFlow<Boolean> = mutableScanning.asStateFlow()

        override fun startRealtimeLoops() = Unit
        override fun stopRealtimeLoops() = Unit
        override suspend fun refreshNow(forceOhlcv: Boolean): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun switchPlatform(platform: TradingPlatform, envOverride: AccountEnv?): AppResult<String> {
            mutableSession.value = mutableSession.value.copy(
                platform = platform,
                env = envOverride ?: mutableSession.value.env
            )
            return AppResult.Success("Switched to ${platform.id}")
        }
        override suspend fun switchEnvironment(targetEnv: AccountEnv): AppResult<String> = AppResult.Success("OK")
        override suspend fun selectSymbol(symbol: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun updateTradingSettings(
            symbol: String?,
            timeframe: String?,
            marketMode: MarketMode?,
            leverage: Int?
        ): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun scanMarket(walletOnly: Boolean): AppResult<List<TradeRecommendation>> =
            AppResult.Success(emptyList())
        override fun getLatestPriceMap(): Map<String, Double> = emptyMap()
        override fun getMarketLimits(symbol: String, refPrice: Double, mode: MarketMode): MarketLimits =
            MarketLimits()
    }

    // =========================================================================
    // 1. GUARDIAN WATCHDOG POLICY (BACKGROUND WATCHDOG & API 35/36 SAFETY)
    // =========================================================================

    @Test
    fun guardianWatchdog_isFeedStale_coversInvalidTimeStartupGraceBinanceWsAndNonBinance() {
        val t0 = 1_000_000L

        // 1) nowMs <= 0L must NEVER report stale
        assertFalse(
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = 0L,
                lastTickMs = 0L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = 0L
            )
        )
        assertFalse(
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = -5_000L,
                lastTickMs = 1_000L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = 1_000L
            )
        )

        // 2) Right after service start (lastTickMs == 0L): < 45s -> false, >= 45s -> true
        assertFalse(
            "serviceStartedAtMs == 0 with no tick should not flag stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0,
                lastTickMs = 0L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = 0L
            )
        )
        assertFalse(
            "Startup elapsed 0ms (< 45s) must not be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0,
                lastTickMs = 0L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertFalse(
            "Startup elapsed 44,999ms (< 45s) must not be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 44_999L,
                lastTickMs = 0L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Startup elapsed exact 45,000ms without any tick MUST be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 45_000L,
                lastTickMs = 0L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Startup elapsed 60,000ms without any tick MUST be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 60_000L,
                lastTickMs = 0L,
                wsConnected = true,
                isBinancePlatform = false,
                serviceStartedAtMs = t0
            )
        )

        // 3) Binance WS disconnected with recent lastTickMs: grace < 15s -> false, >= 15s -> true
        assertFalse(
            "Binance WS disconnected within 15s startup grace (14,999ms) must NOT be stale when tick is fresh",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 14_999L,
                lastTickMs = t0 + 13_000L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Binance WS disconnected at exact 15,000ms grace MUST be flagged stale immediately",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 15_000L,
                lastTickMs = t0 + 14_500L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Binance WS disconnected with serviceStartedAtMs <= 0L MUST be flagged stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 2_000L,
                lastTickMs = t0 + 1_500L,
                wsConnected = false,
                isBinancePlatform = true,
                serviceStartedAtMs = 0L
            )
        )
        assertFalse(
            "Binance WS connected with recent tick (< 45s) is healthy",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 60_000L,
                lastTickMs = t0 + 30_000L,
                wsConnected = true,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Binance WS connected but silent >= 45s MUST be flagged stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 100_000L,
                lastTickMs = t0 + 55_000L,
                wsConnected = true,
                isBinancePlatform = true,
                serviceStartedAtMs = t0
            )
        )

        // 4) Non-Binance platform (MT5, Bybit, OKX, Bitget): relies strictly on nowMs - lastTickMs >= 45_000L
        assertFalse(
            "Non-Binance with wsConnected=false past 15s grace but tick 44,999ms ago must NOT be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 80_000L,
                lastTickMs = t0 + 35_001L,
                wsConnected = false,
                isBinancePlatform = false,
                serviceStartedAtMs = t0
            )
        )
        assertTrue(
            "Non-Binance with tick exact 45,000ms ago MUST be stale",
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 80_000L,
                lastTickMs = t0 + 35_000L,
                wsConnected = false,
                isBinancePlatform = false,
                serviceStartedAtMs = t0
            )
        )

        // 5) Non-positive custom threshold falls back cleanly to default 45s
        assertFalse(
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 44_999L,
                lastTickMs = t0,
                wsConnected = true,
                isBinancePlatform = false,
                serviceStartedAtMs = t0,
                thresholdMs = -100L
            )
        )
        assertTrue(
            GuardianWatchdogPolicy.isFeedStale(
                nowMs = t0 + 45_000L,
                lastTickMs = t0,
                wsConnected = true,
                isBinancePlatform = false,
                serviceStartedAtMs = t0,
                thresholdMs = 0L
            )
        )
    }

    @Test
    fun guardianWatchdog_wakeLockRenewalNetworkDebounceSafetyTrailingAndConstants() {
        val t0 = 5_000_000L

        // Policy timing invariants
        assertTrue(
            "Heartbeat interval (4m) must be strictly less than finite WakeLock lease (10m)",
            GuardianWatchdogPolicy.HEARTBEAT_INTERVAL_MS < GuardianWatchdogPolicy.WAKELOCK_TIMEOUT_MS
        )
        assertEquals(4L * 60L * 1000L, GuardianWatchdogPolicy.HEARTBEAT_INTERVAL_MS)
        assertEquals(10L * 60L * 1000L, GuardianWatchdogPolicy.WAKELOCK_TIMEOUT_MS)
        assertEquals(45_000L, GuardianWatchdogPolicy.STALE_FEED_THRESHOLD_MS)
        assertEquals(15_000L, GuardianWatchdogPolicy.BINANCE_DISCONNECT_GRACE_MS)
        assertEquals(1_500L, GuardianWatchdogPolicy.NETWORK_RECONNECT_DEBOUNCE_MS)
        assertEquals(2L * 60L * 1000L, GuardianWatchdogPolicy.TIMEOUT_RECOVERY_DELAY_MS)
        assertEquals(3, GuardianWatchdogPolicy.BG_TRAILING_EVERY_N_TICKS)

        // shouldRenewWakeLock
        assertFalse(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = 0L, lastAcquireMs = 0L))
        assertFalse(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = -1L, lastAcquireMs = 0L))
        assertTrue(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = t0, lastAcquireMs = 0L))
        assertFalse(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = t0 + 239_999L, lastAcquireMs = t0))
        assertTrue(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = t0 + 240_000L, lastAcquireMs = t0))
        assertTrue(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = t0 + 300_000L, lastAcquireMs = t0))
        assertFalse(GuardianWatchdogPolicy.shouldRenewWakeLock(nowMs = t0 + 10_000L, lastAcquireMs = t0, renewIntervalMs = -1L))

        // shouldTriggerNetworkReconnect (debounce 1.5s)
        assertFalse(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = 0L, lastReconnectMs = 0L))
        assertFalse(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = -10L, lastReconnectMs = 0L))
        assertTrue(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0, lastReconnectMs = 0L))
        assertFalse(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0, lastReconnectMs = t0))
        assertFalse(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0 + 1_499L, lastReconnectMs = t0))
        assertTrue(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0 + 1_500L, lastReconnectMs = t0))
        assertTrue(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0 + 5_000L, lastReconnectMs = t0))
        assertTrue(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0, lastReconnectMs = t0, debounceMs = 0L))
        assertFalse(GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(nowMs = t0 + 1_000L, lastReconnectMs = t0, debounceMs = -50L))

        // shouldRunSafetyTrailingSweep (every 3rd positive tick, NEVER tick 0 or negative)
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(-3L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(0L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(1L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(2L))
        assertTrue(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(3L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(4L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(5L))
        assertTrue(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(6L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(7L))
        assertFalse(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(8L))
        assertTrue(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(9L))
        assertTrue(GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(12L))
    }

    // =========================================================================
    // 2. BINANCE NO-STOCK / TRADFI / INDEX EXCLUSION & HIGH-LIQUIDITY SORTING
    // =========================================================================

    @Test
    fun marketCapRanker_nonCryptoStockAndIndexFilter_excludesTradFiAndPreservesPureCryptoAndMt5() {
        val mustExclude = listOf(
            "TSLA/USDT",
            "NVDA/USDT",
            "AAPL/USDT",
            "MSTR/USDT",
            "COIN/USDT",
            "SPX/USDT",
            "SPX500/USDT",
            "XAU/USDT",
            "XAG/USDT",
            "PAXG/USDT",
            "XAUT/USDT",
            "BTCDOM/USDT",
            "DEFI/USDT",
            "1000SPX/USDT",
            "BTCUP/USDT",
            "ETHBEAR/USDT",
            "AAPL.US/USDT",
            "TSLA_STOCK/USDT",
            // Raw / lowercase / contract suffix variants
            "TSLAUSDT",
            "paxgusdt",
            "btcdom/usdt:usdt",
            "1000SPXUSDT"
        )
        for (sym in mustExclude) {
            assertTrue(
                "Expected isNonCryptoStockOrIndex($sym) == true",
                MarketCapRanker.isNonCryptoStockOrIndex(sym)
            )
        }

        val mustAllowPureCrypto = listOf(
            "BTC/USDT",
            "ETH/USDT",
            "SOL/USDT",
            "XRP/USDT",
            "BNB/USDT",
            "DOGE/USDT",
            "JUP/USDT",
            "1000PEPE/USDT",
            "1000SHIB/USDT",
            "SPX6900/USDT",
            "SUI/USDT",
            "ARB/USDT",
            "UNI/USDT",
            "AAVE/USDT",
            "NEAR/USDT",
            ""
        )
        for (sym in mustAllowPureCrypto) {
            assertFalse(
                "Expected pure crypto isNonCryptoStockOrIndex($sym) == false",
                MarketCapRanker.isNonCryptoStockOrIndex(sym)
            )
        }

        // MT5 instruments MUST still be included in Mt5ExchangeStrategy and NEVER classified as stablecoins
        val analysisEngine = DefaultAnalysisEngine()
        val logger = DefaultAppLogger(isDebugBuild = true)
        val dispatchers = UnconfinedDispatchers()
        val offlineClient = buildOfflineClient(Interceptor { throw IOException("offline") })
        try {
            val binance = BinanceExchangeStrategy(offlineClient, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, offlineClient, dispatchers, logger, analysisEngine)
            val mt5Symbols = mt5.getAvailableSymbols()

            val requiredMt5Symbols = listOf("XAU/USD", "XAG/USD", "US30", "NAS100", "SPX500", "EUR/USD")
            for (sym in requiredMt5Symbols) {
                assertTrue(
                    "MT5 available symbols must still contain $sym (got $mt5Symbols)",
                    mt5Symbols.contains(sym)
                )
                assertFalse(
                    "MT5 symbol $sym must NEVER be classified as stablecoin",
                    MarketCapRanker.isStablecoin(sym)
                )
            }
            for (fx in listOf("GBP/USD", "USD/JPY", "WTI/USD", "AUD/USD", "EUR/JPY")) {
                assertFalse("MT5 FX/commodity $fx must not be stablecoin", MarketCapRanker.isStablecoin(fx))
            }
        } finally {
            offlineClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun binanceExchangeStrategy_fetchAllTickers_excludesNonCryptoExchangeInfoAndSortsByVolumeDesc() = runBlocking {
        val exchangeInfoJson = """
            {
              "symbols": [
                {
                  "symbol": "BTCUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": ["Layer-1"],
                  "filters": [
                    {"filterType": "PRICE_FILTER", "tickSize": "0.10"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                },
                {
                  "symbol": "ETHUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": ["Layer-1"],
                  "filters": [
                    {"filterType": "PRICE_FILTER", "tickSize": "0.01"},
                    {"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"},
                    {"filterType": "MIN_NOTIONAL", "notional": "5"}
                  ]
                },
                {
                  "symbol": "CUSTOMIDXUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "INDEX",
                  "underlyingSubType": [],
                  "filters": [
                    {"filterType": "LOT_SIZE", "minQty": "0.01", "stepSize": "0.01"}
                  ]
                },
                {
                  "symbol": "TRADFIFUTUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": ["TradFi"],
                  "filters": [
                    {"filterType": "LOT_SIZE", "minQty": "0.01", "stepSize": "0.01"}
                  ]
                },
                {
                  "symbol": "HALTEDCOINUSDT",
                  "status": "BREAK",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": [],
                  "filters": [
                    {"filterType": "LOT_SIZE", "minQty": "0.01", "stepSize": "0.01"}
                  ]
                },
                {
                  "symbol": "SOLUSDT_260626",
                  "status": "TRADING",
                  "contractType": "CURRENT_QUARTER",
                  "underlyingType": "COIN",
                  "underlyingSubType": [],
                  "filters": [
                    {"filterType": "LOT_SIZE", "minQty": "0.01", "stepSize": "0.01"}
                  ]
                }
              ]
            }
        """.trimIndent()

        // Deliberately assign huge volumes to excluded tickers AND make Tier 2/4 pure crypto coins
        // out-volume Tier 1 BTC/ETH to prove strict 24h volumeUsdt descending sort!
        val tickersJson = JSONArray().apply {
            fun add(sym: String, price: String, vol: String, chg: String = "1.5") {
                put(JSONObject().apply {
                    put("symbol", sym)
                    put("lastPrice", price)
                    put("quoteVolume", vol)
                    put("priceChangePercent", chg)
                    put("highPrice", price)
                    put("lowPrice", price)
                })
            }
            // Must be excluded via static filter
            add("TSLAUSDT", "250.0", "9900000000")
            add("PAXGUSDT", "2650.0", "8800000000")
            add("BTCDOMUSDT", "3100.0", "7700000000")
            add("USDCUSDT", "1.0001", "6600000000")
            // Must be excluded via exchangeInfo nonCryptoSymbolsCache
            add("CUSTOMIDXUSDT", "500.0", "5500000000")
            add("TRADFIFUTUSDT", "180.0", "4400000000")
            add("HALTEDCOINUSDT", "12.0", "3300000000")
            // Pure crypto coins in scrambled order
            add("ETHUSDT", "3200.0", "150000000")
            add("DOGEUSDT", "0.28", "950000000")
            add("SUIUSDT", "3.40", "420000000")
            add("BTCUSDT", "92000.0", "680000000")
            add("1000PEPEUSDT", "0.012", "810000000")
        }.toString()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, exchangeInfoJson)
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val strategy = BinanceExchangeStrategy(
                client = client,
                dispatchers = UnconfinedDispatchers(),
                logger = DefaultAppLogger(isDebugBuild = true),
                analysisEngine = DefaultAnalysisEngine()
            )
            val res = strategy.fetchAllTickers(MarketMode.FUTURES)
            assertTrue("Expected fetchAllTickers to succeed, got $res", res.isSuccess)
            val tickers = res.getOrNull()!!

            // Verify exchangeInfo cleanly separates true non-crypto symbols from mode-specific inactive contracts
            assertTrue("INDEX underlyingType must be cached as non-crypto", "CUSTOMIDXUSDT" in strategy.nonCryptoSymbolsCache)
            assertTrue("TradFi underlyingSubType must be cached as non-crypto", "TRADFIFUTUSDT" in strategy.nonCryptoSymbolsCache)
            assertFalse("Futures BREAK status must NOT pollute nonCryptoSymbolsCache", "HALTEDCOINUSDT" in strategy.nonCryptoSymbolsCache)
            assertFalse("Futures CURRENT_QUARTER must NOT pollute nonCryptoSymbolsCache", "SOLUSDT_260626" in strategy.nonCryptoSymbolsCache)
            val futuresInactive = strategy.inactiveSymbolsByMode[MarketMode.FUTURES].orEmpty()
            assertTrue("BREAK status must be cached in FUTURES inactive set", "HALTEDCOINUSDT" in futuresInactive)
            assertTrue("CURRENT_QUARTER must be cached in FUTURES inactive set", "SOLUSDT_260626" in futuresInactive)
            assertFalse("Pure crypto BTCUSDT must not be in nonCryptoSymbolsCache", "BTCUSDT" in strategy.nonCryptoSymbolsCache)
            assertFalse("Pure crypto ETHUSDT must not be in nonCryptoSymbolsCache", "ETHUSDT" in strategy.nonCryptoSymbolsCache)

            val symbols = tickers.map { it.symbol }
            val banned = listOf(
                "TSLA/USDT",
                "PAXG/USDT",
                "BTCDOM/USDT",
                "USDC/USDT",
                "CUSTOMIDX/USDT",
                "TRADFIFUT/USDT",
                "HALTEDCOIN/USDT"
            )
            for (b in banned) {
                assertFalse("Banned symbol $b must be excluded from Binance tickers (got $symbols)", b in symbols)
            }

            // Strictly sorted by 24h volumeUsdt descending regardless of capTier!
            assertEquals(
                listOf("DOGE/USDT", "1000PEPE/USDT", "BTC/USDT", "SUI/USDT", "ETH/USDT"),
                symbols
            )
            for (i in 0 until tickers.lastIndex) {
                assertTrue(
                    "Expected volume descending at index $i: ${tickers[i].volumeUsdt} >= ${tickers[i + 1].volumeUsdt}",
                    tickers[i].volumeUsdt >= tickers[i + 1].volumeUsdt
                )
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun marketsViewModel_defaultTab_sortsBinanceByVolumeDesc_andPreservesMt5TierOrder() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        try {
            val binanceTickers = listOf(
                MarketPairTicker("ETH/USDT", 3200.0, 1.2, 3300.0, 3100.0, volumeUsdt = 200_000_000.0, capTier = 1, capTierLabel = "Tier 1"),
                MarketPairTicker("DOGE/USDT", 0.30, 5.0, 0.32, 0.27, volumeUsdt = 900_000_000.0, capTier = 2, capTierLabel = "Tier 2"),
                MarketPairTicker("WIF/USDT", 2.40, 8.2, 2.55, 2.10, volumeUsdt = 750_000_000.0, capTier = 3, capTierLabel = "Tier 3"),
                MarketPairTicker("BTC/USDT", 92000.0, 2.0, 93000.0, 90000.0, volumeUsdt = 500_000_000.0, capTier = 1, capTierLabel = "Tier 1")
            )
            val fakeRepo = FakeMarketRepository(
                initialSession = TradingSessionState(platform = TradingPlatform.BINANCE, env = AccountEnv.TESTNET),
                initialTickers = binanceTickers
            )
            val navBus = DefaultAppNavigationBus()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val vm = MarketsViewModel(
                marketRepository = fakeRepo,
                refreshMarketsUseCase = RefreshMarketsUseCase(fakeRepo),
                scanMarketUseCase = ScanMarketUseCase(fakeRepo),
                openSymbolTradeUseCase = OpenSymbolTradeUseCase(fakeRepo, navBus),
                logger = logger
            )
            val collector = scope.launch { vm.uiState.collect {} }
            try {
                // Binance default tab (marketFilter == 0): strict 24h volumeUsdt descending!
                assertEquals(0, vm.uiState.value.marketFilter)
                assertEquals(
                    listOf("DOGE/USDT", "WIF/USDT", "BTC/USDT", "ETH/USDT"),
                    vm.uiState.value.filteredTickers.map { it.symbol }
                )

                // Switch to MT5 default tab (marketFilter == 0): preserve MT5 capTier ascending order
                // even when Tier 2/3 instruments carry higher synthetic volume than Tier 1!
                fakeRepo.mutableSession.value = TradingSessionState(
                    platform = TradingPlatform.MT5,
                    env = AccountEnv.TESTNET,
                    activeSymbol = "XAU/USD"
                )
                fakeRepo.mutableTickers.value = listOf(
                    MarketPairTicker("EUR/JPY", 162.0, 0.4, 163.0, 161.0, volumeUsdt = 999_000_000.0, quoteCurrency = "USD", capTier = 3, capTierLabel = "Forex Cross"),
                    MarketPairTicker("US30", 43250.0, 0.6, 43500.0, 43000.0, volumeUsdt = 850_000_000.0, quoteCurrency = "USD", capTier = 2, capTierLabel = "Chỉ Số Mỹ"),
                    MarketPairTicker("EUR/USD", 1.085, 0.2, 1.09, 1.08, volumeUsdt = 200_000_000.0, quoteCurrency = "USD", capTier = 1, capTierLabel = "Forex Major"),
                    MarketPairTicker("XAU/USD", 2650.0, 1.1, 2665.0, 2630.0, volumeUsdt = 500_000_000.0, quoteCurrency = "USD", capTier = 1, capTierLabel = "Kim Loại Quý")
                )
                assertEquals(
                    listOf("XAU/USD", "EUR/USD", "US30", "EUR/JPY"),
                    vm.uiState.value.filteredTickers.map { it.symbol }
                )
            } finally {
                collector.cancel()
            }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    // =========================================================================
    // 3. MT5 EXNESS CHART OVERLAY & ANTI-TRADINGVIEW GUARD
    // =========================================================================

    @Test
    fun chartStructureOverlayBuilder_exnessQuoteOverlay_validAndInvalidGuards_andStrategySnapshot() = runBlocking {
        val candles = buildTrendCandles(count = 40, startPrice = 2_630.0, stepPerBar = 0.5)
        val liveQuote = ExnessQuoteSnapshot(
            symbol = "XAU/USD",
            bid = 2650.20,
            ask = 2650.45,
            spread = 0.25,
            timestampMs = 1_700_000_000_000L,
            isLiveExness = true
        )

        // 1) Valid live Exness quote in buildPayloadJson
        val payloadJson = ChartStructureOverlayBuilder.buildPayloadJson(
            symbol = "XAU/USD",
            timeframe = "15m",
            candles = candles,
            livePrice = 2650.20,
            recommendation = null,
            activePosition = null,
            exnessQuote = liveQuote
        )
        assertFalse("Payload JSON must never contain NaN", payloadJson.contains("NaN"))
        assertFalse("Payload JSON must never contain Infinity", payloadJson.contains("Infinity"))

        val payloadRoot = JSONObject(payloadJson)
        val payloadLines = payloadRoot.getJSONArray("priceLines")
        val payloadLineMap = (0 until payloadLines.length()).associate { i ->
            val obj = payloadLines.getJSONObject(i)
            obj.getString("title") to obj.getDouble("price")
        }
        assertTrue("Payload priceLines must include Exness Bid", payloadLineMap.containsKey("Exness Bid"))
        assertTrue("Payload priceLines must include Exness Ask", payloadLineMap.containsKey("Exness Ask"))
        assertEquals(2650.20, payloadLineMap["Exness Bid"]!!, 1e-6)
        assertEquals(2650.45, payloadLineMap["Exness Ask"]!!, 1e-6)

        val payloadHud = payloadRoot.getString("hudSummary")
        assertTrue("HUD must contain Exness Bid, got: $payloadHud", payloadHud.contains("Exness Bid"))
        assertTrue("HUD must contain Ask, got: $payloadHud", payloadHud.contains("Ask"))
        assertTrue("HUD must contain Spread, got: $payloadHud", payloadHud.contains("Spread"))
        assertTrue("HUD must contain formatted spread 0.25, got: $payloadHud", payloadHud.contains("0.25"))

        // 2) Valid live Exness quote in buildLiveTickJson
        val tickJson = ChartStructureOverlayBuilder.buildLiveTickJson(
            candles = candles,
            livePrice = 2650.20,
            recommendation = null,
            activePosition = null,
            exnessQuote = liveQuote
        )
        assertFalse("Live tick JSON must never contain NaN", tickJson.contains("NaN"))
        assertFalse("Live tick JSON must never contain Infinity", tickJson.contains("Infinity"))

        val tickRoot = JSONObject(tickJson)
        val tickLines = tickRoot.getJSONArray("priceLines")
        val tickLineMap = (0 until tickLines.length()).associate { i ->
            val obj = tickLines.getJSONObject(i)
            obj.getString("title") to obj.getDouble("price")
        }
        assertEquals(2650.20, tickLineMap["Exness Bid"]!!, 1e-6)
        assertEquals(2650.45, tickLineMap["Exness Ask"]!!, 1e-6)
        val tickHud = tickRoot.getString("hudSummary")
        assertTrue("Tick HUD must contain Exness Bid/Ask/Spread, got: $tickHud",
            tickHud.contains("Exness Bid") && tickHud.contains("Ask") && tickHud.contains("Spread"))

        // 3) Invalid / inactive Exness quote snapshots must NEVER inject broken/NaN lines
        val invalidQuotes = listOf(
            liveQuote.copy(isLiveExness = false),
            liveQuote.copy(bid = 0.0),
            liveQuote.copy(bid = -5.0),
            liveQuote.copy(ask = 0.0),
            liveQuote.copy(bid = 2650.20, ask = 2650.20, spread = 0.0),
            liveQuote.copy(bid = Double.NaN, ask = 2650.45),
            liveQuote.copy(bid = 2650.20, ask = Double.POSITIVE_INFINITY),
            liveQuote.copy(bid = Double.NEGATIVE_INFINITY, ask = Double.NaN, spread = Double.NaN)
        )
        for ((idx, bad) in invalidQuotes.withIndex()) {
            val pJson = ChartStructureOverlayBuilder.buildPayloadJson(
                symbol = "XAU/USD",
                timeframe = "15m",
                candles = candles,
                livePrice = 2650.20,
                recommendation = null,
                activePosition = null,
                exnessQuote = bad
            )
            val tJson = ChartStructureOverlayBuilder.buildLiveTickJson(
                candles = candles,
                livePrice = 2650.20,
                recommendation = null,
                activePosition = null,
                exnessQuote = bad
            )
            assertFalse("Case #$idx payload JSON must not contain NaN", pJson.contains("NaN"))
            assertFalse("Case #$idx payload JSON must not contain Infinity", pJson.contains("Infinity"))
            assertFalse("Case #$idx tick JSON must not contain NaN", tJson.contains("NaN"))
            assertFalse("Case #$idx tick JSON must not contain Infinity", tJson.contains("Infinity"))

            val pLines = JSONObject(pJson).getJSONArray("priceLines")
            val tLines = JSONObject(tJson).getJSONArray("priceLines")
            for (arr in listOf(pLines, tLines)) {
                for (i in 0 until arr.length()) {
                    val title = arr.getJSONObject(i).getString("title")
                    assertFalse("Case #$idx must not inject Exness Bid/Ask line (got $title)", title.startsWith("Exness "))
                }
            }
        }

        // 4) End-to-end Mt5ExchangeStrategy.getExnessQuoteSnapshot via offline mock bridge
        val bridgeClient = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/api/mt5/tickers") ->
                        jsonResponse(req, 200, """{"symbol":"XAUUSDm","bid":2650.20,"ask":2650.45,"spread":0.25}""")
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val analysisEngine = DefaultAnalysisEngine()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val dispatchers = UnconfinedDispatchers()
            val binance = BinanceExchangeStrategy(bridgeClient, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, bridgeClient, dispatchers, logger, analysisEngine)
            mt5.configureLiveFeedBridge("http://127.0.0.1:8787", "m")

            val pxRes = mt5.fetchCurrentPrice("XAU/USD", MarketMode.FUTURES)
            assertTrue(pxRes.isSuccess)
            assertTrue(mt5.isExnessLiveFeedActive())
            val snap = mt5.getExnessQuoteSnapshot("XAU/USD")
            assertNotNull("Expected cached ExnessQuoteSnapshot after live bridge tick", snap)
            assertTrue(snap!!.isLiveExness)
            assertEquals(2650.20, snap.bid, 1e-6)
            assertEquals(2650.45, snap.ask, 1e-6)
            assertEquals(0.25, snap.spread, 1e-6)
        } finally {
            bridgeClient.dispatcher.executorService.shutdownNow()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tradeViewModel_chartModeGuard_bansTvWebOnMt5_andAllowsToggleOnAllFourCryptoExchanges() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("phase1_chart_guard").toFile()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val client = buildStandardOfflineMarketClient()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = client
        )
        try {
            val vm = TradeViewModel(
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
            val effects = CopyOnWriteArrayList<TradeUiEffect>()
            val stateJob = scope.launch { vm.uiState.collect {} }
            val effectJob = scope.launch { vm.effects.collect { effects.add(it) } }
            try {
                // 1) All 4 crypto platforms allow clean BOT_STRUCTURE <-> TV_WEB toggle
                for (platform in listOf(
                    TradingPlatform.BINANCE,
                    TradingPlatform.BYBIT,
                    TradingPlatform.OKX,
                    TradingPlatform.BITGET
                )) {
                    assertTrue(container.marketRepository.switchPlatform(platform, AccountEnv.TESTNET).isSuccess)
                    vm.onEvent(TradeUiEvent.SetChartMode(ChartRenderMode.BOT_STRUCTURE))
                    assertEquals("Initial mode on $platform", ChartRenderMode.BOT_STRUCTURE, vm.uiState.value.chartMode)

                    vm.onEvent(TradeUiEvent.ToggleChartMode)
                    assertEquals("Toggle to TV_WEB must work on $platform", ChartRenderMode.TV_WEB, vm.uiState.value.chartMode)

                    vm.onEvent(TradeUiEvent.ToggleChartMode)
                    assertEquals("Toggle back to BOT_STRUCTURE must work on $platform", ChartRenderMode.BOT_STRUCTURE, vm.uiState.value.chartMode)
                }

                // 2) Leaving Binance in TV_WEB and switching to MT5 must immediately force BOT_STRUCTURE
                assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
                vm.onEvent(TradeUiEvent.SetChartMode(ChartRenderMode.TV_WEB))
                assertEquals(ChartRenderMode.TV_WEB, vm.uiState.value.chartMode)

                assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
                assertEquals(TradingPlatform.MT5, vm.uiState.value.platform)
                assertEquals(
                    "MT5 must NEVER expose TV_WEB even if previous crypto session was in TV_WEB",
                    ChartRenderMode.BOT_STRUCTURE,
                    vm.uiState.value.chartMode
                )

                // 3) ToggleChartMode on MT5 stays BOT_STRUCTURE and emits Exness notice
                effects.clear()
                vm.onEvent(TradeUiEvent.ToggleChartMode)
                assertEquals(ChartRenderMode.BOT_STRUCTURE, vm.uiState.value.chartMode)
                val toggleNotice = effects.filterIsInstance<TradeUiEffect.ShowMessage>().lastOrNull()
                assertNotNull("Expected notice effect when attempting ToggleChartMode on MT5", toggleNotice)
                assertFalse(toggleNotice!!.isError)
                assertTrue("Notice must explain Exness MT5 chart usage, got: ${toggleNotice.message}",
                    toggleNotice.message.contains("Exness", ignoreCase = true) ||
                        toggleNotice.message.contains("MT5", ignoreCase = true))

                // 4) SetChartMode(TV_WEB) on MT5 stays BOT_STRUCTURE and emits notice
                effects.clear()
                vm.onEvent(TradeUiEvent.SetChartMode(ChartRenderMode.TV_WEB))
                assertEquals(ChartRenderMode.BOT_STRUCTURE, vm.uiState.value.chartMode)
                val setNotice = effects.filterIsInstance<TradeUiEffect.ShowMessage>().lastOrNull()
                assertNotNull("Expected notice effect when attempting SetChartMode(TV_WEB) on MT5", setNotice)
                assertFalse(setNotice!!.isError)
            } finally {
                stateJob.cancel()
                effectJob.cancel()
            }
        } finally {
            scope.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 4. MANUAL ORDER TIMEFRAME SELECTOR & FRAME-MATCHED SL/TP (ALL 5 PLATFORMS)
    // =========================================================================

    @Test
    fun tradePlanBuilder_allSevenTimeframes_cryptoAndMt5_monotonicInvariantsAndCalibration() {
        val timeframes = listOf("1m", "5m", "15m", "30m", "1h", "4h", "1d")
        val analysisEngine = DefaultAnalysisEngine()

        data class InstrumentSpec(
            val symbol: String,
            val price: Double,
            val atr: Double,
            val platform: TradingPlatform,
            val isLot: Boolean
        )

        val instruments = listOf(
            InstrumentSpec("BTC/USDT", 92_000.0, 650.0, TradingPlatform.BINANCE, false),
            InstrumentSpec("XAU/USD", 2_650.0, 12.0, TradingPlatform.MT5, true),
            InstrumentSpec("EUR/USD", 1.08500, 0.00280, TradingPlatform.MT5, true)
        )

        for (inst in instruments) {
            val econ = analysisEngine.resolveUnitEconomics(inst.symbol, inst.price, inst.platform)
            val limits = MarketLimits(
                minAmount = if (inst.isLot) 0.01 else 0.001,
                minCost = if (inst.isLot) 1.0 else 5.0,
                contractSize = econ.contractSize,
                valuePerPoint = econ.valuePerPoint,
                marginPerUnit = if (econ.marginPerUnit > 0.0) econ.marginPerUnit else inst.price,
                isLotUnit = inst.isLot
            )

            for (tf in timeframes) {
                val expectedProfile = TradePlanBuilder.resolveTimeframeProfile(tf)
                for (side in listOf(TradeSide.LONG, TradeSide.SHORT)) {
                    val snap = buildSyntheticSnapshot(inst.price, inst.atr, side, adxVal = 28.0)
                    val rec = TradePlanBuilder.buildPlan(
                        symbol = inst.symbol,
                        timeframe = tf,
                        snap = snap,
                        signal = buildSyntheticSignal(side),
                        balanceUsd = 10_000.0,
                        leverage = if (inst.isLot) 20 else 5,
                        marketMode = MarketMode.FUTURES,
                        limits = limits,
                        quoteCurrency = if (inst.isLot) "USD" else "USDT"
                    )

                    assertEquals(tf, rec.timeframe)
                    assertTrue(
                        "[${inst.symbol} $tf $side] slReason must tag ${expectedProfile.styleLabel}, got: ${rec.slReason}",
                        rec.slReason.contains(expectedProfile.styleLabel)
                    )
                    assertTrue(
                        "[${inst.symbol} $tf $side] tpStrategyGuide must tag ${expectedProfile.styleLabel}",
                        rec.tpStrategyGuide.contains(expectedProfile.styleLabel)
                    )

                    if (side == TradeSide.LONG) {
                        assertTrue(
                            "[${inst.symbol} $tf LONG] strict monotonic failed: " +
                                "sl=${rec.stopLoss}, deep=${rec.deepPullbackEntry}, pb=${rec.pullbackEntry}, " +
                                "entry=${rec.marketEntry}, tp1=${rec.tp1Price}, tp2=${rec.tp2Price}, tp3=${rec.tp3Price}",
                            rec.stopLoss > 0.0 &&
                                rec.stopLoss < rec.deepPullbackEntry &&
                                rec.deepPullbackEntry <= rec.pullbackEntry &&
                                rec.pullbackEntry < rec.marketEntry &&
                                rec.marketEntry < rec.tp1Price &&
                                rec.tp1Price < rec.tp2Price &&
                                rec.tp2Price < rec.tp3Price
                        )
                    } else {
                        assertTrue(
                            "[${inst.symbol} $tf SHORT] strict monotonic failed: " +
                                "tp3=${rec.tp3Price}, tp2=${rec.tp2Price}, tp1=${rec.tp1Price}, " +
                                "entry=${rec.marketEntry}, pb=${rec.pullbackEntry}, deep=${rec.deepPullbackEntry}, sl=${rec.stopLoss}",
                            rec.tp3Price > 0.0 &&
                                rec.tp3Price < rec.tp2Price &&
                                rec.tp2Price < rec.tp1Price &&
                                rec.tp1Price < rec.marketEntry &&
                                rec.marketEntry < rec.pullbackEntry &&
                                rec.pullbackEntry <= rec.deepPullbackEntry &&
                                rec.deepPullbackEntry < rec.stopLoss
                        )
                    }
                }
            }
        }

        // Identical synthetic ATR/snapshot comparison: 1m & 5m yield tighter SL & distinct R:R vs 4h & 1d
        val p1m = TradePlanBuilder.resolveTimeframeProfile("1m")
        val p5m = TradePlanBuilder.resolveTimeframeProfile("5m")
        val p4h = TradePlanBuilder.resolveTimeframeProfile("4h")
        val p1d = TradePlanBuilder.resolveTimeframeProfile("1d")
        assertTrue(p1m.atrSlMult < p5m.atrSlMult && p5m.atrSlMult < p4h.atrSlMult && p4h.atrSlMult < p1d.atrSlMult)
        assertTrue(p1m.rrTp2Strong < p5m.rrTp2Strong && p5m.rrTp2Strong < p4h.rrTp2Strong && p4h.rrTp2Strong < p1d.rrTp2Strong)

        val btcLimits = MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = 92_000.0)
        val strongSnap = buildSyntheticSnapshot(92_000.0, 500.0, TradeSide.LONG, adxVal = 28.0)
        val normalSnap = buildSyntheticSnapshot(92_000.0, 500.0, TradeSide.LONG, adxVal = 18.0)
        val longSig = buildSyntheticSignal(TradeSide.LONG)

        val plan1m = TradePlanBuilder.buildPlan("BTC/USDT", "1m", strongSnap, longSig, 10_000.0, 5, MarketMode.FUTURES, btcLimits)
        val plan5m = TradePlanBuilder.buildPlan("BTC/USDT", "5m", strongSnap, longSig, 10_000.0, 5, MarketMode.FUTURES, btcLimits)
        val plan4hStrong = TradePlanBuilder.buildPlan("BTC/USDT", "4h", strongSnap, longSig, 10_000.0, 5, MarketMode.FUTURES, btcLimits)
        val plan4hNormal = TradePlanBuilder.buildPlan("BTC/USDT", "4h", normalSnap, longSig, 10_000.0, 5, MarketMode.FUTURES, btcLimits)
        val plan1d = TradePlanBuilder.buildPlan("BTC/USDT", "1d", strongSnap, longSig, 10_000.0, 5, MarketMode.FUTURES, btcLimits)

        val slDist1m = plan1m.marketEntry - plan1m.stopLoss
        val slDist5m = plan5m.marketEntry - plan5m.stopLoss
        val slDist4h = plan4hStrong.marketEntry - plan4hStrong.stopLoss
        val slDist1d = plan1d.marketEntry - plan1d.stopLoss
        assertTrue(
            "Expected tighter SL distance on 1m ($slDist1m) < 5m ($slDist5m) < 4h ($slDist4h) < 1d ($slDist1d)",
            slDist1m < slDist5m && slDist5m < slDist4h && slDist4h < slDist1d
        )
        assertTrue(
            "Expected distinct R:R targets across 1m (${plan1m.rrRatio}) < 5m (${plan5m.rrRatio}) < 4h (${plan4hStrong.rrRatio}) < 1d (${plan1d.rrRatio})",
            plan1m.rrRatio < plan5m.rrRatio && plan5m.rrRatio < plan4hStrong.rrRatio && plan4hStrong.rrRatio < plan1d.rrRatio
        )

        // Exact 4h baseline parity: 2.6 strong / 2.3 normal
        assertEquals(2.6, plan4hStrong.rrRatio, 1e-6)
        assertEquals(2.3, plan4hNormal.rrRatio, 1e-6)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tradeViewModel_timeframeSwitchOnSameSymbol_emitsFreshApplyPlanToTicket() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("phase1_tf_autofill").toFile()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val client = buildStandardOfflineMarketClient(btcPrice = 92_000.0)
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = client
        )
        try {
            assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
            assertEquals("BTC/USDT", container.marketRepository.session.value.activeSymbol)
            assertEquals("4h", container.marketRepository.session.value.timeframe)
            val rec4h = container.marketRepository.recommendation.value
            assertNotNull("Expected initial 4h recommendation", rec4h)
            assertEquals("4h", rec4h!!.timeframe)

            val vm = TradeViewModel(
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

            val effects = CopyOnWriteArrayList<TradeUiEffect>()
            val stateJob = scope.launch { vm.uiState.collect {} }
            val effectJob = scope.launch { vm.effects.collect { effects.add(it) } }
            try {
                // Switch timeframe 4h -> 5m on the SAME symbol (BTC/USDT)
                vm.onEvent(TradeUiEvent.SelectManualOrderTimeframe("5m"))

                assertEquals("5m", vm.uiState.value.timeframe)
                val applied5m = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
                    .lastOrNull { it.recommendation.timeframe == "5m" }
                assertNotNull(
                    "Switching 4h -> 5m on same symbol MUST emit ApplyPlanToTicket with fresh 5m recommendation",
                    applied5m
                )
                assertEquals("BTC/USDT", applied5m!!.recommendation.symbol)
                assertEquals("5m", applied5m.recommendation.timeframe)
                assertTrue(
                    "5m recommendation SL/TP should be freshly recalculated (not stuck on 4h)",
                    applied5m.recommendation.stopLoss != rec4h.stopLoss ||
                        applied5m.recommendation.tp2Price != rec4h.tp2Price ||
                        applied5m.recommendation.rrRatio != rec4h.rrRatio
                )

                // Also verify top chart timeframe switch 5m -> 15m emits fresh 15m ApplyPlanToTicket
                effects.clear()
                vm.onEvent(TradeUiEvent.SelectTimeframe("15m"))
                assertEquals("15m", vm.uiState.value.timeframe)
                val applied15m = effects.filterIsInstance<TradeUiEffect.ApplyPlanToTicket>()
                    .lastOrNull { it.recommendation.timeframe == "15m" }
                assertNotNull("Expected ApplyPlanToTicket for 15m timeframe switch", applied15m)
                assertEquals("BTC/USDT", applied15m!!.recommendation.symbol)
            } finally {
                stateJob.cancel()
                effectJob.cancel()
            }
        } finally {
            scope.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun placeManualOrderUseCase_andPortfolioRepository_persistsEntryTimeframeOverrideAcrossAllFivePlatforms() = runBlocking {
        val tempDir = Files.createTempDirectory("phase1_all5_manual_tf").toFile()
        val client = buildStandardOfflineMarketClient(btcPrice = 92_000.0)
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = client
        )
        try {
            val allFivePlatforms = listOf(
                TradingPlatform.BINANCE,
                TradingPlatform.MT5,
                TradingPlatform.BYBIT,
                TradingPlatform.OKX,
                TradingPlatform.BITGET
            )

            for (platform in allFivePlatforms) {
                val switchRes = container.marketRepository.switchPlatform(platform, AccountEnv.TESTNET)
                assertTrue("Failed switching to $platform: $switchRes", switchRes.isSuccess)
                assertEquals(platform, container.marketRepository.session.value.platform)

                val isMt5 = platform.isMt5
                val entryPrice = if (isMt5) 2_650.0 else 92_000.0
                val sl = if (isMt5) 2_630.0 else 90_500.0
                val tp = if (isMt5) 2_700.0 else 95_500.0
                val amount = if (isMt5) 0.05 else 0.02

                val openRes = container.placeManualOrderUseCase(
                    side = TradeSide.LONG,
                    amount = amount,
                    stopLoss = sl,
                    takeProfit = tp,
                    priceOverride = entryPrice,
                    reason = "Phase 1 Manual 5m Test ($platform)",
                    entryTimeframeOverride = "5m"
                )
                assertTrue(
                    "Manual order with entryTimeframeOverride='5m' must succeed on $platform, got $openRes",
                    openRes.isSuccess
                )
                val opened = openRes.getOrNull()!!
                assertEquals(
                    "Opened PositionItem.entryTimeframe must equal '5m' on $platform",
                    "5m",
                    opened.entryTimeframe
                )
                val stored = container.portfolioRepository.positions.value.firstOrNull { it.id == opened.id }
                assertNotNull("Opened position must exist in PortfolioRepository on $platform", stored)
                assertEquals(
                    "Persisted PositionItem.entryTimeframe must equal '5m' on $platform",
                    "5m",
                    stored!!.entryTimeframe
                )
            }
        } finally {
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 5. PHASE 1 COMBAT REGRESSION TESTS (AGENT 4 HARDENING)
    // =========================================================================

    @Test
    fun binanceExchangeStrategy_futuresBreakDoesNotBleedIntoSpot_whileTrueNonCryptoStaysBlockedOnBothModes() = runBlocking {
        val futuresExchangeInfo = """
            {
              "symbols": [
                {
                  "symbol": "BTCUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": ["Layer-1"],
                  "filters": [{"filterType": "LOT_SIZE", "minQty": "0.001", "stepSize": "0.001"}]
                },
                {
                  "symbol": "SPOTALIVEUSDT",
                  "status": "BREAK",
                  "contractType": "PERPETUAL",
                  "underlyingType": "COIN",
                  "underlyingSubType": [],
                  "filters": [{"filterType": "LOT_SIZE", "minQty": "1", "stepSize": "1"}]
                },
                {
                  "symbol": "STOCKPERPUSDT",
                  "status": "TRADING",
                  "contractType": "PERPETUAL",
                  "underlyingType": "STOCK",
                  "underlyingSubType": ["TradFi"],
                  "filters": [{"filterType": "LOT_SIZE", "minQty": "0.01", "stepSize": "0.01"}]
                }
              ]
            }
        """.trimIndent()

        val tickersJson = """
            [
              {"symbol":"BTCUSDT","lastPrice":"92000","quoteVolume":"900000000","priceChangePercent":"1.2","highPrice":"93000","lowPrice":"91000"},
              {"symbol":"SPOTALIVEUSDT","lastPrice":"2.50","quoteVolume":"250000000","priceChangePercent":"4.0","highPrice":"2.60","lowPrice":"2.35"},
              {"symbol":"STOCKPERPUSDT","lastPrice":"190.0","quoteVolume":"500000000","priceChangePercent":"0.5","highPrice":"192.0","lowPrice":"188.0"}
            ]
        """.trimIndent()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/fapi/v1/exchangeInfo") -> jsonResponse(req, 200, futuresExchangeInfo)
                    path.endsWith("/fapi/v1/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    path.endsWith("/api/v3/ticker/24hr") -> jsonResponse(req, 200, tickersJson)
                    else -> throw IOException("Unexpected path: $path")
                }
            }
        )
        try {
            val strategy = BinanceExchangeStrategy(
                client = client,
                dispatchers = UnconfinedDispatchers(),
                logger = DefaultAppLogger(isDebugBuild = true),
                analysisEngine = DefaultAnalysisEngine()
            )
            // 1) Fetch FUTURES tickers: SPOTALIVEUSDT (BREAK on Futures) and STOCKPERPUSDT (STOCK) are excluded
            val futuresTickers = strategy.fetchAllTickers(MarketMode.FUTURES).getOrNull()!!
            val futSyms = futuresTickers.map { it.symbol }
            assertEquals(listOf("BTC/USDT"), futSyms)

            // 2) Fetch SPOT tickers: SPOTALIVEUSDT MUST NOT be bled/hidden by Futures BREAK, while STOCKPERPUSDT stays blocked!
            val spotTickers = strategy.fetchAllTickers(MarketMode.SPOT).getOrNull()!!
            val spotSyms = spotTickers.map { it.symbol }
            assertTrue("Spot-active coin must NOT be hidden by Futures BREAK status (got $spotSyms)", "SPOTALIVE/USDT" in spotSyms)
            assertFalse("True STOCK/TradFi symbol must remain blocked on SPOT too (got $spotSyms)", "STOCKPERP/USDT" in spotSyms)
            assertEquals(listOf("BTC/USDT", "SPOTALIVE/USDT"), spotSyms)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tradeViewModel_enableChartEvent_emitsExnessCopyOnMt5_andTradingViewCopyOnBinance() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("phase1_ram_saver_copy").toFile()
        val client = buildStandardOfflineMarketClient()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = client
        )
        try {
            val flags = FeatureFlags()
            val vm = TradeViewModel(
                marketRepository = container.marketRepository,
                portfolioRepository = container.portfolioRepository,
                autoBotRepository = container.autoBotRepository,
                featureFlags = flags,
                navigationBus = container.navigationBus,
                selectTradingSettingsUseCase = container.selectTradingSettingsUseCase,
                placeManualOrderUseCase = container.placeManualOrderUseCase,
                manageTradePositionUseCase = container.manageTradePositionUseCase,
                resolveTradeChartSymbolUseCase = container.resolveTradeChartSymbolUseCase,
                logger = container.logger
            )
            val effects = CopyOnWriteArrayList<TradeUiEffect>()
            val effJob = scope.launch { vm.effects.collect { effects.add(it) } }
            try {
                // On MT5: MUST emit Exness copy (zero "TradingView" mention)
                assertTrue(container.marketRepository.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
                effects.clear()
                vm.onEvent(TradeUiEvent.EnableTradingViewChart)
                val mt5Msg = effects.filterIsInstance<TradeUiEffect.ShowMessage>().lastOrNull()?.message.orEmpty()
                assertTrue("Expected Exness MT5 copy on MT5, got: $mt5Msg", mt5Msg.contains("Exness", ignoreCase = true))
                assertFalse("MT5 must NEVER mention TradingView in enable-chart message, got: $mt5Msg", mt5Msg.contains("TradingView", ignoreCase = true))

                // On BINANCE: MUST preserve TradingView copy
                assertTrue(container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.TESTNET).isSuccess)
                effects.clear()
                vm.onEvent(TradeUiEvent.EnableTradingViewChart)
                val binanceMsg = effects.filterIsInstance<TradeUiEffect.ShowMessage>().lastOrNull()?.message.orEmpty()
                assertTrue("Expected TradingView copy on Binance, got: $binanceMsg", binanceMsg.contains("TradingView", ignoreCase = true))
            } finally {
                effJob.cancel()
            }
        } finally {
            scope.cancel()
            container.shutdown()
            client.dispatcher.executorService.shutdownNow()
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun tradePlanBuilder_microCapPepeAndUsdJpy_on1mAnd5m_strictlyMonotonicAndFinite() {
        val cases = listOf(
            Triple("PEPE/USDT", 0.0000085, 0.00000009),
            Triple("USD/JPY", 152.20, 0.14)
        )
        for ((sym, price, atr) in cases) {
            val isMt5 = sym == "USD/JPY"
            val limits = if (isMt5) {
                MarketLimits(minAmount = 0.01, minCost = 1.0, contractSize = 100_000.0, valuePerPoint = 657.0, marginPerUnit = 1000.0, isLotUnit = true)
            } else {
                MarketLimits(minAmount = 1.0, minCost = 5.0, contractSize = 1.0, valuePerPoint = 1.0, marginPerUnit = price, isLotUnit = false)
            }
            for (tf in listOf("1m", "5m")) {
                for (side in listOf(TradeSide.LONG, TradeSide.SHORT)) {
                    val plan = TradePlanBuilder.buildPlan(
                        symbol = sym,
                        timeframe = tf,
                        snap = buildSyntheticSnapshot(price = price, atr = atr, side = side),
                        signal = buildSyntheticSignal(side),
                        balanceUsd = 10_000.0,
                        leverage = 5,
                        marketMode = MarketMode.FUTURES,
                        limits = limits,
                        quoteCurrency = if (isMt5) "USD" else "USDT"
                    )
                    val allLevels = listOf(
                        plan.stopLoss, plan.deepPullbackEntry, plan.pullbackEntry,
                        plan.marketEntry, plan.tp1Price, plan.tp2Price, plan.tp3Price
                    )
                    assertTrue(
                        "$sym $tf $side levels must all be finite & > 0: $allLevels",
                        allLevels.all { it.isFinite() && it > 0.0 }
                    )
                    if (side == TradeSide.LONG) {
                        assertTrue(
                            "LONG $sym $tf monotonic failed: SL=${plan.stopLoss}, deep=${plan.deepPullbackEntry}, pb=${plan.pullbackEntry}, mkt=${plan.marketEntry}, tp1=${plan.tp1Price}, tp2=${plan.tp2Price}, tp3=${plan.tp3Price}",
                            plan.stopLoss < plan.deepPullbackEntry &&
                                plan.deepPullbackEntry <= plan.pullbackEntry &&
                                plan.pullbackEntry < plan.marketEntry &&
                                plan.marketEntry < plan.tp1Price &&
                                plan.tp1Price < plan.tp2Price &&
                                plan.tp2Price < plan.tp3Price
                        )
                    } else {
                        assertTrue(
                            "SHORT $sym $tf monotonic failed: tp3=${plan.tp3Price}, tp2=${plan.tp2Price}, tp1=${plan.tp1Price}, mkt=${plan.marketEntry}, pb=${plan.pullbackEntry}, deep=${plan.deepPullbackEntry}, SL=${plan.stopLoss}",
                            plan.tp3Price < plan.tp2Price &&
                                plan.tp2Price < plan.tp1Price &&
                                plan.tp1Price < plan.marketEntry &&
                                plan.marketEntry < plan.pullbackEntry &&
                                plan.pullbackEntry <= plan.deepPullbackEntry &&
                                plan.deepPullbackEntry < plan.stopLoss
                        )
                    }
                }
            }
        }
    }
}
