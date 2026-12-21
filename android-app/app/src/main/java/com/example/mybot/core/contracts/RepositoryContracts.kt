package com.example.mybot.core.contracts

import com.example.mybot.core.common.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val EMPTY_PENDING_BREAKEVEN_FLOW: StateFlow<PendingBreakevenRequest?> = MutableStateFlow(null)

/**
 * Segregated Single Source of Truth (SSOT) repository & engine port contracts.
 * Every feature depends exclusively on these core contracts — ZERO cross-feature imports.
 */

interface AnalysisEnginePort {
    val mt5DefaultSymbols: List<String>
    val priorityCryptoCoins: List<String>

    fun enrichCandles(candles: List<Candle>): List<Candle>

    fun analyzeCandles(
        symbol: String,
        timeframe: String,
        candles: List<Candle>,
        livePrice: Double,
        balanceUsd: Double,
        leverage: Int,
        marketMode: MarketMode,
        limits: MarketLimits,
        quoteCurrency: String,
        riskPerTrade: Double = 0.015,
        maxExposure: Double = 0.30,
        ticker: MarketPairTicker? = null
    ): TradeRecommendation

    fun generateNarrative(
        rec: TradeRecommendation,
        livePrice: Double = rec.currentPrice
    ): AdvisorNarrative

    fun classifyTier(symbol: String, volumeUsdt: Double = 0.0): Pair<Int, String>
    fun isStablecoin(symbol: String): Boolean
    fun isNonCryptoStockOrIndex(symbol: String): Boolean = false
    fun rankAutoScore(rec: TradeRecommendation): Double
    fun attachRank(rec: TradeRecommendation): TradeRecommendation
    fun isDowntrend(rec: TradeRecommendation): Boolean
    fun normalizeSymbol(raw: String, platform: TradingPlatform): String

    fun resolveUnitEconomics(
        symbol: String,
        refPrice: Double,
        platform: TradingPlatform,
        usdJpyRate: Double = 152.0
    ): UnitEconomics

    fun toTradingViewSymbol(
        symbol: String,
        platform: TradingPlatform,
        marketMode: MarketMode = MarketMode.SPOT
    ): String

    fun evaluateTrailingStop(
        position: PositionItem,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): TrailingStopDecision

    fun evaluateMultiTimeframe(
        symbol: String,
        executionTimeframe: String,
        executionSide: TradeSide,
        htfCandlesByTimeframe: Map<String, List<Candle>>
    ): MultiTimeframeAnalysis = MultiTimeframeAnalysis(executionTimeframe = executionTimeframe)

    fun resolveHigherTimeframes(executionTimeframe: String): List<String> = emptyList()

    fun convertMt5OpenTimeToVn(
        rawMt5Time: String,
        serverOffsetOverride: Int? = null
    ): Mt5ConvertedOpenTime? = null

    fun formatVietnamTime(
        utcEpochMs: Long,
        pattern: String = "dd/MM HH:mm:ss"
    ): String = ""
}

interface PositionEnginePort {
    val walletBalance: Double
    val realizedPnlTotal: Double

    fun restoreState(
        balance: Double,
        realizedPnl: Double,
        restoredPositions: List<PositionItem>,
        restoredHistory: List<TradeHistoryItem>
    )

    fun setWalletBalance(newBalance: Double)
    fun resetAccount(targetBalance: Double = 10000.0)
    fun snapshotPositions(): List<PositionItem>
    fun snapshotHistory(): List<TradeHistoryItem>
    fun getPositionById(positionId: String): PositionItem?
    fun availableBalance(): Double

    /**
     * Merges live open positions fetched from an exchange with locally tracked positions:
     * - Preserves user-defined SL/TP/TP1/TP3/BE targets for matching (symbol, side) positions.
     * - Removes previously synced exchange positions that are no longer open on the exchange.
     * - Keeps local non-synced positions untouched unless upgraded to a synced exchange position.
     */
    fun mergeSyncedExchangePositions(exchangePositions: List<PositionItem>)

    fun openPosition(
        symbol: String,
        side: TradeSide,
        marketMode: MarketMode,
        leverage: Int,
        amount: Double,
        entryPrice: Double,
        stopLoss: Double,
        takeProfit: Double,
        limits: MarketLimits,
        tp1Price: Double = 0.0,
        tp3Price: Double = 0.0,
        quoteCurrency: String = "USDT",
        entryOrderId: String = "",
        syncedFromExchange: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        entryTimeframe: String = ""
    ): AppResult<PositionItem>

