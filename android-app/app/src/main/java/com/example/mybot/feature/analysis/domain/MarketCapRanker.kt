package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.contracts.TradeRecommendation
import java.util.Locale
import kotlin.math.round

/**
 * Single Source of Truth (SSOT) for Market-Cap Tier classification, stablecoin exclusion,
 * and composite Auto-Trading candidate ranking across Crypto and MetaTrader 5.
 */
object MarketCapRanker {

    val CRYPTO_MEGA_CAP_COINS: Set<String> = linkedSetOf("BTC", "ETH", "BNB")

    val CRYPTO_LARGE_CAP_COINS: Set<String> = linkedSetOf(
        "SOL", "XRP", "ADA", "DOGE", "TRX", "AVAX", "LINK", "DOT",
        "LTC", "BCH", "SUI", "TON", "UNI", "NEAR", "AAVE"
    )

    val MT5_TIER1_SYMBOLS: Set<String> = linkedSetOf(
        "XAU", "EUR", "GBP", "JPY",
        "XAU/USD", "EUR/USD", "GBP/USD", "USD/JPY"
    )

    val MT5_TIER2_SYMBOLS: Set<String> = linkedSetOf(
        "US30", "NAS100", "SPX500", "WTI", "XAG", "AUD", "CAD", "CHF", "NZD",
        "WTI/USD", "XAG/USD", "AUD/USD", "USD/CAD", "USD/CHF", "NZD/USD",
        "EUR/JPY", "GBP/JPY"
    )

    private val TIER1_MEGA_CAP_BASES: Set<String> = CRYPTO_MEGA_CAP_COINS + setOf(
        "XAU", "EUR", "GBP", "JPY"
    )

    private val TIER2_LARGE_CAP_BASES: Set<String> = CRYPTO_LARGE_CAP_COINS + setOf(
        "US30", "NAS100", "SPX500", "WTI", "XAG", "AUD", "CAD", "CHF", "NZD"
    )

    private val MT5_NON_STABLE_SYMBOLS: Set<String> = setOf(
        "EUR/USD", "GBP/USD", "AUD/USD", "NZD/USD",
        "USD/JPY", "USD/CAD", "USD/CHF", "EUR/JPY", "GBP/JPY",
        "XAU/USD", "XAG/USD", "WTI/USD",
        "US30", "NAS100", "SPX500", "WTI", "XAU", "XAG",
        "EURUSD", "GBPUSD", "AUDUSD", "NZDUSD",
        "USDJPY", "USDCAD", "USDCHF", "EURJPY", "GBPJPY",
        "XAUUSD", "XAGUSD", "WTIUSD"
    )

    private val MT5_USD_BASE_QUOTES: Set<String> = setOf(
        "JPY", "CAD", "CHF", "CNH", "SGD", "HKD", "MXN", "ZAR", "NOK", "SEK"
    )

    private val USD_STABLECOIN_BASES: Set<String> = linkedSetOf(
        "USDT", "USDC", "FDUSD", "TUSD", "BUSD", "DAI",
        "USDS", "USDP", "USDE", "USD1", "BFUSD", "RLUSD", "XUSD"
    )

    private val FIAT_PEGGED_BASES: Set<String> = linkedSetOf(
        "EURI", "EUR", "AEUR", "GBP", "AUD"
    )

    val STABLECOIN_BASES: Set<String> = USD_STABLECOIN_BASES + FIAT_PEGGED_BASES

    private val SECONDARY_WATCH_COINS: List<String> = listOf(
        "PAXG", "SHIB", "APT", "PEPE", "ICP", "ARB", "FET", "OP", "FIL",
        "INJ", "STX", "ATOM", "IMX", "WLD", "TIA", "RENDER", "TRUMP",
        "BONK", "WIF", "ONDO", "ENA", "PENDLE", "TAO", "ORDI", "JUP",
        "SEI", "S", "EUR", "USDC", "FDUSD"
    )

    val PRIORITY_COINS: List<String> = buildList {
        val seen = LinkedHashSet<String>()
        val source = listOf("USDT") + CRYPTO_MEGA_CAP_COINS + CRYPTO_LARGE_CAP_COINS + SECONDARY_WATCH_COINS
        for (coin in source) {
            if (seen.add(coin)) add(coin)
        }
    }

    private const val MID_CAP_MIN_VOLUME_USDT = 20_000_000.0

    private const val LABEL_TIER_1 = "Tier 1 (Mega-Cap)"
    private const val LABEL_TIER_2 = "Tier 2 (Large-Cap)"
    private const val LABEL_TIER_3 = "Tier 3 (Mid-Cap)"
    private const val LABEL_TIER_4 = "Tier 4 (Altcoin)"
    private const val LABEL_STABLECOIN = "Stablecoin (Excluded)"

