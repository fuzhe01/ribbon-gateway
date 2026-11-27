package com.ribbon.gateway.channel

import com.ribbon.gateway.store.Account
import org.json.JSONObject

/**
 * 一个上游渠道的完整契约。
 *
 * ## 为什么这样切
 * 旧项目（`ap-aggregator-open`）的 `Channel` 接口有 **40 多个**成员，
 * 其中一半是「这个渠道有没有签到」「要不要显示积分」这类**展示开关**，
 * 与「怎么发一次对话请求」完全混在一起。结果：
 * · 加一个渠道要读 40 个字段才知道该覆盖哪些
 * · 每个实现里散落着 `override val supportsXxx = true` 的样板
 * · 改一个通用行为（比如错误分类）要在 15 个文件里各改一遍
 *
 * 这里拆成三个接口，各管一件事：
 * · [Channel]       —— 身份与能力（这个渠道是谁、支持什么）
 * · [ChatChannel]   —— 对话（发请求、解析响应）
 * · [CredentialChannel] —— 凭据（登录、续期、额度、签到）
 *
 * 一个渠道可以只实现 [Channel]，需要对话就再实现 [ChatChannel]，
 * 有凭据生命周期就再实现 [CredentialChannel]。**没实现的能力就是没有**，
 * 不需要写 `override val supportsXxx = false`。
 */
interface Channel {
    /** 稳定标识。落盘、路由、日志都用它，**改了等于换一个渠道**。 */
    val id: String

    /** 界面显示名，如「CodeArts」。 */
    val displayName: String

    /** 厂商名，如「华为云」。 */
    val vendor: String

    /** 品牌色，0 表示不指定。 */
    val brandColor: Long get() = 0L

    /**
     * 额度单位（界面用）。
     *
     * 转发到 [ChannelCapabilities.creditUnit]，让 UI 不必先取 capabilities 再读。
     * 渠道覆盖 [capabilities] 即可，不用单独实现这个。
     */
    val creditUnit: String get() = capabilitiesOf(this).creditUnit

    /**
     * 是否支持积分查询（界面用）。转发到 capabilities。
     *
     * 旧项目（ap-aggregator-open）在 Channel 上直接放 `val supportsCredits = true`，
     * 每个渠道散落一行 override。这里统一由 [ChannelCapabilities.supportsCredits] 决定，
     * 渠道只覆盖 capabilities 一处。
     */
    val supportsCredits: Boolean get() = capabilitiesOf(this).supportsCredits

    /**
     * 拉取该渠道的模型列表（模型 id 列表）。
     *
     * 默认返回空 —— 上游没有模型列表接口、或渠道用本地硬编码表的，不必覆盖。
     * 有接口的渠道（如 QwenOffice）覆盖它。
     *
     * 与旧项目的差异：旧项目是 `fun fetchModels(acc): List<JSONObject>`（同步、返回原始 JSON），
     * 这里改成 suspend + 返回 id 列表 —— 网络调用本来就不该阻塞线程，
     * 而模型元数据（名字/上下文长度等）由 [com.ribbon.gateway.data.ModelCatalog] 从响应里解析。
     */
    suspend fun fetchModels(account: com.ribbon.gateway.store.Account): List<String> = emptyList()

    /** 是否支持续期（界面用）。转发到 capabilities。 */
    val supportsRefresh: Boolean get() = capabilitiesOf(this).supportsRefresh

    /** 是否支持签到（界面用）。转发到 capabilities。 */
    val supportsCheckin: Boolean get() = capabilitiesOf(this).supportsCheckin

    /** 签到是否按活动灰度下发。转发到 capabilities。 */
    val checkinActivityScoped: Boolean
        get() = capabilitiesOf(this).checkinActivityScoped

    /** 积分是否由服务端自动发放。转发到 capabilities。 */
    val autoDailyGrant: Boolean
        get() = capabilitiesOf(this).autoDailyGrant

    /** 是否支持活动自动化。转发到 capabilities。 */
    val supportsActivityAutomation: Boolean
        get() = capabilitiesOf(this).supportsActivityAutomation

    /** 同渠道同模型是否必须串行发车。转发到 capabilities。 */
    val serializeUpstream: Boolean get() = capabilitiesOf(this).serializeUpstream

    /**
     * 续期能力。
     *
     * 转发到 [ChannelCapabilities.refresh]，让 UI 不必先取 capabilities。
     * 没有续期能力时返回一个 `supported = false` 的实例（不是 null）——
     * UI 可以无条件读 `.supported`，不用先判空。
     */
    fun refreshPolicy(): RefreshCapability =
        capabilitiesOf(this).refresh
            ?: RefreshCapability(supported = false)

