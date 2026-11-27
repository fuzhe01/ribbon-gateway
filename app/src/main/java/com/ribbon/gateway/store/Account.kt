package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import org.json.JSONObject

/**
 * 一个上游账号。
 *
 * ## 字段设计的取舍
 * 旧项目（`ap-aggregator-open`）的 `Account` 有 30 多个字段，其中一半是
 * 「这个号上次签到是什么时候」「连续签到几天」这类**渠道特有**的状态，
 * 结果每个新渠道都要往公共数据类里加字段，类越涨越大、字段大部分时候是空的。
 *
 * 这里只留**所有渠道都有的**：身份、凭据、有效期、状态。
 * 渠道特有状态放进 [extra]（一个 JSON 对象），由各渠道自己解释 ——
 * 公共层不关心里面是什么，只负责原样存取。
 *
 * ## 凭据放在哪个字段
 * 多数渠道用 [accessToken]。但有两种例外：
 * · Cookie 型（整个 Cookie 串就是凭据）→ 也放 [accessToken]，不特殊处理
 * · 需要「访问令牌 + 刷新令牌」两段 → 分别放 [accessToken] / [refreshToken]
 *
 * 旧项目还有「凭据在 refreshToken 而 accessToken 为空」的第三种形态，
 * 导致 `isCredentialUsable` 判定与界面状态打架。这里不允许那种形态：
 * **accessToken 为空 = 无凭据**，没有例外。
 */
data class Account(
    /** 稳定标识。同一渠道内唯一，用于查重与写回。 */
    val uid: String,

    /** 渠道 id，对应 [com.ribbon.gateway.channel.Channel.id]。 */
    val provider: String,

    /** 显示名。空串时由界面用 uid 末几位兜底。 */
    val nickname: String = "",

    /** 主凭据。空 = 无凭据，不可用。 */
    val accessToken: String = "",

    /** 刷新令牌。空表示这个渠道不需要。 */
    val refreshToken: String = "",

    /** 凭据到期时间（毫秒）。0 表示永久或未知。 */
    val expiresAtMs: Long = 0L,

    /** 凭据签发时间（毫秒），用于算寿命比例。 */
    val issuedAtMs: Long = 0L,

    /** 上游声明的模型列表。空表示还没拉过。 */
    val knownModels: List<String> = emptyList(),

    /** 用户是否启用。停用的号不参与路由。 */
    val enabled: Boolean = true,

    /**
     * 凭据是否已确认失效。
     *
     * 与 [enabled] 分开：停用是用户主动关的，失效是上游拒绝的。
     * 两者在界面上显示不同状态，自动续期只处理后者。
     */
    val authInvalid: Boolean = false,

    /**
     * 额度快照（最近一次查询的结果）。
     *
     * -1.0 = 未知或过期，0.0 = 用尽，> 0 = 实际余额。
     * 渠道特有子项放 [extra]，这里只存总量。
     */
    val credits: Double = -1.0,

    /** 额度快照的查询时间。0 = 从未查过。 */
    val creditsCheckedAtMs: Long = 0L,

    /** 排序优先级。数字越小越靠前。 */
    val priority: Int = 100,

    /** 显示标签（渠道自定义的展示文字）。 */
    val label: String = "",

    /** 渠道特有状态。公共层不解释内容，只原样存取。 */
    val extra: JSONObject = JSONObject(),
) {

    /** 凭据是否可用于发起请求。 */
    fun isUsable(nowMs: Long = TimeSource.millis()): Boolean =
        enabled && !authInvalid && accessToken.isNotEmpty() &&
            (expiresAtMs == 0L || expiresAtMs > nowMs)

    /**
     * 凭据剩余寿命比例（0..1）。未知时返回 1（不触发「快过期」提示）。
     *
     * 用途：界面进度条、续期调度判断。
     * 两端都缺时返回 1 而不是 0 —— 0 会让界面显示「已过期」，
     * 而事实是「不知道」，这两个不能混。
     */
    fun lifeFraction(nowMs: Long = TimeSource.millis()): Double {
        if (expiresAtMs <= 0L || issuedAtMs <= 0L || expiresAtMs <= issuedAtMs) return 1.0
        val lifespan = (expiresAtMs - issuedAtMs).toDouble()
        val left = (expiresAtMs - nowMs).toDouble()
        return (left / lifespan).coerceIn(0.0, 1.0)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("uid", uid)
        put("provider", provider)
        put("nickname", nickname)
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("expires_at", expiresAtMs)
        put("issued_at", issuedAtMs)
        put("enabled", enabled)
        put("auth_invalid", authInvalid)
        put("credits", credits)
        put("credits_checked_at", creditsCheckedAtMs)
        put("priority", priority)
        put("label", label)
        if (knownModels.isNotEmpty()) put("known_models", org.json.JSONArray(knownModels))
        if (extra.length() > 0) put("extra", extra)
    }

    companion object {
        fun fromJson(o: JSONObject): Account = Account(
            uid = o.optString("uid"),
            provider = o.optString("provider"),
            nickname = o.optString("nickname"),
            accessToken = o.optString("access_token"),
            refreshToken = o.optString("refresh_token"),
            expiresAtMs = o.optLong("expires_at", 0L),
            issuedAtMs = o.optLong("issued_at", 0L),
            knownModels = o.optJSONArray("known_models")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotEmpty) }
            } ?: emptyList(),
            enabled = o.optBoolean("enabled", true),
            authInvalid = o.optBoolean("auth_invalid", false),
            credits = o.optDouble("credits", -1.0),
            creditsCheckedAtMs = o.optLong("credits_checked_at", 0L),
            priority = o.optInt("priority", 100),
            label = o.optString("label"),
            extra = o.optJSONObject("extra") ?: JSONObject(),
        )
    }
}
