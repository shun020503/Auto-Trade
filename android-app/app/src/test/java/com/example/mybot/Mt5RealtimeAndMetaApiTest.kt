package com.example.mybot

import android.content.ContextWrapper
import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.errorOrNull
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.DefaultAppNavigationBus
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.storage.CredentialVault
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.exchange.data.DefaultMarketRepository
import com.example.mybot.feature.exchange.data.Mt5ExchangeStrategy
import com.example.mybot.feature.exchange.data.TrackedPositionRef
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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 100% offline JVM unit test suite for Track 1:
 * - MT5 strict unknown/cross-platform symbol rejection (zero fake $100.0 price or candle fabrication)
 * - Swissquote Institutional Spot BBO JSON parser, profile priority (`standard > prime > premium`),
 *   mid/spread math, stale weekend (> 10 min) timestamp guard, and PAXG weekend fallback
 * - MetaApi Cloud Direct URL/region sanitization, broker symbol & timeframe mapping, REST parsers
 *   (account info, current price, candles, positions), header redaction, and diagnostics transitions
 * - Settings validation for incomplete MetaApi credentials (`METAAPI_INCOMPLETE_CREDS`)
 * - `DefaultMarketRepository.runFastTickCycle` cross-platform isolation (ignoring Binance positions on MT5)
 * - `ChartStructureOverlayBuilder` Spot BBO HUD vs `isLiveExness` price lines & `timeframeSec`/`nowSec`
 * - `TradingViewLightweightHtml.buildHtml()` live tick, pending tick buffer, badge, and bar-rollover checks
 */
class Mt5RealtimeAndMetaApiTest {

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
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(500, TimeUnit.MILLISECONDS)
            .addInterceptor(interceptor)
            .build()

    private fun buildRejectAllClient(): OkHttpClient = buildOfflineClient(
        Interceptor { chain ->
            throw IOException("Network disabled in offline test: ${chain.request().url}")
        }
    )

    private fun buildMt5Strategy(
        client: OkHttpClient = buildRejectAllClient(),
        logger: DefaultAppLogger = DefaultAppLogger(isDebugBuild = true)
    ): Pair<Mt5ExchangeStrategy, DefaultAppLogger> {
        val dispatchers = UnconfinedDispatchers()
        val analysisEngine = DefaultAnalysisEngine()
        val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
        val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
        return mt5 to logger
    }

    private fun buildSampleCandles(
        count: Int = 30,
        startPrice: Double = 2645.0,
        stepPerBar: Double = 0.4,
        startTsMs: Long = 1_760_000_000_000L,
        intervalMs: Long = 900_000L
    ): List<Candle> {
        val out = ArrayList<Candle>(count)
        var px = startPrice
        for (i in 0 until count) {
            val open = px
            val close = px + stepPerBar
            val high = maxOf(open, close) + 0.6
            val low = minOf(open, close) - 0.5
            out.add(
                Candle(
                    timestampMs = startTsMs + i * intervalMs,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = 1200.0
                )
            )
            px = close
        }
        return out
    }

    // =========================================================================
    // 1. ZERO FAKE $100.0 FALLBACK ON UNKNOWN / LEAKED BINANCE SYMBOLS
    // =========================================================================

