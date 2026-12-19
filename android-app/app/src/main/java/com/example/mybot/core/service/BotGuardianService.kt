package com.example.mybot.core.service

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.mybot.MainActivity
import com.example.mybot.MyBotApplication
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.TradingPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tier 2 Android Foreground Service (`dataSync`) keeping real-time WebSocket / price monitoring,
 * Auto-BE, Structure Trailing SL, and AutoBot scanning alive while the app is backgrounded or
 * the screen is locked.
 *
 * Hardened for Android 15/16 (`targetSdk = 36`):
 * - Implements [onTimeout] to gracefully handle the 6-hour rolling `dataSync` FGS quota without
 *   triggering `RemoteServiceException`, scheduling a recovery alarm and alerting the user.
 * - Runs an independent heartbeat watchdog coroutine renewing finite `PARTIAL_WAKE_LOCK` +
 *   `WifiLock`, recovering stale/silent feeds, and running safety-net background trailing sweeps.
 * - Registers a [ConnectivityManager.NetworkCallback] to recover WebSockets automatically on
 *   Wi-Fi <-> 4G/5G handoffs.
 *
 * Battery-conscious invariant: automatically stops itself when there are ZERO open positions
 * across all sessions AND AutoBot is OFF (or when the user pauses Guardian keep-alive).
 */
class BotGuardianService : Service() {

    companion object {
        const val CHANNEL_ID = "quant_bot_guardian_channel"
        const val NOTIFICATION_ID = 7001
        const val ALERT_CHANNEL_ID = "quant_bot_guardian_alert_channel"
        const val ALERT_NOTIFICATION_ID = 7002
        const val ACTION_START_GUARDIAN = "com.example.mybot.action.START_GUARDIAN"
        const val ACTION_STOP_GUARDIAN = "com.example.mybot.action.STOP_GUARDIAN"
        const val ACTION_GUARDIAN_RECOVERY_ALARM = "com.example.mybot.action.GUARDIAN_RECOVERY_ALARM"

        private const val FEATURE = "SERVICE"
        private const val LAYER = "GUARDIAN"
        private const val NOTIFICATION_THROTTLE_MS = 3_000L
        private const val WAKELOCK_TAG = "QuantTerminal:BotGuardianWakeLock"
        private const val WIFILOCK_TAG = "QuantTerminal:BotGuardianWifiLock"
        private const val PI_REQ_OPEN_APP = 1001
        private const val PI_REQ_STOP_GUARDIAN = 1002
        private const val PI_REQ_ALERT_OPEN_APP = 1003
        private const val PI_REQ_RECOVERY_ALARM = 1004

        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Synchronizes foreground service lifecycle with [com.example.mybot.core.di.AppContainer.shouldKeepGuardianAlive].
         * Catches API 31+ `ForegroundServiceStartNotAllowedException` gracefully without crashing.
         */
        fun syncWithContainer(context: Context) {
            val appCtx = context.applicationContext
            val app = appCtx as? MyBotApplication ?: return
            val container = try {
                app.container
            } catch (t: Throwable) {
                Log.w("QuantBot", "[$FEATURE][$LAYER] AppContainer chưa sẵn sàng: ${t.message}")
                return
            }
            val shouldRun = container.shouldKeepGuardianAlive()
            val serviceIntent = Intent(appCtx, BotGuardianService::class.java).apply {
                action = if (shouldRun) ACTION_START_GUARDIAN else ACTION_STOP_GUARDIAN
            }
            if (shouldRun) {
                try {
                    ContextCompat.startForegroundService(appCtx, serviceIntent)
                } catch (t: Throwable) {
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Không thể khởi động BotGuardianService ở chế độ nền (API hạn chế Foreground Service)",
                        context = mapOf("sdk" to Build.VERSION.SDK_INT),
                        throwable = t
                    )
                }
            } else {
                stop(appCtx)
            }
        }

