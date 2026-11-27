package com.ribbon.gateway

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.server.GatewayRuntime
import com.ribbon.gateway.server.RequestRecord
import com.ribbon.gateway.core.TimeSource

/**
 * 网关门面（UI 兼容层）。
 *
 * ## 这不是旧项目的 GatewayService
 * 旧项目 `GatewayService` 是 Android `Service` + 25 个静态可变字段 + 日志 + 统计
 * + 启停逻辑全塞一个类。这里**只做转发**：
 *
 * | UI 读的东西 | 实际来源 |
 * |---|---|
 * | `isRunning` / `port` / `startedAt` / `lastError` | [GatewayRuntime] |
 * | `records` / `failedRecords` / `accountHits` / 各类统计 | [GatewayRuntime] |
 * | `log()` / `logW()` / `logE()` | [RLog]（唯一日志入口） |
 * | `start()` / `stop()` | [com.ribbon.gateway.server.GatewayServer] |
 *
 * 好处：UI 一行不用改，但状态不再散在 Service 的静态字段上，
 * 测试时可以塞一个假的 [GatewayRuntime] 进来。
 */
object GatewayService {

    /** 运行时状态。App 启动时由 [RibbonApp] 注入。 */
    lateinit var runtime: GatewayRuntime
        private set

    /** 网关实例引用（启停用）。 */
    private var gateway: com.ribbon.gateway.server.GatewayServer? = null

    /**
     * 状态变化监听器。UI 在 DisposableEffect 里 add/remove。
     *
     * 状态是全局单例，UI 通过它感知刷新，所以注册也是全局的。
     */
    val stateListeners = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()

    /** 通知所有监听器状态变了。 */
    fun notifyStateChanged() {
        stateListeners.forEach { runCatching { it() } }
    }

    fun attach(runtime: GatewayRuntime, gateway: com.ribbon.gateway.server.GatewayServer) {
        this.runtime = runtime
        this.gateway = gateway
    }

    // ── 状态（只读转发） ────────────────────────────────────────────

    val isRunning: Boolean get() = runtime.isRunning
    val isStarting: Boolean get() = runtime.isStarting
    val isStopping: Boolean get() = runtime.isStopping
    val port: Int get() = runtime.port
    val startedAt: Long get() = runtime.startedAt
    val lastError: String get() = runtime.lastError

    val totalRequests: Int get() = runtime.totalRequests
    val totalTokens: Long get() = runtime.totalTokens
    val inTokens: Long get() = runtime.inTokens
    val outTokens: Long get() = runtime.outTokens
    val cachedTokens: Long get() = runtime.cachedTokens
    val todayTokens: Long get() = runtime.todayTokens
    val todayRequests: Int get() = runtime.todayRequests
    val accountHits: Map<String, Int> get() = runtime.accountHits

    val records: Collection<RequestRecord> get() = runtime.records
    val failedRecords: Collection<RequestRecord> get() = runtime.failedRecords
    /** 原始日志。直接读 RLog 内存，与文件同源。 */
    val logs: Collection<String>
        get() = com.ribbon.gateway.core.RLog.snapshot().map { it.text }

    /** 在途请求快照（含刚结束仍在停留期内的）。 */
    fun inFlightSnapshot(): List<com.ribbon.gateway.server.InFlight> =
        runtime.inFlightSnapshot()

    /** token 采样。旧项目 UI 用它画趋势，这里从 records 现算。 */
    val tokenSamples: List<Long>
        get() = runtime.records.take(60).map { it.totalTokens }.reversed()

    /** 缓存命中采样。 */
    val cachedSamples: List<Long>
        get() = runtime.records.take(60).map { it.cachedTokens }.reversed()

    // ── 动作 ────────────────────────────────────────────────────────

    fun start(context: Context) {
        gateway?.start()
    }

    fun stop(context: Context) {
        gateway?.stop()
        runtime.markStopped()
        notifyStateChanged()
    }

    /** 重启网关（先停再起）。 */
    fun restart(context: Context) {
        stop(context)
        start(context)
    }

    /**
     * 应用 WiFi 锁设置。
     *
     * WiFi 锁是保活手段之一，防止息屏后网关被系统冻结。
     * 这里只记录设置，实际的锁获取在保活模块里做。
     */
    fun applyWifiLockSetting(context: Context, enabled: Boolean) {
        com.ribbon.gateway.data.KeepAlivePrefs.setBool(
            context,
            com.ribbon.gateway.data.KeepAlivePrefs.KEY_WIFI_LOCK,
            enabled,
        )
    }

    /** 清空详情视图缓存（账号详情页切换账号时调用）。 */
    fun clearDetailViews() {
        // 当前无缓存，空实现
    }

    fun clearLogs() {
        com.ribbon.gateway.core.RLog.clearMemory()
        runtime.clearLogs()
    }

    /** 格式化一条日志（委托给 RLog，保证与写入格式一致）。 */
    fun formatLog(level: Char, tag: String, body: String): String {
        val lv = when (level) {
            'E' -> RLog.Level.E
            'W' -> RLog.Level.W
            else -> RLog.Level.I
        }
        return RLog.format(com.ribbon.gateway.core.TimeSource.millis(), lv, tag, body)
    }

    // ── 日志（全部走 RLog，不许再直接调 android.util.Log） ──────────

    fun log(msg: String) = RLog.i("Gate", msg)

    /** 记录网关请求日志。 */
    fun addLog(msg: String) {
        runtime.addLog(msg)
        RLog.i("Gate", msg)
    }

    /**
     * 记录/清空最近一次启动错误。
     *
     * [lastError] 是 [GatewayRuntime] 的只读派生属性，外部只能通过这个入口写。
     * 传空串即清空（启动成功后调用，避免上次的失败原因一直挂在界面上）。
     */
    fun recordError(msg: String) = runtime.recordError(msg)
    fun logT(tag: String, body: String) = RLog.i(tag, body)
    fun logW(tag: String, body: String) = RLog.w(tag, body)
    fun logE(tag: String, body: String) = RLog.e(tag, body)
    fun logError(tag: String, body: String, t: Throwable?) = RLog.e(tag, body, t)
}
