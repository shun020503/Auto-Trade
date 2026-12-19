package com.example.mybot.feature.autobot.domain

import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.TradeHistoryItem
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

data class DisciplineSnapshot(
    val todayPnlUsd: Double = 0.0,
    val weekPnlUsd: Double = 0.0,
    val monthPnlUsd: Double = 0.0,
    val todayPnlPct: Double = 0.0,
    val consecutiveLosses: Int = 0,
    val consecutiveWins: Int = 0,
    val isPaused: Boolean = false,
    val pauseReasonVi: String = "",
    val remainingCooldownMin: Int = 0
)

/**
 * Pure-Kotlin (ZERO `android.*` imports) Capital & Psychology Discipline Guard
 * implementing the capital management rules from `02_kien_thuc_co_ban.md`:
 * - Tracks Daily / Weekly / Monthly realized PnL in Vietnam Time (`UTC+7`).
 * - Enforces optional Daily Profit Target (`dailyProfitTargetPct`) & Daily Max Loss (`dailyMaxLossPct`).
 * - Enforces Anti-Revenge & Anti-Euphoria streak cooldown:
 *   - `>= 3` consecutive losses -> 30-minute cooling-off pause.
 *   - `>= 4` consecutive wins -> 15-minute cooling-off pause.
 * - Evaluates live broker spread against ATR (`spread > 0.35 * ATR` blocks entry during news/rollover spikes).
 */
object TradingDisciplineGuard {

    const val LOSS_STREAK_TRIGGER = 3
    const val WIN_STREAK_TRIGGER = 4
    const val LOSS_STREAK_COOLDOWN_MS = 30L * 60L * 1000L
    const val WIN_STREAK_COOLDOWN_MS = 15L * 60L * 1000L
    const val MAX_SPREAD_TO_ATR_RATIO = 0.35

    private val VN_TZ: TimeZone = TimeZone.getTimeZone("GMT+07:00")

    fun evaluate(
        history: List<TradeHistoryItem>,
        config: AutoBotConfig,
        effectiveEquityUsd: Double,
        nowMs: Long = System.currentTimeMillis()
    ): DisciplineSnapshot {
        if (history.isEmpty() || nowMs <= 0L) {
            return DisciplineSnapshot()
        }

        val nowCal = Calendar.getInstance(VN_TZ, Locale.US).apply { timeInMillis = nowMs }
        val todayYear = nowCal.get(Calendar.YEAR)
        val todayDoy = nowCal.get(Calendar.DAY_OF_YEAR)
        val todayMonth = nowCal.get(Calendar.MONTH)

        val weekStartCal = Calendar.getInstance(VN_TZ, Locale.US).apply {
            timeInMillis = nowMs
            firstDayOfWeek = Calendar.MONDAY
            set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis > nowMs) {
                add(Calendar.DAY_OF_MONTH, -7)
            }
        }
        val weekStartMs = weekStartCal.timeInMillis

        var todayPnl = 0.0
        var weekPnl = 0.0
        var monthPnl = 0.0

        val timestampedHistory = ArrayList<TradeHistoryItem>(history.size)
        for (item in history) {
            val ts = item.closeTimestampMs
            if (ts <= 0L || ts > nowMs + 60_000L) continue
            timestampedHistory.add(item)
            val pnl = item.pnlUsd.takeIf { it.isFinite() } ?: 0.0
            val itemCal = Calendar.getInstance(VN_TZ, Locale.US).apply { timeInMillis = ts }
            val iy = itemCal.get(Calendar.YEAR)
            if (iy == todayYear && itemCal.get(Calendar.DAY_OF_YEAR) == todayDoy) {
                todayPnl += pnl
            }
            if (ts >= weekStartMs) {
                weekPnl += pnl
            }
            if (iy == todayYear && itemCal.get(Calendar.MONTH) == todayMonth) {
                monthPnl += pnl
            }
        }

        val safeEquity = effectiveEquityUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val todayPnlPct = if (safeEquity > 0.0) (todayPnl / safeEquity) * 100.0 else 0.0

        // Sort newest-first by closeTimestampMs to compute active consecutive streak accurately
        timestampedHistory.sortByDescending { it.closeTimestampMs }
        var lossStreak = 0
        var winStreak = 0
        var latestCloseMs = 0L
        if (timestampedHistory.isNotEmpty()) {
            latestCloseMs = timestampedHistory[0].closeTimestampMs
            val firstPnl = timestampedHistory[0].pnlUsd
            if (firstPnl < -1e-6) {
                for (h in timestampedHistory) {
                    if (h.pnlUsd < -1e-6) lossStreak++ else break
                }
            } else if (firstPnl > 1e-6) {
                for (h in timestampedHistory) {
                    if (h.pnlUsd > 1e-6) winStreak++ else break
                }
            }
        }