        /**
         * Attempts to start [BotGuardianService] from a system/recovery broadcast. If Android 12–16
         * blocks direct background FGS launch (e.g. `ForegroundServiceStartNotAllowedException` or
         * Android 15/16 `dataSync` boot/quota restrictions), posts a 1-tap high-visibility recovery
         * alert notification so the user can open [MainActivity] and re-arm 24/7 monitoring immediately.
         */
        fun tryStartOrNotifyRecovery(context: Context, reasonVi: String): Boolean {
            val appCtx = context.applicationContext
            val app = appCtx as? MyBotApplication ?: return false
            val container = try {
                app.container
            } catch (t: Throwable) {
                Log.w("QuantBot", "[$FEATURE][$LAYER] AppContainer chưa sẵn sàng khi phục hồi: ${t.message}")
                return false
            }

            if (!container.shouldKeepGuardianAlive()) {
                cancelRecoveryAlarm(appCtx)
                cancelRecoveryAlertNotification(appCtx)
                return false
            }

            if (isRunning) {
                container.logger.d(
                    FEATURE,
                    LAYER,
                    "BotGuardianService đang chạy ổn định — bỏ qua báo động phục hồi trùng lặp"
                )
                return true
            }

            val serviceIntent = Intent(appCtx, BotGuardianService::class.java).apply {
                action = ACTION_START_GUARDIAN
            }
            return try {
                ContextCompat.startForegroundService(appCtx, serviceIntent)
                container.logger.i(
                    FEATURE,
                    LAYER,
                    "Đã gửi yêu cầu khởi động lại BotGuardianService thành công"
                )
                true
            } catch (t: Throwable) {
                container.logger.w(
                    FEATURE,
                    LAYER,
                    "Android chặn khởi động Foreground Service từ nền — gửi thông báo chạm 1 lần để mở lại giám sát 24/7",
                    context = mapOf("sdk" to Build.VERSION.SDK_INT),
                    throwable = t
                )
                postRecoveryAlertNotification(
                    context = appCtx,
                    title = "⚠️ Giám sát nền 24/7 cần mở lại",
                    body = reasonVi
                )
                false
            }
        }

