package com.example.mybot.core.ui

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin (ZERO `android.*` imports) structure & pullback overlay builder for
 * TradingView Lightweight Charts™ v4.2.1 (unified offline chart engine across Binance, Exness & MT5).
 *
 * Enforces Lightweight Charts v4 invariants:
 * - Strictly ascending Unix timestamps (`t[i] > t[i - 1]`) across all series and markers.
 * - Strictly finite positive OHLC & indicator values (`NaN` / `Infinity` never enter JSON).
 * - Consistent UTC+7 (`Asia/Ho_Chi_Minh`) display epoch offset across candles, indicators, markers, and ICT zones.
 */
object ChartStructureOverlayBuilder {

    const val UTC7_OFFSET_SEC: Long = 7L * 3600L
    private const val MAX_MARKERS: Int = 14
    private const val ZONE_LOOKBACK_BARS: Int = 48

    data class NormalizedBar(
        val timeSec: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val ema21: Double,
        val ema50: Double,
        val ema200: Double,
        val supertrendLine: Double,
        val supertrendDir: Int
    )

    data class SwingPoint(
        val barIndex: Int,
        val timeSec: Long,
        val price: Double,
        val isHigh: Boolean
    )

    private data class StructureMarker(
        val timeSec: Long,
        val position: String,
        val color: String,
        val shape: String,
        val text: String
    )

    fun buildChartKey(symbol: String, timeframe: String): String {
        val safeSymbol = symbol.trim().ifBlank { "BTC/USDT" }
        val safeTimeframe = timeframe.trim().ifBlank { "4h" }.lowercase(Locale.US)
        return "$safeSymbol|$safeTimeframe"
    }

    fun buildPayloadJson(
        symbol: String,
        timeframe: String,
        candles: List<Candle>,
        livePrice: Double,
        recommendation: TradeRecommendation?,
        activePosition: PositionItem?,
        exnessQuote: ExnessQuoteSnapshot? = null
    ): String {
        val safeSymbol = symbol.trim().ifBlank { "BTC/USDT" }
        val safeTimeframe = timeframe.trim().ifBlank { "4h" }
        val normalized = normalizeCandles(candles, livePrice)

        val effectivePrice = when {
            livePrice.isFinite() && livePrice > 0.0 -> livePrice
            normalized.isNotEmpty() -> normalized.last().close
            recommendation != null && recommendation.currentPrice.isFinite() && recommendation.currentPrice > 0.0 ->
                recommendation.currentPrice
            else -> 0.0
        }
        val (precision, minMove) = resolvePricePrecision(safeSymbol, effectivePrice)

        val candlesArr = JSONArray()
        val ema21Arr = JSONArray()
        val ema50Arr = JSONArray()
        val ema200Arr = JSONArray()
        val supertrendArr = JSONArray()

        for (bar in normalized) {
            candlesArr.put(
                JSONObject()
                    .put("time", bar.timeSec)
                    .putFinite("open", bar.open)
                    .putFinite("high", bar.high)
                    .putFinite("low", bar.low)
                    .putFinite("close", bar.close)
            )
            if (bar.ema21.isFinite() && bar.ema21 > 0.0) {
                ema21Arr.put(
                    JSONObject()
                        .put("time", bar.timeSec)
                        .putFinite("value", bar.ema21)
                )
            }
            if (bar.ema50.isFinite() && bar.ema50 > 0.0) {
                ema50Arr.put(
                    JSONObject()
                        .put("time", bar.timeSec)
                        .putFinite("value", bar.ema50)
                )
            }
            if (bar.ema200.isFinite() && bar.ema200 > 0.0) {
                ema200Arr.put(
                    JSONObject()
                        .put("time", bar.timeSec)
                        .putFinite("value", bar.ema200)
                )
            }
            if (bar.supertrendLine.isFinite() && bar.supertrendLine > 0.0) {
                val stColor = if (bar.supertrendDir >= 0) "#0ECB81" else "#F6465D"
                supertrendArr.put(
                    JSONObject()
                        .put("time", bar.timeSec)
                        .putFinite("value", bar.supertrendLine)
                        .put("color", stColor)
                )
            }
        }

        val zigZagPoints = detectConfirmedSwingZigZag(normalized)
        val swingZigZagArr = JSONArray()
        for (pt in zigZagPoints) {
            swingZigZagArr.put(
                JSONObject()
                    .put("time", pt.timeSec)
                    .putFinite("value", pt.price)
            )
        }

        val markersArr = buildStructureMarkersJson(normalized, zigZagPoints, recommendation)
        val zonesArr = buildPullbackZonesJson(normalized, recommendation)
        val priceLinesArr = buildPriceLinesJson(recommendation, activePosition, exnessQuote)
        val hudSummary = buildHudSummary(normalized, recommendation, exnessQuote)
        val tfSec = timeframeToSeconds(safeTimeframe)
        val nowSec = (System.currentTimeMillis() / 1000L) + UTC7_OFFSET_SEC

        return JSONObject()
            .put("symbol", safeSymbol)
            .put("timeframe", safeTimeframe)
            .put("timeframeSec", tfSec)
            .put("nowSec", nowSec)
            .put("chartKey", buildChartKey(safeSymbol, safeTimeframe))
            .put("pricePrecision", precision)
            .putFinite("minMove", minMove)
            .putFinite("livePrice", effectivePrice)
            .put("livePriceText", PriceFormatter.formatSmartPrice(effectivePrice))
            .put("hudSummary", hudSummary)
            .put("candles", candlesArr)
            .put("ema21", ema21Arr)
            .put("ema50", ema50Arr)
            .put("ema200", ema200Arr)
            .put("supertrend", supertrendArr)
            .put("swingZigZag", swingZigZagArr)
            .put("markers", markersArr)
            .put("zones", zonesArr)
            .put("priceLines", priceLinesArr)
            .toString()
    }

