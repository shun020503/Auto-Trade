package com.example.mybot.core.contracts

import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-Kotlin Single Source of Truth (SSOT) domain entities & value objects shared across
 * Core, Analysis, Exchange, Wallet, AutoBot, Settings, and Presentation layers.
 *
 * Strictly ZERO `android.*` imports so every domain/use-case module runs on pure JVM.
 */

enum class TradingPlatform(
    val id: String,
    val displayName: String,
    val shortBadge: String,
    val quoteCurrency: String,
    val unitLabel: String,
    val defaultSymbol: String,
    val needsPassphrase: Boolean = false
) {
    BINANCE("BINANCE", "Binance (Spot & Futures)", "BINANCE", "USDT", "Coin", "BTC/USDT"),
    EXNESS("EXNESS", "Exness (Direct Trading API)", "EXNESS", "USD", "Lot", "XAU/USD"),
    MT5("MT5", "MetaTrader 5 (PC/VPS Bridge)", "MT5", "USD", "Lot", "XAU/USD");

    val isMt5: Boolean get() = this == MT5
    val isExness: Boolean get() = this == EXNESS
    val isLotBased: Boolean get() = this == MT5 || this == EXNESS

    companion object {
        fun fromId(raw: String?): TradingPlatform {
            val key = raw?.trim()?.uppercase(Locale.US) ?: "BINANCE"
            return entries.firstOrNull { it.id == key } ?: BINANCE
        }
    }
}

enum class AccountEnv(val id: String) {
    TESTNET("TESTNET"),
    MAINNET("MAINNET");

    val isTestnet: Boolean get() = this == TESTNET

    fun labelFor(platform: TradingPlatform): String = when {
        platform.isExness && isTestnet -> "EXNESS DEMO (\$10k)"
        platform.isExness && !isTestnet -> "EXNESS LIVE"
        platform.isMt5 && isTestnet -> "MT5 DEMO (\$10k)"
        platform.isMt5 && !isTestnet -> "MT5 LIVE"
        isTestnet -> "TESTNET (Tiền Ảo)"
        else -> "MAINNET (Tiền Thật)"
    }

    companion object {
        fun fromId(raw: String?): AccountEnv {
            val key = raw?.trim()?.uppercase() ?: "TESTNET"
            return if (key == "MAINNET" || key == "LIVE") MAINNET else TESTNET
        }
    }
}

enum class MarketMode(val id: String, val label: String) {
    FUTURES("FUTURES", "FUTURES (Long/Short)"),
    SPOT("SPOT", "SPOT (Giao Ngay 1x)");

    companion object {
        fun fromId(raw: String?): MarketMode =
            if (raw?.trim()?.uppercase() == "SPOT") SPOT else FUTURES
    }
}

enum class TradeSide(val id: String) {
    LONG("LONG"),
    SHORT("SHORT");

    companion object {
        fun fromId(raw: String?): TradeSide =
            if (raw?.trim()?.uppercase() == "SHORT") SHORT else LONG
    }
}

enum class WalletCategory(val id: String, val labelVi: String) {
    FUTURES("FUTURES", "Futures"),
    SPOT("SPOT", "Spot"),
    EARN("EARN", "Earn"),
    FUNDING("FUNDING", "Funding");

    companion object {
        fun fromId(raw: String?): WalletCategory {
            val key = raw?.trim()?.uppercase() ?: "FUTURES"
            return entries.firstOrNull { it.id == key } ?: FUTURES
        }
    }
}

data class StopLossHistoryEntry(
    val timestampMs: Long,
    val timeText: String,
    val oldStopLoss: Double,
    val newStopLoss: Double,
    val triggerPrice: Double,
    val stageLabel: String,
    val reasonVi: String,
    val lockedProfitUsd: Double = 0.0,
    val residualRiskUsd: Double = 0.0,
    val isRiskReductionOnly: Boolean = false
)

data class UnitEconomics(
    val contractSize: Double = 1.0,
    val valuePerPoint: Double = 1.0,
    val marginPerUnit: Double = 1.0,
    val quoteCurrency: String = "USDT",
    val isLotUnit: Boolean = false
)

data class MarketLimits(
    val minAmount: Double = 0.001,
    val minCost: Double = 5.0,
    val contractSize: Double = 1.0,
    val valuePerPoint: Double = 1.0,
    val marginPerUnit: Double = 0.0,
    val isLotUnit: Boolean = false
)

data class Candle(
    val timestampMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val ema21: Double = Double.NaN,
    val ema50: Double = Double.NaN,
    val ema200: Double = Double.NaN,
    val rsi: Double = 50.0,
    val stochK: Double = 50.0,
    val stochD: Double = 50.0,
    val macdLine: Double = 0.0,
    val macdSignal: Double = 0.0,
    val macdHist: Double = 0.0,
    val atr: Double = 0.0,
    val adx: Double = 20.0,
    val plusDi: Double = 20.0,
    val minusDi: Double = 20.0,
    val supertrendLine: Double = Double.NaN,
    val supertrendDir: Int = 1,
    val vwap: Double = Double.NaN,
    val rvol: Double = 1.0,
    val bbUpper: Double = Double.NaN,
    val bbMid: Double = Double.NaN,
    val bbLower: Double = Double.NaN,
    val bbWidth: Double = 4.0,
    val bbPctB: Double = 0.5,
    val takerBuyVolume: Double = 0.0
)

