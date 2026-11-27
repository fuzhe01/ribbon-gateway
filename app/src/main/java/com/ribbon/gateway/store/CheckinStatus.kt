package com.ribbon.gateway.store

import org.json.JSONObject

/**
 * 签到状态快照。
 *
 * ## 为什么单独建类
 * 之前 `checkinInfo` 是裸 [JSONObject]，UI 直接 `ci.todayCheckedIn` ——
 * 编译器看不到这个字段，只能等运行时 `optBoolean` 返回默认值。
 * 字段名打错也不报错，只是永远显示「未签」。
 *
 * 强类型之后：字段名打错编译期就报，缺字段也一眼能看出来。
 *
 * ## 各渠道的差异怎么处理
 * 不同渠道的签到模型不同：
 * - 每日签到型（WorkBuddy、CodeArts）：`active` + `todayCheckedIn`
 * - 活动制（Qoder）：活动没下发时 `active = false`
 * - 周签到型（部分渠道）：`weekCheckinDays` + `weekProgressTitle`
 *
 * 这些字段不是所有渠道都有，所以都有默认值。UI 用 `hasWeekProgress`
 * 判断要不要显示周进度，而不是比较 `weekCheckinDays >= 0` 这种魔法值。
 */
data class CheckinStatus(
    /** 账号是否开通了签到，活动制渠道未下发活动时为 false。 */
    val active: Boolean = false,

    /** 今天是否已签到。 */
    val todayCheckedIn: Boolean = false,

    /** 连续签到天数，0 表示没有连续记录或该渠道不提供。 */
    val streakDays: Int = 0,

    /** 本周已签到天数，-1 表示该渠道不提供周进度。 */
    val weekCheckinDays: Int = -1,

    /** 周进度标题，如「本周签到」。空串表示不显示。 */
    val weekProgressTitle: String = "",

    /** 状态快照的时间戳。0 表示未知。 */
    val atMs: Long = 0L,

    /**
     * 本次查询是否失败。
     *
     * 失败时 [todayCheckedIn] 保留上次的值，不跟着变 ——
     * 一次网络抖动不该让界面从「已签」跳回「未签」，用户会以为签到丢了、
     * 跑去重签，可能被上游拒或重复消耗。
     *
     * 但也不能撒谎：这个字段让 UI 能显示「已签 · 查询失败」，
     * 用户知道要去确认一下。
     */
    val stale: Boolean = false,
) {
    /** 是否应该显示周进度。 */
    val hasWeekProgress: Boolean get() = weekCheckinDays >= 0

    /**
     * 界面显示用的状态文案。
     *
     * 三种状态分开说，不让用户猜：
     * - 已签且新鲜 → 「已签」
     * - 已签但查询失败 → 「已签 · 待确认」
     * - 未签 → 「未签」
     */
    fun displayText(): String = when {
        stale && todayCheckedIn -> "已签 · 待确认"
        stale -> "状态未知"
        todayCheckedIn -> if (streakDays > 0) "已签 " + streakDays + " 天" else "已签"
        !active -> "未开通"
        else -> "未签"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("active", active)
        put("today_checked_in", todayCheckedIn)
        put("streak_days", streakDays)
        put("week_checkin_days", weekCheckinDays)
        put("week_progress_title", weekProgressTitle)
        put("at", atMs)
        put("stale", stale)
    }

    companion object {
        /**
         * 从 JSON 解析。
         *
         * 兼容两种键名：新写的 `snake_case` 和旧数据的 `camelCase` ——
         * 用户升级 App 后旧账号数据还在盘上，不能因为改名全丢。
         */
        fun fromJson(o: JSONObject): CheckinStatus = CheckinStatus(
            active = o.optBoolean("active", o.optBoolean("isActive", false)),
            todayCheckedIn = o.optBoolean(
                "today_checked_in",
                o.optBoolean("todayCheckedIn", false),
            ),
            streakDays = o.optInt("streak_days", o.optInt("streakDays", 0)),
            weekCheckinDays = o.optInt(
                "week_checkin_days",
                o.optInt("weekCheckinDays", -1),
            ),
            weekProgressTitle = o.optString(
                "week_progress_title",
                o.optString("weekProgressTitle", ""),
            ),
            atMs = o.optLong("at", 0L),
            stale = o.optBoolean("stale", false),
        )
    }
}

/**
 * 额度汇总快照。
 *
 * 与 [com.ribbon.gateway.channel.Credits] 的区别：
 * 那个是**渠道返回的原始结构**，这个是**落到账号上的快照**
 * （含「什么时候查的」和「查询是否失败」）。
 */
data class CreditSummary(
    /** 总额。负值表示未知。 */
    val total: Double = -1.0,

    /** 单位，如「积分」「USD」。空串表示不显示。 */
    val unit: String = "",

    /** 各分项包。空表示上游没给分项。 */
    val packages: List<Package> = emptyList(),

    /** 上次查询是否失败。 */
    val failed: Boolean = false,

    /** 上次查询时间。0 表示从未查过。 */
    val atMs: Long = 0L,
) {
    /** 有可显示的分项。 */
    val hasPackages: Boolean get() = packages.isNotEmpty()

    /** 是否查过。 */
    val isKnown: Boolean get() = atMs > 0

    /** 一个分项。 */
    data class Package(
        val name: String,
        val remaining: Double,
        val total: Double,
        val used: Double,
        val unit: String,
    ) {
        /** 剩余比例 0..1。total 为 0 时返回 0。 */
        val fraction: Double
            get() = if (total <= 0) 0.0 else (remaining / total).coerceIn(0.0, 1.0)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("total", total)
        put("unit", unit)
        put("failed", failed)
        put("at", atMs)
        if (packages.isNotEmpty()) {
            put("packages", org.json.JSONArray().apply {
                packages.forEach { p ->
                    put(
                        JSONObject()
                            .put("name", p.name)
                            .put("remaining", p.remaining)
                            .put("total", p.total)
                            .put("used", p.used)
                            .put("unit", p.unit)
                    )
                }
            })
        }
    }

    companion object {
        fun fromJson(o: JSONObject): CreditSummary {
            val arr = o.optJSONArray("packages")
            val pkgs = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { p ->
                    Package(
                        name = p.optString("name"),
                        remaining = p.optDouble("remaining", 0.0),
                        total = p.optDouble("total", 0.0),
                        used = p.optDouble("used", 0.0),
                        unit = p.optString("unit"),
                    )
                }
            }
            return CreditSummary(
                total = o.optDouble("total", -1.0),
                unit = o.optString("unit"),
                packages = pkgs,
                failed = o.optBoolean("failed", false),
                atMs = o.optLong("at", 0L),
            )
        }
    }
}
