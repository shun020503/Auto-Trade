package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IndicatorSnapshot
import com.example.mybot.core.contracts.PlaybookAnalysis
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin (ZERO `android.*` imports) closed-bar Price Action & Playbook Analyzer
 * implementing the trading rules from `02_kien_thuc_co_ban.md`:
 * 1. M1 Early-Watch Guard (excludes M1 from deep indicator analysis).
 * 2. MA 7 / MA 34 / MA 89 trend confirmation + MA 200 dynamic S&R anchor on H1+.
 * 3. Hard vs Soft Support/Resistance (`Cản cứng` = multi-touch or high-volume swing) +
 *    closed-candle reaction (Reversal / Continuation / Fake Break Bull & Bear Traps).
 * 4. Market structure phase (`SW_UP` / `SW_DOWN` / `SW_RANGE` vs `BREAKOUT_UP` / `BREAKOUT_DOWN`)
 *    and mid-range chop detection.
 * 5. Chart patterns (`DOUBLE_BOTTOM_W`, `DOUBLE_TOP_M`, `FLAG_CONTRACTING`, `BROADENING_LOA`)
 *    requiring >= 2 swing highs & >= 2 swing lows + volume-backed neckline breakout.
 * 6. Unfilled 2-candle Gaps (auto-erased once filled) & HTF (`1h`/`4h`/`1d`) FVG/Gap reliability.
 * 7. Scalp vs Intraday vs Swing style tagging.
 *
 * Strictly evaluates closed bars (`index <= n - 2` when `n >= 4`) to eliminate intra-bar repainting.
 */
object PlaybookPriceActionAnalyzer {

    private const val DINOSAUR_RVOL_THRESHOLD = 2.0
    private const val STRONG_VOLUME_RVOL = 1.35
    private const val REVERSAL_VOLUME_RVOL = 1.25
    private const val HARD_SR_SWING_RVOL = 1.80

    private data class SwingPivot(
        val index: Int,
        val price: Double,
        val bodyClose: Double,
        val rvol: Double,
        val isHigh: Boolean
    )

    private data class SrCluster(
        val level: Double,
        val touches: Int,
        val hasHighVolSwing: Boolean
    ) {
        val isHard: Boolean get() = touches >= 2 || hasHighVolSwing
    }

    private data class PatternResult(
        val code: String = "NONE",
        val labelVi: String = "",
        val completed: Boolean = false,
        val targetPrice: Double = 0.0
    )

    private data class GapResult(
        val hasGap: Boolean = false,
        val direction: String = "NONE",
        val low: Double = 0.0,
        val high: Double = 0.0
    )