    fun buildLiveTickJson(
        candles: List<Candle>,
        livePrice: Double,
        recommendation: TradeRecommendation?,
        activePosition: PositionItem?,
        exnessQuote: ExnessQuoteSnapshot? = null,
        timeframe: String = "",
        chartKey: String = ""
    ): String {
        val normalized = normalizeCandles(candles, livePrice)
        val lastBar = normalized.lastOrNull()
        val effectivePrice = when {
            livePrice.isFinite() && livePrice > 0.0 -> livePrice
            lastBar != null -> lastBar.close
            recommendation != null && recommendation.currentPrice.isFinite() && recommendation.currentPrice > 0.0 ->
                recommendation.currentPrice
            else -> 0.0
        }
        val inferredTfSec = when {
            timeframe.isNotBlank() -> timeframeToSeconds(timeframe)
            normalized.size >= 2 -> (normalized.last().timeSec - normalized[normalized.lastIndex - 1].timeSec)
                .coerceAtLeast(60L)
            else -> 0L
        }
        val nowSec = (System.currentTimeMillis() / 1000L) + UTC7_OFFSET_SEC

        val root = JSONObject()
            .putFinite("livePrice", effectivePrice)
            .put("livePriceText", PriceFormatter.formatSmartPrice(effectivePrice))
            .put("nowSec", nowSec)
            .put("timeframeSec", inferredTfSec)
            .put("hudSummary", buildHudSummary(normalized, recommendation, exnessQuote))
            .put("priceLines", buildPriceLinesJson(recommendation, activePosition, exnessQuote))

        if (chartKey.isNotBlank()) {
            root.put("chartKey", chartKey)
        }

        if (lastBar != null) {
            root.put(
                "lastBar",
                JSONObject()
                    .put("time", lastBar.timeSec)
                    .putFinite("open", lastBar.open)
                    .putFinite("high", lastBar.high)
                    .putFinite("low", lastBar.low)
                    .putFinite("close", lastBar.close)
            )
        }
        return root.toString()
    }

    fun timeframeToSeconds(timeframe: String): Long = when (timeframe.trim().lowercase(Locale.US)) {
        "1m" -> 60L
        "3m" -> 180L
        "5m" -> 300L
        "15m" -> 900L
        "30m" -> 1_800L
        "1h", "60m" -> 3_600L
        "2h" -> 7_200L
        "4h" -> 14_400L
        "6h" -> 21_600L
        "12h" -> 43_200L
        "1d" -> 86_400L
        "1w" -> 604_800L
        else -> 14_400L
    }

