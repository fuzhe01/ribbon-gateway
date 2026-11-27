package com.ribbon.gateway.channel

/**
 * 渠道调参键。
 *
 * ## 用途
 * 上游端点和客户端标识经常变（UA 改版、接口换路径、版本号升级）。
 * 把它们做成可覆盖的键，用户不必等 App 更新就能修。
 *
 * ## 设计说明
 * 旧项目的 `ChannelTuning` 用 `@Volatile var source` 持有全局可变 lambda，
 * 而且缓存永不失效（只在 `invalidate()` 时清）。这套设计有两个问题：
 * - 测试之间状态串台
 * - 缓存与真实值可能长期不一致
 *
 * 这里改成**由 [ChannelTuningStore] 注入读取器**，且读值时不缓存 ——
 * 调参页一改就能立刻生效，不需要手动 invalidate。
 * 性能影响可忽略（SharedPreferences 读是内存操作）。
 */
object ChannelTuning {

    // ── 客户端标识 ──────────────────────────────────────────────────
    const val K_APP_VERSION = "appVersion"
    const val K_PLUGIN_VERSION = "pluginVersion"
    const val K_PLUGIN_VERSION_ALT = "pluginVersionAlt"
    const val K_IDE_VERSION = "ideVersion"
    const val K_IDE_VERSION_CODE = "ideVersionCode"
    const val K_UA = "ua"
    const val K_CLIENT_PLATFORM = "clientPlatform"

    // ── 域名 ────────────────────────────────────────────────────────
    const val K_HOST = "host"
    const val K_AUTH_HOST = "authHost"
    const val K_STS = "stsHost"

    // ── 端点路径 ────────────────────────────────────────────────────
    const val K_EP_CHAT = "epChat"
    const val K_EP_MODELS = "epModels"
    const val K_EP_CREDITS = "epCredits"
    const val K_EP_CHECKIN = "epCheckin"
    const val K_EP_CHECKIN_CLAIM = "epCheckinClaim"
    const val K_EP_CHECKIN_INFO = "epCheckinInfo"
    const val K_EP_TASKS = "epTasks"
    const val K_EP_TASK_COMPLETE = "epTaskComplete"
    const val K_EP_DRAW_STATUS = "epDrawStatus"
    const val K_EP_DRAW = "epDraw"
    const val K_EP_ACTIVITY_STATUS = "epActivityStatus"
    const val K_EP_REFRESH = "epRefresh"
    const val K_EP_API_KEYS = "epApiKeys"
    const val K_EP_STATUS = "epStatus"
    const val K_EP_WALLET = "epWallet"
    const val K_EP_TOKEN = "epToken"
    const val K_GATEWAY_HOST = "gatewayHost"
    const val K_CLIENT_ID = "clientId"
    const val K_ANTHROPIC_VERSION = "anthropicVersion"

    // ── OAuth 登录会话 ──────────────────────────────────────────────
    const val K_WEB_HOST = "webHost"
    const val K_REDIRECT_URI = "redirectUri"
    const val K_LOGIN_CLIENT_ID = "loginClientId"
    const val K_SSO_LOGIN_PAGE = "ssoLoginPage"
    const val K_EP_LOGIN_INIT = "epLoginInit"
    const val K_EP_LOGIN_CALLBACK = "epLoginCallback"
    const val K_EP_USERINFO = "epUserinfo"

    // ── 行为开关 ────────────────────────────────────────────────────
    const val K_READ_TIMEOUT = "readTimeout"
    const val K_SIGN_URI_TRAILING_SLASH = "signUriTrailingSlash"

    /**
     * 界面可见的全部调参键。
     *
     * **只放标准键，是有意的口径**：调参页按它过滤显示，
     * 所以「已改 N 项」只能数这些，否则 N 会大于页面上能看到的行数。
     *
     * 动态键（如某渠道的 `ua.market`）不在表里，由
     * [ChannelTuningStore.clear] 的前缀扫描清理（那边是全集口径）。
     */
    val K_ALL: List<String> = listOf(
        K_APP_VERSION, K_IDE_VERSION, K_IDE_VERSION_CODE, K_PLUGIN_VERSION, K_PLUGIN_VERSION_ALT,
        K_UA, K_CLIENT_PLATFORM,
        K_HOST, K_AUTH_HOST, K_STS, K_GATEWAY_HOST, K_CLIENT_ID,
        K_EP_CHAT, K_EP_MODELS, K_EP_CREDITS, K_EP_CHECKIN, K_EP_CHECKIN_CLAIM, K_EP_REFRESH,
        K_EP_CHECKIN_INFO, K_EP_TASKS, K_EP_TASK_COMPLETE, K_EP_DRAW_STATUS, K_EP_DRAW,
        K_EP_ACTIVITY_STATUS,
        K_EP_API_KEYS, K_EP_STATUS, K_EP_WALLET, K_EP_TOKEN, K_ANTHROPIC_VERSION,
        K_WEB_HOST, K_REDIRECT_URI, K_LOGIN_CLIENT_ID, K_SSO_LOGIN_PAGE,
        K_EP_LOGIN_INIT, K_EP_LOGIN_CALLBACK, K_EP_USERINFO,
        K_READ_TIMEOUT,
    )

