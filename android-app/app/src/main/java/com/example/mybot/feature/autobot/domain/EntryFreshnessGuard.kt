package com.example.mybot.feature.autobot.domain

import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import java.util.Locale
import kotlin.math.abs

/**
 * Result of pre-selection / pre-execution entry freshness & anti-chase validation.
 * Pure Kotlin (zero `android.*` dependencies).
 */
data class EntryFreshnessResult(
    val isFresh: Boolean,
    val reasonVi: String = "",
    val effectiveRr: Double = 0.0,
    val driftAtr: Double = 0.0
)

/**
 * Single-responsibility Entry Freshness & Anti-Chase Guard preventing AutoBot from entering
 * stale signals or chasing setups whose optimal entry zone has already passed.
 *
 * Enforces five deterministic gates:
 * 1. Signal Age TTL (by execution timeframe)
 * 2. Directional EMA21 Chase Guard (blocks late entries stretched beyond 1.55x ATR from EMA21)
 * 3. Exhausted Momentum / Late-Wave Guard (RSI / Bollinger %B extremes)
 * 4. Missed Pullback Zone Guard (when trade plan calls for pullback entry)
 * 5. Live Price Drift, Progress-to-TP1 (< 45%), SL/TP Geometry & Minimum Effective R:R
 */
object EntryFreshnessGuard {

    private const val SCALP_MAX_AGE_MS = 45_000L
    private const val INTRADAY_MAX_AGE_MS = 90_000L
    private const val SWING_MAX_AGE_MS = 120_000L

    private const val SCALP_MIN_EFFECTIVE_RR = 1.35
    private const val STANDARD_MIN_EFFECTIVE_RR = 1.45

    private const val MAX_EMA21_STRETCH_ATR = 1.55
    private const val MAX_EMA21_STRETCH_PCT = 0.025
    private const val MAX_PULLBACK_MISSED_ATR = 1.35
    private const val MAX_STRICT_PULLBACK_MISSED_ATR = 0.85
    private const val MAX_ADVERSE_DRIFT_ATR = 0.40
    private const val MAX_ADVERSE_DRIFT_PCT = 0.0045
    private const val MAX_TP1_PROGRESS_RATIO = 0.45

    fun maxSignalAgeMs(timeframe: String): Long =
        when (timeframe.trim().lowercase(Locale.US)) {
            "1m", "3m", "5m" -> SCALP_MAX_AGE_MS
            "15m", "30m" -> INTRADAY_MAX_AGE_MS
            else -> SWING_MAX_AGE_MS
        }

    fun minEffectiveRr(timeframe: String): Double =
        when (timeframe.trim().lowercase(Locale.US)) {
            "1m", "3m", "5m" -> SCALP_MIN_EFFECTIVE_RR
            else -> STANDARD_MIN_EFFECTIVE_RR
        }

    fun evaluateCandidateFreshness(
        rec: TradeRecommendation,
        livePrice: Double?,
        nowMs: Long = System.currentTimeMillis()
    ): EntryFreshnessResult {
        // Gate 1 — Signal Age TTL
        if (rec.generatedAtMs > 0L && nowMs > 0L) {
            val ageMs = nowMs - rec.generatedAtMs
            if (ageMs > maxSignalAgeMs(rec.timeframe)) {
                val ageSec = (ageMs / 1000L).coerceAtLeast(1L)
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Tín hiệu đã quá hạn (${ageSec}s) — bỏ qua, chờ quét mới"
                )
            }
        }

