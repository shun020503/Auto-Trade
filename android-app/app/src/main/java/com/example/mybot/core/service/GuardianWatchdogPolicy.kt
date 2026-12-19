package com.example.mybot.core.service

/**
 * Pure-Kotlin watchdog policy governing [BotGuardianService] wake-lock renewal, stale-feed
 * detection, network-handoff debouncing, Android 15/16 `dataSync` timeout recovery scheduling,
 * and background safety-net trailing-stop sweeps.
 *
 * Strictly ZERO `android.*` imports so every edge case is directly unit-testable on the JVM.
 */
object GuardianWatchdogPolicy {

    /** Finite PARTIAL_WAKE_LOCK lease duration (10 minutes). */
    const val WAKELOCK_TIMEOUT_MS: Long = 10L * 60L * 1000L

    /**
     * Independent heartbeat interval (4 minutes) — guarantees WakeLock renewal well before the
     * 10-minute lease expires even if WebSocket streams go quiet in Doze mode.
     */
    const val HEARTBEAT_INTERVAL_MS: Long = 4L * 60L * 1000L

    /** Fast initial health check delay (60 seconds) shortly after Guardian starts. */
    const val INITIAL_HEALTH_CHECK_DELAY_MS: Long = 60_000L

    /** Maximum allowed silence from realtime market ticks before triggering recovery (45 seconds). */
    const val STALE_FEED_THRESHOLD_MS: Long = 45_000L

    /** Initial startup grace window (15 seconds) before flagging a disconnected Binance WebSocket. */
    const val BINANCE_DISCONNECT_GRACE_MS: Long = 15_000L

    /** Minimum debounce / DNS settle window (1.5 seconds) on Wi-Fi <-> 4G/5G network transitions. */
    const val NETWORK_RECONNECT_DEBOUNCE_MS: Long = 1_500L

    /**
     * Recovery alarm delay (2 minutes) scheduled after Android 15/16 `onTimeout(startId, fgsType)`
     * or task removal to verify/re-arm background protection cleanly.
     */
    const val TIMEOUT_RECOVERY_DELAY_MS: Long = 2L * 60L * 1000L

    /** Run a safety-net background Structure Trailing SL sweep every 3 watchdog ticks (~12 minutes). */
    const val BG_TRAILING_EVERY_N_TICKS: Int = 3

    /**
     * Determines whether the active realtime market feed should be treated as stale/disconnected
     * and forcibly reconnected by the Guardian watchdog.
     */
    fun isFeedStale(
        nowMs: Long,
        lastTickMs: Long,
        wsConnected: Boolean,
        isBinancePlatform: Boolean,
        serviceStartedAtMs: Long,
        thresholdMs: Long = STALE_FEED_THRESHOLD_MS
    ): Boolean {
        if (nowMs <= 0L) return false
        val effectiveThreshold = if (thresholdMs > 0L) thresholdMs else STALE_FEED_THRESHOLD_MS

        // Grace period after service start before any realtime tick has been recorded yet.
        if (lastTickMs <= 0L) {
            return serviceStartedAtMs > 0L && (nowMs - serviceStartedAtMs) >= effectiveThreshold
        }

        // On Binance, a dropped WebSocket after the short startup grace period is immediately stale.
        if (isBinancePlatform && !wsConnected &&
            (serviceStartedAtMs <= 0L || (nowMs - serviceStartedAtMs) >= BINANCE_DISCONNECT_GRACE_MS)
        ) {
            return true
        }

        return (nowMs - lastTickMs) >= effectiveThreshold
    }

    /**
     * Returns `true` when the finite PARTIAL_WAKE_LOCK should be acquired or renewed.
     */
    fun shouldRenewWakeLock(
        nowMs: Long,
        lastAcquireMs: Long,
        renewIntervalMs: Long = HEARTBEAT_INTERVAL_MS
    ): Boolean {
        if (nowMs <= 0L) return false
        if (lastAcquireMs <= 0L) return true
        val effectiveInterval = if (renewIntervalMs > 0L) renewIntervalMs else HEARTBEAT_INTERVAL_MS
        return (nowMs - lastAcquireMs) >= effectiveInterval
    }

    /**
     * Debounces rapid Wi-Fi <-> 4G/5G connectivity callback bursts so reconnect storms are avoided.
     */
    fun shouldTriggerNetworkReconnect(
        nowMs: Long,
        lastReconnectMs: Long,
        debounceMs: Long = NETWORK_RECONNECT_DEBOUNCE_MS
    ): Boolean {
        if (nowMs <= 0L) return false
        if (lastReconnectMs <= 0L) return true
        val effectiveDebounce = if (debounceMs >= 0L) debounceMs else NETWORK_RECONNECT_DEBOUNCE_MS
        return (nowMs - lastReconnectMs) >= effectiveDebounce
    }

    /**
     * Returns `true` every [BG_TRAILING_EVERY_N_TICKS] positive heartbeat ticks (~12 minutes)
     * to run a safety-net background Structure Trailing SL sweep across non-foreground sessions.
     */
    fun shouldRunSafetyTrailingSweep(tickCount: Long): Boolean =
        tickCount > 0L && tickCount % BG_TRAILING_EVERY_N_TICKS == 0L
}