enum class VolumeDominanceSide(val id: String, val labelVi: String) {
    BUYERS("BUYERS", "PHE MUA CHIẾM ƯU THẾ"),
    SELLERS("SELLERS", "PHE BÁN CHIẾM ƯU THẾ"),
    BALANCED("BALANCED", "MUA – BÁN GIẰNG CO");

    companion object {
        fun fromId(raw: String?): VolumeDominanceSide {
            val key = raw?.trim()?.uppercase() ?: "BALANCED"
            return entries.firstOrNull { it.id == key } ?: BALANCED
        }
    }
}

enum class MtfFilterMode(val id: String, val labelVi: String) {
    STRICT_HTF_ALIGN("STRICT_HTF_ALIGN", "Đồng pha khung lớn (Chặn ngược sóng)"),
    ADVISORY_ONLY("ADVISORY_ONLY", "Chỉ cảnh báo đa khung"),
    OFF("OFF", "Tắt lọc đa khung");

    companion object {
        fun fromId(raw: String?): MtfFilterMode {
            val key = raw?.trim()?.uppercase(Locale.US) ?: "STRICT_HTF_ALIGN"
            return entries.firstOrNull { it.id == key } ?: STRICT_HTF_ALIGN
        }
    }
}

data class TimeframeBiasSnapshot(
    val timeframe: String,
    val bias: String = "NEUTRAL",
    val trendLabelVi: String = "Đi ngang",
    val score: Int = 50,
    val emaAligned: Boolean = false,
    val supertrendBullish: Boolean = true
)

data class MultiTimeframeAnalysis(
    val executionTimeframe: String = "4h",
    val htfTimeframes: List<String> = emptyList(),
    val htfBias: String = "NEUTRAL",
    val htfAlignment: String = "NEUTRAL",
    val alignmentLabelVi: String = "Chưa có dữ liệu đa khung",
    val entryStyleVi: String = "Swing",
    val summaryVi: String = "",
    val snapshots: List<TimeframeBiasSnapshot> = emptyList()
)

data class VolumeFlowAnalysis(
    val buyVolumePct: Double = 50.0,
    val sellVolumePct: Double = 50.0,
    val netDeltaPct: Double = 0.0,
    val dominanceSide: VolumeDominanceSide = VolumeDominanceSide.BALANCED,
    val dominanceVerdictVi: String = "Mua – Bán giằng co cân bằng",
    val isRealTakerFlow: Boolean = false,
    val recentBuyVolume: Double = 0.0,
    val recentSellVolume: Double = 0.0,
    val cmf20: Double = 0.0,
    val mfi14: Double = 50.0,
    val cvdSlopePct: Double = 0.0,
    val obvTrendVi: String = "Đi ngang",
    val vwapFlowBiasVi: String = "Quanh VWAP",
    val moneyFlowPhaseVi: String = "Dòng tiền trung tính",
    val moneyFlowSummaryVi: String = "",
    val rvol: Double = 1.0,
    val quoteVolume24hUsd: Double = 0.0,
    val atrPct: Double = 0.0,
    val liquidityTierVi: String = "Tiêu chuẩn",
    val slippageRiskVi: String = "Độ trượt giá thấp",
    val liquidityPoolVi: String = "Chưa có bể thanh khoản gần",
    val liquiditySummaryVi: String = ""
)

data class MarketPairTicker(
    val symbol: String,
    val price: Double,
    val change24h: Double,
    val high24h: Double,
    val low24h: Double,
    val volumeUsdt: Double,
    val quoteCurrency: String = "USDT",
    val capTier: Int = 4,
    val capTierLabel: String = "Altcoin",
    val heldBalance: Double = 0.0
)

data class IctAnalysis(
    val dealingHigh: Double = 0.0,
    val dealingLow: Double = 0.0,
    val equilibrium50: Double = 0.0,
    val dealingRangePct: Double = 50.0,
    val priceZone: String = "EQUILIBRIUM",
    val priceZoneLabel: String = "Cân Bằng (EQ 50%)",
    val bullOte62: Double = 0.0,
    val bullOte705: Double = 0.0,
    val bullOte79: Double = 0.0,
    val inBullOte: Boolean = false,
    val bearOte62: Double = 0.0,
    val bearOte705: Double = 0.0,
    val bearOte79: Double = 0.0,
    val inBearOte: Boolean = false,
    val bullSdTarget1: Double = 0.0,
    val bullSdTarget2: Double = 0.0,
    val bearSdTarget1: Double = 0.0,
    val bearSdTarget2: Double = 0.0,
    val hasBullFvg: Boolean = false,
    val bullFvgLow: Double = 0.0,
    val bullFvgHigh: Double = 0.0,
    val bullFvgCreatingLow: Double = 0.0,
    val hasBullOb: Boolean = false,
    val bullObLow: Double = 0.0,
    val bullObHigh: Double = 0.0,
    val bullObMt: Double = 0.0,
    val bullObWick: Double = 0.0,
    val hasBearFvg: Boolean = false,
    val bearFvgLow: Double = 0.0,
    val bearFvgHigh: Double = 0.0,
    val bearFvgCreatingHigh: Double = 0.0,
    val hasBearOb: Boolean = false,
    val bearObLow: Double = 0.0,
    val bearObHigh: Double = 0.0,
    val bearObMt: Double = 0.0,
    val bearObWick: Double = 0.0,
    val liquidityEvent: String = "NONE",
    val liquidityEventLabel: String = "Chưa có quét thanh khoản rõ",
    val sweepWickPrice: Double = 0.0,
    val mssBullish: Boolean = false,
    val mssBearish: Boolean = false,
    val mssLabel: String = "Chưa có MSS mới",
    val eqhPrice: Double = 0.0,
    val eqlPrice: Double = 0.0,
    val dolPrice: Double = 0.0,
    val dolSide: String = "NONE",
    val dolLabel: String = "Chưa rõ mục tiêu thanh khoản",
    val nyTimeStr: String = "--:-- NY",
    val killzoneLabel: String = "Ngoài Giờ Killzone Chính",
    val isKillzoneActive: Boolean = false,
    val isMacroWindow: Boolean = false,
    val macroWindowLabel: String = "",
    val isNyLunch: Boolean = false,
    val summaryVi: String = ""
)

