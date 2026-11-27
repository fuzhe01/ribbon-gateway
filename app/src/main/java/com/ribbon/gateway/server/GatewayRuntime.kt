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

        /** 在途条目上限，防止泄漏。 */
        const val MAX_IN_FLIGHT = 200

        /** 成功条目在快照里停留多久（让用户看见「刚成功」）。 */
        const val SUCCESS_RETENTION_MS = 1_500L

        /** 失败条目停留更久，用户要能读到原因。 */
        const val FAILED_RETENTION_MS = 8_000L
    }

    // ── 在途请求 ────────────────────────────────────────────────────

    /** 在途（含刚结束仍处停留期的）请求。key = 自增 id。 */
    private val inFlight = ConcurrentHashMap<Long, InFlight>()
    private val nextInFlightId = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * 登记一条在途请求，返回 id。
     *
     * 调用方在请求结束时用 [endInFlight] 标记结局。不标记的条目会在
     * 超过 [MAX_IN_FLIGHT] 时被淘汰，但那样界面上会一直显示「在途」——
     * 所以**必须**在 finally 里配对调用。
     */
    fun beginInFlight(
        providerId: String,
        model: String,
        accountUid: String?,
        streaming: Boolean,
        requestedModel: String = "",
        groupId: String = "",
    ): Long {
        val id = nextInFlightId.incrementAndGet()
        inFlight[id] = InFlight(
            providerId = providerId,
            model = model,
            accountUid = accountUid,
            startedAtMs = TimeSource.millis(),
            streaming = streaming,
            requestedModel = requestedModel,
            groupId = groupId,
        )
        while (inFlight.size > MAX_IN_FLIGHT) {
            inFlight.keys.minOrNull()?.let { inFlight.remove(it) }
        }
        return id
    }

    /** 标记请求结束。不改变开始时刻，只补结局。 */
    fun endInFlight(id: Long, outcome: InFlightOutcome, failReason: String = "") {
        val cur = inFlight[id] ?: return
        inFlight[id] = cur.copy(
            endedAtMs = TimeSource.millis(),
            outcome = outcome,
            failReason = failReason,
        )
    }

    /**
     * 在途快照（含刚结束仍在停留期内的）。
     *
     * 停留期按结局区分：成功 1.5s（看一眼就走）、失败 8s（要能读到原因）。
     * 过期条目在这里清理，读取方不需要关心清理时机。
     */
    fun inFlightSnapshot(): List<InFlight> {
        val now = TimeSource.millis()
        val iter = inFlight.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            val ended = e.endedAtMs ?: continue
            val keep = if (e.outcome == InFlightOutcome.FAILED) FAILED_RETENTION_MS else SUCCESS_RETENTION_MS
            if (now - ended > keep) iter.remove()
        }
        return inFlight.values.toList()
    }

    /** 仅仍在途的条目数（不含停留期内的已结束条目）。 */
    fun inFlightLiveCount(): Int = inFlight.values.count { it.endedAtMs == null }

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

    // ── 请求标识 ────────────────────────────────────────────────────
    /** 实际使用的账号 key（provider/uid）。 */
    val accountKey: String = "",
    /** 路由组名（group/xxx 时非空）。 */
    val groupName: String = "",

    // ── 结果分类 ────────────────────────────────────────────────────
    /** 是否成功（与 [ok] 同义，旧 UI 用这个名字）。 */

    /**
     * 是否客户端中止。
     *
     * 中止的请求不计入成功率分母（上游没给出结果）。
     */
    val aborted: Boolean = false,

    /**
     * 是否本地未完成（超时 / 并发排队没排上 / 客户端断开）。
     *
     * 与 [aborted] 分开：aborted 是客户端主动断，
     * localIncomplete 是本地调度没跑完。都不是上游故障。
     */
    val localIncomplete: Boolean = false,

    /** 是否本地配置问题（不是上游故障，如没配 API Key）。 */
    val localConfigIssue: Boolean = false,

    /** 是否因熔断跳过（没发出去）。 */
    val breakerSkipped: Boolean = false,

    /** 尝试次数（故障转移重试了几轮）。 */
    val attempts: Int = 1,

    /** 推理 token 数（部分上游单独计）。 */
    val reasoningTokens: Long = 0,

    /** 是否免费额度模型（不消耗额度）。 */
    val freeQuota: Boolean = false,

    /** 请求体（仅调试模式记录，正常为空）。 */
    val requestBody: String = "",

    /** 响应体（仅调试模式记录，正常为空）。 */
    val responseBody: String = "",

    /** 是否流式响应。 */
    val streaming: Boolean = false,

    // ── 日志页详情展示用 ────────────────────────────────────────────

    /** 补充说明：成功时是状态描述，失败时是错误详情。 */
    val detail: String = "",

    /** 耗时分段（如「排队 12ms · 上游 340ms · 首字节 380ms」）。 */
    val timing: String = "",

    /** 账号标识（provider/nickname），显示用。 */
    val account: String = "",

    /**
     * token 数是否为估算值。
     *
     * 有的上游不返回 usage，只能用字符数粗估。
     * 估算值要标注，否则用户会拿它跟账单对不上。
     */
    val usageEstimated: Boolean = false,
) {
    // ── 派生读法（旧 UI 的命名）─────────────────────────────────────
    // data class 主构造只能声明存储属性，`val x get() = ...` 写在参数列表里
    // 是语法错误（Expecting comma or ')'），必须放类体内。

    /** 是否成功（与 [ok] 同义）。 */
    val isSuccess: Boolean get() = ok

    /** 错误文本（与 [error] 同义）。 */
    val errorText: String get() = error

    /** 耗时（与 [elapsedMs] 同义）。 */
    val durationMs: Long get() = elapsedMs

    /** 请求发生的绝对时间（与 [atMs] 同义）。 */
    val time: Long get() = atMs

    /** 是否流式（与 [streaming] 同义）。 */
    val stream: Boolean get() = streaming

    /** 格式化成日志行。 */
    fun formatLog(): String {
        val status = if (ok) "OK" else "FAIL"
        return "[$status] $provider/$model tok=${totalTokens} (in=${promptTokens} out=${completionTokens} cache=${cachedTokens}) ${elapsedMs}ms"
    }
}
