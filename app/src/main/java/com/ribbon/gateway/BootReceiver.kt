package com.ribbon.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.ribbon.gateway.core.RLog

/**
 * 开机自启接收器。
 *
 * ## 用途
 * 手机重启后把网关和保活拉起来。没有它的话，用户每次重启都要手动开一次 App。
 *
 * ## 为什么要判断两个开关
 * - `KEY_BOOT_START`：用户是否允许开机自启
 * - `KEY_FLOATING`：上次是否开着保活
 *
 * 两个都开才启动。只开自启但上次关了网关 → 不启动（尊重用户的选择）。
 *
 * ## Android 限制
 * `BOOT_COMPLETED` 广播在部分国产 ROM 上默认被拦（需要在
 * 「自启动管理」里手动放行），而且 App 被用户「强行停止」后
 * 在下次手动启动前收不到任何广播。这是系统行为，无法绕过。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            // 部分 ROM 用这个代替 BOOT_COMPLETED
            "android.intent.action.QUICKBOOT_POWERON",
            -> handleBoot(context)
        }
    }

    private fun handleBoot(context: Context) {
        val app = context.applicationContext
        val prefs = com.ribbon.gateway.data.KeepAlivePrefs

        val allowBoot = prefs.getBool(app, prefs.KEY_BOOT_START, true)
        if (!allowBoot) {
            RLog.i("BootReceiver", "用户关闭了开机自启，跳过")
            return
        }
        val wantKeepAlive = prefs.getBool(app, prefs.KEY_FLOATING, false)
        if (!wantKeepAlive) {
            RLog.i("BootReceiver", "上次未开启保活，跳过")
            return
        }

        RLog.i("BootReceiver", "开机自启：拉起网关与保活")
        runCatching {
            GatewayService.start(app)
            FloatingService.start(app)
            if (prefs.getBool(app, prefs.KEY_ALARM_TASK, false)) {
                ReviveAlarm.ensureScheduled(app)
            }
        }.onFailure { RLog.e("BootReceiver", "开机自启失败", it) }
    }
}