data class IndicatorSnapshot(
    val currentPrice: Double,
    val ema21: Double,
    val ema50: Double,
    val ema200: Double,
    val ema200Rising: Boolean,
    val ema200Falling: Boolean,
    val rsiCurr: Double,
    val rsiPrev: Double,
    val stochK: Double,
    val stochD: Double,
    val macdLine: Double,
    val macdSig: Double,
    val macdHist: Double,
    val macdHistPrev: Double,
    val atrVal: Double,
    val adxVal: Double,
    val plusDi: Double,
    val minusDi: Double,
    val stDir: Int,
    val stLine: Double,
    val vwapVal: Double,
    val rvolVal: Double,
    val bbWidth: Double,
    val bbPctB: Double,
    val swingHigh: Double,
    val swingLow: Double,
    val macroHigh: Double,
    val macroLow: Double,
    val fibRange: Double,
    val ict: IctAnalysis = IctAnalysis(),
    val liveFlashWickRatio: Double = 0.0,
    val hasFlashWick: Boolean = false,
    val hasMidBarRepaintFlip: Boolean = false
)

data class PillarScores(
    val trendPts: Double = 0.0,
    val adxDiPts: Double = 0.0,
    val momentumPts: Double = 0.0,
    val volumeVwapPts: Double = 0.0,
    val ictPts: Double = 0.0,
    val bullTotal: Double = 0.0,
    val bearTotal: Double = 0.0
)

data class ScoredSignal(
    val recommendedSide: TradeSide,
    val confluenceScore: Int,
    val winProbability: Int,
    val signalGrade: String,
    val trendStatus: String,
    val marketRegime: String,
    val isOverextended: Boolean,
    val isSpotDowntrend: Boolean,
    val distEma21Atr: Double,
    val pillars: PillarScores = PillarScores(),
    val reasons: List<String> = emptyList()
)

data class PlaybookAnalysis(
    val ma7: Double = 0.0,
    val ma34: Double = 0.0,
    val ma89: Double = 0.0,
    val maAlignment: String = "NEUTRAL",
    val ma200DynamicZoneVi: String = "",
    val marketStructurePhase: String = "SW_RANGE",
    val marketStructureLabelVi: String = "",
    val tradingStyle: String = "SWING",
    val tradingStyleLabelVi: String = "",
    val isM1EarlySignalOnly: Boolean = false,
    val hardSupport: Double = 0.0,
    val hardSupportTouches: Int = 0,
    val hardResistance: Double = 0.0,
    val hardResistanceTouches: Int = 0,
    val candleSignalType: String = "NONE",
    val candleSignalLabelVi: String = "",
    val hasDinosaurVolume: Boolean = false,
    val volumeConfirmed: Boolean = false,
    val chartPattern: String = "NONE",
    val chartPatternLabelVi: String = "",
    val patternCompleted: Boolean = false,
    val patternTargetPrice: Double = 0.0,
    val hasUnfilledGap: Boolean = false,
    val gapDirection: String = "NONE",
    val gapLow: Double = 0.0,
    val gapHigh: Double = 0.0,
    val fvgGapHtfReliable: Boolean = false,
    val isMidRangeChop: Boolean = false,
    val warningsVi: List<String> = emptyList(),
    val summaryVi: String = ""
) {
    fun isFakeBreakTrapFor(side: TradeSide): Boolean = when (side) {
        TradeSide.LONG -> candleSignalType == "FAKE_BREAK_BULL_TRAP"
        TradeSide.SHORT -> candleSignalType == "FAKE_BREAK_BEAR_TRAP"
    }
}

data class Mt5ConvertedOpenTime(
    val utcEpochMs: Long,
    val vnFullText: String,
    val vnShortText: String,
    val serverOffsetHours: Int,
    val hoursAddedToVn: Int
)

