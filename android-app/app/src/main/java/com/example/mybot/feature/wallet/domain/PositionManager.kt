package com.example.mybot.feature.wallet.domain

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.PendingBreakevenRequest
import com.example.mybot.core.contracts.PositionEnginePort
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.StopLossHistoryEntry
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Pure-Kotlin thread-safe multi-position risk & settlement engine implementing [PositionEnginePort].
 * Preserves 100% of audited math invariants:
 * - Crypto Coin units & Exness/MT5 Lot contract sizes (Gold XAU/USD = 100 oz, Forex = 100,000 units)
 * - Dynamic USD/XXX FX value-per-point conversion (USD/JPY, USD/CAD, USD/CHF)
 * - 3-second anti-spike guard after entry
 * - Automatic TP1 Breakeven SL relocation
 * - Live exchange position merge without losing local SL/TP protection levels
 */
class PositionManager(
    initialBalance: Double = 10000.0
) : PositionEnginePort {

    companion object {
        const val ANTI_SPIKE_GUARD_MS = 3_000L
        const val MAX_SINGLE_TICK_RATIO = 3.0
        const val MIN_SINGLE_TICK_RATIO = 1.0 / 3.0
        const val BREAKEVEN_PROMPT_TIMEOUT_SECONDS = 15
        const val BREAKEVEN_PROMPT_TIMEOUT_MS = BREAKEVEN_PROMPT_TIMEOUT_SECONDS * 1_000L
        private const val MAX_HISTORY_ITEMS = 200
        private const val MAX_SL_HISTORY_ITEMS = 50

        /**
         * Pure single-tick phantom/corrupt price anomaly detector.
         *
         * Rejects non-finite, non-positive, or impossible instantaneous single-tick jumps
         * (`> 3.0x` or `< 1/3x` relative to the position's last valid [PositionItem.markPrice],
         * falling back to [PositionItem.entryPrice] when `markPrice <= 0`).
         * Guards against corrupt fallback ticks (e.g., `0.04409 -> 100.00` = `2268x` or
         * `1.8144 -> 100.00` = `55.1x`) causing fake PnL or instant phantom SL/TP closures.
         */
        fun isAnomalousSingleTickPrice(position: PositionItem, candidatePrice: Double): Boolean {
            if (!candidatePrice.isFinite() || candidatePrice <= 0.0) return true
            val markRef = position.markPrice.takeIf { it.isFinite() && it > 0.0 }
            val entryRef = position.entryPrice.takeIf { it.isFinite() && it > 0.0 }
            val ref = markRef ?: entryRef ?: return true
            val ratio = candidatePrice / ref
            if (!ratio.isFinite() || ratio > MAX_SINGLE_TICK_RATIO || ratio < MIN_SINGLE_TICK_RATIO) {
                return true
            }
            return false
        }
    }

    fun isAnomalousSingleTickPrice(position: PositionItem, candidatePrice: Double): Boolean =
        Companion.isAnomalousSingleTickPrice(position, candidatePrice)

    private val lock = Any()
    private val idCounter = AtomicLong(0L)
    private val positions = mutableListOf<PositionItem>()
    private val history = mutableListOf<TradeHistoryItem>()
    private val timestampFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)
    }

    @Volatile
    override var walletBalance: Double = initialBalance.coerceAtLeast(0.0)
        private set

    @Volatile
    override var realizedPnlTotal: Double = 0.0
        private set

    override fun restoreState(
        balance: Double,
        realizedPnl: Double,
        restoredPositions: List<PositionItem>,
        restoredHistory: List<TradeHistoryItem>
    ) {
        synchronized(lock) {
            walletBalance = balance.takeIf { it.isFinite() && it >= 0.0 } ?: 10000.0
            realizedPnlTotal = realizedPnl.takeIf { it.isFinite() } ?: 0.0
            positions.clear()
            positions.addAll(restoredPositions)
            history.clear()
            history.addAll(restoredHistory.take(MAX_HISTORY_ITEMS))
        }
    }

    override fun setWalletBalance(newBalance: Double) = synchronized(lock) {
        if (newBalance.isFinite() && newBalance >= 0.0) {
            walletBalance = newBalance
        }
    }

    override fun resetAccount(targetBalance: Double) = synchronized(lock) {
        walletBalance = (if (targetBalance.isFinite()) targetBalance else 10000.0).coerceIn(10.0, 100_000_000.0)
        realizedPnlTotal = 0.0
        positions.clear()
        history.clear()
    }

    override fun snapshotPositions(): List<PositionItem> = synchronized(lock) { positions.toList() }

    override fun snapshotHistory(): List<TradeHistoryItem> = synchronized(lock) { history.toList() }

    override fun getPositionById(positionId: String): PositionItem? = synchronized(lock) {
        positions.firstOrNull { it.id == positionId }
    }

    override fun availableBalance(): Double = synchronized(lock) {
        val marginUsed = positions.sumOf { it.marginUsed }
        (walletBalance - marginUsed).coerceAtLeast(0.0)
    }

    override fun mergeSyncedExchangePositions(exchangePositions: List<PositionItem>) {
        synchronized(lock) {
            val existingByKey = LinkedHashMap<Pair<String, TradeSide>, PositionItem>()
            for (p in positions) {
                existingByKey[p.symbol.uppercase(Locale.US) to p.side] = p
            }

            val syncedKeys = HashSet<Pair<String, TradeSide>>()
            val merged = mutableListOf<PositionItem>()

            for (ex in exchangePositions) {
                val key = ex.symbol.uppercase(Locale.US) to ex.side
                syncedKeys.add(key)
                val prev = existingByKey[key]
                if (prev != null) {
                    val mergedSl = when {
                        ex.stopLoss > 0.0 && prev.stopLoss > 0.0 && (prev.trailingActivated || prev.breakevenActivated) -> {
                            if (ex.side == TradeSide.LONG) {
                                maxOf(ex.stopLoss, prev.stopLoss)
                            } else {
                                minOf(ex.stopLoss, prev.stopLoss)
                            }
                        }
                        ex.stopLoss > 0.0 -> ex.stopLoss
                        else -> prev.stopLoss
                    }
                    val beTol = ex.entryPrice * 1e-6
                    val exSlIsRiskSide = ex.stopLoss > 0.0 && (
                        (ex.side == TradeSide.LONG && ex.stopLoss < ex.entryPrice - beTol) ||
                            (ex.side == TradeSide.SHORT && ex.stopLoss > ex.entryPrice + beTol)
                        )
                    val resolvedInitialSl = when {
                        prev.initialStopLoss > 0.0 -> prev.initialStopLoss
                        prev.trailingActivated || prev.breakevenActivated -> 0.0
                        exSlIsRiskSide -> ex.stopLoss
                        else -> 0.0
                    }
                    val mergedIsBe = mergedSl > 0.0 && abs(mergedSl - ex.entryPrice) <= beTol
                    val mergedIsStrictProfit = mergedSl > 0.0 && (
                        (ex.side == TradeSide.LONG && mergedSl > ex.entryPrice + beTol) ||
                            (ex.side == TradeSide.SHORT && mergedSl < ex.entryPrice - beTol)
                        )
                    val mergedIsBeOrProfit = mergedIsBe || mergedIsStrictProfit
                    val resolvedBe = prev.breakevenActivated || mergedIsBeOrProfit
                    val resolvedTrailing: Boolean
                    val resolvedReason: String
                    when {
                        !prev.breakevenActivated && mergedIsStrictProfit -> {
                            resolvedTrailing = true
                            resolvedReason = if (prev.trailingReason.isBlank() || prev.trailingReason.startsWith("Giảm Rủi Ro")) {
                                "Khóa Lãi (Sàn)"
                            } else {
                                prev.trailingReason
                            }
                        }
                        !prev.breakevenActivated && mergedIsBe -> {
                            resolvedTrailing = false
                            resolvedReason = ""
                        }
                        else -> {
                            resolvedTrailing = prev.trailingActivated
                            resolvedReason = prev.trailingReason
                        }
                    }
                    val mergedSlHistory = if (mergedSl > 0.0 && abs(mergedSl - prev.stopLoss) > ex.entryPrice * 1e-8) {
                        val syncNowMs = System.currentTimeMillis()
                        val triggerRef = ex.markPrice.takeIf { it.isFinite() && it > 0.0 } ?: ex.entryPrice
                        val vppAtSl = computeDynamicValuePerPoint(ex, mergedSl)
                        val mergedIsRiskSide = !mergedIsBeOrProfit
                        val lockedUsd = if (mergedIsStrictProfit) {
                            abs(mergedSl - ex.entryPrice) * ex.amount * vppAtSl
                        } else {
                            0.0
                        }
                        val residualUsd = if (mergedIsRiskSide) {
                            abs(ex.entryPrice - mergedSl) * ex.amount * vppAtSl
                        } else {
                            0.0
                        }
                        appendSlHistory(
                            prev.slHistory,
                            StopLossHistoryEntry(
                                timestampMs = syncNowMs,
                                timeText = formatTimestamp(syncNowMs),
                                oldStopLoss = prev.stopLoss,
                                newStopLoss = mergedSl,
                                triggerPrice = triggerRef,
                                stageLabel = resolvedReason.ifBlank {
                                    if (mergedIsBe) "Hòa Vốn (Sàn)" else "Đồng Bộ Sàn"
                                },
                                reasonVi = "Đồng bộ mức SL cập nhật từ sàn giao dịch",
                                lockedProfitUsd = lockedUsd,
                                residualRiskUsd = residualUsd,
                                isRiskReductionOnly = mergedIsRiskSide
                            )
                        )
                    } else {
                        prev.slHistory
                    }
                    merged.add(
                        ex.copy(
                            stopLoss = mergedSl,
                            initialStopLoss = resolvedInitialSl,
                            tp1Price = if (ex.tp1Price > 0.0) ex.tp1Price else prev.tp1Price,
                            takeProfit = if (ex.takeProfit > 0.0) ex.takeProfit else prev.takeProfit,
                            tp3Price = if (ex.tp3Price > 0.0) ex.tp3Price else prev.tp3Price,
                            breakevenActivated = resolvedBe,
                            trailingActivated = resolvedTrailing,
                            trailingReason = resolvedReason,
                            entryTime = prev.entryTime.ifBlank { ex.entryTime },
                            entryTimestampMs = if (prev.entryTimestampMs > 0L) prev.entryTimestampMs else ex.entryTimestampMs,
                            syncedFromExchange = true,
                            entryTimeframe = prev.entryTimeframe.ifBlank { ex.entryTimeframe },
                            exchangeStopOrderId = ex.exchangeStopOrderId.ifBlank { prev.exchangeStopOrderId },
                            exchangeTakeProfitOrderId = ex.exchangeTakeProfitOrderId.ifBlank { prev.exchangeTakeProfitOrderId },
                            slHistory = mergedSlHistory,
                            breakevenPromptDeclined = prev.breakevenPromptDeclined || ex.breakevenPromptDeclined
                        )
                    )
                } else {
                    val beTol = ex.entryPrice * 1e-6
                    val exSlIsRiskSide = ex.stopLoss > 0.0 && (
                        (ex.side == TradeSide.LONG && ex.stopLoss < ex.entryPrice - beTol) ||
                            (ex.side == TradeSide.SHORT && ex.stopLoss > ex.entryPrice + beTol)
                        )
                    val exSlIsStrictProfit = ex.stopLoss > 0.0 && (
                        (ex.side == TradeSide.LONG && ex.stopLoss > ex.entryPrice + beTol) ||
                            (ex.side == TradeSide.SHORT && ex.stopLoss < ex.entryPrice - beTol)
                        )
                    val exSlIsBeOrProfit = ex.stopLoss > 0.0 && !exSlIsRiskSide
                    val cleanInitialSl = when {
                        ex.initialStopLoss > 0.0 && (
                            (ex.side == TradeSide.LONG && ex.initialStopLoss < ex.entryPrice - beTol) ||
                                (ex.side == TradeSide.SHORT && ex.initialStopLoss > ex.entryPrice + beTol)
                            ) -> ex.initialStopLoss
                        exSlIsRiskSide -> ex.stopLoss
                        else -> 0.0
                    }
                    val initialSyncedSlHistory = when {
                        ex.slHistory.isNotEmpty() -> ex.slHistory
                        ex.stopLoss > 0.0 -> {
                            val syncNowMs = if (ex.entryTimestampMs > 0L) ex.entryTimestampMs else System.currentTimeMillis()
                            val syncTimeStr = ex.entryTime.ifBlank { formatTimestamp(syncNowMs) }
                            val triggerRef = ex.markPrice.takeIf { it.isFinite() && it > 0.0 } ?: ex.entryPrice
                            val vppAtSl = computeDynamicValuePerPoint(ex, ex.stopLoss)
                            val lockedUsd = if (exSlIsStrictProfit) {
                                abs(ex.stopLoss - ex.entryPrice) * ex.amount * vppAtSl
                            } else {
                                0.0
                            }
                            val residualUsd = if (exSlIsRiskSide) {
                                abs(ex.entryPrice - ex.stopLoss) * ex.amount * vppAtSl
                            } else {
                                0.0
                            }
                            listOf(
                                StopLossHistoryEntry(
                                    timestampMs = syncNowMs,
                                    timeText = syncTimeStr,
                                    oldStopLoss = 0.0,
                                    newStopLoss = ex.stopLoss,
                                    triggerPrice = triggerRef,
                                    stageLabel = "Đồng Bộ Sàn",
                                    reasonVi = "Đồng bộ mức SL cập nhật từ sàn giao dịch",
                                    lockedProfitUsd = lockedUsd,
                                    residualRiskUsd = residualUsd,
                                    isRiskReductionOnly = exSlIsRiskSide
                                )
                            )
                        }
                        else -> emptyList()
                    }
                    merged.add(
                        ex.copy(
                            initialStopLoss = cleanInitialSl,
                            breakevenActivated = ex.breakevenActivated || exSlIsBeOrProfit,
                            trailingActivated = ex.trailingActivated || exSlIsStrictProfit,
                            trailingReason = if (exSlIsStrictProfit && ex.trailingReason.isBlank()) "Khóa Lãi (Sàn)" else ex.trailingReason,
                            syncedFromExchange = true,
                            slHistory = initialSyncedSlHistory
                        )
                    )
                }
            }

            // Retain local non-synced positions that are not represented in exchangePositions
            for (p in positions) {
                val key = p.symbol.uppercase(Locale.US) to p.side
                if (!p.syncedFromExchange && key !in syncedKeys) {
                    merged.add(p)
                }
            }

            positions.clear()
            positions.addAll(merged)
        }
    }

    override fun openPosition(
        symbol: String,
        side: TradeSide,
        marketMode: MarketMode,
        leverage: Int,
        amount: Double,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit: Double,
        limits: MarketLimits,
        tp1Price: Double,
        tp3Price: Double,
        quoteCurrency: String,
        entryOrderId: String,
        syncedFromExchange: Boolean,
        nowMs: Long,
        entryTimeframe: String
    ): AppResult<PositionItem> = synchronized(lock) {
        if (marketMode == MarketMode.SPOT && side == TradeSide.SHORT) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "SPOT mode does not allow SHORT",
                    userMessage = "Chế độ SPOT không hỗ trợ lệnh SHORT! Hãy chuyển sang FUTURES."
                )
            )
        }
        if (!amount.isFinite() || amount <= 0.0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Invalid order amount: $amount",
                    userMessage = "Khối lượng đặt lệnh phải lớn hơn 0."
                )
            )
        }
        if (!entryPrice.isFinite() || entryPrice <= 0.0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Invalid entry price: $entryPrice",
                    userMessage = "Giá vào lệnh không hợp lệ."
                )
            )
        }

        if (side == TradeSide.LONG) {
            if (stopLoss > 0.0 && stopLoss >= entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG stopLoss ($stopLoss) >= entry ($entryPrice)",
                        userMessage = "Stop Loss lệnh LONG (${PriceFormatter.formatSmartPrice(stopLoss)}) phải thấp hơn giá vào (${PriceFormatter.formatSmartPrice(entryPrice)})!"
                    )
                )
            }
            if (takeProfit > 0.0 && takeProfit <= entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG takeProfit ($takeProfit) <= entry ($entryPrice)",
                        userMessage = "Take Profit lệnh LONG (${PriceFormatter.formatSmartPrice(takeProfit)}) phải cao hơn giá vào (${PriceFormatter.formatSmartPrice(entryPrice)})!"
                    )
                )
            }
        } else {
            if (stopLoss > 0.0 && stopLoss <= entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT stopLoss ($stopLoss) <= entry ($entryPrice)",
                        userMessage = "Stop Loss lệnh SHORT (${PriceFormatter.formatSmartPrice(stopLoss)}) phải cao hơn giá vào (${PriceFormatter.formatSmartPrice(entryPrice)})!"
                    )
                )
            }
            if (takeProfit > 0.0 && takeProfit >= entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT takeProfit ($takeProfit) >= entry ($entryPrice)",
                        userMessage = "Take Profit lệnh SHORT (${PriceFormatter.formatSmartPrice(takeProfit)}) phải thấp hơn giá vào (${PriceFormatter.formatSmartPrice(entryPrice)})!"
                    )
                )
            }
        }

        val effLev = if (marketMode == MarketMode.SPOT) 1 else leverage.coerceIn(1, 100)
        val contractSize = limits.contractSize.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val valuePerPoint = limits.valuePerPoint.takeIf { it.isFinite() && it > 0.0 } ?: contractSize
        val marginPerUnit = limits.marginPerUnit.takeIf { it.isFinite() && it > 0.0 }
            ?: (entryPrice * contractSize)

        val notional = amount * marginPerUnit
        val margin = notional / effLev
        val avail = (walletBalance - positions.sumOf { it.marginUsed }).coerceAtLeast(0.0)

        if (margin > avail + 1e-4) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Insufficient margin: required=$margin available=$avail",
                    userMessage = "Không đủ số dư khả dụng! Cần ký quỹ \$${PriceFormatter.formatUsdt(margin)} nhưng chỉ còn \$${PriceFormatter.formatUsdt(avail)}."
                )
            )
        }

        val resolvedTp1 = when {
            tp1Price > 0.0 -> tp1Price
            takeProfit > 0.0 -> PriceFormatter.roundPrice(symbol, entryPrice + (takeProfit - entryPrice) * 0.5)
            else -> 0.0
        }
        val resolvedTp3 = when {
            tp3Price > 0.0 -> tp3Price
            takeProfit > 0.0 -> PriceFormatter.roundPrice(symbol, entryPrice + (takeProfit - entryPrice) * 1.5)
            else -> 0.0
        }

        val liqPrice = if (marketMode == MarketMode.SPOT) {
            0.0
        } else {
            val moveToLiq = (margin * 0.90) / (amount * valuePerPoint).coerceAtLeast(1e-9)
            val rawLiq = if (side == TradeSide.LONG) {
                (entryPrice - moveToLiq).coerceAtLeast(0.0)
            } else {
                entryPrice + moveToLiq
            }
            PriceFormatter.roundPrice(symbol, rawLiq)
        }

        val cleanSymbol = symbol.trim().uppercase(Locale.US)
        val entryTimeStr = formatTimestamp(nowMs)
        val initialSlHistory = if (stopLoss.isFinite() && stopLoss > 0.0) {
            val vppAtSl = if (limits.isLotUnit && cleanSymbol.startsWith("USD/")) {
                contractSize / stopLoss
            } else {
                valuePerPoint
            }
            listOf(
                StopLossHistoryEntry(
                    timestampMs = nowMs,
                    timeText = entryTimeStr,
                    oldStopLoss = 0.0,
                    newStopLoss = stopLoss,
                    triggerPrice = entryPrice,
                    stageLabel = "SL Khởi Tạo",
                    reasonVi = "Mức cắt lỗ ban đầu khi mở vị thế",
                    lockedProfitUsd = 0.0,
                    residualRiskUsd = abs(entryPrice - stopLoss) * amount * vppAtSl,
                    isRiskReductionOnly = true
                )
            )
        } else {
            emptyList()
        }

        val pos = PositionItem(
            id = "pos_${nowMs}_${idCounter.incrementAndGet()}",
            symbol = cleanSymbol,
            side = side,
            marketMode = marketMode,
            leverage = effLev,
            amount = amount,
            entryPrice = entryPrice,
            markPrice = entryPrice,
            liqPrice = liqPrice,
            stopLoss = stopLoss,
            initialStopLoss = stopLoss,
            tp1Price = resolvedTp1,
            takeProfit = takeProfit,
            tp3Price = resolvedTp3,
            marginUsed = margin,
            notionalValue = notional,
            contractSize = contractSize,
            valuePerPoint = valuePerPoint,
            quoteCurrency = quoteCurrency,
            isLotUnit = limits.isLotUnit,
            breakevenActivated = false,
            entryOrderId = entryOrderId,
            entryTime = entryTimeStr,
            entryTimestampMs = nowMs,
            syncedFromExchange = syncedFromExchange,
            entryTimeframe = entryTimeframe.trim().lowercase(Locale.US),
            slHistory = initialSlHistory
        )
        positions.add(0, pos)
        AppResult.Success(pos)
    }

    override fun closePosition(
        positionId: String,
        exitPrice: Double,
        reason: String,
        nowMs: Long
    ): AppResult<Pair<PositionItem, TradeHistoryItem>> = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế #$positionId."
                )
            )
        }
        val pos = positions.removeAt(idx)
        val safeExit = exitPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.markPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.entryPrice

        val effectiveVpp = computeDynamicValuePerPoint(pos, safeExit)
        val diff = if (pos.side == TradeSide.LONG) (safeExit - pos.entryPrice) else (pos.entryPrice - safeExit)
        val pnlUsd = diff * pos.amount * effectiveVpp
        val roePct = if (pos.marginUsed > 0.0) (pnlUsd / pos.marginUsed) * 100.0 else 0.0

        walletBalance = (walletBalance + pnlUsd).coerceAtLeast(0.0)
        realizedPnlTotal += pnlUsd

        val item = TradeHistoryItem(
            id = "hist_${nowMs}_${idCounter.incrementAndGet()}",
            symbol = pos.symbol,
            side = pos.side,
            marketMode = pos.marketMode,
            leverage = pos.leverage,
            amount = pos.amount,
            marginUsed = pos.marginUsed,
            entryPrice = pos.entryPrice,
            exitPrice = safeExit,
            pnlUsd = pnlUsd,
            roePct = roePct,
            balanceAfter = walletBalance,
            quoteCurrency = pos.quoteCurrency,
            isLotUnit = pos.isLotUnit,
            entryTime = pos.entryTime,
            closeTime = formatTimestamp(nowMs),
            reason = reason,
            slHistory = pos.slHistory,
            closeTimestampMs = nowMs
        )
        history.add(0, item)
        while (history.size > MAX_HISTORY_ITEMS) {
            history.removeAt(history.lastIndex)
        }
        AppResult.Success(pos to item)
    }

    override fun closeAllPositions(
        pricesBySymbol: Map<String, Double>,
        reason: String,
        nowMs: Long
    ): List<Pair<PositionItem, TradeHistoryItem>> = synchronized(lock) {
        val ids = positions.map { it.id }
        val results = mutableListOf<Pair<PositionItem, TradeHistoryItem>>()
        for (id in ids) {
            val pos = positions.firstOrNull { it.id == id } ?: continue
            val candidate = pricesBySymbol[pos.symbol]
                ?: pricesBySymbol[pos.symbol.uppercase(Locale.US)]
            val exitPrice = if (candidate != null && !isAnomalousSingleTickPrice(pos, candidate)) {
                candidate
            } else {
                pos.markPrice
            }
            val res = closePosition(id, exitPrice, reason, nowMs)
            if (res is AppResult.Success) {
                results.add(res.data)
            }
        }
        results
    }

    override fun moveSlToBreakeven(
        positionId: String,
        livePrice: Double,
        stageLabel: String,
        reasonVi: String
    ): AppResult<String> = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế #$positionId."
                )
            )
        }
        val pos = positions[idx]
        val checkPrice = livePrice.takeIf { it.isFinite() && it > 0.0 } ?: pos.markPrice
        if (checkPrice > 0.0) {
            if (pos.side == TradeSide.LONG && checkPrice < pos.entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "Price below entry for LONG breakeven",
                        userMessage = "Giá hiện tại đang thấp hơn Entry (${PriceFormatter.formatSmartPrice(pos.entryPrice)}) — chưa thể dời SL hòa vốn!"
                    )
                )
            }
            if (pos.side == TradeSide.SHORT && checkPrice > pos.entryPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "Price above entry for SHORT breakeven",
                        userMessage = "Giá hiện tại đang cao hơn Entry (${PriceFormatter.formatSmartPrice(pos.entryPrice)}) — chưa thể dời SL hòa vốn!"
                    )
                )
            }
        }
        val nowMs = System.currentTimeMillis()
        val triggerRef = if (checkPrice > 0.0) checkPrice else pos.entryPrice
        val safeStageLabel = stageLabel.trim().ifBlank { "Dời Hòa Vốn (Tay)" }
        val safeReasonVi = reasonVi.trim().ifBlank { "Người dùng bấm nút Hòa Vốn thủ công" }
        val updatedSlHistory = if (abs(pos.stopLoss - pos.entryPrice) > pos.entryPrice * 1e-9) {
            appendSlHistory(
                pos.slHistory,
                StopLossHistoryEntry(
                    timestampMs = nowMs,
                    timeText = formatTimestamp(nowMs),
                    oldStopLoss = pos.stopLoss,
                    newStopLoss = pos.entryPrice,
                    triggerPrice = triggerRef,
                    stageLabel = safeStageLabel,
                    reasonVi = safeReasonVi,
                    lockedProfitUsd = 0.0,
                    residualRiskUsd = 0.0,
                    isRiskReductionOnly = false
                )
            )
        } else {
            pos.slHistory
        }
        positions[idx] = pos.copy(
            stopLoss = pos.entryPrice,
            breakevenActivated = true,
            trailingActivated = false,
            trailingReason = "",
            slHistory = updatedSlHistory
        )
        AppResult.Success(
            "Đã dời SL ${pos.symbol} về hòa vốn @ ${PriceFormatter.formatSmartPrice(pos.entryPrice)}"
        )
    }

    override fun updatePositionTpSl(
        positionId: String,
        newSl: Double,
        newTp: Double,
        livePrice: Double
    ): AppResult<String> = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế #$positionId."
                )
            )
        }
        val pos = positions[idx]
        val ref = livePrice.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.markPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.entryPrice

        val targetSl = if (newSl.isFinite() && newSl > 0.0) newSl else pos.stopLoss
        val targetTp = if (newTp.isFinite() && newTp > 0.0) newTp else pos.takeProfit

        if (pos.side == TradeSide.LONG) {
            if (newSl > 0.0 && newSl >= ref) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG SL >= markPrice",
                        userMessage = "SL lệnh LONG (${PriceFormatter.formatSmartPrice(newSl)}) phải thấp hơn giá hiện tại (${PriceFormatter.formatSmartPrice(ref)})!"
                    )
                )
            }
            if (newTp > 0.0 && newTp <= ref) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG TP <= markPrice",
                        userMessage = "TP lệnh LONG (${PriceFormatter.formatSmartPrice(newTp)}) phải cao hơn giá hiện tại (${PriceFormatter.formatSmartPrice(ref)})!"
                    )
                )
            }
        } else {
            if (newSl > 0.0 && newSl <= ref) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT SL <= markPrice",
                        userMessage = "SL lệnh SHORT (${PriceFormatter.formatSmartPrice(newSl)}) phải cao hơn giá hiện tại (${PriceFormatter.formatSmartPrice(ref)})!"
                    )
                )
            }
            if (newTp > 0.0 && newTp >= ref) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT TP >= markPrice",
                        userMessage = "TP lệnh SHORT (${PriceFormatter.formatSmartPrice(newTp)}) phải thấp hơn giá hiện tại (${PriceFormatter.formatSmartPrice(ref)})!"
                    )
                )
            }
        }

        val beTol = pos.entryPrice * 1e-6
        val isBe = targetSl > 0.0 && abs(targetSl - pos.entryPrice) <= beTol
        val isStrictProfitSl = targetSl > 0.0 && (
            (pos.side == TradeSide.LONG && targetSl > pos.entryPrice + beTol) ||
                (pos.side == TradeSide.SHORT && targetSl < pos.entryPrice - beTol)
            )
        val isBeOrProfit = isBe || isStrictProfitSl
        val isRiskSideSl = newSl > 0.0 && (
            (pos.side == TradeSide.LONG && targetSl < pos.entryPrice - beTol) ||
                (pos.side == TradeSide.SHORT && targetSl > pos.entryPrice + beTol)
            )
        val resolvedInitialSl = if (pos.initialStopLoss <= 0.0 && isRiskSideSl) {
            targetSl
        } else {
            pos.initialStopLoss
        }
        val slChanged = newSl.isFinite() && newSl > 0.0 && abs(targetSl - pos.stopLoss) > pos.entryPrice * 1e-9
        val updatedSlHistory = if (slChanged) {
            val nowMs = System.currentTimeMillis()
            val vppAtSl = computeDynamicValuePerPoint(pos, targetSl)
            val lockedUsd = if (isStrictProfitSl) {
                abs(targetSl - pos.entryPrice) * pos.amount * vppAtSl
            } else {
                0.0
            }
            val residualUsd = if (isRiskSideSl) {
                abs(pos.entryPrice - targetSl) * pos.amount * vppAtSl
            } else {
                0.0
            }
            val manualStage = when {
                isStrictProfitSl -> "Khóa Lãi Thủ Công"
                isBe -> "Hòa Vốn Thủ Công"
                else -> "Sửa SL Thủ Công"
            }
            appendSlHistory(
                pos.slHistory,
                StopLossHistoryEntry(
                    timestampMs = nowMs,
                    timeText = formatTimestamp(nowMs),
                    oldStopLoss = pos.stopLoss,
                    newStopLoss = targetSl,
                    triggerPrice = ref,
                    stageLabel = manualStage,
                    reasonVi = "Người dùng cập nhật Stop-Loss thủ công",
                    lockedProfitUsd = lockedUsd,
                    residualRiskUsd = residualUsd,
                    isRiskReductionOnly = isRiskSideSl
                )
            )
        } else {
            pos.slHistory
        }
        positions[idx] = pos.copy(
            stopLoss = targetSl,
            initialStopLoss = resolvedInitialSl,
            takeProfit = targetTp,
            breakevenActivated = if (newSl > 0.0) isBeOrProfit else pos.breakevenActivated,
            trailingActivated = if (newSl > 0.0) isStrictProfitSl else pos.trailingActivated,
            trailingReason = if (newSl > 0.0) {
                if (isStrictProfitSl) "Khóa Lãi Thủ Công" else ""
            } else {
                pos.trailingReason
            },
            slHistory = updatedSlHistory
        )
        AppResult.Success(
            "Đã cập nhật SL=${PriceFormatter.formatSmartPrice(targetSl)} / TP=${PriceFormatter.formatSmartPrice(targetTp)} cho ${pos.symbol}"
        )
    }

    override fun applyTrailingStop(
        positionId: String,
        newStopLoss: Double,
        stageLabel: String,
        reasonVi: String,
        livePrice: Double,
        nowMs: Long
    ): AppResult<PositionMonitorEvent.TrailingStopMoved> = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế #$positionId."
                )
            )
        }
        val pos = positions[idx]
        if (pos.breakevenPromptDeclined &&
            !pos.breakevenActivated &&
            stageLabel.equals("Auto-BE + Phí", ignoreCase = true)
        ) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Breakeven prompt declined for $positionId; skipping Stage 1 Auto-BE",
                    userMessage = "Người dùng đã chọn giữ nguyên SL cũ cho ${pos.symbol}."
                )
            )
        }
        if (livePrice.isFinite() && livePrice > 0.0 && isAnomalousSingleTickPrice(pos, livePrice)) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Anomalous single-tick livePrice ($livePrice) rejected for ${pos.symbol}",
                    userMessage = "Giá bất thường cho ${pos.symbol}, bỏ qua cập nhật Trailing SL."
                )
            )
        }
        if (!newStopLoss.isFinite() || newStopLoss <= 0.0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Invalid trailing SL: $newStopLoss",
                    userMessage = "Mức Trailing SL không hợp lệ."
                )
            )
        }
        val checkPrice = livePrice.takeIf { it.isFinite() && it > 0.0 } ?: pos.markPrice
        if (pos.side == TradeSide.LONG) {
            if (checkPrice > 0.0 && newStopLoss >= checkPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG trailing SL ($newStopLoss) >= livePrice ($checkPrice)",
                        userMessage = "Trailing SL LONG phải thấp hơn giá thị trường."
                    )
                )
            }
            if (pos.stopLoss > 0.0 && newStopLoss <= pos.stopLoss) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "LONG trailing SL ($newStopLoss) <= current SL (${pos.stopLoss})",
                        userMessage = "Trailing SL LONG chỉ được dời tăng lên để giảm rủi ro hoặc khóa lãi."
                    )
                )
            }
        } else {
            if (checkPrice > 0.0 && newStopLoss <= checkPrice) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT trailing SL ($newStopLoss) <= livePrice ($checkPrice)",
                        userMessage = "Trailing SL SHORT phải cao hơn giá thị trường."
                    )
                )
            }
            if (pos.stopLoss > 0.0 && newStopLoss >= pos.stopLoss) {
                return AppResult.Failure(
                    AppError.ValidationError(
                        technicalMessage = "SHORT trailing SL ($newStopLoss) >= current SL (${pos.stopLoss})",
                        userMessage = "Trailing SL SHORT chỉ được dời giảm xuống để giảm rủi ro hoặc khóa lãi."
                    )
                )
            }
        }

        val oldSl = pos.stopLoss
        val isProfitLocked = if (pos.side == TradeSide.LONG) {
            newStopLoss >= pos.entryPrice
        } else {
            newStopLoss <= pos.entryPrice
        }
        val effectivePrice = if (checkPrice > 0.0) checkPrice else pos.entryPrice
        val updatedVpp = computeDynamicValuePerPoint(pos, effectivePrice)
        val vppAtSl = computeDynamicValuePerPoint(pos, newStopLoss)
        val lockedProfitUsd = if (isProfitLocked) {
            abs(newStopLoss - pos.entryPrice) * pos.amount * vppAtSl
        } else {
            0.0
        }
        val residualRiskUsd = if (!isProfitLocked) {
            abs(pos.entryPrice - newStopLoss) * pos.amount * vppAtSl
        } else {
            0.0
        }
        val isRiskReductionOnly = !isProfitLocked
        val cleanStage = stageLabel.ifBlank { if (isProfitLocked) "Khóa Lãi" else "Giảm Rủi Ro" }

        val updatedSlHistory = appendSlHistory(
            pos.slHistory,
            StopLossHistoryEntry(
                timestampMs = nowMs,
                timeText = formatTimestamp(nowMs),
                oldStopLoss = oldSl,
                newStopLoss = newStopLoss,
                triggerPrice = effectivePrice,
                stageLabel = cleanStage,
                reasonVi = reasonVi,
                lockedProfitUsd = lockedProfitUsd,
                residualRiskUsd = residualRiskUsd,
                isRiskReductionOnly = isRiskReductionOnly
            )
        )

        val updatedPos = pos.copy(
            markPrice = if (checkPrice > 0.0) checkPrice else pos.markPrice,
            valuePerPoint = updatedVpp,
            stopLoss = newStopLoss,
            breakevenActivated = pos.breakevenActivated || isProfitLocked,
            trailingActivated = true,
            trailingReason = cleanStage,
            slHistory = updatedSlHistory
        )
        positions[idx] = updatedPos
        AppResult.Success(
            PositionMonitorEvent.TrailingStopMoved(
                position = updatedPos,
                oldStopLoss = oldSl,
                newStopLoss = newStopLoss,
                stageLabel = cleanStage,
                reasonVi = reasonVi,
                lockedProfitUsd = lockedProfitUsd,
                residualRiskUsd = residualRiskUsd,
                isRiskReductionOnly = isRiskReductionOnly
            )
        )
    }

    override fun setExchangeStopOrderId(positionId: String, stopOrderId: String) {
        synchronized(lock) {
            val idx = positions.indexOfFirst { it.id == positionId }
            if (idx >= 0) {
                val current = positions[idx]
                if (current.exchangeStopOrderId != stopOrderId) {
                    positions[idx] = current.copy(exchangeStopOrderId = stopOrderId)
                }
            }
        }
    }

    override fun setExchangeTakeProfitOrderId(positionId: String, tpOrderId: String) {
        synchronized(lock) {
            val idx = positions.indexOfFirst { it.id == positionId }
            if (idx >= 0) {
                val current = positions[idx]
                if (current.exchangeTakeProfitOrderId != tpOrderId) {
                    positions[idx] = current.copy(exchangeTakeProfitOrderId = tpOrderId)
                }
            }
        }
    }

    override fun markBreakevenPromptDeclined(positionId: String): AppResult<String> = synchronized(lock) {
        val idx = positions.indexOfFirst { it.id == positionId }
        if (idx < 0) {
            return AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế #$positionId."
                )
            )
        }
        val pos = positions[idx]
        if (!pos.breakevenPromptDeclined) {
            positions[idx] = pos.copy(breakevenPromptDeclined = true)
        }
        AppResult.Success("Đã giữ nguyên mức SL hiện tại cho ${pos.symbol}")
    }

    override fun checkSlTpAndAutoBreakeven(
        pricesBySymbol: Map<String, Double>,
        nowMs: Long,
        deferBreakevenToPrompt: Boolean
    ): List<PositionMonitorEvent> = synchronized(lock) {
        var events: MutableList<PositionMonitorEvent>? = null
        var toClose: MutableList<Triple<String, Double, String>>? = null

        for (i in positions.indices) {
            var pos = positions[i]
            val livePrice = pricesBySymbol[pos.symbol]
                ?: pricesBySymbol[pos.symbol.uppercase(Locale.US)]
                ?: continue
            if (isAnomalousSingleTickPrice(pos, livePrice)) continue

            val updatedVpp = computeDynamicValuePerPoint(pos, livePrice)
            if (livePrice != pos.markPrice || updatedVpp != pos.valuePerPoint) {
                pos = pos.copy(markPrice = livePrice, valuePerPoint = updatedVpp)
                positions[i] = pos
            }

            // 3-second anti-spike guard right after entry
            if (pos.entryTimestampMs > 0L && (nowMs - pos.entryTimestampMs) < ANTI_SPIKE_GUARD_MS) {
                continue
            }

            val preBeHitSl = pos.stopLoss > 0.0 && if (pos.side == TradeSide.LONG) {
                livePrice <= pos.stopLoss
            } else {
                livePrice >= pos.stopLoss
            }
            val preBeHitTp = pos.takeProfit > 0.0 && if (pos.side == TradeSide.LONG) {
                livePrice >= pos.takeProfit
            } else {
                livePrice <= pos.takeProfit
            }

            // 1. Auto-Breakeven when price reaches TP1
            if (!pos.breakevenActivated && !pos.breakevenPromptDeclined && pos.tp1Price > 0.0) {
                val hitTp1 = if (pos.side == TradeSide.LONG) {
                    livePrice >= pos.tp1Price
                } else {
                    livePrice <= pos.tp1Price
                }
                if (hitTp1) {
                    val alreadyBetterThanBe = pos.stopLoss > 0.0 && if (pos.side == TradeSide.LONG) {
                        pos.stopLoss >= pos.entryPrice
                    } else {
                        pos.stopLoss <= pos.entryPrice
                    }
                    if (alreadyBetterThanBe) {
                        pos = pos.copy(breakevenActivated = true)
                        positions[i] = pos
                    } else if (deferBreakevenToPrompt) {
                        if (!preBeHitSl && !preBeHitTp) {
                            val req = PendingBreakevenRequest(
                                positionId = pos.id,
                                symbol = pos.symbol,
                                side = pos.side,
                                entryPrice = pos.entryPrice,
                                currentStopLoss = pos.stopLoss,
                                proposedBreakevenSl = pos.entryPrice,
                                triggerPrice = livePrice,
                                currentR = pos.computeRrMetrics(livePrice).currentR,
                                createdAtMs = nowMs,
                                expiresAtMs = nowMs + BREAKEVEN_PROMPT_TIMEOUT_MS,
                                timeoutSeconds = BREAKEVEN_PROMPT_TIMEOUT_SECONDS
                            )
                            if (events == null) events = ArrayList(2)
                            events.add(PositionMonitorEvent.BreakevenRequested(req))
                        }
                    } else {
                        val previousSl = pos.stopLoss
                        val autoBeHistory = appendSlHistory(
                            pos.slHistory,
                            StopLossHistoryEntry(
                                timestampMs = nowMs,
                                timeText = formatTimestamp(nowMs),
                                oldStopLoss = previousSl,
                                newStopLoss = pos.entryPrice,
                                triggerPrice = livePrice,
                                stageLabel = "Auto-BE (Chạm TP1)",
                                reasonVi = "Giá chạm TP1 (${PriceFormatter.formatSmartPrice(pos.tp1Price)}), tự động dời SL về Entry",
                                lockedProfitUsd = 0.0,
                                residualRiskUsd = 0.0,
                                isRiskReductionOnly = false
                            )
                        )
                        pos = pos.copy(
                            stopLoss = pos.entryPrice,
                            breakevenActivated = true,
                            trailingActivated = false,
                            trailingReason = "",
                            slHistory = autoBeHistory
                        )
                        positions[i] = pos
                        if (events == null) events = ArrayList(2)
                        events.add(PositionMonitorEvent.BreakevenMoved(pos, livePrice, oldStopLoss = previousSl))
                    }
                }
            }

            // 2. Stop Loss / Take Profit triggers
            val hitSl = pos.stopLoss > 0.0 && if (pos.side == TradeSide.LONG) {
                livePrice <= pos.stopLoss
            } else {
                livePrice >= pos.stopLoss
            }
            val hitTp = pos.takeProfit > 0.0 && if (pos.side == TradeSide.LONG) {
                livePrice >= pos.takeProfit
            } else {
                livePrice <= pos.takeProfit
            }

            if (hitSl) {
                val reason = when {
                    pos.trailingActivated && !pos.breakevenActivated ->
                        "Chạm SL Giảm Rủi Ro (${pos.trailingReason.ifBlank { "Thu hẹp SL" }})"
                    pos.trailingActivated ->
                        "Chạm Trailing SL (${pos.trailingReason.ifBlank { "Khóa Lãi" }})"
                    pos.breakevenActivated -> "Chạm SL Hòa Vốn (Auto-BE)"
                    else -> "Chạm Cắt Lỗ (Stop Loss)"
                }
                if (toClose == null) toClose = ArrayList(2)
                toClose.add(Triple(pos.id, livePrice, reason))
            } else if (hitTp) {
                if (toClose == null) toClose = ArrayList(2)
                toClose.add(Triple(pos.id, livePrice, "Chạm Chốt Lời (Take Profit)"))
            }
        }

        if (toClose != null) {
            for ((id, exitPrice, reason) in toClose) {
                val closed = closePosition(id, exitPrice, reason, nowMs)
                if (closed is AppResult.Success) {
                    val (closedPos, hist) = closed.data
                    val msg = "Đã đóng ${closedPos.side.id} ${closedPos.symbol} @ ${PriceFormatter.formatSmartPrice(hist.exitPrice)} | PnL: ${PriceFormatter.formatUsdt(hist.pnlUsd, signed = true)} ${closedPos.quoteCurrency} ($reason)"
                    if (events == null) events = ArrayList(2)
                    events.add(PositionMonitorEvent.PositionClosed(closedPos, hist, msg))
                }
            }
        }
        events ?: emptyList()
    }

    override fun buildAccountSummary(
        platform: TradingPlatform,
        env: AccountEnv,
        pricesBySymbol: Map<String, Double>,
        walletAssets: List<WalletAsset>
    ): AccountSummary = synchronized(lock) {
        val marginUsed = positions.sumOf { it.marginUsed }
        val positionNotional = positions.sumOf { it.notionalValue }
        val unrealizedPnl = positions.sumOf { pos ->
            val candidate = pricesBySymbol[pos.symbol]
                ?: pricesBySymbol[pos.symbol.uppercase(Locale.US)]
            val safePrice = if (candidate != null && !isAnomalousSingleTickPrice(pos, candidate)) {
                candidate
            } else {
                pos.markPrice
            }
            pos.unrealizedPnl(safePrice)
        }
        val avail = (walletBalance - marginUsed).coerceAtLeast(0.0)
        val totalEquity = (walletBalance + unrealizedPnl).coerceAtLeast(0.0)
        val resolvedAssets = if (walletAssets.isNotEmpty()) {
            var anyBackfilled = false
            val mapped = walletAssets.map { a ->
                if (a.usdValue <= 0.0 && a.total > 0.0) {
                    val liveP = pricesBySymbol[a.tradeSymbol]?.takeIf { it.isFinite() && it > 0.0 }
                        ?: pricesBySymbol["${a.asset.uppercase(Locale.US)}/USDT"]?.takeIf { it.isFinite() && it > 0.0 }
                        ?: 0.0
                    if (liveP > 0.0) {
                        anyBackfilled = true
                        a.copy(usdValue = a.total * liveP)
                    } else {
                        a
                    }
                } else {
                    a
                }
            }
            if (anyBackfilled) mapped.sortedByDescending { it.usdValue } else mapped
        } else {
            listOf(
                WalletAsset(
                    asset = platform.quoteCurrency,
                    free = avail,
                    locked = marginUsed,
                    usdValue = totalEquity,
                    tradeSymbol = "",
                    category = WalletCategory.FUTURES
                )
            )
        }
        val futuresUsd = resolvedAssets.filter { it.category == WalletCategory.FUTURES }.sumOf { it.usdValue }
        val spotUsd = resolvedAssets.filter { it.category == WalletCategory.SPOT }.sumOf { it.usdValue }
        val earnUsd = resolvedAssets.filter { it.category == WalletCategory.EARN }.sumOf { it.usdValue }
        val fundingUsd = resolvedAssets.filter { it.category == WalletCategory.FUNDING }.sumOf { it.usdValue }
        val allAssetsUsd = resolvedAssets.sumOf { it.usdValue }
        val portfolioUsd = if (walletAssets.isNotEmpty()) {
            maxOf(totalEquity, allAssetsUsd + unrealizedPnl).coerceAtLeast(0.0)
        } else {
            totalEquity
        }
        AccountSummary(
            platform = platform,
            env = env,
            quoteCurrency = platform.quoteCurrency,
            walletBalance = walletBalance,
            availableBalance = avail,
            marginUsed = marginUsed,
            positionNotional = positionNotional,
            unrealizedPnl = unrealizedPnl,
            realizedPnlTotal = realizedPnlTotal,
            totalEquity = totalEquity,
            totalPortfolioUsd = portfolioUsd,
            totalAssetsCount = resolvedAssets.size.coerceAtLeast(1),
            assets = resolvedAssets,
            futuresUsdTotal = futuresUsd,
            spotUsdTotal = spotUsd,
            earnUsdTotal = earnUsd,
            fundingUsdTotal = fundingUsd
        )
    }

    override fun createIsolatedInstance(initialBalance: Double): PositionEnginePort =
        PositionManager(initialBalance = initialBalance)

    private fun appendSlHistory(
        existing: List<StopLossHistoryEntry>,
        entry: StopLossHistoryEntry
    ): List<StopLossHistoryEntry> {
        if (existing.isEmpty()) return listOf(entry)
        val combined = ArrayList<StopLossHistoryEntry>(minOf(existing.size + 1, MAX_SL_HISTORY_ITEMS))
        if (existing.size < MAX_SL_HISTORY_ITEMS) {
            combined.addAll(existing)
            combined.add(entry)
            return combined
        }
        combined.add(existing.first())
        val tailKeepFromExisting = (MAX_SL_HISTORY_ITEMS - 2).coerceAtLeast(0)
        if (tailKeepFromExisting > 0) {
            val startIdx = (existing.size - tailKeepFromExisting).coerceAtLeast(1)
            for (i in startIdx until existing.size) {
                combined.add(existing[i])
            }
        }
        combined.add(entry)
        return combined
    }

    private fun computeDynamicValuePerPoint(pos: PositionItem, price: Double): Double {
        if (pos.isLotUnit && pos.symbol.uppercase(Locale.US).startsWith("USD/") && price > 0.0) {
            return pos.contractSize / price
        }
        return pos.valuePerPoint.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.contractSize.coerceAtLeast(1.0)
    }

    private fun formatTimestamp(epochMs: Long): String {
        val fmt = timestampFormatter.get() ?: SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)
        return fmt.format(Date(epochMs))
    }
}