    fun analyze(
        timeframe: String,
        candles: List<Candle>,
        snap: IndicatorSnapshot
    ): PlaybookAnalysis {
        val tf = timeframe.trim().lowercase(Locale.US).ifBlank { "4h" }
        val isM1 = tf == "1m"
        val isHtfReliable = tf == "1h" || tf == "4h" || tf == "1d" || tf == "1w"

        val (styleCode, styleLabel) = when (tf) {
            "1m" -> "M1_EARLY_WATCH" to "M1 (Chỉ xem đường giá & dấu hiệu sớm)"
            "3m", "5m" -> "SCALP" to "Scalp ${tf.uppercase(Locale.US)} (Ăn ngắn theo khung, hạn chế qua đêm)"
            "15m", "30m", "1h" -> "INTRADAY" to "Intraday ${tf.uppercase(Locale.US)} (Theo cản & đóng nến)"
            else -> "SWING" to "Swing ${tf.uppercase(Locale.US)} (Sóng lớn — bắt buộc Vol nhỏ)"
        }

        if (candles.size < 6) {
            val warns = if (isM1) {
                listOf("⚠️ Khung 1M chỉ dùng quan sát đường giá & dấu hiệu sớm — không phân tích sâu chỉ báo.")
            } else {
                emptyList()
            }
            return PlaybookAnalysis(
                maAlignment = if (isM1) "M1_SKIPPED" else "NEUTRAL",
                tradingStyle = styleCode,
                tradingStyleLabelVi = styleLabel,
                isM1EarlySignalOnly = isM1,
                fvgGapHtfReliable = isHtfReliable,
                warningsVi = warns,
                summaryVi = styleLabel
            )
        }

        val lastClosedIdx = (candles.size - 2).coerceAtLeast(1)
        val closedBar = candles[lastClosedIdx]
        val prevClosedBar = candles[(lastClosedIdx - 1).coerceAtLeast(0)]
        val refPrice = snap.currentPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: closedBar.close.takeIf { it.isFinite() && it > 0.0 }
            ?: 1.0
        val atr = snap.atrVal.takeIf { it.isFinite() && it > 0.0 }
            ?: closedBar.atr.takeIf { it.isFinite() && it > 0.0 }
            ?: max(refPrice * 0.004, 1e-8)

        val warnings = mutableListOf<String>()
        if (isM1) {
            warnings.add("⚠️ Khung 1M chỉ dùng quan sát đường giá & dấu hiệu sớm — không phân tích sâu chỉ báo.")
        }

        // 1. MA 7 / MA 34 / MA 89 trend confirmation (skipped on M1 per playbook)
        val ma7: Double
        val ma34: Double
        val ma89: Double
        val maAlignment: String
        if (isM1) {
            ma7 = 0.0
            ma34 = 0.0
            ma89 = 0.0
            maAlignment = "M1_SKIPPED"
        } else {
            ma7 = computeClosedSma(candles, lastClosedIdx, 7)
            ma34 = computeClosedSma(candles, lastClosedIdx, 34)
            ma89 = computeClosedSma(candles, lastClosedIdx, 89)
            val eps = max(refPrice * 1e-6, 1e-12)
            maAlignment = when {
                ma7 > ma34 + eps && ma34 > ma89 + eps && closedBar.close > ma89 -> "BULLISH"
                ma7 < ma34 - eps && ma34 < ma89 - eps && closedBar.close < ma89 -> "BEARISH"
                else -> "NEUTRAL"
            }
        }

        // 2. MA 200 dynamic S&R anchor (H1+)
        val ema200 = snap.ema200.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val ma200ZoneVi = if (isHtfReliable && ema200 > 0.0 && abs(refPrice - ema200) <= 1.25 * atr) {
            "Cản động MA200 (${tf.uppercase(Locale.US)} @ ${PriceFormatter.formatSmartPrice(ema200)}): giá đang tiến sát MA200 — có thể canh kê Limit theo phản ứng đóng nến"
        } else {
            ""
        }

        // 3. Closed-bar volume strength (Dinosaur Volume >= 2.0x, Strong Volume >= 1.35x)
        val closedRvol = resolveClosedBarRvol(candles, lastClosedIdx)
        val hasDinosaurVol = closedRvol >= DINOSAUR_RVOL_THRESHOLD
        val volumeConfirmed = closedRvol >= STRONG_VOLUME_RVOL

        // 4. Hard vs Soft Support/Resistance clusters on closed bars
        val pivots = detectClosedSwingPivots(candles, lastClosedIdx)
        val resClusters = clusterPivots(pivots.filter { it.isHigh }, atr * 0.45)
        val supClusters = clusterPivots(pivots.filter { !it.isHigh }, atr * 0.45)

        val nearestHardRes = resClusters
            .filter { it.level >= closedBar.close - 0.35 * atr }
            .sortedWith(compareByDescending<SrCluster> { it.isHard }.thenBy { abs(it.level - closedBar.close) })
            .firstOrNull()
            ?: resClusters.maxByOrNull { it.touches }
        val nearestHardSup = supClusters
            .filter { it.level <= closedBar.close + 0.35 * atr }
            .sortedWith(compareByDescending<SrCluster> { it.isHard }.thenBy { abs(closedBar.close - it.level) })
            .firstOrNull()
            ?: supClusters.maxByOrNull { it.touches }

        val hardRes = nearestHardRes?.level ?: snap.swingHigh.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val hardResTouches = nearestHardRes?.touches ?: 0
        val hardSup = nearestHardSup?.level ?: snap.swingLow.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val hardSupTouches = nearestHardSup?.touches ?: 0

        // 5. Closed-candle reaction at Hard S&R: Fake Break Trap / Reversal / Breakout Continuation
        val (candleCode, candleLabel) = detectClosedCandleSignal(
            closedBar = closedBar,
            prevBar = prevClosedBar,
            closedRvol = closedRvol,
            hardSup = hardSup,
            hardRes = hardRes,
            atr = atr
        )
        if (candleCode == "FAKE_BREAK_BULL_TRAP" || candleCode == "FAKE_BREAK_BEAR_TRAP") {
            warnings.add(candleLabel)
        }

        // 6. Sideway (SW_UP / SW_DOWN / SW_RANGE) vs Breakout phase & Mid-Range Chop
        val lookbackStart = max(0, lastClosedIdx - 24)
        val rangeWindow = candles.subList(lookbackStart, lastClosedIdx)
        val trHigh = rangeWindow.maxOfOrNull { it.high } ?: closedBar.high
        val trLow = rangeWindow.minOfOrNull { it.low } ?: closedBar.low
        val trSpan = max(trHigh - trLow, atr * 0.5)
        val trPos = ((closedBar.close - trLow) / trSpan).coerceIn(0.0, 1.0)

        val recentHighs = pivots.filter { it.isHigh }.takeLast(2)
        val recentLows = pivots.filter { !it.isHigh }.takeLast(2)
        val (phaseCode, phaseLabel) = when {
            closedBar.close > trHigh && volumeConfirmed ->
                "BREAKOUT_UP" to "Phá vỡ biên Sideway (Breakout Tăng + Vol)"
            closedBar.close < trLow && volumeConfirmed ->
                "BREAKOUT_DOWN" to "Phá vỡ biên Sideway (Breakout Giảm + Vol)"
            recentLows.size >= 2 && recentLows[1].price > recentLows[0].price + 0.15 * atr &&
                (recentHighs.size < 2 || recentHighs[1].price >= recentHighs[0].price - 0.15 * atr) ->
                "SW_UP" to "Sideway Up (Đáy nâng dần trong biên TR)"
            recentHighs.size >= 2 && recentHighs[1].price < recentHighs[0].price - 0.15 * atr &&
                (recentLows.size < 2 || recentLows[1].price <= recentLows[0].price + 0.15 * atr) ->
                "SW_DOWN" to "Sideway Down (Đỉnh hạ dần trong biên TR)"
            else ->
                "SW_RANGE" to "Sideway (TR) — Canh phản ứng 2 đầu cản cứng"
        }
        val isMidRangeChop = phaseCode == "SW_RANGE" && trPos in 0.32..0.68 && !volumeConfirmed
        if (isMidRangeChop) {
            warnings.add("⚖️ Giá đang kẹp giữa vùng Sideway (TR) — hạn chế vào giữa biên, chờ 2 đầu cản hoặc break kèm Vol to.")
        }

        // 7. Chart patterns (W, M, Flag, Broadening/Loa) requiring >= 2 swing highs & >= 2 swing lows
        val pattern = detectChartPattern(
            pivots = pivots,
            closedBar = closedBar,
            closedRvol = closedRvol,
            atr = atr
        )
        if (pattern.code == "BROADENING_LOA" && !pattern.completed) {
            warnings.add("⚠️ Mẫu hình Loa (biên giá mở rộng): đứng ngoài chờ break xác nhận kèm Vol to.")
        }

        // 8. Unfilled 2-candle Gap (erased automatically once filled)
        val gap = detectUnfilledGap(candles, lastClosedIdx, atr)

        val summaryParts = buildList {
            if (isM1) {
                add("M1 dấu hiệu sớm")
            } else {
                val maTag = when (maAlignment) {
                    "BULLISH" -> "MA 7/34/89 ▲ Tăng"
                    "BEARISH" -> "MA 7/34/89 ▼ Giảm"
                    else -> "MA 7/34/89 Giằng co"
                }
                add(maTag)
            }
            add(phaseLabel)
            if (hasDinosaurVol) {
                add("🔥 Vol khủng long (${String.format(Locale.US, "%.1fx", closedRvol)})")
            }
            if (pattern.code != "NONE") {
                add(pattern.labelVi)
            }
            if (candleCode != "NONE") {
                add(candleLabel)
            }
            if (gap.hasGap) {
                val gapTag = if (gap.direction == "BULL_GAP") "Gap Tăng chưa lấp" else "Gap Giảm chưa lấp"
                add(if (isHtfReliable) "$gapTag (H1+ uy tín)" else gapTag)
            }
        }

        return PlaybookAnalysis(
            ma7 = ma7,
            ma34 = ma34,
            ma89 = ma89,
            maAlignment = maAlignment,
            ma200DynamicZoneVi = ma200ZoneVi,
            marketStructurePhase = phaseCode,
            marketStructureLabelVi = phaseLabel,
            tradingStyle = styleCode,
            tradingStyleLabelVi = styleLabel,
            isM1EarlySignalOnly = isM1,
            hardSupport = hardSup,
            hardSupportTouches = hardSupTouches,
            hardResistance = hardRes,
            hardResistanceTouches = hardResTouches,
            candleSignalType = candleCode,
            candleSignalLabelVi = candleLabel,
            hasDinosaurVolume = hasDinosaurVol,
            volumeConfirmed = volumeConfirmed,
            chartPattern = pattern.code,
            chartPatternLabelVi = pattern.labelVi,
            patternCompleted = pattern.completed,
            patternTargetPrice = pattern.targetPrice,
            hasUnfilledGap = gap.hasGap,
            gapDirection = gap.direction,
            gapLow = gap.low,
            gapHigh = gap.high,
            fvgGapHtfReliable = isHtfReliable,
            isMidRangeChop = isMidRangeChop,
            warningsVi = warnings,
            summaryVi = summaryParts.joinToString(" • ")
        )
    }

