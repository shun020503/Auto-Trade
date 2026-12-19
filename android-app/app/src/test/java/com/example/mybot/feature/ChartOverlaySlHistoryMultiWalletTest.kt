package com.example.mybot.feature

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.IctAnalysis
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.di.AppContainer
import com.example.mybot.core.logging.DefaultAppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.feature.analysis.data.DefaultAnalysisEngine
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.exchange.data.BinanceExchangeStrategy
import com.example.mybot.feature.trade.presentation.TradeUiEvent
import com.example.mybot.feature.trade.presentation.TradeViewModel
import com.example.mybot.feature.wallet.domain.PositionManager
import com.example.mybot.feature.wallet.presentation.WalletUiEvent
import com.example.mybot.feature.wallet.presentation.WalletViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end offline pure-JVM verification suite for v5.2 upgrades:
 * 1. Dual-Mode TradingView Lightweight Charts™ Bot-Structure & Pullback Overlay Builder.
 * 2. Per-Position & Closed-History Stop-Loss Move History (`slHistory`) + JSON Persistence.
 * 3. Binance MAINNET Multi-Wallet Sync (`Futures` + `Spot` + `Simple Earn Flexible/Locked` + `Funding`),
 *    `LD*` synthetic token deduplication/fallback, and `MarketMode` trading balance isolation.
 */