data class TradeRecommendation(
    val symbol: String,
    val timeframe: String,
    val marketMode: MarketMode,
    val currentPrice: Double,
    val trendStatus: String,
    val marketRegime: String,
    val recommendedSide: TradeSide,
    val actionVerdict: String,
    val signalGrade: String,
    val confluenceScore: Int,
    val winProbability: Int,
    val isSpotDowntrend: Boolean,
    val isOverextended: Boolean,
    val entryType: String,
    val recommendedEntry: Double,
    val marketEntry: Double,
    val pullbackEntry: Double,
    val deepPullbackEntry: Double,
    val entryZoneText: String,
    val entryGuide: String,
    val stopLoss: Double,
    val slPct: Double,
    val slReason: String,
    val tp1Price: Double,
    val tp2Price: Double,
    val tp3Price: Double,
    val tp1Pct: Double,
    val tp2Pct: Double,
    val tp3Pct: Double,
    val rrRatio: Double,
    val tpStrategyGuide: String,
    val suggestedAmount: Double,
    val marginRequired: Double,
    val maxLossUsd: Double,
    val expectedProfitTp1: Double,
    val expectedProfitTp2: Double,
    val expectedProfitTp3: Double,
    val contractSize: Double = 1.0,
    val valuePerPoint: Double = 1.0,
    val marginPerUnit: Double = 0.0,
    val quoteCurrency: String = "USDT",
    val isLotUnit: Boolean = false,
    val ema21: Double = 0.0,
    val ema50: Double = 0.0,
    val ema200: Double = 0.0,
    val supertrendLine: Double = 0.0,
    val supertrendDir: String = "BULLISH",
    val adx: Double = 20.0,
    val plusDi: Double = 20.0,
    val minusDi: Double = 20.0,
    val rsi: Double = 50.0,
    val stochK: Double = 50.0,
    val stochD: Double = 50.0,
    val macdHist: Double = 0.0,
    val vwap: Double = 0.0,
    val rvol: Double = 1.0,
    val bbPctB: Double = 0.5,
    val swingHigh: Double = 0.0,
    val swingLow: Double = 0.0,
    val atr: Double = 0.0,
    val capTier: Int = 4,
    val capTierLabel: String = "Altcoin",
    val autoRankScore: Double = 0.0,
    val change24h: Double = 0.0,
    val volumeUsdt: Double = 0.0,
    val pillars: PillarScores = PillarScores(),
    val ict: IctAnalysis = IctAnalysis(),
    val volumeFlow: VolumeFlowAnalysis = VolumeFlowAnalysis(),
    val mtf: MultiTimeframeAnalysis = MultiTimeframeAnalysis(),
    val playbook: PlaybookAnalysis = PlaybookAnalysis(),
    val reasons: List<String> = emptyList(),
    val generatedAtMs: Long = 0L
)

data class AdvisorNarrative(
    val trendTag: String,
    val trendBody: String,
    val levelsTag: String,
    val levelsBody: String,
    val tpAdvice: String,
    val tp1Body: String,
    val tp2Body: String,
    val tp3Body: String,
    val manageTag: String,
    val manageBody: String
)

data class PositionRrMetrics(
    val hasValidRr: Boolean = false,
    val hasRiskUnit: Boolean = false,
    val targetRr: Double = 0.0,
    val currentR: Double = 0.0,
    val lockedR: Double = 0.0,
    val isRiskLocked: Boolean = false,
    val riskUsd: Double = 0.0,
    val rewardUsd: Double = 0.0,
    val lockedProfitUsd: Double = 0.0
)

