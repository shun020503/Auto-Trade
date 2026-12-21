package com.example.mybot.feature.autobot.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.config.FeatureFlags
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.AutoBotStatus
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.storage.BotStateStore
import com.example.mybot.feature.autobot.domain.AutoTraderEngine
import com.example.mybot.feature.autobot.domain.EntryFreshnessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Single Source of Truth (SSOT) [AutoBotRepository] managing AutoBot configuration,
 * cold-start disabled safety, feature flag enforcement (`AUTOBOT_ENABLED`), 5-minute cooldowns,
 * and autonomous order execution delegated to [PortfolioRepository].
 */
class DefaultAutoBotRepository(
    private val engine: AutoTraderEngine,
    private val marketRepository: MarketRepository,
    private val portfolioRepository: PortfolioRepository,
    private val analysisEngine: AnalysisEnginePort,
    private val stateStore: BotStateStore,
    private val featureFlags: FeatureFlags,
    private val navigationBus: AppNavigationBus,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger,
    private val strategyRegistry: ExchangeStrategyRegistry? = null
) : AutoBotRepository {

    companion object {
        private const val FEATURE = "AUTOBOT"
        private const val LAYER = "REPO"
        private const val FAILURE_SNACKBAR_COOLDOWN_MS = 30_000L

        private val CLOCK_FORMATTER = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
        }
        private val REUSABLE_DATE = object : ThreadLocal<Date>() {
            override fun initialValue(): Date = Date()
        }
    }

    @Volatile
    var onEnabledTriggered: (() -> Unit)? = null

    @Volatile
    var onConfigUpdated: (() -> Unit)? = null

    @Volatile
    var accountIdProvider: (TradingPlatform, AccountEnv) -> String = { _, _ -> AccountScopeKey.DEFAULT_ACCOUNT_ID }

    private val cooldownBySymbol = ConcurrentHashMap<String, Long>()
    private val evalMutex = Mutex()

    @Volatile
    private var lastFailureNoticeKey: String = ""

    @Volatile
    private var lastFailureNoticeMs: Long = 0L

    private val _status = MutableStateFlow(AutoBotStatus())
    override val status: StateFlow<AutoBotStatus> = _status.asStateFlow()

    init {
        val sess = marketRepository.session.value
        loadConfigForSession(sess.platform, sess.env)
    }

    fun syncOpenPositionsCount(count: Int) {
        _status.update { it.copy(openPositionsCount = count) }
    }

    override fun loadConfigForSession(platform: TradingPlatform, env: AccountEnv) {
        val saved = stateStore.loadState(platform, env, accountIdProvider(platform, env))
        cooldownBySymbol.clear()
        lastFailureNoticeKey = ""
        lastFailureNoticeMs = 0L
        // Cold-start & platform-switch safety: ALWAYS disable autoTrading!
        _status.value = AutoBotStatus(
            enabled = false,
            config = saved.autoBotConfig,
            openPositionsCount = portfolioRepository.positions.value.size,
            lastRunAt = "--:--:--",
            lastDecision = "Auto Bot đang TẮT (Chế độ đánh tay)",
            topCandidates = emptyList()
        )
    }

    override fun saveConfig(config: AutoBotConfig, enable: Boolean?): AppResult<AutoBotStatus> {
        val sess = marketRepository.session.value
        val sanitized = config.copy(
            maxPositions = config.maxPositions.coerceIn(1, 20),
            maxCoins = config.maxCoins.coerceIn(1, 100),
            capitalPerTradePct = config.capitalPerTradePct.coerceIn(1.0, 95.0),
            riskPerTradePct = config.riskPerTradePct.coerceIn(0.1, 20.0),
            minConfluenceScore = config.minConfluenceScore.coerceIn(20, 95),
            minWinProbability = config.minWinProbability.coerceIn(30, 95),
            allocatedCapitalUsd = (config.allocatedCapitalUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                .coerceAtMost(100_000_000.0),
            tradingTimeframe = AutoBotConfig.normalizeTradingTimeframe(config.tradingTimeframe),
            mtfFilterMode = config.mtfFilterMode,
            minVolume24hUsd = (config.minVolume24hUsd.takeIf { it.isFinite() && it >= 0.0 }
                ?: AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD).coerceAtMost(5_000_000_000.0),
            minRvol = (config.minRvol.takeIf { it.isFinite() && it >= 0.0 }
                ?: AutoBotConfig.DEFAULT_MIN_RVOL).coerceIn(0.0, 5.0),
            enforceLiquidityFilter = config.enforceLiquidityFilter,
            enforcePlaybookGuards = config.enforcePlaybookGuards,
            enforceStreakCooldown = config.enforceStreakCooldown,
            dailyProfitTargetPct = (config.dailyProfitTargetPct.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                .coerceIn(0.0, 100.0),
            dailyMaxLossPct = (config.dailyMaxLossPct.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                .coerceIn(0.0, 50.0),
            allowedSymbols = if (config.allowedSymbols.isEmpty()) {
                emptyList()
            } else {
                val seen = LinkedHashSet<String>(config.allowedSymbols.size)
                for (raw in config.allowedSymbols) {
                    val norm = analysisEngine.normalizeSymbol(raw, sess.platform)
                    if (norm.isNotBlank()) seen.add(norm)
                }
                ArrayList(seen)
            }
        )

        val flagEnabled = featureFlags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED)
        val requestedEnable = enable ?: _status.value.enabled
        if (requestedEnable && !flagEnabled) {
            val msg = "Tính năng Auto Bot đang bị tắt bởi Feature Flag (AUTOBOT_ENABLED=false)."
            logger.w(FEATURE, LAYER, msg)
            _status.update { it.copy(enabled = false, config = sanitized, lastDecision = msg) }
            persistConfig(sess.platform, sess.env, sanitized)
            onConfigUpdated?.invoke()
            return AppResult.Failure(
                AppError.ValidationError(technicalMessage = "FeatureFlag AUTOBOT_ENABLED is false", userMessage = msg)
            )
        }

        val newEnabled = requestedEnable && flagEnabled
        if (newEnabled) {
            lastFailureNoticeKey = ""
            lastFailureNoticeMs = 0L
        }
        val allocInfo = if (sanitized.allocatedCapitalUsd > 0.0) {
            " | Vốn cấp: ${String.format(Locale.US, "%.0f", sanitized.allocatedCapitalUsd)}"
        } else {
            ""
        }
        val tfInfo = if (sanitized.tradingTimeframe != AutoBotConfig.FOLLOW_CHART_TIMEFRAME) {
            " | Khung: ${sanitized.tradingTimeframe.uppercase(Locale.US)}"
        } else {
            ""
        }
        val statusMsg = if (newEnabled) {
            "🔍 Auto Bot ĐANG BẬT (Max ${sanitized.maxPositions} lệnh | Score ≥ ${sanitized.minConfluenceScore} | Win ≥ ${sanitized.minWinProbability}%$tfInfo$allocInfo) — Đang quét & đánh giá..."
        } else {
            "Đã lưu cấu hình Auto Bot (Đang TẮT)"
        }

        val prevStatus = _status.value
        val updated = prevStatus.copy(
            enabled = newEnabled,
            config = sanitized,
            openPositionsCount = portfolioRepository.positions.value.size,
            lastDecision = statusMsg,
            topCandidates = if (newEnabled && !prevStatus.enabled) emptyList() else prevStatus.topCandidates
        )
        _status.value = updated
        persistConfig(sess.platform, sess.env, sanitized)
        onConfigUpdated?.invoke()
        logger.i(FEATURE, LAYER, statusMsg, context = mapOf("enabled" to newEnabled, "maxPos" to sanitized.maxPositions))
        navigationBus.emit(AppNavCommand.ShowSnackbar(statusMsg, isError = false))

        if (newEnabled) {
            onEnabledTriggered?.invoke()
        }
        return AppResult.Success(updated)
    }

    override fun toggleEnabled(): AppResult<AutoBotStatus> {
        val current = _status.value
        return saveConfig(current.config, enable = !current.enabled)
    }

    override fun forceDisable(reason: String) {
        _status.update {
            it.copy(
                enabled = false,
                openPositionsCount = portfolioRepository.positions.value.size,
                lastDecision = reason
            )
        }
        logger.i(FEATURE, LAYER, "Force-disabled AutoBot: $reason")
    }

    override suspend fun evaluateCycle(candidates: List<TradeRecommendation>): AppResult<AutoBotStatus> =
        withContext(dispatchers.default) {
            evalMutex.withLock {
                val sess = marketRepository.session.value
                val current = _status.value
                val flagEnabled = featureFlags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED)
                val effectiveEnabled = current.enabled && flagEnabled

                val account = portfolioRepository.accountSummary.value
                val openPositions = portfolioRepository.positions.value

                val cooldownSnapshot: Map<String, Long> = if (cooldownBySymbol.isEmpty()) {
                    emptyMap()
                } else {
                    val nowMs = System.currentTimeMillis()
                    val snap = HashMap<String, Long>(cooldownBySymbol.size)
                    val iter = cooldownBySymbol.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        if ((nowMs - entry.value) >= AutoTraderEngine.SYMBOL_COOLDOWN_MS) {
                            iter.remove()
                        } else {
                            snap[entry.key] = entry.value
                        }
                    }
                    snap
                }

                val liveSpreadMap: Map<String, Double> = if (sess.platform.isLotBased && strategyRegistry != null) {
                    val strat = strategyRegistry.get(sess.platform)
                    HashMap<String, Double>(candidates.size).apply {
                        for (c in candidates) {
                            val q = strat.getExnessQuoteSnapshot(c.symbol)
                            if (q != null && q.isLiveExness && q.spread.isFinite() && q.spread > 0.0) {
                                put(c.symbol, q.spread)
                                put(c.symbol.uppercase(Locale.US), q.spread)
                            }
                        }
                    }
                } else {
                    emptyMap()
                }

                val rawLivePrices = marketRepository.getLatestPriceMap()
                val livePricesForEval: Map<String, Double> = if (rawLivePrices.isEmpty()) {
                    emptyMap()
                } else {
                    HashMap<String, Double>(candidates.size * 2).apply {
                        for (c in candidates) {
                            if (c.generatedAtMs <= 0L) continue
                            val norm = engine.normalizeSymbolForPlatform(c.symbol, sess.platform)
                            val px = resolveLivePriceFromMap(rawLivePrices, norm, c.symbol)
                            if (px != null) {
                                put(c.symbol, px)
                                put(c.symbol.uppercase(Locale.US), px)
                                put(norm, px)
                            }
                        }
                    }
                }

                val eval = engine.evaluate(
                    scannerResults = candidates,
                    openPositions = openPositions,
                    config = current.config,
                    platform = sess.platform,
                    marketMode = sess.marketMode,
                    leverage = sess.leverage,
                    totalEquityUsd = account.totalEquity,
                    availableBalanceUsd = account.availableBalance,
                    limitsProvider = { sym, ref -> marketRepository.getMarketLimits(sym, ref, sess.marketMode) },
                    cooldownBySymbol = cooldownSnapshot,
                    autoEnabled = effectiveEnabled,
                    recentHistory = portfolioRepository.history.value,
                    liveSpreadBySymbol = liveSpreadMap,
                    livePricesBySymbol = livePricesForEval
                )

                var openedCount = 0
                val openedLabels = mutableListOf<String>()
                val openedSymbolSet = HashSet<String>()
                var paperFallbackUsed = false
                val failedBySymbol = LinkedHashMap<String, String>()
                val skippedFreshnessBySymbol = LinkedHashMap<String, String>()
                val skippedLiveGuardBySymbol = LinkedHashMap<String, String>()

                if (effectiveEnabled && eval.ordersToOpen.isNotEmpty()) {
                    for (order in eval.ordersToOpen) {
                        val liveStatus = _status.value
                        val liveSess = marketRepository.session.value
                        val liveFlagEnabled = featureFlags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED)
                        if (!liveStatus.enabled ||
                            !liveFlagEnabled ||
                            liveSess.platform != sess.platform ||
                            liveSess.env != sess.env ||
                            liveSess.marketMode != sess.marketMode
                        ) {
                            logger.i(
                                FEATURE,
                                LAYER,
                                "AutoBot dừng khớp các lệnh còn lại vì trạng thái BẬT/TẮT hoặc phiên giao dịch thay đổi giữa chu kỳ",
                                context = mapOf(
                                    "enabled" to liveStatus.enabled,
                                    "flag" to liveFlagEnabled,
                                    "platform" to liveSess.platform.id,
                                    "env" to liveSess.env.id,
                                    "mode" to liveSess.marketMode.id
                                )
                            )
                            break
                        }

                        val targetSymbol = order.recommendation.symbol
                        val livePositions = portfolioRepository.positions.value
                        val liveMaxPos = liveStatus.config.maxPositions.coerceAtLeast(1)
                        val targetBase = AutoTraderEngine.extractBaseAsset(targetSymbol)
                        val alreadyOpenDuplicate = livePositions.any { pos ->
                            val normOpen = engine.normalizeSymbolForPlatform(pos.symbol, sess.platform)
                            normOpen.equals(targetSymbol, ignoreCase = true) ||
                                AutoTraderEngine.extractBaseAsset(normOpen).equals(targetBase, ignoreCase = true)
                        }
                        if (livePositions.size >= liveMaxPos) {
                            skippedLiveGuardBySymbol[targetSymbol] =
                                "Đủ ${livePositions.size}/$liveMaxPos lệnh — Không xếp hàng chờ (quét kèo mới khi trống slot)"
                            break
                        }
                        if (alreadyOpenDuplicate) {
                            skippedLiveGuardBySymbol[targetSymbol] =
                                "Anti-Overlap: Đã có lệnh cùng tài sản gốc ($targetBase)"
                            continue
                        }

                        val preExecNowMs = System.currentTimeMillis()
                        val freshLivePrice = if (order.recommendation.generatedAtMs > 0L) {
                            val fetchedLive = try {
                                strategyRegistry?.get(sess.platform)
                                    ?.fetchCurrentPrice(targetSymbol, sess.marketMode)
                                    ?.getOrNull()
                                    ?.takeIf { it.isFinite() && it > 0.0 }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                logger.w(
                                    FEATURE,
                                    LAYER,
                                    "Lỗi lấy giá trực tuyến trước khi khớp lệnh $targetSymbol — dùng giá cache mới nhất",
                                    context = mapOf("symbol" to targetSymbol),
                                    throwable = t
                                )
                                null
                            }
                            if (fetchedLive != null) {
                                fetchedLive
                            } else {
                                val latestNow = marketRepository.getLatestPriceMap()
                                resolveLivePriceFromMap(latestNow, targetSymbol, order.recommendation.symbol)
                                    ?: order.entryPrice
                            }
                        } else {
                            order.entryPrice
                        }

                        val freshCheck = EntryFreshnessGuard.validateLiveExecutionPrice(
                            rec = order.recommendation,
                            livePrice = freshLivePrice,
                            nowMs = preExecNowMs
                        )
                        if (!freshCheck.isFresh) {
                            skippedFreshnessBySymbol[targetSymbol] = freshCheck.reasonVi
                            logger.i(
                                FEATURE,
                                LAYER,
                                "AutoBot hủy lệnh $targetSymbol trước khi khớp vì mất vị thế đẹp: ${freshCheck.reasonVi}",
                                context = mapOf(
                                    "symbol" to targetSymbol,
                                    "scanPrice" to order.recommendation.currentPrice,
                                    "livePrice" to freshLivePrice,
                                    "effectiveRr" to freshCheck.effectiveRr
                                )
                            )
                            continue
                        }

                        val liveAccount = portfolioRepository.accountSummary.value
                        val liveOpenMargin = livePositions.sumOf {
                            if (it.marginUsed.isFinite() && it.marginUsed > 0.0) it.marginUsed else 0.0
                        }
                        val liveBudget = liveStatus.config.resolveCapitalBudget(
                            walletEquityUsd = liveAccount.totalEquity,
                            walletAvailableUsd = liveAccount.availableBalance,
                            openMarginUsedUsd = liveOpenMargin
                        )
                        val freshLimits = marketRepository.getMarketLimits(targetSymbol, freshLivePrice, sess.marketMode)
                        val (freshAmount, freshMargin) = AutoTraderEngine.computeDualCapAmount(
                            totalEquityUsd = liveBudget.effectiveEquityUsd,
                            availableBalanceUsd = liveBudget.effectiveAvailableUsd,
                            entryPrice = freshLivePrice,
                            stopLoss = order.stopLoss,
                            leverage = sess.leverage,
                            marketMode = sess.marketMode,
                            limits = freshLimits,
                            riskPerTradePct = liveStatus.config.riskPerTradePct,
                            capitalPerTradePct = liveStatus.config.capitalPerTradePct
                        )
                        if (freshAmount <= 0.0 || freshMargin <= 0.0) {
                            val sizeSkip = "Giá biến động khiến khối lượng Dual-Cap không còn đạt chuẩn"
                            skippedFreshnessBySymbol[targetSymbol] = sizeSkip
                            logger.i(
                                FEATURE,
                                LAYER,
                                "AutoBot bỏ qua $targetSymbol sau khi cập nhật giá thực: $sizeSkip",
                                context = mapOf("symbol" to targetSymbol, "livePrice" to freshLivePrice)
                            )
                            continue
                        }

                        val res = portfolioRepository.openPosition(
                            side = order.recommendation.recommendedSide,
                            amount = freshAmount,
                            stopLoss = order.stopLoss,
                            takeProfit = order.takeProfit,
                            priceOverride = freshLivePrice,
                            reason = order.reason,
                            symbolOverride = targetSymbol,
                            tp1Override = order.tp1Price,
                            tp3Override = order.tp3Price,
                            entryTimeframeOverride = order.recommendation.timeframe.takeIf { it.isNotBlank() }
                        )
                        if (res is AppResult.Success) {
                            val pos = res.data
                            openedCount++
                            openedLabels.add("${pos.side.id} ${pos.symbol}")
                            openedSymbolSet.add(pos.symbol.uppercase(Locale.US))
                            openedSymbolSet.add(targetSymbol.uppercase(Locale.US))
                            if (pos.entryOrderId.startsWith("PAPER_FALLBACK")) {
                                paperFallbackUsed = true
                            }
                        } else if (res is AppResult.Failure) {
                            failedBySymbol[targetSymbol] = res.error.userMessage
                            logger.e(
                                FEATURE,
                                LAYER,
                                "AutoBot failed opening $targetSymbol: ${res.error.userMessage}",
                                context = mapOf(
                                    "symbol" to targetSymbol,
                                    "side" to order.recommendation.recommendedSide.id,
                                    "errorCode" to res.error.errorCode
                                )
                            )
                        }
                    }
                }

                val enrichedCandidates = if (openedSymbolSet.isEmpty() &&
                    failedBySymbol.isEmpty() &&
                    skippedFreshnessBySymbol.isEmpty() &&
                    skippedLiveGuardBySymbol.isEmpty()
                ) {
                    eval.topCandidates
                } else {
                    val failedByUpper = if (failedBySymbol.isEmpty()) {
                        emptyMap()
                    } else {
                        HashMap<String, String>(failedBySymbol.size).apply {
                            for ((k, v) in failedBySymbol) {
                                put(k.uppercase(Locale.US), v)
                            }
                        }
                    }
                    val skippedFreshByUpper = if (skippedFreshnessBySymbol.isEmpty()) {
                        emptyMap()
                    } else {
                        HashMap<String, String>(skippedFreshnessBySymbol.size).apply {
                            for ((k, v) in skippedFreshnessBySymbol) {
                                put(k.uppercase(Locale.US), v)
                            }
                        }
                    }
                    val skippedLiveGuardByUpper = if (skippedLiveGuardBySymbol.isEmpty()) {
                        emptyMap()
                    } else {
                        HashMap<String, String>(skippedLiveGuardBySymbol.size).apply {
                            for ((k, v) in skippedLiveGuardBySymbol) {
                                put(k.uppercase(Locale.US), v)
                            }
                        }
                    }
                    eval.topCandidates.map { cand ->
                        val upperSym = cand.symbol.uppercase(Locale.US)
                        when {
                            upperSym in openedSymbolSet ->
                                cand.copy(eligible = true, skipReason = "Đã mở lệnh thành công")
                            upperSym in skippedFreshByUpper ->
                                cand.copy(eligible = false, skipReason = "⏱️ ${skippedFreshByUpper[upperSym]}")
                            upperSym in skippedLiveGuardByUpper ->
                                cand.copy(eligible = false, skipReason = skippedLiveGuardByUpper[upperSym].orEmpty())
                            upperSym in failedByUpper ->
                                cand.copy(eligible = false, skipReason = "❌ Lỗi khớp lệnh: ${failedByUpper[upperSym]}")
                            else -> cand
                        }
                    }
                }

                val finalDecision = when {
                    !flagEnabled -> "Auto Bot đang bị tắt bởi Feature Flag (Chỉ hiển thị bảng ứng viên)"
                    openedCount > 0 && failedBySymbol.isEmpty() -> {
                        val baseDecision = "✅ AutoBot đã mở $openedCount lệnh: ${openedLabels.joinToString(", ")}" +
                            if (paperFallbackUsed) {
                                if (sess.marketMode == MarketMode.FUTURES) {
                                    " (Ví Ảo Futures Testnet — Key hiện tại là Spot Testnet)"
                                } else {
                                    " (Ví Ảo Spot Testnet — Key hiện tại chưa hỗ trợ Spot)"
                                }
                            } else {
                                ""
                            }
                        if (skippedFreshnessBySymbol.isNotEmpty()) {
                            "$baseDecision • ⏱️ Bỏ qua ${skippedFreshnessBySymbol.size} kèo trễ điểm vào"
                        } else {
                            baseDecision
                        }
                    }
                    openedCount > 0 && failedBySymbol.isNotEmpty() -> {
                        val firstFail = failedBySymbol.entries.first().let { "${it.key}: ${it.value}" }
                        "✅ Đã mở $openedCount lệnh (${openedLabels.joinToString(", ")}) • ❌ Lỗi ${failedBySymbol.size} lệnh: $firstFail"
                    }
                    openedCount == 0 && failedBySymbol.isNotEmpty() -> {
                        val firstFail = failedBySymbol.entries.first().let { "${it.key}: ${it.value}" }
                        "❌ Không thể mở ${failedBySymbol.size} lệnh đã chọn — $firstFail"
                    }
                    openedCount == 0 && skippedFreshnessBySymbol.isNotEmpty() -> {
                        val firstSkip = skippedFreshnessBySymbol.entries.first().let { "${it.key}: ${it.value}" }
                        "⏱️ Bỏ qua ${skippedFreshnessBySymbol.size} lệnh trước khi khớp do mất vị thế đẹp ($firstSkip)"
                    }
                    openedCount == 0 && skippedLiveGuardBySymbol.isNotEmpty() -> {
                        val firstGuard = skippedLiveGuardBySymbol.entries.first().let { "${it.key}: ${it.value}" }
                        "🛡️ Bỏ qua ${skippedLiveGuardBySymbol.size} lệnh do chặn an toàn trực tiếp ($firstGuard)"
                    }
                    else -> eval.lastDecision
                }

                val postSess = marketRepository.session.value
                val sessionSwitchedMidCycle = postSess.platform != sess.platform || postSess.env != sess.env
                if (sessionSwitchedMidCycle) {
                    return@withLock AppResult.Success(_status.value)
                }

                val liveAfterLoop = _status.value
                val disabledMidCycle = effectiveEnabled &&
                    (!liveAfterLoop.enabled || !featureFlags.isEnabled(FeatureFlagKey.AUTOBOT_ENABLED))
                val updatedStatus = if (disabledMidCycle) {
                    liveAfterLoop.copy(
                        enabled = false,
                        openPositionsCount = portfolioRepository.positions.value.size,
                        lastRunAt = formatClock(System.currentTimeMillis()),
                        topCandidates = enrichedCandidates
                    )
                } else {
                    liveAfterLoop.copy(
                        enabled = liveAfterLoop.enabled && flagEnabled,
                        openPositionsCount = portfolioRepository.positions.value.size,
                        lastRunAt = formatClock(System.currentTimeMillis()),
                        lastDecision = finalDecision,
                        topCandidates = enrichedCandidates
                    )
                }
                _status.value = updatedStatus

                if (openedCount > 0) {
                    logger.success(FEATURE, LAYER, finalDecision)
                    navigationBus.emit(AppNavCommand.ShowSnackbar(finalDecision, isError = false))
                } else if (failedBySymbol.isNotEmpty()) {
                    logger.e(FEATURE, LAYER, "Chu kỳ đánh giá AutoBot thất bại: $finalDecision")
                    val nowMs = System.currentTimeMillis()
                    val failKey = failedBySymbol.entries.joinToString("|") { "${it.key}:${it.value}" }
                    if (failKey != lastFailureNoticeKey || (nowMs - lastFailureNoticeMs) >= FAILURE_SNACKBAR_COOLDOWN_MS) {
                        lastFailureNoticeKey = failKey
                        lastFailureNoticeMs = nowMs
                        navigationBus.emit(AppNavCommand.ShowSnackbar(finalDecision, isError = true))
                    }
                } else {
                    logger.i(FEATURE, LAYER, "Chu kỳ đánh giá AutoBot: $finalDecision")
                }
                AppResult.Success(updatedStatus)
            }
        }

    override fun recordSymbolClosed(symbol: String) {
        val platform = marketRepository.session.value.platform
        val norm = engine.normalizeSymbolForPlatform(symbol, platform)
        if (norm.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            cooldownBySymbol[norm] = nowMs
            val rawUpper = symbol.trim().uppercase(Locale.US)
            if (rawUpper.isNotEmpty() && rawUpper != norm) {
                cooldownBySymbol[rawUpper] = nowMs
            }
            _status.update { prev ->
                prev.copy(
                    topCandidates = emptyList(),
                    lastDecision = if (prev.enabled) {
                        "Đã đóng $norm — Đã xóa danh sách cũ, chờ quét kèo tươi mới"
                    } else {
                        prev.lastDecision
                    }
                )
            }
        }
    }

    private fun resolveLivePriceFromMap(
        priceMap: Map<String, Double>,
        vararg symbols: String
    ): Double? {
        for (sym in symbols) {
            if (sym.isBlank()) continue
            val direct = priceMap[sym]?.takeIf { it.isFinite() && it > 0.0 }
            if (direct != null) return direct
            val upper = priceMap[sym.uppercase(Locale.US)]?.takeIf { it.isFinite() && it > 0.0 }
            if (upper != null) return upper
        }
        return null
    }

    private fun persistConfig(platform: TradingPlatform, env: AccountEnv, cfg: AutoBotConfig) {
        stateStore.updateState(platform, env, accountIdProvider(platform, env)) { prev ->
            prev.copy(autoBotConfig = cfg)
        }
    }

    private fun formatClock(epochMs: Long): String {
        val fmt = CLOCK_FORMATTER.get() ?: SimpleDateFormat("HH:mm:ss", Locale.US)
        val date = REUSABLE_DATE.get() ?: Date(epochMs)
        date.time = epochMs
        return fmt.format(date)
    }
}