    fun normalizeCandles(candles: List<Candle>, livePrice: Double): List<NormalizedBar> {
        if (candles.isEmpty()) return emptyList()
        val sortedUnique = TreeMap<Long, NormalizedBar>()

        for (c in candles) {
            if (c.timestampMs <= 0L) continue
            if (!c.open.isFinite() || c.open <= 0.0) continue
            if (!c.high.isFinite() || c.high <= 0.0) continue
            if (!c.low.isFinite() || c.low <= 0.0) continue
            if (!c.close.isFinite() || c.close <= 0.0) continue

            val timeSec = (c.timestampMs / 1000L) + UTC7_OFFSET_SEC
            val high = max(max(c.high, c.open), c.close)
            val low = min(min(c.low, c.open), c.close)

            sortedUnique[timeSec] = NormalizedBar(
                timeSec = timeSec,
                open = c.open,
                high = high,
                low = low,
                close = c.close,
                ema21 = c.ema21,
                ema50 = c.ema50,
                ema200 = c.ema200,
                supertrendLine = c.supertrendLine,
                supertrendDir = c.supertrendDir
            )
        }

        val list = sortedUnique.values.toMutableList()
        if (list.isNotEmpty() && livePrice.isFinite() && livePrice > 0.0) {
            val lastIdx = list.lastIndex
            val last = list[lastIdx]
            list[lastIdx] = last.copy(
                close = livePrice,
                high = max(last.high, livePrice),
                low = min(last.low, livePrice)
            )
        }
        return list
    }

    fun resolvePricePrecision(symbol: String, refPrice: Double): Pair<Int, Double> {
        val upper = symbol.trim().uppercase(Locale.US)
        val p = if (refPrice.isFinite() && refPrice > 0.0) abs(refPrice) else 100.0
        return when {
            upper == "XAU/USD" || upper == "WTI/USD" || upper == "US30" ||
                upper == "NAS100" || upper == "SPX500" -> 2 to 0.01
            upper == "XAG/USD" || upper.endsWith("/JPY") -> 3 to 0.001
            upper.startsWith("EUR/") || upper.startsWith("GBP/") || upper.startsWith("AUD/") ||
                upper.startsWith("NZD/") || upper.startsWith("USD/CAD") || upper.startsWith("USD/CHF") ->
                5 to 0.00001
            p >= 1000.0 -> 2 to 0.01
            p >= 100.0 -> 2 to 0.01
            p >= 1.0 -> 4 to 0.0001
            p >= 0.01 -> 5 to 0.00001
            p >= 0.001 -> 6 to 0.000001
            else -> 8 to 0.00000001
        }
    }

    /**
     * Detects non-repainting 5-bar confirmed Swing Highs and Swing Lows strictly on closed bars
     * `i in 2..(n - 4)` and consolidates consecutive same-side swings into an alternating
     * `Peak -> Trough -> Peak -> Trough` ZigZag sequence with strictly ascending timestamps.
     */
    fun detectConfirmedSwingZigZag(bars: List<NormalizedBar>): List<SwingPoint> {
        val n = bars.size
        if (n < 6) return emptyList()

        val zigZag = mutableListOf<SwingPoint>()
        for (i in 2..(n - 4)) {
            val p2 = bars[i - 2]
            val p1 = bars[i - 1]
            val c = bars[i]
            val n1 = bars[i + 1]
            val n2 = bars[i + 2]

            val isSwingHigh = c.high >= p1.high && c.high > p2.high && c.high >= n1.high && c.high > n2.high
            val isSwingLow = c.low <= p1.low && c.low < p2.low && c.low <= n1.low && c.low < n2.low
            if (!isSwingHigh && !isSwingLow) continue

            val candidate = when {
                isSwingHigh && isSwingLow -> {
                    val lastWasHigh = zigZag.lastOrNull()?.isHigh
                    val chooseHigh = when (lastWasHigh) {
                        true -> false
                        false -> true
                        null -> c.close >= c.open
                    }
                    SwingPoint(
                        barIndex = i,
                        timeSec = c.timeSec,
                        price = if (chooseHigh) c.high else c.low,
                        isHigh = chooseHigh
                    )
                }
                isSwingHigh -> SwingPoint(barIndex = i, timeSec = c.timeSec, price = c.high, isHigh = true)
                else -> SwingPoint(barIndex = i, timeSec = c.timeSec, price = c.low, isHigh = false)
            }

            if (zigZag.isEmpty()) {
                zigZag.add(candidate)
            } else {
                val prev = zigZag.last()
                if (prev.isHigh == candidate.isHigh) {
                    val replacesPrev = if (candidate.isHigh) {
                        candidate.price >= prev.price
                    } else {
                        candidate.price <= prev.price
                    }
                    if (replacesPrev) {
                        zigZag[zigZag.lastIndex] = candidate
                    }
                } else if (candidate.timeSec > prev.timeSec) {
                    zigZag.add(candidate)
                }
            }
        }
        return zigZag
    }

