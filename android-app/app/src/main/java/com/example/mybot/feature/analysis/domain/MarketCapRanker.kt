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

    /**
     * Equities, TradFi stocks/ETFs, indices, metals/commodities, tokenized gold/silver, and
     * composite index perps strictly excluded from Binance pure-crypto trading lists.
     * NEVER applied to MetaTrader 5 (where XAU/USD, XAG/USD, US30, NAS100, SPX500, WTI/USD are primary).
     */
    val BINANCE_NON_CRYPTO_STOCK_OR_INDEX_BASES: Set<String> = linkedSetOf(
        // Equities & TradFi Stocks / ETFs
        "TSLA", "NVDA", "AAPL", "AMZN", "MSFT", "GOOGL", "GOOG", "META", "NFLX",
        "COIN", "MSTR", "INTC", "AMD", "PLTR", "HOOD", "CRCL", "BABA", "DIS",
        "PYPL", "UBER", "SQ", "XYZ", "SPY", "QQQ", "GME", "AMC", "MARA", "RIOT",
        "CLSK", "ARM", "AVGO", "TSM", "ORCL", "CRM", "JPM", "GS", "V", "MA",
        "WMT", "COST", "KO", "PEP", "MCD", "NKE", "SBUX", "BA", "GE", "F", "GM",
        "RIVN", "LCID", "NIO", "XPEV", "LI", "SNAP", "ROKU", "SHOP", "SPOT",
        "SNOW", "NET", "CRWD", "PANW", "MU", "QCOM", "TXN", "ASML", "SMCI",
        "DELL", "HPE", "IBM", "CSCO", "ADBE", "INTU", "NOW", "WDAY", "TEAM",
        "ZM", "DOCU", "TWLO", "OKTA", "DDOG", "MDB", "U", "RBLX", "ABNB",
        "BKNG", "EXPE", "DAL", "UAL", "AAL", "CCL", "RCL", "XOM", "CVX", "OXY",
        "SLB", "JNJ", "PFE", "MRNA", "UNH", "LLY", "NVO", "ABBV", "MRK", "BMY",
        "AMGN", "GILD",
        // TradFi Indices, Commodities, Metals & Tokenized Gold/Silver
        "SPX", "SPX500", "NDX", "NAS100", "US30", "DJI", "USTEC", "US500", "US100",
        "RUT", "VIX", "DXY", "XAU", "XAG", "XPT", "XPD", "PAXG", "XAUT",
        "WTI", "USOIL", "UKOIL", "BRENT", "NGAS", "COPPER", "HG",
        // Composite Binance Index Perps
        "BTCDOM", "DEFI", "FOOTBALL", "BLUEBIRD", "ALL"
    )

    private val LEVERAGED_TOKEN_UNDERLYINGS: Set<String> = setOf(
        "BTC", "ETH", "BNB", "SOL", "XRP", "ADA", "DOGE", "LINK", "DOT", "LTC",
        "TRX", "UNI", "AAVE", "SUI", "AVAX", "EOS", "BCH", "SUSHI", "FIL",
        "1INCH", "YFI", "XLM"
    )

    private val LEVERAGED_TOKEN_SUFFIXES: List<String> = listOf("UP", "DOWN", "BULL", "BEAR")
    private val STOCK_STYLE_SUFFIX_REGEX = Regex("""(\.US|[-_]STOCK|STOCK)$""")

    private val SECONDARY_WATCH_COINS: List<String> = listOf(
        "SHIB", "APT", "PEPE", "ICP", "ARB", "FET", "OP", "FIL",
        "INJ", "STX", "ATOM", "IMX", "WLD", "TIA", "RENDER", "TRUMP",
        "BONK", "WIF", "ONDO", "ENA", "PENDLE", "TAO", "ORDI", "JUP",
        "SEI", "S", "ETC", "HBAR", "VET", "ALGO", "XLM", "POL", "MATIC",
        "LDO", "MKR", "RUNE", "GRT", "FTM", "EUR", "USDC", "FDUSD"
    )

    val PRIORITY_COINS: List<String> = buildList {
        val seen = LinkedHashSet<String>()
        val source = listOf("USDT") + CRYPTO_MEGA_CAP_COINS + CRYPTO_LARGE_CAP_COINS + SECONDARY_WATCH_COINS
        for (coin in source) {
            if (seen.add(coin)) add(coin)
        }
    }

    val PRIORITY_CRYPTO_COINS: Set<String> = linkedSetOf<String>().apply {
        addAll(CRYPTO_MEGA_CAP_COINS)
        addAll(CRYPTO_LARGE_CAP_COINS)
        for (coin in SECONDARY_WATCH_COINS) {
            if (coin !in STABLECOIN_BASES) add(coin)
        }
    }

    fun isPriorityCryptoCoin(symbol: String): Boolean {
        val base = extractBaseCoin(symbol)
        if (base.isEmpty()) return false
        if (base in PRIORITY_CRYPTO_COINS) return true
        val unprefixed = when {
            base.startsWith("10000") && base.length > 5 -> base.drop(5)
            base.startsWith("1000") && base.length > 4 -> base.drop(4)
            base.startsWith("1M") && base.length > 2 -> base.drop(2)
            else -> ""
        }
        return unprefixed.isNotEmpty() && unprefixed in PRIORITY_CRYPTO_COINS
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

    /**
     * Returns `true` if [symbol] represents a non-crypto equity/stock, TradFi index, tokenized
     * commodity/metal (`PAXG`, `XAU`, `XAG`, `WTI`, ...), composite index perp (`BTCDOM`, `DEFI`),
     * or leveraged token (`BTCUP`, `ETHBEAR`).
     *
     * Must ONLY be applied on crypto exchanges (e.g. Binance) and NEVER on MetaTrader 5.
     */
    fun isNonCryptoStockOrIndex(symbol: String): Boolean {
        val raw = symbol.trim().uppercase(Locale.US)
        if (raw.isEmpty()) return false
        val clean = raw.substringBefore(":").trim()
        val base = when {
            "/" in clean -> clean.substringBefore("/").trim()
            clean.endsWith("USDT") && clean.length > 4 -> clean.dropLast(4).trim()
            clean.endsWith("USDC") && clean.length > 4 -> clean.dropLast(4).trim()
            clean.endsWith("FDUSD") && clean.length > 5 -> clean.dropLast(5).trim()
            clean.endsWith("BUSD") && clean.length > 4 -> clean.dropLast(4).trim()
            else -> extractBaseCoin(clean)
        }
        if (base.isEmpty()) return false
        if (base in BINANCE_NON_CRYPTO_STOCK_OR_INDEX_BASES) return true
        if (STOCK_STYLE_SUFFIX_REGEX.containsMatchIn(base)) return true

        val unprefixed = when {
            base.startsWith("10000") && base.length > 5 -> base.drop(5)
            base.startsWith("1000") && base.length > 4 -> base.drop(4)
            base.startsWith("1M") && base.length > 2 -> base.drop(2)
            else -> ""
        }
        if (unprefixed.isNotEmpty() && unprefixed in BINANCE_NON_CRYPTO_STOCK_OR_INDEX_BASES) {
            return true
        }

        for (suffix in LEVERAGED_TOKEN_SUFFIXES) {
            if (base.endsWith(suffix) && base.length > suffix.length) {
                val underlying = base.dropLast(suffix.length)
                if (underlying in LEVERAGED_TOKEN_UNDERLYINGS) return true
            }
        }
        return false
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
        val isKnownPriority = rec.isLotUnit || isPriorityCryptoCoin(rec.symbol)
        val tierBonus = when (tier) {
            1 -> 14.0
            2 -> 9.0
            3 -> if (isKnownPriority) 4.0 else -3.0
            else -> if (isKnownPriority) 0.0 else -6.0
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
        val raw = baseQuality + tierBonus + liqAdjust
        if (!raw.isFinite()) return 0.0
        return round(raw.coerceAtLeast(0.0) * 100.0) / 100.0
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
