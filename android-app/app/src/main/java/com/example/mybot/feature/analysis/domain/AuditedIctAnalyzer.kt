package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.IctAnalysis
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * Audited Inner Circle Trader (ICT) Layer-8 Quantitative Structure Analyzer:
 * 1. Body-Anchored Dealing Range (last 32 bars), Equilibrium (50% EQ), Discount (<= 45%) /
 *    Premium (>= 55%), Bullish & Bearish OTE (0.62 / 0.705 / 0.79), SD Targets (-0.5 / -1.0).
 * 2. Confirmed Closed-Bar 3-Candle FVG (i up to n - 3 when n >= 4 so live bar n - 1 never repaints)
 *    with unmitigated nearest-zone selection & creating-candle invalidation level.
 * 3. Imbalance-Qualified Order Blocks (ICT 2022 rule: "Without the imbalance, there is no OB")
 *    with Open & 50% Mean Threshold (MT) and wick invalidation.
 * 4. SSL/BSL Liquidity Sweep, Displacement Body-Close Market Structure Shift (MSS),
 *    Clustered Equal Highs / Equal Lows (EQH/EQL), and Draw on Liquidity (DOL).
 * 5. New York Local Time Killzones, 5 x 20-minute ICT Macro Windows & NY Lunch Dead Zone.
 */
object AuditedIctAnalyzer {

    internal data class IctProtectedZone(
        val index: Int,
        val gapLow: Double,
        val gapHigh: Double,
        val obLow: Double,
        val obHigh: Double
    )

    internal data class UnmitigatedIctZones(
        val bullZones: List<IctProtectedZone>,
        val bearZones: List<IctProtectedZone>
    )

    private data class FvgCandidate(
        val index: Int,
        val gapLow: Double,
        val gapHigh: Double,
        val creatingExtreme: Double,
        val obLow: Double,
        val obHigh: Double,
        val obMt: Double,
        val obWick: Double
    )

    private data class ObInfo(
        val obLow: Double,
        val obHigh: Double,
        val obMt: Double,
        val obWick: Double
    )

    private data class SweepInfo(
        val detected: Boolean,
        val sweptLevel: Double,
        val wickExtreme: Double
    )

    private data class TimeWindowInfo(
        val nyTimeStr: String,
        val killzoneLabel: String,
        val isKillzoneActive: Boolean,
        val isMacroWindow: Boolean,
        val macroWindowLabel: String,
        val isNyLunch: Boolean
    )

    private fun safeDouble(v: Double, defaultVal: Double = 0.0): Double =
        if (v.isFinite()) v else defaultVal

    private fun roundLevel(v: Double): Double {
        val f = safeDouble(v, 0.0)
        val absF = abs(f)
        if (absF == 0.0) return 0.0
        val decimals = when {
            absF < 0.0001 -> 12
            absF < 0.01 -> 10
            else -> 6
        }
        val factor = 10.0.pow(decimals)
        return round(f * factor) / factor
    }

    private fun formatSummaryLevel(v: Double): String {
        if (!v.isFinite() || v == 0.0) return "0"
        return PriceFormatter.formatSmartPrice(v)
    }

