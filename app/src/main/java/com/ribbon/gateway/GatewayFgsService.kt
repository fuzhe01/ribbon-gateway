package com.ribbon.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.ribbon.gateway.core.RLog

/**
 * 网关前台服务：网关运行期间常驻通知，保住进程优先级。
 * 与悬浮保活开关解耦——不开隐形保活也有前台服务保护。
 */
class GatewayFgsService : Service() {

    companion object {
        private const val CHANNEL_ID = "ribbon_gateway"
        private const val NOTIF_ID = 0x52474257  // "RGW"

        /** 拉起前台服务。后台启动被系统拒绝时只记日志，网关照常运行。 */
        fun start(ctx: Context) {
            val intent = Intent(ctx, GatewayFgsService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            }.onFailure { RLog.w("GatewayFgs", "前台服务启动失败: ${it.message}") }
        }

        /** 停止前台服务（网关停止时调用）。 */
        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, GatewayFgsService::class.java)) }
                .onFailure { RLog.w("GatewayFgs", "前台服务停止失败: ${it.message}") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        // 进程被杀后由 RibbonApp/闹钟负责重建网关，这里不自行复活
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "网关运行",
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
        val openIntent = Intent(this, com.ribbon.gateway.ui.MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Ribbon 网关")
            .setContentText("网关运行中")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(pi)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }
}