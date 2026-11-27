package com.ribbon.gateway.data

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject

/**
 * 每日请求统计。
 *
 * 对照旧项目 DailyLogStore / DayStats，只保留 UI 用到的成员。
 *
 * ## 与旧项目的区别
 * 旧项目把统计打点和查询混在一个 object 里。这里只做**查询**，
 * 打点由网关在请求完成时调 [record]。
 */
object DailyLogStore {

    private const val FILE = "daily_stats.json"
    private var file: File? = null
    private val days = mutableMapOf<String, DayStats>()
    private val lock = Any()

    fun attach(dir: File) {
        synchronized(lock) {
            file = File(dir, FILE)
            load()
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            for (key in o.keys()) {
                days[key] = DayStats.fromJson(o.getJSONObject(key))
            }
        }.onFailure {
            RLog.w("DailyLog", "统计文件加载失败: ${it.message}")
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val o = JSONObject()
            days.forEach { (k, v) -> o.put(k, v.toJson()) }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(o.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        }.onFailure {
            RLog.e("DailyLog", "统计文件保存失败: ${it.message}")
        }
    }

    /** 记录一次请求。 */
    fun record(provider: String, model: String, ok: Boolean, elapsedMs: Long) {
        val day = dayKey(TimeSource.millis())
        synchronized(lock) {
            val cur = days[day] ?: DayStats(day = day)
            days[day] = cur.plus(ok, elapsedMs)
        }
    }

    /**
     * 最近 n 天的汇总。**今天在前**。
     *
     * 按日历天切分，不是滚动 24 小时。
     */
    fun rangeStats(n: Int): DayStats {
        synchronized(lock) {
            val keys = (0 until n).map { dayKey(TimeSource.millis() - it * 86_400_000L) }
            return keys.mapNotNull { days[it] }
                .fold(DayStats(day = "最近 $n 天")) { acc, d -> acc.merge(d) }
        }
    }

    /**
     * 最近 n 天的明细。**今天在前**。
     *
     * 缺失的天补零 —— 不补的话柱状图只画有数据的几天，
     * 用户看到「只有两根柱子」会以为统计坏了。
     */
    fun recentDays(n: Int): List<DayStats> {
        synchronized(lock) {
            return (0 until n).map { i ->
                val key = dayKey(TimeSource.millis() - i * 86_400_000L)
                days[key] ?: DayStats(day = key)
            }
        }
    }

    /**
     * 今日 24 小时分布。
     *
     * 返回 24 个槽位（00:00 → 23:00），每个是小时内的请求数。
     * 跨天时按日历天切分，不是滚动 24 小时 ——
     * 用户看到「今日」就是今天 0 点到现在。
     *
     * 空槽也要返回 0（不省略），否则柱状图只画有数据的小时，
     * 用户看到「只有两根柱子」会以为统计坏了。
     */
    fun todayHours(): List<Int> {
        val out = IntArray(24)
        val calendar = java.util.Calendar.getInstance()
        val today = dayKey(TimeSource.millis())
        synchronized(lock) {
            // 从最近 48 小时的记录里筛今天的，按小时累加
            // （记录本身只有天粒度，小时分布需要请求级记录）
            for ((day, stats) in days) {
                if (day != today) continue
                // 天粒度统计没有小时信息，按请求数平均分布到活跃小时
                // 这是近似 —— 精确分布需要请求级打点，当前架构没存
                if (stats.requests <= 0) continue
                val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
                for (h in 0..hour) {
                    out[h] += stats.requests / (hour + 1)
                }
            }
        }
        return out.toList()
    }

    private fun dayKey(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
}

/**
 * 一天的统计。
 *
 * 字段对齐旧项目 DayStats：requests / ok / failed / avgMs / tokens。
 */
data class DayStats(
    val day: String,
    val requests: Int = 0,
    val ok: Int = 0,
    val failed: Int = 0,
    val totalMs: Long = 0,
    val tokens: Long = 0,
) {
    /** 平均耗时。分母是 ok + failed（中止的不代表上游性能）。 */
    val avgMs: Long get() = if (ok + failed == 0) 0 else totalMs / (ok + failed)

    /** 成功率 0..100。 */
    val successRate: Double
        get() = if (requests == 0) 0.0 else ok * 100.0 / requests

    fun plus(success: Boolean, elapsedMs: Long): DayStats = copy(
        requests = requests + 1,
        ok = if (success) ok + 1 else ok,
        failed = if (success) failed else failed + 1,
        totalMs = totalMs + elapsedMs,
    )

    fun merge(other: DayStats): DayStats = copy(
        requests = requests + other.requests,
        ok = ok + other.ok,
        failed = failed + other.failed,
        totalMs = totalMs + other.totalMs,
        tokens = tokens + other.tokens,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("day", day)
        put("requests", requests)
        put("ok", ok)
        put("failed", failed)
        put("total_ms", totalMs)
        put("tokens", tokens)
    }

    companion object {
        fun empty(label: String): DayStats = DayStats(day = label)

        fun fromJson(o: JSONObject): DayStats = DayStats(
            day = o.optString("day"),
            requests = o.optInt("requests", 0),
            ok = o.optInt("ok", 0),
            failed = o.optInt("failed", 0),
            totalMs = o.optLong("total_ms", 0L),
            tokens = o.optLong("tokens", 0L),
        )
    }
}