    private fun computeNyTimeWindow(nowEpochMs: Long): TimeWindowInfo {
        val nyTz = TimeZone.getTimeZone("America/New_York")
        val hour: Int
        val minute: Int
        val tzName: String

        if (nyTz.id == "America/New_York") {
            val cal = Calendar.getInstance(nyTz, Locale.US)
            cal.timeInMillis = nowEpochMs
            hour = cal.get(Calendar.HOUR_OF_DAY)
            minute = cal.get(Calendar.MINUTE)
            tzName = if (nyTz.inDaylightTime(Date(nowEpochMs))) "EDT" else "EST"
        } else {
            // Exact US DST fallback rule (2nd Sunday of March 07:00 UTC -> 1st Sunday of Nov 06:00 UTC)
            val utcTz = TimeZone.getTimeZone("UTC")
            val utcCal = Calendar.getInstance(utcTz, Locale.US)
            utcCal.timeInMillis = nowEpochMs
            val year = utcCal.get(Calendar.YEAR)

            val marCal = Calendar.getInstance(utcTz, Locale.US).apply {
                clear()
                set(year, Calendar.MARCH, 1, 7, 0, 0)
            }
            val daysToFirstSunMar = (Calendar.SUNDAY - marCal.get(Calendar.DAY_OF_WEEK) + 7) % 7
            marCal.add(Calendar.DAY_OF_MONTH, daysToFirstSunMar + 7)
            val dstStartMs = marCal.timeInMillis

            val novCal = Calendar.getInstance(utcTz, Locale.US).apply {
                clear()
                set(year, Calendar.NOVEMBER, 1, 6, 0, 0)
            }
            val daysToFirstSunNov = (Calendar.SUNDAY - novCal.get(Calendar.DAY_OF_WEEK) + 7) % 7
            novCal.add(Calendar.DAY_OF_MONTH, daysToFirstSunNov)
            val dstEndMs = novCal.timeInMillis

            val isEdt = nowEpochMs in dstStartMs until dstEndMs
            val offsetMs = (if (isEdt) -4L else -5L) * 3_600_000L
            val nyCal = Calendar.getInstance(utcTz, Locale.US)
            nyCal.timeInMillis = nowEpochMs + offsetMs
            hour = nyCal.get(Calendar.HOUR_OF_DAY)
            minute = nyCal.get(Calendar.MINUTE)
            tzName = if (isEdt) "EDT" else "EST"
        }

        val mins = hour * 60 + minute
        val timeStr = String.format(Locale.US, "%02d:%02d %s", hour, minute, tzName)
        val isNyLunch = mins in (12 * 60) until (13 * 60 + 30)

        val isKillzoneActive: Boolean
        var killzoneLabel: String = when {
            mins in (2 * 60) until (5 * 60) -> {
                isKillzoneActive = true
                "London Open Killzone (02:00–05:00 NY | $timeStr)"
            }
            mins in (7 * 60) until (11 * 60) -> {
                isKillzoneActive = true
                "New York AM Killzone (07:00–11:00 NY | $timeStr)"
            }
            isNyLunch -> {
                isKillzoneActive = false
                "NY Lunch Dead Zone (12:00–13:30 NY — Hạn chế mở lệnh mới | $timeStr)"
            }
            mins in (13 * 60 + 30) until (16 * 60) -> {
                isKillzoneActive = true
                "New York PM Session (13:30–16:00 NY | $timeStr)"
            }
            mins >= (20 * 60) -> {
                isKillzoneActive = true
                "Asia Range Session (20:00–00:00 NY | $timeStr)"
            }
            else -> {
                isKillzoneActive = false
                "Ngoài Giờ Killzone Chính ($timeStr)"
            }
        }

        // 5 official 20-minute ICT Macro Windows (New York local time)
        val macroWindows = listOf(
            Triple(0 * 60 + 50, 1 * 60 + 10, "London Pre-Open Macro (00:50–01:10 NY)"),
            Triple(2 * 60 + 50, 3 * 60 + 10, "London Open Macro (02:50–03:10 NY)"),
            Triple(9 * 60 + 50, 10 * 60 + 10, "NY AM Silver Bullet Macro (09:50–10:10 NY)"),
            Triple(13 * 60 + 50, 14 * 60 + 10, "NY PM Afternoon Macro (13:50–14:10 NY)"),
            Triple(14 * 60 + 50, 15 * 60 + 10, "NY PM Closing Macro (14:50–15:10 NY)")
        )

        var isMacroWindow = false
        var macroLabel = ""
        for ((startM, endM, label) in macroWindows) {
            if (mins in startM..endM) {
                isMacroWindow = true
                macroLabel = label
                break
            }
        }
        if (isMacroWindow && macroLabel.isNotEmpty()) {
            killzoneLabel = "$killzoneLabel • [MACRO: $macroLabel]"
        }

        return TimeWindowInfo(
            nyTimeStr = timeStr,
            killzoneLabel = killzoneLabel,
            isKillzoneActive = isKillzoneActive,
            isMacroWindow = isMacroWindow,
            macroWindowLabel = macroLabel,
            isNyLunch = isNyLunch
        )
    }

    fun analyzeTimeWindows(nowEpochMs: Long = System.currentTimeMillis()): Map<String, Any> {
        val info = computeNyTimeWindow(nowEpochMs)
        return linkedMapOf(
            "nyTimeStr" to info.nyTimeStr,
            "killzoneLabel" to info.killzoneLabel,
            "isKillzoneActive" to info.isKillzoneActive,
            "isMacroWindow" to info.isMacroWindow,
            "macroWindowLabel" to info.macroWindowLabel,
            "isNyLunch" to info.isNyLunch,
            // Snake-case aliases for 1-to-1 parity with v3.4 Python dictionary keys
            "ny_time_str" to info.nyTimeStr,
            "killzone_label" to info.killzoneLabel,
            "is_killzone_active" to info.isKillzoneActive,
            "is_macro_window" to info.isMacroWindow,
            "macro_window_label" to info.macroWindowLabel,
            "is_ny_lunch" to info.isNyLunch
        )
    }

    /**
     * Fast, zero-Calendar closed-bar scanner returning all currently unmitigated ICT FVG/OB zones
     * with raw unrounded bounds (preserving exact Bull/Bear symmetry before tick/price rounding).
     * Applies the exact same OHLC cleaning and live-bar extension as [analyze].
     */
    internal fun findUnmitigatedZones(
        candles: List<Candle>,
        livePrice: Double,
        atrVal: Double
    ): UnmitigatedIctZones {
        if (candles.size < 3) return UnmitigatedIctZones(emptyList(), emptyList())
        val n = candles.size
        val rawCloses = DoubleArray(n) { candles[it].close }
        val closes = cleanOhlcSeries(rawCloses, 1.0)
        val opens = DoubleArray(n) { i ->
            val o = candles[i].open
            if (o.isFinite()) o else closes[i]
        }
        val highs = DoubleArray(n) { i ->
            val h = candles[i].high
            val baseH = if (h.isFinite()) h else max(opens[i], closes[i])
            max(baseH, max(opens[i], closes[i]))
        }
        val lows = DoubleArray(n) { i ->
            val l = candles[i].low
            val baseL = if (l.isFinite()) l else min(opens[i], closes[i])
            min(baseL, min(opens[i], closes[i]))
        }

        var p = safeDouble(livePrice, 0.0)
        if (p <= 0.0) p = safeDouble(closes[n - 1], 1.0)
        if (p > 0.0) {
            closes[n - 1] = p
            if (p > highs[n - 1]) highs[n - 1] = p
            if (p < lows[n - 1]) lows[n - 1] = p
        }

        var atr = safeDouble(atrVal, 0.0)
        if (atr <= 0.0) {
            val lastCandleAtr = safeDouble(candles[n - 1].atr, 0.0)
            if (lastCandleAtr > 0.0) {
                atr = lastCandleAtr
            } else {
                val tailCount = min(n, 14)
                var rangeSum = 0.0
                for (i in (n - tailCount) until n) {
                    rangeSum += max(0.0, highs[i] - lows[i])
                }
                val meanR = rangeSum / tailCount
                atr = if (meanR.isFinite() && meanR > 0.0) meanR else max(1e-12, p * 0.012)
            }
        }

        val (bullFvgs, bearFvgs) = scanUnmitigatedFvgs(opens, highs, lows, closes, atr)
        return UnmitigatedIctZones(
            bullZones = bullFvgs.map { f ->
                IctProtectedZone(
                    index = f.index,
                    gapLow = f.gapLow,
                    gapHigh = f.gapHigh,
                    obLow = f.obLow,
                    obHigh = f.obHigh
                )
            },
            bearZones = bearFvgs.map { f ->
                IctProtectedZone(
                    index = f.index,
                    gapLow = f.gapLow,
                    gapHigh = f.gapHigh,
                    obLow = f.obLow,
                    obHigh = f.obHigh
                )
            }
        )
    }

