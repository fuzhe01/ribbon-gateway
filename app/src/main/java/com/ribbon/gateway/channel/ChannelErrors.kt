package com.ribbon.gateway.channel

import java.util.concurrent.ConcurrentHashMap
import com.ribbon.gateway.core.TimeSource

/**
 * 渠道最近一次错误记录。
 *
 * ## 用途
 * 界面上每个账号/渠道旁边显示「上次额度查询失败：HTTP 403」这类提示。
 * 与 [RLog][com.ribbon.gateway.core.RLog] 的分工：
 * - RLog 是**时间序列**日志，全量、按时间排、会落盘
 * - 这里是**最新快照**，每个 (provider, uid, 分类) 只保留最后一条
 *
 * ## 为什么需要两份
 * 日志页要看「发生过什么」，卡片要看「现在什么状态」。
 * 从日志里现捞最新一条不是不行，但要反向扫描 + 解析，每帧都做太贵。
 */
object ChannelErrors {

    /** 「模型」分类。 */
    const val MODELS = "模型"

    /** 「额度」分类。 */
    const val CREDITS = "额度"

    /** 「对话」分类。 */
    const val CHAT = "对话"

    /** 「签到」分类。 */
    const val CHECKIN = "签到"

    /** 「续期」分类。 */
    const val REFRESH = "续期"

    /** 一条错误记录。 */
    data class Snapshot(
        val message: String,
        val atMs: Long,
    )

    // key = "provider/uid|分类"
    private val latest = ConcurrentHashMap<String, Snapshot>()

    /**
     * 拼 key。
     *
     * 空 uid 用 `*` 兜 —— 渠道级错误（不分账号）用这个。
     * 公开出来是为了让调用方能自己判断「我查的到底是账号级还是渠道级」。
     */
    fun key(provider: String, uid: String, category: String): String =
        "$provider/${uid.ifEmpty { "*" }}|$category"

    /** 记录一条错误。 */
    fun reportFor(provider: String, uid: String, category: String, message: String) {
        latest[key(provider, uid, category)] = Snapshot(
            message = message,
            atMs = com.ribbon.gateway.core.TimeSource.millis(),
        )
    }

    /**
     * 读最近一条错误的**文本**。
     *
     * 返回 String 而非 [Snapshot]：调用方（`failureReason`）只需要文案，
     * 不需要时间戳。要时间戳用 [snapshotFor]。
     *
     * @return null 表示没有错误记录（不代表成功，只是没记录）
     */
    fun lastFor(provider: String, uid: String, category: String): String? =
        latest[key(provider, uid, category)]?.message

    /** 读最近一条错误的完整快照（含时间戳）。 */
    fun snapshotFor(provider: String, uid: String, category: String): Snapshot? =
        latest[key(provider, uid, category)]

    /** 清除某账号某分类的错误。 */
    fun clearFor(provider: String, uid: String, category: String) {
        latest.remove(key(provider, uid, category))
    }

    /** 清除某账号的所有错误。 */
    fun clearAccount(provider: String, uid: String) {
        val prefix = "$provider/${uid.ifEmpty { "*" }}|"
        latest.keys.filter { it.startsWith(prefix) }.forEach { latest.remove(it) }
    }

    /**
     * 读最近一条（任意分类）。
     *
     * 界面显示「这个账号最近出了什么错」时用，不关心是哪个分类。
     * 多个分类都有记录时取时间最新的那条。
     */
    fun last(provider: String, uid: String): String? {
        val prefix = "$provider/${uid.ifEmpty { "*" }}|"
        return latest.entries
            .filter { it.key.startsWith(prefix) }
            .maxByOrNull { it.value.atMs }
            ?.value?.message
    }

    /** 清空全部（测试与「重置」用）。 */
    fun clearAll() {
        latest.clear()
    }
}