    private fun computeClosedSma(candles: List<Candle>, endIdx: Int, period: Int): Double {
        val start = max(0, endIdx - period + 1)
        var sum = 0.0
        var count = 0
        for (i in start..endIdx) {
            val c = candles[i].close
            if (c.isFinite() && c > 0.0) {
                sum += c
                count++
            }
        }
        return if (count > 0) sum / count else 0.0
    }

    private fun resolveClosedBarRvol(candles: List<Candle>, idx: Int): Double {
        val bar = candles[idx]
        if (bar.rvol.isFinite() && bar.rvol > 0.0 && bar.rvol != 1.0) {
            return bar.rvol
        }
        val start = max(0, idx - 20)
        var sum = 0.0
        var count = 0
        for (i in start until idx) {
            val v = candles[i].volume
            if (v.isFinite() && v > 0.0) {
                sum += v
                count++
            }
        }
        val avg = if (count > 0) sum / count else 0.0
        return if (avg > 1e-12 && bar.volume.isFinite() && bar.volume > 0.0) {
            (bar.volume / avg).coerceIn(0.0, 20.0)
        } else {
            bar.rvol.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        }
    }

    private fun detectClosedSwingPivots(candles: List<Candle>, lastClosedIdx: Int): List<SwingPivot> {
        val start = max(2, lastClosedIdx - 52)
        val end = lastClosedIdx - 2
        if (end < start) return emptyList()
        val out = ArrayList<SwingPivot>(16)
        for (i in start..end) {
            val cur = candles[i]
            if (!cur.high.isFinite() || !cur.low.isFinite() || !cur.close.isFinite()) continue
            val isSwingHigh = cur.high >= candles[i - 1].high &&
                cur.high >= candles[i - 2].high &&
                cur.high >= candles[i + 1].high &&
                cur.high >= candles[i + 2].high &&
                (cur.high > candles[i - 1].high || cur.high > candles[i - 2].high) &&
                (cur.high > candles[i + 1].high || cur.high > candles[i + 2].high)
            val isSwingLow = cur.low <= candles[i - 1].low &&
                cur.low <= candles[i - 2].low &&
                cur.low <= candles[i + 1].low &&
                cur.low <= candles[i + 2].low &&
                (cur.low < candles[i - 1].low || cur.low < candles[i - 2].low) &&
                (cur.low < candles[i + 1].low || cur.low < candles[i + 2].low)
            val rvol = resolveClosedBarRvol(candles, i)
            if (isSwingHigh) {
                val prevHigh = out.lastOrNull { it.isHigh }
                if (prevHigh == null || i - prevHigh.index > 2 || cur.high > prevHigh.price) {
                    out.add(SwingPivot(i, cur.high, cur.close, rvol, isHigh = true))
                }
            }
            if (isSwingLow) {
                val prevLow = out.lastOrNull { !it.isHigh }
                if (prevLow == null || i - prevLow.index > 2 || cur.low < prevLow.price) {
                    out.add(SwingPivot(i, cur.low, cur.close, rvol, isHigh = false))
                }
            }
        }
        return out
    }

