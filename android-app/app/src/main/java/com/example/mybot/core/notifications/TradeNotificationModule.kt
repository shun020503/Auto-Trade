package com.example.mybot.core.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.MainActivity
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot
import com.example.mybot.core.logging.AppLogger
import com.example.mybot.core.ui.UiExtensions
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Self-contained ApexQuant Trade Event Notification Center & Silent Background Keeper Module.
 *
 * Architectural goals:
 * - Zero continuous PnL / telemetry notification spam while still keeping background protection active.
 * - Fires actionable notifications ONLY on discrete trade lifecycle events:
 *   1. Order Opened ([TradeAlertType.ORDER_OPENED])
 *   2. Stop-Loss Moved ([TradeAlertType.SL_MOVED]) — Auto-BE, Trailing SL, manual SL adjustment
 *   3. Order Closed ([TradeAlertType.ORDER_CLOSED]) — TP hit, SL hit, manual close
 * - Full in-app configuration via [NotificationSettingsFragment] registered as a pluggable
 *   [FeatureEntry] ([NotificationFeatureEntry]) without polluting existing feature files.
 * - Pure-Kotlin [TradeNotificationPolicy], [InMemoryTradeNotificationStore], and
 *   [TradeNotificationController] execute directly on the JVM for deterministic unit testing.
 */

enum class TradeAlertType(val id: String) {
    ORDER_OPENED("ORDER_OPENED"),
    SL_MOVED("SL_MOVED"),
    ORDER_CLOSED("ORDER_CLOSED")
}

sealed interface TradeAlertEvent {
    val type: TradeAlertType
    val symbol: String
    val sideId: String
    val scopeLabel: String
    val timestampMs: Long
    val eventId: String

    data class OrderOpened(
        override val symbol: String,
        override val sideId: String,
        val amountText: String,
        val entryPrice: Double,
        val stopLoss: Double,
        val takeProfit: Double,
        val rrText: String,
        val sourceLabel: String,
        override val scopeLabel: String = "",
        override val timestampMs: Long = System.currentTimeMillis(),
        override val eventId: String = ""
    ) : TradeAlertEvent {
        override val type: TradeAlertType get() = TradeAlertType.ORDER_OPENED
    }

    data class StopLossMoved(
        override val symbol: String,
        override val sideId: String,
        val oldStopLoss: Double,
        val newStopLoss: Double,
        val stageLabel: String,
        val impactSummary: String,
        override val scopeLabel: String = "",
        override val timestampMs: Long = System.currentTimeMillis(),
        override val eventId: String = ""
    ) : TradeAlertEvent {
        override val type: TradeAlertType get() = TradeAlertType.SL_MOVED
    }

    data class OrderClosed(
        override val symbol: String,
        override val sideId: String,
        val exitPrice: Double,
        val pnlUsd: Double,
        val roePct: Double,
        val quoteCurrency: String,
        val reason: String,
        override val scopeLabel: String = "",
        override val timestampMs: Long = System.currentTimeMillis(),
        override val eventId: String = ""
    ) : TradeAlertEvent {
        override val type: TradeAlertType get() = TradeAlertType.ORDER_CLOSED
    }
}

data class NotificationPreferences(
    val masterEnabled: Boolean = true,
    val notifyOrderOpened: Boolean = true,
    val notifySlMoved: Boolean = true,
    val notifyOrderClosed: Boolean = true,
    val soundEnabled: Boolean = true,
    val vibrateEnabled: Boolean = true
)

data class FormattedTradeAlert(
    val title: String,
    val body: String,
    val channelId: String,
    val notificationId: Int,
    val type: TradeAlertType
)

/**
 * Pure-Kotlin notification policy & Vietnamese message formatter.
 * Executes with ZERO `android.*` runtime calls so JVM unit tests run deterministically.
 */
object TradeNotificationPolicy {

    const val SILENT_BG_CHANNEL_ID = "apexquant_bg_silent_keeper_v2"
    const val TRADE_ALERTS_SOUND_VIB_CHANNEL_ID = "apexquant_trade_events_sound_vib_v2"
    const val TRADE_ALERTS_SOUND_NOVIB_CHANNEL_ID = "apexquant_trade_events_sound_novib_v2"
    const val TRADE_ALERTS_QUIET_VIB_CHANNEL_ID = "apexquant_trade_events_quiet_vib_v2"
    const val TRADE_ALERTS_QUIET_NOVIB_CHANNEL_ID = "apexquant_trade_events_quiet_novib_v2"

    const val LEGACY_GUARDIAN_CHANNEL_ID = "quant_bot_guardian_channel"
    const val LEGACY_GUARDIAN_ALERT_CHANNEL_ID = "quant_bot_guardian_alert_channel"
    const val LEGACY_TRADE_ALERTS_SOUND_V1_CHANNEL_ID = "apexquant_trade_events_sound_v1"
    const val LEGACY_TRADE_ALERTS_QUIET_V1_CHANNEL_ID = "apexquant_trade_events_quiet_v1"

    const val DEDUP_WINDOW_MS = 3_000L

    internal const val ALERT_ID_BASE = 8_100
    internal const val ALERT_ID_RANGE = 90_000

    fun shouldNotify(prefs: NotificationPreferences, event: TradeAlertEvent): Boolean {
        if (!prefs.masterEnabled) return false
        return when (event) {
            is TradeAlertEvent.OrderOpened -> prefs.notifyOrderOpened
            is TradeAlertEvent.StopLossMoved -> prefs.notifySlMoved
            is TradeAlertEvent.OrderClosed -> prefs.notifyOrderClosed
        }
    }

    fun resolveChannelId(prefs: NotificationPreferences): String = when {
        prefs.soundEnabled && prefs.vibrateEnabled -> TRADE_ALERTS_SOUND_VIB_CHANNEL_ID
        prefs.soundEnabled && !prefs.vibrateEnabled -> TRADE_ALERTS_SOUND_NOVIB_CHANNEL_ID
        !prefs.soundEnabled && prefs.vibrateEnabled -> TRADE_ALERTS_QUIET_VIB_CHANNEL_ID
        else -> TRADE_ALERTS_QUIET_NOVIB_CHANNEL_ID
    }

