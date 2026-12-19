package com.example.mybot.core.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.mybot.MyBotApplication

/**
 * Private (`android:exported="false"`) internal alarm receiver that handles
 * [BotGuardianService.ACTION_GUARDIAN_RECOVERY_ALARM] scheduled via `AlarmManager`
 * after an Android 15/16 `dataSync` 6-hour quota timeout or swipe-from-Recents safety check.
 *
 * Strictly non-exported so no external app can trigger internal recovery alarms.
 */
class GuardianRecoveryAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val FEATURE = "SERVICE"
        private const val LAYER = "RECOVERY_ALARM"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != BotGuardianService.ACTION_GUARDIAN_RECOVERY_ALARM) return

        val appCtx = context.applicationContext
        val app = appCtx as? MyBotApplication ?: return
        val container = try {
            app.container
        } catch (t: Throwable) {
            Log.w("QuantBot", "[$FEATURE][$LAYER] AppContainer chưa sẵn sàng cho báo động phục hồi: ${t.message}")
            return
        }

        if (!container.shouldKeepGuardianAlive()) {
            container.logger.d(
                FEATURE,
                LAYER,
                "Bỏ qua báo động phục hồi giám sát nền (không có vị thế mở và AutoBot đang TẮT)"
            )
            BotGuardianService.cancelRecoveryAlarm(appCtx)
            BotGuardianService.cancelRecoveryAlertNotification(appCtx)
            return
        }

        try {
            container.logger.i(
                FEATURE,
                LAYER,
                "Nhận báo động phục hồi nội bộ — kiểm tra và kích hoạt lại BotGuardianService"
            )
            BotGuardianService.tryStartOrNotifyRecovery(
                context = appCtx,
                reasonVi = "Android đã tạm dừng dịch vụ chạy nền — chạm để mở lại giám sát 24/7 (lệnh SL/TP trên sàn vẫn hoạt động nếu có)."
            )
        } catch (t: Throwable) {
            container.logger.w(
                FEATURE,
                LAYER,
                "Lỗi khi xử lý báo động phục hồi BotGuardianService",
                throwable = t
            )
        }
    }
}