    private fun scanUnmitigatedFvgs(
        opens: DoubleArray,
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        atr: Double
    ): Pair<List<FvgCandidate>, List<FvgCandidate>> {
        val n = closes.size
        val bullFvgs = ArrayList<FvgCandidate>()
        val bearFvgs = ArrayList<FvgCandidate>()

        val startIdx = max(1, n - 35)
        // Strictly i <= n - 3 when n >= 4 so candle i+1 is a confirmed CLOSED bar (never live candle n-1!)
        val fvgEndExclusive = if (n >= 4) n - 2 else n - 1
        for (i in startIdx until fvgEndExclusive) {
            // Bullish FVG (BISI): low[i+1] > high[i-1]
            if (lows[i + 1] > highs[i - 1]) {
                val gapLow = highs[i - 1]
                val gapHigh = lows[i + 1]
                var unfilled = true
                for (k in (i + 2) until n) {
                    if (lows[k] <= gapLow) {
                        unfilled = false
                        break
                    }
                }
                if (unfilled) {
                    val creatingLow = min(lows[i - 1], lows[i])
                    val ob = findBullishOb(opens, highs, lows, closes, i, atr)
                    bullFvgs.add(
                        FvgCandidate(
                            index = i,
                            gapLow = gapLow,
                            gapHigh = gapHigh,
                            creatingExtreme = creatingLow,
                            obLow = ob.obLow,
                            obHigh = ob.obHigh,
                            obMt = ob.obMt,
                            obWick = ob.obWick
                        )
                    )
                }
            }

            // Bearish FVG (SIBI): high[i+1] < low[i-1]
            if (highs[i + 1] < lows[i - 1]) {
                val gapLow = highs[i + 1]
                val gapHigh = lows[i - 1]
                var unfilled = true
                for (k in (i + 2) until n) {
                    if (highs[k] >= gapHigh) {
                        unfilled = false
                        break
                    }
                }
                if (unfilled) {
                    val creatingHigh = max(highs[i - 1], highs[i])
                    val ob = findBearishOb(opens, highs, lows, closes, i, atr)
                    bearFvgs.add(
                        FvgCandidate(
                            index = i,
                            gapLow = gapLow,
                            gapHigh = gapHigh,
                            creatingExtreme = creatingHigh,
                            obLow = ob.obLow,
                            obHigh = ob.obHigh,
                            obMt = ob.obMt,
                            obWick = ob.obWick
                        )
                    )
                }
            }
        }
        return bullFvgs to bearFvgs
    }

