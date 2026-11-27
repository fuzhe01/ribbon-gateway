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

    /**
     * 统计日志文件占用字节数。
     *
     * 只算主文件（daily_stats.json）—— 那是唯一持久化文件。
     * 未 attach 或文件不存在时返回 0。
     */
    fun statsBytes(): Long {
        val f = file ?: return 0L
        return runCatching { if (f.exists()) f.length() else 0L }.getOrDefault(0L)
    }

    /**
     * 字节数转人类可读。
     *
     * 用 1024 进制，保留一位小数；小于 1KB 显示整数 B。
     * 例：0 → "0 B"，512 → "512 B"，2048 → "2.0 KB"，5242880 → "5.0 MB"
     */
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return bytes.toString() + " B"
        val units = arrayOf("KB", "MB", "GB")
        var v = bytes.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return String.format(java.util.Locale.US, "%.1f %s", v, units[i])
    }

    /**
     * 清空详细记录，保留按天汇总。
     *
     * 「详细记录」指小时桶和失败原因明细 —— 它们体积大且只用于当日分析。
     * 按天汇总（tokens / 请求数）保留，因为那是趋势图的数据源。
     *
     * @return 落盘成功 true。落盘失败返回 false 且**不标记完成**，
     *         避免界面显示「已清理」但下次启动数据又回来了。
     */
    fun cleanDetail(): Boolean = synchronized(lock) {
        hourBuckets.clear()
        days.keys.toList().forEach { k ->
            days[k] = days[k]?.copy(failReasons = emptyMap()) ?: return@forEach
        }
        val f = file ?: return@synchronized false
        runCatching {
            save()
            f.exists()
        }.getOrDefault(false)
    }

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
                if (key == "__hours") continue
                days[key] = DayStats.fromJson(o.getJSONObject(key))
            }
            o.optJSONObject("__hours")?.let { hours ->
                for (day in hours.keys()) {
                    val arr = hours.optJSONArray(day) ?: continue
                    val buckets = mutableMapOf<Int, Int>()
                    for (i in 0 until minOf(24, arr.length())) {
                        buckets[i] = arr.optInt(i, 0)
                    }
                    hourBuckets[day] = buckets
                }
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
            // 小时桶
            val hours = JSONObject()
            hourBuckets.forEach { (day, buckets) ->
                val arr = org.json.JSONArray()
                (0 until 24).forEach { arr.put(buckets[it] ?: 0) }
                hours.put(day, arr)
            }
            o.put("__hours", hours)
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(o.toString(), Charsets.UTF_8)
            tmp.renameTo(f)
        }.onFailure {
            RLog.e("DailyLog", "统计文件保存失败: ${it.message}")
        }
    }

    /**
     * 小时桶：day → (hour → 请求数)。
     *
     * 与 [days] 分开存：天粒度统计用于趋势图，小时粒度用于今日分布图。
     * 两者都从 [record] 打点，但聚合维度不同。
     */
    private val hourBuckets = mutableMapOf<String, MutableMap<Int, Int>>()

    /** 记录一次请求。 */
    fun record(provider: String, model: String, ok: Boolean, elapsedMs: Long) {
        val now = TimeSource.millis()
        val day = dayKey(now)
        val hour = hourOf(now)
        synchronized(lock) {
            val cur = days[day] ?: DayStats(day = day)
            days[day] = cur.plus(provider, ok, elapsedMs)
            // 小时桶
            val buckets = hourBuckets.getOrPut(day) { mutableMapOf() }
            buckets[hour] = (buckets[hour] ?: 0) + 1
        }
    }

    private fun hourOf(ms: Long): Int {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(java.util.Calendar.HOUR_OF_DAY)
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
        val today = dayKey(TimeSource.millis())
        synchronized(lock) {
            val buckets = hourBuckets[today] ?: return List(24) { 0 }
            return (0 until 24).map { buckets[it] ?: 0 }
        }
    }

    /**
     * 今日按小时的三元组：`(小时起始时间戳, 请求数, 成功数)`。
     *
     * 给 [com.ribbon.gateway.ui.screen.logs.StatsView] 的 TrendCard 用 ——
     * 它要的是 `List<Triple<Long, Int, Int>>`，而 [todayHours] 只给请求数。
     *
     * ⚠️ **成功数当前恒为 0**：小时桶只累计请求数（`hourBuckets` 是
     * `Map<Int,Int>`），历史数据里没有按小时的成败拆分。
     * 要显示真实成功数，得把桶结构升级成 `Map<Int, Pair<Int,Int>>` 并
     * 迁移旧数据（旧数据无法反推，只能从升级当天开始准）。
     * 这里先如实返回 0，不拿请求数冒充成功数。
     */
    fun todayHourTriples(nowMs: Long = TimeSource.millis()): List<Triple<Long, Int, Int>> {
        val today = dayKey(nowMs)
        val startOfDay = runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(today)?.time ?: 0L
        }.getOrDefault(0L)
        synchronized(lock) {
            val buckets = hourBuckets[today]
            return (0 until 24).map { h ->
                Triple(startOfDay + h * 3_600_000L, buckets?.get(h) ?: 0, 0)
            }
        }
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
    /** 缓存命中 token 数（用于算命中率）。 */
    val cachedTokens: Long = 0,
    /** 各渠道请求数：provider → 次数。 */
    /** 各渠道当日统计：provider → ChannelDay。 */
    val channels: Map<String, ChannelDay> = emptyMap(),
    /** 失败原因分布：原因 → 次数。 */
    val failReasons: Map<String, Int> = emptyMap(),
) {
    /** token 总数（与 [tokens] 同义，UI 用这个名字）。 */
    val tokensTotal: Long get() = tokens

    /** 缓存命中率（0..100）。没有 token 时返回 0。 */
    val cacheHitPercent: Int
        get() = if (tokens <= 0) 0 else ((cachedTokens * 100) / tokens).toInt()

    /** 平均耗时。分母是 ok + failed（中止的不代表上游性能）。 */
    val avgMs: Long get() = if (ok + failed == 0) 0 else totalMs / (ok + failed)

    /** 成功率 0..100。 */
    val successRate: Double
        get() = if (requests == 0) 0.0 else ok * 100.0 / requests

    fun plus(provider: String, success: Boolean, elapsedMs: Long): DayStats {
        val prev = channels[provider] ?: ChannelDay()
        return copy(
            requests = requests + 1,
            ok = if (success) ok + 1 else ok,
            failed = if (success) failed else failed + 1,
            totalMs = totalMs + elapsedMs,
            channels = channels + (provider to prev.plus(success, elapsedMs)),
        )
    }

    fun merge(other: DayStats): DayStats {
        val merged = LinkedHashMap(channels)
        other.channels.forEach { (k, v) ->
            merged[k] = (merged[k] ?: ChannelDay()).let { a ->
                ChannelDay(
                    calls = a.calls + v.calls,
                    ok = a.ok + v.ok,
                    fail = a.fail + v.fail,
                    totalMs = a.totalMs + v.totalMs,
                )
            }
        }
        return copy(
            requests = requests + other.requests,
            ok = ok + other.ok,
            failed = failed + other.failed,
            totalMs = totalMs + other.totalMs,
            tokens = tokens + other.tokens,
            channels = merged,
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("day", day)
        put("requests", requests)
        put("ok", ok)
        put("failed", failed)
        put("total_ms", totalMs)
        put("tokens", tokens)
        val ch = JSONObject()
        channels.forEach { (k, v) ->
            ch.put(k, JSONObject().apply {
                put("calls", v.calls)
                put("ok", v.ok)
                put("fail", v.fail)
                put("total_ms", v.totalMs)
            })
        }
        put("channels", ch)
    }

    companion object {
        fun empty(label: String): DayStats = DayStats(day = label)

        fun fromJson(o: JSONObject): DayStats {
            val ch = LinkedHashMap<String, ChannelDay>()
            o.optJSONObject("channels")?.let { obj ->
                for (k in obj.keys()) {
                    val c = obj.optJSONObject(k) ?: continue
                    ch[k] = ChannelDay(
                        calls = c.optInt("calls", 0),
                        ok = c.optInt("ok", 0),
                        fail = c.optInt("fail", 0),
                        totalMs = c.optLong("total_ms", 0L),
                    )
                }
            }
            return DayStats(
                day = o.optString("day"),
                requests = o.optInt("requests", 0),
                ok = o.optInt("ok", 0),
                failed = o.optInt("failed", 0),
                totalMs = o.optLong("total_ms", 0L),
                tokens = o.optLong("tokens", 0L),
                channels = ch,
            )
        }
    }
}