    private fun buildStructureMarkersJson(
        bars: List<NormalizedBar>,
        zigZag: List<SwingPoint>,
        recommendation: TradeRecommendation?
    ): JSONArray {
        if (bars.isEmpty() || zigZag.isEmpty()) return JSONArray()

        val byTime = TreeMap<Long, StructureMarker>()
        var prevHigh: Double? = null
        var prevLow: Double? = null
        var lastHighWasLower = false
        var lastLowWasHigher = false

        for (pt in zigZag) {
            if (pt.isHigh) {
                val ph = prevHigh
                if (ph != null) {
                    val isHh = pt.price >= ph
                    lastHighWasLower = !isHh
                    byTime[pt.timeSec] = StructureMarker(
                        timeSec = pt.timeSec,
                        position = "aboveBar",
                        color = if (isHh) "#0ECB81" else "#F0B90B",
                        shape = "arrowDown",
                        text = if (isHh) "HH" else "LH"
                    )
                }
                prevHigh = pt.price
            } else {
                val pl = prevLow
                if (pl != null) {
                    val isHl = pt.price >= pl
                    lastLowWasHigher = isHl
                    byTime[pt.timeSec] = StructureMarker(
                        timeSec = pt.timeSec,
                        position = "belowBar",
                        color = if (isHl) "#00E5FF" else "#F6465D",
                        shape = "arrowUp",
                        text = if (isHl) "HL" else "LL"
                    )
                }
                prevLow = pt.price
            }
        }

        // Detect latest closed-bar structure break (BOS / MSS)
        val lastClosedIdx = bars.size - 2
        if (lastClosedIdx >= 3) {
            val lastSwingHigh = zigZag.lastOrNull { it.isHigh }
            val lastSwingLow = zigZag.lastOrNull { !it.isHigh }

            var bullBreakIdx = -1
            if (lastSwingHigh != null && lastSwingHigh.barIndex + 1 <= lastClosedIdx) {
                for (j in (lastSwingHigh.barIndex + 1)..lastClosedIdx) {
                    if (bars[j].close > lastSwingHigh.price) {
                        bullBreakIdx = j
                        break
                    }
                }
            }

            var bearBreakIdx = -1
            if (lastSwingLow != null && lastSwingLow.barIndex + 1 <= lastClosedIdx) {
                for (j in (lastSwingLow.barIndex + 1)..lastClosedIdx) {
                    if (bars[j].close < lastSwingLow.price) {
                        bearBreakIdx = j
                        break
                    }
                }
            }

            if (bullBreakIdx >= 0 && bullBreakIdx >= bearBreakIdx) {
                val bar = bars[bullBreakIdx]
                val isMss = lastHighWasLower || recommendation?.ict?.mssBullish == true
                val label = if (isMss) "MSS ▲" else "BOS ▲"
                val existing = byTime[bar.timeSec]
                byTime[bar.timeSec] = StructureMarker(
                    timeSec = bar.timeSec,
                    position = "belowBar",
                    color = "#0ECB81",
                    shape = "arrowUp",
                    text = if (existing != null) "${existing.text} • $label" else label
                )
            } else if (bearBreakIdx >= 0) {
                val bar = bars[bearBreakIdx]
                val isMss = lastLowWasHigher || recommendation?.ict?.mssBearish == true
                val label = if (isMss) "MSS ▼" else "BOS ▼"
                val existing = byTime[bar.timeSec]
                byTime[bar.timeSec] = StructureMarker(
                    timeSec = bar.timeSec,
                    position = "aboveBar",
                    color = "#F6465D",
                    shape = "arrowDown",
                    text = if (existing != null) "${existing.text} • $label" else label
                )
            }
        }

        val recent = byTime.values.toList().takeLast(MAX_MARKERS)
        val arr = JSONArray()
        for (m in recent) {
            arr.put(
                JSONObject()
                    .put("time", m.timeSec)
                    .put("position", m.position)
                    .put("color", m.color)
                    .put("shape", m.shape)
                    .put("text", m.text)
            )
        }
        return arr
    }