data class PositionItem(
    val id: String,
    val symbol: String,
    val side: TradeSide,
    val marketMode: MarketMode,
    val leverage: Int,
    val amount: Double,
    val entryPrice: Double,
    val markPrice: Double,
    val liqPrice: Double,
    val stopLoss: Double,
    val initialStopLoss: Double,
    val tp1Price: Double,
    val takeProfit: Double,
    val tp3Price: Double,
    val marginUsed: Double,
    val notionalValue: Double,
    val contractSize: Double = 1.0,
    val valuePerPoint: Double = 1.0,
    val quoteCurrency: String = "USDT",
    val isLotUnit: Boolean = false,
    val breakevenActivated: Boolean = false,
    val trailingActivated: Boolean = false,
    val trailingReason: String = "",
    val entryOrderId: String = "",
    val entryTime: String = "",
    val entryTimestampMs: Long = 0L,
    val syncedFromExchange: Boolean = false,
    val entryTimeframe: String = "",
    val exchangeStopOrderId: String = "",
    val exchangeTakeProfitOrderId: String = "",
    val slHistory: List<StopLossHistoryEntry> = emptyList(),
    val breakevenPromptDeclined: Boolean = false
) {
    fun unrealizedPnl(livePrice: Double = markPrice): Double {
        val p = if (livePrice > 0.0) livePrice else entryPrice
        val diff = if (side == TradeSide.LONG) (p - entryPrice) else (entryPrice - p)
        val vpp = if (valuePerPoint > 0.0) valuePerPoint else contractSize.coerceAtLeast(1.0)
        return diff * amount * vpp
    }

    fun roePct(livePrice: Double = markPrice): Double {
        if (marginUsed <= 0.0) return 0.0
        return (unrealizedPnl(livePrice) / marginUsed) * 100.0
    }

    fun computeRrMetrics(livePrice: Double = markPrice): PositionRrMetrics {
        if (!entryPrice.isFinite() || entryPrice <= 0.0) {
            return PositionRrMetrics(hasValidRr = false, hasRiskUnit = false)
        }
        val safeContract = if (contractSize.isFinite() && contractSize > 0.0) contractSize else 1.0
        val baseVpp = if (valuePerPoint.isFinite() && valuePerPoint > 0.0) {
            valuePerPoint
        } else {
            safeContract.coerceAtLeast(1.0)
        }
        val isUsdBaseLot = isLotUnit && symbol.trim().uppercase(Locale.US).startsWith("USD/")
        fun vppAt(levelPrice: Double): Double =
            if (isUsdBaseLot && levelPrice.isFinite() && levelPrice > 0.0) {
                safeContract / levelPrice
            } else {
                baseVpp
            }

        val safeAmt = if (amount.isFinite() && amount > 0.0) amount else 0.0
        val p = if (livePrice.isFinite() && livePrice > 0.0) livePrice else entryPrice

        val riskAnchorSl = when (side) {
            TradeSide.LONG -> when {
                initialStopLoss.isFinite() && initialStopLoss > 0.0 && initialStopLoss < entryPrice -> initialStopLoss
                stopLoss.isFinite() && stopLoss > 0.0 && stopLoss < entryPrice -> stopLoss
                else -> 0.0
            }
            TradeSide.SHORT -> when {
                initialStopLoss.isFinite() && initialStopLoss > entryPrice -> initialStopLoss
                stopLoss.isFinite() && stopLoss > entryPrice -> stopLoss
                else -> 0.0
            }
        }
        val riskDist = if (riskAnchorSl.isFinite() && riskAnchorSl > 0.0) abs(entryPrice - riskAnchorSl) else 0.0
        val hasRiskUnit = riskDist.isFinite() && riskDist > 1e-12

        val currentR = if (hasRiskUnit) {
            val signedMove = if (side == TradeSide.LONG) (p - entryPrice) else (entryPrice - p)
            val raw = signedMove / riskDist
            if (raw.isFinite()) raw else 0.0
        } else {
            0.0
        }

        val rewardDist = when (side) {
            TradeSide.LONG -> if (takeProfit.isFinite() && takeProfit > entryPrice) (takeProfit - entryPrice) else 0.0
            TradeSide.SHORT -> if (takeProfit.isFinite() && takeProfit > 0.0 && takeProfit < entryPrice) (entryPrice - takeProfit) else 0.0
        }
        val rawRewardUsd = if (rewardDist > 0.0) rewardDist * safeAmt * vppAt(takeProfit) else 0.0
        val rewardUsd = if (rawRewardUsd.isFinite() && rawRewardUsd >= 0.0) rawRewardUsd else 0.0

        val rawTargetRr = if (hasRiskUnit && rewardDist > 0.0) rewardDist / riskDist else 0.0
        val targetRr = if (rawTargetRr.isFinite() && rawTargetRr > 0.0) rawTargetRr else 0.0
        val hasValidRr = hasRiskUnit && rewardDist > 0.0 && targetRr > 0.0 && targetRr.isFinite()

        val longLocked = side == TradeSide.LONG &&
            stopLoss.isFinite() &&
            stopLoss > 0.0 &&
            stopLoss >= entryPrice - 1e-12
        val shortLocked = side == TradeSide.SHORT &&
            stopLoss.isFinite() &&
            stopLoss > 0.0 &&
            stopLoss <= entryPrice + 1e-12

        val isRiskLocked: Boolean
        val lockedR: Double
        val lockedProfitUsd: Double
        val riskUsd: Double

        if (longLocked || shortLocked) {
            val lockedDist = if (side == TradeSide.LONG) {
                (stopLoss - entryPrice).coerceAtLeast(0.0)
            } else {
                (entryPrice - stopLoss).coerceAtLeast(0.0)
            }
            val rawLockedR = if (hasRiskUnit) lockedDist / riskDist else 0.0
            val rawLockedUsd = lockedDist * safeAmt * vppAt(stopLoss)
            isRiskLocked = true
            lockedR = if (rawLockedR.isFinite() && rawLockedR >= 0.0) rawLockedR else 0.0
            lockedProfitUsd = if (rawLockedUsd.isFinite() && rawLockedUsd >= 0.0) rawLockedUsd else 0.0
            riskUsd = 0.0
        } else {
            val activeRiskSl = when {
                stopLoss.isFinite() && stopLoss > 0.0 -> stopLoss
                hasRiskUnit -> riskAnchorSl
                else -> 0.0
            }
            val currentRiskDist = if (activeRiskSl > 0.0) abs(entryPrice - activeRiskSl) else 0.0
            val rawRiskUsd = if (currentRiskDist > 0.0) currentRiskDist * safeAmt * vppAt(activeRiskSl) else 0.0
            isRiskLocked = false
            lockedR = 0.0
            lockedProfitUsd = 0.0
            riskUsd = if (rawRiskUsd.isFinite() && rawRiskUsd >= 0.0) rawRiskUsd else 0.0
        }

        return PositionRrMetrics(
            hasValidRr = hasValidRr,
            hasRiskUnit = hasRiskUnit,
            targetRr = targetRr,
            currentR = currentR,
            lockedR = lockedR,
            isRiskLocked = isRiskLocked,
            riskUsd = riskUsd,
            rewardUsd = rewardUsd,
            lockedProfitUsd = lockedProfitUsd
        )
    }
}

data class TradeHistoryItem(
    val id: String,
    val symbol: String,
    val side: TradeSide,
    val marketMode: MarketMode,
    val leverage: Int,
    val amount: Double,
    val marginUsed: Double,
    val entryPrice: Double,
    val exitPrice: Double,
    val pnlUsd: Double,
    val roePct: Double,
    val balanceAfter: Double,
    val quoteCurrency: String = "USDT",
    val isLotUnit: Boolean = false,
    val entryTime: String,
    val closeTime: String,
    val reason: String,
    val slHistory: List<StopLossHistoryEntry> = emptyList(),
    val closeTimestampMs: Long = 0L
)

