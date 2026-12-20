package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.contracts.Mt5ConvertedOpenTime
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin MetaTrader 5 Server Time (EET/EEST) -> Vietnam Time (UTC+7) converter
 * implementing the audited rules from `01_quy_uoc_thoi_gian_va_lenh.md`:
 * - Timestamps shown on MT5 History/Positions rows represent **Open Time** (`Giờ vào lệnh`),
 *   NOT Close Time.
 * - EET/EEST Summer DST (last Sunday of March 01:00 UTC -> last Sunday of October 01:00 UTC):
 *   MT5 server runs at **UTC+3** -> `Vietnam (UTC+7) = MT5 + 4 hours`.
 * - EET Winter Standard Time (last Sunday of October -> last Sunday of March):
 *   MT5 server runs at **UTC+2** -> `Vietnam (UTC+7) = MT5 + 5 hours`.
 * - Supports explicit `serverOffsetOverride` (e.g., `2` or `3`) for brokers that stay on UTC+3
 *   or switch DST on custom dates in Nov–Dec.
 */
object Mt5TimeConverter {

    const val VIETNAM_OFFSET_HOURS: Int = 7
    private const val MS_PER_HOUR: Long = 3_600_000L
    private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")
    private val VN_TZ: TimeZone = TimeZone.getTimeZone("GMT+07:00")
    private val MT5_TIME_REGEX = Regex(
        """^\s*(\d{4})[.\-/](\d{1,2})[.\-/](\d{1,2})[ T](\d{1,2}):(\d{2})(?::(\d{2}))?\s*$"""
    )

    /**
     * Resolves EET/EEST server UTC offset (`+3` summer DST, `+2` winter standard) for a server-local date.
     */
    fun resolveMt5ServerOffsetHours(
        year: Int,
        month1Based: Int,
        day: Int,
        hour: Int = 0,
        serverOffsetOverride: Int? = null
    ): Int {
        if (serverOffsetOverride != null && serverOffsetOverride in -12..14) {
            return serverOffsetOverride
        }
        if (month1Based in 4..9) return 3
        if (month1Based <= 2 || month1Based >= 11) return 2

        val lastSun = lastSundayOfMonth(year, month1Based)
        return if (month1Based == 3) {
            // DST starts last Sunday of March at 03:00 EET (01:00 UTC)
            if (day > lastSun || (day == lastSun && hour >= 3)) 3 else 2
        } else {
            // October: DST ends last Sunday of October at 04:00 EEST (01:00 UTC)
            if (day < lastSun || (day == lastSun && hour < 4)) 3 else 2
        }
    }

    fun hoursToAddForVietnamTime(mt5ServerOffsetHours: Int): Int =
        VIETNAM_OFFSET_HOURS - mt5ServerOffsetHours

    /**
     * Parses an MT5 Open Time string (`yyyy.MM.dd HH:mm:ss` or `yyyy-MM-dd HH:mm:ss`) in EET/EEST
     * and converts it deterministically into UTC epoch milliseconds and Vietnam `UTC+7` display strings.
     */
    fun convertMt5OpenTimeStringToVn(
        rawMt5Time: String,
        serverOffsetOverride: Int? = null
    ): Mt5ConvertedOpenTime? {
        val m = MT5_TIME_REGEX.matchEntire(rawMt5Time) ?: return null
        val year = m.groupValues[1].toIntOrNull() ?: return null
        val month = m.groupValues[2].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        val day = m.groupValues[3].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        val hour = m.groupValues[4].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
        val minute = m.groupValues[5].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val second = m.groupValues[6].takeIf { it.isNotEmpty() }?.toIntOrNull()?.takeIf { it in 0..59 } ?: 0

        val serverOffset = resolveMt5ServerOffsetHours(year, month, day, hour, serverOffsetOverride)
        val hoursAdded = hoursToAddForVietnamTime(serverOffset)

        val calUtc = Calendar.getInstance(UTC_TZ, Locale.US).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        val utcEpochMs = calUtc.timeInMillis - serverOffset * MS_PER_HOUR

        return Mt5ConvertedOpenTime(
            utcEpochMs = utcEpochMs,
            vnFullText = formatVietnamTime(utcEpochMs, "yyyy-MM-dd HH:mm:ss"),
            vnShortText = formatVietnamTime(utcEpochMs, "dd/MM HH:mm:ss"),
            serverOffsetHours = serverOffset,
            hoursAddedToVn = hoursAdded
        )
    }

    fun formatVietnamTime(
        utcEpochMs: Long,
        pattern: String = "dd/MM HH:mm:ss"
    ): String {
        if (utcEpochMs <= 0L) return "--:--"
        val fmt = SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = VN_TZ
        }
        return fmt.format(Date(utcEpochMs))
    }

    private fun lastSundayOfMonth(year: Int, month1Based: Int): Int {
        val cal = Calendar.getInstance(UTC_TZ, Locale.US).apply {
            clear()
            set(year, month1Based - 1, 1, 12, 0, 0)
            val maxDay = getActualMaximum(Calendar.DAY_OF_MONTH)
            set(Calendar.DAY_OF_MONTH, maxDay)
        }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val backDays = (dow - Calendar.SUNDAY + 7) % 7
        return cal.get(Calendar.DAY_OF_MONTH) - backDays
    }
}
