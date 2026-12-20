package com.example.mybot

import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionRrMetrics
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.ui.PositionCardBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Exhaustive unit & static resource verification suite for Agent 3's Live Position R:R Metrics
 * (`PositionItem.computeRrMetrics`), `PositionCardBinder` layout bindings, ApexQuant branding,
 * and adaptive + legacy launcher icon resources.
 */
class PositionRrAndBrandingTest {

    private fun resolveAppMainDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main"),
            File(cwd, "app/src/main"),
            File(cwd.parentFile ?: cwd, "app/src/main")
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: error("Unable to locate app/src/main from working directory: ${cwd.absolutePath}")
    }

    private fun buildPosition(
        side: TradeSide = TradeSide.LONG,
        entryPrice: Double = 100.0,
        markPrice: Double = 105.0,
        stopLoss: Double = 95.0,
        initialStopLoss: Double = stopLoss,
        takeProfit: Double = 115.0,
        amount: Double = 2.0,
        contractSize: Double = 1.0,
        valuePerPoint: Double = 1.0,
        quoteCurrency: String = "USDT",
        isLotUnit: Boolean = false
    ): PositionItem = PositionItem(
        id = "pos_rr_test",
        symbol = if (isLotUnit) "XAU/USD" else "BTC/USDT",
        side = side,
        marketMode = MarketMode.FUTURES,
        leverage = 5,
        amount = amount,
        entryPrice = entryPrice,
        markPrice = markPrice,
        liqPrice = 0.0,
        stopLoss = stopLoss,
        initialStopLoss = initialStopLoss,
        tp1Price = 0.0,
        takeProfit = takeProfit,
        tp3Price = 0.0,
        marginUsed = 100.0,
        notionalValue = 500.0,
        contractSize = contractSize,
        valuePerPoint = valuePerPoint,
        quoteCurrency = quoteCurrency,
        isLotUnit = isLotUnit
    )

    private fun assertAllFinite(metrics: PositionRrMetrics, label: String) {
        assertTrue("$label: targetRr must be finite", metrics.targetRr.isFinite())
        assertTrue("$label: currentR must be finite", metrics.currentR.isFinite())
        assertTrue("$label: lockedR must be finite", metrics.lockedR.isFinite())
        assertTrue("$label: riskUsd must be finite", metrics.riskUsd.isFinite())
        assertTrue("$label: rewardUsd must be finite", metrics.rewardUsd.isFinite())
        assertTrue("$label: lockedProfitUsd must be finite", metrics.lockedProfitUsd.isFinite())
    }

    // =========================================================================
    // 1. PositionItem.computeRrMetrics — Standard LONG & SHORT
    // =========================================================================

    @Test
    fun computeRrMetrics_standardLong_exactRatioCurrentRAndUsd() {
        val pos = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 95.0,
            initialStopLoss = 95.0,
            takeProfit = 115.0,
            markPrice = 105.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "standardLong")
        assertTrue(rr.hasValidRr)
        assertEquals(3.0, rr.targetRr, 1e-9)
        assertEquals(1.0, rr.currentR, 1e-9)
        assertFalse(rr.isRiskLocked)
        assertEquals(0.0, rr.lockedR, 1e-9)
        assertEquals(0.0, rr.lockedProfitUsd, 1e-9)
        assertEquals(10.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)

        // Underwater live price override (-0.5R)
        val underwater = pos.computeRrMetrics(livePrice = 97.5)
        assertEquals(-0.5, underwater.currentR, 1e-9)
    }

    @Test
    fun computeRrMetrics_standardShort_exactRatioCurrentRAndUsd() {
        val pos = buildPosition(
            side = TradeSide.SHORT,
            entryPrice = 100.0,
            stopLoss = 105.0,
            initialStopLoss = 105.0,
            takeProfit = 85.0,
            markPrice = 95.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "standardShort")
        assertTrue(rr.hasValidRr)
        assertEquals(3.0, rr.targetRr, 1e-9)
        assertEquals(1.0, rr.currentR, 1e-9)
        assertFalse(rr.isRiskLocked)
        assertEquals(0.0, rr.lockedR, 1e-9)
        assertEquals(0.0, rr.lockedProfitUsd, 1e-9)
        assertEquals(10.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)

        // Adverse live price override (-0.5R)
        val underwater = pos.computeRrMetrics(livePrice = 102.5)
        assertEquals(-0.5, underwater.currentR, 1e-9)
    }

    // =========================================================================
    // 2. Post-Breakeven & Post-Trailing Profit-Locked (LONG & SHORT)
    // =========================================================================

    @Test
    fun computeRrMetrics_postBreakevenLong_anchoredToInitialSlWithZeroResidualRisk() {
        val pos = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            initialStopLoss = 95.0,
            stopLoss = 100.0,
            takeProfit = 115.0,
            markPrice = 106.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "postBreakevenLong")
        assertTrue(rr.hasValidRr)
        assertEquals("targetRr must remain anchored to initialSL", 3.0, rr.targetRr, 1e-9)
        assertEquals(1.2, rr.currentR, 1e-9)
        assertTrue(rr.isRiskLocked)
        assertEquals(0.0, rr.lockedR, 1e-9)
        assertEquals(0.0, rr.lockedProfitUsd, 1e-9)
        assertEquals(0.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)
    }

    @Test
    fun computeRrMetrics_postTrailingProfitLockedLong_computesLockedRAndLockedUsd() {
        val pos = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            initialStopLoss = 95.0,
            stopLoss = 104.0,
            takeProfit = 115.0,
            markPrice = 110.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "postTrailingLong")
        assertTrue(rr.hasValidRr)
        assertEquals(3.0, rr.targetRr, 1e-9)
        assertEquals(2.0, rr.currentR, 1e-9)
        assertTrue(rr.isRiskLocked)
        assertEquals(0.8, rr.lockedR, 1e-9)
        assertEquals(8.0, rr.lockedProfitUsd, 1e-9)
        assertEquals(0.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)
    }

    @Test
    fun computeRrMetrics_postTrailingProfitLockedShort_exactBullBearMirror() {
        val pos = buildPosition(
            side = TradeSide.SHORT,
            entryPrice = 100.0,
            initialStopLoss = 105.0,
            stopLoss = 96.0,
            takeProfit = 85.0,
            markPrice = 90.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "postTrailingShort")
        assertTrue(rr.hasValidRr)
        assertEquals(3.0, rr.targetRr, 1e-9)
        assertEquals(2.0, rr.currentR, 1e-9)
        assertTrue(rr.isRiskLocked)
        assertEquals(0.8, rr.lockedR, 1e-9)
        assertEquals(8.0, rr.lockedProfitUsd, 1e-9)
        assertEquals(0.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)
    }

    @Test
    fun computeRrMetrics_preBeRiskReduction_keepsInitialTargetRrAndReducesActiveRiskUsd() {
        val pos = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            initialStopLoss = 95.0,
            stopLoss = 98.0,
            takeProfit = 115.0,
            markPrice = 103.0,
            amount = 2.0,
            valuePerPoint = 1.0
        )
        val rr = pos.computeRrMetrics()
        assertAllFinite(rr, "preBeReduction")
        assertTrue(rr.hasValidRr)
        assertEquals(3.0, rr.targetRr, 1e-9)
        assertEquals(0.6, rr.currentR, 1e-9)
        assertFalse(rr.isRiskLocked)
        assertEquals("Residual risk must use active SL (2 * 2 * 1 = 4.0)", 4.0, rr.riskUsd, 1e-9)
        assertEquals(30.0, rr.rewardUsd, 1e-9)
    }

    // =========================================================================
    // 3. MT5 Gold Lot Position
    // =========================================================================

    @Test
    fun computeRrMetrics_mt5GoldLotPosition_exactUsdRiskRewardAndRatio() {
        val goldPos = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 2_650.0,
            stopLoss = 2_640.0,
            initialStopLoss = 2_640.0,
            takeProfit = 2_675.0,
            markPrice = 2_660.0,
            amount = 0.01,
            contractSize = 100.0,
            valuePerPoint = 100.0,
            quoteCurrency = "USD",
            isLotUnit = true
        )
        val rr = goldPos.computeRrMetrics()
        assertAllFinite(rr, "mt5Gold")
        assertTrue(rr.hasValidRr)
        assertEquals(10.0, rr.riskUsd, 1e-9)
        assertEquals(25.0, rr.rewardUsd, 1e-9)
        assertEquals(2.5, rr.targetRr, 1e-9)
        assertEquals(1.0, rr.currentR, 1e-9)
        assertFalse(rr.isRiskLocked)
    }

    // =========================================================================
    // 4. Edge Cases: Zero / NaN / Infinity / Equal SL==Entry
    // =========================================================================

    @Test
    fun computeRrMetrics_edgeCases_neverProduceNaNOrInfinityAndReturnSafeHasValidRrFalse() {
        val cases = listOf(
            "stopLoss=0" to buildPosition(stopLoss = 0.0, initialStopLoss = 0.0),
            "takeProfit=0" to buildPosition(takeProfit = 0.0),
            "entryPrice=0" to buildPosition(entryPrice = 0.0),
            "entryPrice<0" to buildPosition(entryPrice = -50.0),
            "NaN entry" to buildPosition(entryPrice = Double.NaN),
            "Inf entry" to buildPosition(entryPrice = Double.POSITIVE_INFINITY),
            "NaN sl" to buildPosition(stopLoss = Double.NaN, initialStopLoss = Double.NaN),
            "Inf sl" to buildPosition(stopLoss = Double.POSITIVE_INFINITY, initialStopLoss = Double.POSITIVE_INFINITY),
            "NaN tp" to buildPosition(takeProfit = Double.NaN),
            "Inf tp" to buildPosition(takeProfit = Double.NEGATIVE_INFINITY),
            "NaN mark" to buildPosition(markPrice = Double.NaN, takeProfit = 0.0),
            "LONG sl==entry with initialSl=0" to buildPosition(
                side = TradeSide.LONG,
                entryPrice = 100.0,
                stopLoss = 100.0,
                initialStopLoss = 0.0,
                takeProfit = 115.0
            ),
            "SHORT sl==entry with initialSl=0" to buildPosition(
                side = TradeSide.SHORT,
                entryPrice = 100.0,
                stopLoss = 100.0,
                initialStopLoss = 0.0,
                takeProfit = 85.0
            ),
            "Inverted LONG TP below entry" to buildPosition(
                side = TradeSide.LONG,
                entryPrice = 100.0,
                stopLoss = 95.0,
                takeProfit = 90.0
            ),
            "Inverted SHORT TP above entry" to buildPosition(
                side = TradeSide.SHORT,
                entryPrice = 100.0,
                stopLoss = 105.0,
                takeProfit = 110.0
            )
        )

        for ((label, pos) in cases) {
            val rr = pos.computeRrMetrics()
            assertAllFinite(rr, label)
            assertFalse("$label: expected hasValidRr == false", rr.hasValidRr)
        }

        // Valid SL/TP with NaN markPrice/amount/vpp must still stay completely finite
        val weirdAux = buildPosition(
            markPrice = Double.NaN,
            amount = Double.POSITIVE_INFINITY,
            valuePerPoint = Double.NaN,
            contractSize = Double.NaN
        )
        val weirdMetrics = weirdAux.computeRrMetrics(livePrice = Double.NEGATIVE_INFINITY)
        assertAllFinite(weirdMetrics, "nonFiniteAuxFields")
        assertTrue(weirdMetrics.hasValidRr)
        assertEquals(3.0, weirdMetrics.targetRr, 1e-9)
        assertEquals(0.0, weirdMetrics.currentR, 1e-9)
    }

    @Test
    fun computeRrMetrics_syncedBeProfitLocked_tpOnly_usdJpyDynamicVpp_andExtremePillCaps() {
        // H-1: Synced BE position (initialSL=0, SL==entry, TP=115) -> isRiskLocked=true, hasRiskUnit=false, rewardUsd computed
        val syncedBe = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 100.0,
            initialStopLoss = 0.0,
            takeProfit = 115.0,
            markPrice = 105.0,
            amount = 2.0
        )
        val beRr = syncedBe.computeRrMetrics()
        assertAllFinite(beRr, "syncedBe")
        assertFalse(beRr.hasRiskUnit)
        assertFalse(beRr.hasValidRr)
        assertTrue(beRr.isRiskLocked)
        assertEquals(0.0, beRr.lockedProfitUsd, 1e-9)
        assertEquals(0.0, beRr.riskUsd, 1e-9)
        assertEquals(30.0, beRr.rewardUsd, 1e-9)

        // H-1: Synced profit-locked position (initialSL=0, SL=104 > entry, TP=115) -> lockedProfitUsd=8.0, rewardUsd=30.0
        val syncedProfitLong = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 104.0,
            initialStopLoss = 0.0,
            takeProfit = 115.0,
            markPrice = 108.0,
            amount = 2.0
        )
        val profitLongRr = syncedProfitLong.computeRrMetrics()
        assertAllFinite(profitLongRr, "syncedProfitLong")
        assertFalse(profitLongRr.hasRiskUnit)
        assertFalse(profitLongRr.hasValidRr)
        assertTrue(profitLongRr.isRiskLocked)
        assertEquals(0.0, profitLongRr.lockedR, 1e-9)
        assertEquals(8.0, profitLongRr.lockedProfitUsd, 1e-9)
        assertEquals(0.0, profitLongRr.riskUsd, 1e-9)
        assertEquals(30.0, profitLongRr.rewardUsd, 1e-9)

        // H-1: TP-only position (SL=0, initialSL=0, TP=115) -> rewardUsd=30.0 reachable!
        val tpOnly = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 100.0,
            stopLoss = 0.0,
            initialStopLoss = 0.0,
            takeProfit = 115.0,
            amount = 2.0
        )
        val tpOnlyRr = tpOnly.computeRrMetrics()
        assertAllFinite(tpOnlyRr, "tpOnly")
        assertFalse(tpOnlyRr.hasRiskUnit)
        assertFalse(tpOnlyRr.hasValidRr)
        assertFalse(tpOnlyRr.isRiskLocked)
        assertEquals(0.0, tpOnlyRr.riskUsd, 1e-9)
        assertEquals(30.0, tpOnlyRr.rewardUsd, 1e-9)

        // M-4: MT5 USD/JPY dynamic VPP at SL (148.0), TP (154.0), and profit-locked SL (152.0)
        val usdJpy = buildPosition(
            side = TradeSide.LONG,
            entryPrice = 150.0,
            stopLoss = 148.0,
            initialStopLoss = 148.0,
            takeProfit = 154.0,
            markPrice = 152.0,
            amount = 0.10,
            contractSize = 100_000.0,
            valuePerPoint = 100_000.0 / 150.0,
            quoteCurrency = "USD",
            isLotUnit = true
        ).copy(symbol = "USD/JPY")
        val jpyRr = usdJpy.computeRrMetrics()
        assertAllFinite(jpyRr, "usdJpy")
        assertTrue(jpyRr.hasRiskUnit)
        assertTrue(jpyRr.hasValidRr)
        assertEquals(2.0, jpyRr.targetRr, 1e-9)
        assertEquals(20_000.0 / 148.0, jpyRr.riskUsd, 1e-4)
        assertEquals(40_000.0 / 154.0, jpyRr.rewardUsd, 1e-4)

        val usdJpyLocked = usdJpy.copy(stopLoss = 152.0)
        val jpyLockedRr = usdJpyLocked.computeRrMetrics()
        assertTrue(jpyLockedRr.isRiskLocked)
        assertEquals(20_000.0 / 152.0, jpyLockedRr.lockedProfitUsd, 1e-4)

        // M-5: Extreme R:R & currentR pill formatting caps
        assertEquals("R:R 1:99+", PositionCardBinder.formatTargetRrPill(150.0))
        assertEquals("R:R 1:12.5", PositionCardBinder.formatTargetRrPill(12.54))
        assertEquals("R:R 1:2.50", PositionCardBinder.formatTargetRrPill(2.5))
        assertEquals("+99R+", PositionCardBinder.formatCurrentRPill(125.0))
        assertEquals("-99R-", PositionCardBinder.formatCurrentRPill(-125.0))
        assertEquals("+14.3R", PositionCardBinder.formatCurrentRPill(14.32))
        assertEquals("-11.8R", PositionCardBinder.formatCurrentRPill(-11.82))
        assertEquals("+1.25R", PositionCardBinder.formatCurrentRPill(1.25))
        assertEquals("0.00R", PositionCardBinder.formatCurrentRPill(0.0))
    }

    // =========================================================================
    // 5. Branding, Launcher Icons & Position Card Layout Verification
    // =========================================================================

    @Test
    fun branding_stringsXmlAppNameIsApexQuant() {
        val stringsFile = File(resolveAppMainDir(), "res/values/strings.xml")
        assertTrue("strings.xml must exist", stringsFile.exists())
        val xml = stringsFile.readText()
        assertTrue(
            "app_name must be exactly 'ApexQuant'",
            xml.contains("""<string name="app_name">ApexQuant</string>""")
        )
    }

    @Test
    fun branding_adaptiveLauncherVectorsAreCustomApexQuantAndHaveMonochrome() {
        val resDir = File(resolveAppMainDir(), "res")
        val fgFile = File(resDir, "drawable/ic_launcher_foreground.xml")
        val bgFile = File(resDir, "drawable/ic_launcher_background.xml")
        val monoFile = File(resDir, "drawable/ic_launcher_monochrome.xml")
        val anydpiMain = File(resDir, "mipmap-anydpi-v26/ic_launcher.xml")
        val anydpiRound = File(resDir, "mipmap-anydpi-v26/ic_launcher_round.xml")

        assertTrue("ic_launcher_foreground.xml must exist", fgFile.exists())
        assertTrue("ic_launcher_background.xml must exist", bgFile.exists())
        assertTrue("ic_launcher_monochrome.xml must exist", monoFile.exists())
        assertTrue("mipmap-anydpi-v26/ic_launcher.xml must exist", anydpiMain.exists())
        assertTrue("mipmap-anydpi-v26/ic_launcher_round.xml must exist", anydpiRound.exists())

        val fgXml = fgFile.readText()
        val bgXml = bgFile.readText()
        val monoXml = monoFile.readText()

        assertFalse(
            "ic_launcher_foreground.xml must NOT contain default bugdroid green #3DDC84",
            fgXml.contains("#3DDC84", ignoreCase = true)
        )
        assertFalse(
            "ic_launcher_background.xml must NOT contain default bugdroid green #3DDC84",
            bgXml.contains("#3DDC84", ignoreCase = true)
        )
        assertTrue("ic_launcher_monochrome.xml must be a vector drawable", monoXml.contains("<vector"))
        assertTrue(anydpiMain.readText().contains("@drawable/ic_launcher_monochrome"))
        assertTrue(anydpiRound.readText().contains("@drawable/ic_launcher_monochrome"))
    }

    @Test
    fun branding_allFiveMipmapDensitiesHaveValidPngIconsAndZeroWebpDuplicates() {
        val resDir = File(resolveAppMainDir(), "res")
        val densities = listOf("mipmap-mdpi", "mipmap-hdpi", "mipmap-xhdpi", "mipmap-xxhdpi", "mipmap-xxxhdpi")
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        for (density in densities) {
            val dir = File(resDir, density)
            assertTrue("Missing mipmap folder: $density", dir.exists() && dir.isDirectory)

            val files = dir.listFiles()?.toList().orEmpty()
            val webps = files.filter { it.extension.equals("webp", ignoreCase = true) }
            assertTrue("Found leftover .webp duplicates in $density: ${webps.map { it.name }}", webps.isEmpty())

            for (iconName in listOf("ic_launcher.png", "ic_launcher_round.png")) {
                val png = File(dir, iconName)
                assertTrue("Missing $density/$iconName", png.exists() && png.isFile)
                val bytes = png.readBytes()
                assertTrue("$density/$iconName must be non-empty PNG", bytes.size > 64)
                for (i in pngMagic.indices) {
                    assertEquals(
                        "$density/$iconName has invalid PNG magic header at byte $i",
                        pngMagic[i],
                        bytes[i]
                    )
                }
            }
        }
    }

    @Test
    fun layout_itemPositionCardContainsLiveRrViewsAndBinderUsesComputeRrMetrics() {
        val mainDir = resolveAppMainDir()
        val cardLayout = File(mainDir, "res/layout/item_position_card.xml")
        assertTrue("item_position_card.xml must exist", cardLayout.exists())
        val xml = cardLayout.readText()
        assertTrue("item_position_card.xml must define tvPosRrRatio", xml.contains("@+id/tvPosRrRatio"))
        assertTrue("item_position_card.xml must define tvPosCurrentR", xml.contains("@+id/tvPosCurrentR"))
        assertTrue("item_position_card.xml must define tvPosRrDetail", xml.contains("@+id/tvPosRrDetail"))
        assertTrue("tvPosRrDetail must allow 2 lines to prevent truncation", xml.contains("""android:maxLines="2""""))

        val binderFile = File(mainDir, "java/com/example/mybot/core/ui/PositionCardBinder.kt")
        assertTrue("PositionCardBinder.kt must exist", binderFile.exists())
        val binderSrc = binderFile.readText()
        assertTrue(binderSrc.contains("computeRrMetrics()"))
        assertTrue(binderSrc.contains("tvPosRrRatio"))
        assertTrue(binderSrc.contains("tvPosCurrentR"))
        assertTrue(binderSrc.contains("tvPosRrDetail"))
    }
}