        /**
         * Posts a separate, high-visibility clickable alert notification ([ALERT_NOTIFICATION_ID])
         * that opens [MainActivity] so the user can immediately re-arm [BotGuardianService].
         */
        fun postRecoveryAlertNotification(context: Context, title: String, body: String) {
            val appCtx = context.applicationContext
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        logWarnSafe(
                            appCtx,
                            "Chưa có quyền POST_NOTIFICATIONS — không thể hiển thị cảnh báo phục hồi giám sát"
                        )
                        return
                    }
                }
                ensureAlertNotificationChannel(appCtx)
                val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                val openPendingIntent = PendingIntent.getActivity(
                    appCtx,
                    PI_REQ_ALERT_OPEN_APP,
                    openIntent,
                    piFlags
                )
                val alertNotification = NotificationCompat.Builder(appCtx, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setContentIntent(openPendingIntent)
                    .build()
                manager.notify(ALERT_NOTIFICATION_ID, alertNotification)
            } catch (t: Throwable) {
                logWarnSafe(appCtx, "Không thể hiển thị thông báo cảnh báo phục hồi giám sát", t)
            }
        }

        fun cancelRecoveryAlertNotification(context: Context) {
            val appCtx = context.applicationContext
            try {
                val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                manager.cancel(ALERT_NOTIFICATION_ID)
            } catch (t: Throwable) {
                logWarnSafe(appCtx, "Không thể gỡ thông báo cảnh báo phục hồi", t)
            }
        }

        fun scheduleRecoveryAlarm(
            context: Context,
            delayMs: Long = GuardianWatchdogPolicy.TIMEOUT_RECOVERY_DELAY_MS
        ) {
            val appCtx = context.applicationContext
            try {
                val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return
                val pendingIntent = buildRecoveryAlarmPendingIntent(appCtx)
                val triggerAtMs = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L)
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtMs,
                    pendingIntent
                )
            } catch (t: Throwable) {
                logWarnSafe(appCtx, "Không thể đặt lịch AlarmManager phục hồi giám sát", t)
            }
        }

        fun cancelRecoveryAlarm(context: Context) {
            val appCtx = context.applicationContext
            try {
                val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                    ?: return
                alarmManager.cancel(buildRecoveryAlarmPendingIntent(appCtx))
            } catch (t: Throwable) {
                logWarnSafe(appCtx, "Không thể hủy lịch AlarmManager phục hồi giám sát", t)
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            cancelRecoveryAlarm(appCtx)
            cancelRecoveryAlertNotification(appCtx)
            try {
                appCtx.stopService(Intent(appCtx, BotGuardianService::class.java))
            } catch (t: Throwable) {
                logWarnSafe(appCtx, "Không thể dừng BotGuardianService", t)
            }
        }

        private fun buildRecoveryAlarmPendingIntent(appCtx: Context): PendingIntent {
            val alarmIntent = Intent(appCtx, GuardianRecoveryAlarmReceiver::class.java).apply {
                action = ACTION_GUARDIAN_RECOVERY_ALARM
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(appCtx, PI_REQ_RECOVERY_ALARM, alarmIntent, piFlags)
        }

        private fun ensureAlertNotificationChannel(appCtx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Cảnh báo giám sát 24/7",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Cảnh báo khi Android tạm dừng dịch vụ nền hoặc cần chạm mở lại giám sát vị thế."
                enableVibration(true)
                setShowBadge(true)
            }
            manager.createNotificationChannel(channel)
        }

        private fun logWarnSafe(appCtx: Context, message: String, throwable: Throwable? = null) {
            val app = appCtx as? MyBotApplication
            try {
                val logger = app?.container?.logger
                if (logger != null) {
                    logger.w(FEATURE, LAYER, message, throwable = throwable)
                } else {
                    Log.w("QuantBot", "[$FEATURE][$LAYER] $message${throwable?.message?.let { ": $it" }.orEmpty()}")
                }
            } catch (inner: Throwable) {
                Log.w(
                    "QuantBot",
                    "[$FEATURE][$LAYER] $message (${throwable?.message ?: inner.message})"
                )
            }
        }
    }

    private data class GuardianTelemetry(
        val totalPositions: Int,
        val totalUnrealizedPnl: Double,
        val quoteCurrency: String,
        val autoBotEnabled: Boolean,
        val wsTag: String
    )

    @Volatile
    private var serviceScope: CoroutineScope? = null
    private var observerJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile
    private var networkRecoveryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val lockGuard = Any()
    private val isTerminating = AtomicBoolean(false)
    private val hasSeenInitialNetwork = AtomicBoolean(false)

    @Volatile
    private var serviceStartedAtMs: Long = 0L

    @Volatile
    private var watchdogTickCount: Long = 0L

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var lastWakeLockAcquireMs: Long = 0L

    @Volatile
    private var lastNetworkReconnectMs: Long = 0L

    @Volatile
    private var lastNotifiedPositions: Int = -1

    @Volatile
    private var lastNotifiedAutoOn: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceStartedAtMs = System.currentTimeMillis()
        val container = applicationContext.appContainer
        val errHandler = createSafeExceptionHandler(container.logger, FEATURE, LAYER)
        serviceScope = CoroutineScope(SupervisorJob() + container.dispatchers.io + errHandler)

        ensureNotificationChannel()
        ensureAlertNotificationChannel(this)
        if (promoteToForeground(buildNotification("Đang khởi động chế độ giám sát 24/7..."))) {
            isRunning = true
            acquireOrRenewWakeLock()
            acquireWifiLock()
            registerNetworkCallback()
            container.logger.i(FEATURE, LAYER, "BotGuardianService đã khởi động (Foreground dataSync)")
        } else {
            isRunning = false
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = applicationContext.appContainer
        if (intent?.action == ACTION_STOP_GUARDIAN) {
            container.logger.i(FEATURE, LAYER, "Người dùng bấm Tạm Dừng giám sát nền trên thông báo")
            container.settingsRepository.setGuardianKeepAliveEnabled(false)
            cancelRecoveryAlarm(this)
            cancelRecoveryAlertNotification(this)
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (!container.shouldKeepGuardianAlive()) {
            container.logger.i(FEATURE, LAYER, "Không có vị thế mở và AutoBot đang TẮT — dừng BotGuardianService để tiết kiệm pin")
            cancelRecoveryAlarm(this)
            cancelRecoveryAlertNotification(this)
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (serviceStartedAtMs <= 0L) {
            serviceStartedAtMs = System.currentTimeMillis()
        }
        if (!promoteToForeground(buildNotification(formatCurrentSummaryText()))) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isTerminating.set(false)
        isRunning = true
        cancelRecoveryAlarm(this)
        cancelRecoveryAlertNotification(this)
        acquireOrRenewWakeLock()
        acquireWifiLock()
        registerNetworkCallback()
        container.marketRepository.startRealtimeLoops()
        startTelemetryObserverIfNeeded()
        startHeartbeatWatchdogIfNeeded()
        return START_STICKY
    }

    /**
     * Mandatory Android 15/16 (API 35+) callback when `FOREGROUND_SERVICE_TYPE_DATA_SYNC` exhausts
     * its 6-hour rolling quota. Releases locks, schedules a recovery alarm, posts an actionable
     * Vietnamese alert notification, and calls [stopSelf] immediately to avoid `RemoteServiceException`.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        isTerminating.set(true)
        isRunning = false
        try {
            val container = applicationContext.appContainer
            container.logger.w(
                FEATURE,
                LAYER,
                "Android đạt giới hạn 6 giờ chạy nền dataSync (onTimeout) — dừng dịch vụ an toàn và lập lịch phục hồi",
                context = mapOf(
                    "startId" to startId,
                    "fgsType" to fgsType,
                    "sdk" to Build.VERSION.SDK_INT
                )
            )
            if (container.shouldKeepGuardianAlive()) {
                scheduleRecoveryAlarm(this, GuardianWatchdogPolicy.TIMEOUT_RECOVERY_DELAY_MS)
                postRecoveryAlertNotification(
                    context = this,
                    title = "⚠️ Giám sát 24/7 tạm dừng (Giới hạn 6 giờ Android)",
                    body = "Android đã đạt giới hạn 6 giờ chạy nền dataSync — chạm để mở lại giám sát 24/7. Lệnh SL/TP trên sàn vẫn hoạt động bình thường nếu có."
                )
            }
        } catch (t: Throwable) {
            Log.w("QuantBot", "[$FEATURE][$LAYER] Lỗi xử lý onTimeout(startId=$startId, fgsType=$fgsType): ${t.message}")
        } finally {
            watchdogJob?.cancel()
            watchdogJob = null
            observerJob?.cancel()
            observerJob = null
            networkRecoveryJob?.cancel()
            networkRecoveryJob = null
            unregisterNetworkCallback()
            releaseWifiLock()
            releaseWakeLock()
            stopSelf(startId)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val container = applicationContext.appContainer
        if (!container.shouldKeepGuardianAlive()) {
            cancelRecoveryAlarm(this)
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            isRunning = false
            stopSelf()
        } else {
            scheduleRecoveryAlarm(this, GuardianWatchdogPolicy.TIMEOUT_RECOVERY_DELAY_MS)
            container.logger.i(
                FEATURE,
                LAYER,
                "Người dùng vuốt ứng dụng khỏi Recents — BotGuardianService tiếp tục giám sát 24/7 và đặt lịch kiểm tra phục hồi an toàn"
            )
        }
    }

    override fun onDestroy() {
        isTerminating.set(true)
        isRunning = false
        watchdogJob?.cancel()
        watchdogJob = null
        observerJob?.cancel()
        observerJob = null
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        serviceScope?.cancel()
        serviceScope = null
        unregisterNetworkCallback()
        releaseWifiLock()
        releaseWakeLock()
        val container = applicationContext.appContainer
        if (!container.isUiInForeground && !container.shouldKeepGuardianAlive()) {
            container.marketRepository.stopRealtimeLoops()
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            container.logger.w(
                FEATURE,
                LAYER,
                "Lỗi khi gỡ notification foreground",
                throwable = t
            )
        }
        container.logger.i(FEATURE, LAYER, "BotGuardianService đã dừng sạch sẽ")
        super.onDestroy()
    }

    private fun startTelemetryObserverIfNeeded() {
        if (observerJob?.isActive == true) return
        val container = applicationContext.appContainer
        val scope = serviceScope ?: return

        observerJob = scope.launch {
            try {
                combine(
                    container.portfolioRepository.positions,
                    container.portfolioRepository.backgroundSessions,
                    container.portfolioRepository.accountSummary,
                    container.autoBotRepository.status,
                    container.marketRepository.livePrice
                ) { positions, bgSessions, account, autoStatus, livePrice ->
                    val totalPos = positions.size + bgSessions.sumOf { it.openPositionsCount }
                    val totalPnl = account.unrealizedPnl + bgSessions.sumOf { it.unrealizedPnlUsd }
                    val wsTag = when {
                        livePrice.wsConnected -> "LIVE"
                        livePrice.wsStatusText.isNotBlank() -> livePrice.wsStatusText.take(18)
                        else -> "SYNC"
                    }
                    GuardianTelemetry(
                        totalPositions = totalPos,
                        totalUnrealizedPnl = if (totalPnl.isFinite()) totalPnl else 0.0,
                        quoteCurrency = account.quoteCurrency.ifBlank { "USDT" },
                        autoBotEnabled = autoStatus.enabled,
                        wsTag = wsTag
                    )
                }.collect { telemetry ->
                    if (!container.shouldKeepGuardianAlive()) {
                        container.logger.i(
                            FEATURE,
                            LAYER,
                            "Hết vị thế mở và AutoBot TẮT — tự động dừng BotGuardianService"
                        )
                        cancelRecoveryAlarm(this@BotGuardianService)
                        cancelRecoveryAlertNotification(this@BotGuardianService)
                        isRunning = false
                        stopSelf()
                        return@collect
                    }

                    val now = System.currentTimeMillis()
                    if (GuardianWatchdogPolicy.shouldRenewWakeLock(now, lastWakeLockAcquireMs)) {
                        acquireOrRenewWakeLock()
                        acquireWifiLock()
                    }
                    val stateChanged = telemetry.totalPositions != lastNotifiedPositions ||
                        telemetry.autoBotEnabled != lastNotifiedAutoOn
                    if (stateChanged || (now - lastNotificationUpdateMs) >= NOTIFICATION_THROTTLE_MS) {
                        lastNotificationUpdateMs = now
                        lastNotifiedPositions = telemetry.totalPositions
                        lastNotifiedAutoOn = telemetry.autoBotEnabled
                        val content = formatTelemetryText(telemetry)
                        updateNotification(content)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                container.logger.w(FEATURE, LAYER, "Lỗi luồng quan sát BotGuardianService", throwable = t)
            }
        }
    }

    /**
     * Independent heartbeat watchdog coroutine that runs a fast initial health check after 60s and
     * then ticks every [GuardianWatchdogPolicy.HEARTBEAT_INTERVAL_MS] (4 min) even if all UI and
     * WebSocket streams are completely silent in Doze mode.
     */
    private fun startHeartbeatWatchdogIfNeeded() {
        if (watchdogJob?.isActive == true) return
        val container = applicationContext.appContainer
        val scope = serviceScope ?: return

        watchdogJob = scope.launch {
            var isFirstCheck = true
            while (isActive) {
                val delayMs = if (isFirstCheck) {
                    GuardianWatchdogPolicy.INITIAL_HEALTH_CHECK_DELAY_MS
                } else {
                    GuardianWatchdogPolicy.HEARTBEAT_INTERVAL_MS
                }
                isFirstCheck = false
                delay(delayMs)

                try {
                    if (!container.shouldKeepGuardianAlive()) {
                        container.logger.i(
                            FEATURE,
                            LAYER,
                            "Watchdog phát hiện hết vị thế mở và AutoBot TẮT — dừng BotGuardianService"
                        )
                        cancelRecoveryAlarm(this@BotGuardianService)
                        cancelRecoveryAlertNotification(this@BotGuardianService)
                        isRunning = false
                        stopSelf()
                        break
                    }

                    watchdogTickCount += 1L
                    val tick = watchdogTickCount
                    val now = System.currentTimeMillis()

                    // Always refresh WakeLock + WifiLock on each 4-min watchdog tick (well under 10-min lease)
                    acquireOrRenewWakeLock()
                    acquireWifiLock()

                    val livePrice = container.marketRepository.livePrice.value
                    val session = container.marketRepository.session.value
                    val lastTickMs = container.marketRepository.getLastRealtimeTickMs()
                    val isBinance = session.platform == TradingPlatform.BINANCE
                    val stale = GuardianWatchdogPolicy.isFeedStale(
                        nowMs = now,
                        lastTickMs = lastTickMs,
                        wsConnected = livePrice.wsConnected,
                        isBinancePlatform = isBinance,
                        serviceStartedAtMs = serviceStartedAtMs
                    )

                    if (stale) {
                        val staleAgeSec = if (lastTickMs > 0L) {
                            ((now - lastTickMs).coerceAtLeast(0L)) / 1000L
                        } else {
                            ((now - serviceStartedAtMs).coerceAtLeast(0L)) / 1000L
                        }
                        container.logger.w(
                            FEATURE,
                            LAYER,
                            "Watchdog phát hiện luồng giá bị treo/mất kết nối — kích hoạt tự nối lại WebSocket & đồng bộ phiên nền",
                            context = mapOf(
                                "tick" to tick,
                                "platform" to session.platform.id,
                                "wsConnected" to livePrice.wsConnected,
                                "staleAgeSec" to staleAgeSec
                            )
                        )
                        try {
                            container.marketRepository.forceReconnectRealtimeStreams()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            container.logger.w(
                                FEATURE,
                                LAYER,
                                "Watchdog lỗi forceReconnectRealtimeStreams",
                                throwable = t
                            )
                        }
                        try {
                            container.marketRepository.refreshNow(forceOhlcv = false)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            container.logger.w(
                                FEATURE,
                                LAYER,
                                "Watchdog lỗi refreshNow",
                                throwable = t
                            )
                        }
                        try {
                            container.portfolioRepository.monitorBackgroundSessionsPrices(emptyMap())
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            container.logger.w(
                                FEATURE,
                                LAYER,
                                "Watchdog lỗi monitorBackgroundSessionsPrices",
                                throwable = t
                            )
                        }
                    }

                    if (GuardianWatchdogPolicy.shouldRunSafetyTrailingSweep(tick)) {
                        try {
                            val moved = container.portfolioRepository.monitorBackgroundSessionsTrailingStops()
                            container.logger.d(
                                FEATURE,
                                LAYER,
                                "Watchdog hoàn tất quét an toàn Structure Trailing SL đa phiên",
                                context = mapOf("tick" to tick, "movedCount" to moved.size)
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            container.logger.w(
                                FEATURE,
                                LAYER,
                                "Watchdog lỗi monitorBackgroundSessionsTrailingStops",
                                throwable = t
                            )
                        }
                    }

                    val watchdogTag = if (stale) " • Đang phục hồi WS" else " • Watchdog OK"
                    lastNotificationUpdateMs = System.currentTimeMillis()
                    updateNotification(formatCurrentSummaryText() + watchdogTag)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Lỗi vòng lặp Heartbeat Watchdog",
                        throwable = t
                    )
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val container = applicationContext.appContainer
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            hasSeenInitialNetwork.set(false)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (hasSeenInitialNetwork.compareAndSet(false, true)) {
                        container.logger.d(
                            FEATURE,
                            LAYER,
                            "Đã ghi nhận kết nối mạng ban đầu cho BotGuardianService",
                            context = mapOf("network" to network.toString())
                        )
                        return
                    }
                    scheduleNetworkHandoffRecovery(network.toString())
                }

                override fun onLost(network: Network) {
                    // Ensure the next onAvailable always triggers reconnect even if onLost arrived first.
                    hasSeenInitialNetwork.set(true)
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Mất kết nối mạng hiện tại — chờ mạng mới để tự nối lại WebSocket",
                        context = mapOf("network" to network.toString())
                    )
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (t: Throwable) {
            networkCallback = null
            container.logger.w(
                FEATURE,
                LAYER,
                "Không thể đăng ký ConnectivityManager.NetworkCallback (tiếp tục chạy bằng Watchdog định kỳ)",
                throwable = t
            )
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback
        networkCallback = null
        if (cb != null) {
            try {
                val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return
                cm.unregisterNetworkCallback(cb)
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Lỗi hủy đăng ký ConnectivityManager.NetworkCallback",
                    throwable = t
                )
            }
        }
    }

    private fun scheduleNetworkHandoffRecovery(networkLabel: String) {
        if (isTerminating.get()) return
        val now = System.currentTimeMillis()
        if (!GuardianWatchdogPolicy.shouldTriggerNetworkReconnect(now, lastNetworkReconnectMs)) {
            return
        }
        lastNetworkReconnectMs = now
        val container = applicationContext.appContainer
        val scope = serviceScope ?: return

        networkRecoveryJob?.cancel()
        networkRecoveryJob = scope.launch {
            try {
                if (!container.shouldKeepGuardianAlive()) return@launch
                container.logger.i(
                    FEATURE,
                    LAYER,
                    "Phát hiện chuyển đổi/khôi phục mạng (Wi-Fi ↔ 4G/5G) — chờ 1.5s ổn định DNS rồi nối lại WebSocket",
                    context = mapOf("network" to networkLabel)
                )
                delay(GuardianWatchdogPolicy.NETWORK_RECONNECT_DEBOUNCE_MS)
                if (!container.shouldKeepGuardianAlive()) return@launch

                acquireOrRenewWakeLock()
                acquireWifiLock()

                try {
                    container.marketRepository.forceReconnectRealtimeStreams()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Lỗi forceReconnectRealtimeStreams sau khi đổi mạng",
                        throwable = t
                    )
                }
                try {
                    container.marketRepository.refreshNow(forceOhlcv = false)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Lỗi refreshNow sau khi đổi mạng",
                        throwable = t
                    )
                }
                try {
                    container.portfolioRepository.syncWalletAndLivePositions()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    container.logger.w(
                        FEATURE,
                        LAYER,
                        "Lỗi syncWalletAndLivePositions sau khi đổi mạng",
                        throwable = t
                    )
                }

                lastNotificationUpdateMs = System.currentTimeMillis()
                updateNotification(formatCurrentSummaryText())
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                container.logger.w(
                    FEATURE,
                    LAYER,
                    "Lỗi phục hồi luồng thời gian thực sau chuyển đổi mạng",
                    throwable = t
                )
            }
        }
    }

    private fun formatCurrentSummaryText(): String {
        val container = applicationContext.appContainer
        val positions = container.portfolioRepository.positions.value
        val bg = container.portfolioRepository.backgroundSessions.value
        val acc = container.portfolioRepository.accountSummary.value
        val autoOn = container.autoBotRepository.status.value.enabled
        val live = container.marketRepository.livePrice.value
        val telemetry = GuardianTelemetry(
            totalPositions = positions.size + bg.sumOf { it.openPositionsCount },
            totalUnrealizedPnl = acc.unrealizedPnl + bg.sumOf { it.unrealizedPnlUsd },
            quoteCurrency = acc.quoteCurrency.ifBlank { "USDT" },
            autoBotEnabled = autoOn,
            wsTag = if (live.wsConnected) "LIVE" else live.wsStatusText.ifBlank { "SYNC" }.take(18)
        )
        return formatTelemetryText(telemetry)
    }

    private fun formatTelemetryText(t: GuardianTelemetry): String {
        val pnlStr = "${PriceFormatter.formatUsdt(t.totalUnrealizedPnl, signed = true)} ${t.quoteCurrency}"
        val autoLabel = if (t.autoBotEnabled) "BẬT" else "TẮT"
        return "${t.totalPositions} vị thế mở • PnL $pnlStr • AutoBot: $autoLabel • ${t.wsTag}"
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Giám sát giao dịch 24/7",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Giữ kết nối WebSocket, Trailing SL và AutoBot ổn định khi chạy nền."
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPendingIntent = PendingIntent.getActivity(this, PI_REQ_OPEN_APP, openIntent, piFlags)

        val stopIntent = Intent(this, BotGuardianService::class.java).apply {
            action = ACTION_STOP_GUARDIAN
        }
        val stopPendingIntent = PendingIntent.getService(this, PI_REQ_STOP_GUARDIAN, stopIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("🛡️ Quant Terminal — Đang giám sát 24/7")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPendingIntent)
            .addAction(0, "⏹ Tạm Dừng", stopPendingIntent)
            .build()
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            applicationContext.appContainer.logger.e(
                FEATURE,
                LAYER,
                "Lỗi startForeground cho BotGuardianService",
                throwable = t
            )
            false
        }
    }

    private fun updateNotification(contentText: String) {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(contentText))
        } catch (t: Throwable) {
            applicationContext.appContainer.logger.w(
                FEATURE,
                LAYER,
                "Không cập nhật được notification BotGuardianService",
                throwable = t
            )
        }
    }

    private fun acquireOrRenewWakeLock() {
        synchronized(lockGuard) {
            if (isTerminating.get()) return
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                val existing = wakeLock
                if (existing == null) {
                    val created = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                        setReferenceCounted(false)
                    }
                    created.acquire(GuardianWatchdogPolicy.WAKELOCK_TIMEOUT_MS)
                    wakeLock = created
                } else {
                    existing.acquire(GuardianWatchdogPolicy.WAKELOCK_TIMEOUT_MS)
                }
                lastWakeLockAcquireMs = System.currentTimeMillis()
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Không thể cấp PARTIAL_WAKE_LOCK (tiếp tục chạy nền bình thường)",
                    throwable = t
                )
            }
        }
    }

    private fun releaseWakeLock() {
        val wl = synchronized(lockGuard) {
            val current = wakeLock
            wakeLock = null
            current
        }
        if (wl != null) {
            try {
                if (wl.isHeld) {
                    wl.release()
                }
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Lỗi giải phóng WakeLock",
                    throwable = t
                )
            }
        }
    }

    private fun acquireWifiLock() {
        synchronized(lockGuard) {
            if (isTerminating.get()) return
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val existing = wifiLock
                if (existing == null) {
                    val created = wm.createWifiLock(resolveWifiLockMode(), WIFILOCK_TAG).apply {
                        setReferenceCounted(false)
                    }
                    created.acquire()
                    wifiLock = created
                } else if (!existing.isHeld) {
                    existing.acquire()
                }
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Không thể cấp WifiLock (tiếp tục chạy nền bình thường)",
                    throwable = t
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveWifiLockMode(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }

    private fun releaseWifiLock() {
        val lock = synchronized(lockGuard) {
            val current = wifiLock
            wifiLock = null
            current
        }
        if (lock != null) {
            try {
                if (lock.isHeld) {
                    lock.release()
                }
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Lỗi giải phóng WifiLock",
                    throwable = t
                )
            }
        }
    }
}
