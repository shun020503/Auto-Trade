package com.example.mybot.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Tier 2 Android Foreground Service (`dataSync`) keeping real-time WebSocket / price monitoring,
 * Auto-BE, Structure Trailing SL, and AutoBot scanning alive while the app is backgrounded or
 * the screen is locked.
 *
 * Battery-conscious invariant: automatically stops itself when there are ZERO open positions
 * across all sessions AND AutoBot is OFF (or when the user pauses Guardian keep-alive).
 */
class BotGuardianService : Service() {

    companion object {
        const val CHANNEL_ID = "quant_bot_guardian_channel"
        const val NOTIFICATION_ID = 7001
        const val ACTION_START_GUARDIAN = "com.example.mybot.action.START_GUARDIAN"
        const val ACTION_STOP_GUARDIAN = "com.example.mybot.action.STOP_GUARDIAN"

        private const val FEATURE = "SERVICE"
        private const val LAYER = "GUARDIAN"
        private const val NOTIFICATION_THROTTLE_MS = 3_000L
        private const val WAKELOCK_TAG = "QuantTerminal:BotGuardianWakeLock"
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 8L * 60L * 1000L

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
                Log.w("QuantBot", "[SERVICE][GUARDIAN] AppContainer chưa sẵn sàng: ${t.message}")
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

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            try {
                appCtx.stopService(Intent(appCtx, BotGuardianService::class.java))
            } catch (t: Throwable) {
                val app = appCtx as? MyBotApplication
                try {
                    app?.container?.logger?.w(
                        FEATURE,
                        LAYER,
                        "Không thể dừng BotGuardianService",
                        throwable = t
                    )
                } catch (_: Throwable) {
                    Log.w("QuantBot", "[SERVICE][GUARDIAN] Không thể dừng BotGuardianService: ${t.message}")
                }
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

    private var serviceScope: CoroutineScope? = null
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var lastNotificationUpdateMs: Long = 0L

    @Volatile
    private var lastWakeLockAcquireMs: Long = 0L

    @Volatile
    private var lastNotifiedPositions: Int = -1

    @Volatile
    private var lastNotifiedAutoOn: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val container = applicationContext.appContainer
        val errHandler = createSafeExceptionHandler(container.logger, FEATURE, LAYER)
        serviceScope = CoroutineScope(SupervisorJob() + container.dispatchers.io + errHandler)

        ensureNotificationChannel()
        if (promoteToForeground(buildNotification("Đang khởi động chế độ giám sát 24/7..."))) {
            acquireOrRenewWakeLock()
            container.logger.i(FEATURE, LAYER, "BotGuardianService đã khởi động (Foreground dataSync)")
        } else {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val container = applicationContext.appContainer
        if (intent?.action == ACTION_STOP_GUARDIAN) {
            container.logger.i(FEATURE, LAYER, "Người dùng bấm Tạm Dừng giám sát nền trên thông báo")
            container.settingsRepository.setGuardianKeepAliveEnabled(false)
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            stopSelf()
            return START_NOT_STICKY
        }

        if (!container.shouldKeepGuardianAlive()) {
            container.logger.i(FEATURE, LAYER, "Không có vị thế mở và AutoBot đang TẮT — dừng BotGuardianService để tiết kiệm pin")
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            stopSelf()
            return START_NOT_STICKY
        }

        if (!promoteToForeground(buildNotification(formatCurrentSummaryText()))) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquireOrRenewWakeLock()
        container.marketRepository.startRealtimeLoops()
        startTelemetryObserverIfNeeded()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val container = applicationContext.appContainer
        if (!container.shouldKeepGuardianAlive()) {
            if (!container.isUiInForeground) {
                container.marketRepository.stopRealtimeLoops()
            }
            stopSelf()
        } else {
            container.logger.i(FEATURE, LAYER, "Người dùng vuốt ứng dụng khỏi Recents — BotGuardianService tiếp tục giám sát 24/7")
        }
    }

    override fun onDestroy() {
        observerJob?.cancel()
        observerJob = null
        serviceScope?.cancel()
        serviceScope = null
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
                        stopSelf()
                        return@collect
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastWakeLockAcquireMs >= WAKELOCK_RENEW_INTERVAL_MS) {
                        acquireOrRenewWakeLock()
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
        val openPendingIntent = PendingIntent.getActivity(this, 1001, openIntent, piFlags)

        val stopIntent = Intent(this, BotGuardianService::class.java).apply {
            action = ACTION_STOP_GUARDIAN
        }
        val stopPendingIntent = PendingIntent.getService(this, 1002, stopIntent, piFlags)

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
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val existing = wakeLock
            if (existing == null) {
                val created = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                }
                created.acquire(WAKELOCK_TIMEOUT_MS)
                wakeLock = created
            } else {
                existing.acquire(WAKELOCK_TIMEOUT_MS)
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

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null) {
            try {
                if (wl.isHeld) {
                    wl.release()
                }
            } catch (t: Throwable) {
                applicationContext.appContainer.logger.w(
                    FEATURE,
                    LAYER,
                    "Lỗi giải phóng WakeLock trong onDestroy",
                    throwable = t
                )
            }
        }
    }
}