    fun dedupKey(event: TradeAlertEvent): String {
        val scope = event.scopeLabel.trim().uppercase(Locale.US)
        val sym = event.symbol.trim().uppercase(Locale.US)
        val side = event.sideId.trim().uppercase(Locale.US)
        val eid = event.eventId.trim()
        val eidPart = if (eid.isNotEmpty()) "|#$eid" else ""
        return when (event) {
            is TradeAlertEvent.OrderOpened ->
                "OPEN|$scope|$sym|$side|${priceKey(event.entryPrice)}|${event.amountText.trim()}$eidPart"
            is TradeAlertEvent.StopLossMoved ->
                "SL|$scope|$sym|$side|${priceKey(event.oldStopLoss)}|${priceKey(event.newStopLoss)}$eidPart"
            is TradeAlertEvent.OrderClosed ->
                "CLOSE|$scope|$sym|$side|${priceKey(event.exitPrice)}|${event.reason.trim().uppercase(Locale.US)}$eidPart"
        }
    }

    fun formatAlert(
        event: TradeAlertEvent,
        prefs: NotificationPreferences = NotificationPreferences(),
        notificationIdOverride: Int? = null
    ): FormattedTradeAlert {
        val scopeTag = event.scopeLabel.trim().takeIf { it.isNotEmpty() }?.let { "[$it] " }.orEmpty()
        val sym = event.symbol.trim().ifBlank { "UNKNOWN" }
        val side = event.sideId.trim().uppercase(Locale.US).ifBlank { "LONG" }
        val channelId = resolveChannelId(prefs)
        val notifId = notificationIdOverride ?: run {
            val idSeed = "${dedupKey(event)}|${event.timestampMs / 1_000L}"
            ALERT_ID_BASE + ((idSeed.hashCode() and 0x7FFFFFFF) % ALERT_ID_RANGE)
        }

        return when (event) {
            is TradeAlertEvent.OrderOpened -> {
                val icon = if (side == "SHORT") "🔴" else "🟢"
                val entryStr = PriceFormatter.formatSmartPrice(event.entryPrice)
                val slStr = formatOptionalPrice(event.stopLoss)
                val tpStr = formatOptionalPrice(event.takeProfit)
                val amountPrefix = event.amountText.trim().takeIf { it.isNotEmpty() }?.let { "KL: $it • " }.orEmpty()
                val rrSuffix = event.rrText.trim().takeIf { it.isNotEmpty() }?.let { " • R:R $it" }.orEmpty()
                val sourceLine = event.sourceLabel.trim().takeIf { it.isNotEmpty() }?.let { "\nNguồn: $it" }.orEmpty()

                FormattedTradeAlert(
                    title = "$icon ${scopeTag}Vào lệnh $side $sym",
                    body = "${amountPrefix}Entry: $entryStr • SL: $slStr • TP: $tpStr$rrSuffix$sourceLine",
                    channelId = channelId,
                    notificationId = notifId,
                    type = TradeAlertType.ORDER_OPENED
                )
            }

            is TradeAlertEvent.StopLossMoved -> {
                val oldStr = formatOptionalPrice(event.oldStopLoss)
                val newStr = formatOptionalPrice(event.newStopLoss)
                val stagePart = event.stageLabel.trim().takeIf { it.isNotEmpty() }?.let { " [$it]" }.orEmpty()
                val impactLine = event.impactSummary.trim().takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()

                FormattedTradeAlert(
                    title = "🛡️ ${scopeTag}Dời SL $sym ($side)",
                    body = "SL: $oldStr → $newStr$stagePart$impactLine",
                    channelId = channelId,
                    notificationId = notifId,
                    type = TradeAlertType.SL_MOVED
                )
            }

            is TradeAlertEvent.OrderClosed -> {
                val safePnl = if (event.pnlUsd.isFinite()) event.pnlUsd else 0.0
                val safeRoe = if (event.roePct.isFinite()) event.roePct else 0.0
                val quote = event.quoteCurrency.trim().ifBlank { "USDT" }
                val icon = if (safePnl >= 0.0) "🏁" else "🔻"
                val exitStr = PriceFormatter.formatSmartPrice(event.exitPrice)
                val pnlStr = "${PriceFormatter.formatUsdt(safePnl, signed = true)} $quote"
                val roeSign = if (safeRoe > 0.0001) "+" else ""
                val roeStr = String.format(Locale.US, "%s%.2f%%", roeSign, safeRoe)
                val reasonLine = event.reason.trim().takeIf { it.isNotEmpty() }?.let { "\nLý do: $it" }.orEmpty()

                FormattedTradeAlert(
                    title = "$icon ${scopeTag}Đóng lệnh $side $sym",
                    body = "Giá đóng: $exitStr • PnL: $pnlStr ($roeStr)$reasonLine",
                    channelId = channelId,
                    notificationId = notifId,
                    type = TradeAlertType.ORDER_CLOSED
                )
            }
        }
    }

    private fun formatOptionalPrice(price: Double): String =
        if (price.isFinite() && price > 0.0) PriceFormatter.formatSmartPrice(price) else "Chưa đặt"

    private fun priceKey(price: Double): String =
        if (price.isFinite() && price > 0.0) PriceFormatter.formatSmartPrice(price) else "0"
}

interface TradeNotificationStore {
    fun load(): NotificationPreferences
    fun save(prefs: NotificationPreferences)
}

class InMemoryTradeNotificationStore(
    initial: NotificationPreferences = NotificationPreferences()
) : TradeNotificationStore {
    @Volatile
    private var current: NotificationPreferences = initial

    override fun load(): NotificationPreferences = current

    override fun save(prefs: NotificationPreferences) {
        current = prefs
    }
}