data class WalletAsset(
    val asset: String,
    val free: Double,
    val locked: Double,
    val usdValue: Double,
    val tradeSymbol: String = "",
    val category: WalletCategory = WalletCategory.FUTURES,
    val detailNote: String = ""
) {
    val total: Double get() = free + locked
}

data class AccountSummary(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET,
    val quoteCurrency: String = "USDT",
    val walletBalance: Double = 10000.0,
    val availableBalance: Double = 10000.0,
    val marginUsed: Double = 0.0,
    val positionNotional: Double = 0.0,
    val unrealizedPnl: Double = 0.0,
    val realizedPnlTotal: Double = 0.0,
    val totalEquity: Double = 10000.0,
    val totalPortfolioUsd: Double = 10000.0,
    val totalAssetsCount: Int = 1,
    val assets: List<WalletAsset> = emptyList(),
    val futuresUsdTotal: Double = 0.0,
    val spotUsdTotal: Double = 0.0,
    val earnUsdTotal: Double = 0.0,
    val fundingUsdTotal: Double = 0.0
)

data class CapitalBudgetSnapshot(
    val walletEquityUsd: Double,
    val walletAvailableUsd: Double,
    val allocatedCapUsd: Double,
    val isCapped: Boolean,
    val effectiveEquityUsd: Double,
    val openMarginUsedUsd: Double,
    val effectiveAvailableUsd: Double
)

data class AutoBotConfig(
    val maxPositions: Int = 2,
    val maxCoins: Int = 40,
    val allowedSymbols: List<String> = emptyList(),
    val capitalPerTradePct: Double = 30.0,
    val riskPerTradePct: Double = 1.5,
    val minConfluenceScore: Int = 55,
    val minWinProbability: Int = 68,
    val allocatedCapitalUsd: Double = 0.0,
    val tradingTimeframe: String = FOLLOW_CHART_TIMEFRAME,
    val mtfFilterMode: MtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN,
    val minVolume24hUsd: Double = DEFAULT_MIN_VOLUME_24H_USD,
    val minRvol: Double = DEFAULT_MIN_RVOL,
    val enforceLiquidityFilter: Boolean = true,
    val enforcePlaybookGuards: Boolean = true,
    val enforceStreakCooldown: Boolean = true,
    val dailyProfitTargetPct: Double = 0.0,
    val dailyMaxLossPct: Double = 0.0
) {
    companion object {
        const val FOLLOW_CHART_TIMEFRAME = "FOLLOW_CHART"
        const val DEFAULT_MIN_VOLUME_24H_USD = 20_000_000.0
        const val DEFAULT_MIN_RVOL = 0.45
        val SUPPORTED_BOT_TIMEFRAMES: List<String> = listOf(
            FOLLOW_CHART_TIMEFRAME, "1m", "3m", "5m", "15m", "30m", "1h", "4h", "1d"
        )

        fun normalizeTradingTimeframe(raw: String?): String {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals(FOLLOW_CHART_TIMEFRAME, ignoreCase = true)) {
                return FOLLOW_CHART_TIMEFRAME
            }
            val lower = clean.lowercase(Locale.US)
            return if (lower in SUPPORTED_BOT_TIMEFRAMES) lower else FOLLOW_CHART_TIMEFRAME
        }
    }

    fun resolveEffectiveTimeframe(chartTimeframe: String): String {
        val normalized = normalizeTradingTimeframe(tradingTimeframe)
        return if (normalized == FOLLOW_CHART_TIMEFRAME) {
            chartTimeframe.trim().lowercase(Locale.US).ifBlank { "4h" }
        } else {
            normalized
        }
    }
    /**
     * Resolves the effective trading capital & available margin budget according to [allocatedCapitalUsd].
     * - When `allocatedCapitalUsd <= 0.0`: uses full wallet equity & available balance (100% uncapped).
     * - When `allocatedCapitalUsd > 0.0`: caps working equity to `min(allocatedCapitalUsd, walletEquity)`
     *   and subtracts `openMarginUsedUsd` from the allocated cap so total deployed margin across all
     *   positions never exceeds the user's allocated budget (e.g. $100 out of $10,000).
     */
    fun resolveCapitalBudget(
        walletEquityUsd: Double,
        walletAvailableUsd: Double,
        openMarginUsedUsd: Double = 0.0
    ): CapitalBudgetSnapshot {
        val safeWalletEquity = if (walletEquityUsd.isFinite() && walletEquityUsd > 0.0) walletEquityUsd else 0.0
        val safeWalletAvail = if (walletAvailableUsd.isFinite() && walletAvailableUsd > 0.0) walletAvailableUsd else 0.0
        val safeMarginUsed = if (openMarginUsedUsd.isFinite() && openMarginUsedUsd > 0.0) openMarginUsedUsd else 0.0
        val cap = if (allocatedCapitalUsd.isFinite() && allocatedCapitalUsd > 0.0) allocatedCapitalUsd else 0.0

        if (cap <= 0.0) {
            return CapitalBudgetSnapshot(
                walletEquityUsd = safeWalletEquity,
                walletAvailableUsd = safeWalletAvail,
                allocatedCapUsd = 0.0,
                isCapped = false,
                effectiveEquityUsd = safeWalletEquity,
                openMarginUsedUsd = safeMarginUsed,
                effectiveAvailableUsd = safeWalletAvail
            )
        }

        val effectiveEquity = minOf(cap, safeWalletEquity)
        val remainingCap = (effectiveEquity - safeMarginUsed).coerceAtLeast(0.0)
        val effectiveAvail = minOf(safeWalletAvail, remainingCap)
        return CapitalBudgetSnapshot(
            walletEquityUsd = safeWalletEquity,
            walletAvailableUsd = safeWalletAvail,
            allocatedCapUsd = cap,
            isCapped = true,
            effectiveEquityUsd = effectiveEquity,
            openMarginUsedUsd = safeMarginUsed,
            effectiveAvailableUsd = effectiveAvail
        )
    }
}