        // 1. Daily Max Loss Hard Stop
        if (config.dailyMaxLossPct > 0.0 && safeEquity > 0.0 && todayPnlPct <= -config.dailyMaxLossPct) {
            val msg = String.format(
                Locale.US,
                "🛑 Chạm giới hạn lỗ ngày (%.2f%% ≤ -%.2f%%) — dừng AutoBot bảo vệ vốn",
                todayPnlPct,
                config.dailyMaxLossPct
            )
            return DisciplineSnapshot(
                todayPnlUsd = todayPnl,
                weekPnlUsd = weekPnl,
                monthPnlUsd = monthPnl,
                todayPnlPct = todayPnlPct,
                consecutiveLosses = lossStreak,
                consecutiveWins = winStreak,
                isPaused = true,
                pauseReasonVi = msg
            )
        }

        // 2. Daily Profit Target Lock-In
        if (config.dailyProfitTargetPct > 0.0 && safeEquity > 0.0 && todayPnlPct >= config.dailyProfitTargetPct) {
            val msg = String.format(
                Locale.US,
                "🎯 Đã đạt target lãi ngày (+%.2f%% ≥ +%.2f%%) — tạm nghỉ bảo vệ thành quả",
                todayPnlPct,
                config.dailyProfitTargetPct
            )
            return DisciplineSnapshot(
                todayPnlUsd = todayPnl,
                weekPnlUsd = weekPnl,
                monthPnlUsd = monthPnl,
                todayPnlPct = todayPnlPct,
                consecutiveLosses = lossStreak,
                consecutiveWins = winStreak,
                isPaused = true,
                pauseReasonVi = msg
            )
        }

        // 3. Consecutive Loss / Win Streak Cooling-Off Guard (Anti-Revenge & Anti-Euphoria)
        if (config.enforceStreakCooldown && latestCloseMs > 0L) {
            val elapsedMs = (nowMs - latestCloseMs).coerceAtLeast(0L)
            if (lossStreak >= LOSS_STREAK_TRIGGER && elapsedMs < LOSS_STREAK_COOLDOWN_MS) {
                val remMin = (((LOSS_STREAK_COOLDOWN_MS - elapsedMs) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                return DisciplineSnapshot(
                    todayPnlUsd = todayPnl,
                    weekPnlUsd = weekPnl,
                    monthPnlUsd = monthPnl,
                    todayPnlPct = todayPnlPct,
                    consecutiveLosses = lossStreak,
                    consecutiveWins = winStreak,
                    isPaused = true,
                    pauseReasonVi = "🛑 Tạm nghỉ $remMin phút sau chuỗi $lossStreak lệnh thua liên tiếp (Chống trả thù thị trường)",
                    remainingCooldownMin = remMin
                )
            }
            if (winStreak >= WIN_STREAK_TRIGGER && elapsedMs < WIN_STREAK_COOLDOWN_MS) {
                val remMin = (((WIN_STREAK_COOLDOWN_MS - elapsedMs) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                return DisciplineSnapshot(
                    todayPnlUsd = todayPnl,
                    weekPnlUsd = weekPnl,
                    monthPnlUsd = monthPnl,
                    todayPnlPct = todayPnlPct,
                    consecutiveLosses = lossStreak,
                    consecutiveWins = winStreak,
                    isPaused = true,
                    pauseReasonVi = "⏸ Tạm nghỉ $remMin phút sau chuỗi $winStreak lệnh thắng liên tiếp (Ổn định tâm lý, tránh FOMO)",
                    remainingCooldownMin = remMin
                )
            }
        }

        return DisciplineSnapshot(
            todayPnlUsd = todayPnl,
            weekPnlUsd = weekPnl,
            monthPnlUsd = monthPnl,
            todayPnlPct = todayPnlPct,
            consecutiveLosses = lossStreak,
            consecutiveWins = winStreak,
            isPaused = false
        )
    }

    /**
     * Checks if live broker spread (e.g. Exness MT5 news/rollover spike) is excessively wide
     * relative to current candle ATR.
     */
    fun checkSpreadTooWide(symbol: String, spread: Double, atr: Double): String? {
        if (!spread.isFinite() || spread <= 0.0 || !atr.isFinite() || atr <= 0.0) return null
        val ratio = abs(spread) / atr
        if (ratio > MAX_SPREAD_TO_ATR_RATIO) {
            val pips = PriceFormatter.priceDeltaToPips(symbol, spread)
            val pct = ratio * 100.0
            return String.format(
                Locale.US,
                "Spread giãn rộng (%s ≈ %.0f%% ATR) — đứng ngoài chờ ổn định",
                PriceFormatter.formatPips(pips, signed = false),
                pct
            )
        }
        return null
    }
}
