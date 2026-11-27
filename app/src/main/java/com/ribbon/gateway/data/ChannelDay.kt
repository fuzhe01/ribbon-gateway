package com.ribbon.gateway.data

/**
 * 单渠道单日统计。
 *
 * 纯数据类。照搬旧项目，无屎山。
 *
 * 注意：**没有 avgMs**。旧项目删它的理由成立 ——
 * 分母是 calls（含客户端中止），而 [DayStats.avgMs] 的分母是 ok+failed，
 * 同一概念两个分母，留着迟早有人用错。需要渠道级均耗时请用 totalMs 自己算。
 */
data class ChannelDay(
    val calls: Int = 0,
    val ok: Int = 0,
    val fail: Int = 0,
    val totalMs: Long = 0L,
) {
    fun plus(success: Boolean, elapsedMs: Long): ChannelDay = copy(
        calls = calls + 1,
        ok = if (success) ok + 1 else ok,
        fail = if (success) fail else fail + 1,
        totalMs = totalMs + elapsedMs,
    )
}
