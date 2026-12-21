package com.example.mybot.feature.exchange.data

import com.example.mybot.core.common.AppError
import com.example.mybot.core.common.AppResult
import com.example.mybot.core.common.DispatcherProvider
import com.example.mybot.core.common.ExnessApiSigner
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.common.getOrNull
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AdvisorNarrative
import com.example.mybot.core.contracts.AnalysisEnginePort
import com.example.mybot.core.contracts.AppNavCommand
import com.example.mybot.core.contracts.AppNavigationBus
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.MarketLimits
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.MtfFilterMode
import com.example.mybot.core.contracts.SettingsRepository
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.network.BinanceWebSocketManager
import com.example.mybot.core.network.ExnessWebSocketManager
import com.example.mybot.core.network.MiniTickerTick
import com.example.mybot.core.network.Mt5BridgeWebSocketManager
import com.example.mybot.core.storage.BotStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class MarketSizingParams(
    val balanceUsd: Double = 10000.0,
    val riskPerTrade: Double = 0.015,
    val maxExposure: Double = 0.30,
    val allowedSymbols: List<String> = emptyList(),
    val maxScanCoins: Int = 40,
    val tradingTimeframe: String = AutoBotConfig.FOLLOW_CHART_TIMEFRAME,
    val minVolume24hUsd: Double = AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD,
    val enforceLiquidityFilter: Boolean = true,
    val mtfFilterMode: MtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
)

data class TrackedPositionRef(
    val symbol: String,
    val marketMode: MarketMode,
    val entryTimeframe: String = "",
    val platform: TradingPlatform = TradingPlatform.BINANCE
)

/**
 * Focused Single Source of Truth (SSOT) [MarketRepository] owning ONLY market session state,
 * live prices, OHLCV candles, 24h tickers, quant recommendation, advisor narrative, scanner results,
 * and structured realtime sync loops protected by [CoroutineExceptionHandler].
 */
