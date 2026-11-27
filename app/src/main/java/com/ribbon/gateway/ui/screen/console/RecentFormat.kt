package com.ribbon.gateway.ui.screen.console

/**
 * 「最近请求」列表项右侧元信息的纯格式化（无 Compose 依赖，可纯 JVM 单测）。
 *
 * 2026-11-26 用户圈的截图形态：`5203ms · 198.5K tok`，失败追加状态词。
 *
 * 曾经在这里写过三行版（token+命中率 / 耗时+首字节+分段 / 状态），
 * 用户逐条否掉（「怎么加一堆文字啊。全部删掉」「要看详细肯定是去请求日志看」）——
 * 那些明细日志页详情已有（LogsPage:1212 usageLines / :996 耗时分段），列表不重复。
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