        if (rec.entryType.contains("ĐỨNG NGOÀI", ignoreCase = true)) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Khuyến nghị đứng ngoài quan sát — không tự động vào lệnh"
            )
        }

        if (livePrice != null && (!livePrice.isFinite() || livePrice <= 0.0)) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Giá thị trường trực tuyến không hợp lệ"
            )
        }

        val effectivePrice = livePrice ?: rec.currentPrice
        if (!effectivePrice.isFinite() || effectivePrice <= 0.0) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Giá thị trường không hợp lệ"
            )
        }

        if (!rec.atr.isFinite() || !rec.tp1Price.isFinite() || rec.tp1Price < 0.0) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Dữ liệu chỉ báo/TP không hợp lệ"
            )
        }

        val safeAtr = if (rec.atr > 0.0) rec.atr else 0.0

        // Gate 2 — Directional EMA21 Chase Guard (ATR primary + 2.5% fallback when ATR == 0)
        if (rec.ema21.isFinite() && rec.ema21 > 0.0) {
            if (safeAtr > 0.0) {
                val directionalStretchAtr = when (rec.recommendedSide) {
                    TradeSide.LONG -> (effectivePrice - rec.ema21) / safeAtr
                    TradeSide.SHORT -> (rec.ema21 - effectivePrice) / safeAtr
                }
                if (directionalStretchAtr.isFinite() && directionalStretchAtr > MAX_EMA21_STRETCH_ATR) {
                    val fmt = formatTwoDecimals(directionalStretchAtr)
                    val reason = if (rec.recommendedSide == TradeSide.LONG) {
                        "Mất vị thế đẹp: giá đã chạy xa EMA21 (+${fmt}x ATR), không đuổi đỉnh"
                    } else {
                        "Mất vị thế đẹp: giá đã rơi xa EMA21 (-${fmt}x ATR), không đuổi đáy"
                    }
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = reason,
                        driftAtr = directionalStretchAtr
                    )
                }
            } else {
                val directionalStretchPct = when (rec.recommendedSide) {
                    TradeSide.LONG -> (effectivePrice - rec.ema21) / rec.ema21
                    TradeSide.SHORT -> (rec.ema21 - effectivePrice) / rec.ema21
                }
                if (directionalStretchPct.isFinite() && directionalStretchPct > MAX_EMA21_STRETCH_PCT) {
                    val pctFmt = formatTwoDecimals(directionalStretchPct * 100.0)
                    val reason = if (rec.recommendedSide == TradeSide.LONG) {
                        "Mất vị thế đẹp: giá đã chạy xa EMA21 (+${pctFmt}%), không đuổi đỉnh"
                    } else {
                        "Mất vị thế đẹp: giá đã rơi xa EMA21 (-${pctFmt}%), không đuổi đáy"
                    }
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = reason
                    )
                }
            }
        }

        // Gate 3 — Exhausted Momentum / Late-Wave Guard (100% Bull/Bear symmetric)
        when (rec.recommendedSide) {
            TradeSide.LONG -> {
                val rsiDeepOverbought = rec.rsi.isFinite() && rec.rsi >= 72.0
                val rsiHighWithUpperBand = rec.rsi.isFinite() && rec.rsi >= 70.0 &&
                    rec.bbPctB.isFinite() && rec.bbPctB >= 0.80
                val bbExhausted = rec.bbPctB.isFinite() && rec.bbPctB >= 0.96
                if (rsiDeepOverbought || rsiHighWithUpperBand || bbExhausted) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Sóng đã căng (RSI/BB vùng đỉnh) — vị thế đẹp đã qua"
                    )
                }
            }
            TradeSide.SHORT -> {
                val rsiDeepOversold = rec.rsi.isFinite() && rec.rsi in 0.0..28.0
                val rsiLowWithLowerBand = rec.rsi.isFinite() && rec.rsi in 0.0..30.0 &&
                    rec.bbPctB.isFinite() && rec.bbPctB <= 0.20
                val bbExhausted = rec.bbPctB.isFinite() && rec.bbPctB <= 0.04
                if (rsiDeepOversold || rsiLowWithLowerBand || bbExhausted) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Sóng đã căng (RSI/BB vùng đáy) — vị thế đẹp đã qua"
                    )
                }
            }
        }

        // Gate 4 — Missed Pullback Zone Guard (Pullback Limit / DCA entries)
        val expectsPullback = rec.entryType.contains("CHỜ NHỊP HỒI", ignoreCase = true) ||
            rec.entryType.contains("CHIA VỐN GOM DCA", ignoreCase = true)
        if (rec.pullbackEntry.isFinite() &&
            rec.pullbackEntry > 0.0 &&
            safeAtr > 0.0 &&
            expectsPullback
        ) {
            val isStrictPullbackOnly = rec.entryType.contains("CHIA VỐN GOM DCA", ignoreCase = true) ||
                (rec.recommendedEntry.isFinite() &&
                    rec.recommendedEntry > 0.0 &&
                    abs(rec.recommendedEntry - rec.pullbackEntry) <= effectivePrice * 1e-6)
            val pullbackThresholdAtr = if (isStrictPullbackOnly) {
                MAX_STRICT_PULLBACK_MISSED_ATR
            } else {
                MAX_PULLBACK_MISSED_ATR
            }
            val missedPullbackDist = when (rec.recommendedSide) {
                TradeSide.LONG -> effectivePrice - rec.pullbackEntry
                TradeSide.SHORT -> rec.pullbackEntry - effectivePrice
            }
            if (missedPullbackDist.isFinite() && missedPullbackDist > pullbackThresholdAtr * safeAtr) {
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Giá đã rời xa vùng hồi đẹp — chờ nhịp test lại, không vào đuổi",
                    driftAtr = missedPullbackDist / safeAtr
                )
            }
        }

        // Gate 5 — Live Price Drift, Progress-to-TP1, SL/TP Geometry & Live Effective R:R Check
        if (!rec.stopLoss.isFinite() || rec.stopLoss <= 0.0 || !rec.tp2Price.isFinite() || rec.tp2Price <= 0.0) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Thiếu SL/TP hợp lệ"
            )
        }
        return validateLiveExecutionPrice(rec = rec, livePrice = effectivePrice, nowMs = nowMs)
    }

    fun validateLiveExecutionPrice(
        rec: TradeRecommendation,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): EntryFreshnessResult {
        // 1. Signal Age TTL
        if (rec.generatedAtMs > 0L && nowMs > 0L) {
            val ageMs = nowMs - rec.generatedAtMs
            if (ageMs > maxSignalAgeMs(rec.timeframe)) {
                val ageSec = (ageMs / 1000L).coerceAtLeast(1L)
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Tín hiệu đã quá hạn (${ageSec}s) — bỏ qua, chờ quét mới"
                )
            }
        }

        if (!livePrice.isFinite() || livePrice <= 0.0) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Giá thị trường không hợp lệ"
            )
        }

        if (!rec.stopLoss.isFinite() || rec.stopLoss <= 0.0 ||
            !rec.tp2Price.isFinite() || rec.tp2Price <= 0.0 ||
            !rec.tp1Price.isFinite() || rec.tp1Price < 0.0 || !rec.atr.isFinite()
        ) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Thiếu thông số Entry/SL/TP hợp lệ"
            )
        }

        if (rec.tp1Price > 0.0) {
            val invertedTpOrder = when (rec.recommendedSide) {
                TradeSide.LONG -> rec.tp1Price >= rec.tp2Price
                TradeSide.SHORT -> rec.tp1Price <= rec.tp2Price
            }
            if (invertedTpOrder) {
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Cấu trúc mức TP1/TP2 không hợp lệ — hủy lệnh"
                )
            }
        }

        // 2. SL/TP geometry at livePrice
        when (rec.recommendedSide) {
            TradeSide.LONG -> {
                if (livePrice <= rec.stopLoss) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Giá đã phá qua SL trước khi khớp — hủy lệnh"
                    )
                }
                if (livePrice >= rec.tp2Price) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Giá đã chạm mục tiêu TP2 — bỏ lỡ sóng"
                    )
                }
            }
            TradeSide.SHORT -> {
                if (livePrice >= rec.stopLoss) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Giá đã phá qua SL trước khi khớp — hủy lệnh"
                    )
                }
                if (livePrice <= rec.tp2Price) {
                    return EntryFreshnessResult(
                        isFresh = false,
                        reasonVi = "Giá đã chạm mục tiêu TP2 — bỏ lỡ sóng"
                    )
                }
            }
        }

        // 3. Adverse chase drift from rec.currentPrice
        val scanPrice = if (rec.currentPrice.isFinite() && rec.currentPrice > 0.0) rec.currentPrice else livePrice
        val safeAtr = if (rec.atr.isFinite() && rec.atr > 0.0) rec.atr else 0.0
        val adverseChase = when (rec.recommendedSide) {
            TradeSide.LONG -> livePrice - scanPrice
            TradeSide.SHORT -> scanPrice - livePrice
        }
        val driftAtr = if (safeAtr > 0.0 && adverseChase.isFinite()) (adverseChase / safeAtr) else 0.0
        val maxDrift = if (safeAtr > 0.0) MAX_ADVERSE_DRIFT_ATR * safeAtr else scanPrice * MAX_ADVERSE_DRIFT_PCT
        if (adverseChase.isFinite() && adverseChase > maxDrift) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "Giá đã chạy đuổi quá xa điểm quét — hủy để tránh đu đỉnh/đáy",
                driftAtr = driftAtr
            )
        }

        // 4. TP1 already reached/crossed & progress toward TP1 check
        if (rec.tp1Price.isFinite() && rec.tp1Price > 0.0) {
            val reachedTp1 = when (rec.recommendedSide) {
                TradeSide.LONG -> livePrice >= rec.tp1Price
                TradeSide.SHORT -> livePrice <= rec.tp1Price
            }
            if (reachedTp1) {
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Giá đã chạm/vượt qua TP1 — lỡ điểm vào",
                    driftAtr = driftAtr
                )
            }
            val tp1Span = when (rec.recommendedSide) {
                TradeSide.LONG -> rec.tp1Price - scanPrice
                TradeSide.SHORT -> scanPrice - rec.tp1Price
            }
            if (tp1Span.isFinite() && tp1Span > 0.0 && adverseChase.isFinite() && adverseChase >= MAX_TP1_PROGRESS_RATIO * tp1Span) {
                return EntryFreshnessResult(
                    isFresh = false,
                    reasonVi = "Giá đã chạy quá 45% quãng đường tới TP1 — mất vị thế đẹp",
                    driftAtr = driftAtr
                )
            }
        }

        // 5. Live effective R:R check
        val liveRisk = abs(livePrice - rec.stopLoss)
        val liveReward = abs(rec.tp2Price - livePrice)
        val liveRr = if (liveRisk > 1e-12 && liveReward.isFinite()) liveReward / liveRisk else 0.0
        val safeRr = if (liveRr.isFinite() && liveRr >= 0.0) liveRr else 0.0
        if (safeRr < minEffectiveRr(rec.timeframe)) {
            return EntryFreshnessResult(
                isFresh = false,
                reasonVi = "R:R thực tế (1:${formatTwoDecimals(safeRr)}) giảm dưới chuẩn — hủy lệnh",
                effectiveRr = safeRr,
                driftAtr = driftAtr
            )
        }

        return EntryFreshnessResult(
            isFresh = true,
            effectiveRr = safeRr,
            driftAtr = driftAtr
        )
    }

    private fun formatTwoDecimals(value: Double): String {
        val safe = if (value.isFinite()) value else 0.0
        return String.format(Locale.US, "%.2f", safe)
    }
}
