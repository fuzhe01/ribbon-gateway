package com.ribbon.gateway.core

/**
 * 时间来源。**全项目唯一的时间读取入口**。
 *
 * ## 为什么需要
 * 旧项目里 `System.currentTimeMillis()` 散落各处，测试时无法注入固定时间，
 * 「系统时间被改」会导致续期/过期判定错乱。
 *
 * 这里统一成一个对象，测试时可替换为固定值。
 */
object TimeSource {
    /** 当前时间（毫秒）。生产环境就是 System.currentTimeMillis()。 */
    var now: () -> Long = { System.currentTimeMillis() }

    /** 便捷调用。 */
    fun millis(): Long = now()
}
