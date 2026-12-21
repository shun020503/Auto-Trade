package com.example.mybot.feature.analysis.data

import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.Mt5ConvertedOpenTime
import com.example.mybot.core.contracts.MultiTimeframeAnalysis
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TrailingStopDecision
import com.example.mybot.core.contracts.UnitEconomics
import com.example.mybot.feature.analysis.domain.AdvisorNarrativeGenerator
import com.example.mybot.feature.analysis.domain.IndicatorCalculator
import com.example.mybot.feature.analysis.domain.MarketCapRanker
import com.example.mybot.feature.analysis.domain.Mt5SymbolMapper
import com.example.mybot.feature.analysis.domain.Mt5TimeConverter
import com.example.mybot.feature.analysis.domain.MultiTimeframeAnalyzer
import com.example.mybot.feature.analysis.domain.PlaybookPriceActionAnalyzer
import com.example.mybot.feature.analysis.domain.QuantitativeSignalScorer
import com.example.mybot.feature.analysis.domain.StructureTrailingStopEngine
import com.example.mybot.feature.analysis.domain.TradePlanBuilder
import com.example.mybot.feature.analysis.domain.VolumeFlowAnalyzer
import java.util.Locale

/**
 * Pure-Kotlin [AnalysisEnginePort] implementation wrapping the audited v3.4 Quant 5-Pillar
 * 100.0-point scorer, Closed-Bar 3-Candle FVG & Layer-8 ICT analyzer, monotonic Trade Plan builder,
 * and Vietnamese AI Quant Advisor narrative generator.
 */
class DefaultAnalysisEngine : AnalysisEnginePort {

    override val mt5DefaultSymbols: List<String> = Mt5SymbolMapper.DEFAULT_SYMBOLS

    override val priorityCryptoCoins: List<String> = MarketCapRanker.PRIORITY_COINS

    override fun enrichCandles(candles: List<Candle>): List<Candle> =
        IndicatorCalculator.enrich(candles)

    override fun analyzeCandles(
        symbol: String,
        timeframe: String,
        candles: List<Candle>,
        livePrice: Double,
        balanceUsd: Double,
        leverage: Int,
        marketMode: MarketMode,
        limits: MarketLimits,
        quoteCurrency: String,
        riskPerTrade: Double,
        maxExposure: Double,
        ticker: MarketPairTicker?
    ): TradeRecommendation {
        val enriched = if (candles.isNotEmpty() && !candles.last().ema21.isFinite()) {
            IndicatorCalculator.enrich(candles)
        } else {
            candles
        }
        val effectivePrice = when {
            livePrice.isFinite() && livePrice > 0.0 -> livePrice
            enriched.isNotEmpty() && enriched.last().close.isFinite() && enriched.last().close > 0.0 ->
                enriched.last().close
            else -> 1.0
        }
        val snap = QuantitativeSignalScorer.extractSnapshot(enriched, effectivePrice)
        val scored = QuantitativeSignalScorer.evaluate(snap, symbol, marketMode, leverage)
        val rawRec = TradePlanBuilder.buildPlan(
            symbol = symbol,
            timeframe = timeframe,
            snap = snap,
            signal = scored,
            balanceUsd = balanceUsd,
            leverage = leverage,
            marketMode = marketMode,
            limits = limits,
            quoteCurrency = quoteCurrency,
            riskPerTrade = riskPerTrade,
            maxExposure = maxExposure
        )
        val resolvedQuoteVol = ticker?.volumeUsdt ?: 0.0
        val volumeFlow = VolumeFlowAnalyzer.analyze(
            symbol = symbol,
            candles = enriched,
            snap = snap,
            quoteVolume24hUsd = resolvedQuoteVol,
            isLotUnit = limits.isLotUnit
        )
        val playbook = PlaybookPriceActionAnalyzer.analyze(
            timeframe = timeframe,
            candles = enriched,
            snap = snap
        )
        val generatedAtMs = System.currentTimeMillis()
        val withTicker = if (ticker == null) {
            rawRec.copy(
                volumeFlow = volumeFlow,
                playbook = playbook,
                generatedAtMs = generatedAtMs
            )
        } else {
            rawRec.copy(
                change24h = ticker.change24h,
                volumeUsdt = ticker.volumeUsdt,
                capTier = if (rawRec.capTier == 4 && ticker.capTier < 4) ticker.capTier else rawRec.capTier,
                capTierLabel = if (rawRec.capTier == 4 && ticker.capTier < 4) ticker.capTierLabel else rawRec.capTierLabel,
                volumeFlow = volumeFlow,
                playbook = playbook,
                generatedAtMs = generatedAtMs
            )
        }
        return MarketCapRanker.attachRank(withTicker)
    }

