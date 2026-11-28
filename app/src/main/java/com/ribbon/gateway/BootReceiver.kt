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
 * ## 开关判定
 * - `KEY_BOOT_START`：用户是否允许开机自启（总闸）
 * - `KEY_FLOATING`：开着才恢复网关 + 悬浮保活
 * - `KEY_ALARM_TASK` / 任一渠道唤醒续期：开着就恢复闹钟，与悬浮开关无关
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
        // 各开关独立恢复：只开闹钟不开悬浮时，闹钟也要排上
        val wantFloating = prefs.getBool(app, prefs.KEY_FLOATING, false)
        val wantAlarm = prefs.getBool(app, prefs.KEY_ALARM_TASK, false)
        val wantWakeRenew = runCatching { prefs.anyChannelWakeRenewOn(app) }.getOrDefault(false)
        if (!wantFloating && !wantAlarm && !wantWakeRenew) {
            RLog.i("BootReceiver", "保活与定时任务都未开启，跳过")
            return
        }

        RLog.i("BootReceiver", "开机自启：按开关恢复网关/保活/闹钟")
        if (wantFloating) {
            runCatching {
                GatewayService.start(app)
                FloatingService.start(app)
            }.onFailure { RLog.e("BootReceiver", "恢复网关保活失败", it) }
        }
        if (wantAlarm || wantWakeRenew) {
            runCatching { ReviveAlarm.restoreIfEnabled(app) }
                .onFailure { RLog.e("BootReceiver", "恢复闹钟失败", it) }
        }
    }
}
