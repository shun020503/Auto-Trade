package com.example.mybot.core.common

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

/**
 * Pure-Kotlin Single Source of Truth (SSOT) number, price, Lot, and USD/USDT formatting utilities.
 */
object PriceFormatter {
    private val usSymbols = DecimalFormatSymbols(Locale.US)

    fun formatSmartPrice(price: Double): String {
        if (!price.isFinite()) return "--"
        if (price == 0.0) return "0.00"
        val a = abs(price)
        return when {
            a >= 1000.0 -> DecimalFormat("#,##0.00", usSymbols).format(price)
            a >= 100.0 -> String.format(Locale.US, "%.2f", price)
            a >= 1.0 -> String.format(Locale.US, "%.4f", price)
            a >= 0.01 -> String.format(Locale.US, "%.5f", price)
            a >= 0.001 -> String.format(Locale.US, "%.7f", price)
            else -> formatMicroPrice(price)
        }
    }

    fun formatRawPrice(price: Double): String {
        if (!price.isFinite() || price <= 0.0) return ""
        val a = abs(price)
        return when {
            a >= 100.0 -> String.format(Locale.US, "%.2f", price)
            a >= 1.0 -> String.format(Locale.US, "%.4f", price)
            a >= 0.01 -> String.format(Locale.US, "%.5f", price)
            a >= 0.001 -> String.format(Locale.US, "%.7f", price)
            else -> formatMicroPrice(price)
        }
    }

    private fun formatMicroPrice(price: Double): String {
        val a = abs(price)
        val mag = floor(log10(a)).toInt()
        val sigDecimals = (4 - mag).coerceIn(7, 12)
        val formatted = String.format(Locale.US, "%.${sigDecimals}f", price)
        val dotIdx = formatted.indexOf('.')
        if (dotIdx < 0) return formatted
        var end = formatted.length
        val minEnd = dotIdx + 1 + 7
        while (end > minEnd && formatted[end - 1] == '0') {
            end--
        }
        return formatted.substring(0, end)
    }

    fun roundPrice(symbol: String, price: Double): Double {
        if (!price.isFinite() || price <= 0.0) return 0.0
        val upper = symbol.uppercase(Locale.US)
        val decimals = when {
            upper.endsWith("/JPY") -> 3
            upper.startsWith("EUR/") || upper.startsWith("GBP/") || upper.startsWith("AUD/") ||
                upper.startsWith("NZD/") || upper.startsWith("USD/CAD") || upper.startsWith("USD/CHF") -> 5
            upper == "XAU/USD" || upper == "WTI/USD" || upper == "US30" || upper == "NAS100" || upper == "SPX500" -> 2
            upper == "XAG/USD" -> 3
            abs(price) >= 100.0 -> 2
            abs(price) >= 1.0 -> 4
            abs(price) >= 0.01 -> 5
            else -> 7
        }
        val factor = 10.0.pow(decimals)
        return round(price * factor) / factor
    }

    fun roundAmount(amount: Double, isLotUnit: Boolean): Double {
        if (!amount.isFinite() || amount <= 0.0) return 0.0
        if (isLotUnit) {
            val lots = round(amount * 100.0) / 100.0
            return lots.coerceAtLeast(0.01)
        }
        val decimals = when {
            amount >= 100.0 -> 2
            amount >= 1.0 -> 3
            amount >= 0.01 -> 4
            else -> 5
        }
        val factor = 10.0.pow(decimals)
        return round(amount * factor) / factor
    }

    /**
     * Floors an order quantity down to valid precision so margin sizing NEVER rounds UP past available balance.
     * Uses `+ 1e-9` epsilon so exact IEEE-754 decimals (e.g., `0.05`) never under-floor to `0.04`.
     */
    fun floorAmount(amount: Double, isLotUnit: Boolean): Double {
        if (!amount.isFinite() || amount <= 0.0) return 0.0
        if (isLotUnit) {
            return (floor(amount * 100.0 + 1e-9) / 100.0).coerceAtLeast(0.0)
        }
        val decimals = when {
            amount >= 100.0 -> 2
            amount >= 1.0 -> 3
            amount >= 0.01 -> 4
            else -> 5
        }
        val factor = 10.0.pow(decimals)
        return (floor(amount * factor + 1e-9) / factor).coerceAtLeast(0.0)
    }