    fun extractBaseCoin(symbol: String): String {
        val raw = symbol.trim().uppercase(Locale.US)
        if (raw.isEmpty()) return ""
        val clean = raw.substringBefore(":").trim()
        if ("/" in clean) {
            val parts = clean.split("/", limit = 2)
            val left = parts[0].trim()
            val right = parts[1].trim()
            if (left == "USD" && right in MT5_USD_BASE_QUOTES) return right
            return left
        }
        if (clean.endsWith("USDT") && clean.length > 4) {
            return clean.substring(0, clean.length - 4).trim()
        }
        if (clean.startsWith("USD") && clean.length == 6 && clean.substring(3) in MT5_USD_BASE_QUOTES) {
            return clean.substring(3)
        }
        if (clean.endsWith("USD") && clean.length == 6 && clean.substring(0, 3) !in USD_STABLECOIN_BASES) {
            return clean.substring(0, 3)
        }
        return clean
    }

    fun isStablecoin(symbol: String): Boolean {
        val raw = symbol.trim().uppercase(Locale.US)
        if (raw.isEmpty()) return false
        val clean = raw.substringBefore(":").trim()
        if (clean in MT5_NON_STABLE_SYMBOLS) return false
        if ("/" in clean) {
            val parts = clean.split("/", limit = 2)
            val left = parts[0].trim()
            val right = parts[1].trim()
            // MT5 USD-quoted instruments (EUR/USD, GBP/USD, AUD/USD, XAU/USD, ...) are NOT stablecoins
            if (right == "USD" && left !in USD_STABLECOIN_BASES) return false
            // MT5 USD-base FX pairs (USD/JPY, USD/CAD, USD/CHF, ...) are NOT stablecoins
            if (left == "USD" && right !in USD_STABLECOIN_BASES) return false
            // MT5 JPY crosses (EUR/JPY, GBP/JPY, ...) are NOT stablecoins
            if (right == "JPY" && left !in USD_STABLECOIN_BASES) return false
            return left.isNotEmpty() && left in STABLECOIN_BASES
        }
        val base = extractBaseCoin(clean)
        return base.isNotEmpty() && base in STABLECOIN_BASES
    }

    fun classifyTier(symbol: String, volumeUsdt: Double = 0.0): Pair<Int, String> {
        val base = extractBaseCoin(symbol)
        if (base in TIER1_MEGA_CAP_BASES) return 1 to LABEL_TIER_1
        if (base in TIER2_LARGE_CAP_BASES) return 2 to LABEL_TIER_2
        val vol = if (volumeUsdt.isFinite()) volumeUsdt else 0.0
        if (vol >= MID_CAP_MIN_VOLUME_USDT) return 3 to LABEL_TIER_3
        return 4 to LABEL_TIER_4
    }

    fun rankAutoScore(rec: TradeRecommendation): Double {
        if (rec.symbol.isBlank() || isStablecoin(rec.symbol)) return 0.0
        val (tier, _) = classifyTier(rec.symbol, rec.volumeUsdt)
        val tierBonus = when (tier) {
            1 -> 10.0
            2 -> 5.0
            3 -> 1.5
            else -> 0.0
        }
        val vol = rec.volumeUsdt
        val liqAdjust = if (!rec.isLotUnit && vol.isFinite() && vol > 0.0) {
            when {
                vol >= 500_000_000.0 -> 3.5
                vol >= 150_000_000.0 -> 2.0
                vol >= 50_000_000.0 -> 1.0
                vol < 10_000_000.0 -> -10.0
                else -> 0.0
            }
        } else {
            0.0
        }
        val baseQuality = (rec.winProbability.toDouble() * 0.70) + (rec.confluenceScore.toDouble() * 0.30)
        return round((baseQuality + tierBonus + liqAdjust).coerceAtLeast(0.0) * 100.0) / 100.0
    }

    fun attachRank(rec: TradeRecommendation): TradeRecommendation {
        if (rec.symbol.isBlank()) return rec
        if (isStablecoin(rec.symbol)) {
            return rec.copy(
                capTier = 4,
                capTierLabel = LABEL_STABLECOIN,
                autoRankScore = 0.0
            )
        }
        val (tier, label) = classifyTier(rec.symbol, rec.volumeUsdt)
        val score = rankAutoScore(rec)
        return rec.copy(
            capTier = tier,
            capTierLabel = label,
            autoRankScore = score
        )
    }
}
