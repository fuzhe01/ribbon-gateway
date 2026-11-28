package com.ribbon.gateway.ui.screen.console

/**
 * 「最近请求」列表项右侧元信息的纯格式化（无 Compose 依赖，可纯 JVM 单测）。
 *
 * 形态：`5203ms · 198.5K tok`，失败追加状态词。
 * 缓存命中率/首字节/耗时分段等明细日志页详情已有，列表不重复。
 */

internal fun recentMetaLine(
    totalTokens: Int?,
    durationMs: Long,
    status: String = "",
): String {
    val sb = StringBuilder()
    sb.append(durationMs).append("ms")
    totalTokens?.let { sb.append(" · ").append(formatTokenCount(it.toDouble())).append(" tok") }
    if (status.isNotEmpty()) sb.append(" · ").append(status)
    return sb.toString()
}