    @Test
    fun mt5FetchCurrentPrice_rejectsLeakedBinanceAndUnknownSymbols_neverReturns100() = runBlocking {
        val requestedUrls = CopyOnWriteArrayList<String>()
        val client = buildOfflineClient(
            Interceptor { chain ->
                requestedUrls.add(chain.request().url.toString())
                throw IOException("Unexpected network call for rejected symbol")
            }
        )
        try {
            val (mt5, _) = buildMt5Strategy(client)
            val rejectedSymbols = listOf("CYS/USDT", "BTW/USDT", "cys/usdt", "UNKNOWN/EUR", "FAKECOIN", "", "   ")

            for (sym in rejectedSymbols) {
                val res = mt5.fetchCurrentPrice(sym, MarketMode.FUTURES)
                assertTrue("Expected Failure for '$sym', got $res", res.isFailure)
                assertNotEquals("Must NEVER return fake 100.0 for '$sym'", 100.0, res.getOrNull() ?: -1.0, 1e-6)
                val err = res.errorOrNull()
                assertNotNull("Expected AppError for '$sym'", err)
                assertEquals("Expected MT5_UNKNOWN_SYMBOL for '$sym'", "MT5_UNKNOWN_SYMBOL", err!!.errorCode)
            }
            assertTrue("Rejected symbols must never trigger outbound HTTP calls: $requestedUrls", requestedUrls.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun mt5FetchCandles_rejectsLeakedBinanceAndUnknownSymbols_neverFabricates100Candles() = runBlocking {
        val requestedUrls = CopyOnWriteArrayList<String>()
        val client = buildOfflineClient(
            Interceptor { chain ->
                requestedUrls.add(chain.request().url.toString())
                throw IOException("Unexpected network call for rejected candle symbol")
            }
        )
        try {
            val (mt5, _) = buildMt5Strategy(client)
            for (sym in listOf("CYS/USDT", "BTW/USDT", "PEPE1000/USDT", "NO_SUCH_PAIR", "")) {
                val res = mt5.fetchCandles(sym, "15m", 60, MarketMode.FUTURES)
                assertTrue("Expected Failure for fetchCandles('$sym'), got $res", res.isFailure)
                assertNull("Must NEVER fabricate candles for '$sym'", res.getOrNull())
                assertEquals("MT5_UNKNOWN_SYMBOL", res.errorOrNull()?.errorCode)
            }
            assertTrue("Rejected candle symbols must never hit network: $requestedUrls", requestedUrls.isEmpty())
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 2. SWISSQUOTE BBO PARSING, PROFILE PRIORITY, MID/SPREAD & STALENESS GUARD
    // =========================================================================

    @Test
    fun parseSwissquoteBboResponse_parsesXauAndEur_prefersStandardOverPrimeAndPremium_andRejectsMalformed() {
        val client = buildRejectAllClient()
        try {
            val (mt5, _) = buildMt5Strategy(client)

            // Realistic Swissquote JSON array for XAU/USD with standard listed LAST
            val xauJson = """
                [
                  {
                    "topo": { "platform": "MT4", "server": "Live1" },
                    "spreadProfilePrices": [
                      { "spreadProfile": "premium", "bidSpread": 10.0, "askSpread": 10.0, "bid": 2651.15, "ask": 2651.35 },
                      { "spreadProfile": "prime",   "bidSpread": 15.0, "askSpread": 15.0, "bid": 2651.10, "ask": 2651.40 },
                      { "spreadProfile": "standard","bidSpread": 25.0, "askSpread": 25.0, "bid": 2651.00, "ask": 2651.50 }
                    ],
                    "ts": 1760000123456
                  }
                ]
            """.trimIndent()

            val xauSnap = mt5.parseSwissquoteBboResponse(xauJson, "XAU/USD")
            assertNotNull("Expected valid XAU/USD Swissquote snapshot", xauSnap)
            assertEquals("XAU/USD", xauSnap!!.symbol)
            assertEquals(2651.00, xauSnap.bid, 1e-6)
            assertEquals(2651.50, xauSnap.ask, 1e-6)
            assertEquals(0.50, xauSnap.spread, 1e-6)
            val xauMid = (xauSnap.bid + xauSnap.ask) / 2.0
            assertEquals(2651.25, xauMid, 1e-6)
            assertEquals(1760000123456L, xauSnap.timestampMs)
            assertFalse("Swissquote Spot BBO must set isLiveExness = false", xauSnap.isLiveExness)

            // EUR/USD payload with prime and premium (no standard) -> must pick prime over premium
            val eurJson = """
                [
                  {
                    "topo": { "platform": "MT5", "server": "Live2" },
                    "spreadProfilePrices": [
                      { "spreadProfile": "premium", "bid": 1.08420, "ask": 1.08430 },
                      { "spreadProfile": "prime",   "bid": 1.08415, "ask": 1.08435 }
                    ],
                    "ts": 1760000500
                  }
                ]
            """.trimIndent()

            val eurSnap = mt5.parseSwissquoteBboResponse(eurJson, "EUR/USD")
            assertNotNull("Expected valid EUR/USD Swissquote snapshot", eurSnap)
            assertEquals("EUR/USD", eurSnap!!.symbol)
            assertEquals(1.08415, eurSnap.bid, 1e-6)
            assertEquals(1.08435, eurSnap.ask, 1e-6)
            assertEquals(0.00020, eurSnap.spread, 1e-7)
            assertEquals(1.08425, (eurSnap.bid + eurSnap.ask) / 2.0, 1e-7)
            assertEquals("Seconds timestamp must convert to ms", 1760000500_000L, eurSnap.timestampMs)
            assertFalse(eurSnap.isLiveExness)

            // Malformed / zero / negative / NaN payloads must return null
            val badPayloads = listOf(
                "",
                "   ",
                "not-json",
                "[]",
                "{}",
                """[{"spreadProfilePrices":[]}]""",
                """[{"spreadProfilePrices":[{"spreadProfile":"standard","bid":0,"ask":2650.0}],"ts":1760000123456}]""",
                """[{"spreadProfilePrices":[{"spreadProfile":"standard","bid":2650.0,"ask":-1.0}],"ts":1760000123456}]""",
                """[{"spreadProfilePrices":[{"spreadProfile":"standard","bid":"NaN","ask":"Infinity"}],"ts":1760000123456}]"""
            )
            for ((idx, bad) in badPayloads.withIndex()) {
                assertNull("Malformed Swissquote payload #$idx must return null", mt5.parseSwissquoteBboResponse(bad, "XAU/USD"))
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun isSwissquoteTimestampFresh_acceptsRecentAndRejectsStaleWeekendTimestamps() {
        val client = buildRejectAllClient()
        try {
            val (mt5, _) = buildMt5Strategy(client)
            val nowMs = 1_760_000_000_000L
            val tenMinMs = 10L * 60L * 1000L

            assertTrue("5s old timestamp must be fresh", mt5.isSwissquoteTimestampFresh(nowMs - 5_000L, nowMs))
            assertTrue("Exact 10 min boundary must be fresh", mt5.isSwissquoteTimestampFresh(nowMs - tenMinMs, nowMs))
            assertFalse("10 min + 1 ms must be stale", mt5.isSwissquoteTimestampFresh(nowMs - tenMinMs - 1L, nowMs))
            assertFalse("Weekend 48h old timestamp must be stale", mt5.isSwissquoteTimestampFresh(nowMs - 48L * 3600L * 1000L, nowMs))
            assertFalse("Zero timestamp must be rejected", mt5.isSwissquoteTimestampFresh(0L, nowMs))
            assertFalse("Negative timestamp must be rejected", mt5.isSwissquoteTimestampFresh(-5_000L, nowMs))
            assertFalse("Far-future skew (>10m) must be rejected", mt5.isSwissquoteTimestampFresh(nowMs + tenMinMs + 60_000L, nowMs))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun mt5FetchCurrentPrice_usesFreshSwissquoteBbo_andFallsBackToPaxgWhenWeekendStale() = runBlocking {
        var serveStaleWeekend = false
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                when {
                    host.contains("swissquote.com") && path.endsWith("/XAU/USD") -> {
                        val ts = if (serveStaleWeekend) {
                            System.currentTimeMillis() - (24L * 3600L * 1000L)
                        } else {
                            System.currentTimeMillis() - 1_500L
                        }
                        val body = """
                            [
                              {
                                "spreadProfilePrices": [
                                  {"spreadProfile":"standard","bid":2654.20,"ask":2654.60}
                                ],
                                "ts": $ts
                              }
                            ]
                        """.trimIndent()
                        jsonResponse(req, 200, body)
                    }
                    host.contains("binance") && path.endsWith("/ticker/price") -> {
                        jsonResponse(req, 200, """{"symbol":"PAXGUSDT","price":"2661.80"}""")
                    }
                    else -> throw IOException("Unexpected request: ${req.url}")
                }
            }
        )
        try {
            val (mt5, _) = buildMt5Strategy(client)

            // 1) Weekday fresh Swissquote BBO
            val freshRes = mt5.fetchCurrentPrice("XAU/USD", MarketMode.FUTURES)
            assertTrue("Expected fresh Swissquote price", freshRes.isSuccess)
            assertEquals(2654.40, freshRes.getOrNull()!!, 1e-6)
            assertFalse(mt5.isGoldUsingPaxgFallback())
            assertEquals("SPOT BBO LIVE", mt5.resolveLiveFeedBadge("XAU/USD"))
            val snap = mt5.getExnessQuoteSnapshot("XAU/USD")
            assertNotNull(snap)
            assertFalse("Spot BBO snapshot must have isLiveExness = false", snap!!.isLiveExness)
            assertEquals(0.40, snap.spread, 1e-6)

            // 2) Weekend stale Swissquote -> must fall back to Binance PAXG/USDT
            serveStaleWeekend = true
            // Use fresh strategy instance to avoid 700ms Swissquote TTL cache hit
            val (mt5Weekend, _) = buildMt5Strategy(client)
            val weekendRes = mt5Weekend.fetchCurrentPrice("XAU/USD", MarketMode.FUTURES)
            assertTrue("Expected PAXG fallback price on stale weekend Swissquote", weekendRes.isSuccess)
            assertEquals(2661.80, weekendRes.getOrNull()!!, 1e-6)
            assertTrue("Gold must mark PAXG fallback active on stale weekend quote", mt5Weekend.isGoldUsingPaxgFallback())
            assertEquals("BINANCE WS", mt5Weekend.resolveLiveFeedBadge("XAU/USD"))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 3. METAAPI REGION SANITIZATION, URLS, BROKER SYMBOL & TIMEFRAME MAPPING
    // =========================================================================

    @Test
    fun metaApiSanitizationAndMappingHelpers_handleValidAndAdversarialInputsSafely() {
        val client = buildRejectAllClient()
        try {
            val (mt5, _) = buildMt5Strategy(client)

            // Region sanitization — valid cases
            assertEquals("london", mt5.sanitizeMetaApiRegion("london"))
            assertEquals("singapore", mt5.sanitizeMetaApiRegion("  SINGAPORE  "))
            assertEquals("new-york", mt5.sanitizeMetaApiRegion("New-York"))
            assertEquals("vint-hill", mt5.sanitizeMetaApiRegion("vint-hill"))

            // Region sanitization — adversarial URL/host/path injection attempts must fall back to "london"
            val adversarialRegions = listOf(
                "",
                "   ",
                "a",
                "-london",
                "london-",
                "london.attacker.com",
                "london@attacker.com",
                "london/../../admin",
                "london?evil=1",
                "london#fragment",
                "london:8443",
                "lon don",
                "london\r\nX-Injected: 1",
                "a".repeat(33)
            )
            for (bad in adversarialRegions) {
                assertEquals("Adversarial region '$bad' must sanitize to london", "london", mt5.sanitizeMetaApiRegion(bad))
                assertEquals(
                    "https://mt-client-api-v1.london.agiliumtrade.ai",
                    mt5.metaApiClientBaseUrl(bad)
                )
                assertEquals(
                    "https://mt-market-data-client-api-v1.london.agiliumtrade.ai",
                    mt5.metaApiMarketDataBaseUrl(bad)
                )
            }

            // Valid region URL construction
            assertEquals(
                "https://mt-client-api-v1.singapore.agiliumtrade.ai",
                mt5.metaApiClientBaseUrl("SINGAPORE")
            )
            assertEquals(
                "https://mt-market-data-client-api-v1.new-york.agiliumtrade.ai",
                mt5.metaApiMarketDataBaseUrl("new-york")
            )

            // Broker symbol resolution (Exness index/commodity map + suffix handling)
            assertEquals("XAUUSDm", mt5.resolveBrokerSymbol("XAU/USD", "m"))
            assertEquals("XAUUSD", mt5.resolveBrokerSymbol("XAU/USD", ""))
            assertEquals("USOILm", mt5.resolveBrokerSymbol("WTI/USD", "m"))
            assertEquals("USTECc", mt5.resolveBrokerSymbol("NAS100", "c"))
            assertEquals("US500m", mt5.resolveBrokerSymbol("SPX500", "m"))
            assertEquals("US30", mt5.resolveBrokerSymbol("US30", ""))
            assertEquals("EURUSDm", mt5.resolveBrokerSymbol("eur/usd", "  m  "))
            assertEquals("XAUUSD12345678", mt5.resolveBrokerSymbol("XAU/USD", "123456789012"))

            // MetaApi timeframe mapping
            assertEquals("1m", mt5.mapMetaApiTimeframe("1m"))
            assertEquals("5m", mt5.mapMetaApiTimeframe("5M"))
            assertEquals("15m", mt5.mapMetaApiTimeframe(" 15m "))
            assertEquals("30m", mt5.mapMetaApiTimeframe("30m"))
            assertEquals("1h", mt5.mapMetaApiTimeframe("1h"))
            assertEquals("1h", mt5.mapMetaApiTimeframe("60m"))
            assertEquals("4h", mt5.mapMetaApiTimeframe("4H"))
            assertEquals("1d", mt5.mapMetaApiTimeframe("1D"))
            assertEquals("1h", mt5.mapMetaApiTimeframe("invalid_tf"))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 4. METAAPI CLOUD REST PARSERS (ACCOUNT, PRICE, CANDLES, POSITIONS)
    // =========================================================================

    @Test
    fun parseMetaApiAccountInfo_currentPrice_candles_andPositions_parseRealisticPayloadsCleanly() {
        val client = buildRejectAllClient()
        try {
            val (mt5, _) = buildMt5Strategy(client)

            // 1) Account Info
            val accJson = """
                {
                  "broker": "Exness Technologies Ltd",
                  "server": "Exness-MT5Real7",
                  "login": "98765432",
                  "currency": "USD",
                  "balance": 4820.75,
                  "equity": 4915.40,
                  "margin": 240.00,
                  "freeMargin": 4675.40,
                  "leverage": 500
                }
            """.trimIndent()
            val acc = mt5.parseMetaApiAccountInfo(accJson)
            assertNotNull(acc)
            assertEquals("Exness Technologies Ltd", acc!!.broker)
            assertEquals("Exness-MT5Real7", acc.server)
            assertEquals("98765432", acc.login)
            assertEquals("USD", acc.currency)
            assertEquals(4820.75, acc.balance, 1e-6)
            assertEquals(4915.40, acc.equity, 1e-6)
            assertEquals(240.00, acc.margin, 1e-6)
            assertEquals(4675.40, acc.freeMargin, 1e-6)
            assertEquals(500, acc.leverage)
            assertNull("Malformed account JSON must return null", mt5.parseMetaApiAccountInfo("not-json"))
            assertNull("Missing balance/equity must return null", mt5.parseMetaApiAccountInfo("""{"broker":"Exness"}"""))

            // 2) Current Price
            val priceJson = """
                {
                  "symbol": "XAUUSDm",
                  "bid": 2652.10,
                  "ask": 2652.38,
                  "time": "2026-05-01T10:15:30.000Z",
                  "brokerTime": "2026-05-01 13:15:30.000"
                }
            """.trimIndent()
            val quote = mt5.parseMetaApiCurrentPrice(priceJson, "XAU/USD")
            assertNotNull(quote)
            assertEquals("XAU/USD", quote!!.symbol)
            assertEquals(2652.10, quote.bid, 1e-6)
            assertEquals(2652.38, quote.ask, 1e-6)
            assertEquals(0.28, quote.spread, 1e-6)
            assertTrue("MetaApi current price must set isLiveExness = true", quote.isLiveExness)
            assertTrue("ISO timestamp must parse to positive epoch ms", quote.timestampMs > 1_700_000_000_000L)
            assertNull("Zero price must return null", mt5.parseMetaApiCurrentPrice("""{"bid":0,"ask":0}""", "XAU/USD"))

            // 3) Historical Candles — intentionally unsorted + 1 invalid bar skipped
            val candlesJson = """
                [
                  {"time":"2026-05-01T12:00:00.000Z","open":2655.0,"high":2660.5,"low":2653.2,"close":2658.4,"tickVolume":420},
                  {"time":"2026-05-01T08:00:00+00:00","open":2648.0,"high":2652.0,"low":2645.5,"close":2650.1,"tickVolume":310},
                  {"time":"2026-05-01T10:00:00.000Z","open":2650.1,"high":2656.0,"low":2649.0,"close":2655.0,"tickVolume":380},
                  {"time":"2026-05-01T14:00:00.000Z","open":0.0,"high":2660.0,"low":2650.0,"close":2655.0,"tickVolume":100}
                ]
            """.trimIndent()
            val candles = mt5.parseMetaApiCandles(candlesJson)
            assertEquals("Invalid open=0 bar must be skipped", 3, candles.size)
            assertTrue("Candles must be strictly chronological", candles[0].timestampMs < candles[1].timestampMs)
            assertTrue("Candles must be strictly chronological", candles[1].timestampMs < candles[2].timestampMs)
            assertEquals(2648.0, candles[0].open, 1e-6)
            assertEquals(2658.4, candles[2].close, 1e-6)
            assertEquals(420.0, candles[2].volume, 1e-6)
            assertTrue("Malformed candles JSON must return empty list", mt5.parseMetaApiCandles("bad").isEmpty())

            // 4) Open Positions
            val positionsJson = """
                [
                  {
                    "id": "55019283",
                    "symbol": "XAUUSDm",
                    "type": "POSITION_TYPE_BUY",
                    "volume": 0.10,
                    "openPrice": 2640.50,
                    "currentPrice": 2652.20,
                    "stopLoss": 2630.00,
                    "takeProfit": 2670.00,
                    "time": "2026-05-01T07:30:00.000Z",
                    "brokerTime": "2026-05-01 10:30:00.000"
                  },
                  {
                    "id": "55019284",
                    "symbol": "EURUSDm",
                    "type": "POSITION_TYPE_SELL",
                    "volume": 0.25,
                    "openPrice": 1.08600,
                    "currentPrice": 1.08420,
                    "stopLoss": 1.09000,
                    "takeProfit": 1.08000,
                    "time": "2026-05-01T08:00:00.000Z"
                  }
                ]
            """.trimIndent()
            val positions = mt5.parseMetaApiPositions(positionsJson)
            assertEquals(2, positions.size)

            val goldPos = positions[0]
            assertEquals("metaapi_55019283", goldPos.id)
            assertEquals("XAU/USD", goldPos.symbol)
            assertEquals(TradeSide.LONG, goldPos.side)
            assertEquals(0.10, goldPos.amount, 1e-6)
            assertEquals(2640.50, goldPos.entryPrice, 1e-6)
            assertEquals(2652.20, goldPos.markPrice, 1e-6)
            assertEquals(2630.00, goldPos.stopLoss, 1e-6)
            assertEquals(2670.00, goldPos.takeProfit, 1e-6)
            assertEquals("METAAPI_CLOUD", goldPos.entryOrderId)
            assertTrue("MetaApi position must set syncedFromExchange = true", goldPos.syncedFromExchange)
            assertTrue("MetaApi position must set isLotUnit = true", goldPos.isLotUnit)
            assertTrue("Entry time must be populated", goldPos.entryTime.isNotBlank())

            val eurPos = positions[1]
            assertEquals("metaapi_55019284", eurPos.id)
            assertEquals("EUR/USD", eurPos.symbol)
            assertEquals(TradeSide.SHORT, eurPos.side)
            assertTrue(eurPos.syncedFromExchange)
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 5. CONFIGURE LIVE FEED BRIDGE & DIAGNOSTICS (METAAPI VS BRIDGE VS SPOT BBO)
    // =========================================================================

    @Test
    fun configureLiveFeedBridge_updatesDiagnosticsAcrossMetaApi_bridge_andSwissquoteSpotBbo_withoutLeakingToken() = runBlocking {
        val secretToken = "eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9_SUPER_SECRET_METAAPI_TOKEN_999"
        val accountId = "e2f4a6b8-1122-3344-5566-778899aabbcc"
        val capturedAuthHeaders = CopyOnWriteArrayList<String>()
        val capturedUrls = CopyOnWriteArrayList<String>()

        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                capturedUrls.add(req.url.toString())
                req.header("auth-token")?.let { capturedAuthHeaders.add(it) }
                val host = req.url.host
                val path = req.url.encodedPath
                when {
                    host == "mt-client-api-v1.singapore.agiliumtrade.ai" && path.endsWith("/account-information") ->
                        jsonResponse(
                            req,
                            200,
                            """{"broker":"Exness","server":"Exness-MT5Real7","login":"123456","currency":"USD","balance":3500.0,"equity":3560.0,"margin":100.0,"freeMargin":3460.0,"leverage":200}"""
                        )
                    host == "127.0.0.1" && path.endsWith("/api/health") ->
                        jsonResponse(req, 200, """{"mt5_exness_connected":true,"balance":8250.0}""")
                    else -> jsonResponse(req, 404, """{"message":"Not Found"}""")
                }
            }
        )
        try {
            val (mt5, logger) = buildMt5Strategy(client)

            // 1) Default Swissquote Spot BBO diagnostics (no bridge, no MetaApi)
            mt5.configureLiveFeedBridge(bridgeUrl = "", exnessSuffix = "m", apiToken = "", accountId = "", region = "london")
            val spotDiag = mt5.getDiagnostics(PlatformCredentials())
            assertFalse(spotDiag.bridgeConnected)
            assertFalse(spotDiag.hasCloudApiConnected)
            assertFalse(spotDiag.exnessLiveFeedActive)
            assertEquals(-10003, spotDiag.errorCode)
            assertTrue("Spot diagnostics must mention Swissquote Spot BBO", spotDiag.liveFeedSource.contains("Swissquote Spot BBO"))
            assertEquals("london", spotDiag.cloudRegion)

            // Empty MT5 MAINNET verifyCredentials -> MT5_IPC_-10003 with autoFallbackToDemo = true
            val emptyMainVerify = mt5.verifyCredentials(AccountEnv.MAINNET, PlatformCredentials())
            assertTrue(emptyMainVerify.isFailure)
            val ipcErr = emptyMainVerify.errorOrNull() as? AppError.AuthError
            assertNotNull("Expected AuthError for empty MT5 MAINNET creds", ipcErr)
            assertEquals("MT5_IPC_-10003", ipcErr!!.errorCode)
            assertTrue(ipcErr.autoFallbackToDemo)

            // 2) MetaApi Cloud Direct mode
            val cloudCreds = PlatformCredentials(
                mt5ApiToken = secretToken,
                mt5AccountId = accountId,
                mt5Region = "singapore",
                exnessSymbolSuffix = "m"
            )
            mt5.configureLiveFeedBridge(
                bridgeUrl = "",
                exnessSuffix = "m",
                apiToken = secretToken,
                accountId = accountId,
                region = "singapore"
            )
            assertTrue(mt5.hasActiveDirectTransport())
            val verifyCloudRes = mt5.verifyCredentials(AccountEnv.MAINNET, cloudCreds)
            assertTrue("MetaApi verifyCredentials must succeed: $verifyCloudRes", verifyCloudRes.isSuccess)
            assertEquals(3500.0, verifyCloudRes.getOrNull()!!.second!!, 1e-6)

            val cloudDiag = mt5.getDiagnostics(cloudCreds)
            assertTrue("MetaApi diagnostics must report hasCloudApiConnected = true", cloudDiag.hasCloudApiConnected)
            assertFalse(cloudDiag.bridgeConnected)
            assertTrue(cloudDiag.exnessLiveFeedActive)
            assertEquals(0, cloudDiag.errorCode)
            assertEquals("singapore", cloudDiag.cloudRegion)
            assertTrue("Expected MetaApi feed label, got: ${cloudDiag.liveFeedSource}", cloudDiag.liveFeedSource.contains("MetaApi Cloud"))
            assertEquals("METAAPI LIVE", mt5.resolveLiveFeedBadge("XAU/USD"))
            assertTrue("MetaApi request must send auth-token header", capturedAuthHeaders.contains(secretToken))
            assertTrue("MetaApi auth-token must NEVER appear in request URL", capturedUrls.none { it.contains(secretToken) })
            assertTrue("MetaApi auth-token must NEVER appear in logger ring buffer", logger.logs.value.none { it.message.contains(secretToken) })

            // 3) Switch to Exness PC/VPS Bridge mode (clears MetaApi cloud state)
            val bridgeUrl = "http://127.0.0.1:8787"
            val bridgeCreds = PlatformCredentials(mt5BridgeUrl = bridgeUrl, exnessSymbolSuffix = "m")
            mt5.configureLiveFeedBridge(bridgeUrl = bridgeUrl, exnessSuffix = "m", apiToken = "", accountId = "", region = "london")
            val verifyBridgeRes = mt5.verifyCredentials(AccountEnv.MAINNET, bridgeCreds)
            assertTrue("Bridge verifyCredentials must succeed: $verifyBridgeRes", verifyBridgeRes.isSuccess)

            val bridgeDiag = mt5.getDiagnostics(bridgeCreds)
            assertTrue("Bridge diagnostics must report bridgeConnected = true", bridgeDiag.bridgeConnected)
            assertFalse("Clearing MetaApi must set hasCloudApiConnected = false", bridgeDiag.hasCloudApiConnected)
            assertTrue(bridgeDiag.exnessLiveFeedActive)
            assertEquals(0, bridgeDiag.errorCode)
            assertEquals(bridgeUrl, bridgeDiag.bridgeUrl)
            assertTrue("Expected Bridge feed label, got: ${bridgeDiag.liveFeedSource}", bridgeDiag.liveFeedSource.contains("Exness MT5 Bridge"))
            assertEquals("EXNESS LIVE", mt5.resolveLiveFeedBadge("XAU/USD"))

            // 4) Clear Bridge -> reverts cleanly back to Swissquote Spot BBO
            mt5.configureLiveFeedBridge(bridgeUrl = "", exnessSuffix = "m", apiToken = "", accountId = "", region = "london")
            val revertedDiag = mt5.getDiagnostics(PlatformCredentials())
            assertFalse(revertedDiag.bridgeConnected)
            assertFalse(revertedDiag.hasCloudApiConnected)
            assertEquals(-10003, revertedDiag.errorCode)
            assertTrue(revertedDiag.liveFeedSource.contains("Swissquote Spot BBO"))
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 6. SETTINGS REPOSITORY — REJECT INCOMPLETE METAAPI CREDENTIALS
    // =========================================================================

    @Test
    fun defaultSettingsRepository_rejectsIncompleteMetaApiCredentials_withMetaApiIncompleteCreds() = runBlocking {
        val client = buildRejectAllClient()
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val mt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)
            val registry = DefaultExchangeStrategyRegistry(listOf(binance, mt5))
            val vault = CredentialVault.inMemory(logger)
            val settingsRepo = DefaultSettingsRepository(vault, registry, dispatchers, logger)

            val tokenOnly = PlatformCredentials(mt5ApiToken = "valid-metaapi-token-only", mt5AccountId = "")
            val accountIdOnly = PlatformCredentials(mt5ApiToken = "", mt5AccountId = "e2f4a6b8-1122-3344-5566-778899aabbcc")

            for (env in listOf(AccountEnv.MAINNET, AccountEnv.TESTNET)) {
                val verifyTokenOnly = settingsRepo.verifyCredentials(TradingPlatform.MT5, env, tokenOnly)
                assertTrue("Token-only verify must fail on $env", verifyTokenOnly.isFailure)
                assertEquals("METAAPI_INCOMPLETE_CREDS", verifyTokenOnly.errorOrNull()?.errorCode)

                val verifyAccOnly = settingsRepo.verifyCredentials(TradingPlatform.MT5, env, accountIdOnly)
                assertTrue("AccountId-only verify must fail on $env", verifyAccOnly.isFailure)
                assertEquals("METAAPI_INCOMPLETE_CREDS", verifyAccOnly.errorOrNull()?.errorCode)

                val saveTokenOnly = settingsRepo.saveAndActivateCredentials(TradingPlatform.MT5, env, tokenOnly, activate = false)
                assertTrue("Token-only save must fail on $env", saveTokenOnly.isFailure)
                assertEquals("METAAPI_INCOMPLETE_CREDS", saveTokenOnly.errorOrNull()?.errorCode)

                val saveAccOnly = settingsRepo.saveAndActivateCredentials(TradingPlatform.MT5, env, accountIdOnly, activate = false)
                assertTrue("AccountId-only save must fail on $env", saveAccOnly.isFailure)
                assertEquals("METAAPI_INCOMPLETE_CREDS", saveAccOnly.errorOrNull()?.errorCode)

                assertFalse("Incomplete MetaApi creds must NEVER be saved to vault ($env)", vault.isConfigured(TradingPlatform.MT5, env))
            }
        } finally {
            client.dispatcher.executorService.shutdownNow()
        }
    }

    // =========================================================================
    // 7. MARKET REPOSITORY FAST TICK — STRICT CROSS-PLATFORM ISOLATION
    // =========================================================================

    @Test
    fun defaultMarketRepository_runFastTickCycle_ignoresBinanceTrackedPositionsWhenOnMt5() = runBlocking {
        val tempDir = Files.createTempDirectory("mybot_mt5_fast_tick_isolation").toFile()
        val nowTs = System.currentTimeMillis() - 1_000L
        val client = buildOfflineClient(
            Interceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                val path = req.url.encodedPath
                when {
                    host.contains("swissquote.com") && path.endsWith("/XAU/USD") ->
                        jsonResponse(req, 200, """[{"spreadProfilePrices":[{"spreadProfile":"standard","bid":2650.00,"ask":2650.40}],"ts":$nowTs}]""")
                    host.contains("swissquote.com") && path.endsWith("/EUR/USD") ->
                        jsonResponse(req, 200, """[{"spreadProfilePrices":[{"spreadProfile":"standard","bid":1.08400,"ask":1.08420}],"ts":$nowTs}]""")
                    else -> throw IOException("Offline fallback for ${req.url}")
                }
            }
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dispatchers = UnconfinedDispatchers()
            val logger = DefaultAppLogger(isDebugBuild = true)
            val navBus = DefaultAppNavigationBus()
            val analysisEngine = DefaultAnalysisEngine()
            val binance = BinanceExchangeStrategy(client, dispatchers, logger, analysisEngine)
            val realMt5 = Mt5ExchangeStrategy(binance, client, dispatchers, logger, analysisEngine)

            val mt5PolledSymbols = CopyOnWriteArrayList<String>()
            val recordingMt5: ExchangeStrategy = object : ExchangeStrategy by realMt5 {
                override suspend fun fetchCurrentPrice(symbol: String, marketMode: MarketMode): AppResult<Double> {
                    mt5PolledSymbols.add(symbol)
                    return realMt5.fetchCurrentPrice(symbol, marketMode)
                }
            }

            val registry = DefaultExchangeStrategyRegistry(listOf(binance, recordingMt5))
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

            assertTrue(marketRepo.switchPlatform(TradingPlatform.MT5, AccountEnv.TESTNET).isSuccess)
            assertEquals(TradingPlatform.MT5, marketRepo.session.value.platform)
            assertEquals("XAU/USD", marketRepo.session.value.activeSymbol)
            mt5PolledSymbols.clear()

            // Inject mixed-platform tracked positions including leaked Binance altcoins
            marketRepo.openPositionSymbolsProvider = {
                listOf(
                    TrackedPositionRef(symbol = "CYS/USDT", marketMode = MarketMode.FUTURES, platform = TradingPlatform.BINANCE),
                    TrackedPositionRef(symbol = "BTW/USDT", marketMode = MarketMode.FUTURES, platform = TradingPlatform.BINANCE),
                    TrackedPositionRef(symbol = "EUR/USD", marketMode = MarketMode.FUTURES, platform = TradingPlatform.MT5)
                )
            }

            var pushedSnapshot: Map<String, Double> = emptyMap()
            marketRepo.onFastTickPrices = { snap -> pushedSnapshot = snap }

            marketRepo.runFastTickCycle()

            assertFalse("MT5 must NEVER poll Binance CYS/USDT", mt5PolledSymbols.any { it.equals("CYS/USDT", ignoreCase = true) })
            assertFalse("MT5 must NEVER poll Binance BTW/USDT", mt5PolledSymbols.any { it.equals("BTW/USDT", ignoreCase = true) })
            assertFalse("Snapshot must NEVER leak CYS/USDT", pushedSnapshot.containsKey("CYS/USDT"))
            assertFalse("Snapshot must NEVER leak BTW/USDT", pushedSnapshot.containsKey("BTW/USDT"))
            assertFalse("LatestPriceMap must NEVER contain CYS/USDT", marketRepo.getLatestPriceMap().containsKey("CYS/USDT"))
            assertFalse("LatestPriceMap must NEVER contain BTW/USDT", marketRepo.getLatestPriceMap().containsKey("BTW/USDT"))

            assertTrue("MT5 active symbol XAU/USD must be polled", mt5PolledSymbols.contains("XAU/USD"))
            assertTrue("MT5 open position EUR/USD must be polled", mt5PolledSymbols.contains("EUR/USD"))
            assertEquals(2650.20, pushedSnapshot["XAU/USD"] ?: 0.0, 1e-6)
            assertEquals(1.08410, pushedSnapshot["EUR/USD"] ?: 0.0, 1e-6)
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // =========================================================================
    // 8. CHART STRUCTURE OVERLAY BUILDER — SPOT BBO HUD VS EXNESS LIVE LINES
    // =========================================================================

    @Test
    fun chartStructureOverlayBuilder_timeframeToSeconds_liveTickMetadata_andSpotBboVsExnessLines() {
        // timeframeToSeconds coverage
        assertEquals(60L, ChartStructureOverlayBuilder.timeframeToSeconds("1m"))
        assertEquals(180L, ChartStructureOverlayBuilder.timeframeToSeconds("3m"))
        assertEquals(300L, ChartStructureOverlayBuilder.timeframeToSeconds("5m"))
        assertEquals(900L, ChartStructureOverlayBuilder.timeframeToSeconds("15m"))
        assertEquals(1_800L, ChartStructureOverlayBuilder.timeframeToSeconds("30m"))
        assertEquals(3_600L, ChartStructureOverlayBuilder.timeframeToSeconds("1h"))
        assertEquals(3_600L, ChartStructureOverlayBuilder.timeframeToSeconds("60m"))
        assertEquals(7_200L, ChartStructureOverlayBuilder.timeframeToSeconds("2h"))
        assertEquals(14_400L, ChartStructureOverlayBuilder.timeframeToSeconds("4h"))
        assertEquals(86_400L, ChartStructureOverlayBuilder.timeframeToSeconds("1d"))
        assertEquals(604_800L, ChartStructureOverlayBuilder.timeframeToSeconds("1w"))
        assertEquals(14_400L, ChartStructureOverlayBuilder.timeframeToSeconds("unknown"))

        val candles = buildSampleCandles(count = 30, startPrice = 2645.0, intervalMs = 900_000L)
        val spotQuote = ExnessQuoteSnapshot(
            symbol = "XAU/USD",
            bid = 2652.00,
            ask = 2652.40,
            spread = 0.40,
            timestampMs = System.currentTimeMillis(),
            isLiveExness = false
        )

        // 1) buildPayloadJson with Swissquote Spot BBO (!isLiveExness): renders Spot HUD, ZERO Exness lines
        val beforeSec = (System.currentTimeMillis() / 1000L) + ChartStructureOverlayBuilder.UTC7_OFFSET_SEC
        val payloadJson = ChartStructureOverlayBuilder.buildPayloadJson(
            symbol = "XAU/USD",
            timeframe = "15m",
            candles = candles,
            livePrice = 2652.20,
            recommendation = null,
            activePosition = null,
            exnessQuote = spotQuote
        )
        val afterSec = (System.currentTimeMillis() / 1000L) + ChartStructureOverlayBuilder.UTC7_OFFSET_SEC
        val payloadObj = JSONObject(payloadJson)
        assertEquals(900L, payloadObj.getLong("timeframeSec"))
        val payloadNowSec = payloadObj.getLong("nowSec")
        assertTrue("nowSec must be UTC+7 epoch seconds", payloadNowSec in (beforeSec - 2)..(afterSec + 2))

        val spotHud = payloadObj.getString("hudSummary")
        assertTrue("Spot BBO HUD must use Spot prefix, got: $spotHud", spotHud.contains("📡 Spot Bid"))
        assertTrue("Spot BBO HUD must include Ask and Spread, got: $spotHud", spotHud.contains("Ask") && spotHud.contains("Spread"))
        assertFalse("Spot BBO HUD must NOT claim Exness", spotHud.contains("⚡ Exness"))

        val spotLines = payloadObj.getJSONArray("priceLines")
        for (i in 0 until spotLines.length()) {
            val title = spotLines.getJSONObject(i).getString("title")
            assertFalse("Spot BBO (!isLiveExness) must NEVER draw Exness lines, found '$title'", title.contains("Exness"))
        }

        // 2) buildLiveTickJson includes timeframeSec, nowSec, Spot HUD, and ZERO false Exness lines
        val tickJson = ChartStructureOverlayBuilder.buildLiveTickJson(
            candles = candles,
            livePrice = 2652.30,
            recommendation = null,
            activePosition = null,
            exnessQuote = spotQuote,
            timeframe = "15m"
        )
        val tickObj = JSONObject(tickJson)
        assertEquals(900L, tickObj.getLong("timeframeSec"))
        assertTrue("Tick nowSec must be positive UTC+7 epoch", tickObj.getLong("nowSec") >= beforeSec - 2)
        assertEquals(2652.30, tickObj.getDouble("livePrice"), 1e-6)
        assertTrue(tickObj.getString("hudSummary").contains("📡 Spot Bid"))
        val tickLines = tickObj.getJSONArray("priceLines")
        for (i in 0 until tickLines.length()) {
            val title = tickLines.getJSONObject(i).getString("title")
            assertFalse("Tick priceLines must NEVER draw Exness lines when !isLiveExness", title.contains("Exness"))
        }

        // 3) Contrast: live Exness quote (isLiveExness = true) DOES draw Exness Bid & Ask lines + Exness HUD
        val liveExnessQuote = spotQuote.copy(isLiveExness = true)
        val exnessPayloadObj = JSONObject(
            ChartStructureOverlayBuilder.buildPayloadJson(
                symbol = "XAU/USD",
                timeframe = "15m",
                candles = candles,
                livePrice = 2652.20,
                recommendation = null,
                activePosition = null,
                exnessQuote = liveExnessQuote
            )
        )
        assertTrue(exnessPayloadObj.getString("hudSummary").contains("⚡ Exness Bid"))
        val exnessLines = exnessPayloadObj.getJSONArray("priceLines")
        val titles = (0 until exnessLines.length()).map { exnessLines.getJSONObject(it).getString("title") }
        assertTrue("Live Exness quote must draw Exness Bid", "Exness Bid" in titles)
        assertTrue("Live Exness quote must draw Exness Ask", "Exness Ask" in titles)
    }

    // =========================================================================
    // 9. TRADINGVIEW LIGHTWEIGHT HTML — LIVE TICK, PENDING BUFFER & ROLLOVER
    // =========================================================================

    @Test
    fun tradingViewLightweightHtml_buildHtml_containsLiveTickPendingBufferBadgeAndBarRolloverLogic() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val assetCandidates = listOf(
            File(cwd, "src/main/assets/lightweight-charts.standalone.production.js"),
            File(cwd, "app/src/main/assets/lightweight-charts.standalone.production.js"),
            File(cwd.parentFile ?: cwd, "app/src/main/assets/lightweight-charts.standalone.production.js")
        )
        val bundledJs = assetCandidates.firstOrNull { it.exists() && it.isFile }
            ?.readText(Charsets.UTF_8)
            ?.replace("</script>", "<\\/script>", ignoreCase = true)
            ?: "window.LightweightCharts = {};"

        val cacheField = TradingViewLightweightHtml::class.java.getDeclaredField("cachedJs").apply {
            isAccessible = true
        }
        val previousCached = cacheField.get(TradingViewLightweightHtml)
        try {
            cacheField.set(TradingViewLightweightHtml, bundledJs)
            val initialPayload = """{"symbol":"XAU/USD","timeframe":"15m","timeframeSec":900,"nowSec":1760025200,"candles":[]}"""
            val html = TradingViewLightweightHtml.buildHtml(ContextWrapper(null), initialPayload)

            assertTrue("HTML must define window.quantUpdateLiveTick", html.contains("window.quantUpdateLiveTick"))
            assertTrue("HTML must buffer early ticks in pendingLiveTick", html.contains("pendingLiveTick"))
            assertTrue("HTML must include liveTickBadge element & flash helper", html.contains("liveTickBadge"))
            assertTrue("HTML must contain bar-rollover logic (barTime / freshBar / rolledOver)",
                html.contains("rolledOver") && html.contains("freshBar") && html.contains("Math.floor("))
            assertTrue("HTML must define window.quantSetFullData", html.contains("window.quantSetFullData"))
            assertTrue("HTML must bootstrap initial payload when provided", html.contains("window.quantSetFullData({\"symbol\":\"XAU/USD\""))
        } finally {
            cacheField.set(TradingViewLightweightHtml, previousCached)
        }
    }
}