    private fun buildPullbackZonesJson(
        bars: List<NormalizedBar>,
        recommendation: TradeRecommendation?
    ): JSONArray {
        val arr = JSONArray()
        val rec = recommendation ?: return arr
        if (bars.isEmpty()) return arr

        val startIdx = (bars.size - ZONE_LOOKBACK_BARS).coerceAtLeast(0)
        val startTimeSec = bars[startIdx].timeSec
        val endTimeSec = bars.last().timeSec
        val ict = rec.ict

        fun addZone(
            id: String,
            label: String,
            low: Double,
            high: Double,
            fillColor: String,
            borderColor: String
        ) {
            if (!low.isFinite() || !high.isFinite() || low <= 0.0 || high <= low) return
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("label", label)
                    .putFinite("low", low)
                    .putFinite("high", high)
                    .put("startTime", startTimeSec)
                    .put("endTime", endTimeSec)
                    .put("fillColor", fillColor)
                    .put("borderColor", borderColor)
            )
        }

        if (ict.hasBullOb && ict.bullObLow > 0.0 && ict.bullObHigh > ict.bullObLow) {
            addZone(
                id = "ict_bull_ob",
                label = "ICT OB Mua",
                low = ict.bullObLow,
                high = ict.bullObHigh,
                fillColor = "rgba(14, 203, 129, 0.16)",
                borderColor = "#0ECB81"
            )
        }
        if (ict.hasBullFvg && ict.bullFvgLow > 0.0 && ict.bullFvgHigh > ict.bullFvgLow) {
            addZone(
                id = "ict_bull_fvg",
                label = "ICT FVG Mua",
                low = ict.bullFvgLow,
                high = ict.bullFvgHigh,
                fillColor = "rgba(0, 229, 255, 0.15)",
                borderColor = "#00E5FF"
            )
        }
        if (ict.hasBearOb && ict.bearObLow > 0.0 && ict.bearObHigh > ict.bearObLow) {
            addZone(
                id = "ict_bear_ob",
                label = "ICT OB Bán",
                low = ict.bearObLow,
                high = ict.bearObHigh,
                fillColor = "rgba(246, 70, 93, 0.16)",
                borderColor = "#F6465D"
            )
        }
        if (ict.hasBearFvg && ict.bearFvgLow > 0.0 && ict.bearFvgHigh > ict.bearFvgLow) {
            addZone(
                id = "ict_bear_fvg",
                label = "ICT FVG Bán",
                low = ict.bearFvgLow,
                high = ict.bearFvgHigh,
                fillColor = "rgba(255, 152, 0, 0.16)",
                borderColor = "#FF9800"
            )
        }