    /**
     * 续期策略的一句话描述（界面显示）。
     *
     * 与 [refreshPolicy] 的分工：那个给结构化数据，这个给文案。
     */
    val refreshPolicyText: String
        get() {
            val cap = refreshPolicy()
            if (!cap.supported) return "不续期"
            val lifeMin = cap.lifespanMs / 60_000
            val renewAt = cap.renewAtPercent
            return when {
                cap.isFixedExpiry -> "固定到期点 · 寿命 ${lifeMin}min · 续期不续命"
                cap.oneShot -> "一次性 · 寿命 ${lifeMin}min"
                else -> "寿命 ${lifeMin}min · ${renewAt}% 时续期"
            }
        }

    /**
     * 图标资源名（不含扩展名）。
     *
     * 界面按名字查 `R.drawable.<iconName>`。空串表示用默认图标。
     * 用字符串而不是 `@DrawableRes Int`：渠道层不该依赖 Android 资源系统，
     * 否则单元测试跑不了。
     */
    val iconName: String get() = "ic_ch_$id"

    /** 区域。国际站与国内站是两个独立渠道（端点、账号体系都不同）。 */
    val region: Region get() = Region.CN

    enum class Region { CN, INTL }

    /** 登录方式。决定界面上弹什么登录面板。 */
    val loginKind: LoginKind get() = LoginKind.NONE

    enum class LoginKind {
        /** 不需要登录（本地模型、免鉴权端点）。 */
        NONE,

        /** 内置浏览器登录：弹 WebView，用户扫码或点授权。 */
        BROWSER,

        /** 手机号短信登录：用户输入手机号，收验证码，自动提交。 */
        SMS,

        /** 设备码登录：显示一个码，用户在别处输入，轮询拿凭据。 */
        DEVICE_CODE,

        /** OAuth loopback：浏览器授权后回调到本机端口，取 code 换票。 */
        OAUTH,

        /** Cookie 登录：浏览器登录后从 WebView 取 cookie 换票。 */
        COOKIE,
    }

    /**
     * 默认模型 id。空串表示「没有默认，必须显式指定」。
     *
     * 不设成必填：有些渠道的模型表完全来自上游，本地写死一个默认值
     * 会在上游改名后静默失效。
     */
    val defaultModel: String get() = ""

    companion object {
        /**
         * 固定寿命渠道的续期提前量。
         *
         * FIXED 类渠道（如 CodeArts 的 STS 临时票）寿命是上游写死的，
         * 到期即失效、无法延长。这类渠道的续期要在**到期前**发起，
         * 提前量取寿命的一成 —— 寿命越短提前越少，避免刚拿到就续。
         *
         * 下限 60 秒：寿命极短（如 5 分钟）时一成只有 30 秒，
         * 不够一次网络往返，所以兜到 1 分钟。
         */
        fun fixedGraceMs(lifespanMs: Long): Long {
            if (lifespanMs <= 0) return 60_000L
            return (lifespanMs / 10).coerceAtLeast(60_000L)
        }
    }
}

/**
 * 对话能力。
 *
 * 实现者的职责只有两件：**把 [JSONObject] 变成上游能懂的请求**，
 * 以及**把上游的响应流原样交回来**。流式解析、SSE 拆帧、错误分类
 * 都由上层统一处理 —— 15 个渠道各写一遍 SSE 解析正是旧项目最贵的一类重复。
 */
interface ChatChannel : Channel {

    /**
     * 发起一次对话。
     *
     * @param account 用哪个账号的凭据。
     * @param body OpenAI 格式的请求体，**已经是上游能接受的内容**（模型名、参数都已归一）。
     *             实现者不应再改写其中任何字段 —— 用户的参数就是用户的参数。
     *
     *             **例外**：渠道可因上游硬约束做最小改写（如 AutoClaw 要求 max_tokens≥10000、
     *             首条 system 必须带身份前缀），但必须在代码里注释注明实测依据，
     *             且只改「不改就必然失败」的字段，不改用户显式设置的值。
     * @return 成功时给出响应流；失败时给出结构化的错误。
     */
    suspend fun chat(account: Account, body: JSONObject): ChatResult
}

/** 对话结果。 */
sealed interface ChatResult {
    /**
     * 上游开始返回数据。调用方负责读完并关闭 [stream]。
     *
     * 只交出流，不解析 —— 解析逻辑全渠道共用一份。
     *
     * **例外**：上游返回的不是 OpenAI 形状时（如 TRAE 的私有 SOLO SSE），
     * 渠道必须在内部转成 OpenAI chunk 再交出。Forwarder 只做透传，不做协议转换。
     */
    data class Streaming(
        val stream: java.io.InputStream,
        val contentType: String?,
        /** 上游原样响应头，用于取 `Retry-After` 之类的限流提示。 */
        val headers: Map<String, String> = emptyMap(),
    ) : ChatResult