class DefaultMarketRepository(
    private val scope: CoroutineScope,
    private val strategyRegistry: ExchangeStrategyRegistry,
    private val analysisEngine: AnalysisEnginePort,
    private val stateStore: BotStateStore,
    private val settingsRepository: SettingsRepository,
    private val navigationBus: AppNavigationBus,
    private val httpClient: OkHttpClient,
    private val dispatchers: DispatcherProvider,
    private val logger: AppLogger
) : MarketRepository {

    companion object {
        private const val FEATURE = "MARKET"
        private const val LAYER = "REPO"
        private const val FAST_POLL_INTERVAL_MS = 1_500L
        private const val MT5_FAST_POLL_INTERVAL_MS = 1_000L
        private const val MARKET_REFRESH_INTERVAL_MS = 15_000L
        private const val WS_STALE_FALLBACK_MS = 3_500L
        private const val WS_ACTIVE_UI_THROTTLE_MS = 150L
        private const val WS_TICKER_BATCH_THROTTLE_MS = 750L
        private const val WS_SINGLE_TICKER_PATCH_THROTTLE_MS = 350L
        private const val WS_POSITIONS_PUSH_THROTTLE_MS = 400L
        private const val REST_TICKER_REFRESH_WHEN_WS_LIVE_MS = 45_000L
        private const val REST_TICKER_REFRESH_FALLBACK_MS = 5_000L
        private const val BG_PRICE_POLL_INTERVAL_MS = 4_000L
        private const val MAX_SCAN_CONCURRENCY = 8
        private const val MAX_HTF_CACHE_ENTRIES = 96

        private val MT5_CRYPTO_TO_BINANCE = mapOf(
            "BTC/USD" to "BTC/USDT",
            "ETH/USD" to "ETH/USDT",
            "SOL/USD" to "SOL/USDT",
            "BNB/USD" to "BNB/USDT",
            "XRP/USD" to "XRP/USDT",
            "DOGE/USD" to "DOGE/USDT"
        )
        private val BINANCE_TO_MT5_CRYPTO =
            MT5_CRYPTO_TO_BINANCE.entries.associate { (mt5Sym, binSym) -> binSym to mt5Sym }
    }

    private data class CachedHtfCandles(
        val fetchedAtMs: Long,
        val candles: List<Candle>
    )

    // Decoupled coordination hooks wired by AppContainer (zero circular constructor dependency)
    @Volatile
    var onSessionSwitched: (suspend (TradingPlatform, AccountEnv) -> Unit)? = null

    @Volatile
    var onLoopsStarted: (suspend () -> Unit)? = null

    @Volatile
    var onFastTickPrices: ((Map<String, Double>) -> Unit)? = null

    @Volatile
    var onSymbolCandlesUpdated: ((symbol: String, enrichedCandles: List<Candle>, livePrice: Double, marketMode: MarketMode, timeframe: String) -> Unit)? = null

    @Volatile
    var onScanCompleted: (suspend (List<TradeRecommendation>) -> Unit)? = null

    @Volatile
    var openPositionSymbolsProvider: () -> List<TrackedPositionRef> = { emptyList() }

    @Volatile
    var backgroundOpenSymbolsProvider: (TradingPlatform) -> Set<String> = { emptySet() }

    @Volatile
    var sizingParamsProvider: () -> MarketSizingParams = { MarketSizingParams() }

    @Volatile
    var heldAssetsProvider: () -> List<WalletAsset> = { emptyList() }

    @Volatile
    var isAutoBotEnabledProvider: () -> Boolean = { false }

    @Volatile
    var accountIdProvider: (TradingPlatform, AccountEnv) -> String = { platform, env ->
        AccountScopeKey.resolveAccountId(platform, env, settingsRepository.loadCredentials(platform, env))
    }

    @Volatile
    var onBackgroundPriceMonitorTick: (suspend (Map<TradingPlatform, Map<String, Double>>) -> Unit)? = null

    @Volatile
    var onBackgroundTrailingTick: (suspend () -> Unit)? = null

    private val exceptionHandler = createSafeExceptionHandler(logger, FEATURE, LAYER)
    private val latestPrices = ConcurrentHashMap<String, Double>()
    private val htfCandleCache = ConcurrentHashMap<String, CachedHtfCandles>()
    private val clockFormatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    }
    private val sessionGeneration = AtomicLong(0L)
    private val scanGeneration = AtomicLong(0L)
    private val scanMutex = Mutex()
    private val loopsRunning = AtomicBoolean(false)

    @Volatile
    private var activeAccountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID

    @Volatile
    private var lastTickerRefreshMs: Long = 0L

    @Volatile
    private var lastWsUiPushMs: Long = 0L

    @Volatile
    private var lastWsTickMs: Long = 0L

    @Volatile
    private var lastWsActiveAggTradeMs: Long = 0L

    @Volatile
    private var lastExnessWsTickMs: Long = 0L

    @Volatile
    private var lastMt5BridgeWsTickMs: Long = 0L

    @Volatile
    private var lastTickerBatchPushMs: Long = 0L

    @Volatile
    private var lastSingleTickerPatchMs: Long = 0L

    @Volatile
    private var lastPositionsPushMs: Long = 0L

    @Volatile
    private var lastBgPricePollMs: Long = 0L

    @Volatile
    private var lastAnyTickMs: Long = 0L

    @Volatile
    private var activeScanIsWalletOnly: Boolean = false

    @Volatile
    private var mt5PaxgWsActive: Boolean = false

    private var fastLoopJob: Job? = null
    private var marketLoopJob: Job? = null
    private var scanJob: Job? = null

    private val _session = MutableStateFlow(TradingSessionState())
    override val session: StateFlow<TradingSessionState> = _session.asStateFlow()

    private val _livePrice = MutableStateFlow(LivePriceState())
    override val livePrice: StateFlow<LivePriceState> = _livePrice.asStateFlow()

    private val _candles = MutableStateFlow<List<Candle>>(emptyList())
    override val candles: StateFlow<List<Candle>> = _candles.asStateFlow()

    private val _tickers = MutableStateFlow<List<MarketPairTicker>>(emptyList())
    override val tickers: StateFlow<List<MarketPairTicker>> = _tickers.asStateFlow()

    private val _recommendation = MutableStateFlow<TradeRecommendation?>(null)
    override val recommendation: StateFlow<TradeRecommendation?> = _recommendation.asStateFlow()

    private val _narrative = MutableStateFlow<AdvisorNarrative?>(null)
    override val narrative: StateFlow<AdvisorNarrative?> = _narrative.asStateFlow()

    private val _scannerResults = MutableStateFlow<List<TradeRecommendation>>(emptyList())
    override val scannerResults: StateFlow<List<TradeRecommendation>> = _scannerResults.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    override val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    override val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val wsManager = BinanceWebSocketManager(
        client = httpClient,
        dispatchers = dispatchers,
        logger = logger,
        scope = scope,
        onPriceTick = { symbol, price -> handleWsPriceTick(symbol, price) },
        onKlineUpdate = { symbol, tf, candle, isClosed ->
            handleWsKlineUpdate(symbol, tf, candle, isClosed)
        },
        onStatusChanged = { connected, statusText ->
            val sess = _session.value
            if (sess.platform == TradingPlatform.BINANCE) {
                _livePrice.update { it.copy(wsConnected = connected, wsStatusText = statusText) }
            } else if (sess.platform.isLotBased && shouldAcceptLotBinanceWsForSymbol(sess.platform, sess.activeSymbol)) {
                val badge = if (connected) "BINANCE WS" else resolveLotPlatformStatusLabel(sess.platform, sess.activeSymbol)
                _livePrice.update { it.copy(wsConnected = connected || it.price > 0.0, wsStatusText = badge) }
            }
        },
        onMiniTickersBatch = { batch -> handleWsMiniTickers(batch) }
    )

    private val exnessWsManager = ExnessWebSocketManager(
        client = httpClient,
        dispatchers = dispatchers,
        logger = logger,
        scope = scope,
        onTick = { symbol, bid, ask, tsMs -> onExnessWsTick(symbol, bid, ask, tsMs) },
        onStatusChanged = { connected, statusText -> onExnessWsStatusChanged(connected, statusText) }
    )

    private val mt5BridgeWsManager = Mt5BridgeWebSocketManager(
        client = httpClient,
        dispatchers = dispatchers,
        logger = logger,
        scope = scope,
        onTick = { symbol, bid, ask, timeMs -> onMt5BridgeWsTick(symbol, bid, ask, timeMs) },
        onStatusChanged = { connected, statusText -> onMt5BridgeWsStatusChanged(connected, statusText) }
    )

    init {
        restoreInitialSession()
    }

    private fun restoreInitialSession() {
        val meta = stateStore.loadSessionMeta()
        val platform = meta.platform
        var env = meta.env

        // Smooth MT5 auto-fallback to DEMO on cold start if MAINNET has no PC/VPS Bridge configured
        if (platform.isMt5 && !env.isTestnet) {
            val mt5Creds = settingsRepository.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
            if (mt5Creds.mt5BridgeUrl.isBlank()) {
                env = AccountEnv.TESTNET
                stateStore.saveSessionMeta(platform, env)
            }
        }

        // Smooth EXNESS auto-fallback to DEMO on cold start if MAINNET has no valid API credentials
        if (platform.isExness && !env.isTestnet) {
            val exCreds = settingsRepository.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
            val hasExCreds = exCreds.exnessAccountId.isNotBlank() &&
                ExnessApiSigner.detectAuthMode(exCreds.apiKey, exCreds.apiSecret) != null
            if (!hasExCreds) {
                env = AccountEnv.TESTNET
                stateStore.saveSessionMeta(platform, env)
            }
        }

        val resolvedAccountId = accountIdProvider(platform, env)
        activeAccountId = resolvedAccountId
        val saved = stateStore.loadState(platform, env, resolvedAccountId)
        val activeSym = saved.activeSymbol.ifBlank { platform.defaultSymbol }
        val mode = saved.marketMode
        val lev = if (mode == MarketMode.SPOT) 1 else saved.leverage.coerceIn(1, 100)

        _session.value = TradingSessionState(
            platform = platform,
            env = env,
            activeSymbol = activeSym,
            timeframe = saved.timeframe.ifBlank { "4h" },
            marketMode = mode,
            leverage = lev
        )
        _livePrice.value = LivePriceState(
            symbol = activeSym,
            price = 0.0,
            direction = 0,
            wsConnected = false,
            wsStatusText = when (platform) {
                TradingPlatform.BINANCE -> "ĐANG KẾT NỐI WS..."
                TradingPlatform.EXNESS, TradingPlatform.MT5 -> resolveLotPlatformStatusLabel(platform, activeSym)
            },
            lastSyncTime = "--:--:--"
        )
        logger.i(
            FEATURE,
            "INIT",
            "Khởi động ApexQuant: ${platform.shortBadge} (${env.labelFor(platform)}) | AutoBot: TẮT (An toàn)",
            context = mapOf("symbol" to activeSym, "timeframe" to _session.value.timeframe)
        )
    }

    override fun startRealtimeLoops() {
        if (!loopsRunning.compareAndSet(false, true)) return

        reconnectStreamForCurrentState()
        scope.launch(dispatchers.io + exceptionHandler) {
            refreshNow(forceOhlcv = true)
            onLoopsStarted?.invoke()
        }

        fastLoopJob?.cancel()
        fastLoopJob = scope.launch(dispatchers.io + exceptionHandler) {
            while (isActive) {
                try {
                    runFastTickCycle()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logger.w(FEATURE, "TICK", "Lỗi chu kỳ cập nhật giá nhanh", throwable = t)
                }
                val pollIntervalMs = if (_session.value.platform.isLotBased) {
                    MT5_FAST_POLL_INTERVAL_MS
                } else {
                    FAST_POLL_INTERVAL_MS
                }
                delay(pollIntervalMs)
            }
        }

        marketLoopJob?.cancel()
        marketLoopJob = scope.launch(dispatchers.io + exceptionHandler) {
            while (isActive) {
                delay(MARKET_REFRESH_INTERVAL_MS)
                try {
                    refreshActiveMarket(forceOhlcv = true)
                    evaluateNonActiveOpenPositionTrailingStops()
                    onBackgroundTrailingTick?.let { bgTrailHook ->
                        try {
                            bgTrailHook.invoke()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            logger.w(FEATURE, "BG_TRAIL_SL", "Lỗi cập nhật Trailing SL các phiên chạy nền", throwable = t)
                        }
                    }
                    val now = System.currentTimeMillis()
                    val wsHealthy = isBinanceWsHealthy(now)
                    val tickerRefreshTtl = if (wsHealthy) {
                        REST_TICKER_REFRESH_WHEN_WS_LIVE_MS
                    } else {
                        REST_TICKER_REFRESH_FALLBACK_MS
                    }
                    if (_tickers.value.isEmpty() || now - lastTickerRefreshMs > tickerRefreshTtl) {
                        refreshMarketTickers()
                    }
                    if (isAutoBotEnabledProvider() && (scanJob == null || scanJob?.isActive != true)) {
                        scanJob = scope.launch(dispatchers.io + exceptionHandler) {
                            scanMarket(walletOnly = false)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logger.w(FEATURE, "SYNC", "Lỗi chu kỳ đồng bộ thị trường", throwable = t)
                }
            }
        }
    }

    override fun stopRealtimeLoops() {
        loopsRunning.set(false)
        fastLoopJob?.cancel()
        fastLoopJob = null
        marketLoopJob?.cancel()
        marketLoopJob = null
        scanJob?.cancel()
        scanJob = null
        wsManager.disconnect()
        exnessWsManager.disconnect()
        mt5BridgeWsManager.disconnect()
    }

    override fun forceReconnectRealtimeStreams() {
        if (!loopsRunning.get()) {
            startRealtimeLoops()
            return
        }
        logger.i(
            FEATURE,
            "WATCHDOG",
            "Kết nối lại luồng giá realtime cho ${_session.value.platform.shortBadge}"
        )
        reconnectStreamForCurrentState()
    }

    /**
     * Reconnects active realtime WebSocket streams if (and only if) realtime loops are already running,
     * ensuring credential/transport updates take effect immediately without starting loops in offline tests.
     */
    fun reconnectRealtimeStreamsIfRunning() {
        if (loopsRunning.get()) {
            reconnectStreamForCurrentState()
        }
    }

    override fun getLastRealtimeTickMs(): Long =
        maxOf(
            lastAnyTickMs,
            maxOf(
                lastWsTickMs,
                maxOf(lastExnessWsTickMs, maxOf(lastMt5BridgeWsTickMs, lastTickerRefreshMs))
            )
        )

    override suspend fun refreshNow(forceOhlcv: Boolean): AppResult<Unit> = withContext(dispatchers.io) {
        val activeRes = refreshActiveMarket(forceOhlcv = forceOhlcv)
        if (_tickers.value.isEmpty() || forceOhlcv) {
            refreshMarketTickers()
        }
        activeRes
    }

    override suspend fun switchPlatform(
        platform: TradingPlatform,
        envOverride: AccountEnv?
    ): AppResult<String> = withContext(dispatchers.io) {
        // Invalidate any in-flight fast tick immediately before changing platform/environment
        sessionGeneration.incrementAndGet()
        val current = _session.value
        val desiredEnv = envOverride ?: current.env

        persistMarketSettings(current, accountIdOverride = activeAccountId)

        var resolvedEnv = desiredEnv
        var fallbackNotice: String? = null

        // Smooth MT5 MAINNET -> MT5 DEMO fallback if PC/VPS Bridge is not configured or unreachable
        if (platform.isMt5 && !resolvedEnv.isTestnet) {
            val mt5Creds = settingsRepository.loadCredentials(TradingPlatform.MT5, AccountEnv.MAINNET)
            if (mt5Creds.mt5BridgeUrl.isBlank()) {
                resolvedEnv = AccountEnv.TESTNET
                fallbackNotice = "Android không chạy terminal64.exe (IPC -10003). Hãy cấu hình MT5 PC/VPS Bridge, chuyển sang EXNESS Direct API, hoặc dùng MT5 DEMO (\$10,000 USD)!"
            } else {
                val verifyRes = strategyRegistry.get(TradingPlatform.MT5).verifyCredentials(AccountEnv.MAINNET, mt5Creds)
                if (verifyRes is AppResult.Failure) {
                    resolvedEnv = AccountEnv.TESTNET
                    fallbackNotice = verifyRes.error.userMessage
                }
            }
        }

        // Smooth EXNESS MAINNET -> EXNESS DEMO fallback if API Key/Secret/AccountId is not configured or rejected
        if (platform.isExness && !resolvedEnv.isTestnet) {
            val exCreds = settingsRepository.loadCredentials(TradingPlatform.EXNESS, AccountEnv.MAINNET)
            val hasExCreds = exCreds.exnessAccountId.isNotBlank() &&
                ExnessApiSigner.detectAuthMode(exCreds.apiKey, exCreds.apiSecret) != null
            if (!hasExCreds) {
                resolvedEnv = AccountEnv.TESTNET
                fallbackNotice = "Chưa cấu hình Exness Direct API (Account ID + Ed25519 Private Key hoặc Bearer Token). Tạm dùng EXNESS DEMO (\$10,000 USD)!"
            } else {
                val verifyRes = strategyRegistry.get(TradingPlatform.EXNESS).verifyCredentials(AccountEnv.MAINNET, exCreds)
                if (verifyRes is AppResult.Failure) {
                    resolvedEnv = AccountEnv.TESTNET
                    fallbackNotice = verifyRes.error.userMessage
                }
            }
        }

        val gen = sessionGeneration.incrementAndGet()
        scanGeneration.incrementAndGet()
        latestPrices.clear()
        val newAccountId = accountIdProvider(platform, resolvedEnv)
        activeAccountId = newAccountId
        val saved = stateStore.loadState(platform, resolvedEnv, newAccountId)
        stateStore.saveSessionMeta(platform, resolvedEnv)
        lastTickerRefreshMs = 0L

        val activeSym = saved.activeSymbol.ifBlank { platform.defaultSymbol }
        val mode = saved.marketMode
        val lev = if (mode == MarketMode.SPOT) 1 else saved.leverage.coerceIn(1, 100)

        _session.value = TradingSessionState(
            platform = platform,
            env = resolvedEnv,
            activeSymbol = activeSym,
            timeframe = saved.timeframe.ifBlank { "4h" },
            marketMode = mode,
            leverage = lev
        )
        _livePrice.value = LivePriceState(
            symbol = activeSym,
            price = latestPrices[activeSym] ?: 0.0,
            direction = 0,
            wsConnected = false,
            wsStatusText = when (platform) {
                TradingPlatform.BINANCE -> "ĐANG KẾT NỐI WS..."
                TradingPlatform.EXNESS -> resolveLotPlatformStatusLabel(TradingPlatform.EXNESS, activeSym)
                TradingPlatform.MT5 -> resolveLotPlatformStatusLabel(TradingPlatform.MT5, activeSym)
            },
            lastSyncTime = "--:--:--"
        )
        _candles.value = emptyList()
        _recommendation.value = null
        _narrative.value = null
        _tickers.value = emptyList()
        _scannerResults.value = emptyList()
        _isLoading.value = true

        val msg = fallbackNotice ?: "Đã chuyển sang ${platform.shortBadge} (${resolvedEnv.labelFor(platform)})"
        if (fallbackNotice != null) {
            logger.w(FEATURE, "PLATFORM", fallbackNotice, context = mapOf("platform" to platform.id))
        } else {
            logger.i(FEATURE, "PLATFORM", msg, context = mapOf("platform" to platform.id, "env" to resolvedEnv.id, "symbol" to activeSym))
        }
        navigationBus.emit(AppNavCommand.ShowSnackbar(msg, isError = false))

        // Notify Portfolio, AutoBot, Settings to reload their session slice
        onSessionSwitched?.invoke(platform, resolvedEnv)

        if (gen == sessionGeneration.get()) {
            reconnectStreamForCurrentState()
            refreshActiveMarket(forceOhlcv = true)
            refreshMarketTickers()
        }
        AppResult.Success(msg)
    }

    override suspend fun switchEnvironment(targetEnv: AccountEnv): AppResult<String> {
        val current = _session.value
        if (current.env == targetEnv) {
            return AppResult.Success("Đang ở môi trường ${targetEnv.labelFor(current.platform)}")
        }
        sessionGeneration.incrementAndGet()
        if (current.platform == TradingPlatform.BINANCE && !targetEnv.isTestnet) {
            val creds = settingsRepository.loadCredentials(current.platform, AccountEnv.MAINNET)
            if (creds.apiKey.isBlank() || creds.apiSecret.isBlank()) {
                logger.w(
                    FEATURE,
                    "AUTH",
                    "Chuyển sang ${current.platform.shortBadge} MAINNET nhưng chưa cấu hình API Key!"
                )
            }
        }
        return switchPlatform(current.platform, envOverride = targetEnv)
    }

    override suspend fun selectSymbol(symbol: String): AppResult<Unit> =
        updateTradingSettings(symbol = symbol)

    override suspend fun updateTradingSettings(
        symbol: String?,
        timeframe: String?,
        marketMode: MarketMode?,
        leverage: Int?
    ): AppResult<Unit> = withContext(dispatchers.io) {
        val current = _session.value
        val newSymbol = symbol?.let { analysisEngine.normalizeSymbol(it, current.platform) }
            ?.ifBlank { current.activeSymbol } ?: current.activeSymbol
        val newTf = timeframe?.trim()?.lowercase(Locale.US)?.ifBlank { current.timeframe } ?: current.timeframe
        val newMode = marketMode ?: current.marketMode
        val newLev = (leverage ?: current.leverage).let {
            if (newMode == MarketMode.SPOT) 1 else it.coerceIn(1, 100)
        }

        val scanContextChanged = newTf != current.timeframe || newMode != current.marketMode
        val symbolOrTfChanged = newSymbol != current.activeSymbol || scanContextChanged

        if (symbolOrTfChanged) {
            sessionGeneration.incrementAndGet()
        }
        if (scanContextChanged) {
            scanGeneration.incrementAndGet()
            _scannerResults.value = emptyList()
        }

        val updated = current.copy(
            activeSymbol = newSymbol,
            timeframe = newTf,
            marketMode = newMode,
            leverage = newLev
        )
        _session.value = updated
        if (newSymbol != current.activeSymbol) {
            _livePrice.update {
                it.copy(
                    symbol = newSymbol,
                    price = latestPrices[newSymbol] ?: 0.0,
                    direction = 0
                )
            }
        }
        if (symbolOrTfChanged) {
            _isLoading.value = true
        }

        persistMarketSettings(updated)
        if (symbolOrTfChanged) {
            val symbolOnlyChanged = !scanContextChanged && newSymbol != current.activeSymbol
            val switchedInPlace = when {
                symbolOnlyChanged && updated.platform.isMt5 && mt5BridgeWsManager.isConnected() -> {
                    val suffix = mt5StrategyOrNull()?.getConfiguredExnessSuffix().orEmpty()
                    mt5BridgeWsManager.switchSymbol(newSymbol, suffix)
                }
                symbolOnlyChanged && updated.platform.isExness && exnessWsManager.isConnected() -> {
                    exnessWsManager.updateInstruments(collectExnessWsInstruments(newSymbol))
                }
                else -> false
            }
            if (!switchedInPlace) {
                reconnectStreamForCurrentState()
            }
        }

        val res = refreshActiveMarket(forceOhlcv = symbolOrTfChanged)
        if (newMode != current.marketMode) {
            refreshMarketTickers()
        }
        res
    }

    override suspend fun scanMarket(walletOnly: Boolean): AppResult<List<TradeRecommendation>> =
        withContext(dispatchers.io) {
            var waitedForWalletScan = false
            while (true) {
                if (scanMutex.tryLock()) {
                    break
                }
                val inFlightWasWalletOnly = activeScanIsWalletOnly
                if (!walletOnly && inFlightWasWalletOnly && !waitedForWalletScan) {
                    waitedForWalletScan = true
                    scanMutex.withLock {
                        logger.d(FEATURE, "SCANNER", "Waited for in-flight walletOnly scan before running full market scan")
                    }
                    continue
                }
                // Another equivalent or broader scan is already active; wait cleanly instead of spawning duplicate API load.
                scanMutex.withLock {
                    logger.d(FEATURE, "SCANNER", "Waited for in-flight market scan to finish")
                }
                return@withContext AppResult.Success(_scannerResults.value)
            }

            var completedScan: List<TradeRecommendation>? = null
            val capturedScanGen: Long
            try {
                activeScanIsWalletOnly = walletOnly
                val snap = _session.value
                capturedScanGen = scanGeneration.get()
                val strategy = strategyRegistry.get(snap.platform)
                val sizing = sizingParamsProvider()
                val scanTimeframe = AutoBotConfig(tradingTimeframe = sizing.tradingTimeframe)
                    .resolveEffectiveTimeframe(snap.timeframe)

                _isScanning.value = true
                logger.i(
                    FEATURE,
                    "SCANNER",
                    "Bắt đầu quét ${snap.platform.shortBadge} ($scanTimeframe, ${snap.marketMode.id})...",
                    context = mapOf("walletOnly" to walletOnly, "mtfMode" to sizing.mtfFilterMode.id)
                )

                var currentTickers = _tickers.value
                if (currentTickers.isEmpty()) {
                    val fetched = strategy.fetchAllTickers(snap.marketMode).getOrNull().orEmpty()
                    if (fetched.isNotEmpty()) {
                        lastTickerRefreshMs = System.currentTimeMillis()
                        currentTickers = attachHeldBalances(fetched)
                        _tickers.value = currentTickers
                    }
                }
                val tickerBySym = currentTickers.associateBy { it.symbol.uppercase(Locale.US) }
                val universe = buildScanUniverse(
                    platform = snap.platform,
                    tickers = currentTickers,
                    allowedSymbols = sizing.allowedSymbols,
                    maxCoins = sizing.maxScanCoins,
                    walletOnly = walletOnly,
                    minVolume24hUsd = sizing.minVolume24hUsd,
                    enforceLiquidityFilter = sizing.enforceLiquidityFilter
                )

                val semaphore = Semaphore(MAX_SCAN_CONCURRENCY)
                val balanceForSizing = resolveBalanceForSizing(sizing.balanceUsd)
                val scanned: List<TradeRecommendation> = coroutineScope {
                    universe.map { sym ->
                        async(dispatchers.io) {
                            semaphore.withPermit {
                                analyzeSingleSymbol(
                                    symbol = sym,
                                    platform = snap.platform,
                                    timeframe = scanTimeframe,
                                    marketMode = snap.marketMode,
                                    leverage = snap.leverage,
                                    balanceUsd = balanceForSizing,
                                    riskPct = sizing.riskPerTrade,
                                    maxExpPct = sizing.maxExposure,
                                    ticker = tickerBySym[sym.uppercase(Locale.US)],
                                    mtfMode = sizing.mtfFilterMode
                                )
                            }
                        }
                    }.awaitAll().filterNotNull()
                }.sortedWith(
                    compareByDescending<TradeRecommendation> { it.autoRankScore }
                        .thenByDescending { it.confluenceScore }
                        .thenByDescending { it.winProbability }
                )

                if (capturedScanGen != scanGeneration.get()) {
                    return@withContext AppResult.Success(emptyList())
                }

                _scannerResults.value = scanned
                completedScan = scanned

                logger.i(
                    FEATURE,
                    "SCANNER",
                    "Hoàn tất quét ${scanned.size}/${universe.size} mã trên ${snap.platform.shortBadge}"
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.e(FEATURE, "SCANNER", "Lỗi quét thị trường", throwable = t)
                return@withContext AppResult.Failure(
                    AppError.NetworkError(
                        technicalMessage = "Market scan failed: ${t.message}",
                        userMessage = "Lỗi quét thị trường: ${t.message ?: "Không xác định"}",
                        cause = t
                    )
                )
            } finally {
                activeScanIsWalletOnly = false
                _isScanning.value = false
                scanMutex.unlock()
            }

            val scannedOut = completedScan ?: emptyList()
            if (!walletOnly && capturedScanGen == scanGeneration.get()) {
                // Hand off full-market scanned recommendations to AutoBotRepository for ranking & optional execution
                onScanCompleted?.invoke(scannedOut)
            }
            AppResult.Success(scannedOut)
        }

    override fun getLatestPriceMap(): Map<String, Double> = HashMap(latestPrices)

    override fun getMarketLimits(symbol: String, refPrice: Double, mode: MarketMode): MarketLimits =
        strategyRegistry.get(_session.value.platform).getMarketLimits(symbol, refPrice, mode)

    /**
     * Re-attaches held balances onto current tickers when PortfolioRepository finishes syncing wallet assets.
     */
    fun refreshTickerHeldBalances() {
        val current = _tickers.value
        if (current.isNotEmpty()) {
            _tickers.value = attachHeldBalances(current)
        }
    }

    /**
     * Synchronizes the active market session's account scope when credentials for the currently
     * active `(platform, env)` are replaced or cleared WITHOUT triggering a full `switchPlatform`.
     * Flushes the previous account's symbol/timeframe/mode/leverage strictly to its own scope file
     * before loading the new account's saved market settings.
     */
    fun syncActiveAccountScopeWithoutSwitching() {
        val current = _session.value
        val previousAccountId = activeAccountId
        val newAccountId = accountIdProvider(current.platform, current.env)
        if (previousAccountId == newAccountId) return

        persistMarketSettings(current, accountIdOverride = previousAccountId)
        activeAccountId = newAccountId
        val saved = stateStore.loadState(current.platform, current.env, newAccountId)

        val activeSym = saved.activeSymbol.ifBlank { current.platform.defaultSymbol }
        val mode = saved.marketMode
        val lev = if (mode == MarketMode.SPOT) 1 else saved.leverage.coerceIn(1, 100)
        val tf = saved.timeframe.ifBlank { "4h" }

        val scanContextChanged = tf != current.timeframe || mode != current.marketMode
        val symbolOrTfChanged = !activeSym.equals(current.activeSymbol, ignoreCase = true) || scanContextChanged

        if (symbolOrTfChanged) {
            sessionGeneration.incrementAndGet()
        }
        if (scanContextChanged) {
            scanGeneration.incrementAndGet()
            _scannerResults.value = emptyList()
        }

        _session.value = current.copy(
            activeSymbol = activeSym,
            timeframe = tf,
            marketMode = mode,
            leverage = lev
        )

        if (symbolOrTfChanged) {
            _livePrice.update { cur ->
                cur.copy(
                    symbol = activeSym,
                    price = latestPrices[activeSym] ?: 0.0,
                    direction = 0
                )
            }
            _candles.value = emptyList()
            _recommendation.value = null
            _narrative.value = null
            if (loopsRunning.get()) {
                reconnectStreamForCurrentState()
            }
            scope.launch(dispatchers.io + exceptionHandler) {
                refreshActiveMarket(forceOhlcv = true)
                if (mode != current.marketMode) {
                    refreshMarketTickers()
                }
            }
        }
    }

    /**
     * Lightweight pure-CPU recalculation of the active symbol's [TradeRecommendation] and
     * [AdvisorNarrative] from cached candles (zero network calls) so sizing updates such as
     * changing `allocatedCapitalUsd` or Demo balance appear immediately across Trade & Advisor.
     */
    fun recalculateActiveAnalysisFromCache() {
        val cachedCandles = _candles.value
        if (cachedCandles.isEmpty()) return
        val sess = _session.value
        val gen = sessionGeneration.get()
        val strategy = strategyRegistry.get(sess.platform)
        val resolvedPrice = latestPrices[sess.activeSymbol]?.takeIf { it.isFinite() && it > 0.0 }
            ?: cachedCandles.last().close.takeIf { it.isFinite() && it > 0.0 }
            ?: return
        val limits = strategy.getMarketLimits(sess.activeSymbol, resolvedPrice, sess.marketMode)
        val sizing = sizingParamsProvider()
        val ticker = _tickers.value.firstOrNull { it.symbol.equals(sess.activeSymbol, ignoreCase = true) }

        val baseRec = analysisEngine.analyzeCandles(
            symbol = sess.activeSymbol,
            timeframe = sess.timeframe,
            candles = cachedCandles,
            livePrice = resolvedPrice,
            balanceUsd = resolveBalanceForSizing(sizing.balanceUsd),
            leverage = sess.leverage,
            marketMode = sess.marketMode,
            limits = limits,
            quoteCurrency = sess.platform.quoteCurrency,
            riskPerTrade = sizing.riskPerTrade,
            maxExposure = sizing.maxExposure,
            ticker = ticker
        )
        val rec = attachCachedMultiTimeframeSync(
            rec = baseRec,
            platform = sess.platform,
            marketMode = sess.marketMode,
            mtfMode = sizing.mtfFilterMode
        )
        val narrative = analysisEngine.generateNarrative(rec, resolvedPrice)
        if (gen == sessionGeneration.get()) {
            _recommendation.value = rec
            _narrative.value = narrative
        }
    }

    private fun resolveBalanceForSizing(rawBalanceUsd: Double): Double =
        if (rawBalanceUsd.isFinite() && rawBalanceUsd > 0.0) rawBalanceUsd else 100.0

    private fun isBinanceWsHealthy(nowMs: Long = System.currentTimeMillis()): Boolean {
        val sess = _session.value
        if (sess.platform != TradingPlatform.BINANCE) return false
        if (!_livePrice.value.wsConnected) return false
        val last = lastWsTickMs
        return last > 0L && (nowMs - last) <= WS_STALE_FALLBACK_MS
    }

    internal fun shouldPollActiveRest(nowMs: Long = System.currentTimeMillis()): Boolean =
        !isBinanceWsHealthy(nowMs)

    private fun isExnessDirectWsHealthy(sess: TradingSessionState, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!sess.platform.isExness) return false
        if (!exnessWsManager.isConnected()) return false
        val last = lastExnessWsTickMs
        return last > 0L && (nowMs - last) <= WS_STALE_FALLBACK_MS
    }

    private fun isMt5BridgeWsHealthy(sess: TradingSessionState, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!sess.platform.isMt5) return false
        if (!mt5BridgeWsManager.isConnected()) return false
        val last = lastMt5BridgeWsTickMs
        return last > 0L && (nowMs - last) <= WS_STALE_FALLBACK_MS
    }

    private fun isLotCryptoWsHealthy(sess: TradingSessionState, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!sess.platform.isLotBased) return false
        if (!shouldAcceptLotBinanceWsForSymbol(sess.platform, sess.activeSymbol)) return false
        val last = lastWsActiveAggTradeMs
        return last > 0L && (nowMs - last) <= WS_STALE_FALLBACK_MS
    }

    internal suspend fun runFastTickCycle() {
        val gen = sessionGeneration.get()
        val sess = _session.value
        val strategy = strategyRegistry.get(sess.platform)
        val now = System.currentTimeMillis()
        val wsHealthy = isBinanceWsHealthy(now)
        val exnessWsHealthy = isExnessDirectWsHealthy(sess, now)
        val mt5BridgeWsHealthy = isMt5BridgeWsHealthy(sess, now)
        val lotCryptoWsHealthy = isLotCryptoWsHealthy(sess, now)

        if (!wsHealthy && !exnessWsHealthy && !mt5BridgeWsHealthy && !lotCryptoWsHealthy) {
            val fetched = strategy.fetchCurrentPrice(sess.activeSymbol, sess.marketMode).getOrNull()
            if (sessionGeneration.get() != gen) return
            if (fetched != null && fetched.isFinite() && fetched > 0.0) {
                applyLivePriceUpdate(sess.activeSymbol, fetched, fromWebSocket = false)
            }
            if (sess.platform.isLotBased &&
                sess.activeSymbol.equals("XAU/USD", ignoreCase = true) &&
                loopsRunning.get()
            ) {
                val hasDedicatedDirectTransport = when (sess.platform) {
                    TradingPlatform.MT5 -> mt5StrategyOrNull()?.hasActiveDirectTransport() == true
                    TradingPlatform.EXNESS -> exnessStrategyOrNull()?.getActiveWsConnectionInfo() != null
                    TradingPlatform.BINANCE -> false
                }
                val mt5Strat = mt5StrategyOrNull()
                val needPaxgWs = !hasDedicatedDirectTransport &&
                    mt5Strat?.isGoldUsingPaxgFallback() == true
                if (needPaxgWs != mt5PaxgWsActive) {
                    reconnectStreamForCurrentState()
                }
            }
            if (now - lastTickerRefreshMs > REST_TICKER_REFRESH_FALLBACK_MS) {
                refreshMarketTickers()
            }
        }

        if (sessionGeneration.get() != gen) return

        // Strict cross-platform isolation: ONLY poll positions belonging to sess.platform
        val openSymbols = openPositionSymbolsProvider().filter { it.platform == sess.platform }
        val tickerPrices = _tickers.value.associate { it.symbol.uppercase(Locale.US) to it.price }
        for (ref in openSymbols) {
            if (sessionGeneration.get() != gen) return
            val posSymbol = ref.symbol
            val posMode = ref.marketMode
            if (posSymbol.equals(sess.activeSymbol, ignoreCase = true) && posMode == sess.marketMode) continue
            val cachedLive = latestPrices[posSymbol]?.takeIf { it.isFinite() && it > 0.0 }
            val p = when {
                (wsHealthy || exnessWsHealthy) && cachedLive != null -> cachedLive
                else -> {
                    val fetched = strategy.fetchCurrentPrice(posSymbol, posMode).getOrNull()
                        ?.takeIf { it.isFinite() && it > 0.0 }
                    if (sessionGeneration.get() != gen) return
                    fetched ?: tickerPrices[posSymbol.uppercase(Locale.US)] ?: cachedLive ?: 0.0
                }
            }
            if (sessionGeneration.get() != gen) return
            if (p.isFinite() && p > 0.0) {
                latestPrices[posSymbol] = p
            }
        }

        if (sessionGeneration.get() != gen) return
        onFastTickPrices?.invoke(buildTrackedPricesSnapshot(expectedPlatform = sess.platform))

        val bgTickHook = onBackgroundPriceMonitorTick
        if (bgTickHook != null && (now - lastBgPricePollMs) >= BG_PRICE_POLL_INTERVAL_MS) {
            if (sessionGeneration.get() != gen) return
            lastBgPricePollMs = now
            try {
                bgTickHook.invoke(mapOf(sess.platform to getLatestPriceMap()))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.w(FEATURE, "BG_TICK", "Lỗi cập nhật giá các phiên chạy nền", throwable = t)
            }
        }
    }

    private fun buildTrackedPricesSnapshot(
        expectedPlatform: TradingPlatform = _session.value.platform
    ): Map<String, Double> {
        val sess = _session.value
        if (sess.platform != expectedPlatform) return emptyMap()
        val activeSym = sess.activeSymbol
        val openPositions = openPositionSymbolsProvider().filter { it.platform == expectedPlatform }
        val bgSymbols = backgroundOpenSymbolsProvider(expectedPlatform)
        val tracked = HashMap<String, Double>(openPositions.size + bgSymbols.size + 2)
        latestPrices[activeSym]?.let { p ->
            if (p.isFinite() && p > 0.0) tracked[activeSym] = p
        }
        for (ref in openPositions) {
            val posSym = ref.symbol
            val p = latestPrices[posSym] ?: latestPrices[posSym.uppercase(Locale.US)]
            if (p != null && p.isFinite() && p > 0.0) {
                tracked[posSym] = p
            }
        }
        for (bgSym in bgSymbols) {
            if (tracked.containsKey(bgSym)) continue
            val p = latestPrices[bgSym] ?: latestPrices[bgSym.uppercase(Locale.US)]
            if (p != null && p.isFinite() && p > 0.0) {
                tracked[bgSym] = p
            }
        }
        return tracked
    }

    private suspend fun evaluateNonActiveOpenPositionTrailingStops() {
        val hook = onSymbolCandlesUpdated ?: return
        val sess = _session.value
        val gen = sessionGeneration.get()
        val openPositions = openPositionSymbolsProvider().filter { it.platform == sess.platform }
        if (openPositions.isEmpty()) return

        val uniqueTuples = LinkedHashSet<Triple<String, String, MarketMode>>()
        for (ref in openPositions) {
            val symUpper = ref.symbol.uppercase(Locale.US)
            val effectiveTf = ref.entryTimeframe.ifBlank { sess.timeframe }.lowercase(Locale.US)
            val isCoveredByActiveChart = symUpper.equals(sess.activeSymbol, ignoreCase = true) &&
                effectiveTf.equals(sess.timeframe, ignoreCase = true) &&
                ref.marketMode == sess.marketMode
            if (!isCoveredByActiveChart) {
                uniqueTuples.add(Triple(symUpper, effectiveTf, ref.marketMode))
            }
        }
        if (uniqueTuples.isEmpty()) return

        val strategy = strategyRegistry.get(sess.platform)
        for ((posSym, posTf, posMode) in uniqueTuples) {
            if (gen != sessionGeneration.get()) return
            try {
                val rawCandles = strategy.fetchCandles(
                    symbol = posSym,
                    timeframe = posTf,
                    limit = 120,
                    marketMode = posMode
                ).getOrNull() ?: continue
                if (rawCandles.size < 10) continue
                val enriched = analysisEngine.enrichCandles(rawCandles)
                val liveP = latestPrices[posSym]?.takeIf { it.isFinite() && it > 0.0 }
                    ?: enriched.last().close
                if (liveP.isFinite() && liveP > 0.0) {
                    latestPrices[posSym] = liveP
                    hook.invoke(posSym, enriched, liveP, posMode, posTf)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logger.w(
                    FEATURE,
                    "TRAIL_SL",
                    "Không lấy được nến cập nhật Trailing SL cho vị thế đang mở",
                    context = mapOf("symbol" to posSym, "timeframe" to posTf, "mode" to posMode.id),
                    throwable = t
                )
            }
        }
    }

    private suspend fun refreshActiveMarket(forceOhlcv: Boolean): AppResult<Unit> {
        val sess = _session.value
        val gen = sessionGeneration.get()
        val strategy = strategyRegistry.get(sess.platform)

        val fetchedCandles = if (forceOhlcv || _candles.value.isEmpty()) {
            val res = strategy.fetchCandles(
                symbol = sess.activeSymbol,
                timeframe = sess.timeframe,
                limit = 160,
                marketMode = sess.marketMode
            )
            when (res) {
                is AppResult.Success -> res.data
                is AppResult.Failure -> {
                    _isLoading.value = false
                    return AppResult.Failure(res.error)
                }
            }
        } else {
            _candles.value
        }

        if (gen != sessionGeneration.get()) return AppResult.Success(Unit)
        if (fetchedCandles.isEmpty()) {
            _isLoading.value = false
            return AppResult.Failure(
                AppError.NetworkError(
                    technicalMessage = "Empty candle response for ${sess.activeSymbol}",
                    userMessage = "Không có dữ liệu nến cho ${sess.activeSymbol}."
                )
            )
        }

        val enriched = analysisEngine.enrichCandles(fetchedCandles)
        val wsPrice = latestPrices[sess.activeSymbol]
        val hasFreshWsPrice = isBinanceWsHealthy() ||
            isExnessDirectWsHealthy(sess) ||
            isMt5BridgeWsHealthy(sess) ||
            isLotCryptoWsHealthy(sess)
        val resolvedPrice = if (wsPrice != null && wsPrice > 0.0 && hasFreshWsPrice) {
            wsPrice
        } else {
            enriched.last().close
        }
        latestPrices[sess.activeSymbol] = resolvedPrice

        val syncedCandles = if (enriched.isNotEmpty() && resolvedPrice > 0.0) {
            val tail = enriched.last()
            if (tail.close != resolvedPrice) {
                enriched.toMutableList().apply {
                    set(
                        lastIndex,
                        tail.copy(
                            close = resolvedPrice,
                            high = maxOf(tail.high, resolvedPrice),
                            low = minOf(tail.low, resolvedPrice)
                        )
                    )
                }
            } else {
                enriched
            }
        } else {
            enriched
        }

        val limits = strategy.getMarketLimits(sess.activeSymbol, resolvedPrice, sess.marketMode)
        val sizing = sizingParamsProvider()
        val ticker = _tickers.value.firstOrNull { it.symbol.equals(sess.activeSymbol, ignoreCase = true) }

        val baseRec = analysisEngine.analyzeCandles(
            symbol = sess.activeSymbol,
            timeframe = sess.timeframe,
            candles = syncedCandles,
            livePrice = resolvedPrice,
            balanceUsd = resolveBalanceForSizing(sizing.balanceUsd),
            leverage = sess.leverage,
            marketMode = sess.marketMode,
            limits = limits,
            quoteCurrency = sess.platform.quoteCurrency,
            riskPerTrade = sizing.riskPerTrade,
            maxExposure = sizing.maxExposure,
            ticker = ticker
        )
        val rec = attachMultiTimeframeAnalysis(
            rec = baseRec,
            platform = sess.platform,
            marketMode = sess.marketMode,
            mtfMode = sizing.mtfFilterMode
        )
        val narrative = analysisEngine.generateNarrative(rec, resolvedPrice)

        if (gen != sessionGeneration.get()) return AppResult.Success(Unit)

        val syncNowMs = System.currentTimeMillis()
        lastAnyTickMs = syncNowMs
        _candles.value = syncedCandles
        _recommendation.value = rec
        _narrative.value = narrative
        _isLoading.value = false
        _livePrice.update { cur ->
            val prev = cur.price
            val dir = when {
                prev <= 0.0 -> 0
                resolvedPrice > prev -> 1
                resolvedPrice < prev -> -1
                else -> cur.direction
            }
            cur.copy(
                symbol = sess.activeSymbol,
                price = resolvedPrice,
                direction = dir,
                wsConnected = if (sess.platform == TradingPlatform.BINANCE) cur.wsConnected else true,
                wsStatusText = when (sess.platform) {
                    TradingPlatform.BINANCE -> cur.wsStatusText
                    TradingPlatform.EXNESS -> resolveLotPlatformStatusLabel(TradingPlatform.EXNESS, sess.activeSymbol)
                    TradingPlatform.MT5 -> resolveLotPlatformStatusLabel(TradingPlatform.MT5, sess.activeSymbol)
                },
                lastSyncTime = formatClock(syncNowMs)
            )
        }
        onSymbolCandlesUpdated?.invoke(sess.activeSymbol, syncedCandles, resolvedPrice, sess.marketMode, sess.timeframe)
        return AppResult.Success(Unit)
    }

    private suspend fun refreshMarketTickers() {
        val sess = _session.value
        val gen = sessionGeneration.get()
        val tickers = strategyRegistry.get(sess.platform).fetchAllTickers(sess.marketMode).getOrNull().orEmpty()
        if (gen != sessionGeneration.get() || tickers.isEmpty()) return
        val refreshedAt = System.currentTimeMillis()
        lastTickerRefreshMs = refreshedAt
        lastAnyTickMs = refreshedAt
        for (t in tickers) {
            if (t.price > 0.0 && !t.symbol.equals(sess.activeSymbol, ignoreCase = true)) {
                latestPrices[t.symbol] = t.price
            }
        }
        _tickers.value = attachHeldBalances(tickers)
    }

    private fun htfCacheTtlMs(tf: String): Long = when (tf.trim().lowercase(Locale.US)) {
        "15m", "30m" -> 60_000L
        "1h", "2h" -> 120_000L
        "4h", "6h", "12h" -> 180_000L
        else -> 300_000L
    }

    private fun htfCacheKey(
        platform: TradingPlatform,
        marketMode: MarketMode,
        symbol: String,
        tf: String
    ): String = "${platform.id}|${marketMode.id}|${symbol.trim().uppercase(Locale.US)}|${tf.trim().lowercase(Locale.US)}"

    private fun putHtfCacheEntry(key: String, entry: CachedHtfCandles) {
        htfCandleCache[key] = entry
        if (htfCandleCache.size <= MAX_HTF_CACHE_ENTRIES) return
        val now = System.currentTimeMillis()
        val iter = htfCandleCache.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val tf = e.key.substringAfterLast('|', "1d")
            if (now - e.value.fetchedAtMs > htfCacheTtlMs(tf)) {
                iter.remove()
            }
        }
        if (htfCandleCache.size > MAX_HTF_CACHE_ENTRIES) {
            val overflow = htfCandleCache.size - MAX_HTF_CACHE_ENTRIES
            val oldestKeys = htfCandleCache.entries
                .sortedBy { it.value.fetchedAtMs }
                .take(overflow)
                .map { it.key }
            for (k in oldestKeys) {
                htfCandleCache.remove(k)
            }
        }
    }

    private fun attachCachedMultiTimeframeSync(
        rec: TradeRecommendation,
        platform: TradingPlatform,
        marketMode: MarketMode,
        mtfMode: MtfFilterMode
    ): TradeRecommendation {
        if (mtfMode == MtfFilterMode.OFF) return rec
        val higherTfs = analysisEngine.resolveHigherTimeframes(rec.timeframe).take(2)
        if (higherTfs.isEmpty()) return rec
        val nowMs = System.currentTimeMillis()
        val htfMap = LinkedHashMap<String, List<Candle>>(higherTfs.size)
        for (htf in higherTfs) {
            val cached = htfCandleCache[htfCacheKey(platform, marketMode, rec.symbol, htf)]
            if (cached != null && (nowMs - cached.fetchedAtMs) <= htfCacheTtlMs(htf) && cached.candles.size >= 20) {
                htfMap[htf] = cached.candles
            }
        }
        if (htfMap.isEmpty()) return rec
        val mtf = analysisEngine.evaluateMultiTimeframe(
            symbol = rec.symbol,
            executionTimeframe = rec.timeframe,
            executionSide = rec.recommendedSide,
            htfCandlesByTimeframe = htfMap
        )
        return rec.copy(mtf = mtf)
    }

    private suspend fun attachMultiTimeframeAnalysis(
        rec: TradeRecommendation,
        platform: TradingPlatform,
        marketMode: MarketMode,
        mtfMode: MtfFilterMode
    ): TradeRecommendation {
        if (mtfMode == MtfFilterMode.OFF) return rec
        val higherTfs = analysisEngine.resolveHigherTimeframes(rec.timeframe).take(2)
        if (higherTfs.isEmpty()) return rec

        val strategy = strategyRegistry.get(platform)
        val nowMs = System.currentTimeMillis()
        val htfMap = LinkedHashMap<String, List<Candle>>(higherTfs.size)

        for (htf in higherTfs) {
            val cacheKey = htfCacheKey(platform, marketMode, rec.symbol, htf)
            val ttl = htfCacheTtlMs(htf)
            val cached = htfCandleCache[cacheKey]
            val resolvedCandles = if (cached != null && (nowMs - cached.fetchedAtMs) <= ttl && cached.candles.size >= 20) {
                cached.candles
            } else {
                val fetched = try {
                    strategy.fetchCandles(
                        symbol = rec.symbol,
                        timeframe = htf,
                        limit = 120,
                        marketMode = marketMode
                    ).getOrNull()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logger.d(
                        FEATURE,
                        "MTF",
                        "Skipped HTF candle fetch failure for ${rec.symbol} ($htf)",
                        context = mapOf("err" to t.message)
                    )
                    null
                }
                if (fetched != null && fetched.size >= 20) {
                    val enrichedHtf = analysisEngine.enrichCandles(fetched)
                    putHtfCacheEntry(cacheKey, CachedHtfCandles(nowMs, enrichedHtf))
                    enrichedHtf
                } else {
                    null
                }
            }
            if (resolvedCandles != null && resolvedCandles.size >= 20) {
                htfMap[htf] = resolvedCandles
            }
        }
        if (htfMap.isEmpty()) return rec
        val mtf = analysisEngine.evaluateMultiTimeframe(
            symbol = rec.symbol,
            executionTimeframe = rec.timeframe,
            executionSide = rec.recommendedSide,
            htfCandlesByTimeframe = htfMap
        )
        return rec.copy(mtf = mtf)
    }

    private suspend fun analyzeSingleSymbol(
        symbol: String,
        platform: TradingPlatform,
        timeframe: String,
        marketMode: MarketMode,
        leverage: Int,
        balanceUsd: Double,
        riskPct: Double,
        maxExpPct: Double,
        ticker: MarketPairTicker?,
        mtfMode: MtfFilterMode = MtfFilterMode.STRICT_HTF_ALIGN
    ): TradeRecommendation? {
        return try {
            val strategy = strategyRegistry.get(platform)
            val candles = strategy.fetchCandles(symbol, timeframe, limit = 160, marketMode = marketMode)
                .getOrNull() ?: return null
            if (candles.size < 30) return null
            val enriched = analysisEngine.enrichCandles(candles)
            val livePrice = enriched.last().close
            if (livePrice.isFinite() && livePrice > 0.0) {
                latestPrices.putIfAbsent(symbol, livePrice)
            }
            val limits = strategy.getMarketLimits(symbol, livePrice, marketMode)
            val baseRec = analysisEngine.analyzeCandles(
                symbol = symbol,
                timeframe = timeframe,
                candles = enriched,
                livePrice = livePrice,
                balanceUsd = balanceUsd,
                leverage = leverage,
                marketMode = marketMode,
                limits = limits,
                quoteCurrency = platform.quoteCurrency,
                riskPerTrade = riskPct,
                maxExposure = maxExpPct,
                ticker = ticker
            )
            attachMultiTimeframeAnalysis(baseRec, platform, marketMode, mtfMode)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger.w(FEATURE, "SCANNER", "Failed analyzing symbol during scan", context = mapOf("symbol" to symbol), throwable = t)
            null
        }
    }

    private fun buildScanUniverse(
        platform: TradingPlatform,
        tickers: List<MarketPairTicker>,
        allowedSymbols: List<String>,
        maxCoins: Int,
        walletOnly: Boolean,
        minVolume24hUsd: Double = AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD,
        enforceLiquidityFilter: Boolean = true
    ): List<String> {
        if (walletOnly) {
            val held = heldAssetsProvider()
                .filter { it.total > 0.0 && it.tradeSymbol.isNotBlank() }
                .map { it.tradeSymbol }
                .filter { sym ->
                    platform != TradingPlatform.BINANCE || !analysisEngine.isNonCryptoStockOrIndex(sym)
                }
                .distinct()
            if (held.isNotEmpty()) return held.take(maxCoins.coerceIn(1, 40))
        }

        if (platform.isLotBased) {
            val allLotSymbols = strategyRegistry.get(platform).getAvailableSymbols()
            if (allowedSymbols.isNotEmpty()) {
                return allowedSymbols
                    .map { analysisEngine.normalizeSymbol(it, platform) }
                    .distinct()
                    .take(maxCoins.coerceIn(1, 40))
            }
            return allLotSymbols
        }

        val cap = maxCoins.coerceIn(1, 40)
        val excludeBinanceNonCrypto = platform == TradingPlatform.BINANCE
        if (allowedSymbols.isNotEmpty()) {
            return allowedSymbols
                .map { analysisEngine.normalizeSymbol(it, platform) }
                .filter { sym ->
                    sym.isNotBlank() &&
                        (!excludeBinanceNonCrypto || !analysisEngine.isNonCryptoStockOrIndex(sym))
                }
                .distinct()
                .take(cap)
        }

        val applyHardLiquidity = enforceLiquidityFilter && minVolume24hUsd > 0.0 && tickers.isNotEmpty()
        val tickerVolBySym = if (applyHardLiquidity) {
            HashMap<String, Double>(tickers.size).apply {
                for (t in tickers) {
                    put(t.symbol.uppercase(Locale.US), t.volumeUsdt)
                }
            }
        } else {
            emptyMap()
        }

        val sortedTickers = if (excludeBinanceNonCrypto || applyHardLiquidity) {
            tickers.sortedByDescending { it.volumeUsdt }
        } else {
            tickers
        }

        val ordered = LinkedHashSet<String>(cap + 8)
        if (excludeBinanceNonCrypto && sortedTickers.isNotEmpty()) {
            // Binance pure-crypto high-liquidity priority: deepest 24h volume coins first
            for (t in sortedTickers) {
                if (ordered.size >= cap) break
                if (analysisEngine.isStablecoin(t.symbol)) continue
                if (analysisEngine.isNonCryptoStockOrIndex(t.symbol)) continue
                if (applyHardLiquidity && t.volumeUsdt < minVolume24hUsd) continue
                ordered.add(t.symbol)
            }
        }

        for (coin in analysisEngine.priorityCryptoCoins) {
            if (ordered.size >= cap) break
            val pair = if (coin.contains("/")) coin else "$coin/USDT"
            if (analysisEngine.isStablecoin(pair)) continue
            if (excludeBinanceNonCrypto && analysisEngine.isNonCryptoStockOrIndex(pair)) continue
            if (applyHardLiquidity) {
                val knownVol = tickerVolBySym[pair.uppercase(Locale.US)]
                val (tier, _) = analysisEngine.classifyTier(pair, knownVol ?: 0.0)
                val passes = when {
                    knownVol != null -> knownVol >= minVolume24hUsd
                    else -> tier <= 2
                }
                if (!passes) continue
            }
            ordered.add(pair)
        }
        for (t in sortedTickers) {
            if (ordered.size >= cap) break
            if (analysisEngine.isStablecoin(t.symbol)) continue
            if (excludeBinanceNonCrypto && analysisEngine.isNonCryptoStockOrIndex(t.symbol)) continue
            if (applyHardLiquidity && t.volumeUsdt < minVolume24hUsd) continue
            ordered.add(t.symbol)
        }
        if (ordered.isEmpty() && sortedTickers.isNotEmpty()) {
            for (t in sortedTickers) {
                if (ordered.size >= minOf(cap, 10)) break
                if (!analysisEngine.isStablecoin(t.symbol) &&
                    (!excludeBinanceNonCrypto || !analysisEngine.isNonCryptoStockOrIndex(t.symbol))
                ) {
                    ordered.add(t.symbol)
                }
            }
        }
        return ordered.toList()
    }

    internal fun ingestRealtimePriceTick(symbol: String, price: Double, fromWebSocket: Boolean = true) {
        if (!price.isFinite() || price <= 0.0) return
        if (fromWebSocket) {
            val now = System.currentTimeMillis()
            lastWsTickMs = now
            lastWsActiveAggTradeMs = now
        }
        applyLivePriceUpdate(symbol, price, fromWebSocket = fromWebSocket)
    }

    internal fun ingestMiniTickersBatch(batch: Map<String, MiniTickerTick>) {
        handleWsMiniTickers(batch)
    }

    private fun handleWsPriceTick(symbol: String, price: Double) {
        val sess = _session.value
        if (sess.platform.isLotBased) {
            if (!shouldAcceptLotBinanceWsForSymbol(sess.platform, symbol)) return
            if (!symbol.equals(sess.activeSymbol, ignoreCase = true)) return
            val now = System.currentTimeMillis()
            lastWsTickMs = now
            lastAnyTickMs = now
            lastWsActiveAggTradeMs = now
            applyLivePriceUpdate(symbol, price, fromWebSocket = true, wsStatusOverride = "BINANCE WS")
            return
        }
        if (sess.platform != TradingPlatform.BINANCE) return
        val now = System.currentTimeMillis()
        lastWsTickMs = now
        lastAnyTickMs = now
        if (!symbol.equals(sess.activeSymbol, ignoreCase = true)) return
        lastWsActiveAggTradeMs = now
        applyLivePriceUpdate(symbol, price, fromWebSocket = true)
    }

    private fun handleWsMiniTickers(batch: Map<String, MiniTickerTick>) {
        if (batch.isEmpty()) return
        val sess = _session.value
        if (sess.platform.isLotBased) {
            handleLotWsMiniTickers(sess, batch)
            return
        }
        if (sess.platform != TradingPlatform.BINANCE) return

        val now = System.currentTimeMillis()
        lastWsTickMs = now
        lastAnyTickMs = now

        for ((sym, tick) in batch) {
            if (tick.price.isFinite() && tick.price > 0.0) {
                // Keep active symbol's finer aggTrade tick unless aggTrade has been quiet > 800ms
                if (!sym.equals(sess.activeSymbol, ignoreCase = true) ||
                    (now - lastWsActiveAggTradeMs) > 800L
                ) {
                    latestPrices[sym] = tick.price
                }
            }
        }

        // If active symbol had no aggTrade recently (low-volume altcoin), update livePrice from miniTicker
        val activeTick = batch[sess.activeSymbol.uppercase(Locale.US)]
        if (activeTick != null && activeTick.price > 0.0 && (now - lastWsActiveAggTradeMs) > 800L) {
            applyLivePriceUpdate(sess.activeSymbol, activeTick.price, fromWebSocket = true)
        }

        // Patch all market rows every ~750ms-1000ms so Markets tab streams live just like Binance
        if (now - lastTickerBatchPushMs >= WS_TICKER_BATCH_THROTTLE_MS) {
            val current = _tickers.value
            if (current.isNotEmpty()) {
                var changed = false
                val updated = current.map { row ->
                    val tick = batch[row.symbol.uppercase(Locale.US)]
                    if (tick != null && tick.price > 0.0) {
                        val livePrice = if (row.symbol.equals(sess.activeSymbol, ignoreCase = true) &&
                            (now - lastWsActiveAggTradeMs) <= 800L
                        ) {
                            latestPrices[row.symbol] ?: tick.price
                        } else {
                            tick.price
                        }
                        val nextChange = if (tick.open24h > 0.0) tick.change24hPct else row.change24h
                        val nextHigh = if (tick.high24h > 0.0) tick.high24h else maxOf(row.high24h, livePrice)
                        val nextLow = if (tick.low24h > 0.0) tick.low24h else minOf(row.low24h, livePrice)
                        val nextVol = if (tick.quoteVolume > 0.0) tick.quoteVolume else row.volumeUsdt
                        if (livePrice != row.price ||
                            nextChange != row.change24h ||
                            nextHigh != row.high24h ||
                            nextLow != row.low24h ||
                            nextVol != row.volumeUsdt
                        ) {
                            changed = true
                            row.copy(
                                price = livePrice,
                                change24h = nextChange,
                                high24h = nextHigh,
                                low24h = nextLow,
                                volumeUsdt = nextVol
                            )
                        } else {
                            row
                        }
                    } else {
                        row
                    }
                }
                if (changed) {
                    lastTickerBatchPushMs = now
                    _tickers.value = updated
                    _livePrice.update { it.copy(lastSyncTime = formatClock(now)) }
                }
            }
        }

        // Push fresh multi-coin prices to PortfolioRepository for 1-second open-position PnL & SL/TP monitoring
        if (now - lastPositionsPushMs >= WS_POSITIONS_PUSH_THROTTLE_MS) {
            lastPositionsPushMs = now
            onFastTickPrices?.invoke(buildTrackedPricesSnapshot())
        }
    }

    private fun handleLotWsMiniTickers(sess: TradingSessionState, batch: Map<String, MiniTickerTick>) {
        val hasDedicatedFeed = when (sess.platform) {
            TradingPlatform.MT5 -> mt5StrategyOrNull()?.isExnessLiveFeedActive() == true
            TradingPlatform.EXNESS -> exnessStrategyOrNull()?.getActiveWsConnectionInfo() != null
            TradingPlatform.BINANCE -> false
        }
        if (hasDedicatedFeed) return
        val mt5Strat = mt5StrategyOrNull()
        val mapped = HashMap<String, MiniTickerTick>(8)
        for ((binSym, lotSym) in BINANCE_TO_MT5_CRYPTO) {
            val tick = batch[binSym] ?: continue
            if (tick.price.isFinite() && tick.price > 0.0) {
                mapped[lotSym] = tick.copy(symbol = lotSym)
            }
        }
        if (mt5Strat?.isGoldUsingPaxgFallback() == true) {
            batch["PAXG/USDT"]?.takeIf { it.price.isFinite() && it.price > 0.0 }?.let { paxg ->
                mapped["XAU/USD"] = paxg.copy(symbol = "XAU/USD")
            }
        }
        if (mapped.isEmpty()) return

        val now = System.currentTimeMillis()
        lastWsTickMs = now
        lastAnyTickMs = now
        for ((lotSym, tick) in mapped) {
            if (!lotSym.equals(sess.activeSymbol, ignoreCase = true) || (now - lastWsActiveAggTradeMs) > 800L) {
                latestPrices[lotSym] = tick.price
            }
        }
        val activeTick = mapped[sess.activeSymbol.uppercase(Locale.US)]
        if (activeTick != null &&
            (now - lastWsActiveAggTradeMs) > 800L &&
            shouldAcceptLotBinanceWsForSymbol(sess.platform, sess.activeSymbol)
        ) {
            applyLivePriceUpdate(sess.activeSymbol, activeTick.price, fromWebSocket = true, wsStatusOverride = "BINANCE WS")
        }
        if (now - lastTickerBatchPushMs >= WS_TICKER_BATCH_THROTTLE_MS) {
            val current = _tickers.value
            if (current.isNotEmpty()) {
                var changed = false
                val updated = current.map { row ->
                    val tick = mapped[row.symbol.uppercase(Locale.US)]
                    if (tick != null && tick.price > 0.0) {
                        val nextChange = if (tick.open24h > 0.0) tick.change24hPct else row.change24h
                        val nextHigh = if (tick.high24h > 0.0) tick.high24h else maxOf(row.high24h, tick.price)
                        val nextLow = if (tick.low24h > 0.0) tick.low24h else minOf(row.low24h, tick.price)
                        if (tick.price != row.price || nextChange != row.change24h) {
                            changed = true
                            row.copy(price = tick.price, change24h = nextChange, high24h = nextHigh, low24h = nextLow)
                        } else {
                            row
                        }
                    } else {
                        row
                    }
                }
                if (changed) {
                    lastTickerBatchPushMs = now
                    _tickers.value = updated
                    _livePrice.update { it.copy(lastSyncTime = formatClock(now)) }
                }
            }
        }
        if (now - lastPositionsPushMs >= WS_POSITIONS_PUSH_THROTTLE_MS) {
            lastPositionsPushMs = now
            onFastTickPrices?.invoke(buildTrackedPricesSnapshot(expectedPlatform = sess.platform))
        }
    }

    private fun onExnessWsTick(canonicalSymbol: String, bid: Double, ask: Double, timestampMs: Long) {
        exnessStrategyOrNull()?.updateLiveQuoteFromWs(canonicalSymbol, bid, ask, timestampMs)
        val sess = _session.value
        if (!sess.platform.isExness) return
        val mid = (bid + ask) * 0.5
        if (!mid.isFinite() || mid <= 0.0) return

        val now = System.currentTimeMillis()
        lastExnessWsTickMs = now
        lastAnyTickMs = now
        latestPrices[canonicalSymbol] = mid

        if (canonicalSymbol.equals(sess.activeSymbol, ignoreCase = true)) {
            applyLivePriceUpdate(
                symbol = sess.activeSymbol,
                price = mid,
                fromWebSocket = true,
                wsStatusOverride = "EXNESS DIRECT WS"
            )
        } else {
            patchSingleTickerRowThrottled(canonicalSymbol, mid, now)
            if (now - lastPositionsPushMs >= WS_POSITIONS_PUSH_THROTTLE_MS) {
                lastPositionsPushMs = now
                onFastTickPrices?.invoke(buildTrackedPricesSnapshot(expectedPlatform = TradingPlatform.EXNESS))
            }
        }
    }

    private fun onExnessWsStatusChanged(connected: Boolean, statusText: String) {
        exnessStrategyOrNull()?.setExnessWsConnected(connected)
        val sess = _session.value
        if (!sess.platform.isExness) return
        val label = if (connected) statusText else resolveLotPlatformStatusLabel(TradingPlatform.EXNESS, sess.activeSymbol)
        _livePrice.update { it.copy(wsConnected = connected || it.price > 0.0, wsStatusText = label) }
    }

    private fun onMt5BridgeWsTick(symbol: String, bid: Double, ask: Double, timeMs: Long) {
        val canonical = analysisEngine.normalizeSymbol(symbol, TradingPlatform.MT5)
        if (canonical.isBlank()) return
        mt5StrategyOrNull()?.updateLiveQuoteFromBridgeWs(canonical, bid, ask, timeMs)
        val sess = _session.value
        if (!sess.platform.isMt5) return
        val mid = (bid + ask) * 0.5
        if (!mid.isFinite() || mid <= 0.0) return

        val now = System.currentTimeMillis()
        lastMt5BridgeWsTickMs = now
        lastAnyTickMs = now
        latestPrices[canonical] = mid

        if (canonical.equals(sess.activeSymbol, ignoreCase = true)) {
            applyLivePriceUpdate(
                symbol = sess.activeSymbol,
                price = mid,
                fromWebSocket = true,
                wsStatusOverride = Mt5BridgeWebSocketManager.DEFAULT_CONNECTED_STATUS
            )
        } else {
            patchSingleTickerRowThrottled(canonical, mid, now)
            if (now - lastPositionsPushMs >= WS_POSITIONS_PUSH_THROTTLE_MS) {
                lastPositionsPushMs = now
                onFastTickPrices?.invoke(buildTrackedPricesSnapshot(expectedPlatform = TradingPlatform.MT5))
            }
        }
    }

    private fun onMt5BridgeWsStatusChanged(connected: Boolean, statusText: String) {
        mt5StrategyOrNull()?.setBridgeWsConnected(connected)
        val sess = _session.value
        if (!sess.platform.isMt5) return
        val label = if (connected) statusText else resolveLotPlatformStatusLabel(TradingPlatform.MT5, sess.activeSymbol)
        _livePrice.update { it.copy(wsConnected = connected || it.price > 0.0, wsStatusText = label) }
    }

    private fun patchSingleTickerRowThrottled(symbol: String, price: Double, now: Long) {
        if (now - lastSingleTickerPatchMs < WS_SINGLE_TICKER_PATCH_THROTTLE_MS) return
        val currentTickers = _tickers.value
        val idx = currentTickers.indexOfFirst { it.symbol.equals(symbol, ignoreCase = true) }
        if (idx >= 0 && currentTickers[idx].price != price) {
            val old = currentTickers[idx]
            val patched = currentTickers.toMutableList()
            patched[idx] = old.copy(
                price = price,
                high24h = if (old.high24h > 0.0) maxOf(old.high24h, price) else price,
                low24h = if (old.low24h > 0.0) minOf(old.low24h, price) else price
            )
            lastSingleTickerPatchMs = now
            _tickers.value = patched
        }
    }

    private fun handleWsKlineUpdate(
        symbol: String,
        timeframe: String,
        candle: Candle,
        isClosed: Boolean
    ) {
        val sess = _session.value
        val acceptedPlatform = when (sess.platform) {
            TradingPlatform.BINANCE -> true
            TradingPlatform.EXNESS, TradingPlatform.MT5 -> shouldAcceptLotBinanceWsForSymbol(sess.platform, symbol)
        }
        if (!acceptedPlatform) return
        if (!symbol.equals(sess.activeSymbol, ignoreCase = true)) return
        if (!timeframe.equals(sess.timeframe, ignoreCase = true)) return

        val existing = _candles.value
        if (existing.isEmpty()) return

        val mutable = existing.toMutableList()
        val last = mutable.last()
        val openedNewBar = candle.timestampMs > last.timestampMs
        if (candle.timestampMs == last.timestampMs) {
            val mergedTakerBuy = when {
                candle.takerBuyVolume.isFinite() && candle.takerBuyVolume > 0.0 && candle.volume > 0.0 ->
                    candle.takerBuyVolume.coerceAtMost(candle.volume)
                last.takerBuyVolume.isFinite() && last.takerBuyVolume > 0.0 && candle.volume > 0.0 ->
                    last.takerBuyVolume.coerceAtMost(candle.volume)
                else -> 0.0
            }
            mutable[mutable.lastIndex] = last.copy(
                open = candle.open,
                high = candle.high,
                low = candle.low,
                close = candle.close,
                volume = candle.volume,
                takerBuyVolume = mergedTakerBuy
            )
        } else if (openedNewBar) {
            mutable.add(candle)
            if (mutable.size > 200) mutable.removeAt(0)
        }

        val updated = if (isClosed || openedNewBar) analysisEngine.enrichCandles(mutable) else mutable
        val klineNowMs = System.currentTimeMillis()
        lastWsTickMs = klineNowMs
        lastAnyTickMs = klineNowMs
        _candles.value = updated
        _livePrice.update { it.copy(lastSyncTime = formatClock(klineNowMs)) }
        if (isClosed) {
            val liveP = latestPrices[sess.activeSymbol]?.takeIf { it.isFinite() && it > 0.0 }
                ?: candle.close
            if (liveP.isFinite() && liveP > 0.0) {
                onSymbolCandlesUpdated?.invoke(sess.activeSymbol, updated, liveP, sess.marketMode, sess.timeframe)
            }
            scope.launch(dispatchers.io + exceptionHandler) {
                refreshActiveMarket(forceOhlcv = false)
            }
        }
    }

    private fun applyLivePriceUpdate(
        symbol: String,
        price: Double,
        fromWebSocket: Boolean,
        wsStatusOverride: String? = null
    ) {
        latestPrices[symbol] = price
        val now = System.currentTimeMillis()
        lastAnyTickMs = now
        if (fromWebSocket && now - lastWsUiPushMs < WS_ACTIVE_UI_THROTTLE_MS) {
            return
        }
        lastWsUiPushMs = now

        val sess = _session.value
        if (!symbol.equals(sess.activeSymbol, ignoreCase = true)) return

        _livePrice.update { cur ->
            val prev = cur.price
            val dir = when {
                prev <= 0.0 -> 0
                price > prev -> 1
                price < prev -> -1
                else -> cur.direction
            }
            val nextWsConnected = if (sess.platform.isLotBased) true else cur.wsConnected
            val nextWsStatus = if (sess.platform.isLotBased) {
                wsStatusOverride ?: resolveLotPlatformStatusLabel(sess.platform, symbol)
            } else {
                cur.wsStatusText
            }
            cur.copy(
                symbol = symbol,
                price = price,
                direction = dir,
                wsConnected = nextWsConnected,
                wsStatusText = nextWsStatus,
                lastSyncTime = formatClock(now)
            )
        }

        val existing = _candles.value
        if (existing.isNotEmpty()) {
            val list = existing.toMutableList()
            val tail = list.last()
            val stepMs = timeframeToMs(sess.timeframe)
            val currentBarTs = (now / stepMs) * stepMs
            if (tail.timestampMs > 0L &&
                currentBarTs > tail.timestampMs &&
                (currentBarTs - tail.timestampMs) <= stepMs * 2L
            ) {
                list.add(
                    Candle(
                        timestampMs = currentBarTs,
                        open = tail.close,
                        high = maxOf(tail.close, price),
                        low = minOf(tail.close, price),
                        close = price,
                        volume = 1.0
                    )
                )
                if (list.size > 200) list.removeAt(0)
            } else {
                list[list.lastIndex] = tail.copy(
                    close = price,
                    high = maxOf(tail.high, price),
                    low = minOf(tail.low, price)
                )
            }
            _candles.value = list
        }

        // Also keep active symbol's row inside _tickers live-synced so Markets tab matches Trade tab immediately
        if (!fromWebSocket || now - lastSingleTickerPatchMs >= WS_SINGLE_TICKER_PATCH_THROTTLE_MS) {
            val currentTickers = _tickers.value
            val idx = currentTickers.indexOfFirst { it.symbol.equals(symbol, ignoreCase = true) }
            if (idx >= 0 && currentTickers[idx].price != price) {
                val old = currentTickers[idx]
                val patched = currentTickers.toMutableList()
                patched[idx] = old.copy(
                    price = price,
                    high24h = if (old.high24h > 0.0) maxOf(old.high24h, price) else price,
                    low24h = if (old.low24h > 0.0) minOf(old.low24h, price) else price
                )
                lastSingleTickerPatchMs = now
                _tickers.value = patched
            }
        }

        if (!fromWebSocket || now - lastPositionsPushMs >= WS_POSITIONS_PUSH_THROTTLE_MS) {
            lastPositionsPushMs = now
            onFastTickPrices?.invoke(buildTrackedPricesSnapshot())
        }
    }

    private fun reconnectStreamForCurrentState() {
        lastWsTickMs = 0L
        lastWsActiveAggTradeMs = 0L
        lastExnessWsTickMs = 0L
        lastMt5BridgeWsTickMs = 0L
        mt5PaxgWsActive = false
        val sess = _session.value

        if (!loopsRunning.get()) {
            wsManager.disconnect()
            exnessWsManager.disconnect()
            mt5BridgeWsManager.disconnect()
            return
        }

        when (sess.platform) {
            TradingPlatform.BINANCE -> {
                exnessWsManager.disconnect()
                mt5BridgeWsManager.disconnect()
                wsManager.connect(sess.activeSymbol, sess.timeframe, sess.marketMode)
            }
            TradingPlatform.EXNESS -> {
                mt5BridgeWsManager.disconnect()
                val wsInfo = exnessStrategyOrNull()?.getActiveWsConnectionInfo()
                if (wsInfo != null) {
                    wsManager.disconnect()
                    val instruments = collectExnessWsInstruments(sess.activeSymbol)
                    exnessWsManager.connect(
                        wsBaseUrl = wsInfo.wsBaseUrl,
                        accountId = wsInfo.accountId,
                        apiKey = wsInfo.apiKey,
                        apiSecret = wsInfo.apiSecret,
                        instruments = instruments,
                        clockOffsetMs = wsInfo.clockOffsetMsProvider(),
                        connectedStatusText = "EXNESS DIRECT WS"
                    )
                } else {
                    exnessWsManager.disconnect()
                    connectLotBinanceFallbackWsIfNeeded(sess)
                }
            }
            TradingPlatform.MT5 -> {
                exnessWsManager.disconnect()
                val mt5Strat = mt5StrategyOrNull()
                val bridgeUrl = mt5Strat?.getConfiguredBridgeUrl().orEmpty()
                if (bridgeUrl.isNotBlank()) {
                    wsManager.disconnect()
                    mt5BridgeWsManager.connect(
                        bridgeBaseUrl = bridgeUrl,
                        symbol = sess.activeSymbol,
                        suffix = mt5Strat?.getConfiguredExnessSuffix().orEmpty(),
                        intervalMs = Mt5BridgeWebSocketManager.DEFAULT_INTERVAL_MS,
                        connectedStatusText = Mt5BridgeWebSocketManager.DEFAULT_CONNECTED_STATUS
                    )
                } else {
                    mt5BridgeWsManager.disconnect()
                    connectLotBinanceFallbackWsIfNeeded(sess)
                }
            }
        }
    }

    private fun collectExnessWsInstruments(activeSymbol: String): List<String> {
        val list = LinkedHashSet<String>(8)
        if (activeSymbol.isNotBlank()) list.add(activeSymbol)
        for (ref in openPositionSymbolsProvider()) {
            if (ref.platform.isExness && ref.symbol.isNotBlank()) {
                list.add(ref.symbol)
            }
        }
        return list.take(12)
    }

    private fun connectLotBinanceFallbackWsIfNeeded(sess: TradingSessionState) {
        val mt5Strat = mt5StrategyOrNull()
        val symUpper = sess.activeSymbol.trim().uppercase(Locale.US)
        val cryptoProxy = MT5_CRYPTO_TO_BINANCE[symUpper]
        when {
            cryptoProxy != null -> {
                wsManager.connect(
                    symbol = cryptoProxy,
                    timeframe = sess.timeframe,
                    marketMode = MarketMode.SPOT,
                    emitSymbol = symUpper,
                    connectedStatusText = "BINANCE WS"
                )
            }
            symUpper == "XAU/USD" && mt5Strat?.isGoldUsingPaxgFallback() == true -> {
                mt5PaxgWsActive = true
                wsManager.connect(
                    symbol = "PAXG/USDT",
                    timeframe = sess.timeframe,
                    marketMode = MarketMode.SPOT,
                    emitSymbol = "XAU/USD",
                    connectedStatusText = "BINANCE WS"
                )
            }
            else -> wsManager.disconnect()
        }
    }

    private fun mt5StrategyOrNull(): Mt5ExchangeStrategy? =
        strategyRegistry.get(TradingPlatform.MT5) as? Mt5ExchangeStrategy

    private fun exnessStrategyOrNull(): ExnessExchangeStrategy? =
        try {
            strategyRegistry.get(TradingPlatform.EXNESS) as? ExnessExchangeStrategy
        } catch (_: IllegalStateException) {
            null
        }

    private fun shouldAcceptLotBinanceWsForSymbol(platform: TradingPlatform, symbol: String): Boolean {
        val hasDedicatedFeed = when (platform) {
            TradingPlatform.MT5 -> mt5StrategyOrNull()?.isExnessLiveFeedActive() == true
            TradingPlatform.EXNESS -> exnessStrategyOrNull()?.getActiveWsConnectionInfo() != null
            TradingPlatform.BINANCE -> false
        }
        if (hasDedicatedFeed) return false
        val upper = symbol.trim().uppercase(Locale.US)
        if (upper in MT5_CRYPTO_TO_BINANCE) return true
        return upper == "XAU/USD" && mt5StrategyOrNull()?.isGoldUsingPaxgFallback() == true
    }

    private fun resolveLotPlatformStatusLabel(platform: TradingPlatform, symbol: String): String {
        if (platform.isExness) {
            exnessStrategyOrNull()?.let { return it.resolveLiveFeedBadge(symbol) }
        }
        val mt5Strat = mt5StrategyOrNull()
        if (mt5Strat != null) {
            return mt5Strat.resolveLiveFeedBadge(symbol)
        }
        return if (strategyRegistry.get(platform).isExnessLiveFeedActive()) {
            "EXNESS LIVE"
        } else {
            "SPOT BBO LIVE"
        }
    }

    private fun timeframeToMs(tf: String): Long = when (tf.trim().lowercase(Locale.US)) {
        "1m" -> 60_000L
        "3m" -> 3 * 60_000L
        "5m" -> 5 * 60_000L
        "15m" -> 15 * 60_000L
        "30m" -> 30 * 60_000L
        "1h" -> 60 * 60_000L
        "2h" -> 2 * 60 * 60_000L
        "4h" -> 4 * 60 * 60_000L
        "6h" -> 6 * 60 * 60_000L
        "12h" -> 12 * 60 * 60_000L
        "1d" -> 24 * 60 * 60_000L
        else -> 4 * 60 * 60_000L
    }

    private fun attachHeldBalances(tickers: List<MarketPairTicker>): List<MarketPairTicker> {
        val heldAssets = heldAssetsProvider()
        if (heldAssets.isEmpty() || tickers.isEmpty()) return tickers
        val heldBySym = heldAssets
            .filter { it.tradeSymbol.isNotBlank() && it.total > 0.0 }
            .associate { it.tradeSymbol.uppercase(Locale.US) to it.total }
        if (heldBySym.isEmpty()) return tickers
        return tickers.map { t ->
            val held = heldBySym[t.symbol.uppercase(Locale.US)] ?: 0.0
            if (held > 0.0) t.copy(heldBalance = held) else t
        }
    }

    private fun persistMarketSettings(
        sess: TradingSessionState,
        accountIdOverride: String = activeAccountId
    ) {
        stateStore.updateState(sess.platform, sess.env, accountIdOverride) { prev ->
            prev.copy(
                activeSymbol = sess.activeSymbol,
                timeframe = sess.timeframe,
                marketMode = sess.marketMode,
                leverage = sess.leverage
            )
        }
    }

    private fun formatClock(epochMs: Long): String {
        val fmt = clockFormatter.get() ?: SimpleDateFormat("HH:mm:ss", Locale.US)
        return fmt.format(Date(epochMs))
    }
}