class SharedPreferencesTradeNotificationStore(
    context: Context,
    private val logger: AppLogger
) : TradeNotificationStore {

    companion object {
        private const val FEATURE = "NOTIFICATIONS"
        private const val LAYER = "STORE"
        private const val PREFS_NAME = "apexquant_trade_notification_prefs"
        private const val KEY_MASTER = "master_enabled"
        private const val KEY_ORDER_OPENED = "notify_order_opened"
        private const val KEY_SL_MOVED = "notify_sl_moved"
        private const val KEY_ORDER_CLOSED = "notify_order_closed"
        private const val KEY_SOUND = "sound_enabled"
        private const val KEY_VIBRATE = "vibrate_enabled"
    }

    private val appContext: Context = context.applicationContext ?: context

    override fun load(): NotificationPreferences {
        return try {
            val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            NotificationPreferences(
                masterEnabled = sp.getBoolean(KEY_MASTER, true),
                notifyOrderOpened = sp.getBoolean(KEY_ORDER_OPENED, true),
                notifySlMoved = sp.getBoolean(KEY_SL_MOVED, true),
                notifyOrderClosed = sp.getBoolean(KEY_ORDER_CLOSED, true),
                soundEnabled = sp.getBoolean(KEY_SOUND, true),
                vibrateEnabled = sp.getBoolean(KEY_VIBRATE, true)
            )
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Không đọc được cấu hình thông báo — dùng mặc định", throwable = t)
            NotificationPreferences()
        }
    }

    override fun save(prefs: NotificationPreferences) {
        try {
            val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            sp.edit {
                putBoolean(KEY_MASTER, prefs.masterEnabled)
                putBoolean(KEY_ORDER_OPENED, prefs.notifyOrderOpened)
                putBoolean(KEY_SL_MOVED, prefs.notifySlMoved)
                putBoolean(KEY_ORDER_CLOSED, prefs.notifyOrderClosed)
                putBoolean(KEY_SOUND, prefs.soundEnabled)
                putBoolean(KEY_VIBRATE, prefs.vibrateEnabled)
            }
        } catch (t: Throwable) {
            logger.w(FEATURE, LAYER, "Không lưu được cấu hình thông báo", throwable = t)
        }
    }
}

interface TradeAlertDispatcher {
    fun dispatch(alert: FormattedTradeAlert, prefs: NotificationPreferences): Boolean
}

class NoOpTradeAlertDispatcher(
    private val logger: AppLogger
) : TradeAlertDispatcher {
    override fun dispatch(alert: FormattedTradeAlert, prefs: NotificationPreferences): Boolean {
        logger.d(
            "NOTIFICATIONS",
            "NOOP_DISPATCH",
            "Bỏ qua gửi notification Android trong môi trường JVM/headless",
            context = mapOf("type" to alert.type.id, "channel" to alert.channelId)
        )
        return false
    }
}

class AndroidTradeNotificationDispatcher(
    context: Context,
    private val logger: AppLogger
) : TradeAlertDispatcher {

    companion object {
        private const val FEATURE = "NOTIFICATIONS"
        private const val LAYER = "DISPATCHER"
        private const val PI_REQ_OPEN_BASE = 24_000
        private val VIBRATION_PATTERN = longArrayOf(0L, 180L, 90L, 180L)
    }

    private val appContext: Context = context.applicationContext ?: context

    init {
        TradeNotificationModule.deleteLegacyNoisyChannels(appContext, logger)
        TradeNotificationModule.ensureAllChannels(appContext, logger)
    }

    override fun dispatch(alert: FormattedTradeAlert, prefs: NotificationPreferences): Boolean {
        return try {
            if (!TradeNotificationModule.hasNotificationPermission(appContext)) {
                logger.w(
                    FEATURE,
                    LAYER,
                    "Chưa được cấp quyền POST_NOTIFICATIONS — không thể hiển thị thông báo sự kiện lệnh",
                    context = mapOf("type" to alert.type.id)
                )
                return false
            }

            TradeNotificationModule.ensureTradeAlertChannels(appContext, logger)
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return false

            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val openPendingIntent = PendingIntent.getActivity(
                appContext,
                PI_REQ_OPEN_BASE + (alert.notificationId and 0x3FFF),
                openIntent,
                piFlags
            )

            val builder = NotificationCompat.Builder(appContext, alert.channelId)
                .setSmallIcon(R.drawable.ic_stat_apexquant)
                .setColor(ContextCompat.getColor(appContext, R.color.binance_gold))
                .setContentTitle(alert.title)
                .setContentText(alert.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(alert.body))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(openPendingIntent)
                .setPriority(
                    when {
                        prefs.soundEnabled -> NotificationCompat.PRIORITY_HIGH
                        prefs.vibrateEnabled -> NotificationCompat.PRIORITY_DEFAULT
                        else -> NotificationCompat.PRIORITY_LOW
                    }
                )

            if (prefs.soundEnabled) {
                val defaultSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                if (defaultSound != null) {
                    builder.setSound(defaultSound)
                }
                if (prefs.vibrateEnabled) {
                    builder.setVibrate(VIBRATION_PATTERN)
                } else {
                    builder.setVibrate(longArrayOf(0L))
                }
            } else {
                builder.setSound(null)
                if (prefs.vibrateEnabled) {
                    builder.setVibrate(VIBRATION_PATTERN)
                } else {
                    builder.setSilent(true)
                    builder.setVibrate(longArrayOf(0L))
                }
            }

            manager.notify(alert.notificationId, builder.build())
            true
        } catch (t: Throwable) {
            logger.w(
                FEATURE,
                LAYER,
                "Lỗi khi gửi thông báo sự kiện lệnh",
                context = mapOf("type" to alert.type.id, "channel" to alert.channelId),
                throwable = t
            )
            false
        }
    }
}

