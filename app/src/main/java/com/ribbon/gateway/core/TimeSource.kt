package com.ribbon.gateway.core

/** 全项目唯一的时间读取入口；测试可替换 [now] 注入固定时间。 */
object TimeSource {
    /** 当前时间（毫秒）。生产环境就是 System.currentTimeMillis()。 */
    var now: () -> Long = { System.currentTimeMillis() }

    /** 便捷调用。 */
    fun millis(): Long = now()
}