    /** 键 → 中文标签。 */
    fun label(key: String): String = when (key) {
        K_APP_VERSION -> "客户端版本"
        K_IDE_VERSION -> "IDE 版本"
        K_IDE_VERSION_CODE -> "IDE 版本号 · 构建号"
        K_PLUGIN_VERSION -> "插件版本"
        K_PLUGIN_VERSION_ALT -> "票据插件版本"
        K_UA -> "User-Agent"
        K_CLIENT_PLATFORM -> "客户端平台"
        K_HOST -> "主接口域名"
        K_AUTH_HOST -> "鉴权域名"
        K_STS -> "凭证域名 STS"
        K_EP_CHAT -> "对话路径"
        K_EP_MODELS -> "模型列表路径"
        K_EP_CREDITS -> "积分路径"
        K_EP_CHECKIN -> "签到路径"
        K_EP_CHECKIN_CLAIM -> "签到领取路径"
        K_EP_CHECKIN_INFO -> "签到状态路径"
        K_EP_TASKS -> "活动任务路径"
        K_EP_TASK_COMPLETE -> "任务完成上报路径"
        K_EP_DRAW_STATUS -> "抽奖状态路径"
        K_EP_DRAW -> "抽奖路径"
        K_EP_ACTIVITY_STATUS -> "活动状态路径"
        K_EP_REFRESH -> "续期路径"
        K_EP_API_KEYS -> "换密钥路径"
        K_EP_STATUS -> "用户资料路径"
        K_EP_WALLET -> "钱包路径"
        K_EP_TOKEN -> "换票路径"
        K_GATEWAY_HOST -> "推理网关域名"
        K_CLIENT_ID -> "OAuth 客户端 ID"
        K_ANTHROPIC_VERSION -> "Anthropic 版本"
        K_WEB_HOST -> "登录页域名"
        K_REDIRECT_URI -> "OAuth 回调地址"
        K_LOGIN_CLIENT_ID -> "登录客户端 ID"
        K_SSO_LOGIN_PAGE -> "SSO 登录页"
        K_EP_LOGIN_INIT -> "登录初始化路径"
        K_EP_LOGIN_CALLBACK -> "登录回调路径"
        K_EP_USERINFO -> "用户信息路径"
        K_READ_TIMEOUT -> "读取超时 秒"
        K_SIGN_URI_TRAILING_SLASH -> "签名路径补尾斜杠"
        else -> key  // 动态键直接回显原始 key
    }

    /**
     * 读取器。由 [ChannelTuningStore] 注入。
     *
     * 返回 null 表示用户没有覆盖这个键。
     */
    @Volatile
    var reader: ((provider: String, key: String) -> String?)? = null

    /** 读字符串调参值。没有覆盖时返回 [fallback]。 */
    fun str(provider: String, key: String, fallback: String): String {
        val fromUser = runCatching { reader?.invoke(provider, key) }.getOrNull()
        return if (!fromUser.isNullOrBlank()) fromUser else fallback
    }

    /** 读整数调参值。解析失败返回 [fallback]。 */
    fun int(provider: String, key: String, fallback: Int): Int =
        str(provider, key, fallback.toString()).trim().toIntOrNull() ?: fallback

    /** 读布尔调参值。 */
    fun bool(provider: String, key: String, fallback: Boolean): Boolean =
        str(provider, key, fallback.toString()).trim().equals("true", ignoreCase = true)

    /**
     * 该渠道被用户改过的键（只数 [K_ALL] 里的）。
     *
     * 动态键不算进来 —— 它们不在调参页上，算进来会让「已改 N 项」
     * 与页面上能看到的行数对不上。
     */
    fun overriddenKeys(provider: String): List<String> {
        val r = reader ?: return emptyList()
        return K_ALL.filter { key ->
            runCatching { r(provider, key) }.getOrNull()?.isNotBlank() == true
        }
    }
}
