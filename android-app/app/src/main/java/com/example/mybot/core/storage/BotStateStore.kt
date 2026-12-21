package com.example.mybot.core.storage

import android.content.Context
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountScopeKey
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.MtfFilterMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.StopLossHistoryEntry
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.logging.DefaultAppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class PersistedBotState(
    val walletBalance: Double = 10000.0,
    val realizedPnlTotal: Double = 0.0,
    val positions: List<PositionItem> = emptyList(),
    val history: List<TradeHistoryItem> = emptyList(),
    val autoBotConfig: AutoBotConfig = AutoBotConfig(),
    val activeSymbol: String = "",
    val timeframe: String = "4h",
    val marketMode: MarketMode = MarketMode.FUTURES,
    val leverage: Int = 5,
    val autoTrading: Boolean = false
)

data class ActiveSessionMeta(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET
)

/**
 * Atomic JSON state store per `(platform, env, accountId)` scope + active session metadata.
 *
 * Cold-start real-money safety invariant: `autoTrading` is ALWAYS reset to `false` on load & save.
 * Never writes raw API keys or secrets into filenames or JSON — uses sanitized `accountId` digests.
 * Zero silent catches: all storage I/O or JSON parse failures are logged via [AppLogger].
 */
class BotStateStore(
    private val baseDir: File,
    private val logger: AppLogger = DefaultAppLogger(isDebugBuild = false)
) {
    constructor(context: Context, logger: AppLogger = DefaultAppLogger(isDebugBuild = false)) :
        this(context.filesDir, logger)

    companion object {
        private const val META_FILENAME = "bot_session_meta.json"
        private const val MAX_HISTORY_ITEMS = 200
        private const val MAX_SL_HISTORY_ITEMS = 50
        private const val DEFAULT_DEMO_BALANCE = 10000.0
    }

    private val lock = Any()

    fun loadSessionMeta(): ActiveSessionMeta = synchronized(lock) {
        val file = File(baseDir, META_FILENAME)
        if (!file.exists()) return ActiveSessionMeta()
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            ActiveSessionMeta(
                platform = TradingPlatform.fromId(obj.optString("platform", "BINANCE")),
                env = AccountEnv.fromId(obj.optString("env", "TESTNET"))
            )
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Failed to load session metadata; resetting to BINANCE/TESTNET",
                context = mapOf("file" to file.name),
                throwable = t
            )
            ActiveSessionMeta()
        }
    }

    fun saveSessionMeta(platform: TradingPlatform, env: AccountEnv) = synchronized(lock) {
        try {
            val obj = JSONObject().apply {
                put("platform", platform.id)
                put("env", env.id)
            }
            atomicWrite(File(baseDir, META_FILENAME), obj.toString(2))
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Failed to persist session metadata",
                context = mapOf("platform" to platform.id, "env" to env.id),
                throwable = t
            )
        }
    }

    fun stateFileFor(
        platform: TradingPlatform,
        env: AccountEnv,
        accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID
    ): File {
        val safeId = AccountScopeKey.sanitizeAccountId(accountId)
        val name = if (safeId == AccountScopeKey.DEFAULT_ACCOUNT_ID) {
            "bot_state_${platform.id.lowercase(Locale.US)}_${env.id.lowercase(Locale.US)}.json"
        } else {
            "bot_state_${platform.id.lowercase(Locale.US)}_${env.id.lowercase(Locale.US)}_${safeId}.json"
        }
        return File(baseDir, name)
    }

    fun hasStateFile(
        platform: TradingPlatform,
        env: AccountEnv,
        accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID
    ): Boolean = synchronized(lock) {
        stateFileFor(platform, env, accountId).exists()
    }

    fun loadState(
        platform: TradingPlatform,
        env: AccountEnv,
        accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID
    ): PersistedBotState = synchronized(lock) {
        val defaultBalance = if (env.isTestnet) DEFAULT_DEMO_BALANCE else 0.0
        val defaultState = PersistedBotState(
            walletBalance = defaultBalance,
            activeSymbol = platform.defaultSymbol,
            timeframe = "4h",
            marketMode = MarketMode.FUTURES,
            leverage = 5,
            autoTrading = false
        )
        val safeId = AccountScopeKey.sanitizeAccountId(accountId)
        val file = stateFileFor(platform, env, safeId)
        if (!file.exists()) {
            if (safeId != AccountScopeKey.DEFAULT_ACCOUNT_ID) {
                val migrated = tryOneTimeLegacyMigration(platform, env, safeId, file, defaultBalance)
                if (migrated != null) return migrated
            }
            return defaultState
        }

        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            parsePersistedBotState(obj, platform, defaultBalance)
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Failed to load persisted bot state; using safe defaults",
                context = mapOf("platform" to platform.id, "env" to env.id, "accountId" to safeId, "file" to file.name),
                throwable = t
            )
            defaultState
        }
    }

    private fun tryOneTimeLegacyMigration(
        platform: TradingPlatform,
        env: AccountEnv,
        safeId: String,
        scopedFile: File,
        defaultBalance: Double
    ): PersistedBotState? {
        val legacyFile = stateFileFor(platform, env, AccountScopeKey.DEFAULT_ACCOUNT_ID)
        if (!legacyFile.exists()) return null
        return try {
            val rawText = legacyFile.readText(Charsets.UTF_8)
            val legacyObj = JSONObject(rawText)
            if (legacyObj.optString("claimedByAccountId", "").isNotBlank()) {
                return null
            }
            val legacyPositions = parsePositions(legacyObj.optJSONArray("positions"))
            val eligible = !env.isTestnet || legacyPositions.any { it.syncedFromExchange }
            if (!eligible) {
                return null
            }

            // Copy legacy JSON without claimedByAccountId into the new API-scoped file,
            // and stamp the legacy file so a second API key will never inherit this legacy state.
            val migratedObj = JSONObject(rawText).apply {
                remove("claimedByAccountId")
                put("autoTrading", false)
            }
            legacyObj.put("claimedByAccountId", safeId)
            atomicWrite(legacyFile, legacyObj.toString(2))
            atomicWrite(scopedFile, migratedObj.toString(2))

            logger.i(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Migrated legacy state once into API-scoped storage",
                context = mapOf(
                    "platform" to platform.id,
                    "env" to env.id,
                    "accountId" to safeId,
                    "positions" to legacyPositions.size
                )
            )
            parsePersistedBotState(migratedObj, platform, defaultBalance)
        } catch (t: Throwable) {
            logger.w(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Skipped legacy state migration due to read/parse error",
                context = mapOf("platform" to platform.id, "env" to env.id, "accountId" to safeId),
                throwable = t
            )
            null
        }
    }

    private fun parsePersistedBotState(
        obj: JSONObject,
        platform: TradingPlatform,
        defaultBalance: Double
    ): PersistedBotState {
        val balance = obj.optDouble("walletBalance", defaultBalance)
            .takeIf { it.isFinite() && it >= 0.0 } ?: defaultBalance
        val realized = obj.optDouble("realizedPnlTotal", 0.0)
            .takeIf { it.isFinite() } ?: 0.0
        val activeSym = obj.optString("activeSymbol", platform.defaultSymbol)
            .ifBlank { platform.defaultSymbol }
        val tf = obj.optString("timeframe", "4h").ifBlank { "4h" }
        val mode = MarketMode.fromId(obj.optString("marketMode", "FUTURES"))
        val lev = obj.optInt("leverage", 5).coerceIn(1, 100)

        return PersistedBotState(
            walletBalance = balance,
            realizedPnlTotal = realized,
            positions = parsePositions(obj.optJSONArray("positions")),
            history = parseHistory(obj.optJSONArray("history")),
            autoBotConfig = parseAutoConfig(obj.optJSONObject("autoBotConfig")),
            activeSymbol = activeSym,
            timeframe = tf,
            marketMode = mode,
            leverage = lev,
            // Cold-start safety: ALWAYS disable autoTrading on startup!
            autoTrading = false
        )
    }

    fun saveState(
        platform: TradingPlatform,
        env: AccountEnv,
        state: PersistedBotState,
        accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID
    ) = synchronized(lock) {
        val safeId = AccountScopeKey.sanitizeAccountId(accountId)
        try {
            val targetFile = stateFileFor(platform, env, safeId)
            val existingClaimedBy = if (safeId == AccountScopeKey.DEFAULT_ACCOUNT_ID && targetFile.exists()) {
                try {
                    JSONObject(targetFile.readText(Charsets.UTF_8)).optString("claimedByAccountId", "")
                } catch (t: Throwable) {
                    logger.w(
                        feature = "STORAGE",
                        layer = "STATE_STORE",
                        message = "Failed reading claimedByAccountId from legacy state before save",
                        context = mapOf("file" to targetFile.name),
                        throwable = t
                    )
                    ""
                }
            } else {
                ""
            }
            val root = JSONObject().apply {
                put("walletBalance", state.walletBalance.takeIf { it.isFinite() } ?: 0.0)
                put("realizedPnlTotal", state.realizedPnlTotal.takeIf { it.isFinite() } ?: 0.0)
                put("activeSymbol", state.activeSymbol.ifBlank { platform.defaultSymbol })
                put("timeframe", state.timeframe.ifBlank { "4h" })
                put("marketMode", state.marketMode.id)
                put("leverage", state.leverage.coerceIn(1, 100))
                // Cold-start real-money safety: never persist autoTrading = true
                put("autoTrading", false)
                if (existingClaimedBy.isNotBlank()) {
                    put("claimedByAccountId", existingClaimedBy)
                }
                put("autoBotConfig", serializeAutoConfig(state.autoBotConfig))
                put("positions", serializePositions(state.positions))
                put("history", serializeHistory(state.history.take(MAX_HISTORY_ITEMS)))
            }
            atomicWrite(targetFile, root.toString(2))
        } catch (t: Throwable) {
            logger.e(
                feature = "STORAGE",
                layer = "STATE_STORE",
                message = "Failed to persist bot state",
                context = mapOf("platform" to platform.id, "env" to env.id, "accountId" to safeId),
                throwable = t
            )
        }
    }

    /**
     * Thread-safe read-modify-write update so decoupled repositories (Market, Portfolio, AutoBot)
     * never overwrite each other's persisted slices inside the per-scope JSON file.
     */
    fun updateState(
        platform: TradingPlatform,
        env: AccountEnv,
        accountId: String = AccountScopeKey.DEFAULT_ACCOUNT_ID,
        transform: (PersistedBotState) -> PersistedBotState
    ): PersistedBotState = synchronized(lock) {
        val current = loadState(platform, env, accountId)
        val updated = transform(current).copy(autoTrading = false)
        saveState(platform, env, updated, accountId)
        updated
    }

    private fun atomicWrite(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: baseDir, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (target.exists() && !target.delete()) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
            return
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun serializeAutoConfig(cfg: AutoBotConfig): JSONObject = JSONObject().apply {
        put("maxPositions", cfg.maxPositions)
        put("maxCoins", cfg.maxCoins)
        put("allowedSymbols", JSONArray(cfg.allowedSymbols))
        put("capitalPerTradePct", cfg.capitalPerTradePct)
        put("riskPerTradePct", cfg.riskPerTradePct)
        put("minConfluenceScore", cfg.minConfluenceScore)
        put("minWinProbability", cfg.minWinProbability)
        put("allocatedCapitalUsd", cfg.allocatedCapitalUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
        put("tradingTimeframe", AutoBotConfig.normalizeTradingTimeframe(cfg.tradingTimeframe))
        put("mtfFilterMode", cfg.mtfFilterMode.id)
        put(
            "minVolume24hUsd",
            cfg.minVolume24hUsd.takeIf { it.isFinite() && it >= 0.0 } ?: AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD
        )
        put(
            "minRvol",
            cfg.minRvol.takeIf { it.isFinite() && it >= 0.0 } ?: AutoBotConfig.DEFAULT_MIN_RVOL
        )
        put("enforceLiquidityFilter", cfg.enforceLiquidityFilter)
        put("enforcePlaybookGuards", cfg.enforcePlaybookGuards)
        put("enforceStreakCooldown", cfg.enforceStreakCooldown)
        put(
            "dailyProfitTargetPct",
            cfg.dailyProfitTargetPct.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(100.0) ?: 0.0
        )
        put(
            "dailyMaxLossPct",
            cfg.dailyMaxLossPct.takeIf { it.isFinite() && it >= 0.0 }?.coerceAtMost(50.0) ?: 0.0
        )
    }

    private fun parseAutoConfig(obj: JSONObject?): AutoBotConfig {
        if (obj == null) return AutoBotConfig()
        val allowed = mutableListOf<String>()
        val arr = obj.optJSONArray("allowedSymbols")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) allowed.add(s)
            }
        }
        val rawAlloc = obj.optDouble("allocatedCapitalUsd", 0.0)
        val safeAlloc = if (rawAlloc.isFinite() && rawAlloc >= 0.0) rawAlloc.coerceAtMost(100_000_000.0) else 0.0
        val tradingTf = AutoBotConfig.normalizeTradingTimeframe(
            obj.optString("tradingTimeframe", AutoBotConfig.FOLLOW_CHART_TIMEFRAME)
        )
        val mtfMode = MtfFilterMode.fromId(
            obj.optString("mtfFilterMode", MtfFilterMode.STRICT_HTF_ALIGN.id)
        )
        val rawMinVol = obj.optDouble("minVolume24hUsd", AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD)
        val safeMinVol = if (rawMinVol.isFinite() && rawMinVol >= 0.0) {
            rawMinVol.coerceAtMost(5_000_000_000.0)
        } else {
            AutoBotConfig.DEFAULT_MIN_VOLUME_24H_USD
        }
        val rawMinRvol = obj.optDouble("minRvol", AutoBotConfig.DEFAULT_MIN_RVOL)
        val safeMinRvol = if (rawMinRvol.isFinite() && rawMinRvol >= 0.0) {
            rawMinRvol.coerceIn(0.0, 5.0)
        } else {
            AutoBotConfig.DEFAULT_MIN_RVOL
        }
        val rawDailyTarget = obj.optDouble("dailyProfitTargetPct", 0.0)
        val safeDailyTarget = if (rawDailyTarget.isFinite() && rawDailyTarget >= 0.0) {
            rawDailyTarget.coerceIn(0.0, 100.0)
        } else {
            0.0
        }
        val rawDailyMaxLoss = obj.optDouble("dailyMaxLossPct", 0.0)
        val safeDailyMaxLoss = if (rawDailyMaxLoss.isFinite() && rawDailyMaxLoss >= 0.0) {
            rawDailyMaxLoss.coerceIn(0.0, 50.0)
        } else {
            0.0
        }
        return AutoBotConfig(
            maxPositions = obj.optInt("maxPositions", 2).coerceIn(1, 20),
            maxCoins = obj.optInt("maxCoins", 40).coerceIn(1, 100),
            allowedSymbols = allowed,
            capitalPerTradePct = obj.optDouble("capitalPerTradePct", 30.0).coerceIn(1.0, 95.0),
            riskPerTradePct = obj.optDouble("riskPerTradePct", 1.5).coerceIn(0.1, 20.0),
            minConfluenceScore = obj.optInt("minConfluenceScore", 55).coerceIn(20, 95),
            minWinProbability = obj.optInt("minWinProbability", 68).coerceIn(30, 95),
            allocatedCapitalUsd = safeAlloc,
            tradingTimeframe = tradingTf,
            mtfFilterMode = mtfMode,
            minVolume24hUsd = safeMinVol,
            minRvol = safeMinRvol,
            enforceLiquidityFilter = obj.optBoolean("enforceLiquidityFilter", true),
            enforcePlaybookGuards = obj.optBoolean("enforcePlaybookGuards", true),
            enforceStreakCooldown = obj.optBoolean("enforceStreakCooldown", true),
            dailyProfitTargetPct = safeDailyTarget,
            dailyMaxLossPct = safeDailyMaxLoss
        )
    }

    private fun serializePositions(positions: List<PositionItem>): JSONArray = JSONArray().apply {
        for (p in positions) {
            put(JSONObject().apply {
                put("id", p.id)
                put("symbol", p.symbol)
                put("side", p.side.id)
                put("marketMode", p.marketMode.id)
                put("leverage", p.leverage)
                put("amount", p.amount)
                put("entryPrice", p.entryPrice)
                put("markPrice", p.markPrice)
                put("liqPrice", p.liqPrice)
                put("stopLoss", p.stopLoss)
                put("initialStopLoss", p.initialStopLoss)
                put("tp1Price", p.tp1Price)
                put("takeProfit", p.takeProfit)
                put("tp3Price", p.tp3Price)
                put("marginUsed", p.marginUsed)
                put("notionalValue", p.notionalValue)
                put("contractSize", p.contractSize)
                put("valuePerPoint", p.valuePerPoint)
                put("quoteCurrency", p.quoteCurrency)
                put("isLotUnit", p.isLotUnit)
                put("breakevenActivated", p.breakevenActivated)
                put("trailingActivated", p.trailingActivated)
                put("trailingReason", p.trailingReason)
                put("entryOrderId", p.entryOrderId)
                put("entryTime", p.entryTime)
                put("entryTimestampMs", p.entryTimestampMs)
                put("syncedFromExchange", p.syncedFromExchange)
                put("entryTimeframe", p.entryTimeframe)
                put("exchangeStopOrderId", p.exchangeStopOrderId)
                put("exchangeTakeProfitOrderId", p.exchangeTakeProfitOrderId)
                put("slHistory", serializeSlHistory(p.slHistory))
                put("breakevenPromptDeclined", p.breakevenPromptDeclined)
            })
        }
    }

    private fun parsePositions(arr: JSONArray?): List<PositionItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PositionItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val symbol = o.optString("symbol", "")
            val amount = o.optDouble("amount", 0.0)
            val entry = o.optDouble("entryPrice", 0.0)
            if (symbol.isBlank() || !amount.isFinite() || amount <= 0.0 || !entry.isFinite() || entry <= 0.0) {
                continue
            }
            out.add(
                PositionItem(
                    id = o.optString("id", "pos_$i"),
                    symbol = symbol,
                    side = TradeSide.fromId(o.optString("side", "LONG")),
                    marketMode = MarketMode.fromId(o.optString("marketMode", "FUTURES")),
                    leverage = o.optInt("leverage", 5).coerceIn(1, 100),
                    amount = amount,
                    entryPrice = entry,
                    markPrice = o.optDouble("markPrice", entry).takeIf { it.isFinite() && it > 0.0 } ?: entry,
                    liqPrice = o.optDouble("liqPrice", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    stopLoss = o.optDouble("stopLoss", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    initialStopLoss = o.optDouble("initialStopLoss", o.optDouble("stopLoss", 0.0))
                        .takeIf { it.isFinite() } ?: 0.0,
                    tp1Price = o.optDouble("tp1Price", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    takeProfit = o.optDouble("takeProfit", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    tp3Price = o.optDouble("tp3Price", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    marginUsed = o.optDouble("marginUsed", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    notionalValue = o.optDouble("notionalValue", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    contractSize = o.optDouble("contractSize", 1.0).takeIf { it.isFinite() && it > 0.0 } ?: 1.0,
                    valuePerPoint = o.optDouble("valuePerPoint", 1.0).takeIf { it.isFinite() && it > 0.0 } ?: 1.0,
                    quoteCurrency = o.optString("quoteCurrency", "USDT"),
                    isLotUnit = o.optBoolean("isLotUnit", false),
                    breakevenActivated = o.optBoolean("breakevenActivated", false),
                    trailingActivated = o.optBoolean("trailingActivated", false),
                    trailingReason = o.optString("trailingReason", ""),
                    entryOrderId = o.optString("entryOrderId", ""),
                    entryTime = o.optString("entryTime", ""),
                    entryTimestampMs = o.optLong("entryTimestampMs", 0L),
                    syncedFromExchange = o.optBoolean("syncedFromExchange", false),
                    entryTimeframe = o.optString("entryTimeframe", ""),
                    exchangeStopOrderId = o.optString("exchangeStopOrderId", ""),
                    exchangeTakeProfitOrderId = o.optString("exchangeTakeProfitOrderId", ""),
                    slHistory = parseSlHistory(o.optJSONArray("slHistory")),
                    breakevenPromptDeclined = o.optBoolean("breakevenPromptDeclined", false)
                )
            )
        }
        return out
    }

    private fun serializeHistory(history: List<TradeHistoryItem>): JSONArray = JSONArray().apply {
        for (h in history) {
            put(JSONObject().apply {
                put("id", h.id)
                put("symbol", h.symbol)
                put("side", h.side.id)
                put("marketMode", h.marketMode.id)
                put("leverage", h.leverage)
                put("amount", h.amount)
                put("marginUsed", h.marginUsed)
                put("entryPrice", h.entryPrice)
                put("exitPrice", h.exitPrice)
                put("pnlUsd", h.pnlUsd)
                put("roePct", h.roePct)
                put("balanceAfter", h.balanceAfter)
                put("quoteCurrency", h.quoteCurrency)
                put("isLotUnit", h.isLotUnit)
                put("entryTime", h.entryTime)
                put("closeTime", h.closeTime)
                put("reason", h.reason)
                put("slHistory", serializeSlHistory(h.slHistory))
                put("closeTimestampMs", h.closeTimestampMs)
            })
        }
    }

    private fun parseHistory(arr: JSONArray?): List<TradeHistoryItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<TradeHistoryItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val symbol = o.optString("symbol", "")
            if (symbol.isBlank()) continue
            out.add(
                TradeHistoryItem(
                    id = o.optString("id", "hist_$i"),
                    symbol = symbol,
                    side = TradeSide.fromId(o.optString("side", "LONG")),
                    marketMode = MarketMode.fromId(o.optString("marketMode", "FUTURES")),
                    leverage = o.optInt("leverage", 5),
                    amount = o.optDouble("amount", 0.0),
                    marginUsed = o.optDouble("marginUsed", 0.0),
                    entryPrice = o.optDouble("entryPrice", 0.0),
                    exitPrice = o.optDouble("exitPrice", 0.0),
                    pnlUsd = o.optDouble("pnlUsd", 0.0),
                    roePct = o.optDouble("roePct", 0.0),
                    balanceAfter = o.optDouble("balanceAfter", 0.0),
                    quoteCurrency = o.optString("quoteCurrency", "USDT"),
                    isLotUnit = o.optBoolean("isLotUnit", false),
                    entryTime = o.optString("entryTime", ""),
                    closeTime = o.optString("closeTime", ""),
                    reason = o.optString("reason", ""),
                    slHistory = parseSlHistory(o.optJSONArray("slHistory")),
                    closeTimestampMs = o.optLong("closeTimestampMs", 0L).coerceAtLeast(0L)
                )
            )
        }
        return out
    }

    private fun boundSlHistory(list: List<StopLossHistoryEntry>): List<StopLossHistoryEntry> {
        if (list.size <= MAX_SL_HISTORY_ITEMS) return list
        val out = ArrayList<StopLossHistoryEntry>(MAX_SL_HISTORY_ITEMS)
        out.add(list.first())
        val startIdx = (list.size - (MAX_SL_HISTORY_ITEMS - 1)).coerceAtLeast(1)
        for (i in startIdx until list.size) {
            out.add(list[i])
        }
        return out
    }

    private fun serializeSlHistory(list: List<StopLossHistoryEntry>): JSONArray = JSONArray().apply {
        for (e in boundSlHistory(list)) {
            put(JSONObject().apply {
                put("timestampMs", e.timestampMs)
                put("timeText", e.timeText)
                put("oldStopLoss", e.oldStopLoss.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                put("newStopLoss", e.newStopLoss.takeIf { it.isFinite() && it > 0.0 } ?: 0.0)
                put("triggerPrice", e.triggerPrice.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                put("stageLabel", e.stageLabel)
                put("reasonVi", e.reasonVi)
                put("lockedProfitUsd", e.lockedProfitUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                put("residualRiskUsd", e.residualRiskUsd.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
                put("isRiskReductionOnly", e.isRiskReductionOnly)
            })
        }
    }

    private fun parseSlHistory(arr: JSONArray?): List<StopLossHistoryEntry> {
        if (arr == null || arr.length() == 0) return emptyList()
        val parsed = ArrayList<StopLossHistoryEntry>(minOf(arr.length(), MAX_SL_HISTORY_ITEMS))
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val newSl = o.optDouble("newStopLoss", 0.0)
            if (!newSl.isFinite() || newSl <= 0.0) continue
            val oldSl = o.optDouble("oldStopLoss", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val trig = o.optDouble("triggerPrice", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val locked = o.optDouble("lockedProfitUsd", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val residual = o.optDouble("residualRiskUsd", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            parsed.add(
                StopLossHistoryEntry(
                    timestampMs = o.optLong("timestampMs", 0L),
                    timeText = o.optString("timeText", ""),
                    oldStopLoss = oldSl,
                    newStopLoss = newSl,
                    triggerPrice = trig,
                    stageLabel = o.optString("stageLabel", ""),
                    reasonVi = o.optString("reasonVi", ""),
                    lockedProfitUsd = locked,
                    residualRiskUsd = residual,
                    isRiskReductionOnly = o.optBoolean("isRiskReductionOnly", false)
                )
            )
        }
        return boundSlHistory(parsed)
    }
}