    fun formatUsdt(value: Double, signed: Boolean = false): String {
        if (!value.isFinite()) return "--"
        val absFmt = DecimalFormat("#,##0.00", usSymbols).format(abs(value))
        return when {
            signed && value > 0.0001 -> "+$absFmt"
            value < -0.0001 -> "-$absFmt"
            else -> absFmt
        }
    }

    fun formatCompactUsd(value: Double): String {
        if (!value.isFinite()) return "0.00"
        val a = abs(value)
        return when {
            a >= 1_000_000_000.0 -> String.format(Locale.US, "%.2fB", value / 1_000_000_000.0)
            a >= 1_000_000.0 -> String.format(Locale.US, "%.2fM", value / 1_000_000.0)
            a >= 1_000.0 -> String.format(Locale.US, "%.1fK", value / 1_000.0)
            else -> String.format(Locale.US, "%.2f", value)
        }
    }

    fun formatAmount(amount: Double, isLotUnit: Boolean): String {
        if (!amount.isFinite()) return "0"
        return if (isLotUnit) {
            String.format(Locale.US, "%.2f", amount)
        } else {
            when {
                abs(amount) >= 100.0 -> String.format(Locale.US, "%.2f", amount)
                abs(amount) >= 1.0 -> String.format(Locale.US, "%.3f", amount)
                else -> String.format(Locale.US, "%.5f", amount)
            }
        }
    }

    /**
     * Exact PIP unit size per trading playbook conventions:
     * - Gold (`XAU/USD`): 1.0 price = 10 PIPs (`pipSize = 0.1`, 0.01 lot × 10 PIPs = $1)
     * - Silver (`XAG/USD`) & WTI (`WTI/USD`): `pipSize = 0.01`
     * - JPY Forex crosses (`USD/JPY`, `EUR/JPY`, `GBP/JPY`): `pipSize = 0.01`
     * - Standard Forex majors (`EUR/USD`, `GBP/USD`, `AUD/USD`, `USD/CAD`, `USD/CHF`, `NZD/USD`): `pipSize = 0.0001`
     * - US Indices (`US30`, `NAS100`, `SPX500`) & Crypto CFDs: `pipSize = 1.0`
     */
    fun pipSizeFor(symbol: String): Double {
        val upper = symbol.trim().uppercase(Locale.US)
        return when {
            upper == "XAU/USD" || upper.startsWith("XAUUSD") -> 0.1
            upper == "XAG/USD" || upper.startsWith("XAGUSD") || upper == "WTI/USD" -> 0.01
            upper.endsWith("/JPY") || (upper.length >= 6 && upper.endsWith("JPY")) -> 0.01
            upper.startsWith("EUR/") || upper.startsWith("GBP/") || upper.startsWith("AUD/") ||
                upper.startsWith("NZD/") || upper.startsWith("USD/CAD") || upper.startsWith("USD/CHF") -> 0.0001
            upper == "US30" || upper == "NAS100" || upper == "SPX500" -> 1.0
            else -> 0.1
        }
    }

    fun priceDeltaToPips(symbol: String, priceDelta: Double): Double {
        if (!priceDelta.isFinite()) return 0.0
        val pip = pipSizeFor(symbol)
        if (!pip.isFinite() || pip <= 0.0) return 0.0
        val raw = priceDelta / pip
        return if (raw.isFinite()) round(raw * 10.0) / 10.0 else 0.0
    }

    fun formatPips(pips: Double, signed: Boolean = true): String {
        if (!pips.isFinite()) return "-- PIP"
        val rounded = round(pips * 10.0) / 10.0
        val absStr = if (abs(rounded - round(rounded)) < 0.05) {
            String.format(Locale.US, "%.0f", abs(rounded))
        } else {
            String.format(Locale.US, "%.1f", abs(rounded))
        }
        return when {
            signed && rounded > 0.05 -> "+$absStr PIP"
            rounded < -0.05 -> "-$absStr PIP"
            else -> "0 PIP"
        }
    }
}
