package com.ribbon.gateway.store

import org.json.JSONObject

/**
 * 签到状态快照（强类型）。覆盖每日签到 / 活动制 / 周签到三种模型，
 * 渠道不提供的字段走默认值；周进度用 [hasWeekProgress] 判断是否显示。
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

    /** 本次查询是否失败；失败时 [todayCheckedIn] 保留上次值，界面显示「已签 · 待确认」。 */
    val stale: Boolean = false,
) {
    /** 是否应该显示周进度。 */
    val hasWeekProgress: Boolean get() = weekCheckinDays >= 0

    /** 仅快照属于本机今天时才认「已签」，跨天后旧快照不能直接复用。 */
    val checkedInToday: Boolean
        get() = todayCheckedIn && atMs > 0L &&
            com.ribbon.gateway.data.DayKey.of(atMs) ==
            com.ribbon.gateway.data.DayKey.of(com.ribbon.gateway.core.TimeSource.millis())

    /** 界面状态文案：已签 / 已签 · 待确认 / 状态未知 / 未开通 / 未签。 */
    fun displayText(): String = when {
        stale && checkedInToday -> "已签 · 待确认"
        stale -> "状态未知"
        checkedInToday -> if (streakDays > 0) "已签 " + streakDays + " 天" else "已签"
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
        /** 从 JSON 解析，兼容 snake_case 与 camelCase 两种键名。 */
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

/** 额度汇总快照：落到账号上的查询结果，含查询时间与失败标记。 */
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
