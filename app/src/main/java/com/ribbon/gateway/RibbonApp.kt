package com.ribbon.gateway

import android.app.Application
import com.ribbon.gateway.core.RLog
import java.io.File

class RibbonApp : Application() {

    lateinit var pool: com.ribbon.gateway.store.AccountPool
        private set
    lateinit var groups: com.ribbon.gateway.store.RoutingGroupStore
        private set
    lateinit var sticky: com.ribbon.gateway.store.StickySessionStore
        private set
    lateinit var gateway: com.ribbon.gateway.server.GatewayServer
        private set

    override fun onCreate() {
        super.onCreate()
        RLog.attach(File(filesDir, "logs"))
        RLog.i("App", "Ribbon 网关启动")

        pool = com.ribbon.gateway.store.AccountPool.create(filesDir)
        groups = com.ribbon.gateway.store.RoutingGroupStore.create(filesDir)
        sticky = com.ribbon.gateway.store.StickySessionStore.create(filesDir)
        // UiBridge 是 UI 层的兼容入口，必须在任何 UI 调用前赋值
        com.ribbon.gateway.ui.adapter.UiBridge.pool = pool
        // 数据层初始化
        com.ribbon.gateway.data.DailyLogStore.attach(File(filesDir, "stats").also { it.mkdirs() })
        com.ribbon.gateway.store.RoutingGroups.attach(groups)
        com.ribbon.gateway.data.ModelProbe.attach(File(filesDir, "stats"))
        com.ribbon.gateway.data.StickySession.attach(sticky)
        com.ribbon.gateway.data.StrategyPrefs.attach(this)
        com.ribbon.gateway.data.DailyLogPrefs.attach(this)
        com.ribbon.gateway.data.ChannelTuningStore.attach(this)
        com.ribbon.gateway.channel.ProtocolRules.attach(this)
        val router = com.ribbon.gateway.server.Router(pool)
        val forwarder = com.ribbon.gateway.server.Forwarder()
        val runtime = com.ribbon.gateway.server.GatewayRuntime()
        gateway = com.ribbon.gateway.server.GatewayServer(pool, router, forwarder, runtime)
        com.ribbon.gateway.GatewayService.attach(runtime, gateway)
        gateway.start()

        // 恢复保活：上次开着的，这次启动也要开着。
        // 不恢复的话用户会以为「明明开了保活，重启又没了」。
        runCatching {
            val wantKeepAlive = com.ribbon.gateway.data.KeepAlivePrefs
                .getBool(this, com.ribbon.gateway.data.KeepAlivePrefs.KEY_FLOATING, false)
            if (wantKeepAlive) {
                FloatingService.start(this)
                if (com.ribbon.gateway.data.KeepAlivePrefs
                        .getBool(this, com.ribbon.gateway.data.KeepAlivePrefs.KEY_ALARM_TASK, false)
                ) {
                    ReviveAlarm.ensureScheduled(this)
                }
            }
        }.onFailure { RLog.e("App", "恢复保活失败", it) }
    }
}
