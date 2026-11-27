package com.ribbon.gateway

import android.app.Application
import com.ribbon.gateway.core.RLog
import java.io.File

class RibbonApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 日志文件在 filesDir 下，不需要任何存储权限
        RLog.attach(File(filesDir, "logs"))
        RLog.i("App", "Ribbon 网关启动")
    }
}
