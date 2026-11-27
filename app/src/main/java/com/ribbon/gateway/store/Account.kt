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
     * 额度总额。最近一次查询的结果。
     *
     * -1.0 = 未知或过期，0.0 = 用尽，> 0 = 实际余额。
     *
     * **与 [creditDetail] 的关系**：这个是「快速读的标量」，
     * creditDetail 是「含分项的完整快照」。
     *
     * 不合并的理由：`credits` 被 28 处当标量用（排序、过滤、判 0），
     * 改成 `creditDetail?.total ?: -1.0` 每处都要处理 null，收益不抵成本。
     * 两者由 [com.ribbon.gateway.store.AccountStore.refreshCredits]
     * 在同一次写入里同时更新，不存在不一致。
     */
    val credits: Double = -1.0,

    /** 额度快照的查询时间。0 = 从未查过。 */
    val creditsCheckedAtMs: Long = 0L,

    /** 排序优先级。数字越小越靠前。 */
    val priority: Int = 100,

    /** 显示标签（渠道自定义的展示文字）。 */
    val label: String = "",

    /**
     * 上次错误信息（原始文本）。空 = 无错误。
     *
     * 与 [lastErrorKind] 分开：这个是**给人看的**上游原文，
     * 后者是**给程序判定**的结构化分类。
     */
    val lastErrorMsg: String = "",

    /** 上次错误类型（[com.ribbon.gateway.channel.ErrorKind] 的名字）。空 = 未判定。 */
    val lastErrorKind: String = "",

    /** 额度汇总快照。null 表示从未查询过。 */
    val creditDetail: CreditSummary? = null,

    /** 刷新令牌到期时间（毫秒）。0 = 无刷新令牌。 */
    val refreshExpiresAtMs: Long = 0L,

    /**
     * 风控标记：账号是否处于风控中。
     *
     * 与 [riskClearAtMs] 配合：设了清除时间的，过了时间自动解除。
     * 用 `riskActive(now)` 读实际状态，直接读这个字段只能知道「曾经标记过」。
     */
    val riskFlagged: Boolean = false,

    /**
     * 风控解除时间（毫秒）。0 = 无风控。
     *
     * 读实际解除时间用 `riskClearAtMs()`（有默认回退）。
     */
    val riskClearAt: Long = 0L,

    /** 限流解除时间（毫秒）。0 = 未限流。 */
    val rateLimitedUntilMs: Long = 0L,

    /** 签到状态快照。null 表示从未查询过。 */
    val checkinInfo: CheckinStatus? = null,

    /**
     * 模型冷却表：model → 冷却解除时间 ms。
     *
     * 上游对单个模型限流时记在这里，只冷却那个模型，
     * 不影响同账号的其他模型。
     */
    val modelCooldown: Map<String, Long> = emptyMap(),

    /** 上次登录所在的页面 URL（浏览器登录时记录，用于续期）。 */
    val lastKnownPageUrl: String = "",

    /** 企业/组织 ID（部分渠道的账号属于某个企业，计费按企业走）。 */
    val enterpriseId: String = "",

    /**
     * 渠道特有状态。
     *
     * **故意保持 JSONObject**：各渠道结构完全不同 ——
     * CodeArts 是 ak/sk/st 三元组，AutoClaw 是 refresh_token 和签名密钥，
     * Gemini 是 project，Trae 是 uid 和 dpop_private_key_jwk。
     *
     * 抽公共类型会变成一半字段恒为 null 的大杂烩，
     * 而且每加一个渠道就要改那个类的定义。
     * 读取方用 `extra.optString("xxx")`，缺失走默认值。
     */
    val extra: JSONObject = JSONObject(),
) {
    /**
     * 上次额度查询是否失败。
     *
     * **派生自 [creditDetail]**，不是独立存储 —— 两个地方存同一件事
     * 迟早会不一致。持久化时也不再写 `credit_failed` 键。
     *
     * ⚠️ 必须放类体内：data class 主构造只能声明存储属性，
     * `val x get() = ...` 写在参数列表里是语法错误。
     */
    val creditFailed: Boolean get() = creditDetail?.failed == true

    /** 凭据是否可用于发起请求。 */
    /**
     * 是否可用（界面用）。
     *
     * 比 [isUsable] 多考虑风控与限流：界面上「可用」意味着现在点进去
     * 能直接发请求，不只是凭据没过期。
     */
    val isAvailable: Boolean
        get() = isUsable() && !riskActive() &&
            (rateLimitedUntilMs <= 0 || TimeSource.millis() >= rateLimitedUntilMs)

    /**
     * 状态描述（界面显示）。
     *
     * 优先级：失效 > 风控 > 限流 > 停用 > 过期 > 可用。
     * 失效是终态，比临时性的限流更该先说。
     */
    val status: String
        get() = when {
            authInvalid -> "凭据失效"
            riskActive() -> "风控中"
            rateLimitedUntilMs > 0 && TimeSource.millis() < rateLimitedUntilMs -> "限流中"
            !enabled -> "已停用"
            !isUsable() -> "已过期"
            else -> "可用"
        }

    /**
     * 现在是否处于风控中。
     *
     * 判据：[riskActive] 标记为真，且（没设清除时间 或 清除时间还没到）。
     * 过了清除时间自动失效 —— 否则一次误标会永久卡住这个账号。
     */
    fun riskActive(nowMs: Long = TimeSource.millis()): Boolean =
        riskFlagged && (riskClearAt <= 0 || nowMs < riskClearAt)

    /**
     * 风控解除时间。
     *
     * 没设具体时间但有风控标记时，按「现在 + 1 小时」兜底 ——
     * 否则 UI 会显示「风控 null」。
     */
    fun riskClearAtMs(nowMs: Long = TimeSource.millis()): Long =
        if (riskClearAt > 0) riskClearAt else if (riskFlagged) nowMs + 3_600_000L else 0L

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
        put("last_error_msg", lastErrorMsg)
        put("last_error_kind", lastErrorKind)
        put("refresh_expires_at", refreshExpiresAtMs)
        put("risk_active", riskFlagged)
        put("risk_clear_at", riskClearAt)
        put("rate_limited_until", rateLimitedUntilMs)
        put("last_known_page_url", lastKnownPageUrl)
        put("enterprise_id", enterpriseId)
        creditDetail?.let { put("credit_detail", it.toJson()) }
        checkinInfo?.let { put("checkin_info", it.toJson()) }
        if (modelCooldown.isNotEmpty()) {
            put("model_cooldown", JSONObject().apply {
                modelCooldown.forEach { (k, v) -> put(k, v) }
            })
        }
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
            lastErrorMsg = o.optString("last_error_msg"),
            lastErrorKind = o.optString("last_error_kind"),
            creditDetail = o.optJSONObject("credit_detail")?.let { CreditSummary.fromJson(it) },
            refreshExpiresAtMs = o.optLong("refresh_expires_at", 0L),
            riskFlagged = o.optBoolean("risk_active", false),
            riskClearAt = o.optLong("risk_clear_at", 0L),
            rateLimitedUntilMs = o.optLong("rate_limited_until", 0L),
            checkinInfo = o.optJSONObject("checkin_info")?.let { CheckinStatus.fromJson(it) },
            modelCooldown = o.optJSONObject("model_cooldown")?.let { obj ->
                obj.keys().asSequence().associateWith { obj.optLong(it, 0L) }
            } ?: emptyMap(),
            lastKnownPageUrl = o.optString("last_known_page_url"),
            enterpriseId = o.optString("enterprise_id"),
            extra = o.optJSONObject("extra") ?: JSONObject(),
        )
    }
}
