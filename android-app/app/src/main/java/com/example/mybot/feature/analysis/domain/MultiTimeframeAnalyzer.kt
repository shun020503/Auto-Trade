package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.TimeframeBiasSnapshot
import com.example.mybot.core.contracts.TradeSide
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Multi-Timeframe (MTF) Top-Down Trend & Alignment Analyzer.
 *
 * Strictly ZERO `android.*` imports, 100% Bull/Bear mathematically symmetric, and NaN/Infinity-free.
 * Maps an execution timeframe (LTF) to its institutional higher timeframes (HTF), scores each HTF
 * on a symmetric `0..100` scale (neutral = `50`), and computes top-down alignment against the
 * execution trade direction (`ALIGNED`, `COUNTER_TREND`, or `NEUTRAL`).
 */
object MultiTimeframeAnalyzer {

    private const val MIN_HTF_CANDLES = 20
    private const val BULLISH_SCORE_THRESHOLD = 62
    private const val BEARISH_SCORE_THRESHOLD = 38

    fun resolveHigherTimeframes(executionTimeframe: String): List<String> =
        when (executionTimeframe.trim().lowercase(Locale.US)) {
            "1m", "3m" -> listOf("15m", "1h")
            "5m" -> listOf("1h", "4h")
            "15m", "30m" -> listOf("1h", "4h")
            "1h", "2h" -> listOf("4h", "1d")
            "4h", "6h", "12h" -> listOf("1d")
            "1d" -> listOf("1w")
            else -> listOf("1d")
        }

    fun resolveEntryStyleVi(executionTimeframe: String): String {
        val tf = executionTimeframe.trim().lowercase(Locale.US).ifBlank { "4h" }
        val tfUpper = tf.uppercase(Locale.US)
        return when (tf) {
            "1m", "3m", "5m" -> "Scalp nhanh ($tfUpper)"
            "15m", "30m" -> "Intraday ($tfUpper)"
            "1h", "2h" -> "Swing ngắn ($tfUpper)"
            else -> "Swing trung hạn ($tfUpper)"
        }
    }

