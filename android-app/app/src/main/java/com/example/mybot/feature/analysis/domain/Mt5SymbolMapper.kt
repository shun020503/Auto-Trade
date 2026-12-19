package com.example.mybot.feature.analysis.domain

import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.UnitEconomics
import java.util.Locale

data class Mt5ContractSpec(
    val canonical: String,
    val contractSize: Double,
    val priceDecimals: Int,
    val seedPrice: Double,
    val assetClass: String,
    val tvSymbol: String
)

/**
 * Single Source of Truth (SSOT) for MetaTrader 5 contract specifications, symbol alias
 * normalization, unit economics (Lot -> USD value/point & notional margin), and TradingView mapping.
 */
object Mt5SymbolMapper {

    val DEFAULT_SYMBOLS: List<String> = listOf(
        // Metals & Commodities
        "XAU/USD",
        "XAG/USD",
        "WTI/USD",
        // Major Forex & Crosses
        "EUR/USD",
        "GBP/USD",
        "USD/JPY",
        "AUD/USD",
        "USD/CAD",
        "USD/CHF",
        "NZD/USD",
        "EUR/JPY",
        "GBP/JPY",
        // US Indices
        "US30",
        "NAS100",
        "SPX500",
        // Crypto CFDs
        "BTC/USD",
        "ETH/USD",
        "SOL/USD",
        "BNB/USD"
    )

    private val CONTRACT_SPECS: Map<String, Mt5ContractSpec> = linkedMapOf(
        "XAU/USD" to Mt5ContractSpec("XAU/USD", 100.0, 2, 2918.50, "METALS", "OANDA:XAUUSD"),
        "XAG/USD" to Mt5ContractSpec("XAG/USD", 5000.0, 3, 32.450, "METALS", "OANDA:XAGUSD"),
        "WTI/USD" to Mt5ContractSpec("WTI/USD", 1000.0, 2, 69.85, "COMMODITIES", "TVC:USOIL"),
        "EUR/USD" to Mt5ContractSpec("EUR/USD", 100000.0, 5, 1.08420, "FOREX", "FX:EURUSD"),
        "GBP/USD" to Mt5ContractSpec("GBP/USD", 100000.0, 5, 1.29350, "FOREX", "FX:GBPUSD"),
        "USD/JPY" to Mt5ContractSpec("USD/JPY", 100000.0, 3, 149.420, "FOREX", "FX:USDJPY"),
        "AUD/USD" to Mt5ContractSpec("AUD/USD", 100000.0, 5, 0.63180, "FOREX", "FX:AUDUSD"),
        "USD/CAD" to Mt5ContractSpec("USD/CAD", 100000.0, 5, 1.43450, "FOREX", "FX:USDCAD"),
        "USD/CHF" to Mt5ContractSpec("USD/CHF", 100000.0, 5, 0.88190, "FOREX", "FX:USDCHF"),
        "NZD/USD" to Mt5ContractSpec("NZD/USD", 100000.0, 5, 0.57420, "FOREX", "FX:NZDUSD"),
        "EUR/JPY" to Mt5ContractSpec("EUR/JPY", 100000.0, 3, 162.010, "FOREX", "FX:EURJPY"),
        "GBP/JPY" to Mt5ContractSpec("GBP/JPY", 100000.0, 3, 193.250, "FOREX", "FX:GBPJPY"),
        "US30" to Mt5ContractSpec("US30", 1.0, 2, 42850.00, "INDICES", "TVC:DJI"),
        "NAS100" to Mt5ContractSpec("NAS100", 1.0, 2, 20180.00, "INDICES", "NASDAQ:NDX"),
        "SPX500" to Mt5ContractSpec("SPX500", 1.0, 2, 5765.00, "INDICES", "TVC:SPX"),
        "BTC/USD" to Mt5ContractSpec("BTC/USD", 1.0, 2, 86500.00, "CRYPTO_CFD", "COINBASE:BTCUSD"),
        "ETH/USD" to Mt5ContractSpec("ETH/USD", 1.0, 2, 2150.00, "CRYPTO_CFD", "COINBASE:ETHUSD"),
        "SOL/USD" to Mt5ContractSpec("SOL/USD", 1.0, 2, 138.50, "CRYPTO_CFD", "COINBASE:SOLUSD"),
        "BNB/USD" to Mt5ContractSpec("BNB/USD", 1.0, 2, 615.00, "CRYPTO_CFD", "BINANCE:BNBUSDT")
    )