data class AutoCandidate(
    val symbol: String,
    val side: TradeSide,
    val confluenceScore: Int,
    val winProbability: Int,
    val signalGrade: String,
    val capTier: Int,
    val capTierLabel: String,
    val autoRankScore: Double,
    val eligible: Boolean,
    val skipReason: String
)

data class AutoBotStatus(
    val enabled: Boolean = false,
    val config: AutoBotConfig = AutoBotConfig(),
    val openPositionsCount: Int = 0,
    val lastRunAt: String = "--:--:--",
    val lastDecision: String = "Auto Bot đang TẮT (Chế độ đánh tay)",
    val topCandidates: List<AutoCandidate> = emptyList()
)

data class PlatformCredentials(
    val apiKey: String = "",
    val apiSecret: String = "",
    val passphrase: String = "",
    val mt5Login: String = "",
    val mt5Password: String = "",
    val mt5Server: String = "",
    val mt5BridgeUrl: String = "",
    val exnessSymbolSuffix: String = "m",
    val exnessAccountId: String = "",
    val exnessBaseUrl: String = DEFAULT_EXNESS_API_URL,
    val exnessWsBaseUrl: String = ""
) {
    companion object {
        const val DEFAULT_EXNESS_API_URL = "https://api.exness.com"
        const val DEFAULT_EXNESS_WS_URL = "https://ws.api.exness.com"
    }
}

data class RemoteCloudConfig(
    val enabled: Boolean = false,
    val serverUrl: String = "",
    val apiToken: String = ""
)

data class RemoteCloudStatus(
    val reachable: Boolean = false,
    val apiVersion: String = "",
    val platform: String = "",
    val autoTrading: Boolean = false,
    val openPositionsCount: Int = 0,
    val totalEquityUsd: Double = 0.0,
    val unrealizedPnlUsd: Double = 0.0,
    val mt5ExnessConnected: Boolean = false,
    val messageVi: String = "Chưa kết nối máy chủ Cloud/VPS 24/7"
)

data class EnvAuthInfo(
    val configured: Boolean = false,
    val maskedKey: String = "",
    val sourceLabel: String = "Chưa cấu hình"
)

data class Mt5Diagnostics(
    val demoEngineAvailable: Boolean = true,
    val demoBalanceUsd: Double = 10000.0,
    val bridgeConnected: Boolean = false,
    val bridgeWsConnected: Boolean = false,
    val bridgeUrl: String = "",
    val liveFeedSource: String = "Live Gold/FX Price Engine + MT5 Demo (\$10k)",
    val errorCode: Int = -10003,
    val diagnosisVi: String = "Android không chạy trực tiếp tiến trình Windows terminal64.exe (IPC -10003). Hướng A (MT5 Bridge): kết nối tới PC/VPS Windows chạy ApexQuant MT5 Bridge (tick 150ms & khớp lệnh thật). Hướng B (Không cần PC): chuyển sang sàn EXNESS Direct Trading API nếu bạn đã có Exness API Key + Secret Key, hoặc giao dịch ngay trên MT5 Demo (\$10,000 USD).",
    val exnessLiveFeedActive: Boolean = false,
    val exnessSymbolSuffix: String = "m"
)

data class AuthStatusSnapshot(
    val activePlatform: TradingPlatform = TradingPlatform.BINANCE,
    val activeEnv: AccountEnv = AccountEnv.TESTNET,
    val envMap: Map<Pair<TradingPlatform, AccountEnv>, EnvAuthInfo> = emptyMap(),
    val mt5Diagnostics: Mt5Diagnostics = Mt5Diagnostics()
)

data class AppLogEntry(
    val timestamp: String,
    val level: String,
    val tag: String,
    val message: String
)

data class TradingSessionState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET,
    val activeSymbol: String = "BTC/USDT",
    val timeframe: String = "4h",
    val marketMode: MarketMode = MarketMode.FUTURES,
    val leverage: Int = 5
)

/**
 * Deterministic, one-way hashed scope key isolating persisted positions, SL history, wallet state,
 * and AutoBot settings per `(platform, env, accountId)`.
 *
 * Never embeds raw API keys or secrets into filenames or JSON — uses a 12-hex-char SHA-256 digest.
 */
