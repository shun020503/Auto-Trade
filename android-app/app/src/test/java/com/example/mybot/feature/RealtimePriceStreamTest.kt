package com.example.mybot.feature

import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.network.BinanceWebSocketManager
import com.example.mybot.core.network.MiniTickerTick
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.MultiCryptoExchangeStrategy
import com.example.mybot.feature.exchange.domain.DefaultExchangeStrategyRegistry
import com.example.mybot.feature.settings.data.DefaultSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Deterministic offline verification suite for real-time Binance streaming prices:
 * - `!miniTicker@arr` JSONArray parser (`BTCUSDT`, `ETHUSDT`, `SOLUSDT`, live 24h % change)
 * - Immediate propagation of active ticks & `!miniTicker@arr` batches to `_livePrice`, `_candles`,
 *   `_tickers`, `latestPrices`, and `onFastTickPrices` (open-position mark price & PnL)
 * - Stale-WebSocket REST fallback watchdog detection (`shouldPollActiveRest`).
 */
class RealtimePriceStreamTest {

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

    @Test
    fun parseMiniTickerArray_extractsAllUsdtPairsAndComputesExact24hChange() {
        val rawPayload = JSONArray(
            """
            [
              {"e":"24hrMiniTicker","E":1797086500000,"s":"BTCUSDT","c":"95400.50","o":"90000.00","h":"96000.00","l":"89500.00","v":"12345.6","q":"1150000000.0"},
              {"e":"24hrMiniTicker","E":1797086500000,"s":"ETHUSDT","c":"3150.00","o":"3200.00","h":"3250.00","l":"3100.00","v":"88000.0","q":"278000000.0"},
              {"e":"24hrMiniTicker","E":1797086500000,"s":"ETHBTC","c":"0.033","o":"0.034","h":"0.035","l":"0.032","v":"100","q":"3.3"},
              {"e":"24hrMiniTicker","E":1797086500000,"s":"BADUSDT","c":"0","o":"1","h":"1","l":"1","v":"0","q":"0"}
            ]
            """.trimIndent()
        )

        val parsed = BinanceWebSocketManager.parseMiniTickerArray(rawPayload)
        assertEquals(2, parsed.size)

        val btc = parsed["BTC/USDT"]
        assertNotNull(btc)
        assertEquals(95400.50, btc!!.price, 1e-6)
        assertEquals(96000.00, btc.high24h, 1e-6)
        assertEquals(89500.00, btc.low24h, 1e-6)
        assertEquals(1_150_000_000.0, btc.quoteVolume, 1e-2)
        assertEquals(((95400.50 - 90000.0) / 90000.0) * 100.0, btc.change24hPct, 1e-6)

        val eth = parsed["ETH/USDT"]
        assertNotNull(eth)
        assertEquals(3150.00, eth!!.price, 1e-6)
        assertEquals(((3150.0 - 3200.0) / 3200.0) * 100.0, eth.change24hPct, 1e-6)
    }

