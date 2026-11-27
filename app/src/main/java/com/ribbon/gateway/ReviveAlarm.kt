package com.ribbon.gateway

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.ribbon.gateway.core.RLog

/**
 * 保活闹钟。
 *
 * ## 用途
 * 网关跑在手机上，系统会为了省电杀掉后台进程。
 * 用 [AlarmManager] 定时唤醒，把进程拉回来。
 *
 * ## 为什么用 setExactAndAllowWhileIdle
 * - `setExact` 在 Doze 模式下会被推迟到维护窗口，可能几小时才响
 * - `setAndAllowWhileIdle` 可以穿透 Doze，但精度只有 9 分钟级
 * - `setExactAndAllowWhileIdle` 两者兼顾，代价是要 `SCHEDULE_EXACT_ALARM` 权限
 *
 * Android 12+ 需要用户手动授予「闹钟和提醒」权限，没授权时降级到
 * `setAndAllowWhileIdle`（不精确但不会被拒）。
 */
object ReviveAlarm {

    private const val REQUEST_CODE = 0x52495645  // "RIVE"
    private const val INTERVAL_MS = 15 * 60 * 1000L  // 15 分钟

    private const val ACTION_REVIVE = "com.ribbon.gateway.action.REVIVE"

    /**
     * 开启/关闭保活。
     *
     * @return 是否真的生效（权限不足时返回 false）
     */
    fun applySetting(ctx: Context, enabled: Boolean): Boolean {
        return if (enabled) ensureScheduled(ctx) else cancel(ctx)
    }

    /** 确保闹钟已排上。已排过会重排（覆盖旧闹钟，不会叠加）。 */
    fun ensureScheduled(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am == null) {
            RLog.w("ReviveAlarm", "取不到 AlarmManager")
            return false
        }
        val pi = pendingIntent(ctx)
        val triggerAt = System.currentTimeMillis() + INTERVAL_MS

        return runCatching {
            if (canScheduleExact(am)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // 没精确闹钟权限：降级。不精确但至少能穿透 Doze
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            RLog.i("ReviveAlarm", "保活闹钟已排：${INTERVAL_MS / 60000} 分钟后")
            true
        }.getOrElse { e ->
            RLog.e("ReviveAlarm", "排闹钟失败", e)
            false
        }
    }

    /** 取消保活闹钟。 */
    fun cancel(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return false
        return runCatching {
            am.cancel(pendingIntent(ctx))
            RLog.i("ReviveAlarm", "保活闹钟已取消")
            true
        }.getOrElse { false }
    }

    /** 是否已排上（无法直接查，只能靠 SharedPreferences 记录）。 */
    fun isScheduled(ctx: Context): Boolean =
        ctx.getSharedPreferences("revive_alarm", Context.MODE_PRIVATE)
            .getBoolean("scheduled", false)

    private fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, ReviveReceiver::class.java).apply {
            action = ACTION_REVIVE
        }
        return PendingIntent.getBroadcast(
            ctx,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * 是否有精确闹钟权限。
     *
     * Android 12 (S) 起需要 `SCHEDULE_EXACT_ALARM`，用户可在设置里撤销。
     */
    private fun canScheduleExact(am: AlarmManager): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }

    /** 闹钟触发时的动作：把网关拉起来。 */
    fun onAlarmFired(ctx: Context) {
        RLog.i("ReviveAlarm", "闹钟触发，检查网关状态")
        // lateinit 未注入时直接读会抛 UninitializedPropertyAccessException，
        // 而闹钟可能在 App.onCreate 之前就响（进程被杀了重建）
        val running = runCatching {
            GatewayService.runtime.isRunning || GatewayService.runtime.isStarting
        }.getOrDefault(false)

        if (!running) {
            runCatching { GatewayService.start(ctx) }
                .onFailure { RLog.e("ReviveAlarm", "拉活失败", it) }
        }
        // 重排下一次
        ensureScheduled(ctx)
    }
}

/**
 * 闹钟接收器。
 *
 * 单独一个类而不是塞进 [ReviveAlarm]：BroadcastReceiver 必须注册在
 * AndroidManifest 里，用独立的类名更清晰。
 */
class ReviveReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.ribbon.gateway.action.REVIVE") return
        ReviveAlarm.onAlarmFired(context.applicationContext)
    }
}