    fun closePosition(
        positionId: String,
        exitPrice: Double,
        reason: String = "Đóng thủ công",
        nowMs: Long = System.currentTimeMillis()
    ): AppResult<Pair<PositionItem, TradeHistoryItem>>

    fun closeAllPositions(
        pricesBySymbol: Map<String, Double>,
        reason: String = "Đóng tất cả vị thế",
        nowMs: Long = System.currentTimeMillis()
    ): List<Pair<PositionItem, TradeHistoryItem>>

    fun moveSlToBreakeven(
        positionId: String,
        livePrice: Double = 0.0,
        stageLabel: String = "Dời Hòa Vốn (Tay)",
        reasonVi: String = "Người dùng bấm nút Hòa Vốn thủ công"
    ): AppResult<String>

    fun updatePositionTpSl(
        positionId: String,
        newSl: Double,
        newTp: Double,
        livePrice: Double = 0.0
    ): AppResult<String>

    fun applyTrailingStop(
        positionId: String,
        newStopLoss: Double,
        stageLabel: String,
        reasonVi: String,
        livePrice: Double,
        nowMs: Long = System.currentTimeMillis()
    ): AppResult<PositionMonitorEvent.TrailingStopMoved>

    fun setExchangeStopOrderId(positionId: String, stopOrderId: String)
    fun setExchangeTakeProfitOrderId(positionId: String, tpOrderId: String) {}

    fun markBreakevenPromptDeclined(positionId: String): AppResult<String> =
        AppResult.Success("Đã giữ nguyên mức SL hiện tại cho vị thế #$positionId")

    fun checkSlTpAndAutoBreakeven(
        pricesBySymbol: Map<String, Double>,
        nowMs: Long = System.currentTimeMillis(),
        deferBreakevenToPrompt: Boolean = false
    ): List<PositionMonitorEvent>

    fun buildAccountSummary(
        platform: TradingPlatform,
        env: AccountEnv,
        pricesBySymbol: Map<String, Double>,
        walletAssets: List<WalletAsset> = emptyList()
    ): AccountSummary

    /**
     * Spawns an independent [PositionEnginePort] instance for another session scope without
     * introducing cross-feature imports between `feature/exchange` and `feature/wallet`.
     */
    fun createIsolatedInstance(initialBalance: Double = 10000.0): PositionEnginePort
}

interface MarketRepository {
    val session: StateFlow<TradingSessionState>
    val livePrice: StateFlow<LivePriceState>
    val candles: StateFlow<List<Candle>>
    val tickers: StateFlow<List<MarketPairTicker>>
    val recommendation: StateFlow<TradeRecommendation?>
    val narrative: StateFlow<AdvisorNarrative?>
    val scannerResults: StateFlow<List<TradeRecommendation>>
    val isLoading: StateFlow<Boolean>
    val isScanning: StateFlow<Boolean>

    fun startRealtimeLoops()
    fun stopRealtimeLoops()
    fun forceReconnectRealtimeStreams() {}
    fun getLastRealtimeTickMs(): Long = 0L
    suspend fun refreshNow(forceOhlcv: Boolean = false): AppResult<Unit>

    suspend fun switchPlatform(
        platform: TradingPlatform,
        envOverride: AccountEnv? = null
    ): AppResult<String>

    suspend fun switchEnvironment(targetEnv: AccountEnv): AppResult<String>
    suspend fun selectSymbol(symbol: String): AppResult<Unit>

    suspend fun updateTradingSettings(
        symbol: String? = null,
        timeframe: String? = null,
        marketMode: MarketMode? = null,
        leverage: Int? = null
    ): AppResult<Unit>

    suspend fun scanMarket(walletOnly: Boolean = false): AppResult<List<TradeRecommendation>>
    fun getLatestPriceMap(): Map<String, Double>
    fun getMarketLimits(symbol: String, refPrice: Double, mode: MarketMode): MarketLimits
}

interface PortfolioRepository {
    val positions: StateFlow<List<PositionItem>>
    val accountSummary: StateFlow<AccountSummary>
    val history: StateFlow<List<TradeHistoryItem>>
    val backgroundSessions: StateFlow<List<BackgroundSessionSummary>>
    val pendingBreakevenPrompt: StateFlow<PendingBreakevenRequest?>
        get() = EMPTY_PENDING_BREAKEVEN_FLOW

    fun confirmPendingBreakeven(positionId: String): AppResult<String> =
        moveSlToBreakeven(positionId)

    fun declinePendingBreakeven(positionId: String): AppResult<String> =
        AppResult.Success("Đã bỏ qua gợi ý dời SL hòa vốn cho vị thế #$positionId")

