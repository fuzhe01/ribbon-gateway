package com.ribbon.gateway

import android.app.Application
import com.ribbon.gateway.core.RLog
import java.io.File

class RibbonApp : Application() {

    /**
     * 进程级协程作用域。
     *
     * 用途：需要活到进程结束的后台工作（自动续期等）。
     * **不要**用 Activity 的 lifecycleScope —— 那会随页面销毁被取消，
     * 用户切个页面续期就断了。
     */
    val appScope: kotlinx.coroutines.CoroutineScope by lazy {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
    }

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
        com.ribbon.gateway.data.RoutingGroups.attach(groups)
        com.ribbon.gateway.data.ModelProbe.attach(File(filesDir, "stats"))
        com.ribbon.gateway.data.StickySession.attach(sticky)
        com.ribbon.gateway.data.StrategyPrefs.attach(this)
        com.ribbon.gateway.data.DailyLogPrefs.attach(this)
        com.ribbon.gateway.data.ChannelTuningStore.attach(this)
        com.ribbon.gateway.channel.ProtocolRules.attach(this)
        // sticky 传进去：Router.pick 靠它做会话粘性（同对话留同号，避免上游缓存作废）
        val router = com.ribbon.gateway.server.Router(pool, sticky = sticky)
        val forwarder = com.ribbon.gateway.server.Forwarder()
        val runtime = com.ribbon.gateway.server.GatewayRuntime()
        gateway = com.ribbon.gateway.server.GatewayServer(pool, router, forwarder, runtime)
        com.ribbon.gateway.GatewayService.attach(runtime, gateway)
        gateway.start()

        // 启动自动续期。
        // scope 用 appScope（进程级），不用 Activity 的 lifecycleScope ——
        // 用户退到后台或切页面时续期不能停，否则凭据会在没人看着的时候过期。
        runCatching {
            com.ribbon.gateway.store.AccountStore.get(this)
                .startAutoRenew(appScope)
        }.onFailure { RLog.e("App", "启动自动续期失败", it) }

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