    override fun generateNarrative(
        rec: TradeRecommendation,
        livePrice: Double
    ): AdvisorNarrative = AdvisorNarrativeGenerator.generate(rec, livePrice)

    override fun classifyTier(symbol: String, volumeUsdt: Double): Pair<Int, String> =
        MarketCapRanker.classifyTier(symbol, volumeUsdt)

    override fun isStablecoin(symbol: String): Boolean =
        MarketCapRanker.isStablecoin(symbol)

    override fun isNonCryptoStockOrIndex(symbol: String): Boolean =
        MarketCapRanker.isNonCryptoStockOrIndex(symbol)

    override fun rankAutoScore(rec: TradeRecommendation): Double =
        MarketCapRanker.rankAutoScore(rec)

    override fun attachRank(rec: TradeRecommendation): TradeRecommendation =
        MarketCapRanker.attachRank(rec)

    override fun isDowntrend(rec: TradeRecommendation): Boolean =
        QuantitativeSignalScorer.isDowntrend(rec)

    override fun normalizeSymbol(raw: String, platform: TradingPlatform): String {
        val trimmed = raw.trim().uppercase(Locale.US)
        if (trimmed.isEmpty()) return ""
        return if (platform.isLotBased) {
            Mt5SymbolMapper.normalizeCanonical(trimmed)
        } else {
            when {
                trimmed.contains("/") -> trimmed
                trimmed.endsWith("USDT") && trimmed.length > 4 -> "${trimmed.dropLast(4)}/USDT"
                else -> "$trimmed/USDT"
            }
        }
    }

    override fun resolveUnitEconomics(
        symbol: String,
        refPrice: Double,
        platform: TradingPlatform,
        usdJpyRate: Double
    ): UnitEconomics {
        if (platform.isLotBased) {
            return Mt5SymbolMapper.computeMt5UnitEconomics(symbol, refPrice, usdJpyRate)
        }
        return Mt5SymbolMapper.resolveUnitEconomics(symbol, refPrice, platform)
    }

    override fun toTradingViewSymbol(
        symbol: String,
        platform: TradingPlatform,
        marketMode: MarketMode
    ): String = Mt5SymbolMapper.toTradingViewSymbol(symbol, platform, marketMode)

    override fun evaluateTrailingStop(
        position: PositionItem,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        nowMs: Long
    ): TrailingStopDecision = StructureTrailingStopEngine.evaluate(
        position = position,
        enrichedCandles = enrichedCandles,
        livePrice = livePrice,
        nowMs = nowMs
    )

    override fun evaluateMultiTimeframe(
        symbol: String,
        executionTimeframe: String,
        executionSide: TradeSide,
        htfCandlesByTimeframe: Map<String, List<Candle>>
    ): MultiTimeframeAnalysis = MultiTimeframeAnalyzer.analyze(
        symbol = symbol,
        executionTimeframe = executionTimeframe,
        executionSide = executionSide,
        htfCandlesByTimeframe = htfCandlesByTimeframe
    )

    override fun resolveHigherTimeframes(executionTimeframe: String): List<String> =
        MultiTimeframeAnalyzer.resolveHigherTimeframes(executionTimeframe)

    override fun convertMt5OpenTimeToVn(
        rawMt5Time: String,
        serverOffsetOverride: Int?
    ): Mt5ConvertedOpenTime? =
        Mt5TimeConverter.convertMt5OpenTimeStringToVn(rawMt5Time, serverOffsetOverride)

    override fun formatVietnamTime(utcEpochMs: Long, pattern: String): String =
        Mt5TimeConverter.formatVietnamTime(utcEpochMs, pattern)
}
