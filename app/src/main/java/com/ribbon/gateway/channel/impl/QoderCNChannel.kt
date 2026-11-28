package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Qoder 国内版（阿里云）。
 *
 * ## 端点（对照 channel-roster.ts）
 * - 域名：国内端点（pack.js 里 qodercn 的端点）
 * - 登录：OAuth（阿里云 SSO，与 Qoder 国际版同源，回调 scheme 共用）
 * - 额度：claim（每日 100 Credits）
 *
 * 与 Qoder 国际版同构，端点独立。
 */
object QoderCNChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(
            daily = true,
            repeatable = true,
            activityScoped = true,
        ),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "qodercn"

    /** 复用 ic_ch_qoder：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_qoder"
    override val displayName = "Qoder"
    override val vendor = "阿里云 · 国内"
    override val brandColor = 0xFF7A6CF0
    /** OAuth 登录：SSO 授权页授权后回调 `qoder-mobile://sso/callback` 换票。 */
    override val loginKind = Channel.LoginKind.OAUTH

    /**
     * 主域名。
     *
     * 与 [QoderChannel] 同域名但独立配置：国内版和国际版
     * 将来可能分家，各留一个键才能分别改。
     */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://gateway.qoder.com.cn")

    /** SASH 接口域名：额度、活动、签到、续期、用户信息。 */
    private val SASH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://openapi.qoder.com.cn")

    /** 移动端 UA，用于登录、续期和 SASH 接口。 */
    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "okhttp/4.12.0 QoderCNMobile/0.11.0")

    /** 登录用的 client_id。 */
    private val LOGIN_CLIENT_ID: String
        get() = ChannelTuning.str(
            id, "loginClientId", "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa"
        )

    /** 登录页面域名。 */
    private val WEB: String
        get() = ChannelTuning.str(id, "webHost", "https://qoder.com.cn")

    /** 移动端 SSO 回调 scheme，同时作为 WebView 的回调前缀。 */
    private val REDIRECT_URI: String
        get() = ChannelTuning.str(id, "redirectUri", "qoder-mobile://sso/callback")

    /** 对话网关路径。 */
    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    /** 用户信息：登录后取 uid / 昵称 / 组织。 */
    private val EP_USERINFO: String
        get() = ChannelTuning.str(id, "epUserinfo", "/api/v1/userinfo")

    /** 续期端点。 */
    private val EP_REFRESH_PATH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/v1/deviceToken/refresh")

    /** 登录初始化端点。 */
    private val EP_LOGIN_INIT: String
        get() = ChannelTuning.str(id, "epLoginInit", "/app/auth/aliyun/init")

    /** 登录回调换票端点。 */
    private val EP_LOGIN_CALLBACK: String
        get() = ChannelTuning.str(id, "epLoginCallback", "/app/auth/aliyun/callback")

    /** 阿里云 SSO 登录页。 */
    private val SSO_LOGIN_PAGE: String
        get() = ChannelTuning.str(id, "ssoLoginPage",
            "https://account.aliyun.com/login/login_aliyun.htm")

    /** 最近一次 startLogin 拿到的 state，供回调缺 state 时使用。 */
    @Volatile private var pendingState: String = ""

    /**
     * 发起登录：`POST /app/auth/aliyun/init` body `{client_id, redirect_uri}`
     * → `{state, nonce, expires_in}`，再拼阿里云 SSO 授权页地址。
     *
     * 阻塞网络调用，只能在 IO 协程里调。state 有效期 10 分钟。
     *
     * @return (state, 授权 URL)。失败返回 null。
     */
    fun startLogin(): Pair<String, String>? {
        val body = JSONObject()
            .put("client_id", LOGIN_CLIENT_ID)
            .put("redirect_uri", REDIRECT_URI)
            .toString()
        val req = Request.Builder()
            .url(WEB + EP_LOGIN_INIT)
            .headers(
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "User-Agent" to UA,
                ).toHeaders()
            )
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            RLog.e("QoderCN", "登录初始化失败 HTTP " + code + " " + text.take(150))
            return null
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val state = o.optString("state")
        if (state.isEmpty()) {
            RLog.e("QoderCN", "登录初始化响应缺少 state")
            return null
        }
        val nonce = o.optString("nonce")

        // 阿里云 SSO 授权页，回调由 WebLoginActivity 按 REDIRECT_URI 前缀拦截
        val ssoUrl = buildString {
            append(SSO_LOGIN_PAGE)
            append("?ft=sso_app_sms_login")
            append("&log_channel=indep")
            append("&log_platform=app")
            append("&login_log_entrance=official_new")
            append("&redirect_uri=").append(java.net.URLEncoder.encode(REDIRECT_URI, "UTF-8"))
            append("&state=").append(java.net.URLEncoder.encode(state, "UTF-8"))
            if (nonce.isNotEmpty()) {
                append("&nonce=").append(java.net.URLEncoder.encode(nonce, "UTF-8"))
            }
            append("&client_id=").append(LOGIN_CLIENT_ID)
        }
        pendingState = state
        return state to ssoUrl
    }

    /**
     * 用回调里的 code + state 换 token。
     *
     * `POST /app/auth/aliyun/callback?client_id=xxx` body `{code, state}`
     * → `{device_token, refresh_token, expires_at, refresh_token_expires_at}`，
     * 随后查用户信息补 uid / 昵称 / 组织。
     *
     * @return 成功返回 Account，失败 null。
     */
    fun exchangeLoginCode(code: String, state: String, nickname: String): Account? {
        val body = JSONObject().put("code", code).put("state", state).toString()
        val req = Request.Builder()
            .url(WEB + EP_LOGIN_CALLBACK + "?client_id=" + LOGIN_CLIENT_ID)
            .headers(
                mapOf(
                    "Content-Type" to "application/json; charset=utf-8",
                    "User-Agent" to UA,
                ).toHeaders()
            )
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val httpCode = resp.code
        resp.close()
        if (httpCode !in 200..299) {
            RLog.e("QoderCN", "换取 token 失败 HTTP " + httpCode + " " + text.take(150))
            return null
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val access = o.optString("device_token")
            .ifEmpty { o.optString("token") }
            .ifEmpty { o.optString("access_token") }
        if (access.isEmpty()) {
            RLog.e("QoderCN", "换取 token 响应缺少 device_token")
            return null
        }
        val expires = parseIsoTime(o.optString("expires_at"))
        val refreshExpires = parseIsoTime(o.optString("refresh_token_expires_at"))
        val provisionalUid = o.optString("user_id").ifEmpty { o.optString("userId") }
            .ifEmpty { "qodercn-" + access.take(16) }
        val provisionalNick = o.optString("user_name").ifEmpty { o.optString("userName") }
            .ifEmpty { nickname }

        val info = fetchUserinfo(access)
        val uid = info?.optString("user_id").orEmpty()
            .ifEmpty { info?.optString("userId").orEmpty() }
            .ifEmpty { provisionalUid }
        val nick = info?.optString("user_name").orEmpty()
            .ifEmpty { info?.optString("userName").orEmpty() }
            .ifEmpty { provisionalNick }
        val orgId = info?.optString("organization_id").orEmpty()
        val orgName = info?.optString("organization_name").orEmpty()

        return Account(
            uid = uid,
            provider = id,
            nickname = nick,
            accessToken = access,
            refreshToken = o.optString("refresh_token"),
            expiresAtMs = expires,
            refreshExpiresAtMs = refreshExpires,
            issuedAtMs = TimeSource.millis(),
            enterpriseId = if (orgId.isNotEmpty() || orgName.isNotEmpty()) "$orgId|$orgName" else "",
            enabled = true,
        )
    }

    /**
     * 从 SSO 回调 URL 取 code / state 并换票。
     *
     * @param callbackUrl 形如 `qoder-mobile://sso/callback?code=xxx&state=yyy`。
     */
    suspend fun loginFromCallback(callbackUrl: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val code = queryParam(callbackUrl, "code")
            if (code.isEmpty()) {
                RLog.w("QoderCN", "登录回调里没有 code")
                return@withContext null
            }
            val state = queryParam(callbackUrl, "state").ifEmpty { pendingState }
            if (state.isEmpty()) {
                RLog.w("QoderCN", "登录回调里没有 state，请重新发起登录")
                return@withContext null
            }
            exchangeLoginCode(code, state, nickname)
        }

    /** OAuth 入口：拿授权地址与回调前缀。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val started = startLogin() ?: error("QoderCN 登录初始化失败")
        OAuthStart(
            authUrl = started.second,
            callbackPrefix = REDIRECT_URI,
            waitForCallback = true,
        )
    }

    /** OAuth 完成：用回调 URL 换账号。 */
    override suspend fun complete(payload: String?): Account? =
        loginFromCallback(payload.orEmpty(), displayName)

    /** 查用户信息，返回上游原始 JSON；失败返回 null。 */
    private fun fetchUserinfo(accessToken: String): JSONObject? {
        val req = Request.Builder()
            .url(SASH + EP_USERINFO)
            .headers(
                mapOf(
                    "Authorization" to "Bearer $accessToken",
                    "Accept" to "application/json, text/plain, */*",
                    "User-Agent" to UA,
                ).toHeaders()
            )
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            RLog.w("QoderCN", "用户信息查询失败 HTTP $code")
            return null
        }
        return runCatching { JSONObject(text) }.getOrNull()
    }

    /** URL 查询参数取值，取不到返回空串。 */
    private fun queryParam(url: String, key: String): String {
        val q = url.indexOf('?')
        if (q < 0) return ""
        val query = url.substring(q + 1).substringBefore('#')
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0 || pair.substring(0, eq) != key) continue
            return runCatching {
                java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrDefault(pair.substring(eq + 1))
        }
        return ""
    }

    /**
     * 时间转毫秒。支持 ISO 串与秒/毫秒时间戳；解析失败按 30 天后兜底。
     */
    private fun parseIsoTime(raw: String): Long {
        if (raw.isEmpty()) return TimeSource.millis() + 30L * 86_400_000L
        raw.toLongOrNull()?.let { n ->
            if (n <= 0L) return TimeSource.millis() + 30L * 86_400_000L
            return if (n < 1_000_000_000_000L) n * 1000L else n
        }
        return runCatching {
            java.time.Instant.parse(raw).toEpochMilli()
        }.getOrElse {
            runCatching {
                java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            }.getOrElse { TimeSource.millis() + 30L * 86_400_000L }
        }
    }

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to "qoder",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val respBody = resp.body
                if (respBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = respBody.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("QoderCN", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 国内版与国际版端点相同（gateway.qoder.com.cn/sash/...），
     * 直接复用 [QoderChannel] 的逻辑，避免复制粘贴。
     */
    override suspend fun credits(account: Account): Credits? =
        QoderChannel.credits(account)

    /**
     * 每日签到（每日 100 Credits）。
     *
     * 活动端点与国际版一致，复用 [QoderChannel.checkin]。
     */
    override suspend fun checkin(account: Account): CheckinResult? =
        QoderChannel.checkin(account)

    /**
     * 续期。
     *
     * 国内版与国际版共用 openapi.qoder.com.cn 的续期端点，
     * 直接委托 [QoderChannel.refresh]。
     */
    override suspend fun refresh(account: Account): Account? =
        QoderChannel.refresh(account)
}