    private fun clusterPivots(pivots: List<SwingPivot>, tolerance: Double): List<SrCluster> {
        if (pivots.isEmpty()) return emptyList()
        val tol = max(tolerance, 1e-9)
        val sorted = pivots.sortedBy { it.price }
        val clusters = ArrayList<SrCluster>()
        var sum = sorted[0].price
        var count = 1
        var highVol = sorted[0].rvol >= HARD_SR_SWING_RVOL
        var anchor = sorted[0].price

        for (i in 1 until sorted.size) {
            val p = sorted[i]
            if (abs(p.price - anchor) <= tol) {
                sum += p.price
                count++
                if (p.rvol >= HARD_SR_SWING_RVOL) highVol = true
                anchor = sum / count
            } else {
                clusters.add(SrCluster(anchor, count, highVol))
                sum = p.price
                count = 1
                highVol = p.rvol >= HARD_SR_SWING_RVOL
                anchor = p.price
            }
        }
        clusters.add(SrCluster(anchor, count, highVol))
        return clusters
    }

    private fun detectClosedCandleSignal(
        closedBar: Candle,
        prevBar: Candle,
        closedRvol: Double,
        hardSup: Double,
        hardRes: Double,
        atr: Double
    ): Pair<String, String> {
        val range = max(closedBar.high - closedBar.low, 1e-12)
        val body = abs(closedBar.close - closedBar.open)
        val bodyRatio = body / range
        val upperWick = closedBar.high - max(closedBar.open, closedBar.close)
        val lowerWick = min(closedBar.open, closedBar.close) - closedBar.low
        val bullBar = closedBar.close > closedBar.open
        val bearBar = closedBar.close < closedBar.open

        // 1. Fake Break Bull Trap / Bear Trap at Hard S&R
        if (hardRes > 0.0 &&
            closedBar.high > hardRes + 0.05 * atr &&
            closedBar.close < hardRes &&
            upperWick >= 0.42 * range
        ) {
            return "FAKE_BREAK_BULL_TRAP" to "⚠️ Bẫy Bull Trap (Fake Break) tại cản ${PriceFormatter.formatSmartPrice(hardRes)}"
        }
        if (hardSup > 0.0 &&
            closedBar.low < hardSup - 0.05 * atr &&
            closedBar.close > hardSup &&
            lowerWick >= 0.42 * range
        ) {
            return "FAKE_BREAK_BEAR_TRAP" to "⚠️ Bẫy Bear Trap (Fake Break) tại cản ${PriceFormatter.formatSmartPrice(hardSup)}"
        }

        // 2. Closed-candle Breakout / Continuation with strong volume ("Đóng trên thì buy, đóng dưới thì sell")
        if (hardRes > 0.0 &&
            closedBar.close > hardRes &&
            prevBar.close <= hardRes &&
            closedRvol >= STRONG_VOLUME_RVOL &&
            bodyRatio >= 0.45 &&
            bullBar
        ) {
            return "CONTINUATION_BULL" to "✅ Đóng nến phá cản cứng lên + Vol ${String.format(Locale.US, "%.1fx", closedRvol)}"
        }
        if (hardSup > 0.0 &&
            closedBar.close < hardSup &&
            prevBar.close >= hardSup &&
            closedRvol >= STRONG_VOLUME_RVOL &&
            bodyRatio >= 0.45 &&
            bearBar
        ) {
            return "CONTINUATION_BEAR" to "✅ Đóng nến phá cản cứng xuống + Vol ${String.format(Locale.US, "%.1fx", closedRvol)}"
        }

        // 3. Reversal Candle / 2-Candle Engulfing at Hard S&R with Volume confirmation
        val nearSup = hardSup > 0.0 && (closedBar.low <= hardSup + 0.65 * atr && closedBar.close >= hardSup - 0.15 * atr)
        val nearRes = hardRes > 0.0 && (closedBar.high >= hardRes - 0.65 * atr && closedBar.close <= hardRes + 0.15 * atr)

        val bullPin = lowerWick >= 0.55 * range && (closedBar.close - closedBar.low) >= 0.60 * range
        val bearPin = upperWick >= 0.55 * range && (closedBar.high - closedBar.close) >= 0.60 * range
        val bullEngulf = bullBar && prevBar.close < prevBar.open &&
            closedBar.close >= prevBar.open && closedBar.open <= prevBar.close
        val bearEngulf = bearBar && prevBar.close > prevBar.open &&
            closedBar.close <= prevBar.open && closedBar.open >= prevBar.close

        if (nearSup && (bullPin || bullEngulf) && closedRvol >= REVERSAL_VOLUME_RVOL) {
            return "REVERSAL_BULL" to "✅ Nến đảo chiều tăng tại cản cứng + Vol ${String.format(Locale.US, "%.1fx", closedRvol)}"
        }
        if (nearRes && (bearPin || bearEngulf) && closedRvol >= REVERSAL_VOLUME_RVOL) {
            return "REVERSAL_BEAR" to "✅ Nến đảo chiều giảm tại cản cứng + Vol ${String.format(Locale.US, "%.1fx", closedRvol)}"
        }

        return "NONE" to ""
    }

