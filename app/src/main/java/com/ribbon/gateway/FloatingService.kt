package com.ribbon.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.ribbon.gateway.core.RLog

/**
 * 隐形保活服务。
 *
 * ## 目标
 * 让网关在后台活着，**用户看不到任何悬浮窗**。
 *
 * ## 为什么不用悬浮窗
 * 旧项目用可拖动的小球（需要 `SYSTEM_ALERT_WINDOW` 权限，用户得去系统设置手动开），
 * 而且会挡住其他 App 的内容。这套机制的实际体验是「为了保活先折腾权限，
 * 然后屏幕上一直有个东西」。
 *
 * 这里改成纯前台服务：
 * - **不需要任何特殊权限**（除了 POST_NOTIFICATIONS，用户拒绝也能跑）
 * - 屏幕上**不出现任何窗口**
 * - 通知降到最低级别：静默、不出声、不弹横幅、不可展开、无角标
 *
 * ## 为什么通知不能完全去掉
 * Android 8+ 规定前台服务必须有通知，去掉会被系统抛
 * `RemoteServiceException: Bad notification for startForeground`。
 * 所以能做到的极限是「最小可见」：一条静音的「运行中」。
 * 用户可以在系统设置里把这条通知折叠或降低优先级，但无法彻底隐藏。
 */
class FloatingService : Service() {

    companion object {
        private const val CHANNEL_ID = "ribbon_keepalive"
        private const val NOTIF_ID = 0x5247424E  // "RGBN"

        private const val ACTION_START = "com.ribbon.gateway.action.KEEPALIVE_START"
        private const val ACTION_STOP = "com.ribbon.gateway.action.KEEPALIVE_STOP"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 启动隐形保活。 */
        fun start(ctx: Context) {
            val intent = Intent(ctx, FloatingService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            }.onFailure { RLog.e("KeepAlive", "启动失败", it) }
        }

        /** 停止保活。 */
        fun stop(ctx: Context) {
            val intent = Intent(ctx, FloatingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { ctx.startService(intent) }
                .onFailure { RLog.e("KeepAlive", "停止失败", it) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                isRunning = false
                return START_NOT_STICKY
            }
            else -> {
                createChannel()
                startForeground(NOTIF_ID, buildNotification())
                isRunning = true
                RLog.i("KeepAlive", "隐形保活已启动")
            }
        }
        // 被杀后重建时也回到前台，这才是保活的意义
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        RLog.i("KeepAlive", "隐形保活已停止")
        super.onDestroy()
    }

    private fun createChannel() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "后台保活",
                // MIN：比 LOW 更低 —— 不出现在锁屏、不弹横幅、不发声、不亮灯。
                // 这是 Android 允许的最低可见度，再低就不允许用于前台服务了。
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, ui.MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Ribbon 网关")
            // 固定文案，不暴露端口和请求数 —— 通知可能在锁屏可见
            .setContentText("后台运行中")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(pi)
            .setOngoing(true)
            // 不显示时间戳，减少信息量
            .setShowWhen(false)
            .build()
    }
}