class TradeNotificationController(
    private val store: TradeNotificationStore,
    private val dispatcher: TradeAlertDispatcher,
    private val logger: AppLogger,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        private const val FEATURE = "NOTIFICATIONS"
        private const val LAYER = "CONTROLLER"
        private const val MAX_DEDUP_CACHE_SIZE = 64
    }

    private val prefsLock = Any()
    private val dedupLock = Any()
    private val recentDispatchByKey = LinkedHashMap<String, Long>()
    private val alertSequence = AtomicInteger(0)

    private val _preferences = MutableStateFlow(store.load())
    val preferences: StateFlow<NotificationPreferences> = _preferences.asStateFlow()

    internal fun dedupCacheSizeForTest(): Int = synchronized(dedupLock) { recentDispatchByKey.size }

    private fun nextNotificationId(): Int {
        val seq = alertSequence.getAndIncrement() and 0x7FFFFFFF
        return TradeNotificationPolicy.ALERT_ID_BASE + (seq % TradeNotificationPolicy.ALERT_ID_RANGE)
    }

    fun updatePreferences(transform: (NotificationPreferences) -> NotificationPreferences) {
        val updated = synchronized(prefsLock) {
            val next = transform(_preferences.value)
            _preferences.value = next
            store.save(next)
            next
        }
        logger.i(
            FEATURE,
            LAYER,
            "Đã cập nhật cấu hình thông báo sự kiện lệnh",
            context = mapOf(
                "master" to updated.masterEnabled,
                "open" to updated.notifyOrderOpened,
                "sl" to updated.notifySlMoved,
                "close" to updated.notifyOrderClosed,
                "sound" to updated.soundEnabled,
                "vibrate" to updated.vibrateEnabled
            )
        )
    }

    fun onTradeEvent(event: TradeAlertEvent): Boolean {
        val prefs = _preferences.value
        if (!TradeNotificationPolicy.shouldNotify(prefs, event)) {
            return false
        }

        val key = TradeNotificationPolicy.dedupKey(event)
        val now = if (event.timestampMs > 0L) event.timestampMs else clockMs()
        val accepted = synchronized(dedupLock) {
            if (recentDispatchByKey.size >= MAX_DEDUP_CACHE_SIZE) {
                val expiry = now - (TradeNotificationPolicy.DEDUP_WINDOW_MS * 4L)
                val futureCutoff = now + TradeNotificationPolicy.DEDUP_WINDOW_MS
                val it = recentDispatchByKey.entries.iterator()
                while (it.hasNext()) {
                    val ts = it.next().value
                    if (ts < expiry || ts > futureCutoff) {
                        it.remove()
                    }
                }
            }
            val prev = recentDispatchByKey[key]
            if (prev != null && (now - prev) in 0L until TradeNotificationPolicy.DEDUP_WINDOW_MS) {
                false
            } else {
                // Refresh FIFO order and strictly bound cache size to MAX_DEDUP_CACHE_SIZE
                recentDispatchByKey.remove(key)
                while (recentDispatchByKey.size >= MAX_DEDUP_CACHE_SIZE) {
                    val oldest = recentDispatchByKey.entries.iterator()
                    if (oldest.hasNext()) {
                        oldest.next()
                        oldest.remove()
                    } else {
                        break
                    }
                }
                recentDispatchByKey[key] = now
                true
            }
        }
        if (!accepted) {
            logger.d(
                FEATURE,
                LAYER,
                "Chống trùng lặp thông báo trong cửa sổ 3 giây",
                context = mapOf("type" to event.type.id, "symbol" to event.symbol)
            )
            return false
        }

        val formatted = TradeNotificationPolicy.formatAlert(
            event = event,
            prefs = prefs,
            notificationIdOverride = nextNotificationId()
        )
        val dispatched = dispatcher.dispatch(formatted, prefs)
        if (!dispatched) {
            synchronized(dedupLock) {
                if (recentDispatchByKey[key] == now) {
                    recentDispatchByKey.remove(key)
                }
            }
        } else {
            logger.d(
                FEATURE,
                LAYER,
                "Đã gửi thông báo sự kiện lệnh: ${formatted.title}",
                context = mapOf("type" to formatted.type.id, "channel" to formatted.channelId)
            )
        }
        return dispatched
    }

    fun sendTestAlert(): Boolean {
        val prefs = _preferences.value
        val now = clockMs()
        val testEvent: TradeAlertEvent = when {
            prefs.notifyOrderOpened -> TradeAlertEvent.OrderOpened(
                symbol = "BTC/USDT",
                sideId = "LONG",
                amountText = "0.025 BTC",
                entryPrice = 68_500.0,
                stopLoss = 67_200.0,
                takeProfit = 71_750.0,
                rrText = "1:2.50",
                sourceLabel = "Kiểm tra thông báo ApexQuant",
                scopeLabel = "TEST",
                timestampMs = now
            )
            prefs.notifySlMoved -> TradeAlertEvent.StopLossMoved(
                symbol = "BTC/USDT",
                sideId = "LONG",
                oldStopLoss = 67_200.0,
                newStopLoss = 68_500.0,
                stageLabel = "Auto-BE Hòa Vốn",
                impactSummary = "🔒 Đã dời SL về hòa vốn (Thông báo thử nghiệm ApexQuant)",
                scopeLabel = "TEST",
                timestampMs = now
            )
            prefs.notifyOrderClosed -> TradeAlertEvent.OrderClosed(
                symbol = "BTC/USDT",
                sideId = "LONG",
                exitPrice = 71_750.0,
                pnlUsd = 81.25,
                roePct = 23.72,
                quoteCurrency = "USDT",
                reason = "Chạm Take-Profit (Thông báo thử nghiệm)",
                scopeLabel = "TEST",
                timestampMs = now
            )
            else -> return false
        }
        if (!TradeNotificationPolicy.shouldNotify(prefs, testEvent)) {
            return false
        }
        val formatted = TradeNotificationPolicy.formatAlert(
            event = testEvent,
            prefs = prefs,
            notificationIdOverride = nextNotificationId()
        )
        return dispatcher.dispatch(formatted, prefs)
    }
}

/**
 * Factory & Android NotificationChannel lifecycle helper for the standalone Notification module.
 */