    fun analyze(
        symbol: String,
        executionTimeframe: String,
        executionSide: TradeSide,
        htfCandlesByTimeframe: Map<String, List<Candle>>
    ): MultiTimeframeAnalysis {
        val execTf = executionTimeframe.trim().lowercase(Locale.US).ifBlank { "4h" }
        val expectedHtfs = resolveHigherTimeframes(execTf)
        val entryStyleVi = resolveEntryStyleVi(execTf)
        val cleanSymbol = symbol.trim().ifBlank { "Cặp giao dịch" }

        val normalizedInput = HashMap<String, List<Candle>>(htfCandlesByTimeframe.size)
        for ((tfKey, candles) in htfCandlesByTimeframe) {
            normalizedInput[tfKey.trim().lowercase(Locale.US)] = candles
        }

        val snapshots = ArrayList<TimeframeBiasSnapshot>(expectedHtfs.size)
        for (htf in expectedHtfs) {
            val raw = normalizedInput[htf.lowercase(Locale.US)] ?: continue
            if (raw.size < MIN_HTF_CANDLES) continue
            snapshots.add(evaluateSingleTimeframe(htf, raw))
        }

        if (snapshots.isEmpty()) {
            val expectedLabel = expectedHtfs.joinToString("/") { it.uppercase(Locale.US) }
            return MultiTimeframeAnalysis(
                executionTimeframe = execTf,
                htfTimeframes = expectedHtfs,
                htfBias = "NEUTRAL",
                htfAlignment = "NEUTRAL",
                alignmentLabelVi = "Chưa tải đủ nến khung lớn",
                entryStyleVi = entryStyleVi,
                summaryVi = "Chưa tải đủ dữ liệu nến khung lớn ($expectedLabel) cho $cleanSymbol — đang dùng phân tích đơn khung ${execTf.uppercase(Locale.US)}.",
                snapshots = emptyList()
            )
        }

        val hasBull = snapshots.any { it.bias == "BULLISH" }
        val hasBear = snapshots.any { it.bias == "BEARISH" }
        val avgScore = snapshots.map { it.score.toDouble() }.average()

        val htfBias = when {
            hasBull && hasBear -> "MIXED"
            hasBull || (!hasBear && avgScore >= 60.0) -> "BULLISH"
            hasBear || (!hasBull && avgScore <= 40.0) -> "BEARISH"
            else -> "NEUTRAL"
        }

        val htfListText = snapshots.joinToString(" • ") { snap ->
            val shortDir = when (snap.bias) {
                "BULLISH" -> "Tăng"
                "BEARISH" -> "Giảm"
                else -> "Đi ngang"
            }
            "${snap.timeframe.uppercase(Locale.US)} $shortDir (${snap.score})"
        }

        val (htfAlignment, alignmentLabelVi) = when {
            (htfBias == "BULLISH" && executionSide == TradeSide.LONG) ||
                (htfBias == "BEARISH" && executionSide == TradeSide.SHORT) ->
                "ALIGNED" to "✅ Đồng pha khung lớn ($htfListText)"

            (htfBias == "BULLISH" && executionSide == TradeSide.SHORT) ||
                (htfBias == "BEARISH" && executionSide == TradeSide.LONG) ->
                "COUNTER_TREND" to "⚠️ Ngược xu hướng khung lớn ($htfListText)"

            else ->
                "NEUTRAL" to "⚖️ Khung lớn đi ngang / pha chuyển tiếp ($htfListText)"
        }

        val htfTrendVi = when (htfBias) {
            "BULLISH" -> "xu hướng Tăng chủ đạo"
            "BEARISH" -> "xu hướng Giảm chủ đạo"
            "MIXED" -> "trạng thái phân hóa giữa các khung lớn"
            else -> "trạng thái đi ngang tích lũy"
        }
        val execTfUpper = execTf.uppercase(Locale.US)
        val sideVi = if (executionSide == TradeSide.LONG) "MUA (LONG)" else "BÁN (SHORT)"

        val summaryVi = when (htfAlignment) {
            "ALIGNED" ->
                "Top-Down ($entryStyleVi): Khung lớn xác nhận $htfTrendVi ($htfListText), đồng pha với kèo $sideVi trên $execTfUpper — ưu tiên đón nhịp hồi thuận sóng lớn."
            "COUNTER_TREND" ->
                "Top-Down ($entryStyleVi): Khung lớn đang $htfTrendVi ($htfListText) nhưng tín hiệu $execTfUpper nghiêng về $sideVi (ngược sóng lớn) — nên đứng ngoài hoặc giảm mạnh khối lượng."
            else ->
                "Top-Down ($entryStyleVi): Khung lớn đang ở $htfTrendVi ($htfListText) — kèo $sideVi trên $execTfUpper nên ưu tiên chốt lời gọn tại TP1/TP2 và giữ SL kỷ luật."
        }

        return MultiTimeframeAnalysis(
            executionTimeframe = execTf,
            htfTimeframes = expectedHtfs,
            htfBias = htfBias,
            htfAlignment = htfAlignment,
            alignmentLabelVi = alignmentLabelVi,
            entryStyleVi = entryStyleVi,
            summaryVi = summaryVi,
            snapshots = snapshots
        )
    }