    fun analyze(
        candles: List<Candle>,
        currentPrice: Double,
        atrVal: Double,
        rvolVal: Double,
        nowEpochMs: Long = System.currentTimeMillis()
    ): IctAnalysis {
        val timeInfo = computeNyTimeWindow(nowEpochMs)

        if (candles.isEmpty()) {
            val p = safeDouble(currentPrice, 0.0)
            val fallbackAtr = safeDouble(atrVal, 0.0).let { if (it > 0.0) it else max(1e-12, p * 0.012) }
            return emptyAnalysis(p, fallbackAtr, timeInfo)
        }

        val n = candles.size
        val rawCloses = DoubleArray(n) { candles[it].close }
        val closes = cleanOhlcSeries(rawCloses, 1.0)
        val opens = DoubleArray(n) { i ->
            val o = candles[i].open
            if (o.isFinite()) o else closes[i]
        }
        val highs = DoubleArray(n) { i ->
            val h = candles[i].high
            val baseH = if (h.isFinite()) h else max(opens[i], closes[i])
            max(baseH, max(opens[i], closes[i]))
        }
        val lows = DoubleArray(n) { i ->
            val l = candles[i].low
            val baseL = if (l.isFinite()) l else min(opens[i], closes[i])
            min(baseL, min(opens[i], closes[i]))
        }
        val rvols = DoubleArray(n) { i ->
            val rv = candles[i].rvol
            if (rv.isFinite() && rv >= 0.0) rv else safeDouble(rvolVal, 1.0)
        }

        var p = safeDouble(currentPrice, 0.0)
        if (p <= 0.0) p = safeDouble(closes[n - 1], 1.0)
        if (p > 0.0) {
            closes[n - 1] = p
            if (p > highs[n - 1]) highs[n - 1] = p
            if (p < lows[n - 1]) lows[n - 1] = p
        }

        var atr = safeDouble(atrVal, 0.0)
        if (atr <= 0.0) {
            val lastCandleAtr = safeDouble(candles[n - 1].atr, 0.0)
            if (lastCandleAtr > 0.0) {
                atr = lastCandleAtr
            } else {
                val tailCount = min(n, 14)
                var rangeSum = 0.0
                for (i in (n - tailCount) until n) {
                    rangeSum += max(0.0, highs[i] - lows[i])
                }
                val meanR = rangeSum / tailCount
                atr = if (meanR.isFinite() && meanR > 0.0) meanR else max(1e-12, p * 0.012)
            }
        }

        var rvol = safeDouble(rvolVal, 1.0)
        if (rvol == 1.0 && candles[n - 1].rvol.isFinite()) {
            rvol = candles[n - 1].rvol
        }

        // ------------------------------------------------------------------
        // 1. Body-Anchored Dealing Range (last 32 bars), Equilibrium 50% & OTE
        // ------------------------------------------------------------------
        val drLookback = min(n, 32)
        val drStart = n - drLookback
        var swingHigh = Double.NEGATIVE_INFINITY
        var swingLow = Double.POSITIVE_INFINITY
        var dealingHighBody = Double.NEGATIVE_INFINITY
        var dealingLowBody = Double.POSITIVE_INFINITY

        for (i in drStart until n) {
            if (highs[i] > swingHigh) swingHigh = highs[i]
            if (lows[i] < swingLow) swingLow = lows[i]
            val bh = max(opens[i], closes[i])
            val bl = min(opens[i], closes[i])
            if (bh > dealingHighBody) dealingHighBody = bh
            if (bl < dealingLowBody) dealingLowBody = bl
        }

        if ((dealingHighBody - dealingLowBody) <= 1e-12) {
            dealingHighBody = swingHigh
            dealingLowBody = swingLow
        }
        if ((dealingHighBody - dealingLowBody) <= 1e-12) {
            dealingHighBody = p + atr
            dealingLowBody = max(1e-12, p - atr)
        }

        val legSpan = max(1e-12, dealingHighBody - dealingLowBody)
        val equilibrium50 = (dealingHighBody + dealingLowBody) / 2.0
        val dealingRangePct = round(
            (((p - dealingLowBody) / legSpan) * 100.0).coerceIn(0.0, 100.0) * 10.0
        ) / 10.0

        val priceZone: String
        val priceZoneLabel: String
        when {
            dealingRangePct <= 45.0 -> {
                priceZone = "DISCOUNT"
                priceZoneLabel = "Chiết Khấu (Discount)"
            }
            dealingRangePct >= 55.0 -> {
                priceZone = "PREMIUM"
                priceZoneLabel = "Vùng Đắt (Premium)"
            }
            else -> {
                priceZone = "EQUILIBRIUM"
                priceZoneLabel = "Cân Bằng (EQ 50%)"
            }
        }

        val oteTol = 0.15 * atr
        // Bullish retracement OTE (Discount zone: 0.62 - 0.705 - 0.79 retracement from high to low)
        val bullOte62 = dealingHighBody - 0.62 * legSpan
        val bullOte705 = dealingHighBody - 0.705 * legSpan
        val bullOte79 = dealingHighBody - 0.79 * legSpan
        val inBullOte = p >= (bullOte79 - oteTol) && p <= (bullOte62 + oteTol)

        // Bearish retracement OTE (Premium zone: 0.62 - 0.705 - 0.79 retracement from low to high)
        val bearOte62 = dealingLowBody + 0.62 * legSpan
        val bearOte705 = dealingLowBody + 0.705 * legSpan
        val bearOte79 = dealingLowBody + 0.79 * legSpan
        val inBearOte = p >= (bearOte62 - oteTol) && p <= (bearOte79 + oteTol)

        // Standard Deviation / Symmetrical Projection targets (-0.5 / -1.0)
        val bullSdTarget1 = dealingHighBody + 0.50 * legSpan
        val bullSdTarget2 = dealingHighBody + 1.00 * legSpan
        val bearSdTarget1 = max(p * 0.05, dealingLowBody - 0.50 * legSpan)
        val bearSdTarget2 = max(p * 0.05, dealingLowBody - 1.00 * legSpan)

        // ------------------------------------------------------------------
        // 2 & 3. Confirmed Closed-Bar 3-Candle FVG & Imbalance-Qualified OB
        // ------------------------------------------------------------------
        val (bullFvgs, bearFvgs) = scanUnmitigatedFvgs(opens, highs, lows, closes, atr)

        val activeBullFvg = selectNearestFvg(bullFvgs, p, atr, isBull = true)
        val activeBearFvg = selectNearestFvg(bearFvgs, p, atr, isBull = false)

        val hasBullFvg = activeBullFvg != null
        val bullFvgLow = activeBullFvg?.gapLow ?: 0.0
        val bullFvgHigh = activeBullFvg?.gapHigh ?: 0.0
        val bullFvgCreatingLow = activeBullFvg?.creatingExtreme ?: 0.0
        val hasBullOb = activeBullFvg != null && activeBullFvg.obHigh > 0.0
        val bullObLow = activeBullFvg?.obLow ?: 0.0
        val bullObHigh = activeBullFvg?.obHigh ?: 0.0
        val bullObMt = activeBullFvg?.obMt ?: 0.0
        val bullObWick = activeBullFvg?.obWick ?: 0.0

        val hasBearFvg = activeBearFvg != null
        val bearFvgLow = activeBearFvg?.gapLow ?: 0.0
        val bearFvgHigh = activeBearFvg?.gapHigh ?: 0.0
        val bearFvgCreatingHigh = activeBearFvg?.creatingExtreme ?: 0.0
        val hasBearOb = activeBearFvg != null && activeBearFvg.obHigh > 0.0
        val bearObLow = activeBearFvg?.obLow ?: 0.0
        val bearObHigh = activeBearFvg?.obHigh ?: 0.0
        val bearObMt = activeBearFvg?.obMt ?: 0.0
        val bearObWick = activeBearFvg?.obWick ?: 0.0

        // ------------------------------------------------------------------
        // 4. Liquidity Sweep (SSL / BSL), Displacement Body-Close MSS & DOL
        // ------------------------------------------------------------------
        val sslSweep = detectSslSweep(lows, p)
        val bslSweep = detectBslSweep(highs, p)
        val (mssBullish, mssBearish) = detectMss(opens, highs, lows, closes, atr, rvol, rvols)

        val liquidityEvent: String
        val liquidityEventLabel: String
        val sweepWickPrice: Double
        when {
            sslSweep.detected && !bslSweep.detected -> {
                liquidityEvent = "SSL_SWEEP"
                liquidityEventLabel = "Quét Thanh Khoản Đáy (SSL Sweep / Turtle Soup Long)"
                sweepWickPrice = sslSweep.wickExtreme
            }
            bslSweep.detected && !sslSweep.detected -> {
                liquidityEvent = "BSL_SWEEP"
                liquidityEventLabel = "Quét Thanh Khoản Đỉnh (BSL Sweep / Turtle Soup Short)"
                sweepWickPrice = bslSweep.wickExtreme
            }
            sslSweep.detected && bslSweep.detected -> {
                val pickSsl = when {
                    mssBullish && !mssBearish -> true
                    mssBearish && !mssBullish -> false
                    p < equilibrium50 || (p == equilibrium50 && closes[n - 1] >= opens[n - 1]) -> true
                    else -> false
                }
                if (pickSsl) {
                    liquidityEvent = "SSL_SWEEP"
                    liquidityEventLabel = "Quét Thanh Khoản Đáy (SSL Sweep / Turtle Soup Long)"
                    sweepWickPrice = sslSweep.wickExtreme
                } else {
                    liquidityEvent = "BSL_SWEEP"
                    liquidityEventLabel = "Quét Thanh Khoản Đỉnh (BSL Sweep / Turtle Soup Short)"
                    sweepWickPrice = bslSweep.wickExtreme
                }
            }
            else -> {
                liquidityEvent = "NONE"
                liquidityEventLabel = "Chưa Quét Thanh Khoản Biên (No Sweep)"
                sweepWickPrice = 0.0
            }
        }

        val mssStatus = when {
            liquidityEvent == "SSL_SWEEP" && mssBullish -> "MSS_BULLISH"
            liquidityEvent == "BSL_SWEEP" && mssBearish -> "MSS_BEARISH"
            mssBullish && !mssBearish -> "MSS_BULLISH"
            mssBearish && !mssBullish -> "MSS_BEARISH"
            mssBullish && mssBearish -> if (closes[n - 1] >= opens[n - 1]) "MSS_BULLISH" else "MSS_BEARISH"
            else -> "NONE"
        }

        val mssLabel = when (mssStatus) {
            "MSS_BULLISH" -> "MSS Tăng (Phá Cấu Trúc Tăng + Displacement)"
            "MSS_BEARISH" -> "MSS Giảm (Phá Cấu Trúc Giảm + Displacement)"
            else -> "Chưa có MSS mới"
        }

        val bull2022Setup = liquidityEvent == "SSL_SWEEP" && (mssBullish || hasBullFvg)
        val bear2022Setup = liquidityEvent == "BSL_SWEEP" && (mssBearish || hasBearFvg)
        val ict2022Setup = bull2022Setup || bear2022Setup

        // Equal Highs (EQH) / Equal Lows (EQL) within 0.35 * ATR
        val eqTol = 0.35 * atr
        val nonFlatRange = (swingHigh - swingLow) > 1e-12
        val hasEqualHighs = if (nonFlatRange) {
            hasClusteredExtrema(highs, drStart, n, swingHigh, eqTol, isHigh = true)
        } else {
            false
        }
        val hasEqualLows = if (nonFlatRange) {
            hasClusteredExtrema(lows, drStart, n, swingLow, eqTol, isHigh = false)
        } else {
            false
        }

        val equalHighsPool = if (swingHigh > p + 0.05 * atr) swingHigh else max(swingHigh, bullSdTarget1)
        var equalLowsPool = if (swingLow > 0.0 && swingLow < p - 0.05 * atr) swingLow else min(swingLow, bearSdTarget1)
        if (equalLowsPool <= 0.0) equalLowsPool = bearSdTarget1

        val preferBull = bull2022Setup ||
            (!bear2022Setup && (priceZone == "DISCOUNT" || (p <= equilibrium50 && hasBullFvg)))

        val dolTarget: Double
        val dolSide: String
        val dolLabel: String
        if (preferBull) {
            dolTarget = equalHighsPool
            dolSide = "BSL"
            dolLabel = if (hasEqualHighs) "BSL (Equal Highs Pool)" else "BSL (Đỉnh Thanh Khoản)"
        } else {
            dolTarget = equalLowsPool
            dolSide = "SSL"
            dolLabel = if (hasEqualLows) "SSL (Equal Lows Pool)" else "SSL (Đáy Thanh Khoản)"
        }

        val fvgBullZone = if (hasBullFvg) "${formatSummaryLevel(bullFvgLow)} ~ ${formatSummaryLevel(bullFvgHigh)}" else ""
        val fvgBearZone = if (hasBearFvg) "${formatSummaryLevel(bearFvgLow)} ~ ${formatSummaryLevel(bearFvgHigh)}" else ""
        val obBullZone = if (hasBullOb) "${formatSummaryLevel(bullObLow)} ~ ${formatSummaryLevel(bullObHigh)}" else ""
        val obBearZone = if (hasBearOb) "${formatSummaryLevel(bearObLow)} ~ ${formatSummaryLevel(bearObHigh)}" else ""

        val summaryVi = buildSummaryVi(
            priceZoneLabel = priceZoneLabel,
            dealingRangePct = dealingRangePct,
            eqStr = formatSummaryLevel(equilibrium50),
            fvgBullZone = fvgBullZone,
            fvgBearZone = fvgBearZone,
            obBullZone = obBullZone,
            obBearZone = obBearZone,
            liquidityEvent = liquidityEvent,
            liquidityEventLabel = liquidityEventLabel,
            mssStatus = mssStatus,
            ict2022Setup = ict2022Setup,
            dolLabel = dolLabel,
            dolStr = formatSummaryLevel(dolTarget),
            killzoneLabel = timeInfo.killzoneLabel
        )

        return IctAnalysis(
            dealingHigh = roundLevel(dealingHighBody),
            dealingLow = roundLevel(dealingLowBody),
            equilibrium50 = roundLevel(equilibrium50),
            dealingRangePct = dealingRangePct,
            priceZone = priceZone,
            priceZoneLabel = priceZoneLabel,
            bullOte62 = roundLevel(bullOte62),
            bullOte705 = roundLevel(bullOte705),
            bullOte79 = roundLevel(bullOte79),
            inBullOte = inBullOte,
            bearOte62 = roundLevel(bearOte62),
            bearOte705 = roundLevel(bearOte705),
            bearOte79 = roundLevel(bearOte79),
            inBearOte = inBearOte,
            bullSdTarget1 = roundLevel(bullSdTarget1),
            bullSdTarget2 = roundLevel(bullSdTarget2),
            bearSdTarget1 = roundLevel(bearSdTarget1),
            bearSdTarget2 = roundLevel(bearSdTarget2),
            hasBullFvg = hasBullFvg,
            bullFvgLow = roundLevel(bullFvgLow),
            bullFvgHigh = roundLevel(bullFvgHigh),
            bullFvgCreatingLow = roundLevel(bullFvgCreatingLow),
            hasBullOb = hasBullOb,
            bullObLow = roundLevel(bullObLow),
            bullObHigh = roundLevel(bullObHigh),
            bullObMt = roundLevel(bullObMt),
            bullObWick = roundLevel(bullObWick),
            hasBearFvg = hasBearFvg,
            bearFvgLow = roundLevel(bearFvgLow),
            bearFvgHigh = roundLevel(bearFvgHigh),
            bearFvgCreatingHigh = roundLevel(bearFvgCreatingHigh),
            hasBearOb = hasBearOb,
            bearObLow = roundLevel(bearObLow),
            bearObHigh = roundLevel(bearObHigh),
            bearObMt = roundLevel(bearObMt),
            bearObWick = roundLevel(bearObWick),
            liquidityEvent = liquidityEvent,
            liquidityEventLabel = liquidityEventLabel,
            sweepWickPrice = roundLevel(sweepWickPrice),
            mssBullish = mssBullish,
            mssBearish = mssBearish,
            mssLabel = mssLabel,
            eqhPrice = roundLevel(equalHighsPool),
            eqlPrice = roundLevel(equalLowsPool),
            dolPrice = roundLevel(dolTarget),
            dolSide = dolSide,
            dolLabel = dolLabel,
            nyTimeStr = timeInfo.nyTimeStr,
            killzoneLabel = timeInfo.killzoneLabel,
            isKillzoneActive = timeInfo.isKillzoneActive,
            isMacroWindow = timeInfo.isMacroWindow,
            macroWindowLabel = timeInfo.macroWindowLabel,
            isNyLunch = timeInfo.isNyLunch,
            summaryVi = summaryVi
        )
    }

