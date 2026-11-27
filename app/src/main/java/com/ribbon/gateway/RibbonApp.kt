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
        gateway = com.ribbon.gateway.server.GatewayServer(pool)
        gateway.start()
    }
}