    private fun detectChartPattern(
        pivots: List<SwingPivot>,
        closedBar: Candle,
        closedRvol: Double,
        atr: Double
    ): PatternResult {
        val highs = pivots.filter { it.isHigh }
        val lows = pivots.filter { !it.isHigh }
        // Rule from 02_kien_thuc_co_ban.md: "Phải đợi có ít nhất 2 đỉnh, 2 đáy mới vẽ mẫu hình"
        if (highs.size < 2 || lows.size < 2) return PatternResult()

        val h1 = highs[highs.size - 2]
        val h2 = highs[highs.size - 1]
        val l1 = lows[lows.size - 2]
        val l2 = lows[lows.size - 1]

        // 1. Double Bottom (W): second low higher close than first (allows slight wick sweep),
        //    neckline between L1 and L2 broken upward with strong volume!
        val neckW = highs.firstOrNull { it.index in (l1.index + 1) until l2.index }
        if (neckW != null &&
            l2.bodyClose >= l1.bodyClose - 0.10 * atr &&
            l2.price >= l1.price - 0.60 * atr &&
            closedBar.close > neckW.price &&
            closedRvol >= STRONG_VOLUME_RVOL
        ) {
            val height = max(neckW.price - min(l1.price, l2.price), atr)
            val target = neckW.price + height
            return PatternResult(
                code = "DOUBLE_BOTTOM_W",
                labelVi = "Mẫu hình W hoàn thiện (Break cổ + Vol • Mục tiêu ${PriceFormatter.formatSmartPrice(target)})",
                completed = true,
                targetPrice = target
            )
        }

        // 2. Double Top (M): second high lower close than first (allows slight wick sweep),
        //    neckline between H1 and H2 broken downward with strong volume!
        val neckM = lows.firstOrNull { it.index in (h1.index + 1) until h2.index }
        if (neckM != null &&
            h2.bodyClose <= h1.bodyClose + 0.10 * atr &&
            h2.price <= h1.price + 0.60 * atr &&
            closedBar.close < neckM.price &&
            closedRvol >= STRONG_VOLUME_RVOL
        ) {
            val height = max(max(h1.price, h2.price) - neckM.price, atr)
            val target = max(0.0, neckM.price - height)
            return PatternResult(
                code = "DOUBLE_TOP_M",
                labelVi = "Mẫu hình M hoàn thiện (Break cổ + Vol • Mục tiêu ${PriceFormatter.formatSmartPrice(target)})",
                completed = true,
                targetPrice = target
            )
        }

        // 3. Broadening / Megaphone (Loa): expanding range (H2 > H1 AND L2 < L1) -> stand aside until clean break!
        if (h2.price > h1.price + 0.25 * atr && l2.price < l1.price - 0.25 * atr) {
            val broken = (closedBar.close > h2.price || closedBar.close < l2.price) &&
                closedRvol >= STRONG_VOLUME_RVOL
            return PatternResult(
                code = "BROADENING_LOA",
                labelVi = if (broken) {
                    "Mẫu hình Loa đã break kèm Vol"
                } else {
                    "Mẫu hình Loa (Biên mở rộng — Đứng ngoài chờ break)"
                },
                completed = broken,
                targetPrice = 0.0
            )
        }

        // 4. Flag / Contracting Triangle (Cờ): shrinking range (H2 < H1 AND L2 > L1)
        if (h2.price < h1.price - 0.15 * atr && l2.price > l1.price + 0.15 * atr) {
            val brokenUp = closedBar.close > h2.price && closedRvol >= STRONG_VOLUME_RVOL
            val brokenDn = closedBar.close < l2.price && closedRvol >= STRONG_VOLUME_RVOL
            val span = max(h1.price - l1.price, atr)
            val target = when {
                brokenUp -> h2.price + span
                brokenDn -> max(0.0, l2.price - span)
                else -> 0.0
            }
            return PatternResult(
                code = "FLAG_CONTRACTING",
                labelVi = when {
                    brokenUp -> "Mẫu hình Cờ phá tăng + Vol (Mục tiêu ${PriceFormatter.formatSmartPrice(target)})"
                    brokenDn -> "Mẫu hình Cờ phá giảm + Vol (Mục tiêu ${PriceFormatter.formatSmartPrice(target)})"
                    else -> "Mẫu hình Cờ nén biên (Ưu tiên canh break kèm Vol)"
                },
                completed = brokenUp || brokenDn,
                targetPrice = target
            )
        }

        return PatternResult()
    }

    private fun detectUnfilledGap(candles: List<Candle>, lastClosedIdx: Int, atr: Double): GapResult {
        val minGapSize = max(atr * 0.15, 1e-9)
        val scanStart = max(1, lastClosedIdx - 40)
        for (i in lastClosedIdx downTo scanStart) {
            val prev = candles[i - 1]
            val cur = candles[i]
            // Bullish Gap: cur.low > prev.high
            if (cur.low > prev.high + minGapSize) {
                var filled = false
                for (j in (i + 1)..lastClosedIdx) {
                    if (candles[j].low <= prev.high) {
                        filled = true
                        break
                    }
                }
                if (!filled) {
                    return GapResult(hasGap = true, direction = "BULL_GAP", low = prev.high, high = cur.low)
                }
            }
            // Bearish Gap: cur.high < prev.low
            if (cur.high < prev.low - minGapSize) {
                var filled = false
                for (j in (i + 1)..lastClosedIdx) {
                    if (candles[j].high >= prev.low) {
                        filled = true
                        break
                    }
                }
                if (!filled) {
                    return GapResult(hasGap = true, direction = "BEAR_GAP", low = cur.high, high = prev.low)
                }
            }
        }
        return GapResult()
    }
}