    private fun cleanOhlcSeries(values: DoubleArray, defaultVal: Double): DoubleArray {
        val n = values.size
        val out = DoubleArray(n)
        var lastValid = Double.NaN
        for (i in 0 until n) {
            val v = values[i]
            if (v.isFinite()) {
                lastValid = v
                out[i] = v
            } else {
                out[i] = lastValid
            }
        }
        var nextValid = Double.NaN
        for (i in n - 1 downTo 0) {
            if (out[i].isFinite()) {
                nextValid = out[i]
            } else if (nextValid.isFinite()) {
                out[i] = nextValid
            } else {
                out[i] = defaultVal
            }
        }
        return out
    }

    private fun findBullishOb(
        opens: DoubleArray,
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        fvgMidIdx: Int,
        atr: Double
    ): ObInfo {
        var bestK = -1
        var bestLow = Double.POSITIVE_INFINITY
        for (offset in 0..3) {
            val k = fvgMidIdx - offset
            if (k in closes.indices && closes[k] < opens[k]) {
                if (lows[k] < bestLow) {
                    bestLow = lows[k]
                    bestK = k
                }
            }
        }
        return if (bestK >= 0) {
            val obLow = closes[bestK]
            val obHigh = opens[bestK]
            ObInfo(
                obLow = obLow,
                obHigh = obHigh,
                obMt = (obLow + obHigh) / 2.0,
                obWick = lows[bestK]
            )
        } else {
            val fk = max(0, fvgMidIdx - 1)
            var obLow = min(opens[fk], closes[fk])
            var obHigh = max(opens[fk], closes[fk])
            if ((obHigh - obLow) <= 1e-12) {
                obLow = lows[fk]
                obHigh = (lows[fk] + highs[fk]) / 2.0
                if ((obHigh - obLow) <= 1e-12 && atr > 0.0) {
                    obLow = max(1e-12, obHigh - 0.15 * atr)
                }
            }
            ObInfo(
                obLow = obLow,
                obHigh = obHigh,
                obMt = (obLow + obHigh) / 2.0,
                obWick = lows[fk]
            )
        }
    }