    @Test
    fun marketRepository_liveTicksAndMiniTickerBatch_syncLivePriceCandlesTickersAndPositionsImmediately() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_realtime_stream_test").toFile()
        val sampleKlines = buildString {
            append("[")
            val baseTs = 1797000000000L
            for (i in 0 until 40) {
                if (i > 0) append(",")
                val c = 90000.0 + i * 20.0
                append("[${baseTs + i * 14_400_000L},\"$c\",\"${c + 50}\",\"${c - 50}\",\"$c\",\"500.0\"]")
            }
            append("]")
        }
        val sampleTickers = """
            [
              {"symbol":"BTCUSDT","lastPrice":"90780.00","priceChangePercent":"1.20","highPrice":"91200.00","lowPrice":"89500.00","quoteVolume":"1200000000"},
              {"symbol":"ETHUSDT","lastPrice":"3200.00","priceChangePercent":"0.80","highPrice":"3250.00","lowPrice":"3150.00","quoteVolume":"500000000"},
              {"symbol":"SOLUSDT","lastPrice":"210.00","priceChangePercent":"2.10","highPrice":"215.00","lowPrice":"204.00","quoteVolume":"250000000"}
            ]
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("klines") -> jsonResponse(req, 200, sampleKlines)
                    url.contains("ticker/24hr") -> jsonResponse(req, 200, sampleTickers)
                    else -> jsonResponse(req, 200, """{"price":"90800.00"}""")
                }
            })
            .build()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val logger = DefaultAppLogger(isDebugBuild = true)
            val dispatchers = UnconfinedDispatchers()
            val navBus = DefaultAppNavigationBus()
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(
                listOf(
                    binance,
                    mt5,
                    MultiCryptoExchangeStrategy(TradingPlatform.BYBIT, binance, client, dispatchers, logger, analysisEngine),
                    MultiCryptoExchangeStrategy(TradingPlatform.OKX, binance, client, dispatchers, logger, analysisEngine),
                    MultiCryptoExchangeStrategy(TradingPlatform.BITGET, binance, client, dispatchers, logger, analysisEngine)
                )
            )
            val vault = CredentialVault.inMemory(logger)
            val store = BotStateStore(tempDir, logger)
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

            var pushedPrices: Map<String, Double> = emptyMap()
            marketRepo.onFastTickPrices = { map -> pushedPrices = map }

            // Initial REST load populates candles + 3 tickers (BTC, ETH, SOL)
            val refreshRes = marketRepo.refreshNow(forceOhlcv = true)
            assertTrue(refreshRes.isSuccess)
            assertEquals(3, marketRepo.tickers.value.size)

            // Before any WebSocket ticks arrive, REST fallback polling MUST be active
            assertTrue("Stale/unconnected WS must allow REST fallback polling", marketRepo.shouldPollActiveRest())

            // 1. Live active BTC tick updates _livePrice, active candle tail, AND BTC row in _tickers!
            marketRepo.ingestRealtimePriceTick("BTC/USDT", 91_450.75, fromWebSocket = true)
            assertEquals(91_450.75, marketRepo.livePrice.value.price, 1e-6)
            assertEquals(1, marketRepo.livePrice.value.direction)
            assertEquals(91_450.75, marketRepo.candles.value.last().close, 1e-6)
            assertEquals(
                91_450.75,
                marketRepo.tickers.value.first { it.symbol == "BTC/USDT" }.price,
                1e-6
            )
            assertEquals(91_450.75, pushedPrices["BTC/USDT"] ?: 0.0, 1e-6)

            // 2. Live !miniTicker@arr batch updates ALL non-active coins (ETH, SOL) in _tickers & latestPrices!
            marketRepo.ingestMiniTickersBatch(
                mapOf(
                    "ETH/USDT" to MiniTickerTick("ETH/USDT", 3_275.50, 3_200.0, 3_290.0, 3_150.0, 520_000_000.0),
                    "SOL/USDT" to MiniTickerTick("SOL/USDT", 218.25, 210.0, 220.0, 204.0, 290_000_000.0)
                )
            )
            val ethRow = marketRepo.tickers.value.first { it.symbol == "ETH/USDT" }
            val solRow = marketRepo.tickers.value.first { it.symbol == "SOL/USDT" }
            assertEquals(3_275.50, ethRow.price, 1e-6)
            assertEquals(((3_275.50 - 3_200.0) / 3_200.0) * 100.0, ethRow.change24h, 1e-6)
            assertEquals(218.25, solRow.price, 1e-6)
            assertEquals(3_275.50, marketRepo.getLatestPriceMap()["ETH/USDT"] ?: 0.0, 1e-6)
            assertEquals(218.25, marketRepo.getLatestPriceMap()["SOL/USDT"] ?: 0.0, 1e-6)

            // 3. Stale WS watchdog check: if > 3.5s elapses without any WS frame, REST fallback activates
            val futureStaleMs = System.currentTimeMillis() + 10_000L
            assertTrue(
                "Silent WS > 3.5s must re-enable REST fallback automatically",
                marketRepo.shouldPollActiveRest(nowMs = futureStaleMs)
            )
            // Verify non-Binance platforms ALWAYS use REST polling
            val mt5Switch = marketRepo.switchPlatform(TradingPlatform.MT5)
            assertTrue(mt5Switch.isSuccess)
            assertTrue(marketRepo.shouldPollActiveRest())
            assertFalse(marketRepo.session.value.platform == TradingPlatform.BINANCE)
        } finally {
            marketRepoCleanup(scope, client, tempDir)
        }
    }

    private fun marketRepoCleanup(scope: CoroutineScope, client: OkHttpClient, dir: java.io.File) {
        scope.cancel()
        client.dispatcher.executorService.shutdownNow()
        dir.deleteRecursively()
    }
}