    private val BROKER_ALIASES: Map<String, List<String>> = mapOf(
        "XAU/USD" to listOf("XAUUSD", "GOLD", "XAUUSDm", "XAUUSDc", "XAUUSD.pro", "XAUUSD.raw", "GOLDm"),
        "XAG/USD" to listOf("XAGUSD", "SILVER", "XAGUSDm", "XAGUSDc", "XAGUSD.pro", "SILVERm"),
        "WTI/USD" to listOf("WTIUSD", "USOIL", "XTIUSD", "USOILm", "USOILc", "XTIUSDm", "CL", "WTI"),
        "EUR/USD" to listOf("EURUSD", "EURUSDm", "EURUSDc", "EURUSD.pro", "EURUSD.raw"),
        "GBP/USD" to listOf("GBPUSD", "GBPUSDm", "GBPUSDc", "GBPUSD.pro", "GBPUSD.raw"),
        "USD/JPY" to listOf("USDJPY", "USDJPYm", "USDJPYc", "USDJPY.pro", "USDJPY.raw"),
        "AUD/USD" to listOf("AUDUSD", "AUDUSDm", "AUDUSDc", "AUDUSD.pro"),
        "USD/CAD" to listOf("USDCAD", "USDCADm", "USDCADc", "USDCAD.pro"),
        "USD/CHF" to listOf("USDCHF", "USDCHFm", "USDCHFc", "USDCHF.pro"),
        "NZD/USD" to listOf("NZDUSD", "NZDUSDm", "NZDUSDc", "NZDUSD.pro"),
        "EUR/JPY" to listOf("EURJPY", "EURJPYm", "EURJPYc", "EURJPY.pro"),
        "GBP/JPY" to listOf("GBPJPY", "GBPJPYm", "GBPJPYc", "GBPJPY.pro"),
        "US30" to listOf("US30", "US30m", "US30c", "DJ30", "DJI", "WS30", "WallStreet30", "US30.cash", "US30.pro"),
        "NAS100" to listOf("NAS100", "USTEC", "USTECm", "USTECc", "NAS100m", "NDX100", "NDX", "US100", "US100.cash"),
        "SPX500" to listOf("SPX500", "US500", "US500m", "US500c", "SP500", "SPX", "SPX500m", "US500.cash"),
        "BTC/USD" to listOf("BTCUSD", "BTCUSDm", "BTCUSDc", "BTCUSD.pro", "BITCOIN"),
        "ETH/USD" to listOf("ETHUSD", "ETHUSDm", "ETHUSDc", "ETHUSD.pro"),
        "SOL/USD" to listOf("SOLUSD", "SOLUSDm", "SOLUSDc"),
        "BNB/USD" to listOf("BNBUSD", "BNBUSDm", "BNBUSDc")
    )

    private val BROKER_SUFFIXES: List<String> = listOf(
        ".pro", ".raw", ".ecn", ".std", ".cash", ".spot",
        ".a", ".b", ".c", "_i", "m", "c", "#", "+"
    )

    private fun stripBrokerSuffix(rawSym: String): String {
        val trimmed = rawSym.trim()
        if (trimmed.isEmpty()) return ""
        val upperNoSlash = trimmed.uppercase(Locale.US).replace("/", "")
        val lower = trimmed.lowercase(Locale.US)
        for (sfx in BROKER_SUFFIXES) {
            if (upperNoSlash.length > sfx.length + 2 && lower.endsWith(sfx)) {
                return trimmed.substring(0, trimmed.length - sfx.length)
                    .uppercase(Locale.US)
                    .replace("/", "")
            }
        }
        return upperNoSlash
    }

    fun isKnownMt5Symbol(symbol: String): Boolean {
        val canonical = normalizeCanonical(symbol)
        return canonical in CONTRACT_SPECS
    }