    private fun findBearishOb(
        opens: DoubleArray,
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        fvgMidIdx: Int,
        atr: Double
    ): ObInfo {
        var bestK = -1
        var bestHigh = Double.NEGATIVE_INFINITY
        for (offset in 0..3) {
            val k = fvgMidIdx - offset
            if (k in closes.indices && closes[k] > opens[k]) {
                if (highs[k] > bestHigh) {
                    bestHigh = highs[k]
                    bestK = k
                }
            }
        }
        return if (bestK >= 0) {
            val obLow = opens[bestK]
            val obHigh = closes[bestK]
            ObInfo(
                obLow = obLow,
                obHigh = obHigh,
                obMt = (obLow + obHigh) / 2.0,
                obWick = highs[bestK]
            )
        } else {
            val fk = max(0, fvgMidIdx - 1)
            var obLow = min(opens[fk], closes[fk])
            var obHigh = max(opens[fk], closes[fk])
            if ((obHigh - obLow) <= 1e-12) {
                obHigh = highs[fk]
                obLow = (lows[fk] + highs[fk]) / 2.0
                if ((obHigh - obLow) <= 1e-12 && atr > 0.0) {
                    obHigh = obLow + 0.15 * atr
                }
            }
            ObInfo(
                obLow = obLow,
                obHigh = obHigh,
                obMt = (obLow + obHigh) / 2.0,
                obWick = highs[fk]
            )
        }
    }