        if (rec.recommendedSide == TradeSide.LONG &&
            ict.bullOte62.isFinite() && ict.bullOte79.isFinite() &&
            ict.bullOte62 > 0.0 && ict.bullOte79 > 0.0
        ) {
            val oteLow = min(ict.bullOte62, ict.bullOte79)
            val oteHigh = max(ict.bullOte62, ict.bullOte79)
            if (oteHigh > oteLow) {
                addZone(
                    id = "ote_pullback_long",
                    label = "Vùng Hồi OTE (0.62-0.79)",
                    low = oteLow,
                    high = oteHigh,
                    fillColor = "rgba(240, 185, 11, 0.14)",
                    borderColor = "#F0B90B"
                )
            }
        } else if (rec.recommendedSide == TradeSide.SHORT &&
            ict.bearOte62.isFinite() && ict.bearOte79.isFinite() &&
            ict.bearOte62 > 0.0 && ict.bearOte79 > 0.0
        ) {
            val oteLow = min(ict.bearOte62, ict.bearOte79)
            val oteHigh = max(ict.bearOte62, ict.bearOte79)
            if (oteHigh > oteLow) {
                addZone(
                    id = "ote_pullback_short",
                    label = "Vùng Hồi OTE (0.62-0.79)",
                    low = oteLow,
                    high = oteHigh,
                    fillColor = "rgba(240, 185, 11, 0.14)",
                    borderColor = "#F0B90B"
                )
            }
        }

