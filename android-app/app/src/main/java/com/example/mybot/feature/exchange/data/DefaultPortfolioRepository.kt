package com.example.mybot.feature.exchange.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.BreakevenPromptCoordinator
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PendingBreakevenRequest
import com.example.mybot.core.contracts.PlatformCredentials
import com.example.mybot.core.contracts.PortfolioRepository
import com.example.mybot.core.contracts.PositionEnginePort
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionMonitorEvent
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.notifications.TradeAlertEvent
import com.example.mybot.core.storage.BotStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Multi-session Single Source of Truth (SSOT) [PortfolioRepository] owning isolated per-scope
 * (`platform`, `env`, `accountId`) open positions, account equity/margin summaries, trade history,
 * live exchange position synchronization (Binance Futures `/fapi/v2/positionRisk` & MT5 Bridge),
 * foreground + background live price / SL / TP / Auto-BE / Structure Trailing SL supervision,
 * and slot-isolated exchange `STOP_MARKET` synchronization.
 */
class DefaultPortfolioRepository(
    private val scope: CoroutineScope,
    private val positionEngine: PositionEnginePort,
    private val strategyRegistry: ExchangeStrategyRegistry,
    private val marketRepository: MarketRepository,
    private val settingsRepository: SettingsRepository,
    private val analysisEngine: AnalysisEnginePort,
    private val stateStore: BotStateStore,
    private val navigationBus: AppNavigationBus,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger
) : PortfolioRepository {

    companion object {
        private const val FEATURE = "PORTFOLIO"
        private const val LAYER = "REPO"
        private const val BREAKEVEN_PROMPT_TIMEOUT_MS = 15_000L
        private const val MAX_SINGLE_TICK_RATIO = 3.0
        private const val MIN_SINGLE_TICK_RATIO = 1.0 / 3.0
    }

    private class SessionSlot(
        val scope: AccountScopeKey,
        val engine: PositionEnginePort
    ) {
        @Volatile var detached: Boolean = false
        @Volatile var cachedWalletAssets: List<WalletAsset> = emptyList()
        @Volatile var lastFetchedTradingBalance: Double = 0.0
        @Volatile var lastMarketMode: MarketMode = MarketMode.FUTURES
        @Volatile var lastTimeframe: String = "4h"
        @Volatile var lastKnownPrices: Map<String, Double> = emptyMap()
        val stopSyncMutexByKey = ConcurrentHashMap<String, Mutex>()
        val stopSyncSeqByKey = ConcurrentHashMap<String, AtomicLong>()
        val lastSyncedStopPriceByKey = ConcurrentHashMap<String, Double>()
        val tpSyncMutexByKey = ConcurrentHashMap<String, Mutex>()
        val tpSyncSeqByKey = ConcurrentHashMap<String, AtomicLong>()
        val lastSyncedTpPriceByKey = ConcurrentHashMap<String, Double>()
    }

    @Volatile
    var onSymbolClosed: ((String) -> Unit)? = null

    @Volatile
    var onPositionsCountChanged: ((Int) -> Unit)? = null

    @Volatile
    var onWalletAssetsUpdated: (() -> Unit)? = null

    @Volatile
    var onTradeAlert: ((TradeAlertEvent) -> Unit)? = null

    @Volatile
    private var lastObservedModeKey: String = ""

    @Volatile
    private var lastReportedOpenCount: Int = -1

    @Volatile
    private var lastReportedBgCount: Int = -1

    private val exceptionHandler = createSafeExceptionHandler(logger, FEATURE, LAYER)
    private val slotLock = Any()
    private val slotsByScope = ConcurrentHashMap<AccountScopeKey, SessionSlot>()

    @Volatile
    private var activeScope: AccountScopeKey

    private val _positions = MutableStateFlow<List<PositionItem>>(emptyList())
    override val positions: StateFlow<List<PositionItem>> = _positions.asStateFlow()

    private val _accountSummary = MutableStateFlow(AccountSummary())
    override val accountSummary: StateFlow<AccountSummary> = _accountSummary.asStateFlow()

    private val _history = MutableStateFlow<List<TradeHistoryItem>>(emptyList())
    override val history: StateFlow<List<TradeHistoryItem>> = _history.asStateFlow()

    private val _backgroundSessions = MutableStateFlow<List<BackgroundSessionSummary>>(emptyList())
    override val backgroundSessions: StateFlow<List<BackgroundSessionSummary>> = _backgroundSessions.asStateFlow()

    private val pendingPromptScopeByPositionId = ConcurrentHashMap<String, AccountScopeKey>()
    private val breakevenCoordinator = BreakevenPromptCoordinator(
        scope = scope,
        timeoutMs = BREAKEVEN_PROMPT_TIMEOUT_MS,
        onAutoExecute = { req -> executeAutoBreakevenAfterTimeout(req) },
        dispatcher = dispatchers.io,
        onError = { t ->
            logger.w(FEATURE, "AUTO_BE", "Lỗi tự động kéo SL về hòa vốn sau 15s", throwable = t)
        }
    )
    override val pendingBreakevenPrompt: StateFlow<PendingBreakevenRequest?> =
        breakevenCoordinator.activePrompt

    init {
        val sess = marketRepository.session.value
        lastObservedModeKey = "${sess.platform.id}|${sess.env.id}|${sess.marketMode.id}"
        val initialScope = resolveScope(sess.platform, sess.env)
        activeScope = initialScope
        val initialSlot = getOrLoadSlot(initialScope, reloadIfExisting = false)
        initialSlot.lastMarketMode = sess.marketMode
        if (sess.timeframe.isNotBlank()) {
            initialSlot.lastTimeframe = sess.timeframe
        }
        hydrateColdStartBackgroundSessions(initialScope)
        publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())

        scope.launch(dispatchers.io + exceptionHandler) {
            marketRepository.session.collect { s ->
                val curScope = activeScope
                if (curScope.platform == s.platform && curScope.env == s.env) {
                    slotsByScope[curScope]?.let { slot ->
                        slot.lastMarketMode = s.marketMode
                        if (s.timeframe.isNotBlank()) {
                            slot.lastTimeframe = s.timeframe
                        }
                    }
                }
                val modeKey = "${s.platform.id}|${s.env.id}|${s.marketMode.id}"
                if (modeKey != lastObservedModeKey) {
                    lastObservedModeKey = modeKey
                    val slot = slotsByScope[activeScope]?.takeIf {
                        it.scope.platform == s.platform && it.scope.env == s.env
                    }
                    if (slot != null) {
                        val assets = slot.cachedWalletAssets
                        val strategy = strategyRegistry.get(s.platform)
                        val creds = settingsRepository.loadCredentials(s.platform, s.env)
                        if (assets.isNotEmpty() && strategy.isLiveAccountConnected(creds)) {
                            val modeBal = if (s.platform.isLotBased) {
                                slot.lastFetchedTradingBalance
                            } else {
                                resolveTradingBalanceForMode(
                                    assets = assets,
                                    marketMode = s.marketMode,
                                    quoteCurrency = s.platform.quoteCurrency,
                                    fallbackBalance = slot.lastFetchedTradingBalance
                                )
                            }
                            if (modeBal.isFinite() && modeBal >= 0.0) {
                                slot.engine.setWalletBalance(modeBal)
                                publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                            }
                        }
                    }
                }
            }
        }
    }

    fun getCachedWalletAssets(): List<WalletAsset> = activeSlot().cachedWalletAssets

    fun currentWalletBalance(): Double = activeSlot().engine.walletBalance

    fun getBackgroundOpenSymbolsForPlatform(platform: TradingPlatform): Set<String> {
        val currentActive = activeScope
        val symbols = LinkedHashSet<String>()
        for (slot in slotsByScope.values) {
            if (slot.detached) continue
            if (slot.scope == currentActive) continue
            if (slot.scope.platform != platform) continue
            if (!isScopeCurrentlyBoundToCredentials(slot.scope)) continue
            for (pos in slot.engine.snapshotPositions()) {
                if (pos.symbol.isNotBlank()) {
                    symbols.add(pos.symbol)
                }
            }
        }
        return symbols
    }

    private fun resolveScope(platform: TradingPlatform, env: AccountEnv): AccountScopeKey {
        val creds = settingsRepository.loadCredentials(platform, env)
        return AccountScopeKey.from(platform, env, creds)
    }

    private fun isScopeCurrentlyBoundToCredentials(scope: AccountScopeKey): Boolean =
        resolveScope(scope.platform, scope.env) == scope

    private fun isPrimaryEngineInUse(): Boolean =
        slotsByScope.values.any { it.engine === positionEngine }

    private fun activeSlot(): SessionSlot {
        val cur = activeScope
        slotsByScope[cur]?.let { return it }
        return getOrLoadSlot(cur, reloadIfExisting = false)
    }

    private fun getOrLoadSlot(
        targetScope: AccountScopeKey,
        reloadIfExisting: Boolean = false
    ): SessionSlot = synchronized(slotLock) {
        val existing = slotsByScope[targetScope]
        if (existing != null) {
            if (reloadIfExisting) {
                val saved = stateStore.loadState(targetScope.platform, targetScope.env, targetScope.accountId)
                existing.engine.restoreState(
                    balance = saved.walletBalance,
                    realizedPnl = saved.realizedPnlTotal,
                    restoredPositions = saved.positions,
                    restoredHistory = saved.history
                )
                existing.lastMarketMode = saved.marketMode
                existing.lastTimeframe = saved.timeframe.ifBlank { "4h" }
                existing.cachedWalletAssets = emptyList()
                existing.lastFetchedTradingBalance = 0.0
            }
            return existing
        }

        val saved = stateStore.loadState(targetScope.platform, targetScope.env, targetScope.accountId)
        val engine = if (!isPrimaryEngineInUse()) {
            positionEngine.restoreState(
                balance = saved.walletBalance,
                realizedPnl = saved.realizedPnlTotal,
                restoredPositions = saved.positions,
                restoredHistory = saved.history
            )
            positionEngine
        } else {
            positionEngine.createIsolatedInstance(saved.walletBalance).also { isolated ->
                isolated.restoreState(
                    balance = saved.walletBalance,
                    realizedPnl = saved.realizedPnlTotal,
                    restoredPositions = saved.positions,
                    restoredHistory = saved.history
                )
            }
        }
        val created = SessionSlot(targetScope, engine).apply {
            lastMarketMode = saved.marketMode
            lastTimeframe = saved.timeframe.ifBlank { "4h" }
        }
        slotsByScope[targetScope] = created
        created
    }

    private fun hydrateColdStartBackgroundSessions(initialScope: AccountScopeKey) {
        for (platform in TradingPlatform.entries) {
            for (env in AccountEnv.entries) {
                if (platform == initialScope.platform && env == initialScope.env) continue
                val creds = settingsRepository.loadCredentials(platform, env)
                val bgScope = AccountScopeKey.from(platform, env, creds)
                hydrateBackgroundSlotIfNeeded(bgScope)
            }
        }
    }

    private fun hydrateBackgroundSlotIfNeeded(bgScope: AccountScopeKey) {
        val hasScopedFile = stateStore.hasStateFile(bgScope.platform, bgScope.env, bgScope.accountId)
        if (!hasScopedFile) {
            val canMigrateLegacy = !bgScope.isDefaultDemo &&
                stateStore.hasStateFile(bgScope.platform, bgScope.env, AccountScopeKey.DEFAULT_ACCOUNT_ID)
            if (!canMigrateLegacy) return
        }
        val saved = stateStore.loadState(bgScope.platform, bgScope.env, bgScope.accountId)
        if (saved.positions.isEmpty()) return

        var hydrated = false
        synchronized(slotLock) {
            if (!slotsByScope.containsKey(bgScope)) {
                val isolated = positionEngine.createIsolatedInstance(saved.walletBalance)
                isolated.restoreState(
                    balance = saved.walletBalance,
                    realizedPnl = saved.realizedPnlTotal,
                    restoredPositions = saved.positions,
                    restoredHistory = saved.history
                )
                val slot = SessionSlot(bgScope, isolated).apply {
                    lastMarketMode = saved.marketMode
                    lastTimeframe = saved.timeframe.ifBlank { "4h" }
                }
                slotsByScope[bgScope] = slot
                hydrated = true
            }
        }
        if (hydrated) {
            logger.i(
                FEATURE,
                "BG_HYDRATE",
                "Khôi phục phiên chạy nền [${bgScope.shortLabel()}] với ${saved.positions.size} vị thế đang mở",
                context = mapOf(
                    "platform" to bgScope.platform.id,
                    "env" to bgScope.env.id,
                    "openCount" to saved.positions.size
                )
            )
        }
    }

    /**
     * Ensures the active foreground slot matches the current `(platform, env)` and current credentials
     * even if credentials were written directly to storage outside [SettingsRepository].
     */
    private fun resolveForegroundSlot(platform: TradingPlatform, env: AccountEnv): SessionSlot {
        val expectedScope = resolveScope(platform, env)
        if (activeScope == expectedScope) {
            slotsByScope[expectedScope]?.let { return it }
        }
        if (activeScope.platform == platform && activeScope.env == env && activeScope.accountId != expectedScope.accountId) {
            onCredentialsChanged(platform, env)
            return activeSlot()
        }
        loadSession(platform, env)
        return activeSlot()
    }

    /**
     * Guards against mutating a reclaimed [positionEngine] if a slot was detached or evicted
     * (e.g. session switch or mid-flight API key replacement) while an exchange network call was in-flight.
     * Must be invoked while holding [slotLock].
     */
    private fun ensureAttachedSlotForMutationLocked(captured: SessionSlot): SessionSlot {
        if (!captured.detached && slotsByScope[captured.scope] === captured) {
            return captured
        }
        slotsByScope[captured.scope]?.takeIf { !it.detached }?.let { return it }
        val saved = stateStore.loadState(
            captured.scope.platform,
            captured.scope.env,
            captured.scope.accountId
        )
        val isolated = positionEngine.createIsolatedInstance(saved.walletBalance).also { eng ->
            eng.restoreState(
                balance = saved.walletBalance,
                realizedPnl = saved.realizedPnlTotal,
                restoredPositions = saved.positions,
                restoredHistory = saved.history
            )
        }
        return SessionSlot(captured.scope, isolated).apply {
            detached = !isScopeCurrentlyBoundToCredentials(captured.scope)
            lastMarketMode = captured.lastMarketMode
            lastTimeframe = captured.lastTimeframe
            lastKnownPrices = captured.lastKnownPrices
            cachedWalletAssets = captured.cachedWalletAssets
            lastFetchedTradingBalance = captured.lastFetchedTradingBalance
        }
    }

    override fun loadSession(platform: TradingPlatform, env: AccountEnv) {
        val targetScope = resolveScope(platform, env)
        var switchedScope = false
        synchronized(slotLock) {
            val prevScope = activeScope
            val prevSlot = slotsByScope[prevScope]

            if (prevSlot != null && prevScope == targetScope) {
                getOrLoadSlot(targetScope, reloadIfExisting = true)
                activeScope = targetScope
            } else {
                switchedScope = true
                if (prevSlot != null) {
                    persistSlotState(prevSlot)
                    val samePlatformEnvDifferentAccount =
                        prevScope.platform == targetScope.platform && prevScope.env == targetScope.env
                    if (samePlatformEnvDifferentAccount || prevSlot.engine.snapshotPositions().isEmpty()) {
                        slotsByScope.remove(prevScope)
                        prevSlot.detached = true
                    }
                }
                val targetSlot = getOrLoadSlot(targetScope, reloadIfExisting = false)
                val curMarketSess = marketRepository.session.value
                if (curMarketSess.platform == platform && curMarketSess.env == env) {
                    targetSlot.lastMarketMode = curMarketSess.marketMode
                    if (curMarketSess.timeframe.isNotBlank()) {
                        targetSlot.lastTimeframe = curMarketSess.timeframe
                    }
                }
                activeScope = targetScope
            }
        }
        if (switchedScope) {
            clearBreakevenPrompts()
        }
        publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
    }

    override fun onCredentialsChanged(platform: TradingPlatform, env: AccountEnv) {
        val newScope = resolveScope(platform, env)
        var activatedForeground = false
        synchronized(slotLock) {
            val staleSlots = slotsByScope.values.filter {
                it.scope.platform == platform &&
                    it.scope.env == env &&
                    it.scope.accountId != newScope.accountId
            }
            for (oldSlot in staleSlots) {
                persistSlotState(oldSlot)
                slotsByScope.remove(oldSlot.scope)
                oldSlot.detached = true
            }

            if (activeScope.platform == platform && activeScope.env == env) {
                val targetSlot = getOrLoadSlot(newScope, reloadIfExisting = false)
                val curMarketSess = marketRepository.session.value
                if (curMarketSess.platform == platform && curMarketSess.env == env) {
                    targetSlot.lastMarketMode = curMarketSess.marketMode
                    if (curMarketSess.timeframe.isNotBlank()) {
                        targetSlot.lastTimeframe = curMarketSess.timeframe
                    }
                }
                activeScope = newScope
                activatedForeground = true
            }
        }

        if (activatedForeground) {
            clearBreakevenPrompts()
            publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
        } else {
            hydrateBackgroundSlotIfNeeded(newScope)
            rebuildBackgroundSummaries()
        }
    }

    override suspend fun openPosition(
        side: TradeSide,
        amount: Double,
        stopLoss: Double,
        takeProfit: Double,
        priceOverride: Double,
        reason: String,
        symbolOverride: String?,
        tp1Override: Double,
        tp3Override: Double,
        entryTimeframeOverride: String?
    ): AppResult<PositionItem> = withContext(dispatchers.io) {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val targetScope = slot.scope
        val strategy = strategyRegistry.get(targetScope.platform)
        val rawSymbol = symbolOverride?.takeIf { it.isNotBlank() } ?: sess.activeSymbol
        val normSym = analysisEngine.normalizeSymbol(rawSymbol, targetScope.platform)

        val latestMap = marketRepository.getLatestPriceMap()
        val liveState = marketRepository.livePrice.value
        val entryPrice = when {
            priceOverride.isFinite() && priceOverride > 0.0 -> priceOverride
            normSym.equals(sess.activeSymbol, ignoreCase = true) && liveState.price > 0.0 -> liveState.price
            (latestMap[normSym] ?: 0.0) > 0.0 -> latestMap[normSym]!!
            else -> strategy.fetchCurrentPrice(normSym, sess.marketMode).getOrNull() ?: 0.0
        }
        if (entryPrice <= 0.0) {
            val err = AppError.ValidationError(
                technicalMessage = "Cannot resolve entry price for $normSym",
                userMessage = "Không lấy được giá thị trường hiện tại cho $normSym."
            )
            return@withContext AppResult.Failure(err)
        }

        val limits = strategy.getMarketLimits(normSym, entryPrice, sess.marketMode)
        val effLev = if (sess.marketMode == MarketMode.SPOT) 1 else sess.leverage.coerceIn(1, 100)
        if (sess.marketMode == MarketMode.SPOT && side == TradeSide.SHORT) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "SPOT mode forbids SHORT side",
                    userMessage = "Chế độ SPOT không hỗ trợ lệnh SHORT! Hãy chuyển sang FUTURES."
                )
            )
        }
        val marginPerUnit = limits.marginPerUnit.takeIf { it > 0.0 } ?: (entryPrice * limits.contractSize)
        val estMargin = (amount * marginPerUnit) / effLev
        val avail = slot.engine.availableBalance()
        if (estMargin > avail + 1e-4) {
            val msg = "Không đủ số dư khả dụng! Cần ký quỹ \$${PriceFormatter.formatUsdt(estMargin)}, khả dụng \$${PriceFormatter.formatUsdt(avail)}."
            return@withContext AppResult.Failure(
                AppError.ValidationError(technicalMessage = "Insufficient available margin", userMessage = msg)
            )
        }

        val creds = settingsRepository.loadCredentials(targetScope.platform, targetScope.env)
        val execRes = strategy.executeOrder(
            env = targetScope.env,
            creds = creds,
            symbol = normSym,
            side = side,
            amount = amount,
            marketMode = sess.marketMode,
            leverage = effLev,
            livePrice = entryPrice,
            isClose = false
        )
        if (execRes is AppResult.Failure) {
            logger.e(FEATURE, "ORDER", execRes.error.userMessage, context = mapOf("symbol" to normSym, "side" to side.id))
            val autoFallback = (execRes.error as? AppError.BotExecutionError)?.autoFallbackToDemo == true ||
                (execRes.error as? AppError.AuthError)?.autoFallbackToDemo == true
            if (autoFallback && targetScope.platform.isLotBased && !targetScope.env.isTestnet) {
                marketRepository.switchPlatform(targetScope.platform, AccountEnv.TESTNET)
            }
            return@withContext execRes
        }

        val rec = marketRepository.recommendation.value
            ?.takeIf { it.symbol.equals(normSym, ignoreCase = true) && it.recommendedSide == side }
        val scannerRec = if (reason.startsWith("AutoBot", ignoreCase = true)) {
            marketRepository.scannerResults.value.firstOrNull {
                it.symbol.equals(normSym, ignoreCase = true) && it.recommendedSide == side
            }
        } else {
            null
        }
        val resolvedTp1 = if (tp1Override > 0.0) tp1Override else (scannerRec?.tp1Price ?: rec?.tp1Price ?: 0.0)
        val resolvedTp3 = if (tp3Override > 0.0) tp3Override else (scannerRec?.tp3Price ?: rec?.tp3Price ?: 0.0)
        val normalizedTfOverride = entryTimeframeOverride?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
        val resolvedEntryTimeframe = normalizedTfOverride
            ?: scannerRec?.timeframe?.takeIf { it.isNotBlank() }
            ?: rec?.timeframe?.takeIf { it.isNotBlank() }
            ?: sess.timeframe

        val (mutationSlot, openRes, isActiveAttached) = synchronized(slotLock) {
            val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
            val res = resolvedSlot.engine.openPosition(
                symbol = normSym,
                side = side,
                marketMode = sess.marketMode,
                leverage = effLev,
                amount = amount,
                entryPrice = entryPrice,
                stopLoss = stopLoss,
                takeProfit = takeProfit,
                limits = limits,
                tp1Price = resolvedTp1,
                tp3Price = resolvedTp3,
                quoteCurrency = targetScope.platform.quoteCurrency,
                entryOrderId = (execRes as AppResult.Success).data.take(40),
                entryTimeframe = resolvedEntryTimeframe
            )
            if (res is AppResult.Success) {
                resolvedSlot.lastMarketMode = sess.marketMode
                if (sess.timeframe.isNotBlank()) {
                    resolvedSlot.lastTimeframe = sess.timeframe
                }
                val mergedPrices = HashMap(resolvedSlot.lastKnownPrices).apply { put(normSym, entryPrice) }
                resolvedSlot.lastKnownPrices = mergedPrices
                persistSlotState(resolvedSlot)
                if (activeScope != targetScope &&
                    !resolvedSlot.detached &&
                    isScopeCurrentlyBoundToCredentials(targetScope)
                ) {
                    slotsByScope.putIfAbsent(targetScope, resolvedSlot)
                }
            }
            val activeAttached = activeScope == targetScope &&
                !resolvedSlot.detached &&
                slotsByScope[targetScope] === resolvedSlot &&
                isScopeCurrentlyBoundToCredentials(targetScope)
            Triple(resolvedSlot, res, activeAttached)
        }
        if (openRes is AppResult.Failure) {
            logger.e(FEATURE, "POSITION", openRes.error.userMessage, context = mapOf("symbol" to normSym))
            return@withContext openRes
        }

        val opened = (openRes as AppResult.Success).data
        val unitStr = if (opened.isLotUnit) "Lot" else opened.symbol.substringBefore("/")
        val successMsg = "Đã mở ${opened.side.id} ${PriceFormatter.formatAmount(opened.amount, opened.isLotUnit)} $unitStr ${opened.symbol} @ ${PriceFormatter.formatSmartPrice(opened.entryPrice)}"
        logger.success(FEATURE, "TRADE", "$successMsg | $reason", context = mapOf("margin" to opened.marginUsed))
        emitTradeAlert(
            TradeAlertEvent.OrderOpened(
                symbol = opened.symbol,
                sideId = opened.side.id,
                amountText = "${PriceFormatter.formatAmount(opened.amount, opened.isLotUnit)} $unitStr",
                entryPrice = opened.entryPrice,
                stopLoss = opened.stopLoss,
                takeProfit = opened.takeProfit,
                rrText = opened.computeRrMetrics()
                    .takeIf { it.hasValidRr }
                    ?.let { String.format(Locale.US, "1:%.2f", it.targetRr) }
                    .orEmpty(),
                sourceLabel = reason.ifBlank { "Đánh tay" },
                scopeLabel = targetScope.shortLabel(),
                eventId = opened.id
            )
        )

        if (isActiveAttached) {
            val prices = HashMap(latestMap).apply { put(normSym, entryPrice) }
            publishActiveAndBackgroundState(prices)
        } else {
            rebuildBackgroundSummaries()
        }
        if (!mutationSlot.detached &&
            isScopeCurrentlyBoundToCredentials(targetScope) &&
            isExchangeBackedPosition(opened, targetScope, strategy, creds)
        ) {
            if (opened.stopLoss > 0.0) {
                syncExchangeStopLossAsync(mutationSlot, opened, previousStopLoss = 0.0, triggerTag = "OPEN")
            }
            if (opened.takeProfit > 0.0) {
                syncExchangeTakeProfitAsync(mutationSlot, opened, triggerTag = "OPEN")
            }
            if (targetScope.platform.isLotBased && (opened.stopLoss > 0.0 || opened.takeProfit > 0.0)) {
                syncLotPlatformSlTpAsync(mutationSlot, opened, triggerTag = "OPEN")
            }
        }
        AppResult.Success(opened)
    }

    override suspend fun closePosition(
        positionId: String,
        reason: String
    ): AppResult<TradeHistoryItem> = withContext(dispatchers.io) {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val targetScope = slot.scope
        val pos = slot.engine.getPositionById(positionId)
            ?: return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Position not found: $positionId",
                    userMessage = "Không tìm thấy vị thế để đóng."
                )
            )

        val strategy = strategyRegistry.get(targetScope.platform)
        val latestMap = marketRepository.getLatestPriceMap()
        val cachedExit = latestMap[pos.symbol]?.takeIf { !isAnomalousPriceForPosition(pos, it) }
        val exitPrice = cachedExit
            ?: strategy.fetchCurrentPrice(pos.symbol, pos.marketMode).getOrNull()
                ?.takeIf { !isAnomalousPriceForPosition(pos, it) }
            ?: pos.markPrice

        val creds = settingsRepository.loadCredentials(targetScope.platform, targetScope.env)
        val wasExchangeBacked = isExchangeBackedPosition(pos, targetScope, strategy, creds)
        if (wasExchangeBacked) {
            val exec = strategy.executeOrder(
                env = targetScope.env,
                creds = creds,
                symbol = pos.symbol,
                side = pos.side,
                amount = pos.amount,
                marketMode = pos.marketMode,
                leverage = pos.leverage,
                livePrice = exitPrice,
                isClose = true
            )
            if (exec is AppResult.Failure) {
                if (!targetScope.env.isTestnet) {
                    logger.e(FEATURE, "CLOSE", exec.error.userMessage, context = mapOf("symbol" to pos.symbol))
                    return@withContext exec
                }
                logger.w(FEATURE, "CLOSE", "Testnet exchange close failed for ${pos.symbol}: ${exec.error.userMessage}")
            }
        }

        val bound = isScopeCurrentlyBoundToCredentials(targetScope)
        if (!bound && !wasExchangeBacked) {
            return@withContext AppResult.Failure(
                AppError.ValidationError(
                    technicalMessage = "Session credentials replaced before local close for $positionId",
                    userMessage = "Phiên API đã thay đổi, hủy đóng vị thế cục bộ."
                )
            )
        }

        val (mutationSlot, closeRes, isAttached) = synchronized(slotLock) {
            val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
            val res = resolvedSlot.engine.closePosition(positionId, exitPrice, reason)
            if (res is AppResult.Success) {
                persistSlotState(resolvedSlot)
            }
            val attached = slotsByScope[targetScope] === resolvedSlot && !resolvedSlot.detached
            Triple(resolvedSlot, res, attached)
        }
        if (closeRes is AppResult.Failure) {
            logger.e(FEATURE, "CLOSE", closeRes.error.userMessage)
            return@withContext closeRes
        }

        val (closedPos, historyItem) = (closeRes as AppResult.Success).data
        cancelBreakevenPromptForPosition(closedPos.id)
        if (bound && isScopeCurrentlyBoundToCredentials(targetScope)) {
            cleanupAndCancelExchangeStopAsync(mutationSlot, closedPos)
        }
        val msg = "Đã đóng ${closedPos.side.id} ${closedPos.symbol} @ ${PriceFormatter.formatSmartPrice(exitPrice)} | PnL: ${PriceFormatter.formatUsdt(historyItem.pnlUsd, signed = true)} ${closedPos.quoteCurrency}"
        logger.success(FEATURE, "CLOSE", "$msg ($reason)")
        emitTradeAlert(
            TradeAlertEvent.OrderClosed(
                symbol = closedPos.symbol,
                sideId = closedPos.side.id,
                exitPrice = historyItem.exitPrice,
                pnlUsd = historyItem.pnlUsd,
                roePct = historyItem.roePct,
                quoteCurrency = closedPos.quoteCurrency,
                reason = historyItem.reason.ifBlank { reason },
                scopeLabel = targetScope.shortLabel(),
                eventId = closedPos.id
            )
        )

        if (activeScope == targetScope && isAttached && isScopeCurrentlyBoundToCredentials(targetScope)) {
            onSymbolClosed?.invoke(closedPos.symbol)
            publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
        } else {
            if (isAttached) {
                evictIfEmptyBackgroundSlot(mutationSlot)
            }
            rebuildBackgroundSummaries()
        }
        AppResult.Success(historyItem)
    }

    override suspend fun closeAllPositions(reason: String): AppResult<String> = withContext(dispatchers.io) {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val targetScope = slot.scope
        val openList = slot.engine.snapshotPositions()
        if (openList.isEmpty()) {
            return@withContext AppResult.Success("Hiện không có vị thế nào đang mở.")
        }

        val strategy = strategyRegistry.get(targetScope.platform)
        val creds = settingsRepository.loadCredentials(targetScope.platform, targetScope.env)
        val prices = HashMap(marketRepository.getLatestPriceMap())
        val closedPairs = mutableListOf<Pair<PositionItem, TradeHistoryItem>>()
        val failedClosures = mutableListOf<String>()

        for (pos in openList) {
            if (!isScopeCurrentlyBoundToCredentials(targetScope)) break
            val mapCandidate = (prices[pos.symbol] ?: prices[pos.symbol.uppercase(Locale.US)])
                ?.takeIf { !isAnomalousPriceForPosition(pos, it) }
            val exitPrice = mapCandidate
                ?: strategy.fetchCurrentPrice(pos.symbol, pos.marketMode).getOrNull()
                    ?.takeIf { !isAnomalousPriceForPosition(pos, it) }
                ?: pos.markPrice
            val wasExchangeBacked = isExchangeBackedPosition(pos, targetScope, strategy, creds)
            if (wasExchangeBacked) {
                if (!isScopeCurrentlyBoundToCredentials(targetScope)) break
                val exec = strategy.executeOrder(
                    env = targetScope.env,
                    creds = creds,
                    symbol = pos.symbol,
                    side = pos.side,
                    amount = pos.amount,
                    marketMode = pos.marketMode,
                    leverage = pos.leverage,
                    livePrice = exitPrice,
                    isClose = true
                )
                if (exec is AppResult.Failure) {
                    if (!targetScope.env.isTestnet) {
                        logger.e(
                            FEATURE,
                            "CLOSE_ALL",
                            "MAINNET close failed for ${pos.symbol}; preserving local position and exchange STOP_MARKET: ${exec.error.userMessage}",
                            context = mapOf("symbol" to pos.symbol)
                        )
                        failedClosures.add("${pos.symbol} (${exec.error.userMessage})")
                        continue
                    }
                    logger.w(FEATURE, "CLOSE_ALL", "Exchange close failed for ${pos.symbol}: ${exec.error.userMessage}")
                }
            }

            val boundNow = isScopeCurrentlyBoundToCredentials(targetScope)
            if (!boundNow && !wasExchangeBacked) break

            val (mutationSlot, closeRes, isAttached) = synchronized(slotLock) {
                val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
                val res = resolvedSlot.engine.closePosition(pos.id, exitPrice, reason)
                if (res is AppResult.Success) {
                    persistSlotState(resolvedSlot)
                }
                val attached = slotsByScope[targetScope] === resolvedSlot && !resolvedSlot.detached
                Triple(resolvedSlot, res, attached)
            }
            if (closeRes is AppResult.Success) {
                val pair = closeRes.data
                closedPairs.add(pair)
                cancelBreakevenPromptForPosition(pair.first.id)
                if (boundNow && isScopeCurrentlyBoundToCredentials(targetScope)) {
                    cleanupAndCancelExchangeStopAsync(mutationSlot, pair.first)
                    if (activeScope == targetScope && isAttached) {
                        onSymbolClosed?.invoke(pair.first.symbol)
                    }
                }
            }
        }

        if (closedPairs.isNotEmpty()) {
            val attachedSlot = synchronized(slotLock) {
                slotsByScope[targetScope]?.takeIf { !it.detached }
            }
            if (activeScope == targetScope && attachedSlot != null && isScopeCurrentlyBoundToCredentials(targetScope)) {
                publishActiveAndBackgroundState(prices)
            } else {
                if (attachedSlot != null) {
                    evictIfEmptyBackgroundSlot(attachedSlot)
                }
                rebuildBackgroundSummaries()
            }
            for ((closedPos, historyItem) in closedPairs) {
                emitTradeAlert(
                    TradeAlertEvent.OrderClosed(
                        symbol = closedPos.symbol,
                        sideId = closedPos.side.id,
                        exitPrice = historyItem.exitPrice,
                        pnlUsd = historyItem.pnlUsd,
                        roePct = historyItem.roePct,
                        quoteCurrency = closedPos.quoteCurrency,
                        reason = historyItem.reason.ifBlank { reason },
                        scopeLabel = targetScope.shortLabel(),
                        eventId = closedPos.id
                    )
                )
            }
        }

        if (failedClosures.isNotEmpty()) {
            val closedSummary = if (closedPairs.isNotEmpty()) {
                val totalPnl = closedPairs.sumOf { it.second.pnlUsd }
                "Đã đóng ${closedPairs.size}/${openList.size} vị thế (PnL: ${PriceFormatter.formatUsdt(totalPnl, signed = true)} ${targetScope.platform.quoteCurrency}). "
            } else {
                ""
            }
            val errMsg = "${closedSummary}Không thể đóng trên sàn MAINNET (đã giữ nguyên lệnh SL bảo vệ): ${failedClosures.joinToString("; ")}"
            logger.e(FEATURE, "CLOSE_ALL", errMsg)
            return@withContext AppResult.Failure(
                AppError.BotExecutionError(
                    technicalMessage = "closeAllPositions failed on MAINNET for: ${failedClosures.joinToString(", ")}",
                    userMessage = errMsg
                )
            )
        }

        val totalPnl = closedPairs.sumOf { it.second.pnlUsd }
        val msg = "Đã đóng ${closedPairs.size} vị thế | Tổng PnL: ${PriceFormatter.formatUsdt(totalPnl, signed = true)} ${targetScope.platform.quoteCurrency}"
        logger.success(FEATURE, "CLOSE_ALL", msg)
        AppResult.Success(msg)
    }

    override fun confirmPendingBreakeven(positionId: String): AppResult<String> {
        val req = breakevenCoordinator.confirm(positionId)
        pendingPromptScopeByPositionId.remove(positionId)
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val currentPos = slot.engine.getPositionById(positionId)
        if (req == null) {
            val msg = if (currentPos != null && currentPos.breakevenActivated) {
                "SL ${currentPos.symbol} đã được dời về hòa vốn @ ${PriceFormatter.formatSmartPrice(currentPos.stopLoss)}"
            } else {
                "Hộp thoại xác nhận Hòa Vốn đã hết hạn hoặc đã được xử lý trước đó."
            }
            return AppResult.Success(msg)
        }
        val res = executeBreakevenMoveForSlot(
            slot = slot,
            positionId = positionId,
            triggerPriceHint = req.triggerPrice,
            isAutoTimeout = false,
            triggerTag = "CONFIRM_BE"
        )
        when (res) {
            is AppResult.Success -> navigationBus.emit(AppNavCommand.ShowSnackbar(res.data, isError = false))
            is AppResult.Failure -> navigationBus.emit(AppNavCommand.ShowSnackbar(res.error.userMessage, isError = true))
        }
        return res
    }

    override fun declinePendingBreakeven(positionId: String): AppResult<String> {
        val req = breakevenCoordinator.decline(positionId)
        pendingPromptScopeByPositionId.remove(positionId)
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val pos = slot.engine.getPositionById(positionId)
        val res = slot.engine.markBreakevenPromptDeclined(positionId)
        if (res is AppResult.Success) {
            persistSlotState(slot)
            publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
            val sym = pos?.symbol ?: req?.symbol ?: positionId
            val msg = "Đã giữ nguyên SL cũ cho $sym"
            logger.i(FEATURE, "AUTO_BE", "Người dùng chọn giữ SL cũ cho $sym (bỏ qua tự kéo về hòa)")
            navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
            return AppResult.Success(msg)
        }
        return res
    }

    override fun moveSlToBreakeven(positionId: String): AppResult<String> {
        cancelBreakevenPromptForPosition(positionId)
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        return executeBreakevenMoveForSlot(
            slot = slot,
            positionId = positionId,
            triggerPriceHint = 0.0,
            isAutoTimeout = false,
            triggerTag = "MANUAL_BE"
        )
    }

    private fun executeAutoBreakevenAfterTimeout(req: PendingBreakevenRequest) {
        val targetScope = pendingPromptScopeByPositionId.remove(req.positionId) ?: activeScope
        val slot = slotsByScope[targetScope]?.takeIf { !it.detached } ?: return
        if (!isScopeCurrentlyBoundToCredentials(slot.scope)) return
        val pos = slot.engine.getPositionById(req.positionId) ?: return
        if (pos.breakevenActivated || pos.breakevenPromptDeclined) return

        val res = executeBreakevenMoveForSlot(
            slot = slot,
            positionId = req.positionId,
            triggerPriceHint = req.triggerPrice,
            isAutoTimeout = true,
            triggerTag = "AUTO_BE_TIMEOUT"
        )
        if (res is AppResult.Success) {
            val msg = "⏱️ Hết ${req.timeoutSeconds}s — tự động kéo SL ${pos.symbol} về hòa vốn @ ${PriceFormatter.formatSmartPrice(pos.entryPrice)}"
            navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
        } else if (res is AppResult.Failure) {
            logger.w(
                FEATURE,
                "AUTO_BE",
                "Không thể tự động kéo SL về hòa vốn sau ${req.timeoutSeconds}s cho ${pos.symbol}: ${res.error.userMessage}"
            )
        }
    }

    private fun executeBreakevenMoveForSlot(
        slot: SessionSlot,
        positionId: String,
        triggerPriceHint: Double,
        isAutoTimeout: Boolean,
        triggerTag: String
    ): AppResult<String> {
        val pos = slot.engine.getPositionById(positionId)
        val previousSl = pos?.stopLoss ?: 0.0
        val prices = marketRepository.getLatestPriceMap()
        val live = if (pos != null) {
            val candidate = prices[pos.symbol]
                ?: prices[pos.symbol.uppercase(Locale.US)]
                ?: slot.lastKnownPrices[pos.symbol]
                ?: slot.lastKnownPrices[pos.symbol.uppercase(Locale.US)]
            candidate?.takeIf { !isAnomalousPriceForPosition(pos, it) }
                ?: pos.markPrice.takeIf { it.isFinite() && it > 0.0 }
                ?: triggerPriceHint
        } else {
            triggerPriceHint
        }

        val (beStageLabel, beReasonVi) = when (triggerTag) {
            "CONFIRM_BE" -> "Auto-BE (Xác nhận)" to
                "Người dùng xác nhận kéo SL về hòa vốn trong hộp thoại 15 giây"
            "AUTO_BE_TIMEOUT" -> "Auto-BE (Hết 15s)" to
                "Tự động kéo SL về hòa vốn sau 15 giây không phản hồi"
            else -> "Dời Hòa Vốn (BE)" to
                "Người dùng bấm nút Hòa Vốn thủ công"
        }

        val res = slot.engine.moveSlToBreakeven(
            positionId = positionId,
            livePrice = live,
            stageLabel = beStageLabel,
            reasonVi = beReasonVi
        )
        if (res is AppResult.Success) {
            persistSlotState(slot)
            val logTag = if (isAutoTimeout) "AUTO_BE" else "BREAKEVEN"
            val logMsg = if (isAutoTimeout && pos != null) {
                "Auto-BE (hết 15s): Đã tự động dời SL ${pos.symbol} về hòa vốn @ ${PriceFormatter.formatSmartPrice(pos.entryPrice)}"
            } else {
                res.data
            }
            logger.success(FEATURE, logTag, logMsg)
            if (activeScope == slot.scope && !slot.detached) {
                publishActiveAndBackgroundState(prices)
            } else {
                rebuildBackgroundSummaries()
            }
            val updated = slot.engine.getPositionById(positionId)
            if (updated != null && updated.stopLoss > 0.0) {
                if (abs(updated.stopLoss - previousSl) > 1e-12) {
                    emitTradeAlert(
                        TradeAlertEvent.StopLossMoved(
                            symbol = updated.symbol,
                            sideId = updated.side.id,
                            oldStopLoss = previousSl,
                            newStopLoss = updated.stopLoss,
                            stageLabel = beStageLabel,
                            impactSummary = when (triggerTag) {
                                "AUTO_BE_TIMEOUT" ->
                                    "SL tự động dời về hòa sau 15s @ ${PriceFormatter.formatSmartPrice(updated.stopLoss)}"
                                "CONFIRM_BE" ->
                                    "Người dùng xác nhận Auto-BE @ ${PriceFormatter.formatSmartPrice(updated.stopLoss)}"
                                else ->
                                    "Đã dời SL về hòa vốn @ ${PriceFormatter.formatSmartPrice(updated.stopLoss)}"
                            },
                            scopeLabel = slot.scope.shortLabel(),
                            eventId = updated.id
                        )
                    )
                }
                syncExchangeStopLossAsync(slot, updated, previousStopLoss = previousSl, triggerTag = triggerTag)
                if (slot.scope.platform.isLotBased) {
                    syncLotPlatformSlTpAsync(slot, updated, triggerTag = triggerTag)
                }
            }
        } else if (res is AppResult.Failure) {
            logger.w(FEATURE, if (isAutoTimeout) "AUTO_BE" else "BREAKEVEN", res.error.userMessage)
        }
        return res
    }

    private fun cancelBreakevenPromptForPosition(positionId: String) {
        pendingPromptScopeByPositionId.remove(positionId)
        breakevenCoordinator.cancelForPosition(positionId)
    }

    private fun clearBreakevenPrompts() {
        pendingPromptScopeByPositionId.clear()
        breakevenCoordinator.clearAll()
    }

    override fun updatePositionTpSl(
        positionId: String,
        newSl: Double,
        newTp: Double
    ): AppResult<String> {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val pos = slot.engine.getPositionById(positionId)
        val previousSl = pos?.stopLoss ?: 0.0
        val previousTp = pos?.takeProfit ?: 0.0
        val prices = marketRepository.getLatestPriceMap()
        val live = pos?.let {
            val candidate = prices[it.symbol]
                ?: prices[it.symbol.uppercase(Locale.US)]
                ?: slot.lastKnownPrices[it.symbol]
                ?: slot.lastKnownPrices[it.symbol.uppercase(Locale.US)]
            candidate?.takeIf { px -> !isAnomalousPriceForPosition(it, px) }
                ?: it.markPrice.takeIf { px -> px.isFinite() && px > 0.0 }
                ?: it.entryPrice
        } ?: 0.0

        val res = slot.engine.updatePositionTpSl(positionId, newSl, newTp, live)
        if (res is AppResult.Success) {
            if (newSl.isFinite() && newSl > 0.0) {
                cancelBreakevenPromptForPosition(positionId)
            }
            persistSlotState(slot)
            logger.i(FEATURE, "TPSL", res.data)
            publishActiveAndBackgroundState(prices)
            val updated = slot.engine.getPositionById(positionId)
            if (updated != null) {
                if (newSl.isFinite() && newSl > 0.0) {
                    if (abs(updated.stopLoss - previousSl) > 1e-12) {
                        val slDiff = if (updated.side == TradeSide.LONG) {
                            updated.stopLoss - updated.entryPrice
                        } else {
                            updated.entryPrice - updated.stopLoss
                        }
                        val safeContract = if (updated.contractSize.isFinite() && updated.contractSize > 0.0) {
                            updated.contractSize
                        } else {
                            1.0
                        }
                        val vpp = if (updated.isLotUnit &&
                            updated.symbol.uppercase(Locale.US).startsWith("USD/") &&
                            updated.stopLoss > 0.0
                        ) {
                            safeContract / updated.stopLoss
                        } else if (updated.valuePerPoint.isFinite() && updated.valuePerPoint > 0.0) {
                            updated.valuePerPoint
                        } else {
                            safeContract.coerceAtLeast(1.0)
                        }
                        val projectedPnl = slDiff * updated.amount * vpp
                        val impact = if (projectedPnl >= 0.0) {
                            "🔒 Khóa lãi dự kiến: ${PriceFormatter.formatUsdt(projectedPnl, signed = true)} ${updated.quoteCurrency}"
                        } else {
                            "🛡️ Rủi ro chạm SL dự kiến: ${PriceFormatter.formatUsdt(projectedPnl, signed = true)} ${updated.quoteCurrency}"
                        }
                        emitTradeAlert(
                            TradeAlertEvent.StopLossMoved(
                                symbol = updated.symbol,
                                sideId = updated.side.id,
                                oldStopLoss = previousSl,
                                newStopLoss = updated.stopLoss,
                                stageLabel = "Cập nhật SL thủ công",
                                impactSummary = impact,
                                scopeLabel = slot.scope.shortLabel(),
                                eventId = updated.id
                            )
                        )
                    }
                    syncExchangeStopLossAsync(slot, updated, previousStopLoss = previousSl, triggerTag = "EDIT_SL")
                }
                val tpChangedOrUnsynced = newTp.isFinite() && newTp > 0.0 &&
                    (updated.exchangeTakeProfitOrderId.isBlank() || abs(newTp - previousTp) > 1e-12)
                if (tpChangedOrUnsynced) {
                    syncExchangeTakeProfitAsync(slot, updated, triggerTag = "EDIT_TP")
                }
                if (slot.scope.platform.isLotBased) {
                    syncLotPlatformSlTpAsync(slot, updated, triggerTag = "EDIT_SLTP")
                }
            }
        } else if (res is AppResult.Failure) {
            logger.w(FEATURE, "TPSL", res.error.userMessage)
        }
        return res
    }

    /**
     * Race-free sync of BOTH wallet balances AND live open exchange positions
     * (e.g., Binance Futures `/fapi/v2/positionRisk`) strictly bound to the captured [AccountScopeKey].
     */
    override suspend fun syncWalletAndLivePositions(): AppResult<AccountSummary> = withContext(dispatchers.io) {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        val targetScope = slot.scope
        val strategy = strategyRegistry.get(targetScope.platform)
        val creds = settingsRepository.loadCredentials(targetScope.platform, targetScope.env)

        if (AccountScopeKey.from(targetScope.platform, targetScope.env, creds) != targetScope) {
            return@withContext AppResult.Success(_accountSummary.value)
        }

        val walletRes = strategy.fetchWalletAssets(
            env = targetScope.env,
            creds = creds,
            fallbackBalance = slot.engine.walletBalance
        )
        if (!isScopeCurrentlyBoundToCredentials(targetScope)) {
            return@withContext AppResult.Success(_accountSummary.value)
        }

        var syncedStateChanged = false
        var mutationSlot: SessionSlot = slot
        when (walletRes) {
            is AppResult.Success -> {
                val (fetchedBal, assets) = walletRes.data
                val applied = synchronized(slotLock) {
                    if (!isScopeCurrentlyBoundToCredentials(targetScope)) {
                        false
                    } else {
                        val resolved = ensureAttachedSlotForMutationLocked(slot)
                        mutationSlot = resolved
                        resolved.cachedWalletAssets = assets
                        resolved.lastFetchedTradingBalance = fetchedBal
                        if (strategy.isLiveAccountConnected(creds)) {
                            val effectiveMode = if (activeScope == targetScope) {
                                marketRepository.session.value.marketMode
                            } else {
                                resolved.lastMarketMode
                            }
                            val modeBal = if (targetScope.platform.isLotBased) {
                                fetchedBal
                            } else {
                                resolveTradingBalanceForMode(
                                    assets = assets,
                                    marketMode = effectiveMode,
                                    quoteCurrency = targetScope.platform.quoteCurrency,
                                    fallbackBalance = fetchedBal
                                )
                            }
                            if (modeBal.isFinite() && modeBal >= 0.0) {
                                resolved.engine.setWalletBalance(modeBal)
                                syncedStateChanged = true
                            }
                        }
                        true
                    }
                }
                if (!applied) {
                    return@withContext AppResult.Success(_accountSummary.value)
                }
            }
            is AppResult.Failure -> {
                logger.w(FEATURE, "WALLET_SYNC", walletRes.error.userMessage)
            }
        }

        // Sync live open positions from exchange account (e.g., Binance Futures /fapi/v2/positionRisk)
        if (strategy.isLiveAccountConnected(creds)) {
            when (val posRes = strategy.fetchOpenPositions(targetScope.env, creds)) {
                is AppResult.Success -> {
                    val appliedPos = synchronized(slotLock) {
                        if (!isScopeCurrentlyBoundToCredentials(targetScope)) {
                            false
                        } else {
                            val resolved = ensureAttachedSlotForMutationLocked(mutationSlot)
                            mutationSlot = resolved
                            resolved.engine.mergeSyncedExchangePositions(posRes.data)
                            syncedStateChanged = true
                            true
                        }
                    }
                    if (!appliedPos) {
                        return@withContext AppResult.Success(_accountSummary.value)
                    }
                }
                is AppResult.Failure -> {
                    logger.w(FEATURE, "POS_SYNC", posRes.error.userMessage)
                }
            }
        }

        val (stillBound, isActiveAttached, finalSlot) = synchronized(slotLock) {
            if (!isScopeCurrentlyBoundToCredentials(targetScope)) {
                Triple(false, false, mutationSlot)
            } else {
                val resolved = ensureAttachedSlotForMutationLocked(mutationSlot)
                if (syncedStateChanged) {
                    persistSlotState(resolved)
                }
                val activeAttached = activeScope == targetScope &&
                    !resolved.detached &&
                    slotsByScope[targetScope] === resolved
                if (!activeAttached && !resolved.detached && resolved.engine.snapshotPositions().isNotEmpty()) {
                    slotsByScope.putIfAbsent(targetScope, resolved)
                }
                Triple(true, activeAttached, resolved)
            }
        }
        if (!stillBound) {
            return@withContext AppResult.Success(_accountSummary.value)
        }

        settingsRepository.refreshAuthSnapshot()
        if (isActiveAttached) {
            publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
            onWalletAssetsUpdated?.invoke()
        } else {
            rebuildBackgroundSummaries()
        }

        if (walletRes is AppResult.Failure) {
            AppResult.Failure(walletRes.error)
        } else {
            val resultSummary = if (isActiveAttached) {
                _accountSummary.value
            } else {
                finalSlot.engine.buildAccountSummary(
                    platform = targetScope.platform,
                    env = targetScope.env,
                    pricesBySymbol = finalSlot.lastKnownPrices,
                    walletAssets = finalSlot.cachedWalletAssets
                )
            }
            AppResult.Success(resultSummary)
        }
    }

    private fun resolveTradingBalanceForMode(
        assets: List<WalletAsset>,
        marketMode: MarketMode,
        quoteCurrency: String,
        fallbackBalance: Double
    ): Double {
        if (assets.isEmpty()) return fallbackBalance
        val targetCat = if (marketMode == MarketMode.SPOT) WalletCategory.SPOT else WalletCategory.FUTURES
        val exactQuote = assets.firstOrNull {
            it.category == targetCat && it.asset.equals(quoteCurrency, ignoreCase = true)
        }
        if (exactQuote != null) return exactQuote.total
        val catUsd = assets.filter { it.category == targetCat }.sumOf { it.usdValue }
        if (catUsd > 0.0) return catUsd
        return fallbackBalance
    }

    override fun resetDemoWallet(targetBalance: Double): AppResult<String> {
        val sess = marketRepository.session.value
        val slot = resolveForegroundSlot(sess.platform, sess.env)
        if (!slot.scope.env.isTestnet) {
            val msg = "Không thể Reset tài khoản trên chế độ MAINNET tiền thật!"
            return AppResult.Failure(AppError.ValidationError(technicalMessage = "Cannot reset MAINNET wallet", userMessage = msg))
        }
        slot.engine.resetAccount(targetBalance)
        clearBreakevenPrompts()
        val appliedBalance = slot.engine.walletBalance
        slot.stopSyncMutexByKey.clear()
        slot.stopSyncSeqByKey.clear()
        slot.lastSyncedStopPriceByKey.clear()
        slot.tpSyncMutexByKey.clear()
        slot.tpSyncSeqByKey.clear()
        slot.lastSyncedTpPriceByKey.clear()
        slot.cachedWalletAssets = emptyList()
        slot.lastFetchedTradingBalance = 0.0
        slot.lastKnownPrices = emptyMap()
        persistSlotState(slot)
        val msg = "Đã reset tài khoản ${slot.scope.env.labelFor(slot.scope.platform)} về \$${PriceFormatter.formatUsdt(appliedBalance)} ${slot.scope.platform.quoteCurrency}"
        logger.i(FEATURE, "DEMO", msg)
        publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
        onWalletAssetsUpdated?.invoke()
        return AppResult.Success(msg)
    }

    override fun onLivePricesUpdated(pricesBySymbol: Map<String, Double>): List<String> {
        val sess = marketRepository.session.value
        val active = resolveForegroundSlot(sess.platform, sess.env)
        val messages = evaluateSlotPriceEvents(active, pricesBySymbol, isBackground = false).toMutableList()

        // Zero-extra-network piggybacking: feed live WS ticks to sibling background sessions on the same platform
        if (pricesBySymbol.isNotEmpty()) {
            val siblingSlots = slotsByScope.values.filter { slot ->
                slot.scope != active.scope &&
                    slot.scope.platform == active.scope.platform &&
                    slot.engine.snapshotPositions().isNotEmpty() &&
                    isScopeCurrentlyBoundToCredentials(slot.scope)
            }
            for (bgSlot in siblingSlots) {
                messages.addAll(evaluateSlotPriceEvents(bgSlot, pricesBySymbol, isBackground = true))
            }
        }

        publishActiveAndBackgroundState(pricesBySymbol)
        return messages
    }

    override suspend fun monitorBackgroundSessionsPrices(
        sharedPricesByPlatform: Map<TradingPlatform, Map<String, Double>>
    ): List<String> = withContext(dispatchers.io) {
        val currentActive = activeScope
        val bgSlots = slotsByScope.values.filter { slot ->
            slot.scope != currentActive &&
                slot.engine.snapshotPositions().isNotEmpty() &&
                isScopeCurrentlyBoundToCredentials(slot.scope)
        }
        if (bgSlots.isEmpty()) {
            rebuildBackgroundSummaries()
            return@withContext emptyList()
        }

        val allMessages = mutableListOf<String>()
        for (slot in bgSlots) {
            if (slot.scope == activeScope || !isScopeCurrentlyBoundToCredentials(slot.scope)) continue
            val openPositions = slot.engine.snapshotPositions()
            if (openPositions.isEmpty()) continue

            val sharedForPlatform = sharedPricesByPlatform[slot.scope.platform].orEmpty()
            val strategy = strategyRegistry.get(slot.scope.platform)
            val slotPrices = HashMap<String, Double>(openPositions.size + 1)

            val uniqueSymbolModes = LinkedHashSet<Pair<String, MarketMode>>()
            for (pos in openPositions) {
                uniqueSymbolModes.add(pos.symbol to pos.marketMode)
            }

            for ((sym, mode) in uniqueSymbolModes) {
                val sharedPx = sharedForPlatform[sym]
                    ?: sharedForPlatform[sym.uppercase(Locale.US)]
                val resolved = if (sharedPx != null && sharedPx.isFinite() && sharedPx > 0.0) {
                    sharedPx
                } else {
                    strategy.fetchCurrentPrice(sym, mode).getOrNull()
                        ?.takeIf { it.isFinite() && it > 0.0 }
                        ?: 0.0
                }
                if (resolved > 0.0) {
                    slotPrices[sym] = resolved
                }
            }

            if (slotPrices.isNotEmpty() && slot.scope != activeScope && isScopeCurrentlyBoundToCredentials(slot.scope)) {
                allMessages.addAll(evaluateSlotPriceEvents(slot, slotPrices, isBackground = true))
            }
        }

        rebuildBackgroundSummaries()
        allMessages
    }

    override fun evaluateStructureTrailingStops(
        symbol: String,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        marketMode: MarketMode?,
        timeframe: String?
    ): List<PositionMonitorEvent.TrailingStopMoved> {
        val sess = marketRepository.session.value
        val active = resolveForegroundSlot(sess.platform, sess.env)
        return evaluateSlotStructureTrailingStops(
            slot = active,
            symbol = symbol,
            enrichedCandles = enrichedCandles,
            livePrice = livePrice,
            marketMode = marketMode,
            timeframe = timeframe,
            isBackground = false
        )
    }

    override suspend fun monitorBackgroundSessionsTrailingStops(): List<PositionMonitorEvent.TrailingStopMoved> =
        withContext(dispatchers.io) {
            val currentActive = activeScope
            val bgSlots = slotsByScope.values.filter { slot ->
                slot.scope != currentActive &&
                    slot.engine.snapshotPositions().isNotEmpty() &&
                    isScopeCurrentlyBoundToCredentials(slot.scope)
            }
            if (bgSlots.isEmpty()) return@withContext emptyList()

            val allMoved = mutableListOf<PositionMonitorEvent.TrailingStopMoved>()
            for (slot in bgSlots) {
                if (slot.scope == activeScope || !isScopeCurrentlyBoundToCredentials(slot.scope)) continue
                val openPositions = slot.engine.snapshotPositions()
                if (openPositions.isEmpty()) continue

                val fallbackTf = slot.lastTimeframe.ifBlank { "4h" }
                val uniqueTuples = LinkedHashSet<Triple<String, MarketMode, String>>()
                for (pos in openPositions) {
                    val symUpper = pos.symbol.uppercase(Locale.US)
                    val effectiveTf = pos.entryTimeframe.ifBlank { fallbackTf }.lowercase(Locale.US)
                    uniqueTuples.add(Triple(symUpper, pos.marketMode, effectiveTf))
                }

                val strategy = strategyRegistry.get(slot.scope.platform)
                for ((symUpper, mode, tf) in uniqueTuples) {
                    if (slot.scope == activeScope || !isScopeCurrentlyBoundToCredentials(slot.scope)) break
                    try {
                        val rawCandles = strategy.fetchCandles(
                            symbol = symUpper,
                            timeframe = tf,
                            limit = 140,
                            marketMode = mode
                        ).getOrNull() ?: continue
                        if (rawCandles.size < 10) continue

                        val enriched = analysisEngine.enrichCandles(rawCandles)
                        val livePrice = slot.lastKnownPrices[symUpper]?.takeIf { it.isFinite() && it > 0.0 }
                            ?: slot.lastKnownPrices.entries
                                .firstOrNull { it.key.equals(symUpper, ignoreCase = true) }
                                ?.value?.takeIf { it.isFinite() && it > 0.0 }
                            ?: enriched.last().close
                        if (!livePrice.isFinite() || livePrice <= 0.0) continue

                        val moved = evaluateSlotStructureTrailingStops(
                            slot = slot,
                            symbol = symUpper,
                            enrichedCandles = enriched,
                            livePrice = livePrice,
                            marketMode = mode,
                            timeframe = tf,
                            isBackground = true
                        )
                        if (moved.isNotEmpty()) {
                            allMoved.addAll(moved)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        logger.w(
                            FEATURE,
                            "BG_TRAIL_SL",
                            "Không lấy được nến cập nhật Trailing SL cho phiên nền [${slot.scope.shortLabel()}]",
                            context = mapOf("symbol" to symUpper, "timeframe" to tf, "mode" to mode.id),
                            throwable = t
                        )
                    }
                }
            }
            rebuildBackgroundSummaries()
            allMoved
        }

    private fun evaluateSlotPriceEvents(
        slot: SessionSlot,
        pricesBySymbol: Map<String, Double>,
        isBackground: Boolean
    ): List<String> {
        if (pricesBySymbol.isEmpty()) return emptyList()
        mergeSafeSlotPrices(slot, pricesBySymbol)

        val events = slot.engine.checkSlTpAndAutoBreakeven(
            pricesBySymbol = pricesBySymbol,
            deferBreakevenToPrompt = !isBackground
        )
        val messages = mutableListOf<String>()
        val bgPrefix = if (isBackground) "[${slot.scope.shortLabel()}] " else ""

        if (events.isNotEmpty()) {
            val strategy = strategyRegistry.get(slot.scope.platform)
            val creds = settingsRepository.loadCredentials(slot.scope.platform, slot.scope.env)
            var stateMutated = false

            for (ev in events) {
                when (ev) {
                    is PositionMonitorEvent.BreakevenRequested -> {
                        if (!isBackground) {
                            pendingPromptScopeByPositionId[ev.request.positionId] = slot.scope
                            val enqueued = breakevenCoordinator.enqueue(ev.request)
                            if (enqueued) {
                                logger.i(
                                    FEATURE,
                                    "AUTO_BE",
                                    "Chạm ngưỡng hòa vốn ${ev.request.symbol}: chờ xác nhận người dùng ${ev.request.timeoutSeconds}s (tự kéo về ${PriceFormatter.formatSmartPrice(ev.request.proposedBreakevenSl)})"
                                )
                            }
                        }
                    }
                    is PositionMonitorEvent.BreakevenMoved -> {
                        stateMutated = true
                        val msg = "${bgPrefix}Auto-BE kích hoạt: Dời SL ${ev.position.symbol} về hòa vốn @ ${PriceFormatter.formatSmartPrice(ev.position.entryPrice)}"
                        messages.add(msg)
                        logger.success(FEATURE, "AUTO_BE", msg)
                        navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
                        emitTradeAlert(
                            TradeAlertEvent.StopLossMoved(
                                symbol = ev.position.symbol,
                                sideId = ev.position.side.id,
                                oldStopLoss = ev.oldStopLoss,
                                newStopLoss = ev.position.stopLoss,
                                stageLabel = "Auto-BE Hòa Vốn",
                                impactSummary = "Tự động bảo vệ hòa vốn khi giá chạm ${PriceFormatter.formatSmartPrice(ev.triggerPrice)}",
                                scopeLabel = slot.scope.shortLabel(),
                                eventId = ev.position.id
                            )
                        )
                        if (ev.position.stopLoss > 0.0) {
                            syncExchangeStopLossAsync(
                                slot = slot,
                                positionSnapshot = ev.position,
                                previousStopLoss = ev.oldStopLoss,
                                triggerTag = "AUTO_BE"
                            )
                            if (slot.scope.platform.isLotBased) {
                                syncLotPlatformSlTpAsync(slot, ev.position, triggerTag = "AUTO_BE")
                            }
                        }
                    }
                    is PositionMonitorEvent.TrailingStopMoved -> {
                        stateMutated = true
                        val oldSlText = if (ev.oldStopLoss > 0.0) {
                            PriceFormatter.formatSmartPrice(ev.oldStopLoss)
                        } else {
                            "Chưa đặt"
                        }
                        val impactText = if (ev.isRiskReductionOnly) {
                            "Giảm rủi ro còn -${PriceFormatter.formatUsdt(ev.residualRiskUsd)} ${ev.position.quoteCurrency}"
                        } else {
                            "Khóa +${PriceFormatter.formatUsdt(ev.lockedProfitUsd)} ${ev.position.quoteCurrency}"
                        }
                        val prefix = if (ev.isRiskReductionOnly) "🛡️ Thu hẹp SL" else "🛡️ Trailing SL"
                        val msg = "${bgPrefix}$prefix ${ev.position.symbol}: $oldSlText → ${PriceFormatter.formatSmartPrice(ev.newStopLoss)} [${ev.stageLabel}] • $impactText"
                        messages.add(msg)
                        logger.success(FEATURE, "TRAIL_SL", msg)
                        navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
                        emitTradeAlert(
                            TradeAlertEvent.StopLossMoved(
                                symbol = ev.position.symbol,
                                sideId = ev.position.side.id,
                                oldStopLoss = ev.oldStopLoss,
                                newStopLoss = ev.newStopLoss,
                                stageLabel = ev.stageLabel.ifBlank { if (ev.isRiskReductionOnly) "Thu hẹp SL" else "Trailing SL" },
                                impactSummary = impactText,
                                scopeLabel = slot.scope.shortLabel(),
                                eventId = ev.position.id
                            )
                        )
                        syncExchangeStopLossAsync(
                            slot = slot,
                            positionSnapshot = ev.position,
                            previousStopLoss = ev.oldStopLoss,
                            triggerTag = if (ev.isRiskReductionOnly) "PRE_BE_TRAIL" else "TRAIL_SL"
                        )
                        if (slot.scope.platform.isLotBased) {
                            syncLotPlatformSlTpAsync(
                                slot = slot,
                                positionSnapshot = ev.position,
                                triggerTag = if (ev.isRiskReductionOnly) "PRE_BE_TRAIL" else "TRAIL_SL"
                            )
                        }
                    }
                    is PositionMonitorEvent.PositionClosed -> {
                        stateMutated = true
                        cancelBreakevenPromptForPosition(ev.closedPosition.id)
                        val msg = "${bgPrefix}${ev.message}"
                        messages.add(msg)
                        logger.success(FEATURE, "AUTO_CLOSE", msg)
                        navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
                        if (!isBackground) {
                            onSymbolClosed?.invoke(ev.closedPosition.symbol)
                        }

                        val closedPos = ev.closedPosition
                        val exitPrice = ev.historyItem.exitPrice
                        val closedAlert = TradeAlertEvent.OrderClosed(
                            symbol = closedPos.symbol,
                            sideId = closedPos.side.id,
                            exitPrice = ev.historyItem.exitPrice,
                            pnlUsd = ev.historyItem.pnlUsd,
                            roePct = ev.historyItem.roePct,
                            quoteCurrency = closedPos.quoteCurrency,
                            reason = ev.historyItem.reason.ifBlank { ev.message },
                            scopeLabel = slot.scope.shortLabel(),
                            eventId = closedPos.id
                        )
                        if (isExchangeBackedPosition(closedPos, slot.scope, strategy, creds)) {
                            val deferAlertUntilConfirmed = !slot.scope.env.isTestnet
                            if (!deferAlertUntilConfirmed) {
                                emitTradeAlert(closedAlert)
                            }
                            closeAndThenCancelExchangeStopAsync(
                                slot = slot,
                                closedPos = closedPos,
                                exitPrice = exitPrice,
                                deferredCloseAlert = if (deferAlertUntilConfirmed) closedAlert else null
                            )
                        } else {
                            emitTradeAlert(closedAlert)
                            cleanupAndCancelExchangeStopAsync(slot, closedPos)
                        }
                    }
                }
            }
            if (stateMutated) {
                persistSlotState(slot)
                if (isBackground) {
                    evictIfEmptyBackgroundSlot(slot)
                }
            }
        }

        return messages
    }

    private fun evaluateSlotStructureTrailingStops(
        slot: SessionSlot,
        symbol: String,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        marketMode: MarketMode?,
        timeframe: String?,
        isBackground: Boolean
    ): List<PositionMonitorEvent.TrailingStopMoved> {
        if (symbol.isBlank() || enrichedCandles.size < 10 || !livePrice.isFinite() || livePrice <= 0.0) {
            return emptyList()
        }
        val openPositions = slot.engine.snapshotPositions()
        if (openPositions.isEmpty()) return emptyList()

        val fallbackTf = if (!isBackground) {
            marketRepository.session.value.timeframe
        } else {
            slot.lastTimeframe.ifBlank { "4h" }
        }
        val matching = openPositions.filter { pos ->
            if (!pos.symbol.equals(symbol, ignoreCase = true)) return@filter false
            if (marketMode != null && pos.marketMode != marketMode) return@filter false
            if (!timeframe.isNullOrBlank()) {
                val effectiveTf = pos.entryTimeframe.ifBlank { fallbackTf }
                if (!effectiveTf.equals(timeframe, ignoreCase = true)) return@filter false
            }
            true
        }
        if (matching.isEmpty()) return emptyList()

        val nowMs = System.currentTimeMillis()
        val movedEvents = mutableListOf<PositionMonitorEvent.TrailingStopMoved>()
        val bgPrefix = if (isBackground) "[${slot.scope.shortLabel()}] " else ""

        for (pos in matching) {
            if (isAnomalousPriceForPosition(pos, livePrice)) continue
            val decision = analysisEngine.evaluateTrailingStop(
                position = pos,
                enrichedCandles = enrichedCandles,
                livePrice = livePrice,
                nowMs = nowMs
            )
            if (!decision.shouldUpdate) continue
            if (decision.stageLabel.equals("Auto-BE + Phí", ignoreCase = true)) {
                if (pos.breakevenPromptDeclined && !pos.breakevenActivated) continue
                if (!isBackground && breakevenCoordinator.isPending(pos.id)) continue
            }

            val applied = slot.engine.applyTrailingStop(
                positionId = pos.id,
                newStopLoss = decision.newStopLoss,
                stageLabel = decision.stageLabel,
                reasonVi = decision.reasonVi,
                livePrice = livePrice,
                nowMs = nowMs
            )
            if (applied is AppResult.Success) {
                val ev = applied.data
                if (ev.position.breakevenActivated) {
                    cancelBreakevenPromptForPosition(pos.id)
                }
                movedEvents.add(ev)
                val oldSlText = if (ev.oldStopLoss > 0.0) {
                    PriceFormatter.formatSmartPrice(ev.oldStopLoss)
                } else {
                    "Chưa đặt"
                }
                val impactText = if (ev.isRiskReductionOnly) {
                    "Giảm rủi ro còn -${PriceFormatter.formatUsdt(ev.residualRiskUsd)} ${ev.position.quoteCurrency}"
                } else {
                    "Khóa +${PriceFormatter.formatUsdt(ev.lockedProfitUsd)} ${ev.position.quoteCurrency}"
                }
                val prefix = if (ev.isRiskReductionOnly) "🛡️ Thu hẹp SL" else "🛡️ Trailing SL"
                val msg = "${bgPrefix}$prefix ${ev.position.symbol} (${ev.position.side.id}): " +
                    "$oldSlText → ${PriceFormatter.formatSmartPrice(ev.newStopLoss)} " +
                    "[${ev.stageLabel}] • $impactText"
                logger.success(
                    FEATURE,
                    "TRAIL_SL",
                    msg,
                    context = mapOf(
                        "scope" to slot.scope.shortLabel(),
                        "symbol" to ev.position.symbol,
                        "stage" to ev.stageLabel,
                        "newSl" to ev.newStopLoss,
                        "lockedUsd" to ev.lockedProfitUsd,
                        "residualRiskUsd" to ev.residualRiskUsd,
                        "riskReductionOnly" to ev.isRiskReductionOnly
                    )
                )
                navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))
                emitTradeAlert(
                    TradeAlertEvent.StopLossMoved(
                        symbol = ev.position.symbol,
                        sideId = ev.position.side.id,
                        oldStopLoss = ev.oldStopLoss,
                        newStopLoss = ev.newStopLoss,
                        stageLabel = ev.stageLabel.ifBlank { if (ev.isRiskReductionOnly) "Thu hẹp SL" else "Trailing SL cấu trúc" },
                        impactSummary = impactText,
                        scopeLabel = slot.scope.shortLabel(),
                        eventId = ev.position.id
                    )
                )
                syncExchangeStopLossAsync(
                    slot = slot,
                    positionSnapshot = ev.position,
                    previousStopLoss = ev.oldStopLoss,
                    triggerTag = if (ev.isRiskReductionOnly) "PRE_BE_TRAIL" else "TRAIL_SL"
                )
                if (slot.scope.platform.isLotBased) {
                    syncLotPlatformSlTpAsync(
                        slot = slot,
                        positionSnapshot = ev.position,
                        triggerTag = if (ev.isRiskReductionOnly) "PRE_BE_TRAIL" else "TRAIL_SL"
                    )
                }
            }
        }

        if (movedEvents.isNotEmpty()) {
            val merged = HashMap(slot.lastKnownPrices).apply { put(symbol, livePrice) }
            slot.lastKnownPrices = merged
            persistSlotState(slot)
            if (!isBackground && activeScope == slot.scope) {
                val prices = HashMap(marketRepository.getLatestPriceMap()).apply {
                    put(symbol, livePrice)
                }
                publishActiveAndBackgroundState(prices)
            } else {
                rebuildBackgroundSummaries()
            }
        }
        return movedEvents
    }

    private fun evictIfEmptyBackgroundSlot(slot: SessionSlot) {
        if (slot.scope == activeScope) return
        if (slot.engine.snapshotPositions().isNotEmpty()) return
        synchronized(slotLock) {
            if (slot.scope != activeScope &&
                slot.engine.snapshotPositions().isEmpty() &&
                slot.engine !== positionEngine
            ) {
                if (slotsByScope.remove(slot.scope, slot)) {
                    slot.detached = true
                }
            }
        }
    }

    private fun stopSyncKey(symbol: String, side: TradeSide): String =
        "${symbol.trim().uppercase(Locale.US)}_${side.id}"

    private fun isExchangeBackedPosition(
        pos: PositionItem,
        scopeKey: AccountScopeKey,
        strategy: ExchangeStrategy,
        creds: PlatformCredentials
    ): Boolean {
        if (pos.entryOrderId.startsWith("PAPER_FALLBACK") || pos.entryOrderId.startsWith("Paper ")) {
            return false
        }
        return !scopeKey.env.isTestnet || strategy.isLiveAccountConnected(creds)
    }

    private fun findTrackedPosition(
        slot: SessionSlot,
        positionId: String,
        symbol: String,
        side: TradeSide,
        entryTimestampMs: Long
    ): PositionItem? =
        slot.engine.getPositionById(positionId)
            ?: slot.engine.snapshotPositions().firstOrNull {
                it.symbol.equals(symbol, ignoreCase = true) &&
                    it.side == side &&
                    (entryTimestampMs <= 0L || it.entryTimestampMs == entryTimestampMs)
            }

    private fun syncExchangeStopLossAsync(
        slot: SessionSlot,
        positionSnapshot: PositionItem,
        previousStopLoss: Double,
        triggerTag: String
    ) {
        if (positionSnapshot.id.isBlank() || !positionSnapshot.stopLoss.isFinite() || positionSnapshot.stopLoss <= 0.0) return
        if (positionSnapshot.entryOrderId.startsWith("PAPER_FALLBACK") || positionSnapshot.entryOrderId.startsWith("Paper ")) return

        val slotScope = slot.scope
        val key = stopSyncKey(positionSnapshot.symbol, positionSnapshot.side)
        val seqCounter = slot.stopSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val mySeq = seqCounter.incrementAndGet()
        val mutex = slot.stopSyncMutexByKey.computeIfAbsent(key) { Mutex() }

        scope.launch(dispatchers.io + exceptionHandler) {
            mutex.withLock {
                if (seqCounter.get() != mySeq) {
                    return@withLock
                }
                if (slot.detached || !isScopeCurrentlyBoundToCredentials(slotScope)) {
                    return@withLock
                }
                val pos = findTrackedPosition(
                    slot = slot,
                    positionId = positionSnapshot.id,
                    symbol = positionSnapshot.symbol,
                    side = positionSnapshot.side,
                    entryTimestampMs = positionSnapshot.entryTimestampMs
                ) ?: return@withLock
                if (pos.entryOrderId.startsWith("PAPER_FALLBACK") || pos.entryOrderId.startsWith("Paper ")) {
                    return@withLock
                }
                val effectiveTargetStop = pos.stopLoss
                if (!effectiveTargetStop.isFinite() || effectiveTargetStop <= 0.0) {
                    return@withLock
                }

                val strategy = strategyRegistry.get(slotScope.platform)
                val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
                if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) != slotScope) {
                    return@withLock
                }
                val rollbackStop = slot.lastSyncedStopPriceByKey[key]
                    ?: previousStopLoss.takeIf { it.isFinite() && it > 0.0 }
                    ?: 0.0
                when (
                    val res = strategy.syncProtectiveStopOrder(
                        env = slotScope.env,
                        creds = creds,
                        symbol = pos.symbol,
                        side = pos.side,
                        stopPrice = effectiveTargetStop,
                        marketMode = pos.marketMode,
                        existingStopOrderId = pos.exchangeStopOrderId,
                        fallbackStopPrice = rollbackStop
                    )
                ) {
                    is AppResult.Success -> {
                        val newOrderId = res.data
                        if (newOrderId.isNotBlank()) {
                            val (updatedPos, isActiveAttached, stillBound) = synchronized(slotLock) {
                                val boundNow = isScopeCurrentlyBoundToCredentials(slotScope)
                                val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
                                val currentPos = findTrackedPosition(
                                    slot = resolvedSlot,
                                    positionId = pos.id,
                                    symbol = pos.symbol,
                                    side = pos.side,
                                    entryTimestampMs = pos.entryTimestampMs
                                )
                                if (currentPos != null) {
                                    resolvedSlot.lastSyncedStopPriceByKey[key] = effectiveTargetStop
                                    resolvedSlot.engine.setExchangeStopOrderId(currentPos.id, newOrderId)
                                    persistSlotState(resolvedSlot)
                                }
                                val activeAttached = activeScope == slotScope &&
                                    !resolvedSlot.detached &&
                                    slotsByScope[slotScope] === resolvedSlot &&
                                    boundNow
                                Triple(currentPos, activeAttached, boundNow)
                            }
                            if (updatedPos != null) {
                                if (isActiveAttached) {
                                    publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                                } else {
                                    rebuildBackgroundSummaries()
                                }
                                logger.i(
                                    FEATURE,
                                    "EXCH_SL",
                                    "Đã đồng bộ STOP_MARKET #$newOrderId lên sàn ${slotScope.platform.shortBadge} (${pos.symbol} @ ${PriceFormatter.formatSmartPrice(effectiveTargetStop)}) [$triggerTag]"
                                )
                            } else if (stillBound) {
                                val cancelOrphan = strategy.cancelProtectiveStopOrder(
                                    env = slotScope.env,
                                    creds = creds,
                                    symbol = pos.symbol,
                                    marketMode = pos.marketMode,
                                    stopOrderId = newOrderId
                                )
                                if (cancelOrphan is AppResult.Failure) {
                                    logger.w(
                                        FEATURE,
                                        "EXCH_SL",
                                        "Không hủy được lệnh STOP_MARKET mồ côi #$newOrderId (${pos.symbol}): ${cancelOrphan.error.userMessage}"
                                    )
                                } else {
                                    logger.i(
                                        FEATURE,
                                        "EXCH_SL",
                                        "Đã tự động hủy lệnh STOP_MARKET #$newOrderId vì vị thế ${pos.symbol} vừa đóng"
                                    )
                                }
                            }
                        }
                    }
                    is AppResult.Failure -> {
                        val survivingId = (res.error as? AppError.BotExecutionError)?.survivingStopOrderId
                        val (stillBound, isActiveAttached, updatedAny) = synchronized(slotLock) {
                            val boundNow = isScopeCurrentlyBoundToCredentials(slotScope)
                            if (!boundNow || slot.detached) {
                                Triple(boundNow, false, false)
                            } else {
                                var mutated = false
                                if (survivingId != null) {
                                    val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
                                    val currentPos = findTrackedPosition(
                                        slot = resolvedSlot,
                                        positionId = pos.id,
                                        symbol = pos.symbol,
                                        side = pos.side,
                                        entryTimestampMs = pos.entryTimestampMs
                                    )
                                    if (currentPos != null) {
                                        resolvedSlot.engine.setExchangeStopOrderId(currentPos.id, survivingId)
                                        if (survivingId.isBlank()) {
                                            resolvedSlot.lastSyncedStopPriceByKey.remove(key)
                                        }
                                        persistSlotState(resolvedSlot)
                                        mutated = true
                                    }
                                }
                                val activeAttached = activeScope == slotScope &&
                                    !slot.detached &&
                                    slotsByScope[slotScope] === slot
                                Triple(true, activeAttached, mutated)
                            }
                        }
                        if (updatedAny) {
                            if (isActiveAttached) {
                                publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                            } else {
                                rebuildBackgroundSummaries()
                            }
                        }
                        logger.w(
                            FEATURE,
                            "EXCH_SL",
                            "Đồng bộ STOP_MARKET ${pos.symbol} @ ${PriceFormatter.formatSmartPrice(effectiveTargetStop)} [$triggerTag] thất bại: ${res.error.userMessage}",
                            context = mapOf("symbol" to pos.symbol, "trigger" to triggerTag, "scope" to slotScope.shortLabel())
                        )
                        if (stillBound && !slotScope.env.isTestnet) {
                            val bgPrefix = if (activeScope != slotScope) "[${slotScope.shortLabel()}] " else ""
                            val snackMsg = when {
                                survivingId != null && survivingId.isNotBlank() ->
                                    "${bgPrefix}⚠️ Chưa dời được SL ${pos.symbol}; đã khôi phục SL cũ #$survivingId trên sàn: ${res.error.userMessage}"
                                survivingId == "" ->
                                    "${bgPrefix}🚨 CẢNH BÁO: Vị thế ${pos.symbol} hiện KHÔNG có SL trên sàn ${slotScope.platform.shortBadge}! ${res.error.userMessage}"
                                else ->
                                    "${bgPrefix}⚠️ Chưa đồng bộ được SL lên sàn ${slotScope.platform.shortBadge} (${pos.symbol}): ${res.error.userMessage}"
                            }
                            navigationBus.emit(AppNavCommand.ShowSnackbar(snackMsg, isError = true))
                        }
                    }
                }
            }
        }
    }

    private fun syncExchangeTakeProfitAsync(
        slot: SessionSlot,
        positionSnapshot: PositionItem,
        triggerTag: String
    ) {
        if (positionSnapshot.id.isBlank() ||
            positionSnapshot.marketMode != MarketMode.FUTURES ||
            !positionSnapshot.takeProfit.isFinite() ||
            positionSnapshot.takeProfit <= 0.0
        ) {
            return
        }
        if (positionSnapshot.entryOrderId.startsWith("PAPER_FALLBACK") || positionSnapshot.entryOrderId.startsWith("Paper ")) {
            return
        }

        val slotScope = slot.scope
        val key = stopSyncKey(positionSnapshot.symbol, positionSnapshot.side)
        val seqCounter = slot.tpSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val mySeq = seqCounter.incrementAndGet()
        val mutex = slot.tpSyncMutexByKey.computeIfAbsent(key) { Mutex() }

        scope.launch(dispatchers.io + exceptionHandler) {
            mutex.withLock {
                if (seqCounter.get() != mySeq) {
                    return@withLock
                }
                if (slot.detached || !isScopeCurrentlyBoundToCredentials(slotScope)) {
                    return@withLock
                }
                val pos = findTrackedPosition(
                    slot = slot,
                    positionId = positionSnapshot.id,
                    symbol = positionSnapshot.symbol,
                    side = positionSnapshot.side,
                    entryTimestampMs = positionSnapshot.entryTimestampMs
                ) ?: return@withLock
                if (pos.entryOrderId.startsWith("PAPER_FALLBACK") || pos.entryOrderId.startsWith("Paper ")) {
                    return@withLock
                }
                val effectiveTargetTp = pos.takeProfit
                if (!effectiveTargetTp.isFinite() || effectiveTargetTp <= 0.0) {
                    return@withLock
                }

                val strategy = strategyRegistry.get(slotScope.platform)
                val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
                if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) != slotScope) {
                    return@withLock
                }
                if (!isExchangeBackedPosition(pos, slotScope, strategy, creds)) {
                    return@withLock
                }

                when (
                    val res = strategy.syncTakeProfitOrder(
                        env = slotScope.env,
                        creds = creds,
                        symbol = pos.symbol,
                        side = pos.side,
                        takeProfitPrice = effectiveTargetTp,
                        marketMode = pos.marketMode,
                        existingTpOrderId = pos.exchangeTakeProfitOrderId
                    )
                ) {
                    is AppResult.Success -> {
                        val newTpOrderId = res.data
                        if (newTpOrderId.isNotBlank()) {
                            val (updatedPos, isActiveAttached, stillBound) = synchronized(slotLock) {
                                val boundNow = isScopeCurrentlyBoundToCredentials(slotScope)
                                val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
                                val currentPos = findTrackedPosition(
                                    slot = resolvedSlot,
                                    positionId = pos.id,
                                    symbol = pos.symbol,
                                    side = pos.side,
                                    entryTimestampMs = pos.entryTimestampMs
                                )
                                if (currentPos != null) {
                                    resolvedSlot.lastSyncedTpPriceByKey[key] = effectiveTargetTp
                                    resolvedSlot.engine.setExchangeTakeProfitOrderId(currentPos.id, newTpOrderId)
                                    persistSlotState(resolvedSlot)
                                }
                                val activeAttached = activeScope == slotScope &&
                                    !resolvedSlot.detached &&
                                    slotsByScope[slotScope] === resolvedSlot &&
                                    boundNow
                                Triple(currentPos, activeAttached, boundNow)
                            }
                            if (updatedPos != null) {
                                if (isActiveAttached) {
                                    publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                                } else {
                                    rebuildBackgroundSummaries()
                                }
                                logger.i(
                                    FEATURE,
                                    "EXCH_TP",
                                    "Đã đồng bộ TAKE_PROFIT_MARKET #$newTpOrderId lên sàn ${slotScope.platform.shortBadge} (${pos.symbol} @ ${PriceFormatter.formatSmartPrice(effectiveTargetTp)}) [$triggerTag]"
                                )
                            } else if (stillBound) {
                                val cancelOrphan = strategy.cancelTakeProfitOrder(
                                    env = slotScope.env,
                                    creds = creds,
                                    symbol = pos.symbol,
                                    marketMode = pos.marketMode,
                                    tpOrderId = newTpOrderId
                                )
                                if (cancelOrphan is AppResult.Failure) {
                                    logger.w(
                                        FEATURE,
                                        "EXCH_TP",
                                        "Không hủy được lệnh TAKE_PROFIT_MARKET mồ côi #$newTpOrderId (${pos.symbol}): ${cancelOrphan.error.userMessage}"
                                    )
                                } else {
                                    logger.i(
                                        FEATURE,
                                        "EXCH_TP",
                                        "Đã tự động hủy lệnh TAKE_PROFIT_MARKET #$newTpOrderId vì vị thế ${pos.symbol} vừa đóng"
                                    )
                                }
                            }
                        }
                    }
                    is AppResult.Failure -> {
                        val survivingTpId = (res.error as? AppError.BotExecutionError)?.survivingTakeProfitOrderId
                        if (survivingTpId != null) {
                            val (isActiveAttached, updatedAny) = synchronized(slotLock) {
                                val boundNow = isScopeCurrentlyBoundToCredentials(slotScope)
                                if (!boundNow || slot.detached) {
                                    false to false
                                } else {
                                    var mutated = false
                                    val resolvedSlot = ensureAttachedSlotForMutationLocked(slot)
                                    val currentPos = findTrackedPosition(
                                        slot = resolvedSlot,
                                        positionId = pos.id,
                                        symbol = pos.symbol,
                                        side = pos.side,
                                        entryTimestampMs = pos.entryTimestampMs
                                    )
                                    if (currentPos != null) {
                                        resolvedSlot.engine.setExchangeTakeProfitOrderId(currentPos.id, survivingTpId)
                                        if (survivingTpId.isBlank()) {
                                            resolvedSlot.lastSyncedTpPriceByKey.remove(key)
                                        }
                                        persistSlotState(resolvedSlot)
                                        mutated = true
                                    }
                                    val activeAttached = activeScope == slotScope &&
                                        !resolvedSlot.detached &&
                                        slotsByScope[slotScope] === resolvedSlot
                                    activeAttached to mutated
                                }
                            }
                            if (updatedAny) {
                                if (isActiveAttached) {
                                    publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                                } else {
                                    rebuildBackgroundSummaries()
                                }
                            }
                        }
                        logger.w(
                            FEATURE,
                            "EXCH_TP",
                            "Đồng bộ TAKE_PROFIT_MARKET ${pos.symbol} @ ${PriceFormatter.formatSmartPrice(effectiveTargetTp)} [$triggerTag] thất bại: ${res.error.userMessage}",
                            context = mapOf("symbol" to pos.symbol, "trigger" to triggerTag, "scope" to slotScope.shortLabel())
                        )
                    }
                }
            }
        }
    }

    private fun syncLotPlatformSlTpAsync(
        slot: SessionSlot,
        positionSnapshot: PositionItem,
        triggerTag: String
    ) {
        val slotScope = slot.scope
        if (!slotScope.platform.isLotBased || slot.detached) return
        if (positionSnapshot.entryOrderId.startsWith("PAPER_FALLBACK") || positionSnapshot.entryOrderId.startsWith("Paper ")) {
            return
        }
        scope.launch(dispatchers.io + exceptionHandler) {
            if (slot.detached || !isScopeCurrentlyBoundToCredentials(slotScope)) return@launch
            val strategy = strategyRegistry.get(slotScope.platform)
            val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
            if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) != slotScope) return@launch
            if (!isExchangeBackedPosition(positionSnapshot, slotScope, strategy, creds)) return@launch
            if (slotScope.platform.isMt5 && creds.mt5BridgeUrl.isBlank()) return@launch
            if (slotScope.platform.isExness && !strategy.isLiveAccountConnected(creds)) return@launch
            val res = strategy.syncPositionSlTpOnBridge(
                env = slotScope.env,
                creds = creds,
                symbol = positionSnapshot.symbol,
                side = positionSnapshot.side,
                stopLoss = positionSnapshot.stopLoss,
                takeProfit = positionSnapshot.takeProfit
            )
            val targetName = if (slotScope.platform.isExness) "Exness API" else "MT5 Bridge"
            val tag = if (slotScope.platform.isExness) "EXNESS_SLTP" else "MT5_SLTP"
            if (res is AppResult.Failure) {
                logger.w(
                    FEATURE,
                    tag,
                    "Đồng bộ SL/TP lên $targetName thất bại (${positionSnapshot.symbol}) [$triggerTag]: ${res.error.userMessage}"
                )
            } else {
                logger.i(
                    FEATURE,
                    tag,
                    "Đã đồng bộ SL/TP lên $targetName (${positionSnapshot.symbol}) [$triggerTag]"
                )
            }
        }
    }

    private fun closeAndThenCancelExchangeStopAsync(
        slot: SessionSlot,
        closedPos: PositionItem,
        exitPrice: Double,
        deferredCloseAlert: TradeAlertEvent.OrderClosed? = null
    ) {
        val slotScope = slot.scope
        val key = stopSyncKey(closedPos.symbol, closedPos.side)
        val seqCounter = slot.stopSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val closeSeq = seqCounter.incrementAndGet()
        val mutex = slot.stopSyncMutexByKey.computeIfAbsent(key) { Mutex() }
        val tpSeqCounter = slot.tpSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val closeTpSeq = tpSeqCounter.incrementAndGet()
        val tpMutex = slot.tpSyncMutexByKey.computeIfAbsent(key) { Mutex() }

        scope.launch(dispatchers.io + exceptionHandler) {
            try {
                mutex.withLock {
                    if (!isScopeCurrentlyBoundToCredentials(slotScope)) {
                        return@withLock
                    }
                    val strategy = strategyRegistry.get(slotScope.platform)
                    val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
                    if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) != slotScope) {
                        return@withLock
                    }
                    val closeRes = strategy.executeOrder(
                        env = slotScope.env,
                        creds = creds,
                        symbol = closedPos.symbol,
                        side = closedPos.side,
                        amount = closedPos.amount,
                        marketMode = closedPos.marketMode,
                        leverage = closedPos.leverage,
                        livePrice = exitPrice,
                        isClose = true
                    )
                    if (closeRes is AppResult.Failure) {
                        if (!slotScope.env.isTestnet) {
                            val bgPrefix = if (activeScope != slotScope) "[${slotScope.shortLabel()}] " else ""
                            val errMsg = "${bgPrefix}⚠️ Đóng lệnh ${closedPos.symbol} trên sàn MAINNET thất bại: ${closeRes.error.userMessage}. Đã giữ nguyên SL sàn & đang đồng bộ lại ví — hãy kiểm tra trực tiếp trên sàn!"
                            logger.e(FEATURE, "AUTO_CLOSE", errMsg, context = mapOf("symbol" to closedPos.symbol, "scope" to slotScope.shortLabel()))
                            navigationBus.emit(AppNavCommand.ShowSnackbar(errMsg, isError = true))
                            if (activeScope == slotScope) {
                                syncWalletAndLivePositions()
                            } else {
                                syncSlotFromExchangeOnFailure(slot)
                            }
                        } else {
                            logger.w(
                                FEATURE,
                                "AUTO_CLOSE",
                                "Đóng lệnh ${closedPos.symbol} trên Testnet thất bại (giữ nguyên SL sàn): ${closeRes.error.userMessage}",
                                context = mapOf("symbol" to closedPos.symbol, "scope" to slotScope.shortLabel())
                            )
                        }
                        return@withLock
                    }

                    if (deferredCloseAlert != null) {
                        emitTradeAlert(deferredCloseAlert)
                    }

                    val stopOrderId = closedPos.exchangeStopOrderId
                    if (stopOrderId.isNotBlank()) {
                        val cancelRes = strategy.cancelProtectiveStopOrder(
                            env = slotScope.env,
                            creds = creds,
                            symbol = closedPos.symbol,
                            marketMode = closedPos.marketMode,
                            stopOrderId = stopOrderId
                        )
                        if (cancelRes is AppResult.Failure) {
                            logger.w(
                                FEATURE,
                                "EXCH_SL",
                                "Không hủy được STOP_MARKET #$stopOrderId (${closedPos.symbol}): ${cancelRes.error.userMessage}",
                                context = mapOf("symbol" to closedPos.symbol, "orderId" to stopOrderId)
                            )
                        } else {
                            logger.i(
                                FEATURE,
                                "EXCH_SL",
                                "Đã hủy STOP_MARKET #$stopOrderId (${closedPos.symbol}) sau khi xác nhận đóng vị thế trên sàn"
                            )
                        }
                    }

                    val tpOrderId = closedPos.exchangeTakeProfitOrderId
                    if (tpOrderId.isNotBlank()) {
                        tpMutex.withLock {
                            val cancelTpRes = strategy.cancelTakeProfitOrder(
                                env = slotScope.env,
                                creds = creds,
                                symbol = closedPos.symbol,
                                marketMode = closedPos.marketMode,
                                tpOrderId = tpOrderId
                            )
                            if (cancelTpRes is AppResult.Failure) {
                                logger.w(
                                    FEATURE,
                                    "EXCH_TP",
                                    "Không hủy được TAKE_PROFIT_MARKET #$tpOrderId (${closedPos.symbol}): ${cancelTpRes.error.userMessage}",
                                    context = mapOf("symbol" to closedPos.symbol, "orderId" to tpOrderId)
                                )
                            } else {
                                logger.i(
                                    FEATURE,
                                    "EXCH_TP",
                                    "Đã hủy TAKE_PROFIT_MARKET #$tpOrderId (${closedPos.symbol}) sau khi xác nhận đóng vị thế trên sàn"
                                )
                            }
                        }
                    }
                }
            } finally {
                if (seqCounter.get() == closeSeq) {
                    slot.stopSyncMutexByKey.remove(key, mutex)
                    slot.stopSyncSeqByKey.remove(key, seqCounter)
                    slot.lastSyncedStopPriceByKey.remove(key)
                }
                if (tpSeqCounter.get() == closeTpSeq) {
                    slot.tpSyncMutexByKey.remove(key, tpMutex)
                    slot.tpSyncSeqByKey.remove(key, tpSeqCounter)
                    slot.lastSyncedTpPriceByKey.remove(key)
                }
            }
        }
    }

    private suspend fun syncSlotFromExchangeOnFailure(slot: SessionSlot) {
        val slotScope = slot.scope
        if (!isScopeCurrentlyBoundToCredentials(slotScope)) return
        val strategy = strategyRegistry.get(slotScope.platform)
        val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
        if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) != slotScope) return
        if (!strategy.isLiveAccountConnected(creds)) return
        when (val posRes = strategy.fetchOpenPositions(slotScope.env, creds)) {
            is AppResult.Success -> {
                val (applied, isActiveAttached) = synchronized(slotLock) {
                    if (!isScopeCurrentlyBoundToCredentials(slotScope)) {
                        false to false
                    } else {
                        val mutationSlot = ensureAttachedSlotForMutationLocked(slot)
                        mutationSlot.engine.mergeSyncedExchangePositions(posRes.data)
                        persistSlotState(mutationSlot)
                        val activeAttached = activeScope == slotScope &&
                            !mutationSlot.detached &&
                            slotsByScope[slotScope] === mutationSlot
                        if (!activeAttached &&
                            !mutationSlot.detached &&
                            mutationSlot.engine.snapshotPositions().isNotEmpty()
                        ) {
                            slotsByScope.putIfAbsent(slotScope, mutationSlot)
                        }
                        true to activeAttached
                    }
                }
                if (!applied) return
                if (isActiveAttached) {
                    publishActiveAndBackgroundState(marketRepository.getLatestPriceMap())
                } else {
                    rebuildBackgroundSummaries()
                }
            }
            is AppResult.Failure -> {
                logger.w(FEATURE, "POS_SYNC", posRes.error.userMessage)
            }
        }
    }

    private fun cleanupAndCancelExchangeStopAsync(slot: SessionSlot, pos: PositionItem) {
        cleanupAndCancelExchangeTakeProfitAsync(slot, pos)
        val slotScope = slot.scope
        val key = stopSyncKey(pos.symbol, pos.side)
        val seqCounter = slot.stopSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val closeSeq = seqCounter.incrementAndGet()
        val stopOrderId = pos.exchangeStopOrderId
        val mutex = slot.stopSyncMutexByKey[key]
        if (stopOrderId.isBlank()) {
            if (mutex == null) {
                if (seqCounter.get() == closeSeq) {
                    slot.stopSyncSeqByKey.remove(key, seqCounter)
                    slot.lastSyncedStopPriceByKey.remove(key)
                }
            } else {
                scope.launch(dispatchers.io + exceptionHandler) {
                    try {
                        mutex.withLock { }
                    } finally {
                        if (seqCounter.get() == closeSeq) {
                            slot.stopSyncMutexByKey.remove(key, mutex)
                            slot.stopSyncSeqByKey.remove(key, seqCounter)
                            slot.lastSyncedStopPriceByKey.remove(key)
                        }
                    }
                }
            }
            return
        }

        scope.launch(dispatchers.io + exceptionHandler) {
            val runCancel: suspend () -> Unit = {
                if (isScopeCurrentlyBoundToCredentials(slotScope)) {
                    val strategy = strategyRegistry.get(slotScope.platform)
                    val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
                    if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) == slotScope) {
                        val res = strategy.cancelProtectiveStopOrder(
                            env = slotScope.env,
                            creds = creds,
                            symbol = pos.symbol,
                            marketMode = pos.marketMode,
                            stopOrderId = stopOrderId
                        )
                        if (res is AppResult.Failure) {
                            logger.w(
                                FEATURE,
                                "EXCH_SL",
                                "Không hủy được STOP_MARKET #$stopOrderId (${pos.symbol}): ${res.error.userMessage}",
                                context = mapOf("symbol" to pos.symbol, "orderId" to stopOrderId)
                            )
                        } else {
                            logger.i(
                                FEATURE,
                                "EXCH_SL",
                                "Đã hủy STOP_MARKET #$stopOrderId (${pos.symbol}) sau khi đóng vị thế"
                            )
                        }
                    }
                }
            }
            try {
                if (mutex != null) {
                    mutex.withLock { runCancel() }
                } else {
                    runCancel()
                }
            } finally {
                if (seqCounter.get() == closeSeq) {
                    if (mutex != null) {
                        slot.stopSyncMutexByKey.remove(key, mutex)
                    }
                    slot.stopSyncSeqByKey.remove(key, seqCounter)
                    slot.lastSyncedStopPriceByKey.remove(key)
                }
            }
        }
    }

    private fun cleanupAndCancelExchangeTakeProfitAsync(slot: SessionSlot, pos: PositionItem) {
        val slotScope = slot.scope
        val key = stopSyncKey(pos.symbol, pos.side)
        val seqCounter = slot.tpSyncSeqByKey.computeIfAbsent(key) { AtomicLong(0L) }
        val closeSeq = seqCounter.incrementAndGet()
        val tpOrderId = pos.exchangeTakeProfitOrderId
        val mutex = slot.tpSyncMutexByKey[key]
        if (tpOrderId.isBlank()) {
            if (mutex == null) {
                if (seqCounter.get() == closeSeq) {
                    slot.tpSyncSeqByKey.remove(key, seqCounter)
                    slot.lastSyncedTpPriceByKey.remove(key)
                }
            } else {
                scope.launch(dispatchers.io + exceptionHandler) {
                    try {
                        mutex.withLock { }
                    } finally {
                        if (seqCounter.get() == closeSeq) {
                            slot.tpSyncMutexByKey.remove(key, mutex)
                            slot.tpSyncSeqByKey.remove(key, seqCounter)
                            slot.lastSyncedTpPriceByKey.remove(key)
                        }
                    }
                }
            }
            return
        }

        scope.launch(dispatchers.io + exceptionHandler) {
            val runCancel: suspend () -> Unit = {
                if (isScopeCurrentlyBoundToCredentials(slotScope)) {
                    val strategy = strategyRegistry.get(slotScope.platform)
                    val creds = settingsRepository.loadCredentials(slotScope.platform, slotScope.env)
                    if (AccountScopeKey.from(slotScope.platform, slotScope.env, creds) == slotScope) {
                        val res = strategy.cancelTakeProfitOrder(
                            env = slotScope.env,
                            creds = creds,
                            symbol = pos.symbol,
                            marketMode = pos.marketMode,
                            tpOrderId = tpOrderId
                        )
                        if (res is AppResult.Failure) {
                            logger.w(
                                FEATURE,
                                "EXCH_TP",
                                "Không hủy được TAKE_PROFIT_MARKET #$tpOrderId (${pos.symbol}): ${res.error.userMessage}",
                                context = mapOf("symbol" to pos.symbol, "orderId" to tpOrderId)
                            )
                        } else {
                            logger.i(
                                FEATURE,
                                "EXCH_TP",
                                "Đã hủy TAKE_PROFIT_MARKET #$tpOrderId (${pos.symbol}) sau khi đóng vị thế"
                            )
                        }
                    }
                }
            }
            try {
                if (mutex != null) {
                    mutex.withLock { runCancel() }
                } else {
                    runCancel()
                }
            } finally {
                if (seqCounter.get() == closeSeq) {
                    if (mutex != null) {
                        slot.tpSyncMutexByKey.remove(key, mutex)
                    }
                    slot.tpSyncSeqByKey.remove(key, seqCounter)
                    slot.lastSyncedTpPriceByKey.remove(key)
                }
            }
        }
    }

    private fun isAnomalousPriceForPosition(pos: PositionItem, candidatePrice: Double): Boolean {
        if (!candidatePrice.isFinite() || candidatePrice <= 0.0) return true
        val ref = pos.markPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: pos.entryPrice.takeIf { it.isFinite() && it > 0.0 }
            ?: return true
        val ratio = candidatePrice / ref
        return !ratio.isFinite() || ratio > MAX_SINGLE_TICK_RATIO || ratio < MIN_SINGLE_TICK_RATIO
    }

    private fun mergeSafeSlotPrices(slot: SessionSlot, incoming: Map<String, Double>) {
        if (incoming.isEmpty()) return
        val openPositions = slot.engine.snapshotPositions()
        val merged = HashMap(slot.lastKnownPrices)
        for ((sym, px) in incoming) {
            if (!px.isFinite() || px <= 0.0) continue
            val matchingPos = openPositions.firstOrNull { it.symbol.equals(sym, ignoreCase = true) }
            if (matchingPos != null && isAnomalousPriceForPosition(matchingPos, px)) {
                val ref = matchingPos.markPrice.takeIf { it.isFinite() && it > 0.0 } ?: matchingPos.entryPrice
                logger.w(
                    FEATURE,
                    "PRICE_GUARD",
                    "Bỏ qua tick giá bất thường cho $sym: ${PriceFormatter.formatSmartPrice(px)} (ref=${PriceFormatter.formatSmartPrice(ref)})"
                )
                continue
            }
            merged[sym] = px
        }
        slot.lastKnownPrices = merged
    }

    private fun publishActiveAndBackgroundState(pricesBySymbol: Map<String, Double>) {
        val slot = activeSlot()
        val posSnapshot = slot.engine.snapshotPositions()
        val histSnapshot = slot.engine.snapshotHistory()
        mergeSafeSlotPrices(slot, pricesBySymbol)
        val summary = slot.engine.buildAccountSummary(
            platform = slot.scope.platform,
            env = slot.scope.env,
            pricesBySymbol = pricesBySymbol,
            walletAssets = slot.cachedWalletAssets
        )
        _positions.value = posSnapshot
        _history.value = histSnapshot
        _accountSummary.value = summary
        rebuildBackgroundSummaries()
    }

    private fun rebuildBackgroundSummaries() {
        val currentActive = activeScope
        val summaries = ArrayList<BackgroundSessionSummary>()
        for (slot in slotsByScope.values) {
            if (slot.scope == currentActive) continue
            if (!isScopeCurrentlyBoundToCredentials(slot.scope)) continue
            val openList = slot.engine.snapshotPositions()
            if (openList.isEmpty()) continue
            val pnl = openList.sumOf { pos ->
                val candidate = slot.lastKnownPrices[pos.symbol]
                    ?: slot.lastKnownPrices[pos.symbol.uppercase(Locale.US)]
                val px = if (candidate != null && !isAnomalousPriceForPosition(pos, candidate)) {
                    candidate
                } else {
                    pos.markPrice
                }
                pos.unrealizedPnl(px)
            }
            val preview = openList
                .map { it.symbol.substringBefore("/") }
                .distinct()
                .take(3)
                .joinToString(", ")
            summaries.add(
                BackgroundSessionSummary(
                    platform = slot.scope.platform,
                    env = slot.scope.env,
                    accountId = slot.scope.accountId,
                    openPositionsCount = openList.size,
                    unrealizedPnlUsd = if (pnl.isFinite()) pnl else 0.0,
                    quoteCurrency = slot.scope.platform.quoteCurrency,
                    symbolsPreview = preview
                )
            )
        }
        summaries.sortWith(
            compareBy<BackgroundSessionSummary> { it.platform.ordinal }
                .thenBy { it.env.ordinal }
                .thenBy { it.accountId }
        )
        _backgroundSessions.value = summaries
        notifyPositionsCountIfChanged(
            openCount = _positions.value.size,
            bgCount = summaries.sumOf { it.openPositionsCount }
        )
    }

    private fun notifyPositionsCountIfChanged(openCount: Int, bgCount: Int) {
        val changed = synchronized(slotLock) {
            if (openCount == lastReportedOpenCount && bgCount == lastReportedBgCount) {
                false
            } else {
                lastReportedOpenCount = openCount
                lastReportedBgCount = bgCount
                true
            }
        }
        if (changed) {
            onPositionsCountChanged?.invoke(openCount)
        }
    }

    private fun emitTradeAlert(event: TradeAlertEvent) {
        try {
            onTradeAlert?.invoke(event)
        } catch (t: Throwable) {
            logger.w(FEATURE, "ALERT", "Lỗi phát sự kiện thông báo lệnh", throwable = t)
        }
    }

    private fun persistSlotState(slot: SessionSlot) {
        stateStore.updateState(slot.scope.platform, slot.scope.env, slot.scope.accountId) { prev ->
            prev.copy(
                walletBalance = slot.engine.walletBalance,
                realizedPnlTotal = slot.engine.realizedPnlTotal,
                positions = slot.engine.snapshotPositions(),
                history = slot.engine.snapshotHistory()
            )
        }
    }
}