    private fun selectNearestFvg(
        fvgs: List<FvgCandidate>,
        currentPrice: Double,
        atr: Double,
        isBull: Boolean
    ): FvgCandidate? {
        if (fvgs.isEmpty()) return null
        val tol = if (atr > 0.0) 0.35 * atr else currentPrice * 0.01
        val pool = if (isBull) {
            val aligned = fvgs.filter { it.gapLow <= currentPrice + tol }
            aligned.ifEmpty { fvgs }
        } else {
            val aligned = fvgs.filter { it.gapHigh >= currentPrice - tol }
            aligned.ifEmpty { fvgs }
        }
        return pool.minWithOrNull(
            compareBy<FvgCandidate> {
                if (isBull) abs(currentPrice - it.gapHigh) else abs(it.gapLow - currentPrice)
            }.thenByDescending { it.index }
        )
    }

    private fun detectSslSweep(lows: DoubleArray, currentPrice: Double): SweepInfo {
        val n = lows.size
        if (n < 4) return SweepInfo(false, 0.0, 0.0)
        val scanStart = max(2, n - 8)
        for (j in (n - 1) downTo scanStart) {
            val priorStart = max(0, j - 15)
            if (priorStart >= j) continue
            var priorLow = Double.POSITIVE_INFINITY
            for (k in priorStart until j) {
                if (lows[k].isFinite() && lows[k] < priorLow) priorLow = lows[k]
            }
            if (priorLow.isFinite() && lows[j] < priorLow && currentPrice > priorLow) {
                return SweepInfo(true, priorLow, lows[j])
            }
        }
        return SweepInfo(false, 0.0, 0.0)
    }

    private fun detectBslSweep(highs: DoubleArray, currentPrice: Double): SweepInfo {
        val n = highs.size
        if (n < 4) return SweepInfo(false, 0.0, 0.0)
        val scanStart = max(2, n - 8)
        for (j in (n - 1) downTo scanStart) {
            val priorStart = max(0, j - 15)
            if (priorStart >= j) continue
            var priorHigh = Double.NEGATIVE_INFINITY
            for (k in priorStart until j) {
                if (highs[k].isFinite() && highs[k] > priorHigh) priorHigh = highs[k]
            }
            if (priorHigh.isFinite() && highs[j] > priorHigh && currentPrice < priorHigh) {
                return SweepInfo(true, priorHigh, highs[j])
            }
        }
        return SweepInfo(false, 0.0, 0.0)
    }

    private fun detectMss(
        opens: DoubleArray,
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        atr: Double,
        defaultRvol: Double,
        rvols: DoubleArray
    ): Pair<Boolean, Boolean> {
        val n = closes.size
        if (n < 4 || atr <= 0.0) return false to false
        var lastBullIdx = -1
        var lastBearIdx = -1
        val scanStart = max(2, n - 8)

        for (j in scanStart until n) {
            val body = abs(closes[j] - opens[j])
            val barRvol = safeDouble(rvols[j], defaultRvol)
            val energetic = (body >= 0.65 * atr) || (barRvol >= 1.15 && body >= 0.35 * atr)
            if (!energetic) continue

            val pStart = max(0, j - 5)
            if (pStart >= j) continue
            var refHigh = Double.NEGATIVE_INFINITY
            var refLow = Double.POSITIVE_INFINITY
            for (k in pStart until j) {
                if (highs[k] > refHigh) refHigh = highs[k]
                if (lows[k] < refLow) refLow = lows[k]
            }
            if (closes[j] > opens[j] && closes[j] > refHigh) lastBullIdx = j
            if (closes[j] < opens[j] && closes[j] < refLow) lastBearIdx = j
        }

        if (lastBullIdx >= 0 && lastBearIdx >= 0) {
            if (lastBullIdx > lastBearIdx) return true to false
            if (lastBearIdx > lastBullIdx) return false to true
        }
        return (lastBullIdx >= 0) to (lastBearIdx >= 0)
    }

