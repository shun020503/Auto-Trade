package com.example.mybot.feature.autobot.domain

import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.AutoCandidate
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MtfFilterMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

data class AutoOrderDecision(
    val recommendation: TradeRecommendation,
    val amount: Double,
    val entryPrice: Double,
    val stopLoss: Double,
    val takeProfit: Double,
    val tp1Price: Double,
    val tp3Price: Double,
    val marginRequired: Double,
    val reason: String
)

data class AutoEvaluationResult(
    val ordersToOpen: List<AutoOrderDecision>,
    val topCandidates: List<AutoCandidate>,
    val lastDecision: String
)

/**
 * Pure-Kotlin Autonomous Quantitative Auto-Trader Engine enforcing:
 * - Dual-Cap Risk Sizing: `min(riskAmt, capAmt)` using exact `valuePerPoint` & `marginPerUnit`
 * - Anti-Overlap Base-Asset Guard (e.g. blocks BTC/USD when BTC/USDT is already open)
 * - Anti-FOMO Guard (skips overextended setups far from EMA21)
 * - SPOT No-Downtrend & No-SHORT Guard
 * - 5-minute per-symbol post-close cooldown
 */
class AutoTraderEngine(
    private val analysisEngine: AnalysisEnginePort
) {

    companion object {
        const val SYMBOL_COOLDOWN_MS = 5L * 60L * 1000L
        const val SCALP_COOLDOWN_MS = 2L * 60L * 1000L
        const val MIN_PLAN_RR_RATIO = 1.35
        const val MAX_VOLATILITY_ATR_RATIO = 0.085
        const val MIN_PILLAR_DIRECTIONAL_GAP = 8.0
        const val NON_PRIORITY_MIN_VOLUME_USD = 50_000_000.0
        private const val MAX_TOP_CANDIDATES = 8
        private val QUOTE_SUFFIXES = arrayOf("USDT", "USDC", "BUSD", "FDUSD", "USD")
        private val CANDIDATE_RANK_COMPARATOR: Comparator<TradeRecommendation> =
            compareByDescending<TradeRecommendation> { it.autoRankScore }
                .thenByDescending { it.confluenceScore }
                .thenByDescending { it.winProbability }

        fun cooldownMsForTimeframe(timeframe: String): Long =
            when (timeframe.trim().lowercase(Locale.US)) {
                "1m", "3m", "5m" -> SCALP_COOLDOWN_MS
                else -> SYMBOL_COOLDOWN_MS
            }

        private fun formatCompactM(usd: Double): String {
            if (!usd.isFinite() || usd <= 0.0) return "0M"
            return when {
                usd >= 1_000_000_000.0 -> String.format(Locale.US, "%.2fB", usd / 1_000_000_000.0)
                usd >= 1_000_000.0 -> String.format(Locale.US, "%.1fM", usd / 1_000_000.0)
                usd >= 1_000.0 -> String.format(Locale.US, "%.0fK", usd / 1_000.0)
                else -> String.format(Locale.US, "%.0f", usd)
            }
        }

        fun winProbabilityForScore(score: Int): Int =
            round((42.0 + score * 0.48).coerceIn(45.0, 89.0)).toInt()

        fun scoreForWinProbability(winPct: Int): Int =
            floor(((winPct - 42.0) / 0.48).coerceIn(15.0, 98.0)).toInt()

        fun extractBaseAsset(symbol: String): String {
            val clean = symbol.trim().uppercase(Locale.US)
            if (clean.contains("/")) {
                return clean.substringBefore("/").trim()
            }
            for (quote in QUOTE_SUFFIXES) {
                if (clean.endsWith(quote) && clean.length > quote.length) {
                    return clean.dropLast(quote.length)
                }
            }
            return clean
        }

        /**
         * Computes Dual-Cap position size: `amount = min(riskAmt, capAmt)`.
         * Returns `Pair(amount, marginRequired)` (`0.0 to 0.0` if below exchange minimum or insufficient balance).
         */
        fun computeDualCapAmount(
            totalEquityUsd: Double,
            availableBalanceUsd: Double,
            entryPrice: Double,
            stopLoss: Double,
            leverage: Int,
            marketMode: MarketMode,
            limits: MarketLimits,
            riskPerTradePct: Double,
            capitalPerTradePct: Double
        ): Pair<Double, Double> {
            if (!totalEquityUsd.isFinite() || totalEquityUsd <= 0.0 ||
                !availableBalanceUsd.isFinite() || availableBalanceUsd <= 0.0 ||
                !entryPrice.isFinite() || entryPrice <= 0.0 ||
                !stopLoss.isFinite() || stopLoss <= 0.0
            ) {
                return 0.0 to 0.0
            }
            val slDist = abs(entryPrice - stopLoss)
            if (!slDist.isFinite() || slDist <= 1e-12) return 0.0 to 0.0

            val effLev = if (marketMode == MarketMode.SPOT) 1 else leverage.coerceIn(1, 100)
            val contractSize = limits.contractSize.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
            val vpp = limits.valuePerPoint.takeIf { it.isFinite() && it > 0.0 } ?: contractSize
            val marginPerUnit = limits.marginPerUnit.takeIf { it.isFinite() && it > 0.0 }
                ?: (entryPrice * contractSize)

            val safeRiskPct = (if (riskPerTradePct.isFinite()) riskPerTradePct else 1.5).coerceIn(0.1, 20.0)
            val safeCapPct = (if (capitalPerTradePct.isFinite()) capitalPerTradePct else 30.0).coerceIn(1.0, 95.0)
            val maxRiskUsd = totalEquityUsd * (safeRiskPct / 100.0)
            val lossPerUnit = slDist * vpp
            val riskAmt = if (lossPerUnit.isFinite() && lossPerUnit > 1e-12) maxRiskUsd / lossPerUnit else 0.0

            val maxMarginUsd = min(
                availableBalanceUsd * 0.98,
                totalEquityUsd * (safeCapPct / 100.0)
            )
            val capAmt = if (marginPerUnit.isFinite() && marginPerUnit > 1e-12) (maxMarginUsd * effLev) / marginPerUnit else 0.0

            val rawAmt = min(riskAmt, capAmt)
            if (!rawAmt.isFinite() || rawAmt <= 0.0) return 0.0 to 0.0

            val minAmt = limits.minAmount.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val minCost = limits.minCost.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val sizedAmt = floorAmountToStep(rawAmt, limits.isLotUnit)
            if (sizedAmt < minAmt) return 0.0 to 0.0

            val notional = sizedAmt * marginPerUnit
            val marginReq = notional / effLev
            if (!notional.isFinite() || !marginReq.isFinite() || marginReq <= 0.0) return 0.0 to 0.0
            if (!limits.isLotUnit && notional < minCost) return 0.0 to 0.0
            if (marginReq > availableBalanceUsd + 1e-6) return 0.0 to 0.0

            return sizedAmt to marginReq
        }

        private fun floorAmountToStep(raw: Double, isLotUnit: Boolean): Double {
            if (!raw.isFinite() || raw <= 0.0) return 0.0
            if (isLotUnit) {
                return floor(raw * 100.0 + 1e-9) / 100.0
            }
            val decimals = when {
                raw >= 100.0 -> 2
                raw >= 1.0 -> 3
                raw >= 0.01 -> 4
                else -> 5
            }
            val factor = 10.0.pow(decimals)
            return floor(raw * factor + 1e-9) / factor
        }
    }

    private val priorityCryptoBaseSet: Set<String> by lazy {
        HashSet<String>(analysisEngine.priorityCryptoCoins.size).apply {
            for (coin in analysisEngine.priorityCryptoCoins) {
                val upper = coin.trim().uppercase(Locale.US)
                if (upper.isNotEmpty() && !analysisEngine.isStablecoin("$upper/USDT")) {
                    add(upper)
                }
            }
        }
    }

    private fun isPriorityCryptoBase(base: String): Boolean {
        if (base in priorityCryptoBaseSet) return true
        val unprefixed = when {
            base.startsWith("10000") && base.length > 5 -> base.drop(5)
            base.startsWith("1000") && base.length > 4 -> base.drop(4)
            base.startsWith("1M") && base.length > 2 -> base.drop(2)
            else -> ""
        }
        return unprefixed.isNotEmpty() && unprefixed in priorityCryptoBaseSet
    }

    fun normalizeSymbolForPlatform(raw: String, platform: TradingPlatform): String =
        analysisEngine.normalizeSymbol(raw, platform)

    fun evaluate(
        scannerResults: List<TradeRecommendation>,
        openPositions: List<PositionItem>,
        config: AutoBotConfig,
        platform: TradingPlatform,
        marketMode: MarketMode,
        leverage: Int,
        totalEquityUsd: Double,
        availableBalanceUsd: Double,
        limitsProvider: (symbol: String, refPrice: Double) -> MarketLimits,
        cooldownBySymbol: Map<String, Long> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
        autoEnabled: Boolean = true,
        recentHistory: List<TradeHistoryItem> = emptyList(),
        liveSpreadBySymbol: Map<String, Double> = emptyMap(),
        livePricesBySymbol: Map<String, Double> = emptyMap()
    ): AutoEvaluationResult {
        if (scannerResults.isEmpty()) {
            return AutoEvaluationResult(
                ordersToOpen = emptyList(),
                topCandidates = emptyList(),
                lastDecision = if (autoEnabled) {
                    "Chưa có dữ liệu quét thị trường để chọn kèo"
                } else {
                    "Auto Bot đang TẮT (Chế độ đánh tay)"
                }
            )
        }

        val allowedSet: Set<String> = if (config.allowedSymbols.isEmpty()) {
            emptySet()
        } else {
            HashSet<String>(config.allowedSymbols.size).apply {
                for (raw in config.allowedSymbols) {
                    val norm = normalizeSymbolForPlatform(raw, platform)
                    if (norm.isNotBlank()) add(norm)
                }
            }
        }

        val ranked = ArrayList<TradeRecommendation>(scannerResults.size)
        for (rec in scannerResults) {
            ranked.add(
                if (rec.autoRankScore > 0.0) rec
                else rec.copy(autoRankScore = analysisEngine.rankAutoScore(rec))
            )
        }
        ranked.sortWith(CANDIDATE_RANK_COMPARATOR)
        val maxCoins = config.maxCoins.coerceAtLeast(1)
        if (allowedSet.isEmpty() && ranked.size > maxCoins) {
            val prioritized = ArrayList<TradeRecommendation>(ranked.size)
            val excluded = ArrayList<TradeRecommendation>()
            for (rec in ranked) {
                val normSym = normalizeSymbolForPlatform(rec.symbol, platform)
                val isHardExcluded = !platform.isLotBased && (
                    analysisEngine.isStablecoin(normSym) ||
                        analysisEngine.isNonCryptoStockOrIndex(normSym)
                    )
                if (isHardExcluded) excluded.add(rec) else prioritized.add(rec)
            }
            ranked.clear()
            ranked.addAll(prioritized.take(maxCoins))
            if (ranked.size < maxCoins) {
                ranked.addAll(excluded.take(maxCoins - ranked.size))
            }
        }

        val openBases = HashSet<String>(openPositions.size + 4)
        val openSymbols = HashSet<String>(openPositions.size + 4)
        for (pos in openPositions) {
            openBases.add(extractBaseAsset(pos.symbol))
            openSymbols.add(normalizeSymbolForPlatform(pos.symbol, platform))
        }
        val slotsRemaining = (config.maxPositions.coerceAtLeast(1) - openPositions.size).coerceAtLeast(0)
        val openMarginUsed = openPositions.sumOf {
            if (it.marginUsed.isFinite() && it.marginUsed > 0.0) it.marginUsed else 0.0
        }
        val capitalBudget = config.resolveCapitalBudget(
            walletEquityUsd = totalEquityUsd,
            walletAvailableUsd = availableBalanceUsd,
            openMarginUsedUsd = openMarginUsed
        )
        val effectiveEquity = capitalBudget.effectiveEquityUsd
        var remainingBalance = capitalBudget.effectiveAvailableUsd
        val discipline = TradingDisciplineGuard.evaluate(
            history = recentHistory,
            config = config,
            effectiveEquityUsd = effectiveEquity,
            nowMs = nowMs
        )
        val topCandidatesList = ArrayList<AutoCandidate>(MAX_TOP_CANDIDATES)
        val orders = mutableListOf<AutoOrderDecision>()

        for (rec in ranked) {
            val normSym = normalizeSymbolForPlatform(rec.symbol, platform)
            val base = extractBaseAsset(normSym)
            val lastClosed = cooldownBySymbol[normSym] ?: cooldownBySymbol[rec.symbol.uppercase(Locale.US)] ?: 0L
            val effectiveCooldownMs = cooldownMsForTimeframe(rec.timeframe)
            val enforceCryptoLiquidity = config.enforceLiquidityFilter && !platform.isLotBased && allowedSet.isEmpty()
            val (resolvedTier, resolvedTierLabel) = analysisEngine.classifyTier(normSym, rec.volumeUsdt)
            val isPriorityCrypto = platform.isLotBased || isPriorityCryptoBase(base)
            val atrRatio = if (rec.atr.isFinite() && rec.atr > 0.0 && rec.currentPrice.isFinite() && rec.currentPrice > 0.0) {
                rec.atr / rec.currentPrice
            } else {
                0.0
            }
            val pillarGap = abs(rec.pillars.bullTotal - rec.pillars.bearTotal)
            val hasTugOfWarPillars = rec.pillars.bullTotal.isFinite() &&
                rec.pillars.bearTotal.isFinite() &&
                rec.pillars.bullTotal > 0.0 &&
                rec.pillars.bearTotal > 0.0 &&
                pillarGap < MIN_PILLAR_DIRECTIONAL_GAP
            val liveSpread = liveSpreadBySymbol[normSym] ?: liveSpreadBySymbol[rec.symbol.uppercase(Locale.US)] ?: 0.0
            val spreadWarn = if (config.enforcePlaybookGuards && liveSpread > 0.0) {
                TradingDisciplineGuard.checkSpreadTooWide(normSym, liveSpread, rec.atr)
            } else {
                null
            }

            val livePrice: Double? = (
                livePricesBySymbol[normSym]
                    ?: livePricesBySymbol[rec.symbol]
                    ?: livePricesBySymbol[rec.symbol.uppercase(Locale.US)]
                )?.takeIf { it.isFinite() && it > 0.0 }

            val preFreshnessSkip = when {
                discipline.isPaused ->
                    discipline.pauseReasonVi
                allowedSet.isNotEmpty() && normSym !in allowedSet ->
                    "Ngoài danh sách cặp cho phép"
                !platform.isLotBased && analysisEngine.isStablecoin(normSym) ->
                    "Bỏ qua cặp Stablecoin ($normSym)"
                !platform.isLotBased && allowedSet.isEmpty() && analysisEngine.isNonCryptoStockOrIndex(normSym) ->
                    "Binance thuần Crypto: bỏ qua mã cổ phiếu/chỉ số ($normSym)"
                normSym in openSymbols ->
                    "Đang có lệnh mở trên $normSym (Chặn DCA âm / trùng cặp)"
                base in openBases ->
                    "Anti-Overlap: Đã có lệnh cùng tài sản gốc ($base)"
                lastClosed > 0L && (nowMs - lastClosed) < effectiveCooldownMs ->
                    if (effectiveCooldownMs == SCALP_COOLDOWN_MS) {
                        "Đang hồi chiêu 2 phút sau khi đóng lệnh"
                    } else {
                        "Đang hồi chiêu 5 phút sau khi đóng lệnh"
                    }
                spreadWarn != null ->
                    spreadWarn
                config.enforcePlaybookGuards &&
                    rec.playbook.isM1EarlySignalOnly &&
                    rec.mtf.htfAlignment != "ALIGNED" ->
                    "Playbook M1: Khung 1M chỉ xem dấu hiệu sớm — yêu cầu đồng pha khung lớn"
                config.enforcePlaybookGuards &&
                    rec.playbook.isFakeBreakTrapFor(rec.recommendedSide) ->
                    "Playbook Cản: Bẫy phá giả (Fake Break / Trap) tại cản cứng"
                config.enforcePlaybookGuards &&
                    rec.playbook.chartPattern == "BROADENING_LOA" &&
                    !rec.playbook.patternCompleted ->
                    "Playbook Mẫu hình Loa (biên mở rộng) — đứng ngoài chờ break xác nhận"
                config.enforcePlaybookGuards &&
                    rec.playbook.isMidRangeChop ->
                    "Playbook Sideway: Giá kẹt giữa biên tích lũy (Mid-Range Chop) — đứng ngoài"
                enforceCryptoLiquidity &&
                    !rec.volumeUsdt.isFinite() ->
                    "Dữ liệu thanh khoản 24h không hợp lệ ($normSym)"
                enforceCryptoLiquidity &&
                    rec.volumeUsdt > 0.0 &&
                    config.minVolume24hUsd > 0.0 &&
                    rec.volumeUsdt < config.minVolume24hUsd ->
                    "Thanh khoản 24h thấp (\$${formatCompactM(rec.volumeUsdt)} < ngưỡng \$${formatCompactM(config.minVolume24hUsd)})"
                enforceCryptoLiquidity &&
                    resolvedTier >= 4 &&
                    !isPriorityCrypto &&
                    rec.volumeUsdt <= 0.0 ->
                    "Coin vốn hóa siêu nhỏ (Tier 4 - $base) chưa có thanh khoản 24h xác thực — chặn tránh coin rác"
                enforceCryptoLiquidity &&
                    !isPriorityCrypto &&
                    rec.volumeUsdt > 0.0 &&
                    rec.volumeUsdt < NON_PRIORITY_MIN_VOLUME_USD ->
                    "Coin ngoài nhóm ưu tiên ($base) thanh khoản chưa đủ mạnh (\$${formatCompactM(rec.volumeUsdt)} < \$${formatCompactM(NON_PRIORITY_MIN_VOLUME_USD)}) — tránh coin rác"
                enforceCryptoLiquidity &&
                    rec.rvol > 0.0 &&
                    config.minRvol > 0.0 &&
                    rec.rvol < config.minRvol &&
                    rec.volumeUsdt > 0.0 &&
                    rec.volumeUsdt < 150_000_000.0 ->
                    "RVOL phiên thấp (${String.format(Locale.US, "%.2fx", rec.rvol)} < ${String.format(Locale.US, "%.2fx", config.minRvol)})"
                marketMode == MarketMode.SPOT &&
                    (rec.recommendedSide == TradeSide.SHORT || rec.isSpotDowntrend || analysisEngine.isDowntrend(rec)) ->
                    "SPOT: Chặn lệnh SHORT / Xu hướng giảm"
                config.mtfFilterMode == MtfFilterMode.STRICT_HTF_ALIGN &&
                    rec.mtf.snapshots.isNotEmpty() &&
                    rec.mtf.htfAlignment == "COUNTER_TREND" ->
                    "Đa khung MTF: Ngược xu hướng khung lớn (${rec.mtf.alignmentLabelVi})"
                rec.isOverextended ->
                    "Anti-FOMO: Giá giãn quá xa EMA21"
                atrRatio.isFinite() && atrRatio > MAX_VOLATILITY_ATR_RATIO ->
                    "Biến động bơm xả cực đoan (ATR ${String.format(Locale.US, "%.1f", atrRatio * 100.0)}% > 8.5%/nến) — bỏ qua coin rủi ro cao"
                hasTugOfWarPillars ->
                    "Tín hiệu Mua/Bán giằng co (chênh lệch ${String.format(Locale.US, "%.1f", pillarGap)} điểm < 8.0) — chờ xu hướng rõ ràng"
                !rec.rrRatio.isFinite() || rec.rrRatio < MIN_PLAN_RR_RATIO ->
                    "Tỷ lệ R:R kế hoạch quá thấp (1:${String.format(Locale.US, "%.2f", if (rec.rrRatio.isFinite()) rec.rrRatio else 0.0)} < 1:1.35)"
                rec.confluenceScore < config.minConfluenceScore ->
                    if (rec.winProbability >= config.minWinProbability) {
                        "Điểm hợp lưu ${rec.confluenceScore} < ${config.minConfluenceScore} (dù Win ${rec.winProbability}% ≥ ${config.minWinProbability}%)"
                    } else {
                        "Hợp lưu ${rec.confluenceScore} < ngưỡng ${config.minConfluenceScore}"
                    }
                rec.winProbability < config.minWinProbability ->
                    "Xác suất ${rec.winProbability}% < ngưỡng ${config.minWinProbability}%"
                !rec.currentPrice.isFinite() || rec.currentPrice <= 0.0 ||
                    !rec.stopLoss.isFinite() || rec.stopLoss <= 0.0 ||
                    !rec.tp2Price.isFinite() || rec.tp2Price <= 0.0 ->
                    "Thiếu thông số Entry/SL/TP hợp lệ"
                else -> ""
            }

            val skipReason = if (preFreshnessSkip.isNotEmpty()) {
                preFreshnessSkip
            } else {
                val freshness = EntryFreshnessGuard.evaluateCandidateFreshness(rec, livePrice, nowMs)
                if (!freshness.isFresh) freshness.reasonVi else ""
            }

            var finalEligible = skipReason.isEmpty()
            var finalSkip = skipReason

            if (finalEligible && autoEnabled) {
                if (orders.size >= slotsRemaining) {
                    finalEligible = false
                    finalSkip = if (slotsRemaining == 0) {
                        "Đủ ${openPositions.size}/${config.maxPositions} lệnh — Không xếp hàng chờ (quét kèo mới khi trống slot)"
                    } else {
                        "Đã chọn đủ slot trống — Không lưu hàng chờ"
                    }
                } else if (capitalBudget.isCapped && remainingBalance <= 0.0) {
                    finalEligible = false
                    finalSkip = "Đã dùng hết vốn cấp cho Bot (${String.format(Locale.US, "%.2f", capitalBudget.allocatedCapUsd)} USD/USDT)"
                } else {
                    val entryPrice = livePrice ?: rec.currentPrice
                    val limits = limitsProvider(normSym, entryPrice)
                    val (amount, marginReq) = computeDualCapAmount(
                        totalEquityUsd = effectiveEquity,
                        availableBalanceUsd = remainingBalance,
                        entryPrice = entryPrice,
                        stopLoss = rec.stopLoss,
                        leverage = leverage,
                        marketMode = marketMode,
                        limits = limits,
                        riskPerTradePct = config.riskPerTradePct,
                        capitalPerTradePct = config.capitalPerTradePct
                    )
                    if (amount <= 0.0 || marginReq <= 0.0) {
                        finalEligible = false
                        val exhaustedAllocatedCap = capitalBudget.isCapped && (
                            remainingBalance <= 0.0 ||
                                (remainingBalance < effectiveEquity && computeDualCapAmount(
                                    totalEquityUsd = effectiveEquity,
                                    availableBalanceUsd = effectiveEquity,
                                    entryPrice = entryPrice,
                                    stopLoss = rec.stopLoss,
                                    leverage = leverage,
                                    marketMode = marketMode,
                                    limits = limits,
                                    riskPerTradePct = config.riskPerTradePct,
                                    capitalPerTradePct = config.capitalPerTradePct
                                ).first > 0.0)
                            )
                        finalSkip = if (exhaustedAllocatedCap) {
                            "Đã dùng hết vốn cấp cho Bot (${String.format(Locale.US, "%.2f", capitalBudget.allocatedCapUsd)} USD/USDT)"
                        } else {
                            "Khối lượng Dual-Cap dưới mức tối thiểu hoặc thiếu ký quỹ"
                        }
                    } else {
                        orders.add(
                            AutoOrderDecision(
                                recommendation = rec.copy(symbol = normSym),
                                amount = amount,
                                entryPrice = entryPrice,
                                stopLoss = rec.stopLoss,
                                takeProfit = rec.tp2Price,
                                tp1Price = rec.tp1Price,
                                tp3Price = rec.tp3Price,
                                marginRequired = marginReq,
                                reason = "AutoBot [${rec.signalGrade}] Score ${rec.confluenceScore} | Win ${rec.winProbability}%"
                            )
                        )
                        remainingBalance = (remainingBalance - marginReq).coerceAtLeast(0.0)
                        openBases.add(base)
                        openSymbols.add(normSym)
                    }
                }
            }

            if (topCandidatesList.size < MAX_TOP_CANDIDATES) {
                topCandidatesList.add(
                    AutoCandidate(
                        symbol = normSym,
                        side = rec.recommendedSide,
                        confluenceScore = rec.confluenceScore,
                        winProbability = rec.winProbability,
                        signalGrade = rec.signalGrade,
                        capTier = resolvedTier,
                        capTierLabel = resolvedTierLabel,
                        autoRankScore = rec.autoRankScore,
                        eligible = finalEligible,
                        skipReason = if (finalEligible) "Đạt chuẩn vào lệnh" else finalSkip
                    )
                )
            }
        }

        val decisionSummary = when {
            !autoEnabled -> "Auto Bot đang TẮT (Chế độ đánh tay)"
            discipline.isPaused -> discipline.pauseReasonVi
            orders.isNotEmpty() -> {
                val names = orders.joinToString(", ") { "${it.recommendation.recommendedSide.id} ${it.recommendation.symbol}" }
                "AutoBot chọn mở ${orders.size} lệnh: $names"
            }
            slotsRemaining == 0 ->
                "Đã đạt giới hạn ${openPositions.size}/${config.maxPositions} vị thế — Không xếp hàng chờ, sẽ quét kèo tươi khi trống slot"
            else -> {
                val topReason = topCandidatesList.firstOrNull()?.let { "${it.symbol}: ${it.skipReason}" }
                    ?: "Không có kèo đạt ngưỡng"
                "Chưa có kèo đạt chuẩn ($topReason)"
            }
        }

        return AutoEvaluationResult(
            ordersToOpen = orders,
            topCandidates = topCandidatesList,
            lastDecision = decisionSummary
        )
    }
}