object TradeNotificationModule {
    const val SILENT_BG_CHANNEL_ID = TradeNotificationPolicy.SILENT_BG_CHANNEL_ID

    private const val FEATURE = "NOTIFICATIONS"
    private const val LAYER = "MODULE"
    private val VIBRATION_PATTERN = longArrayOf(0L, 180L, 90L, 180L)

    fun createController(appContext: Context?, logger: AppLogger): TradeNotificationController {
        val safeCtx = appContext?.applicationContext ?: appContext
        return if (safeCtx != null) {
            deleteLegacyNoisyChannels(safeCtx, logger)
            ensureAllChannels(safeCtx, logger)
            TradeNotificationController(
                store = SharedPreferencesTradeNotificationStore(safeCtx, logger),
                dispatcher = AndroidTradeNotificationDispatcher(safeCtx, logger),
                logger = logger
            )
        } else {
            TradeNotificationController(
                store = InMemoryTradeNotificationStore(),
                dispatcher = NoOpTradeAlertDispatcher(logger),
                logger = logger
            )
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return try {
            NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
        } catch (t: Throwable) {
            true
        }
    }

    fun deleteLegacyNoisyChannels(context: Context, logger: AppLogger? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val appCtx = context.applicationContext ?: context
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            manager.deleteNotificationChannel(TradeNotificationPolicy.LEGACY_GUARDIAN_CHANNEL_ID)
            manager.deleteNotificationChannel(TradeNotificationPolicy.LEGACY_GUARDIAN_ALERT_CHANNEL_ID)
            manager.deleteNotificationChannel(TradeNotificationPolicy.LEGACY_TRADE_ALERTS_SOUND_V1_CHANNEL_ID)
            manager.deleteNotificationChannel(TradeNotificationPolicy.LEGACY_TRADE_ALERTS_QUIET_V1_CHANNEL_ID)
        } catch (t: Throwable) {
            logger?.w(FEATURE, LAYER, "Không thể xóa kênh thông báo cũ", throwable = t)
        }
    }