    /**
     * 失败。[code] 是 HTTP 状态码（-1 表示没走到网络层），
     * [kind] 是**结构化分类**，界面按它决定颜色与文案，不许去 contains 上游原文。
     */
    data class Failed(
        val code: Int,
        val kind: ErrorKind,
        val message: String,
        /** 上游原始响应体，仅用于日志与排障。 */
        val raw: String = "",
        /** 上游给的限流重置提示。 */
        val retryAfter: String? = null,
    ) : ChatResult
}

/**
 * 错误分类。**一个状态一个判定入口**：界面读这个枚举，不读文案。
 *
 * 上游改一个字（「token 过期」→「凭证过期」），靠 contains 判断的实现立即失效，
 * 所有失效账号会显示成正常。旧项目吃过这个亏。
 */
enum class ErrorKind {
    /** 额度用尽 / 积分不足。 */
    Quota,

    /** 账号被上游封禁或策略拦截。 */
    PolicyBlocked,

    /** 客户端指纹被拒（UA、设备信息不符）。 */
    ClientFingerprint,

    /** 凭据失效，需要重新登录。 */
    AuthInvalid,

    /** 整体限流。 */
    RateLimited,

    /** 单个模型限流。 */
    ModelRateLimited,

    /** 上游排队中，稍后重试可能成功。 */
    Queued,

    /** 模型已下线或不可用。 */
    ModelGone,

    /** 参数错误（我们自己发错了）。 */
    ParamError,

    /** 认不出的错误。 */
    Unknown,
}

/**
 * 凭据能力：登录、续期、额度、签到。
 *
 * 这些是「账号的生命周期」，与「怎么发对话」无关 —— 一个渠道可能有凭据
 * 但没有对话（比如只用来查额度的），也可能有对话但没有续期（凭据长期有效）。
 */
interface CredentialChannel : Channel {

    /**
     * 续期。返回新的 [Account]，**调用方负责写回账号池**。
     *
     * 返回 null 表示这个渠道不需要续期（凭据长期有效）。
     * 抛异常表示续期失败 —— 异常类型决定是否重试（见 [RefreshFailure]）。
     */
    suspend fun refresh(account: Account): Account? = null

    /**
     * 查询额度。返回 null 表示这个渠道不提供额度信息。
     *
     * 不许编造：查不到就是 null，界面显示「上游不告知」。
     */
    suspend fun credits(account: Account): Credits? = null

    /**
     * 每日签到。返回 null 表示这个渠道没有签到。
     *
     * **不做自动重试** —— 签到是写操作，重试可能重复领取。
     */
    suspend fun checkin(account: Account): CheckinResult? = null

    /** 凭据到期时间（毫秒）。0 表示永久有效或未知。 */
    fun expiresAt(account: Account): Long = 0L
}

/** 额度快照。 */
data class Credits(
    val total: Double,
    val unit: String,
    /** 各子包的明细，没有就留空。 */
    val packages: List<CreditPackage> = emptyList(),
)

typealias CreditPackage = com.ribbon.gateway.store.CreditSummary.Package

/*
 * 关于 CreditPackage 与 CreditSummary.Package
 *
 * 两者字段完全相同（name / remaining / total / used / unit），原本是重复定义，
 * 导致「渠道返回 CreditPackage、UI 拿 CreditSummary.Package」的类型不匹配。
 * 这里把 CreditPackage 声明为**类型别名**指向 CreditSummary.Package：
 * · 所有渠道实现（17 个文件用 CreditPackage）不用改
 * · 存储与 UI 侧统一用 CreditSummary.Package（带 fraction 派生属性）
 * · 新增字段只需改 CreditSummary.Package 一处
 */

/** 签到结果。 */
sealed interface CheckinResult {
    /** 领取成功。[credit] 是本次获得的量，0 表示上游没告知具体数值。 */
    data class Claimed(val credit: Double = 0.0, val unit: String = "") : CheckinResult

    /** 今天已经领过了。这是正常状态，不是错误。 */
    data object AlreadyClaimed : CheckinResult

    /** 这个账号不参与签到活动（不是积分计费账号 / 没下发活动）。 */
    data class NotEligible(val reason: String) : CheckinResult

    /** 失败。 */
    data class Failed(val message: String) : CheckinResult
}

/**
 * 续期失败的类型。决定调度器要不要重试、重试间隔多长。
 *
 * 分开的理由：网络抖动该快速重试（60 秒），凭据彻底失效则重试一万次也没用。
 * 混成一个异常会导致「refresh_token 已废还在每分钟重试」这种无意义请求。
 */
sealed class RefreshFailure(message: String) : Exception(message) {
    /** 网络层失败（DNS / 连接 / 代理）。快速重试。 */
    class Network(message: String) : RefreshFailure(message)

    /** 凭据彻底失效。**不重试**，需要用户重新登录。 */
    class TokenExpired(message: String) : RefreshFailure(message)

    /** 其他失败（上游 5xx、解析失败）。慢速重试。 */
    class Other(message: String) : RefreshFailure(message)
}
