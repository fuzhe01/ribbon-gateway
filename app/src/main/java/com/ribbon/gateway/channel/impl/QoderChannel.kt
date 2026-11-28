package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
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
 * Qoder，端点为国内集群。
 *
 * | 用途 | 方法 | URL |
 * |---|---|---|
 * | 对话 | POST | `gateway.qoder.com.cn/v1/chat/completions` |
 * | 额度 | GET | `openapi.qoder.com.cn/sash/api/v2/me/usage` |
 * | 活动列表 | GET | `openapi.qoder.com.cn/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT` |
 * | 领取 | POST | `openapi.qoder.com.cn/sash/api/v1/me/campaigns/{id}/claim` |
 * | 用户信息 | GET | `openapi.qoder.com.cn/api/v1/userinfo` |
 * | 续期 | POST | `openapi.qoder.com.cn/api/v1/deviceToken/refresh` |
 * | 登录初始化 | POST | `qoder.com.cn/app/auth/aliyun/init` |
 * | 回调换票 | POST | `qoder.com.cn/app/auth/aliyun/callback?client_id=xxx` |
 *
 * 登录：阿里云 SSO，回调 scheme 为 `qoder-mobile://sso/callback`。
 * SASH 接口带 cosy-clienttype / cosy-version / cosy-machineos 三个头。
 */
object QoderChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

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

    override val id = "qoder"
    override val displayName = "Qoder"
    override val vendor = "阿里云 · 国际"
    override val brandColor = 0xFF3B82F6
    /** OAuth 登录：SSO 授权页授权后回调 `qoder-mobile://sso/callback` 换票。 */
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "qoder-default"

    /** 对话网关。 */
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
            id, "loginClientId", "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"
        )

    /** 登录页面域名。 */
    private val WEB: String
        get() = ChannelTuning.str(id, "webHost", "https://qoder.com.cn")

    /** 移动端 SSO 回调 scheme，同时作为 WebView 的回调前缀。 */
    private val REDIRECT_URI: String
        get() = ChannelTuning.str(id, "redirectUri", "qoder-mobile://sso/callback")

    // ── 端点路径（可调参）──────────────────────────────────────────

    private val EP_CHAT_PATH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    private val EP_USAGE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/sash/api/v2/me/usage")

    private val EP_CAMPAIGNS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT")

    private val EP_CAMPAIGN_CLAIM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/sash/api/v1/me/campaigns/{id}/claim")

    private val EP_NOTIFICATION_READ: String
        get() = ChannelTuning.str(id, "epNotifRead", "/sash/api/v1/me/notifications/{id}/read")

    /** 用户信息：登录后取 uid / 昵称 / 组织。 */
    private val EP_USERINFO: String
        get() = ChannelTuning.str(id, "epUserinfo", "/api/v1/userinfo")

    private val EP_REFRESH_PATH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/v1/deviceToken/refresh")

    private val EP_LOGIN_INIT: String
        get() = ChannelTuning.str(id, "epLoginInit", "/app/auth/aliyun/init")

    private val EP_LOGIN_CALLBACK: String
        get() = ChannelTuning.str(id, "epLoginCallback", "/app/auth/aliyun/callback")

    /** 最近一次 startLogin 拿到的 state，供回调缺 state 时使用。 */
    @Volatile private var pendingState: String = ""

    /**
     * 发起登录：`POST /app/auth/aliyun/init` body `{client_id, redirect_uri}`
     * → `{state, nonce, expires_in}`，再拼阿里云 SSO 授权页地址。
     *
     * state 有效期 10 分钟。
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
            RLog.e("Qoder", "登录初始化失败 HTTP " + code + " " + text.take(150))
            return null
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val state = o.optString("state")
        if (state.isEmpty()) {
            RLog.e("Qoder", "登录初始化响应缺少 state")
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
            RLog.e("Qoder", "换取 token 失败 HTTP " + httpCode + " " + text.take(150))
            return null
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val access = o.optString("device_token")
            .ifEmpty { o.optString("token") }
            .ifEmpty { o.optString("access_token") }
        if (access.isEmpty()) {
            RLog.e("Qoder", "换取 token 响应缺少 device_token")
            return null
        }
        val expires = parseIsoTime(o.optString("expires_at"))
        val refreshExpires = parseIsoTime(o.optString("refresh_token_expires_at"))
        val provisionalUid = o.optString("user_id").ifEmpty { o.optString("userId") }
            .ifEmpty { "qoder-" + access.take(16) }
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
                RLog.w("Qoder", "登录回调里没有 code")
                return@withContext null
            }
            val state = queryParam(callbackUrl, "state").ifEmpty { pendingState }
            if (state.isEmpty()) {
                RLog.w("Qoder", "登录回调里没有 state，请重新发起登录")
                return@withContext null
            }
            exchangeLoginCode(code, state, nickname)
        }

    /** OAuth 入口：拿授权地址与回调前缀。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val started = startLogin() ?: error("Qoder 登录初始化失败")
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
            RLog.w("Qoder", "用户信息查询失败 HTTP $code")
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

    /** 额度查询用的 cosy-clienttype。 */
    private val CLIENT_TYPE_USAGE: String
        get() = ChannelTuning.str(id, "clientTypeUsage", "10")

    /** 活动/签到用的 cosy-clienttype。 */
    private val CLIENT_TYPE_CAMPAIGN: String
        get() = ChannelTuning.str(id, "clientTypeCampaign", "12")

    /** 对话请求的 UA。 */
    private val CHAT_UA: String
        get() = ChannelTuning.str(id, "ua.chat", "qoder")

    /** cosy 协议版本。 */
    private val COSY_VERSION: String
        get() = ChannelTuning.str(id, "cosyVersion", "0.11.0")

    /** cosy 机器系统标识。 */
    private val COSY_MACHINE_OS: String
        get() = ChannelTuning.str(id, "cosyMachineOs", "android")

    /** 阿里云 SSO 登录页。 */
    private val SSO_LOGIN_PAGE: String
        get() = ChannelTuning.str(id, "ssoLoginPage",
            "https://account.aliyun.com/login/login_aliyun.htm")

    /** 同实名其他账号已领取的失败码。 */
    private const val SAME_PERSON_ALREADY_CLAIMED = "SAME_PERSON_ALREADY_CLAIMED"

    /** 对话请求头。 */
    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to CHAT_UA,
    )

    /** 发一次对话请求，成功交出上游响应流。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT_PATH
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
                val body = resp.body
                if (body == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = body.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Qoder", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询：GET `/sash/api/v2/me/usage`。
     *
     * `displayMode == "enterprise"` 返回 null；其余读 qoderUsage 下的
     * userQuota / addOnQuota / dedicatedResourcePackages[]。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = SASH + EP_USAGE
        try {
            val req = Request.Builder()
                .url(url)
                .headers(sashHeaders(account, CLIENT_TYPE_USAGE).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optString("displayMode") == "enterprise") return@withContext null
            val usage = o.optJSONObject("qoderUsage") ?: return@withContext null

            val packages = mutableListOf<CreditPackage>()
            toPackage("套餐额度", usage.optJSONObject("userQuota"))?.let { packages.add(it) }
            toPackage("资源包", usage.optJSONObject("addOnQuota"))?.let { packages.add(it) }
            usage.optJSONArray("dedicatedResourcePackages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val name = item.optString("name").ifEmpty { "专属资源包" }
                    toPackage(name, item)?.let { packages.add(it) }
                }
            }
            if (packages.isEmpty()) return@withContext null
            Credits(
                total = packages.sumOf { it.remaining },
                unit = packages.first().unit,
                packages = packages,
            )
        } catch (e: Exception) {
            RLog.e("Qoder", "查询额度失败", e)
            null
        }
    }

    /** 把上游的 quota 对象转成 [CreditPackage]。缺字段时返回 null。 */
    private fun toPackage(name: String, quota: JSONObject?): CreditPackage? {
        if (quota == null) return null
        val total = quota.optDouble("total", -1.0)
        val used = quota.optDouble("used", -1.0)
        val remainingRaw = quota.optDouble("remaining", -1.0)
        if (total < 0 && used < 0 && remainingRaw < 0) return null
        val totalValue = total.coerceAtLeast(0.0)
        val usedValue = used.coerceAtLeast(0.0)
        val remaining = if (remainingRaw >= 0) remainingRaw else (totalValue - usedValue).coerceAtLeast(0.0)
        return CreditPackage(
            name = name,
            remaining = remaining,
            total = totalValue,
            used = usedValue,
            unit = quota.optString("unit").ifEmpty { "credits" },
        )
    }

    /**
     * 每日签到：查 `/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT`，
     * 找 claimStatus 为 CLAIMABLE 的活动后 POST `.../campaigns/{id}/claim`。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val listUrl = SASH + EP_CAMPAIGNS
            val listReq = Request.Builder()
                .url(listUrl)
                .headers(sashHeaders(account, CLIENT_TYPE_CAMPAIGN).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listText = listResp.body?.string().orEmpty()
            val listCode = listResp.code
            listResp.close()
            if (listCode !in 200..299) {
                return@withContext CheckinResult.Failed("活动列表查询失败 HTTP $listCode")
            }
            val o = runCatching { JSONObject(listText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val campaigns = o.optJSONArray("campaigns") ?: o.optJSONArray("data")
                ?: return@withContext CheckinResult.NotEligible("无活动列表")

            // 逐条扫描活动：取可领的，同时记下已领与同实名已领
            var target: JSONObject? = null
            var alreadyClaimed = false
            for (i in 0 until campaigns.length()) {
                val c = campaigns.optJSONObject(i) ?: continue
                if (c.optString("actionType") != "CLAIM_BENEFIT") continue
                when (c.optString("claimStatus")) {
                    "CLAIMABLE", "AVAILABLE" -> if (target == null) target = c
                    "CLAIMED", "CONFIRMED" -> alreadyClaimed = true
                    "BLOCKED" -> if (c.optString("failureCode") == SAME_PERSON_ALREADY_CLAIMED) {
                        alreadyClaimed = true
                    }
                }
            }
            if (target == null) {
                return@withContext if (alreadyClaimed) CheckinResult.AlreadyClaimed
                else CheckinResult.NotEligible("当前无可领取活动")
            }

            // 领取
            val campaignId = target.optString("campaignId").ifEmpty { target.optString("id") }
            if (campaignId.isEmpty()) return@withContext CheckinResult.Failed("活动缺少 campaignId")
            val claimUrl = SASH + EP_CAMPAIGN_CLAIM.replace("{id}", campaignId)
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(sashHeaders(account, CLIENT_TYPE_CAMPAIGN).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode: ${claimText.take(150)}")
            }
            // 领取响应：顶层 benefit.amount 是本次获得的额度
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("领取响应非 JSON")

            // replayed=true 表示重放，按已领取处理
            if (claimO.optBoolean("replayed", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            when (claimO.optString("status")) {
                "CLAIMED", "CONFIRMED", "CONSUMED" -> Unit
                else -> return@withContext CheckinResult.Failed(
                    "领取状态异常：" + claimO.optString("status")
                )
            }
            val gained = claimO.optJSONObject("benefit")?.optDouble("amount", 0.0) ?: 0.0

            // 标记站内信已读，只是消红点，失败不影响签到结果
            runCatching {
                val readUrl = SASH + EP_NOTIFICATION_READ.replace("{id}", campaignId)
                val readReq = Request.Builder()
                    .url(readUrl)
                    .headers(sashHeaders(account, CLIENT_TYPE_CAMPAIGN).toHeaders())
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(readReq).execute().close()
            }.onFailure {
                RLog.w("Qoder", "标记通知已读失败，不影响签到：" + it.message)
            }

            CheckinResult.Claimed(credit = gained, unit = "credits")
        } catch (e: Exception) {
            RLog.e("Qoder", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * 续期：POST `/api/v1/deviceToken/refresh`，Bearer 旧 access_token + body `{refresh_token}`。
     *
     * 响应 `device_token` / `refresh_token` / `expires_at` / `refresh_token_expires_at`，
     * refresh_token 会轮换，返回的账号由调用方立即落盘。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            RLog.w("Qoder", "无 refresh_token，跳过续期")
            return@withContext null
        }
        val url = SASH + EP_REFRESH_PATH
        val body = JSONObject().put("refresh_token", rt).toString()

        val req = Request.Builder()
            .url(url)
            .headers(
                mapOf(
                    "Authorization" to "Bearer " + account.accessToken,
                    "Content-Type" to "application/json; charset=utf-8",
                    "User-Agent" to UA,
                ).toHeaders()
            )
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            // 网络层失败 → 可重试
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        if (code !in 200..299) {
            // 401/403 说明 refresh_token 也废了 → 终态，不重试
            if (code == 401 || code == 403) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                    "续期被拒 HTTP " + code + "，需重新登录"
                )
            }
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }

        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")

        // 字段名是 device_token 不是 access_token
        val newAccess = o.optString("device_token")
        if (newAccess.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 device_token")
        }
        val newRefresh = o.optString("refresh_token").ifEmpty { rt }

        account.copy(
            accessToken = newAccess,
            refreshToken = newRefresh,
            expiresAtMs = parseIsoTime(o.optString("expires_at")),
            refreshExpiresAtMs = parseIsoTime(o.optString("refresh_token_expires_at")),
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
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

    /**
     * SASH 接口请求头：Bearer + cosy-clienttype / cosy-version / cosy-machineos + UA。
     *
     * @param clientType cosy-clienttype 取值，额度查询与活动/签到不同。
     */
    private fun sashHeaders(account: Account, clientType: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${account.accessToken}",
        "cosy-clienttype" to clientType,
        "cosy-version" to COSY_VERSION,
        "cosy-machineos" to COSY_MACHINE_OS,
        "User-Agent" to UA,
    )
}