        return arr
    }

    private fun buildPriceLinesJson(
        recommendation: TradeRecommendation?,
        activePosition: PositionItem?,
        exnessQuote: ExnessQuoteSnapshot? = null
    ): JSONArray {
        val arr = JSONArray()

        fun addLine(
            title: String,
            price: Double,
            color: String,
            lineStyle: String,
            lineWidth: Int = 1
        ) {
            if (!price.isFinite() || price <= 0.0) return
            arr.put(
                JSONObject()
                    .put("title", title)
                    .putFinite("price", price)
                    .put("color", color)
                    .put("lineStyle", lineStyle)
                    .put("lineWidth", lineWidth)
                    .put("axisLabelVisible", true)
            )
        }

        if (activePosition != null) {
            addLine(
                title = "ENTRY ${activePosition.side.id}",
                price = activePosition.entryPrice,
                color = "#60A5FA",
                lineStyle = "solid",
                lineWidth = 2
            )
            if (activePosition.stopLoss.isFinite() && activePosition.stopLoss > 0.0) {
                val slColor = when {
                    activePosition.trailingActivated && activePosition.breakevenActivated -> "#0ECB81"
                    activePosition.trailingActivated -> "#F0B90B"
                    activePosition.breakevenActivated -> "#38BDF8"
                    else -> "#F6465D"
                }
                val slTitle = when {
                    activePosition.trailingActivated && activePosition.trailingReason.isNotBlank() ->
                        "TRAIL SL • ${activePosition.trailingReason}"
                    activePosition.trailingActivated -> "TRAIL SL"
                    activePosition.breakevenActivated -> "BE SL"
                    else -> "SL"
                }
                addLine(
                    title = slTitle,
                    price = activePosition.stopLoss,
                    color = slColor,
                    lineStyle = "solid",
                    lineWidth = 2
                )
            }
            if (activePosition.takeProfit.isFinite() && activePosition.takeProfit > 0.0) {
                addLine(
                    title = "TP",
                    price = activePosition.takeProfit,
                    color = "#0ECB81",
                    lineStyle = "dashed",
                    lineWidth = 1
                )
            }
        } else if (recommendation != null) {
            addLine(
                title = "AI Entry (${recommendation.recommendedSide.id})",
                price = recommendation.recommendedEntry,
                color = "#60A5FA",
                lineStyle = "dashed",
                lineWidth = 1
            )
            val baseEntry = recommendation.recommendedEntry
            val pbEntry = recommendation.pullbackEntry
            val pbDiffers = pbEntry.isFinite() && pbEntry > 0.0 && (
                !baseEntry.isFinite() || baseEntry <= 0.0 ||
                    (abs(pbEntry - baseEntry) / baseEntry) > 0.0015
                )
            if (pbDiffers) {
                addLine(
                    title = "Chờ Hồi EMA21/OTE",
                    price = pbEntry,
                    color = "#F0B90B",
                    lineStyle = "dotted",
                    lineWidth = 1
                )
            }
            if (recommendation.stopLoss.isFinite() && recommendation.stopLoss > 0.0) {
                addLine(
                    title = "AI SL",
                    price = recommendation.stopLoss,
                    color = "#F6465D",
                    lineStyle = "dashed",
                    lineWidth = 1
                )
            }
            if (recommendation.tp2Price.isFinite() && recommendation.tp2Price > 0.0) {
                addLine(
                    title = "AI TP2",
                    price = recommendation.tp2Price,
                    color = "#0ECB81",
                    lineStyle = "dashed",
                    lineWidth = 1
                )
            }
        }

        if (exnessQuote != null && exnessQuote.isLiveExness) {
            val bid = exnessQuote.bid
            val ask = exnessQuote.ask
            if (bid.isFinite() && ask.isFinite() && bid > 0.0 && ask > 0.0 && abs(ask - bid) > 0.0) {
                addLine(
                    title = "Exness Bid",
                    price = bid,
                    color = "#38BDF8",
                    lineStyle = "dashed",
                    lineWidth = 1
                )
                addLine(
                    title = "Exness Ask",
                    price = ask,
                    color = "#F0B90B",
                    lineStyle = "dashed",
                    lineWidth = 1
                )
            }
        }

        return arr
    }

    fun buildHudSummary(
        bars: List<NormalizedBar>,
        recommendation: TradeRecommendation?,
        exnessQuote: ExnessQuoteSnapshot? = null
    ): String {
        val baseSummary = if (recommendation != null) {
            val parts = mutableListOf<String>()
            val trend = recommendation.trendStatus.ifBlank { recommendation.recommendedSide.id }
            parts.add("Xu hướng: $trend")
            if (recommendation.entryType.isNotBlank()) {
                parts.add(recommendation.entryType)
            }
            if (recommendation.ict.priceZoneLabel.isNotBlank()) {
                parts.add(recommendation.ict.priceZoneLabel)
            }
            parts.joinToString(" • ")
        } else {
            val last = bars.lastOrNull()
            if (last == null) {
                "Đang đồng bộ cấu trúc xu hướng & nhịp hồi..."
            } else {
                val e21 = last.ema21
                val e50 = last.ema50
                val e200 = last.ema200
                when {
                    e21.isFinite() && e50.isFinite() && e200.isFinite() &&
                        e21 > e50 && e50 > e200 && e200 > 0.0 ->
                        "Xu hướng: Tăng cấu trúc (EMA21 > EMA50 > EMA200)"
                    e21.isFinite() && e50.isFinite() && e200.isFinite() &&
                        e21 < e50 && e50 < e200 && e21 > 0.0 ->
                        "Xu hướng: Giảm cấu trúc (EMA21 < EMA50 < EMA200)"
                    e21.isFinite() && e50.isFinite() && e21 > e50 && e50 > 0.0 ->
                        "Xu hướng: Hồi tăng ngắn hạn (EMA21 > EMA50)"
                    e21.isFinite() && e50.isFinite() && e21 < e50 && e21 > 0.0 ->
                        "Xu hướng: Hồi giảm ngắn hạn (EMA21 < EMA50)"
                    else -> "Đang đồng bộ cấu trúc xu hướng & nhịp hồi..."
                }
            }
        }

        if (exnessQuote != null &&
            exnessQuote.bid.isFinite() && exnessQuote.ask.isFinite() &&
            exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0
        ) {
            val bidTxt = PriceFormatter.formatSmartPrice(exnessQuote.bid)
            val askTxt = PriceFormatter.formatSmartPrice(exnessQuote.ask)
            val spreadVal = if (exnessQuote.spread.isFinite() && exnessQuote.spread >= 0.0) {
                exnessQuote.spread
            } else {
                max(0.0, exnessQuote.ask - exnessQuote.bid)
            }
            val spreadTxt = if (spreadVal > 0.0) " (Spread ${PriceFormatter.formatSmartPrice(spreadVal)})" else ""
            val prefix = if (exnessQuote.isLiveExness) "⚡ Exness" else "📡 Spot"
            return "$prefix Bid $bidTxt / Ask $askTxt$spreadTxt • $baseSummary"
        }

        return baseSummary
    }

    private fun JSONObject.putFinite(key: String, value: Double): JSONObject {
        if (value.isFinite()) {
            put(key, value)
        }
        return this
    }
}