    private fun hasClusteredExtrema(
        arr: DoubleArray,
        fromIdx: Int,
        toExclusive: Int,
        targetLevel: Double,
        tol: Double,
        isHigh: Boolean
    ): Boolean {
        val len = toExclusive - fromIdx
        if (len < 3 || tol <= 0.0 || !targetLevel.isFinite()) return false
        var firstHit = -1
        var lastHit = -1
        var hitCount = 0
        for (i in fromIdx until toExclusive) {
            val v = arr[i]
            if (v.isFinite() && abs(v - targetLevel) <= tol) {
                if (firstHit < 0) firstHit = i
                lastHit = i
                hitCount += 1
            }
        }
        if (hitCount < 2 || (lastHit - firstHit) < 2) return false
        return if (isHigh) {
            var minBetween = Double.POSITIVE_INFINITY
            for (i in firstHit..lastHit) {
                if (arr[i] < minBetween) minBetween = arr[i]
            }
            minBetween < targetLevel - 0.20 * tol
        } else {
            var maxBetween = Double.NEGATIVE_INFINITY
            for (i in firstHit..lastHit) {
                if (arr[i] > maxBetween) maxBetween = arr[i]
            }
            maxBetween > targetLevel + 0.20 * tol
        }
    }

    private fun buildSummaryVi(
        priceZoneLabel: String,
        dealingRangePct: Double,
        eqStr: String,
        fvgBullZone: String,
        fvgBearZone: String,
        obBullZone: String,
        obBearZone: String,
        liquidityEvent: String,
        liquidityEventLabel: String,
        mssStatus: String,
        ict2022Setup: Boolean,
        dolLabel: String,
        dolStr: String,
        killzoneLabel: String
    ): String {
        val parts = ArrayList<String>()
        val pctStr = String.format(Locale.US, "%.0f", dealingRangePct)
        parts.add("Giá đang ở vùng $priceZoneLabel ($pctStr% Dealing Range, EQ 50%: $eqStr).")

        val pdNotes = ArrayList<String>()
        if (ict2022Setup) {
            pdNotes.add("Kích hoạt mô hình ICT 2022 ($liquidityEventLabel + $mssStatus)")
        } else if (liquidityEvent != "NONE") {
            pdNotes.add("Phát hiện $liquidityEventLabel")
        }
        if (fvgBullZone.isNotEmpty()) {
            val obTxt = if (obBullZone.isNotEmpty()) " & Bullish OB [$obBullZone]" else ""
            pdNotes.add("Bullish FVG [$fvgBullZone]$obTxt")
        }
        if (fvgBearZone.isNotEmpty()) {
            val obTxt = if (obBearZone.isNotEmpty()) " & Bearish OB [$obBearZone]" else ""
            pdNotes.add("Bearish FVG [$fvgBearZone]$obTxt")
        }
        if (pdNotes.isNotEmpty()) {
            parts.add(pdNotes.joinToString(" | ") + ".")
        }
        parts.add("Mục tiêu hút thanh khoản (DOL): $dolLabel @ $dolStr ($killzoneLabel).")
        return parts.joinToString(" ")
    }

    private fun emptyAnalysis(
        currentPrice: Double,
        atrVal: Double,
        timeInfo: TimeWindowInfo
    ): IctAnalysis {
        val lowB = max(1e-12, currentPrice - atrVal)
        val highB = currentPrice + atrVal
        val eq50 = (highB + lowB) / 2.0
        val span = max(1e-12, highB - lowB)
        return IctAnalysis(
            dealingHigh = roundLevel(highB),
            dealingLow = roundLevel(lowB),
            equilibrium50 = roundLevel(eq50),
            dealingRangePct = 50.0,
            priceZone = "EQUILIBRIUM",
            priceZoneLabel = "Cân Bằng (EQ 50%)",
            bullOte62 = roundLevel(highB - 0.62 * span),
            bullOte705 = roundLevel(highB - 0.705 * span),
            bullOte79 = roundLevel(highB - 0.79 * span),
            inBullOte = false,
            bearOte62 = roundLevel(lowB + 0.62 * span),
            bearOte705 = roundLevel(lowB + 0.705 * span),
            bearOte79 = roundLevel(lowB + 0.79 * span),
            inBearOte = false,
            bullSdTarget1 = roundLevel(highB + 0.50 * span),
            bullSdTarget2 = roundLevel(highB + 1.00 * span),
            bearSdTarget1 = roundLevel(max(currentPrice * 0.05, lowB - 0.50 * span)),
            bearSdTarget2 = roundLevel(max(currentPrice * 0.05, lowB - 1.00 * span)),
            eqhPrice = roundLevel(highB),
            eqlPrice = roundLevel(lowB),
            dolPrice = roundLevel(highB),
            dolSide = "BSL",
            dolLabel = "BSL (Đỉnh Thanh Khoản)",
            nyTimeStr = timeInfo.nyTimeStr,
            killzoneLabel = timeInfo.killzoneLabel,
            isKillzoneActive = timeInfo.isKillzoneActive,
            isMacroWindow = timeInfo.isMacroWindow,
            macroWindowLabel = timeInfo.macroWindowLabel,
            isNyLunch = timeInfo.isNyLunch,
            summaryVi = "Chưa đủ dữ liệu nến để phân tích cấu trúc ICT."
        )
    }
}