    private fun evaluateSingleTimeframe(timeframe: String, rawCandles: List<Candle>): TimeframeBiasSnapshot {
        val lastRaw = rawCandles.last()
        val needsEnrich = !lastRaw.ema21.isFinite() ||
            !lastRaw.ema50.isFinite() ||
            !lastRaw.ema200.isFinite() ||
            !lastRaw.supertrendLine.isFinite()
        val enriched = if (needsEnrich) IndicatorCalculator.enrich(rawCandles) else rawCandles
        val n = enriched.size
        val last = enriched.last()

        val close = last.close
        val ema21 = last.ema21
        val ema50 = last.ema50
        val ema200 = last.ema200

        var score = 50.0
        var emaAlignedBull = false
        var emaAlignedBear = false

        // 1. Symmetric Price vs EMA21 / EMA50 alignment (+/- 18 pts max)
        if (close.isFinite() && ema21.isFinite() && ema50.isFinite()) {
            when {
                ema21 > ema50 && close > ema21 -> {
                    score += 18.0
                    emaAlignedBull = true
                }
                ema21 < ema50 && close < ema21 -> {
                    score -= 18.0
                    emaAlignedBear = true
                }
                ema21 > ema50 -> {
                    score += 8.0
                    if (close < ema21) score -= 4.0
                }
                ema21 < ema50 -> {
                    score -= 8.0
                    if (close > ema21) score += 4.0
                }
                close > ema21 -> score += 4.0
                close < ema21 -> score -= 4.0
            }
        }

        // 2. Symmetric Price vs EMA200 macro axis (+/- 10 pts)
        if (close.isFinite() && ema200.isFinite()) {
            val tol200 = abs(ema200) * 1e-6
            when {
                close > ema200 + tol200 -> score += 10.0
                close < ema200 - tol200 -> score -= 10.0
            }
        }

        // Pre-compute 20-bar structure range so completely flat candles remain strictly NEUTRAL (50)
        val windowStart = max(0, n - 20)
        var hi20 = Double.NEGATIVE_INFINITY
        var lo20 = Double.POSITIVE_INFINITY
        for (i in windowStart until n) {
            val c = enriched[i]
            if (c.high.isFinite()) hi20 = max(hi20, c.high)
            if (c.low.isFinite()) lo20 = min(lo20, c.low)
        }
        val flatTol = if (close.isFinite()) max(1e-12, abs(close) * 1e-9) else 1e-12
        val hasDirectionalRange = hi20.isFinite() && lo20.isFinite() && (hi20 - lo20) > flatTol

        // 3. Symmetric Supertrend direction (+/- 12 pts) — suppressed on flat/zero-range series
        val stLine = last.supertrendLine
        val stClearDelta = hasDirectionalRange &&
            close.isFinite() &&
            stLine.isFinite() &&
            abs(close - stLine) > flatTol
        val stBullActive = stClearDelta && last.supertrendDir > 0 && close > stLine
        val stBearActive = stClearDelta && last.supertrendDir < 0 && close < stLine
        when {
            stBullActive -> score += 12.0
            stBearActive -> score -= 12.0
        }

        // 4. Symmetric EMA50 slope over last 5 bars (+/- 6 pts)
        val prevIdx = max(0, n - 6)
        val ema50Prev = enriched[prevIdx].ema50
        if (ema50.isFinite() && ema50Prev.isFinite()) {
            val slopeTol = abs(ema50Prev) * 1e-6
            when {
                ema50 > ema50Prev + slopeTol -> score += 6.0
                ema50 < ema50Prev - slopeTol -> score -= 6.0
            }
        }

        // 5. Symmetric 20-bar structure midpoint (+/- 4 pts)
        if (close.isFinite() && hasDirectionalRange) {
            val mid = (hi20 + lo20) * 0.5
            val midTol = (hi20 - lo20) * 0.02
            when {
                close > mid + midTol -> score += 4.0
                close < mid - midTol -> score -= 4.0
            }
        }

        val finalScore = if (score.isFinite()) score.roundToInt().coerceIn(0, 100) else 50
        val (bias, trendLabelVi) = when {
            finalScore >= BULLISH_SCORE_THRESHOLD -> "BULLISH" to "Xu hướng Tăng"
            finalScore <= BEARISH_SCORE_THRESHOLD -> "BEARISH" to "Xu hướng Giảm"
            else -> "NEUTRAL" to "Đi ngang / Tích lũy"
        }

        val emaAligned = (bias == "BULLISH" && emaAlignedBull) || (bias == "BEARISH" && emaAlignedBear)

        return TimeframeBiasSnapshot(
            timeframe = timeframe.trim().lowercase(Locale.US),
            bias = bias,
            trendLabelVi = trendLabelVi,
            score = finalScore,
            emaAligned = emaAligned,
            supertrendBullish = stBullActive
        )
    }
}