data class AccountScopeKey(
    val platform: TradingPlatform,
    val env: AccountEnv,
    val accountId: String = DEFAULT_ACCOUNT_ID
) {
    val isDefaultDemo: Boolean get() = accountId == DEFAULT_ACCOUNT_ID

    fun shortLabel(): String {
        val envTag = if (platform.isLotBased && env.isTestnet) "DEMO" else env.id
        return "${platform.shortBadge} • $envTag"
    }

    companion object {
        const val DEFAULT_ACCOUNT_ID = "default_demo"

        fun from(
            platform: TradingPlatform,
            env: AccountEnv,
            creds: PlatformCredentials
        ): AccountScopeKey = AccountScopeKey(
            platform = platform,
            env = env,
            accountId = resolveAccountId(platform, env, creds)
        )

        fun resolveAccountId(
            platform: TradingPlatform,
            env: AccountEnv,
            creds: PlatformCredentials
        ): String {
            if (platform.isMt5) {
                val server = creds.mt5Server.trim().uppercase(Locale.US)
                val login = creds.mt5Login.trim()
                val bridge = creds.mt5BridgeUrl.trim().lowercase(Locale.US)
                if (server.isEmpty() && login.isEmpty() && bridge.isEmpty()) {
                    return DEFAULT_ACCOUNT_ID
                }
                if (env.isTestnet && bridge.isEmpty() && login.isEmpty()) {
                    return DEFAULT_ACCOUNT_ID
                }
                val hashInput = "MT5|${env.id}|$server|$login|$bridge"
                return "acc_${sha256Hex(hashInput).take(12)}"
            }

            if (platform.isExness) {
                val cleanApiKey = creds.apiKey.trim()
                val cleanAccountId = creds.exnessAccountId.trim().lowercase(Locale.US)
                val cleanBaseUrl = creds.exnessBaseUrl.trim().lowercase(Locale.US)
                    .ifBlank { PlatformCredentials.DEFAULT_EXNESS_API_URL }
                if (cleanApiKey.isEmpty() && cleanAccountId.isEmpty()) {
                    return DEFAULT_ACCOUNT_ID
                }
                val hashInput = "EXNESS|${env.id}|$cleanApiKey|$cleanAccountId|$cleanBaseUrl"
                return "acc_${sha256Hex(hashInput).take(12)}"
            }

            val cleanApiKey = creds.apiKey.trim()
            if (cleanApiKey.isEmpty()) {
                return DEFAULT_ACCOUNT_ID
            }
            return "acc_${sha256Hex("${platform.id}|${env.id}|$cleanApiKey").take(12)}"
        }

        fun sanitizeAccountId(raw: String?): String {
            val clean = raw?.trim()?.lowercase(Locale.US).orEmpty()
            if (clean.isEmpty() || clean == DEFAULT_ACCOUNT_ID) return DEFAULT_ACCOUNT_ID
            val filtered = buildString(clean.length) {
                for (ch in clean) {
                    if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_') append(ch)
                }
            }
            return if (filtered.isEmpty()) DEFAULT_ACCOUNT_ID else filtered.take(32)
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}

/**
 * Compact live summary of a non-foreground `(platform, env)` session that currently has
 * active open positions monitored in the background (prices, SL/TP, Auto-BE & Structure Trailing SL).
 */
data class BackgroundSessionSummary(
    val platform: TradingPlatform,
    val env: AccountEnv,
    val accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID,
    val openPositionsCount: Int = 0,
    val unrealizedPnlUsd: Double = 0.0,
    val quoteCurrency: String = platform.quoteCurrency,
    val symbolsPreview: String = ""
) {
    val label: String
        get() = "${platform.shortBadge} • ${if (platform.isLotBased && env.isTestnet) "DEMO" else env.id}"
}

data class ExnessQuoteSnapshot(
    val symbol: String,
    val bid: Double,
    val ask: Double,
    val spread: Double,
    val timestampMs: Long = 0L,
    val isLiveExness: Boolean = false
)

data class LivePriceState(
    val symbol: String = "BTC/USDT",
    val price: Double = 0.0,
    val direction: Int = 0,
    val wsConnected: Boolean = false,
    val wsStatusText: String = "ĐANG KẾT NỐI...",
    val lastSyncTime: String = "--:--:--"
)

data class TrailingStopDecision(
    val shouldUpdate: Boolean = false,
    val newStopLoss: Double = 0.0,
    val stageLabel: String = "",
    val reasonVi: String = "",
    val lockedProfitUsd: Double = 0.0,
    val rMultiple: Double = 0.0,
    val residualRiskUsd: Double = 0.0,
    val isRiskReductionOnly: Boolean = false
)

data class PendingBreakevenRequest(
    val positionId: String,
    val symbol: String,
    val side: TradeSide,
    val entryPrice: Double,
    val currentStopLoss: Double,
    val proposedBreakevenSl: Double,
    val triggerPrice: Double,
    val currentR: Double = 0.0,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val timeoutSeconds: Int = 15
)

sealed interface PositionMonitorEvent {
    data class BreakevenRequested(
        val request: PendingBreakevenRequest
    ) : PositionMonitorEvent

    data class BreakevenMoved(
        val position: PositionItem,
        val triggerPrice: Double,
        val oldStopLoss: Double = 0.0
    ) : PositionMonitorEvent

    data class TrailingStopMoved(
        val position: PositionItem,
        val oldStopLoss: Double,
        val newStopLoss: Double,
        val stageLabel: String,
        val reasonVi: String,
        val lockedProfitUsd: Double,
        val residualRiskUsd: Double = 0.0,
        val isRiskReductionOnly: Boolean = false
    ) : PositionMonitorEvent

    data class PositionClosed(
        val closedPosition: PositionItem,
        val historyItem: TradeHistoryItem,
        val message: String
    ) : PositionMonitorEvent
}
