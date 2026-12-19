package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.contracts.Candle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Institutional-grade pure-Kotlin Technical Indicator Calculator with 100% mathematical parity
 * to the audited v3.4 Python Quant Engine:
 * - Trend: EMA(21, 50, 200), Supertrend(10, 3.0) with symmetric bar-0 tie-breaking
 * - Strength: Wilder ADX(14), +DI, -DI with 1e-20 micro-cap ATR guard
 * - Momentum: Symmetric Wilder RSI(14), StochRSI(14, 3, 3), MACD(12, 26, 9)
 * - Volatility & Flow: Wilder ATR(14), Bollinger Bands(20, 2.0) with flat-bar guard,
 *   Rolling VWAP(24) (zero-ULP drift formulation), RVOL(20)
 *
 * Strictly NaN/Infinity-free on zero-volume, flat-price, micro-cap, or 2-candle inputs.
 */
object IndicatorCalculator {

    private fun cleanSeries(input: DoubleArray, defaultVal: Double = 0.0): DoubleArray {
        val n = input.size
        val out = DoubleArray(n)
        var lastValid = Double.NaN
        for (i in 0 until n) {
            val v = input[i]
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

    private fun bfillAndFill(input: DoubleArray, fallback: DoubleArray? = null, defaultVal: Double = 0.0): DoubleArray {
        val n = input.size
        val out = DoubleArray(n)
        var nextValid = Double.NaN
        for (i in n - 1 downTo 0) {
            val v = input[i]
            if (v.isFinite()) {
                nextValid = v
                out[i] = v
            } else if (nextValid.isFinite()) {
                out[i] = nextValid
            } else {
                val fb = fallback?.get(i)
                out[i] = if (fb != null && fb.isFinite()) fb else defaultVal
            }
        }
        return out
    }

    private fun ewmAlpha(values: DoubleArray, alpha: Double, minPeriods: Int): DoubleArray {
        val n = values.size
        val out = DoubleArray(n) { Double.NaN }
        var nobs = 0
        var ewm = Double.NaN
        val oneMinusAlpha = 1.0 - alpha
        for (i in 0 until n) {
            val v = values[i]
            if (v.isFinite()) {
                nobs += 1
                ewm = if (nobs == 1) v else (alpha * v + oneMinusAlpha * ewm)
            }
            if (nobs >= minPeriods) {
                out[i] = ewm
            }
        }
        return out
    }

    fun ema(values: DoubleArray, length: Int): DoubleArray {
        val n = values.size
        if (n == 0) return DoubleArray(0)
        val clean = cleanSeries(values, 0.0)
        val span = max(1, length)
        val alpha = 2.0 / (span + 1.0)
        val oneMinusAlpha = 1.0 - alpha
        val out = DoubleArray(n)
        out[0] = clean[0]
        for (i in 1 until n) {
            out[i] = alpha * clean[i] + oneMinusAlpha * out[i - 1]
        }
        return out
    }

    fun rsi(values: DoubleArray, length: Int = 14): DoubleArray {
        val n = values.size
        if (n == 0) return DoubleArray(0)
        val clean = cleanSeries(values, 0.0)
        val period = max(1, length)
        val gain = DoubleArray(n) { Double.NaN }
        val loss = DoubleArray(n) { Double.NaN }
        for (i in 1 until n) {
            val delta = clean[i] - clean[i - 1]
            gain[i] = if (delta > 0.0) delta else 0.0
            loss[i] = if (delta < 0.0) -delta else 0.0
        }
        val avgGain = ewmAlpha(gain, 1.0 / period, period)
        val avgLoss = ewmAlpha(loss, 1.0 / period, period)
        val out = DoubleArray(n)
        for (i in 0 until n) {
            val g = avgGain[i]
            val l = avgLoss[i]
            val denom = g + l
            out[i] = if (!g.isFinite() || !l.isFinite() || !denom.isFinite() || denom <= 1e-24) {
                50.0
            } else {
                (100.0 * (g / denom)).coerceIn(0.0, 100.0)
            }
        }
        return out
    }

    private fun rollingMean(values: DoubleArray, window: Int, minPeriods: Int = 1): DoubleArray {
        val n = values.size
        val out = DoubleArray(n) { Double.NaN }
        val w = max(1, window)
        for (i in 0 until n) {
            val start = max(0, i - w + 1)
            var sum = 0.0
            var count = 0
            for (j in start..i) {
                val v = values[j]
                if (v.isFinite()) {
                    sum += v
                    count += 1
                }
            }
            if (count >= minPeriods) {
                out[i] = sum / count
            }
        }
        return out
    }

    private fun rollingStdDdof0(values: DoubleArray, window: Int, minPeriods: Int = 1): DoubleArray {
        val n = values.size
        val out = DoubleArray(n) { Double.NaN }
        val w = max(1, window)
        for (i in 0 until n) {
            val start = max(0, i - w + 1)
            var sum = 0.0
            var count = 0
            for (j in start..i) {
                val v = values[j]
                if (v.isFinite()) {
                    sum += v
                    count += 1
                }
            }
            if (count >= minPeriods) {
                val mean = sum / count
                var sqSum = 0.0
                for (j in start..i) {
                    val v = values[j]
                    if (v.isFinite()) {
                        val diff = v - mean
                        sqSum += diff * diff
                    }
                }
                out[i] = sqrt(max(0.0, sqSum / count))
            }
        }
        return out
    }

    private fun expandingMean(values: DoubleArray): DoubleArray {
        val n = values.size
        val out = DoubleArray(n)
        var sum = 0.0
        var count = 0
        for (i in 0 until n) {
            val v = values[i]
            if (v.isFinite()) {
                sum += v
                count += 1
            }
            out[i] = if (count > 0) sum / count else 0.0
        }
        return out
    }

    private fun expandingStdDdof0(values: DoubleArray): DoubleArray {
        val n = values.size
        val out = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            var count = 0
            for (j in 0..i) {
                if (values[j].isFinite()) {
                    sum += values[j]
                    count += 1
                }
            }
            if (count == 0) {
                out[i] = 0.0
            } else {
                val mean = sum / count
                var sqSum = 0.0
                for (j in 0..i) {
                    if (values[j].isFinite()) {
                        val d = values[j] - mean
                        sqSum += d * d
                    }
                }
                out[i] = sqrt(max(0.0, sqSum / count))
            }
        }
        return out
    }

    private fun stochRsi(
        rsiVal: DoubleArray,
        length: Int = 14,
        smoothK: Int = 3,
        smoothD: Int = 3
    ): Pair<DoubleArray, DoubleArray> {
        val n = rsiVal.size
        val rawK = DoubleArray(n)
        val w = max(1, length)
        for (i in 0 until n) {
            val start = max(0, i - w + 1)
            var minR = Double.POSITIVE_INFINITY
            var maxR = Double.NEGATIVE_INFINITY
            for (j in start..i) {
                val v = rsiVal[j]
                if (v < minR) minR = v
                if (v > maxR) maxR = v
            }
            val span = maxR - minR
            rawK[i] = if (!span.isFinite() || span <= 1e-12) {
                50.0
            } else {
                (((rsiVal[i] - minR) / span) * 100.0).coerceIn(0.0, 100.0)
            }
        }
        val k = rollingMean(rawK, smoothK, 1).map { if (it.isFinite()) it else 50.0 }.toDoubleArray()
        val d = rollingMean(k, smoothD, 1).map { if (it.isFinite()) it else 50.0 }.toDoubleArray()
        return k to d
    }

    private data class MacdResult(
        val line: DoubleArray,
        val signal: DoubleArray,
        val hist: DoubleArray
    )

    private fun macd(closes: DoubleArray, fast: Int = 12, slow: Int = 26, signal: Int = 9): MacdResult {
        val emaFast = ema(closes, fast)
        val emaSlow = ema(closes, slow)
        val n = closes.size
        val macdLine = DoubleArray(n) { i -> emaFast[i] - emaSlow[i] }
        val signalLine = ema(macdLine, signal)
        val hist = DoubleArray(n) { i -> macdLine[i] - signalLine[i] }
        return MacdResult(macdLine, signalLine, hist)
    }

    fun atr(highs: DoubleArray, lows: DoubleArray, closes: DoubleArray, length: Int = 14): DoubleArray {
        val n = closes.size
        if (n == 0) return DoubleArray(0)
        val h = cleanSeries(highs, 0.0)
        val l = cleanSeries(lows, 0.0)
        val c = cleanSeries(closes, 0.0)
        val period = max(1, length)
        val trueRange = DoubleArray(n)
        trueRange[0] = abs(h[0] - l[0])
        for (i in 1 until n) {
            val tr1 = abs(h[i] - l[i])
            val tr2 = abs(h[i] - c[i - 1])
            val tr3 = abs(l[i] - c[i - 1])
            trueRange[i] = max(tr1, max(tr2, tr3))
        }
        val atrEwm = ewmAlpha(trueRange, 1.0 / period, period)
        val fallback = expandingMean(trueRange)
        return bfillAndFill(atrEwm, fallback, 0.0)
    }

    private data class BollingerResult(
        val upper: DoubleArray,
        val mid: DoubleArray,
        val lower: DoubleArray,
        val width: DoubleArray,
        val pctB: DoubleArray
    )

    private fun bollingerBands(closes: DoubleArray, length: Int = 20, stdDev: Double = 2.0): BollingerResult {
        val n = closes.size
        val clean = cleanSeries(closes, 0.0)
        val midRaw = rollingMean(clean, length, 5)
        val stdRaw = rollingStdDdof0(clean, length, 5)
        val expMean = expandingMean(clean)
        val expStd = expandingStdDdof0(clean)

        val mid = bfillAndFill(midRaw, expMean, 0.0)
        val std = bfillAndFill(stdRaw, expStd, 0.0)
        val upper = DoubleArray(n)
        val lower = DoubleArray(n)
        val width = DoubleArray(n)
        val pctB = DoubleArray(n)

        for (i in 0 until n) {
            val m = if (mid[i].isFinite()) mid[i] else clean[i]
            val s = if (std[i].isFinite()) std[i] else 0.0
            val u = m + stdDev * s
            val lo = m - stdDev * s
            val bandSpan = u - lo
            val flatEps = max(1e-18, abs(m) * 1e-10)

            upper[i] = u
            lower[i] = lo
            width[i] = if (abs(m) <= 1e-18 || bandSpan <= flatEps) {
                0.0
            } else {
                val w = (bandSpan / m) * 100.0
                if (w.isFinite()) w else 0.0
            }
            pctB[i] = if (bandSpan <= flatEps) {
                0.5
            } else {
                val pb = (clean[i] - lo) / bandSpan
                if (pb.isFinite()) pb else 0.5
            }
        }
        return BollingerResult(upper, mid, lower, width, pctB)
    }

    private data class AdxResult(
        val adx: DoubleArray,
        val plusDi: DoubleArray,
        val minusDi: DoubleArray
    )

    private fun adx(highs: DoubleArray, lows: DoubleArray, closes: DoubleArray, length: Int = 14): AdxResult {
        val n = closes.size
        val h = cleanSeries(highs, 0.0)
        val l = cleanSeries(lows, 0.0)
        val period = max(1, length)
        val plusDm = DoubleArray(n)
        val minusDm = DoubleArray(n)
        for (i in 1 until n) {
            val upMove = h[i] - h[i - 1]
            val downMove = -(l[i] - l[i - 1])
            plusDm[i] = if (upMove > downMove && upMove > 0.0) upMove else 0.0
            minusDm[i] = if (downMove > upMove && downMove > 0.0) downMove else 0.0
        }

        val effMin = if (n >= period) period else max(1, n)
        val atrRaw = atr(h, l, closes, period)
        val plusDmEwm = ewmAlpha(plusDm, 1.0 / period, effMin)
        val minusDmEwm = ewmAlpha(minusDm, 1.0 / period, effMin)

        val plusDiRaw = DoubleArray(n) { Double.NaN }
        val minusDiRaw = DoubleArray(n) { Double.NaN }
        val dx = DoubleArray(n) { Double.NaN }

        for (i in 0 until n) {
            if (plusDmEwm[i].isFinite()) {
                plusDiRaw[i] = if (atrRaw[i] <= 1e-20) 0.0 else 100.0 * (plusDmEwm[i] / atrRaw[i])
            }
            if (minusDmEwm[i].isFinite()) {
                minusDiRaw[i] = if (atrRaw[i] <= 1e-20) 0.0 else 100.0 * (minusDmEwm[i] / atrRaw[i])
            }
            val pDi = plusDiRaw[i]
            val mDi = minusDiRaw[i]
            if (pDi.isFinite() && mDi.isFinite()) {
                val diSum = pDi + mDi
                dx[i] = if (diSum <= 1e-12) 0.0 else 100.0 * (abs(pDi - mDi) / diSum)
            }
        }

        val adxRaw = ewmAlpha(dx, 1.0 / period, effMin)
        return AdxResult(
            adx = bfillAndFill(adxRaw, defaultVal = 0.0),
            plusDi = bfillAndFill(plusDiRaw, defaultVal = 0.0),
            minusDi = bfillAndFill(minusDiRaw, defaultVal = 0.0)
        )
    }

    private fun supertrend(
        opens: DoubleArray,
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        period: Int = 10,
        multiplier: Double = 3.0
    ): Pair<DoubleArray, IntArray> {
        val n = closes.size
        val o = cleanSeries(opens, 0.0)
        val h = cleanSeries(highs, 0.0)
        val l = cleanSeries(lows, 0.0)
        val c = cleanSeries(closes, 0.0)
        val atrVal = atr(h, l, c, period)

        val basicUpper = DoubleArray(n) { i -> ((h[i] + l[i]) / 2.0) + multiplier * atrVal[i] }
        val basicLower = DoubleArray(n) { i -> ((h[i] + l[i]) / 2.0) - multiplier * atrVal[i] }

        val finalUpper = DoubleArray(n)
        val finalLower = DoubleArray(n)
        val stLine = DoubleArray(n)
        val stDir = IntArray(n) { 1 }

        if (n > 0) {
            finalUpper[0] = basicUpper[0]
            finalLower[0] = basicLower[0]
            stDir[0] = when {
                c[0] > o[0] -> 1
                c[0] < o[0] -> -1
                else -> {
                    var initDir = 1
                    for (k in 1 until n) {
                        if (c[k] != c[0]) {
                            initDir = if (c[k] > c[0]) 1 else -1
                            break
                        }
                    }
                    initDir
                }
            }
            stLine[0] = if (stDir[0] == 1) finalLower[0] else finalUpper[0]
        }

        for (i in 1 until n) {
            finalUpper[i] = if (basicUpper[i] < finalUpper[i - 1] || c[i - 1] > finalUpper[i - 1]) {
                basicUpper[i]
            } else {
                finalUpper[i - 1]
            }

            finalLower[i] = if (basicLower[i] > finalLower[i - 1] || c[i - 1] < finalLower[i - 1]) {
                basicLower[i]
            } else {
                finalLower[i - 1]
            }

            if (stDir[i - 1] == 1) {
                if (c[i] < finalLower[i]) {
                    stDir[i] = -1
                    stLine[i] = finalUpper[i]
                } else {
                    stDir[i] = 1
                    stLine[i] = finalLower[i]
                }
            } else {
                if (c[i] > finalUpper[i]) {
                    stDir[i] = 1
                    stLine[i] = finalLower[i]
                } else {
                    stDir[i] = -1
                    stLine[i] = finalUpper[i]
                }
            }
        }
        return stLine to stDir
    }

    private fun vwapAndRvol(
        highs: DoubleArray,
        lows: DoubleArray,
        closes: DoubleArray,
        volumes: DoubleArray,
        vwapWindow: Int = 24,
        volWindow: Int = 20
    ): Pair<DoubleArray, DoubleArray> {
        val n = closes.size
        val h = cleanSeries(highs, 0.0)
        val l = cleanSeries(lows, 0.0)
        val c = cleanSeries(closes, 0.0)
        val vol = DoubleArray(n) { i ->
            val v = volumes[i]
            if (v.isFinite() && v > 0.0) v else 0.0
        }

        // Zero-ULP drift formulation: close + ((high - close) + (low - close)) / 3.0
        val typicalPrice = DoubleArray(n) { i ->
            c[i] + ((h[i] - c[i]) + (l[i] - c[i])) / 3.0
        }

        val vwap = DoubleArray(n)
        val rvol = DoubleArray(n)
        val vw = max(1, vwapWindow)
        val rvw = max(1, volWindow)

        for (i in 0 until n) {
            val vStart = max(0, i - vw + 1)
            var tpSum = 0.0
            var tpVolSum = 0.0
            var volSum = 0.0
            val vCount = i - vStart + 1
            for (j in vStart..i) {
                val tp = typicalPrice[j]
                val v = vol[j]
                tpSum += tp
                tpVolSum += tp * v
                volSum += v
            }
            val twap = tpSum / vCount
            val rawVwap = if (volSum > 1e-12) (tpVolSum / volSum) else twap
            vwap[i] = when {
                rawVwap.isFinite() -> rawVwap
                twap.isFinite() -> twap
                else -> c[i]
            }

            val rStart = max(0, i - rvw + 1)
            var rvVolSum = 0.0
            val rCount = i - rStart + 1
            for (j in rStart..i) {
                rvVolSum += vol[j]
            }
            val avgVol = rvVolSum / rCount
            val rawRvol = if (avgVol > 1e-12) (vol[i] / avgVol) else 1.0
            rvol[i] = if (rawRvol.isFinite()) rawRvol else 1.0
        }
        return vwap to rvol
    }

    fun enrich(
        candles: List<Candle>,
        emaFast: Int = 50,
        emaSlow: Int = 200,
        rsiPeriod: Int = 14,
        atrPeriod: Int = 14
    ): List<Candle> {
        if (candles.isEmpty()) return emptyList()
        val n = candles.size
        val opens = DoubleArray(n) { candles[it].open }
        val highs = DoubleArray(n) { candles[it].high }
        val lows = DoubleArray(n) { candles[it].low }
        val closes = DoubleArray(n) { candles[it].close }
        val volumes = DoubleArray(n) { candles[it].volume }

        val cleanClose = cleanSeries(closes, 0.0)
        val cleanOpen = DoubleArray(n) { i -> if (opens[i].isFinite()) opens[i] else cleanClose[i] }
        val cleanHigh = DoubleArray(n) { i ->
            val rawH = if (highs[i].isFinite()) highs[i] else max(cleanOpen[i], cleanClose[i])
            max(rawH, max(cleanOpen[i], cleanClose[i]))
        }
        val cleanLow = DoubleArray(n) { i ->
            val rawL = if (lows[i].isFinite()) lows[i] else min(cleanOpen[i], cleanClose[i])
            min(rawL, min(cleanOpen[i], cleanClose[i]))
        }

        val ema21 = ema(cleanClose, 21)
        val ema50 = ema(cleanClose, emaFast)
        val ema200 = ema(cleanClose, emaSlow)
        val rsiArr = rsi(cleanClose, rsiPeriod)
        val atrArr = atr(cleanHigh, cleanLow, cleanClose, atrPeriod)
        val (stochK, stochD) = stochRsi(rsiArr, rsiPeriod, 3, 3)
        val macdRes = macd(cleanClose, 12, 26, 9)
        val bbRes = bollingerBands(cleanClose, 20, 2.0)
        val adxRes = adx(cleanHigh, cleanLow, cleanClose, 14)
        val (stLine, stDir) = supertrend(cleanOpen, cleanHigh, cleanLow, cleanClose, 10, 3.0)
        val (vwapArr, rvolArr) = vwapAndRvol(cleanHigh, cleanLow, cleanClose, volumes, 24, 20)

        return List(n) { i ->
            candles[i].copy(
                ema21 = ema21[i],
                ema50 = ema50[i],
                ema200 = ema200[i],
                rsi = rsiArr[i],
                stochK = stochK[i],
                stochD = stochD[i],
                macdLine = macdRes.line[i],
                macdSignal = macdRes.signal[i],
                macdHist = macdRes.hist[i],
                atr = atrArr[i],
                adx = adxRes.adx[i],
                plusDi = adxRes.plusDi[i],
                minusDi = adxRes.minusDi[i],
                supertrendLine = stLine[i],
                supertrendDir = stDir[i],
                vwap = vwapArr[i],
                rvol = rvolArr[i],
                bbUpper = bbRes.upper[i],
                bbMid = bbRes.mid[i],
                bbLower = bbRes.lower[i],
                bbWidth = bbRes.width[i],
                bbPctB = bbRes.pctB[i]
            )
        }
    }
}