    fun ensureSilentBackgroundChannel(context: Context, logger: AppLogger? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val appCtx = context.applicationContext ?: context
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                SILENT_BG_CHANNEL_ID,
                "Dịch vụ chạy nền im lặng",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Giữ bot bảo vệ SL/TP & Trailing SL chạy ngầm 24/7 không spam. Bạn có thể tắt/ẩn kênh này trong cài đặt Android mà vẫn nhận đủ thông báo lệnh."
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            manager.createNotificationChannel(channel)
        } catch (t: Throwable) {
            logger?.w(FEATURE, LAYER, "Không tạo được kênh chạy nền im lặng", throwable = t)
        }
    }

    fun ensureTradeAlertChannels(context: Context, logger: AppLogger? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val appCtx = context.applicationContext ?: context
            val manager = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val soundVibChannel = NotificationChannel(
                TradeNotificationPolicy.TRADE_ALERTS_SOUND_VIB_CHANNEL_ID,
                "Thông báo sự kiện lệnh (Âm thanh + Rung)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo ngay kèm âm thanh & rung khi có lệnh vào, dời Stop-Loss hoặc cắt/đóng lệnh."
                setSound(soundUri, audioAttrs)
                enableVibration(true)
                vibrationPattern = VIBRATION_PATTERN
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            val soundNoVibChannel = NotificationChannel(
                TradeNotificationPolicy.TRADE_ALERTS_SOUND_NOVIB_CHANNEL_ID,
                "Thông báo sự kiện lệnh (Âm thanh, không rung)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Thông báo ngay kèm âm thanh (không rung) khi có lệnh vào, dời Stop-Loss hoặc cắt/đóng lệnh."
                setSound(soundUri, audioAttrs)
                enableVibration(false)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            val quietVibChannel = NotificationChannel(
                TradeNotificationPolicy.TRADE_ALERTS_QUIET_VIB_CHANNEL_ID,
                "Thông báo sự kiện lệnh (Chỉ rung)",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Thông báo sự kiện lệnh không phát âm thanh, chỉ rung nhẹ."
                setSound(null, null)
                enableVibration(true)
                vibrationPattern = VIBRATION_PATTERN
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            val quietNoVibChannel = NotificationChannel(
                TradeNotificationPolicy.TRADE_ALERTS_QUIET_NOVIB_CHANNEL_ID,
                "Thông báo sự kiện lệnh (Im lặng hoàn toàn)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Thông báo sự kiện lệnh im lặng hoàn toàn (không âm thanh, không rung)."
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            manager.createNotificationChannel(soundVibChannel)
            manager.createNotificationChannel(soundNoVibChannel)
            manager.createNotificationChannel(quietVibChannel)
            manager.createNotificationChannel(quietNoVibChannel)
        } catch (t: Throwable) {
            logger?.w(FEATURE, LAYER, "Không tạo được kênh thông báo sự kiện lệnh", throwable = t)
        }
    }

    fun ensureAllChannels(context: Context, logger: AppLogger? = null) {
        ensureSilentBackgroundChannel(context, logger)
        ensureTradeAlertChannels(context, logger)
    }
}

/**
 * Standalone programmatic Material 3 Binance-Pro Notification Configuration screen.
 * Allows traders to configure exactly which trade events trigger notifications right inside the app,
 * test alerts immediately, and optionally customize/hide the silent OS background channel.
 */
class NotificationSettingsFragment : Fragment() {

    private class UiRefs(
        val tvPermissionBanner: TextView,
        val masterRow: View,
        val swMaster: MaterialSwitch,
        val swOrderOpened: MaterialSwitch,
        val swSlMoved: MaterialSwitch,
        val swOrderClosed: MaterialSwitch,
        val swSound: MaterialSwitch,
        val swVibrate: MaterialSwitch,
        val subEventContainers: List<View>,
        val btnSendTest: MaterialButton,
        val btnSystemBgChannel: MaterialButton
    )

    private var views: UiRefs? = null
    private var isBindingState: Boolean = false
    private var pendingTestAfterPermission: Boolean = false
    private var hasRequestedPermissionOnce: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionBanner()
        val rootView = view ?: return@registerForActivityResult
        if (granted) {
            if (pendingTestAfterPermission) {
                pendingTestAfterPermission = false
                triggerTestAlert(rootView)
            } else {
                UiExtensions.showQuantSnackbar(
                    rootView = rootView,
                    message = "✅ Đã cấp quyền thông báo cho ApexQuant!",
                    isError = false
                )
            }
        } else {
            pendingTestAfterPermission = false
            UiExtensions.showQuantSnackbar(
                rootView = rootView,
                message = "⚠️ Chưa cấp quyền thông báo Android — chạm nút bên dưới để mở cài đặt hệ thống.",
                isError = true
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val colorBgRoot = ContextCompat.getColor(ctx, R.color.bg_root)
        val colorBgCard = ContextCompat.getColor(ctx, R.color.bg_card)
        val colorBgCardElevated = ContextCompat.getColor(ctx, R.color.bg_card_elevated)
        val colorBorderSubtle = ContextCompat.getColor(ctx, R.color.border_subtle)
        val colorBorderHighlight = ContextCompat.getColor(ctx, R.color.border_highlight)
        val colorGold = ContextCompat.getColor(ctx, R.color.binance_gold)
        val colorGoldDim = ContextCompat.getColor(ctx, R.color.binance_gold_dim)
        val colorBull = ContextCompat.getColor(ctx, R.color.bull_green)
        val colorBullBg = ContextCompat.getColor(ctx, R.color.bull_green_bg)
        val colorBear = ContextCompat.getColor(ctx, R.color.bear_red)
        val colorBearBg = ContextCompat.getColor(ctx, R.color.bear_red_bg)
        val colorTextPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val colorTextSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        val colorTextMuted = ContextCompat.getColor(ctx, R.color.text_muted)
        val colorTextOnGold = ContextCompat.getColor(ctx, R.color.text_on_gold)

        fun createCardDrawable(fill: Int = colorBgCard, stroke: Int = colorBorderSubtle): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12f).toFloat()
                setColor(fill)
                setStroke(dp(1f), stroke)
            }

        val switchStates = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        val thumbTint = ColorStateList(switchStates, intArrayOf(colorGold, colorTextMuted))
        val trackTint = ColorStateList(switchStates, intArrayOf(colorGoldDim, colorBgCardElevated))

        fun buildCardContainer(): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardDrawable()
            setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
        }

        fun buildSectionHeader(text: String, color: Int = colorGold): TextView = TextView(ctx).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.04f
        }

        fun buildDivider(): View = View(ctx).apply {
            setBackgroundColor(colorBorderSubtle)
        }

        fun buildToggleRow(
            title: String,
            subtitle: String,
            titleColor: Int = colorTextPrimary
        ): Pair<LinearLayout, MaterialSwitch> {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52f)
                setPadding(0, dp(6f), 0, dp(6f))
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            val tvTitle = TextView(ctx).apply {
                text = title
                setTextColor(titleColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
            }
            val tvSub = TextView(ctx).apply {
                text = subtitle
                setTextColor(colorTextMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(0f, 1.2f)
            }
            textCol.addView(
                tvTitle,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            textCol.addView(
                tvSub,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2f)
                }
            )
            val sw = MaterialSwitch(ctx).apply {
                thumbTintList = thumbTint
                trackTintList = trackTint
                isSaveEnabled = false
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10f)
            })
            row.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            row.setOnClickListener {
                if (sw.isEnabled) {
                    sw.isChecked = !sw.isChecked
                }
            }
            return row to sw
        }

        val rootScroll = ScrollView(ctx).apply {
            setBackgroundColor(colorBgRoot)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }

        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(24f))
        }

        // Permission / OS notification status banner (shown whenever notifications are denied or muted in Android)
        val tvPermissionBanner = TextView(ctx).apply {
            text = "⚠️ Thông báo Android đang tắt hoặc chưa cấp quyền. Chạm vào đây để mở quyền nhận thông báo sự kiện lệnh."
            setTextColor(colorBear)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.25f)
            background = createCardDrawable(fill = colorBearBg, stroke = colorBear)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener { bannerView ->
                requestOrOpenNotificationSettings(bannerView)
            }
        }
        content.addView(
            tvPermissionBanner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12f)
            }
        )

        // Card 1: Master Switch
        val masterCard = buildCardContainer()
        val (masterRow, swMaster) = buildToggleRow(
            title = "🔔 Bật Thông Báo Sự Kiện Lệnh",
            subtitle = "Công tắc tổng điều khiển toàn bộ thông báo giao dịch trong ứng dụng",
            titleColor = colorGold
        )
        masterCard.addView(
            masterRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        content.addView(
            masterCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Card 2: Discrete Trade Events
        val eventsCard = buildCardContainer()
        eventsCard.addView(
            buildSectionHeader("SỰ KIỆN LỆNH ĐƯỢC PHÉP BÁO"),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        )
        val (openRow, swOrderOpened) = buildToggleRow(
            title = "📥 Thông báo khi VÀO lệnh",
            subtitle = "AutoBot & Đánh tay — hiển thị Entry, SL/TP và tỷ lệ R:R"
        )
        val (slRow, swSlMoved) = buildToggleRow(
            title = "🛡️ Thông báo khi DỜI Stop-Loss",
            subtitle = "Auto-BE hòa vốn, Trailing SL cấu trúc và sửa SL thủ công"
        )
        val (closeRow, swOrderClosed) = buildToggleRow(
            title = "🏁 Thông báo khi CẮT / ĐÓNG lệnh",
            subtitle = "Chạm TP, chạm SL hoặc đóng tay — hiển thị giá đóng, PnL & ROE"
        )
        eventsCard.addView(openRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        eventsCard.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            topMargin = dp(4f)
            bottomMargin = dp(4f)
        })
        eventsCard.addView(slRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        eventsCard.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            topMargin = dp(4f)
            bottomMargin = dp(4f)
        })
        eventsCard.addView(closeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(
            eventsCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        // Card 3: Sound & Vibration
        val feedbackCard = buildCardContainer()
        feedbackCard.addView(
            buildSectionHeader("ÂM THANH & RUNG"),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        )
        val (soundRow, swSound) = buildToggleRow(
            title = "🔊 Âm thanh cảnh báo",
            subtitle = "Phát âm thanh khi có thông báo lệnh (tắt để chuyển sang kênh im lặng)"
        )
        val (vibrateRow, swVibrate) = buildToggleRow(
            title = "📳 Rung khi có thông báo",
            subtitle = "Rung nhẹ mỗi khi xuất hiện thông báo sự kiện lệnh"
        )
        feedbackCard.addView(soundRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        feedbackCard.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            topMargin = dp(4f)
            bottomMargin = dp(4f)
        })
        feedbackCard.addView(vibrateRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(
            feedbackCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        // Card 4: Silent Background Keeper Info Box
        val infoBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardDrawable(fill = colorBullBg, stroke = colorBull)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }
        val tvInfoTitle = TextView(ctx).apply {
            text = "🛡️ Chế độ chạy ngầm im lặng 24/7"
            setTextColor(colorBull)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val tvInfoBody = TextView(ctx).apply {
            text = "Chế độ chạy ngầm im lặng: Đã tắt hoàn toàn thông báo cập nhật PnL liên tục. Bot vẫn chạy ngầm 24/7 bảo vệ SL/TP & Trailing SL và CHỈ gửi thông báo khi phát sinh các sự kiện lệnh bạn bật ở trên."
            setTextColor(colorTextSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            setLineSpacing(0f, 1.3f)
        }
        infoBox.addView(tvInfoTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        infoBox.addView(
            tvInfoBody,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6f)
            }
        )
        content.addView(
            infoBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        // Action Buttons
        val btnSendTest = MaterialButton(ctx).apply {
            text = "🔔 Gửi Thông Báo Thử Nghiệm"
            isAllCaps = false
            setTextColor(colorTextOnGold)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            backgroundTintList = ColorStateList.valueOf(colorGold)
            cornerRadius = dp(10f)
            minimumHeight = dp(48f)
        }
        content.addView(
            btnSendTest,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16f)
            }
        )

        val btnSystemBgChannel = MaterialButton(ctx).apply {
            text = "🔕 Tùy Chỉnh / Ẩn Kênh Dịch Vụ Nền Android"
            isAllCaps = false
            setTextColor(colorTextPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            backgroundTintList = ColorStateList.valueOf(colorBgCardElevated)
            strokeColor = ColorStateList.valueOf(colorBorderHighlight)
            strokeWidth = dp(1f)
            cornerRadius = dp(10f)
            minimumHeight = dp(48f)
        }
        content.addView(
            btnSystemBgChannel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
        )

        rootScroll.addView(
            content,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        views = UiRefs(
            tvPermissionBanner = tvPermissionBanner,
            masterRow = masterRow,
            swMaster = swMaster,
            swOrderOpened = swOrderOpened,
            swSlMoved = swSlMoved,
            swOrderClosed = swOrderClosed,
            swSound = swSound,
            swVibrate = swVibrate,
            subEventContainers = listOf(openRow, slRow, closeRow, soundRow, vibrateRow),
            btnSendTest = btnSendTest,
            btnSystemBgChannel = btnSystemBgChannel
        )

        return rootScroll
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ui = views ?: return
        val controller = requireContext().appContainer.tradeNotificationController

        ui.swMaster.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(masterEnabled = checked) }
            if (checked && !TradeNotificationModule.hasNotificationPermission(requireContext())) {
                requestOrOpenNotificationSettings(view)
            }
        }
        ui.swOrderOpened.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(notifyOrderOpened = checked) }
        }
        ui.swSlMoved.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(notifySlMoved = checked) }
        }
        ui.swOrderClosed.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(notifyOrderClosed = checked) }
        }
        ui.swSound.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(soundEnabled = checked) }
        }
        ui.swVibrate.setOnCheckedChangeListener { _, checked ->
            if (isBindingState) return@setOnCheckedChangeListener
            controller.updatePreferences { it.copy(vibrateEnabled = checked) }
        }

        ui.btnSendTest.setOnClickListener {
            val ctx = requireContext()
            if (!TradeNotificationModule.hasNotificationPermission(ctx)) {
                val canAskRuntime = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                    (!hasRequestedPermissionOnce || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
                if (canAskRuntime) {
                    pendingTestAfterPermission = true
                    hasRequestedPermissionOnce = true
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openAppNotificationSettings(view)
                }
                return@setOnClickListener
            }
            triggerTestAlert(view)
        }

        ui.btnSystemBgChannel.setOnClickListener {
            openSilentBackgroundChannelSettings(view)
        }

        updatePermissionBanner()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.preferences.collect { prefs ->
                    renderPreferences(prefs)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
    }

    override fun onDestroyView() {
        views?.let { ui ->
            ui.swMaster.setOnCheckedChangeListener(null)
            ui.swOrderOpened.setOnCheckedChangeListener(null)
            ui.swSlMoved.setOnCheckedChangeListener(null)
            ui.swOrderClosed.setOnCheckedChangeListener(null)
            ui.swSound.setOnCheckedChangeListener(null)
            ui.swVibrate.setOnCheckedChangeListener(null)
            ui.tvPermissionBanner.setOnClickListener(null)
            ui.masterRow.setOnClickListener(null)
            ui.subEventContainers.forEach { it.setOnClickListener(null) }
            ui.btnSendTest.setOnClickListener(null)
            ui.btnSystemBgChannel.setOnClickListener(null)
        }
        views = null
        super.onDestroyView()
    }

    private fun renderPreferences(prefs: NotificationPreferences) {
        val ui = views ?: return
        isBindingState = true
        try {
            if (ui.swMaster.isChecked != prefs.masterEnabled) ui.swMaster.isChecked = prefs.masterEnabled
            if (ui.swOrderOpened.isChecked != prefs.notifyOrderOpened) ui.swOrderOpened.isChecked = prefs.notifyOrderOpened
            if (ui.swSlMoved.isChecked != prefs.notifySlMoved) ui.swSlMoved.isChecked = prefs.notifySlMoved
            if (ui.swOrderClosed.isChecked != prefs.notifyOrderClosed) ui.swOrderClosed.isChecked = prefs.notifyOrderClosed
            if (ui.swSound.isChecked != prefs.soundEnabled) ui.swSound.isChecked = prefs.soundEnabled
            if (ui.swVibrate.isChecked != prefs.vibrateEnabled) ui.swVibrate.isChecked = prefs.vibrateEnabled

            val subEnabled = prefs.masterEnabled
            val subAlpha = if (subEnabled) 1.0f else 0.45f
            ui.swOrderOpened.isEnabled = subEnabled
            ui.swSlMoved.isEnabled = subEnabled
            ui.swOrderClosed.isEnabled = subEnabled
            ui.swSound.isEnabled = subEnabled
            ui.swVibrate.isEnabled = subEnabled
            ui.subEventContainers.forEach { row ->
                row.alpha = subAlpha
                row.isEnabled = subEnabled
                row.isClickable = subEnabled
            }
        } finally {
            isBindingState = false
        }
    }

    private fun requestOrOpenNotificationSettings(anchorRoot: View) {
        val ctx = context ?: return
        val needsRuntimePrompt = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            (!hasRequestedPermissionOnce || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
        if (needsRuntimePrompt) {
            hasRequestedPermissionOnce = true
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openAppNotificationSettings(anchorRoot)
        }
    }

    private fun openAppNotificationSettings(anchorRoot: View) {
        val ctx = context ?: return
        val logger = ctx.appContainer.logger
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                }
            } else {
                Intent("android.settings.APP_NOTIFICATION_SETTINGS").apply {
                    putExtra("app_package", ctx.packageName)
                    putExtra("app_uid", ctx.applicationInfo.uid)
                }
            }
            startActivity(intent)
        } catch (t: Throwable) {
            logger.w("NOTIFICATIONS", "UI", "Không mở được cài đặt thông báo ứng dụng — chuyển sang chi tiết ứng dụng", throwable = t)
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", ctx.packageName, null)
                }
                startActivity(fallback)
            } catch (inner: Throwable) {
                logger.w("NOTIFICATIONS", "UI", "Không mở được cài đặt thông báo Android", throwable = inner)
                UiExtensions.showQuantSnackbar(
                    rootView = anchorRoot,
                    message = "⚠️ Không thể mở cài đặt thông báo hệ thống trên thiết bị này.",
                    isError = true
                )
            }
        }
    }

    private fun updatePermissionBanner() {
        val ui = views ?: return
        val ctx = context ?: return
        val granted = TradeNotificationModule.hasNotificationPermission(ctx)
        ui.tvPermissionBanner.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun triggerTestAlert(anchorRoot: View) {
        val controller = requireContext().appContainer.tradeNotificationController
        val prefs = controller.preferences.value
        if (!prefs.masterEnabled) {
            UiExtensions.showQuantSnackbar(
                rootView = anchorRoot,
                message = "⚠️ Hãy bật công tắc tổng 'Bật Thông Báo Sự Kiện Lệnh' trước khi thử nghiệm.",
                isError = true
            )
            return
        }
        if (!prefs.notifyOrderOpened && !prefs.notifySlMoved && !prefs.notifyOrderClosed) {
            UiExtensions.showQuantSnackbar(
                rootView = anchorRoot,
                message = "⚠️ Hãy bật ít nhất 1 loại sự kiện lệnh (Vào lệnh / Dời SL / Đóng lệnh).",
                isError = true
            )
            return
        }
        val sent = controller.sendTestAlert()
        if (sent) {
            UiExtensions.showQuantSnackbar(
                rootView = anchorRoot,
                message = "✅ Đã gửi thông báo thử nghiệm! Kiểm tra thanh thông báo của máy.",
                isError = false
            )
        } else {
            UiExtensions.showQuantSnackbar(
                rootView = anchorRoot,
                message = "⚠️ Không thể gửi thông báo — hãy kiểm tra quyền thông báo của ứng dụng trong Android.",
                isError = true
            )
        }
    }

    private fun openSilentBackgroundChannelSettings(anchorRoot: View) {
        val ctx = requireContext()
        val logger = ctx.appContainer.logger
        TradeNotificationModule.ensureSilentBackgroundChannel(ctx, logger)
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, TradeNotificationModule.SILENT_BG_CHANNEL_ID)
                }
            } else {
                Intent("android.settings.APP_NOTIFICATION_SETTINGS").apply {
                    putExtra("app_package", ctx.packageName)
                    putExtra("app_uid", ctx.applicationInfo.uid)
                }
            }
            startActivity(intent)
        } catch (t: Throwable) {
            logger.w(
                "NOTIFICATIONS",
                "UI",
                "Không mở được trang cài đặt kênh thông báo trực tiếp — chuyển sang cài đặt thông báo ứng dụng",
                throwable = t
            )
            try {
                val fallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    }
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", ctx.packageName, null)
                    }
                }
                startActivity(fallback)
            } catch (inner: Throwable) {
                logger.w("NOTIFICATIONS", "UI", "Không mở được cài đặt thông báo Android", throwable = inner)
                UiExtensions.showQuantSnackbar(
                    rootView = anchorRoot,
                    message = "⚠️ Không thể mở cài đặt thông báo hệ thống trên thiết bị này.",
                    isError = true
                )
            }
        }
    }
}

class NotificationFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.NOTIFICATIONS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_notifications,
        title = "🔔 Thông Báo Lệnh",
        iconRes = R.drawable.ic_nav_notifications,
        slot = FeatureSlot.DRAWER,
        order = 15
    )

    override fun createFragment(): Fragment = NotificationSettingsFragment()

    companion object {
        const val ID = "notifications"
    }
}
