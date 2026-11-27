package com.ribbon.gateway.server

import com.ribbon.gateway.core.TimeSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 网关运行时状态。
 *
 * ## 为什么不用旧项目的 GatewayService 静态状态
 * 旧项目把 Service、静态全局状态、日志、统计全塞进一个类，25 个可变字段
 * 散落在静态对象上，UI 直接读静态量。这导致：
 * - 状态无法在测试中隔离
 * - 启停逻辑和统计逻辑耦合
 * - 多实例场景下状态串台
 *
 * 这里拆成 [GatewayRuntime]（纯状态容器，不碰业务逻辑），
 * [GatewayServer] 在启停和请求完成时更新它，UI 只读。
 */
class GatewayRuntime {

    /** 网关是否在运行。 */
    @Volatile var isRunning: Boolean = false
        private set

    /** 正在启动中（还没开始监听）。 */
    @Volatile var isStarting: Boolean = false
        private set

    /** 正在停止中。 */
    @Volatile var isStopping: Boolean = false
        private set

    /** 实际监听的端口。0 = 未启动。 */
    @Volatile var port: Int = 0
        private set

    /** 启动时间。0 = 未启动。 */
    @Volatile var startedAt: Long = 0L
        private set

    /** 最后一次错误信息。空 = 无错误。 */
    @Volatile var lastError: String = ""
        private set

    // ── 请求统计 ────────────────────────────────────────────────────

    @Volatile var totalRequests: Int = 0
    @Volatile var totalTokens: Long = 0
    @Volatile var inTokens: Long = 0
    @Volatile var outTokens: Long = 0
    @Volatile var cachedTokens: Long = 0
    @Volatile var todayTokens: Long = 0
    @Volatile var todayRequests: Int = 0

    /** 今日统计的日期键。跨天时在 [recordRequest] 里重置。 */
    @Volatile private var todayKey: String = ""

    /** 账号命中次数（安装以来累计）。key = "provider/uid"。 */
    val accountHits = ConcurrentHashMap<String, Int>()

    // ── 请求记录 ────────────────────────────────────────────────────

    /** 成功请求记录。 */
    val records = ConcurrentLinkedDeque<RequestRecord>()

    /** 失败请求记录。 */
    val failedRecords = ConcurrentLinkedDeque<RequestRecord>()

    // ── 日志 ────────────────────────────────────────────────────────

    /** 网关日志（环形，最多 [MAX_LOGS] 条）。 */
    val logs = ConcurrentLinkedDeque<String>()

    companion object {
        const val MAX_LOGS = 500
    }

    // ── 状态更新（由 GatewayServer 调用） ────────────────────────────

    fun markStarting(port: Int) {
        isStarting = true
        isStopping = false
        this.port = port
    }

    fun markRunning(port: Int) {
        isRunning = true
        isStarting = false
        isStopping = false
        this.port = port
        this.startedAt = TimeSource.millis()
    }

    fun markStopping() {
        isStopping = true
        isRunning = false
    }

    fun markStopped() {
        isRunning = false
        isStopping = false
        isStarting = false
        startedAt = 0L
        port = 0
    }

    fun recordError(msg: String) {
        lastError = msg
    }

    /** 记录一次请求完成。 */
    fun recordRequest(rec: RequestRecord) {
        // 跨天重置今日计数器
        val today = dayKey()
        if (todayKey != today) {
            todayKey = today
            todayTokens = 0
            todayRequests = 0
        }
        totalRequests++
        totalTokens += rec.totalTokens
        inTokens += rec.promptTokens
        outTokens += rec.completionTokens
        cachedTokens += rec.cachedTokens
        todayRequests++
        todayTokens += rec.totalTokens
        if (rec.ok) records.addFirst(rec) else failedRecords.addFirst(rec)
        // 限长：只保留最近 200 条
        while (records.size > 200) records.pollLast()
        while (failedRecords.size > 200) failedRecords.pollLast()
    }

    /** 账号命中计数。 */
    fun hitAccount(uid: String, provider: String) {
        accountHits.merge("$provider/$uid", 1, Int::plus)
    }

    private fun dayKey(): String {
        val cal = java.util.Calendar.getInstance()
        return "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.MONTH) + 1}-${cal.get(java.util.Calendar.DAY_OF_MONTH)}"
    }

    /** 加一条日志。 */
    fun addLog(line: String) {
        logs.addFirst(line)
        while (logs.size > MAX_LOGS) logs.pollLast()
    }

    /** 清空日志。 */
    fun clearLogs() {
        logs.clear()
    }
}

/**
 * 单条请求记录。
 */
data class RequestRecord(
    val provider: String,
    val model: String,
    val ok: Boolean,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val totalTokens: Long,
    val elapsedMs: Long,
    val atMs: Long = TimeSource.millis(),
    val error: String = "",
) {
    /** 格式化成日志行。 */
    fun formatLog(): String {
        val status = if (ok) "OK" else "FAIL"
        return "[$status] $provider/$model tok=${totalTokens} (in=${promptTokens} out=${completionTokens} cache=${cachedTokens}) ${elapsedMs}ms"
    }
}
