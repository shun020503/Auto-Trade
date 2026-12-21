package com.example.mybot.core.contracts

import com.example.mybot.core.common.AppResult

/**
 * Interface-segregated (ISP) exchange strategy contracts following the Open/Closed Principle.
 * Adding a new exchange requires only registering a new [ExchangeStrategy] implementation.
 */

interface MarketDataPort {
    suspend fun fetchCandles(
        symbol: String,
        timeframe: String,
        limit: Int = 160,
        marketMode: MarketMode = MarketMode.FUTURES
    ): AppResult<List<Candle>>

    suspend fun fetchAllTickers(
        marketMode: MarketMode = MarketMode.FUTURES
    ): AppResult<List<MarketPairTicker>>

    suspend fun fetchCurrentPrice(
        symbol: String,
        marketMode: MarketMode = MarketMode.FUTURES
    ): AppResult<Double>

    fun getMarketLimits(
        symbol: String,
        refPrice: Double,
        marketMode: MarketMode
    ): MarketLimits

    fun getAvailableSymbols(): List<String>
}

interface AccountSyncPort {
    suspend fun fetchWalletAssets(
        env: AccountEnv,
        creds: PlatformCredentials,
        fallbackBalance: Double
    ): AppResult<Pair<Double, List<WalletAsset>>>

    /**
     * Fetches currently open positions directly from the user's exchange account
     * (e.g., Binance Futures `/fapi/v2/positionRisk`, Exness Direct API `/v1/trading/accounts/{id}/snapshot`,
     * or MT5 PC/VPS Bridge `/api/positions`).
     */
    suspend fun fetchOpenPositions(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<List<PositionItem>>

    /**
     * Verifies exchange API credentials and returns `Pair(localizedMessage, optionalBalancePreviewUsd)`.
     */
    suspend fun verifyCredentials(
        env: AccountEnv,
        creds: PlatformCredentials
    ): AppResult<Pair<String, Double?>>
}

interface OrderExecutionPort {
    suspend fun executeOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        amount: Double,
        marketMode: MarketMode,
        leverage: Int,
        livePrice: Double,
        isClose: Boolean
    ): AppResult<String>

    suspend fun syncProtectiveStopOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        stopPrice: Double,
        marketMode: MarketMode,
        existingStopOrderId: String = "",
        fallbackStopPrice: Double = 0.0
    ): AppResult<String> = AppResult.Success("")

    suspend fun cancelProtectiveStopOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        marketMode: MarketMode,
        stopOrderId: String
    ): AppResult<Unit> = AppResult.Success(Unit)

    suspend fun syncTakeProfitOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        takeProfitPrice: Double,
        marketMode: MarketMode,
        existingTpOrderId: String = ""
    ): AppResult<String> = AppResult.Success("")

    suspend fun cancelTakeProfitOrder(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        marketMode: MarketMode,
        tpOrderId: String
    ): AppResult<Unit> = AppResult.Success(Unit)

    suspend fun syncPositionSlTpOnBridge(
        env: AccountEnv,
        creds: PlatformCredentials,
        symbol: String,
        side: TradeSide,
        stopLoss: Double,
        takeProfit: Double
    ): AppResult<Unit> = AppResult.Success(Unit)
}

interface ExchangeStrategy : MarketDataPort, AccountSyncPort, OrderExecutionPort {
    val platform: TradingPlatform

    fun getDiagnostics(
        creds: PlatformCredentials,
        demoBalanceUsd: Double = 10000.0
    ): Mt5Diagnostics? = null

    fun isLiveAccountConnected(creds: PlatformCredentials): Boolean =
        creds.apiKey.isNotBlank() && creds.apiSecret.isNotBlank()

    fun configureLiveFeedBridge(bridgeUrl: String, exnessSuffix: String = "m") {}

    fun configureCredentials(creds: PlatformCredentials) {}

    fun isExnessLiveFeedActive(): Boolean = false

    fun getExnessQuoteSnapshot(symbol: String): ExnessQuoteSnapshot? = null
}

interface ExchangeStrategyRegistry {
    fun get(platform: TradingPlatform): ExchangeStrategy
    fun allPlatforms(): List<TradingPlatform>
}