    fun loadSession(platform: TradingPlatform, env: AccountEnv)

    /**
     * Called when credentials for `(platform, env)` are saved or cleared so the previous API scope
     * is safely flushed/preserved on disk and the new API scope loads cleanly isolated.
     */
    fun onCredentialsChanged(platform: TradingPlatform, env: AccountEnv) {}

    /**
     * Evaluates live mark prices, SL/TP, and Auto-BE for every non-foreground active session
     * that currently has open positions.
     */
    suspend fun monitorBackgroundSessionsPrices(
        sharedPricesByPlatform: Map<TradingPlatform, Map<String, Double>> = emptyMap()
    ): List<String> = emptyList()

    /**
     * Evaluates Structure Trailing SL (Stage 0/1/2) and exchange `STOP_MARKET` sync for every
     * non-foreground active session that currently has open positions.
     */
    suspend fun monitorBackgroundSessionsTrailingStops(): List<PositionMonitorEvent.TrailingStopMoved> =
        emptyList()

    fun totalOpenPositionsCountAcrossAllSessions(): Int =
        positions.value.size + backgroundSessions.value.sumOf { it.openPositionsCount }

    fun hasAnyOpenPositionsAcrossAllSessions(): Boolean =
        totalOpenPositionsCountAcrossAllSessions() > 0

    suspend fun openPosition(
        side: TradeSide,
        amount: Double,
        stopLoss: Double,
        takeProfit: Double,
        priceOverride: Double = 0.0,
        reason: String = "Đặt lệnh tay",
        symbolOverride: String? = null,
        tp1Override: Double = 0.0,
        tp3Override: Double = 0.0,
        entryTimeframeOverride: String? = null
    ): AppResult<PositionItem>

    suspend fun closePosition(
        positionId: String,
        reason: String = "Đóng thủ công"
    ): AppResult<TradeHistoryItem>

    suspend fun closeAllPositions(
        reason: String = "Đóng tất cả vị thế"
    ): AppResult<String>

    fun moveSlToBreakeven(positionId: String): AppResult<String>
    fun updatePositionTpSl(positionId: String, newSl: Double, newTp: Double): AppResult<String>
    suspend fun syncWalletAndLivePositions(): AppResult<AccountSummary>
    fun resetDemoWallet(targetBalance: Double = 10000.0): AppResult<String>
    fun onLivePricesUpdated(pricesBySymbol: Map<String, Double>): List<String>

    fun evaluateStructureTrailingStops(
        symbol: String,
        enrichedCandles: List<Candle>,
        livePrice: Double,
        marketMode: MarketMode? = null,
        timeframe: String? = null
    ): List<PositionMonitorEvent.TrailingStopMoved>
}

interface AutoBotRepository {
    val status: StateFlow<AutoBotStatus>

    fun loadConfigForSession(platform: TradingPlatform, env: AccountEnv)
    fun saveConfig(config: AutoBotConfig, enable: Boolean? = null): AppResult<AutoBotStatus>
    fun toggleEnabled(): AppResult<AutoBotStatus>
    fun forceDisable(reason: String)
    suspend fun evaluateCycle(candidates: List<TradeRecommendation>): AppResult<AutoBotStatus>
    fun recordSymbolClosed(symbol: String)
}

interface SettingsRepository {
    val authStatus: StateFlow<AuthStatusSnapshot>
    val onboardingCompleted: StateFlow<Boolean>
    val guardianKeepAliveEnabled: StateFlow<Boolean>
    val remoteCloudConfig: StateFlow<RemoteCloudConfig>
    val remoteCloudStatus: StateFlow<RemoteCloudStatus>

    fun isOnboardingCompleted(): Boolean
    fun markOnboardingCompleted()
    fun loadCredentials(platform: TradingPlatform, env: AccountEnv): PlatformCredentials
    fun setGuardianKeepAliveEnabled(enabled: Boolean)
    fun loadRemoteCloudConfig(): RemoteCloudConfig
    fun saveRemoteCloudConfig(config: RemoteCloudConfig): AppResult<String>
    suspend fun testRemoteCloudConnection(config: RemoteCloudConfig? = null): AppResult<RemoteCloudStatus>

    suspend fun verifyCredentials(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>>

    suspend fun saveAndActivateCredentials(
        platform: TradingPlatform,
        env: AccountEnv,
        creds: PlatformCredentials,
        activate: Boolean = true
    ): AppResult<String>

    fun clearCredentials(platform: TradingPlatform, env: AccountEnv): AppResult<String>
    fun refreshAuthSnapshot()
}
