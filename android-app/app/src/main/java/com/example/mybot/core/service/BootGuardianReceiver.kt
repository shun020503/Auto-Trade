package com.example.mybot.core.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.mybot.MyBotApplication

/**
 * System BroadcastReceiver that re-arms [BotGuardianService] after device reboot,
 * OEM quick-boot, or app update. Internal recovery alarms are handled separately by
 * the non-exported [GuardianRecoveryAlarmReceiver].
 *
 * Battery-conscious invariant: if [com.example.mybot.core.di.AppContainer.shouldKeepGuardianAlive]
 * is `false` (zero open positions AND AutoBot OFF, or keep-alive paused), returns immediately with
 * zero background work. When Android 12–16 blocks direct background FGS launch, falls back to a
 * 1-tap recovery notification so the user can re-arm 24/7 monitoring immediately.
 */
class BootGuardianReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"

        private const val FEATURE = "SERVICE"
        private const val LAYER = "BOOT_RECEIVER"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val reasonVi = when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            ACTION_QUICKBOOT_POWERON ->
                "Thiết bị vừa khởi động lại trong khi bạn đang có vị thế mở hoặc AutoBot đang BẬT — chạm để mở lại giám sát 24/7."
            Intent.ACTION_MY_PACKAGE_REPLACED ->
                "Ứng dụng vừa được cập nhật trong khi bạn đang có vị thế mở hoặc AutoBot đang BẬT — chạm để mở lại giám sát 24/7."
            else -> return
        }

        val appCtx = context.applicationContext
        val app = appCtx as? MyBotApplication ?: return
        val container = try {
            app.container
        } catch (t: Throwable) {
            Log.w("QuantBot", "[$FEATURE][$LAYER] AppContainer chưa sẵn sàng cho $action: ${t.message}")
            return
        }

        if (!container.shouldKeepGuardianAlive()) {
            container.logger.d(
                FEATURE,
                LAYER,
                "Bỏ qua phục hồi giám sát nền (không có vị thế mở và AutoBot đang TẮT)",
                context = mapOf("action" to action)
            )
            BotGuardianService.cancelRecoveryAlarm(appCtx)
            return
        }

        try {
            container.logger.i(
                FEATURE,
                LAYER,
                "Nhận tín hiệu hệ thống — kiểm tra và kích hoạt phục hồi BotGuardianService",
                context = mapOf("action" to action)
            )
            BotGuardianService.tryStartOrNotifyRecovery(appCtx, reasonVi)
        } catch (t: Throwable) {
            container.logger.w(
                FEATURE,
                LAYER,
                "Lỗi khi xử lý phục hồi BotGuardianService từ BootGuardianReceiver",
                context = mapOf("action" to action),
                throwable = t
            )
        }
    }
}