class ChartOverlaySlHistoryMultiWalletTest {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private class UnconfinedDispatchers : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private fun assertStrictlyAscendingTimes(arr: JSONArray, seriesName: String) {
        var prev = Long.MIN_VALUE
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i).getLong("time")
            assertTrue(
                "$seriesName timestamps must be strictly ascending at idx=$i ($prev vs $t)",
                t > prev
            )
            prev = t
        }
    }

    private fun sampleRecommendation(
        side: TradeSide,
        entry: Double,
        pullback: Double,
        sl: Double,
        tp2: Double,
        ict: IctAnalysis
    ): TradeRecommendation = TradeRecommendation(
        symbol = "BTC/USDT",
        timeframe = "4h",
        marketMode = MarketMode.FUTURES,
        currentPrice = entry,
        trendStatus = if (side == TradeSide.LONG) "TĂNG MẠNH" else "GIẢM MẠNH",
        marketRegime = "TRENDING",
        recommendedSide = side,
        actionVerdict = if (side == TradeSide.LONG) "CHỜ HỒI MUA" else "CHỜ HỒI BÁN",
        signalGrade = "A+",
        confluenceScore = 82,
        winProbability = 75,
        isSpotDowntrend = false,
        isOverextended = false,
        entryType = "Chờ Hồi OTE / EMA21",
        recommendedEntry = entry,
        marketEntry = entry,
        pullbackEntry = pullback,
        deepPullbackEntry = pullback,
        entryZoneText = "",
        entryGuide = "",
        stopLoss = sl,
        slPct = 1.5,
        slReason = "Structural SL",
        tp1Price = if (side == TradeSide.LONG) entry + 800.0 else entry - 800.0,
        tp2Price = tp2,
        tp3Price = if (side == TradeSide.LONG) tp2 + 1200.0 else tp2 - 1200.0,
        tp1Pct = 1.0,
        tp2Pct = 2.5,
        tp3Pct = 4.0,
        rrRatio = 2.5,
        tpStrategyGuide = "",
        suggestedAmount = 0.05,
        marginRequired = 900.0,
        maxLossUsd = 100.0,
        expectedProfitTp1 = 80.0,
        expectedProfitTp2 = 200.0,
        expectedProfitTp3 = 320.0,
        ict = ict
    )

    @Test
    fun chartOverlayBuilder_strictlyAscendingDeduplicatedTimestamps_andLivePriceUpdatesLastBar() {
        val baseTs = 1_700_000_000_000L
        val step = 3_600_000L
        val dirtyCandles = listOf(
            Candle(baseTs + 2 * step, 102.0, 105.0, 101.0, 104.0, 1000.0, ema21 = 101.5, ema50 = 100.0, ema200 = 98.0, supertrendLine = 99.0, supertrendDir = 1),
            Candle(baseTs, 100.0, 102.0, 99.0, 101.0, 1000.0, ema21 = 100.2, ema50 = 99.5, ema200 = 97.5, supertrendLine = 98.0, supertrendDir = 1),
            // Duplicate timestamp (later entry must win cleanly without duplicate timeSec)
            Candle(baseTs + step, 101.0, 103.0, 100.0, 101.5, 900.0, ema21 = 100.8, ema50 = 99.7, ema200 = 97.7, supertrendLine = 98.4, supertrendDir = 1),
            Candle(baseTs + step, 101.0, 104.0, 100.2, 102.5, 1100.0, ema21 = 101.0, ema50 = 99.8, ema200 = 97.8, supertrendLine = 98.5, supertrendDir = 1),
            // Invalid NaN / zero candles must be dropped
            Candle(baseTs + 3 * step, Double.NaN, 106.0, 100.0, 105.0, 500.0),
            Candle(baseTs + 4 * step, 105.0, 108.0, 0.0, 107.0, 500.0),
            Candle(baseTs + 5 * step, 104.0, 107.0, 103.0, 106.0, 1200.0, ema21 = Double.NaN, ema50 = 102.0, ema200 = 99.0, supertrendLine = 101.0, supertrendDir = -1)
        )

        val jsonStr = ChartStructureOverlayBuilder.buildPayloadJson(
            symbol = "BTC/USDT",
            timeframe = "1h",
            candles = dirtyCandles,
            livePrice = 109.5,
            recommendation = null,
            activePosition = null
        )
        assertFalse("JSON must never contain NaN", jsonStr.contains("NaN"))
        assertFalse("JSON must never contain Infinity", jsonStr.contains("Infinity"))

        val root = JSONObject(jsonStr)
        val candlesArr = root.getJSONArray("candles")
        assertEquals(4, candlesArr.length())
        assertStrictlyAscendingTimes(candlesArr, "candles")
        assertStrictlyAscendingTimes(root.getJSONArray("ema21"), "ema21")
        assertStrictlyAscendingTimes(root.getJSONArray("ema50"), "ema50")
        assertStrictlyAscendingTimes(root.getJSONArray("ema200"), "ema200")
        assertStrictlyAscendingTimes(root.getJSONArray("supertrend"), "supertrend")

        // Deduped middle bar kept latest close 102.5
        assertEquals(102.5, candlesArr.getJSONObject(1).getDouble("close"), 1e-6)

        // Last bar updated with livePrice 109.5 (expanding high to 109.5)
        val lastBar = candlesArr.getJSONObject(candlesArr.length() - 1)
        assertEquals(109.5, lastBar.getDouble("close"), 1e-6)
        assertEquals(109.5, lastBar.getDouble("high"), 1e-6)
        assertEquals(103.0, lastBar.getDouble("low"), 1e-6)
    }

    @Test
    fun chartOverlayBuilder_nonRepaintingSwingZigZag_hhHlLhLl_andBosMssMarkers() {
        val baseTs = 1_700_100_000_000L
        val step = 3_600_000L
        // Construct an uptrend wave with clear 5-bar Swing Lows & Swing Highs + an unclosed peak at i = n - 3
        val highs = listOf(
            105.0, 103.0, 101.0, 103.0, 106.0, // i=2 Swing Low (98.0)
            110.0, 114.0, 111.0, 108.0, 106.0, // i=6 Swing High (114.0)
            104.0, 107.0, 111.0, 116.0, 120.0, // i=10 Swing Low (102.0 = HL), i=14 Swing High (120.0 = HH)
            117.0, 115.0, 119.0, 123.0,        // i=18 closed close=122.0 > 120.0 (BOS ▲)
            128.0, 124.0, 121.0                // i=19 is n - 3 (22 - 3 = 19) -> MUST NOT appear in swingZigZag!
        )
        val lows = listOf(
            101.0, 99.5, 98.0, 100.0, 102.0,
            106.0, 109.0, 107.0, 105.0, 103.5,
            102.0, 104.0, 107.0, 112.0, 115.0,
            113.0, 112.0, 115.0, 118.0,
            121.0, 119.0, 118.0
        )
        val closes = listOf(
            102.0, 100.0, 99.0, 102.0, 105.0,
            109.0, 113.0, 108.0, 106.0, 104.0,
            103.0, 106.0, 110.0, 115.0, 119.0,
            114.0, 113.0, 118.0, 122.0,
            127.0, 122.0, 120.0
        )
        val raw = highs.indices.map { i ->
            Candle(
                timestampMs = baseTs + i * step,
                open = closes[i] - 0.5,
                high = highs[i],
                low = lows[i],
                close = closes[i],
                volume = 1500.0
            )
        }
        val enriched = IndicatorCalculator.enrich(raw)

        val root = JSONObject(
            ChartStructureOverlayBuilder.buildPayloadJson(
                symbol = "ETH/USDT",
                timeframe = "4h",
                candles = enriched,
                livePrice = 120.0,
                recommendation = null,
                activePosition = null
            )
        )

        val zigZag = root.getJSONArray("swingZigZag")
        assertStrictlyAscendingTimes(zigZag, "swingZigZag")
        assertTrue("Expected >= 4 confirmed swing points", zigZag.length() >= 4)

        // Verify unclosed bar i = 19 (n - 3, high = 128.0) is NEVER included (zero-repaint guarantee!)
        val unclosedTimeSec = ((baseTs + 19 * step) / 1000L) + ChartStructureOverlayBuilder.UTC7_OFFSET_SEC
        for (i in 0 until zigZag.length()) {
            val pt = zigZag.getJSONObject(i)
            assertTrue("Unclosed swing at n-3 must not repaint into ZigZag", pt.getLong("time") != unclosedTimeSec)
        }

        // Verify alternating Peak <-> Trough prices and HL/HH + BOS markers
        val markers = root.getJSONArray("markers")
        assertStrictlyAscendingTimes(markers, "markers")
        val markerTexts = (0 until markers.length()).map { markers.getJSONObject(it).getString("text") }
        assertTrue("Expected HL pullback marker in $markerTexts", markerTexts.any { it.contains("HL") })
        assertTrue("Expected HH trend marker in $markerTexts", markerTexts.any { it.contains("HH") })
        assertTrue("Expected BOS ▲ breakout marker in $markerTexts", markerTexts.any { it.contains("BOS ▲") || it.contains("MSS ▲") })
    }

    @Test
    fun chartOverlayBuilder_ictPullbackZones_andActivePositionOverridesAiPlanPriceLines() {
        val baseTs = 1_700_200_000_000L
        val candles = (0 until 20).map { i ->
            Candle(baseTs + i * 60_000L, 89_000.0 + i * 20, 89_100.0 + i * 20, 88_900.0 + i * 20, 89_050.0 + i * 20, 500.0)
        }
        val ict = IctAnalysis(
            hasBullOb = true,
            bullObLow = 88_400.0,
            bullObHigh = 88_650.0,
            hasBullFvg = true,
            bullFvgLow = 88_700.0,
            bullFvgHigh = 88_920.0,
            bullOte62 = 88_800.0,
            bullOte79 = 88_500.0,
            priceZoneLabel = "Vùng Chiết Khấu (Discount)"
        )
        val rec = sampleRecommendation(
            side = TradeSide.LONG,
            entry = 89_400.0,
            pullback = 88_750.0,
            sl = 88_100.0,
            tp2 = 91_800.0,
            ict = ict
        )

        // 1. No active position -> AI Plan lines (including Pullback line) + ICT OB / FVG / OTE zones emitted
        val planRoot = JSONObject(
            ChartStructureOverlayBuilder.buildPayloadJson("BTC/USDT", "15m", candles, 89_420.0, rec, activePosition = null)
        )
        val zones = planRoot.getJSONArray("zones")
        val zoneLabels = (0 until zones.length()).map { zones.getJSONObject(it).getString("label") }
        assertTrue(zoneLabels.contains("ICT OB Mua"))
        assertTrue(zoneLabels.contains("ICT FVG Mua"))
        assertTrue(zoneLabels.contains("Vùng Hồi OTE (0.62-0.79)"))

        val aiLines = planRoot.getJSONArray("priceLines")
        val aiTitles = (0 until aiLines.length()).map { aiLines.getJSONObject(it).getString("title") }
        assertTrue(aiTitles.any { it.contains("AI Entry") })
        assertTrue(aiTitles.contains("Chờ Hồi EMA21/OTE"))
        assertTrue(aiTitles.contains("AI SL"))
        assertTrue(aiTitles.contains("AI TP2"))

        // 2. With active position in Stage 0 Pre-BE Risk Reduction -> Active ENTRY / gold TRAIL SL / TP take priority
        val pm = PositionManager(10_000.0)
        val pos = pm.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.05,
            entryPrice = 89_000.0,
            stopLoss = 88_000.0,
            takeProfit = 92_000.0,
            limits = MarketLimits(minAmount = 0.001, minCost = 5.0, marginPerUnit = 89_000.0),
            nowMs = 10_000L
        ).getOrNull()!!
        val stage0Moved = pm.applyTrailingStop(
            positionId = pos.id,
            newStopLoss = 88_620.0,
            stageLabel = "Giảm Rủi Ro • ICT FVG",
            reasonVi = "Thu hẹp rủi ro theo FVG",
            livePrice = 89_550.0,
            nowMs = 20_000L
        ).getOrNull()!!.position

        val posRoot = JSONObject(
            ChartStructureOverlayBuilder.buildPayloadJson("BTC/USDT", "15m", candles, 89_550.0, rec, activePosition = stage0Moved)
        )
        val posLines = posRoot.getJSONArray("priceLines")
        assertEquals(3, posLines.length())
        assertEquals("ENTRY LONG", posLines.getJSONObject(0).getString("title"))
        val slObj = posLines.getJSONObject(1)
        assertEquals("TRAIL SL • Giảm Rủi Ro • ICT FVG", slObj.getString("title"))
        assertEquals("#F0B90B", slObj.getString("color"))
        assertEquals(88_620.0, slObj.getDouble("price"), 1e-6)

        // Stage 2 Profit Lock -> Live tick JSON updates SL color to Green (#0ECB81) and new trailed price
        val stage2Moved = pm.applyTrailingStop(
            positionId = pos.id,
            newStopLoss = 89_450.0,
            stageLabel = "ICT OB",
            reasonVi = "Khóa lãi theo OB",
            livePrice = 90_400.0,
            nowMs = 30_000L
        ).getOrNull()!!.position
        val tickRoot = JSONObject(
            ChartStructureOverlayBuilder.buildLiveTickJson(candles, 90_400.0, rec, stage2Moved)
        )
        val tickSl = tickRoot.getJSONArray("priceLines").getJSONObject(1)
        assertEquals("#0ECB81", tickSl.getString("color"))
        assertEquals(89_450.0, tickSl.getDouble("price"), 1e-6)
    }

    @Test
    fun slHistory_fullLifecycle_open_manualEdit_tpOnlyNoOp_stage0_stage1_stage2_close_andPersistence() {
        val tempDir = Files.createTempDirectory("sl_hist_test").toFile()
        try {
            val pm = PositionManager(10_000.0)
            val limits = MarketLimits(minAmount = 0.01, minCost = 5.0, marginPerUnit = 100.0)

            // 1. Open with initial SL = 90.0 -> 1 entry ("SL Khởi Tạo")
            val opened = pm.openPosition(
                symbol = "SOL/USDT",
                side = TradeSide.LONG,
                marketMode = MarketMode.FUTURES,
                leverage = 5,
                amount = 10.0,
                entryPrice = 100.0,
                stopLoss = 90.0,
                takeProfit = 125.0,
                limits = limits,
                nowMs = 100_000L
            ).getOrNull()!!
            assertEquals(1, opened.slHistory.size)
            assertEquals("SL Khởi Tạo", opened.slHistory[0].stageLabel)
            assertEquals(0.0, opened.slHistory[0].oldStopLoss, 1e-6)
            assertEquals(90.0, opened.slHistory[0].newStopLoss, 1e-6)
            assertEquals(100.0, opened.slHistory[0].residualRiskUsd, 1e-6)

            // 2. TP-only edit (newSl unchanged = 90.0, newTp = 130.0) -> MUST NOT append bogus SL entry!
            assertTrue(pm.updatePositionTpSl(opened.id, newSl = 90.0, newTp = 130.0, livePrice = 102.0).isSuccess)
            assertEquals(1, pm.getPositionById(opened.id)!!.slHistory.size)
            assertTrue(pm.updatePositionTpSl(opened.id, newSl = 0.0, newTp = 132.0, livePrice = 102.0).isSuccess)
            assertEquals(1, pm.getPositionById(opened.id)!!.slHistory.size)

            // 3. Manual risk-side SL edit (90.0 -> 93.0) -> entry #2
            assertTrue(pm.updatePositionTpSl(opened.id, newSl = 93.0, newTp = 132.0, livePrice = 103.0).isSuccess)
            assertEquals(2, pm.getPositionById(opened.id)!!.slHistory.size)
            assertEquals("Sửa SL Thủ Công", pm.getPositionById(opened.id)!!.slHistory[1].stageLabel)
            assertEquals(90.0, pm.getPositionById(opened.id)!!.slHistory[1].oldStopLoss, 1e-6)
            assertEquals(93.0, pm.getPositionById(opened.id)!!.slHistory[1].newStopLoss, 1e-6)

            // 4. Stage 0 Pre-BE Risk Reduction (93.0 -> 96.5) -> entry #3
            assertTrue(
                pm.applyTrailingStop(
                    positionId = opened.id,
                    newStopLoss = 96.5,
                    stageLabel = "Giảm Rủi Ro • Swing",
                    reasonVi = "Đáy Swing xác nhận @ 96.5",
                    livePrice = 105.0,
                    nowMs = 120_000L
                ).isSuccess
            )

            // 5. Stage 1 Auto-BE + Phí (96.5 -> 100.16) -> entry #4
            assertTrue(
                pm.applyTrailingStop(
                    positionId = opened.id,
                    newStopLoss = 100.16,
                    stageLabel = "Auto-BE + Phí",
                    reasonVi = "Đạt +0.85R, nâng lên Entry + đệm phí",
                    livePrice = 108.5,
                    nowMs = 140_000L
                ).isSuccess
            )

            // 6. Stage 2 ICT Profit Lock (100.16 -> 106.80) -> entry #5
            assertTrue(
                pm.applyTrailingStop(
                    positionId = opened.id,
                    newStopLoss = 106.80,
                    stageLabel = "ICT FVG",
                    reasonVi = "Khóa lãi dưới FVG tăng @ 106.80",
                    livePrice = 114.0,
                    nowMs = 160_000L
                ).isSuccess
            )

            val livePos = pm.getPositionById(opened.id)!!
            assertEquals(5, livePos.slHistory.size)
            assertTrue(livePos.slHistory[2].isRiskReductionOnly)
            assertFalse(livePos.slHistory[3].isRiskReductionOnly)
            assertEquals(68.0, livePos.slHistory[4].lockedProfitUsd, 1e-6)

            // 7. Persist open position via BotStateStore & reload in fresh store
            val store1 = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
            store1.updateState(TradingPlatform.BINANCE, AccountEnv.TESTNET) {
                it.copy(positions = pm.snapshotPositions())
            }
            val reloadedOpen = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
                .positions.single()
            assertEquals(livePos.slHistory, reloadedOpen.slHistory)

            // 8. Close position -> TradeHistoryItem inherits full 5-step slHistory and persists cleanly
            val (_, closedHist) = pm.closePosition(opened.id, exitPrice = 106.80, reason = "Chạm Trailing SL", nowMs = 180_000L).getOrNull()!!
            assertEquals(5, closedHist.slHistory.size)
            store1.updateState(TradingPlatform.BINANCE, AccountEnv.TESTNET) {
                it.copy(positions = pm.snapshotPositions(), history = pm.snapshotHistory())
            }
            val reloadedHist = BotStateStore(tempDir, DefaultAppLogger(isDebugBuild = false))
                .loadState(TradingPlatform.BINANCE, AccountEnv.TESTNET)
                .history.single()
            assertEquals(5, reloadedHist.slHistory.size)
            assertEquals("SL Khởi Tạo", reloadedHist.slHistory.first().stageLabel)
            assertEquals("ICT FVG", reloadedHist.slHistory.last().stageLabel)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun slHistory_autoBeTp1_manualBeIdempotency_exchangeSyncDiff_and50ItemCapPreservesOrigin() {
        val pm = PositionManager(10_000.0)
        val limits = MarketLimits(minAmount = 0.01, minCost = 5.0, marginPerUnit = 100.0)

        // Part A: TP1 Auto-BE records "Auto-BE (Chạm TP1)" & repeated manual BE is idempotent
        val p1 = pm.openPosition(
            symbol = "ETH/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 1.0,
            entryPrice = 2_000.0,
            stopLoss = 1_920.0,
            takeProfit = 2_200.0,
            tp1Price = 2_060.0,
            limits = limits,
            nowMs = 10_000L
        ).getOrNull()!!
        val evs = pm.checkSlTpAndAutoBreakeven(mapOf("ETH/USDT" to 2_065.0), nowMs = 20_000L)
        assertTrue(evs.single() is PositionMonitorEvent.BreakevenMoved)
        assertEquals(2, pm.getPositionById(p1.id)!!.slHistory.size)
        assertEquals("Auto-BE (Chạm TP1)", pm.getPositionById(p1.id)!!.slHistory.last().stageLabel)

        // Manual BE when SL is already at exact Entry must NOT duplicate history
        assertTrue(pm.moveSlToBreakeven(p1.id, livePrice = 2_070.0).isSuccess)
        assertEquals(2, pm.getPositionById(p1.id)!!.slHistory.size)

        // Exchange sync with unchanged SL preserves 2 entries; external profit SL change appends 3rd entry
        val cur = pm.getPositionById(p1.id)!!
        pm.mergeSyncedExchangePositions(listOf(cur.copy(id = "exch_binance_eth_long", stopLoss = 2_000.0)))
        assertEquals(2, pm.snapshotPositions().single().slHistory.size)

        pm.mergeSyncedExchangePositions(
            listOf(pm.snapshotPositions().single().copy(stopLoss = 2_035.0, markPrice = 2_080.0))
        )
        val afterExSync = pm.snapshotPositions().single()
        assertEquals(3, afterExSync.slHistory.size)
        assertEquals(2_035.0, afterExSync.slHistory.last().newStopLoss, 1e-6)

        // Part B: 65 trailing moves -> bounded at 50 entries while preserving entry #0 ("SL Khởi Tạo")
        val pmCap = PositionManager(10_000.0)
        val pCap = pmCap.openPosition(
            symbol = "BTC/USDT",
            side = TradeSide.LONG,
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            amount = 0.1,
            entryPrice = 50_000.0,
            stopLoss = 48_000.0,
            takeProfit = 70_000.0,
            limits = limits,
            nowMs = 1_000L
        ).getOrNull()!!

        for (step in 1..65) {
            val newSl = 48_000.0 + step * 50.0
            assertTrue(
                pmCap.applyTrailingStop(
                    positionId = pCap.id,
                    newStopLoss = newSl,
                    stageLabel = "Step #$step",
                    reasonVi = "Move $step",
                    livePrice = newSl + 500.0,
                    nowMs = 5_000L + step * 1_000L
                ).isSuccess
            )
        }
        val capped = pmCap.getPositionById(pCap.id)!!.slHistory
        assertEquals(50, capped.size)
        assertEquals("SL Khởi Tạo", capped.first().stageLabel)
        assertEquals(48_000.0, capped.first().newStopLoss, 1e-6)
        assertEquals("Step #65", capped.last().stageLabel)
        assertEquals(48_000.0 + 65 * 50.0, capped.last().newStopLoss, 1e-6)
    }

    @Test
    fun binanceMainnetMultiWallet_fetchesFuturesSpotSimpleEarnFlexibleLockedAndFundingConcurrently() = runBlocking {
        val hitPaths = CopyOnWriteArrayList<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                hitPaths.add("${req.method} $path")
                val body = when (path) {
                    "/fapi/v2/balance" -> """[{"asset":"USDT","balance":"500.00","availableBalance":"420.00"}]"""
                    "/api/v3/account" -> """{
                        "balances":[
                            {"asset":"USDT","free":"1200.00","locked":"0.00"},
                            {"asset":"BTC","free":"0.05","locked":"0.00"},
                            {"asset":"LDUSDT","free":"2000.00","locked":"0.00"},
                            {"asset":"LDO","free":"100.00","locked":"0.00"}
                        ]
                    }"""
                    "/sapi/v1/simple-earn/flexible/position" -> """{
                        "rows":[{"asset":"USDT","totalAmount":"2000.00","latestAnnualPercentageRate":"0.058"}],
                        "total":1
                    }"""
                    "/sapi/v1/simple-earn/locked/position" -> """{
                        "rows":[{"asset":"BNB","amount":"4.0","apy":"0.042"}],
                        "total":1
                    }"""
                    "/sapi/v1/asset/get-funding-asset" -> """[
                        {"asset":"USDT","free":"300.00","locked":"0.00","freeze":"50.00","withdrawing":"0.00"}
                    ]"""
                    else -> """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()

        val strategy = BinanceExchangeStrategy(
            client = mockClient,
            dispatchers = UnconfinedDispatchers(),
            logger = DefaultAppLogger(isDebugBuild = false),
            analysisEngine = DefaultAnalysisEngine()
        )
        val creds = PlatformCredentials("MAIN_K_123456", "MAIN_S_654321")
        val res = strategy.fetchWalletAssets(AccountEnv.MAINNET, creds, fallbackBalance = 0.0)
        assertTrue("Expected Success, got $res", res is AppResult.Success)

        val (tradingBal, assets) = (res as AppResult.Success).data
        // Trading balance MUST strictly equal Futures USDT (500.0), NOT inflated by Spot/Earn/Funding!
        assertEquals(500.0, tradingBal, 1e-6)

        // Verify all 5 endpoints were queried
        assertTrue(hitPaths.contains("GET /fapi/v2/balance"))
        assertTrue(hitPaths.contains("GET /api/v3/account"))
        assertTrue(hitPaths.contains("GET /sapi/v1/simple-earn/flexible/position"))
        assertTrue(hitPaths.contains("GET /sapi/v1/simple-earn/locked/position"))
        assertTrue(hitPaths.contains("POST /sapi/v1/asset/get-funding-asset"))

        // Verify categories & LDUSDT deduplication (LDUSDT skipped, LDO kept!)
        assertFalse("LDUSDT receipt must never leak into assets", assets.any { it.asset == "LDUSDT" })
        val spotLdo = assets.firstOrNull { it.asset == "LDO" && it.category == WalletCategory.SPOT }
        assertNotNull("Real coin LDO must never be mistaken for an LD* receipt", spotLdo)
        assertEquals(100.0, spotLdo!!.total, 1e-6)

        val futUsdt = assets.single { it.category == WalletCategory.FUTURES && it.asset == "USDT" }
        val spotUsdt = assets.single { it.category == WalletCategory.SPOT && it.asset == "USDT" }
        val earnFlexUsdt = assets.single { it.category == WalletCategory.EARN && it.asset == "USDT" }
        val earnLockedBnb = assets.single { it.category == WalletCategory.EARN && it.asset == "BNB" }
        val fundingUsdt = assets.single { it.category == WalletCategory.FUNDING && it.asset == "USDT" }

        assertEquals(500.0, futUsdt.total, 1e-6)
        assertEquals(1_200.0, spotUsdt.total, 1e-6)
        assertEquals(2_000.0, earnFlexUsdt.total, 1e-6)
        assertTrue(earnFlexUsdt.detailNote.contains("APR 5.80%"))
        assertEquals(4.0, earnLockedBnb.locked, 1e-6)
        assertTrue(earnLockedBnb.detailNote.contains("APY 4.20%"))
        assertEquals(300.0, fundingUsdt.free, 1e-6)
        assertEquals(50.0, fundingUsdt.locked, 1e-6)

        // Verify PositionManager.buildAccountSummary dynamically values BTC/BNB/LDO & computes category totals
        val pm = PositionManager(tradingBal)
        val livePrices = mapOf(
            "BTC/USDT" to 90_000.0, // 0.05 BTC = $4,500
            "BNB/USDT" to 600.0,    // 4.0 BNB  = $2,400
            "LDO/USDT" to 2.0       // 100 LDO  = $200
        )
        val summary = pm.buildAccountSummary(TradingPlatform.BINANCE, AccountEnv.MAINNET, livePrices, assets)
        assertEquals(500.0, summary.walletBalance, 1e-6)
        assertEquals(500.0, summary.futuresUsdTotal, 1e-6)
        assertEquals(1_200.0 + 4_500.0 + 200.0, summary.spotUsdTotal, 1e-6)
        assertEquals(2_000.0 + 2_400.0, summary.earnUsdTotal, 1e-6)
        assertEquals(350.0, summary.fundingUsdTotal, 1e-6)
        assertEquals(500.0 + 5_900.0 + 4_400.0 + 350.0, summary.totalPortfolioUsd, 1e-6)
    }

    @Test
    fun binanceMainnetMultiWallet_sapiRestrictedFallback_convertsLdTokensToEarn_andTestnetSkipsSapi() = runBlocking {
        val hitPaths = CopyOnWriteArrayList<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                hitPaths.add("${req.url.host}$path")
                val (code, body) = when {
                    path.startsWith("/sapi/") -> 403 to """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for SAPI"}"""
                    path == "/fapi/v2/balance" -> 200 to """[{"asset":"USDT","balance":"250.00","availableBalance":"250.00"}]"""
                    path == "/api/v3/account" -> 200 to """{
                        "balances":[
                            {"asset":"USDT","free":"400.00","locked":"0.00"},
                            {"asset":"LDUSDT","free":"1500.00","locked":"0.00"},
                            {"asset":"LDO","free":"50.00","locked":"0.00"}
                        ]
                    }"""
                    else -> 200 to """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Forbidden")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()

        val strategy = BinanceExchangeStrategy(
            client = mockClient,
            dispatchers = UnconfinedDispatchers(),
            logger = DefaultAppLogger(isDebugBuild = false),
            analysisEngine = DefaultAnalysisEngine()
        )
        val creds = PlatformCredentials("K_FALLBACK", "S_FALLBACK")

        // Part A: MAINNET with /sapi/* returning 403 -> still succeeds AND converts LDUSDT into EARN USDT!
        val mainRes = strategy.fetchWalletAssets(AccountEnv.MAINNET, creds, fallbackBalance = 0.0)
        assertTrue(mainRes is AppResult.Success)
        val (_, mainAssets) = (mainRes as AppResult.Success).data
        val convertedEarn = mainAssets.firstOrNull { it.category == WalletCategory.EARN && it.asset == "USDT" }
        assertNotNull("LDUSDT must convert to EARN USDT when /sapi/simple-earn is restricted", convertedEarn)
        assertEquals(1_500.0, convertedEarn!!.total, 1e-6)
        assertNotNull(mainAssets.firstOrNull { it.category == WalletCategory.SPOT && it.asset == "LDO" })

        // Part B: TESTNET must emit ZERO /sapi/* requests while fetching both Testnet Futures & Spot
        hitPaths.clear()
        val testRes = strategy.fetchWalletAssets(AccountEnv.TESTNET, creds, fallbackBalance = 10_000.0)
        assertTrue(testRes is AppResult.Success)
        assertFalse("TESTNET must never call /sapi/* endpoints", hitPaths.any { it.contains("/sapi/") })
        val (_, testAssets) = (testRes as AppResult.Success).data
        assertTrue(testAssets.any { it.category == WalletCategory.FUTURES })
        assertTrue(testAssets.any { it.category == WalletCategory.SPOT })
    }

    @Test
    fun portfolioRepository_mainnetFuturesVsSpotModeSwitch_selectsMatchingWalletBalanceAndExcludesEarn() = runBlocking {
        val tempDir = Files.createTempDirectory("mode_wallet_test").toFile()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/fapi/v2/balance" -> """[{"asset":"USDT","balance":"500.00","availableBalance":"500.00"}]"""
                    "/fapi/v2/positionRisk" -> """[]"""
                    "/api/v3/account" -> """{"balances":[{"asset":"USDT","free":"1800.00","locked":"0.00"}]}"""
                    "/sapi/v1/simple-earn/flexible/position" -> """{"rows":[{"asset":"USDT","totalAmount":"5000.00"}]}"""
                    "/sapi/v1/simple-earn/locked/position" -> """{"rows":[]}"""
                    "/sapi/v1/asset/get-funding-asset" -> """[{"asset":"USDT","free":"400.00","locked":"0","freeze":"0","withdrawing":"0"}]"""
                    "/fapi/v1/klines", "/api/v3/klines" -> {
                        val arr = JSONArray()
                        val base = 1_700_000_000_000L
                        for (i in 0 until 60) {
                            arr.put(JSONArray().put(base + i * 60_000L).put("90000").put("90100").put("89900").put("90050").put("100"))
                        }
                        arr.toString()
                    }
                    "/fapi/v1/ticker/24hr", "/api/v3/ticker/24hr" ->
                        """[{"symbol":"BTCUSDT","lastPrice":"90050","priceChangePercent":"1.2","highPrice":"91000","lowPrice":"89000","quoteVolume":"100000000"}]"""
                    else -> """{}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = mockClient
        )
        try {
            container.credentialVault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("MK_1", "MS_1")
            )
            container.settingsRepository.refreshAuthSnapshot()

            container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            container.marketRepository.updateTradingSettings(marketMode = MarketMode.FUTURES)
            val syncRes = container.portfolioRepository.syncWalletAndLivePositions()
            assertTrue(syncRes.isSuccess)

            // In FUTURES mode: trading walletBalance == 500.0 (Futures USDT), while totalPortfolioUsd == 7,700.0
            assertEquals(500.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
            assertEquals(7_700.0, container.portfolioRepository.accountSummary.value.totalPortfolioUsd, 1e-6)

            // Switch to SPOT mode -> trading walletBalance automatically switches to 1,800.0 (Spot USDT, excluding $5,000 Earn!)
            container.marketRepository.updateTradingSettings(marketMode = MarketMode.SPOT)
            assertEquals(1_800.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)

            // Switch back to FUTURES mode -> trading walletBalance returns to 500.0
            container.marketRepository.updateTradingSettings(marketMode = MarketMode.FUTURES)
            assertEquals(500.0, container.portfolioRepository.accountSummary.value.walletBalance, 1e-6)
        } finally {
            container.shutdown()
            mockClient.dispatcher.executorService.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun walletViewModel_andTradeViewModel_categoryFilteringAndChartModeToggling() = runBlocking {
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val tempDir = Files.createTempDirectory("vm_v52_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val body = when (req.url.encodedPath) {
                    "/fapi/v2/balance" -> """[{"asset":"USDT","balance":"600.00","availableBalance":"600.00"}]"""
                    "/api/v3/account" -> """{"balances":[{"asset":"USDT","free":"900.00","locked":"0.00"}]}"""
                    "/sapi/v1/simple-earn/flexible/position" -> """{"rows":[{"asset":"USDT","totalAmount":"1500.00"}]}"""
                    "/sapi/v1/simple-earn/locked/position" -> """{"rows":[]}"""
                    "/sapi/v1/asset/get-funding-asset" -> """[{"asset":"USDT","free":"200.00","locked":"0","freeze":"0","withdrawing":"0"}]"""
                    else -> """[]"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            })
            .build()
        val container = AppContainer(
            appContext = null,
            stateDirOverride = tempDir,
            isDebugBuild = false,
            dispatchers = UnconfinedDispatchers(),
            httpClient = mockClient
        )
        try {
            container.credentialVault.saveCredentials(
                TradingPlatform.BINANCE,
                AccountEnv.MAINNET,
                PlatformCredentials("MK_VM", "MS_VM")
            )
            container.marketRepository.switchPlatform(TradingPlatform.BINANCE, AccountEnv.MAINNET)
            container.portfolioRepository.syncWalletAndLivePositions()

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
            val tradeCollector = scope.launch { tradeVm.uiState.collect {} }
            assertEquals(ChartRenderMode.BOT_STRUCTURE, tradeVm.uiState.value.chartMode)
            tradeVm.onEvent(TradeUiEvent.ToggleChartMode)
            assertEquals(ChartRenderMode.TV_WEB, tradeVm.uiState.value.chartMode)
            tradeVm.onEvent(TradeUiEvent.ToggleChartMode)
            assertEquals(ChartRenderMode.BOT_STRUCTURE, tradeVm.uiState.value.chartMode)
            tradeVm.onEvent(TradeUiEvent.SetChartMode(ChartRenderMode.TV_WEB))
            assertEquals(ChartRenderMode.TV_WEB, tradeVm.uiState.value.chartMode)
            tradeCollector.cancel()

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
            val walletCollector = scope.launch { walletVm.uiState.collect {} }
            assertEquals(null, walletVm.uiState.value.selectedAssetCategory)
            assertEquals(4, walletVm.uiState.value.filteredAssets.size)

            walletVm.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.EARN))
            assertEquals(WalletCategory.EARN, walletVm.uiState.value.selectedAssetCategory)
            assertEquals(1, walletVm.uiState.value.filteredAssets.size)
            assertEquals(1_500.0, walletVm.uiState.value.filteredAssets.single().total, 1e-6)

            walletVm.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.SPOT))
            assertEquals(1, walletVm.uiState.value.filteredAssets.size)
            assertEquals(900.0, walletVm.uiState.value.filteredAssets.single().total, 1e-6)

            walletVm.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.FUTURES))
            assertEquals(1, walletVm.uiState.value.filteredAssets.size)
            assertEquals(600.0, walletVm.uiState.value.filteredAssets.single().total, 1e-6)

            walletVm.onEvent(WalletUiEvent.SelectAssetCategory(WalletCategory.FUNDING))
            assertEquals(1, walletVm.uiState.value.filteredAssets.size)
            assertEquals(200.0, walletVm.uiState.value.filteredAssets.single().total, 1e-6)

            walletVm.onEvent(WalletUiEvent.SelectAssetCategory(null))
            assertEquals(null, walletVm.uiState.value.selectedAssetCategory)
            assertEquals(4, walletVm.uiState.value.filteredAssets.size)
            walletCollector.cancel()
        } finally {
            scope.cancel()
            container.shutdown()
            mockClient.dispatcher.executorService.shutdownNow()
            Dispatchers.resetMain()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun bundledLightweightChartsAsset_andInlineJsSanitizer_verifiedClean() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val assetCandidates = listOf(
            File(cwd, "src/main/assets/lightweight-charts.standalone.production.js"),
            File(cwd, "app/src/main/assets/lightweight-charts.standalone.production.js"),
            File(cwd.parentFile ?: cwd, "app/src/main/assets/lightweight-charts.standalone.production.js")
        )
        val assetFile = assetCandidates.firstOrNull { it.exists() && it.isFile }
        assertNotNull("Bundled TradingView Lightweight Charts asset must exist on disk", assetFile)
        assertTrue("Expected > 100 KB standalone bundle, got ${assetFile!!.length()}", assetFile.length() > 100_000L)
        val content = assetFile.readText(Charsets.UTF_8)
        assertTrue(content.contains("LightweightCharts"))
        assertTrue(content.contains("createChart"))

        val dirtyJson = """{"reason":"</script>\u2028\u2029"}""".replace("\\u2028", "\u2028").replace("\\u2029", "\u2029")
        val clean = TradingViewLightweightHtml.sanitizeJsonForJs(dirtyJson)
        assertFalse(clean.contains("</script>"))
        assertFalse(clean.contains("\u2028"))
        assertFalse(clean.contains("\u2029"))
    }
}