    fun normalizeCanonical(raw: String): String {
        val cleaned = raw.trim().substringBefore(":").uppercase(Locale.US)
        if (cleaned.isEmpty()) return "XAU/USD"
        if (cleaned in CONTRACT_SPECS) return cleaned

        if ("/" in cleaned) {
            val parts = cleaned.split("/", limit = 2)
            val base = parts[0].trim()
            val quote = parts[1].trim()
            if (base == "US30" || base == "NAS100" || base == "SPX500") return base
            if (quote == "USDT" && "$base/USD" in CONTRACT_SPECS) return "$base/USD"
            if ("$base/$quote" in CONTRACT_SPECS) return "$base/$quote"
        }

        val stripped = stripBrokerSuffix(cleaned)
        for ((canonical, aliases) in BROKER_ALIASES) {
            if (canonical.replace("/", "") == stripped) return canonical
            for (alias in aliases) {
                if (alias.uppercase(Locale.US) == cleaned || stripBrokerSuffix(alias) == stripped) {
                    return canonical
                }
            }
        }

        if ("/" !in cleaned && cleaned.length == 6) {
            val candidate = "${cleaned.substring(0, 3)}/${cleaned.substring(3)}"
            if (candidate in CONTRACT_SPECS) return candidate
        }
        return cleaned
    }

    fun getContractSpec(symbol: String): Mt5ContractSpec {
        val canonical = normalizeCanonical(symbol)
        CONTRACT_SPECS[canonical]?.let { return it }
        return Mt5ContractSpec(
            canonical = canonical,
            contractSize = 100.0,
            priceDecimals = 2,
            seedPrice = 100.0,
            assetClass = "FOREX",
            tvSymbol = "OANDA:${canonical.replace("/", "")}"
        )
    }

    fun computeMt5UnitEconomics(
        symbol: String,
        refPrice: Double,
        usdJpyRate: Double = 152.0
    ): UnitEconomics {
        val canonical = normalizeCanonical(symbol)
        val spec = getContractSpec(canonical)
        val contractSize = if (spec.contractSize.isFinite() && spec.contractSize > 0.0) spec.contractSize else 1.0
        val seedPrice = if (spec.seedPrice.isFinite() && spec.seedPrice > 0.0) spec.seedPrice else 100.0
        val effPrice = (if (refPrice.isFinite() && refPrice > 0.0) refPrice else seedPrice).coerceAtLeast(1e-8)

        val quoteCcy = if ("/" in canonical) canonical.substringAfter("/") else "USD"
        val valuePerPoint: Double
        val marginPerUnit: Double

        when {
            quoteCcy == "USD" -> {
                valuePerPoint = contractSize
                marginPerUnit = contractSize * effPrice
            }
            canonical.startsWith("USD/") -> {
                marginPerUnit = contractSize
                valuePerPoint = contractSize / effPrice
            }
            quoteCcy == "JPY" -> {
                val jpyRate = if (usdJpyRate.isFinite() && usdJpyRate > 0.0) usdJpyRate else 152.0
                valuePerPoint = contractSize / jpyRate
                marginPerUnit = (contractSize * effPrice) / jpyRate
            }
            else -> {
                valuePerPoint = contractSize
                marginPerUnit = contractSize * effPrice
            }
        }

        return UnitEconomics(
            contractSize = contractSize,
            valuePerPoint = valuePerPoint,
            marginPerUnit = marginPerUnit,
            quoteCurrency = "USD",
            isLotUnit = true
        )
    }

    fun resolveUnitEconomics(
        symbol: String,
        refPrice: Double,
        platform: TradingPlatform
    ): UnitEconomics {
        if (platform.isMt5) {
            return computeMt5UnitEconomics(symbol, refPrice)
        }
        val effPrice = if (refPrice.isFinite() && refPrice > 0.0) refPrice else 0.0
        return UnitEconomics(
            contractSize = 1.0,
            valuePerPoint = 1.0,
            marginPerUnit = effPrice,
            quoteCurrency = platform.quoteCurrency,
            isLotUnit = false
        )
    }

    fun toTradingViewSymbol(
        symbol: String,
        platform: TradingPlatform,
        marketMode: MarketMode = MarketMode.SPOT
    ): String {
        if (platform.isMt5) {
            val canonical = normalizeCanonical(symbol)
            return getContractSpec(canonical).tvSymbol
        }
        val clean = symbol.ifBlank { platform.defaultSymbol }
            .substringBefore(":")
            .replace("/", "")
            .trim()
            .uppercase(Locale.US)
            .removeSuffix(".P")
        val prefix = when (platform) {
            TradingPlatform.BINANCE -> "BINANCE"
            TradingPlatform.BYBIT -> "BYBIT"
            TradingPlatform.OKX -> "OKX"
            TradingPlatform.BITGET -> "BITGET"
            TradingPlatform.MT5 -> "OANDA"
        }
        val suffix = if (marketMode == MarketMode.FUTURES) ".P" else ""
        return "$prefix:$clean$suffix"
    }
}
