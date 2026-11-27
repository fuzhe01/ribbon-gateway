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
 * Qoder（国内版）。
 *
 * ## 端点（全部经 HAR 抓包 + 真实账号实测确认）
 *
 * | 用途 | 方法 | URL |
 * |---|---|---|
 * | 对话 | POST | `gateway.qoder.com.cn/v1/chat/completions` |
 * | 额度 | GET | `openapi.qoder.com.cn/sash/api/v2/me/usage` |
 * | 活动列表 | GET | `openapi.qoder.com.cn/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT` |
 * | 领取 | POST | `openapi.qoder.com.cn/sash/api/v1/me/campaigns/{id}/claim` |
 * | 用户信息 | GET | `qoder.com.cn/api/v1/userinfo` |
 *
 * ## 域名踩坑记录
 * 三个域名各有分工，混用会失败：
 * - `gateway.qoder.com.cn` → **对话专用**。拿它查额度会 404
 * - `qoder.com.cn` → 网页端，要阿里系签名头。直接调会 401 `missing cookie header`
 * - `openapi.qoder.com.cn` → **移动端 API**，带 Bearer 就能用
 *
 * ## 请求头
 * SASH 接口必须带三个 cosy 头，少了服务端不认：
 * - `cosy-clienttype`：额度查询 10，活动/签到 12
 * - `cosy-version`：0.11.0
 * - `cosy-machineos`：android
 *
 * ## 登录流程（阿里云 SSO）
 * 1. `POST /app/auth/aliyun/init` body `{client_id, redirect_uri}` → 拿 `state` + `nonce`
 * 2. 浏览器打开阿里云 SSO 登录页，完成短信验证
 * 3. 回调 `qoder-mobile://sso/callback?code=xxx&state=xxx`
 * 4. `POST /app/auth/aliyun/callback?client_id=xxx` body `{code, state}` → 拿 token
 *
 * 返回字段：`device_token`（即 access_token）/ `refresh_token` /
 * `expires_at` / `refresh_token_expires_at`
 *
 * ## 签到实测
 * 每日 10:00 UTC+8 刷新，领 100 Credits，30 天有效。
 * 活动是**灰度下发**的：23 个真实账号里 6 个可领、4 个已领、13 个活动未下发。
 * 所以 `claimable` 顶层字段和逐条扫描都要看。
 *
 * 签到进的是 **addOnQuota**（资源包）而不是 userQuota（套餐）。
 * 实测：套餐额度用完的账号，签到是唯一额度来源。
 *
 * ## 续期（已实现，实测通过）
 *
 * 端点：`POST https://openapi.qoder.com.cn/api/v1/deviceToken/refresh`
 *
 * 请求 `Authorization: Bearer <旧 access_token>` + body `{refresh_token}`
 * → 返回新的 `device_token` + 新的 `refresh_token`。
 *
 * ### 踩过的坑（写下来免得重犯）
 * 一开始在 `qoder.com.cn` 上试，全部失败：
 * - `/app/auth/refresh` → 404
 * - `/api/v1/auth/refresh` → 400 CSRFInvalid
 * - `/api/v1/deviceToken/refresh` → 400 CSRFInvalid，配好 csrf cookie 后变 401
 *
 * 结论：**`qoder.com.cn` 是网页端，走 CSRF + cookie 体系；
 * `openapi.qoder.com.cn` 是移动端 API，走纯 Bearer**。
 * 同一个路径在两个域名上行为完全不同，这是最大的坑。
 *
 * 另外 `refresh_token` 会轮换 —— 响应里的新 drt 值必须立即落盘，
 * 旧的作废。不持久化的话下次续期必失败。
 */
object QoderChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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
    override val displayName = "Qoder 国际版"
    override val vendor = "阿里云"
    override val brandColor = 0xFF3B82F6
    /**
     * 登录方式是**浏览器 SSO**，不是设备码。
     *
     * 流程：init 拿 state → 打开阿里云 SSO 页 → 回调带 code → 换 token。
     * [StLoginDialog] 里 qoder 走的就是 BROWSER 分支并且单独处理了
     * startLogin/exchangeLoginCode。原来标 DEVICE_CODE 但没实现
     * DeviceCodeProtocol，会走到设备码面板然后报错。
     */
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "qoder-default"

    /** 对话网关。可调参：上游换域名时改 `host` 即可。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://gateway.qoder.com.cn")

    /**
     * SASH 接口域名。
     *
     * **与对话网关不同**：额度查询和活动/签到都走这里。
     *
     * 实测三个域名的结果：
     * - `gateway.qoder.com.cn` → 404（那是对话网关）
     * - `qoder.com.cn` → 401 `missing cookie header`（要阿里系签名）
     * - `openapi.qoder.com.cn` → **200，可用**
     *
     * 走 `authHost` 键：同渠道两个域名，必须能各改各的。
     */
    private val SASH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://openapi.qoder.com.cn")

    /** 移动端 UA。实测续期和 SASH 接口都认这个。 */
    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "okhttp/4.12.0 QoderCNMobile/0.11.0")

    /**
     * 登录用的 client_id。实测抓包值，所有 Qoder 客户端共用。
     *
     * 上游换注册应用时改这里，不必发版。
     */
    private val LOGIN_CLIENT_ID: String
        get() = ChannelTuning.str(id, "loginClientId", "c23680aa-aa43-4e55-9a1e-146c6d752cdd")

    /** 登录页面域名。注意这里用 qoder.com.cn 而不是 openapi。 */
    private val WEB: String
        get() = ChannelTuning.str(id, "webHost", "https://qoder.com.cn")

    /** 移动端 SSO 回调 scheme。 */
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

    private val EP_REFRESH_PATH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/v1/deviceToken/refresh")

    private val EP_LOGIN_INIT: String
        get() = ChannelTuning.str(id, "epLoginInit", "/app/auth/aliyun/init")

    private val EP_LOGIN_CALLBACK: String
        get() = ChannelTuning.str(id, "epLoginCallback", "/app/auth/aliyun/callback")

    /**
     * 发起登录：拿 state / nonce，并拼出 SSO 授权 URL。
     *
     * ## 实测流程
     * 1. `POST /app/auth/aliyun/init` body `{client_id, redirect_uri}`
     *    → `{state, nonce, expires_in: 600}`
     * 2. 浏览器打开 SSO URL，用户完成阿里云短信登录
     * 3. 回调 `qoder-mobile://sso/callback?code=xxx&state=xxx`
     * 4. [exchangeLoginCode] 用 code + state 换 token
     *
     * state 只有 10 分钟有效期，过期要重新发起。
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

        // 阿里云 SSO 授权页。redirect 指向 qoder 的回调，
        // 由 WebLoginActivity 拦截 qoder-mobile://sso/callback
        val ssoUrl = buildString {
            append("https://account.aliyun.com/login/login_aliyun.htm")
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
        return state to ssoUrl
    }

    /**
     * 用回调里的 code + state 换 token。
     *
     * `POST /app/auth/aliyun/callback?client_id=xxx` body `{code, state}`
     * → `{device_token, refresh_token, expires_at, refresh_token_expires_at}`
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
        if (access.isEmpty()) {
            RLog.e("Qoder", "换取 token 响应缺少 device_token")
            return null
        }
        val expires = parseIsoTime(o.optString("expires_at"))
        val refreshExpires = parseIsoTime(o.optString("refresh_token_expires_at"))

        // uid 用 token 前 16 位，登录时还拿不到 userinfo
        return Account(
            uid = "qoder-" + access.take(16),
            provider = id,
            nickname = nickname,
            accessToken = access,
            refreshToken = o.optString("refresh_token"),
            expiresAtMs = expires,
            refreshExpiresAtMs = refreshExpires,
            issuedAtMs = TimeSource.millis(),
            enabled = true,
        )
    }

    /** 额度查询用的 cosy-clienttype。 */
    private const val CLIENT_TYPE_USAGE = 10

    /** 活动/签到用的 cosy-clienttype。实测与额度查询不同。 */
    private const val CLIENT_TYPE_CAMPAIGN = 12

    /**
     * 对话请求的 UA。
     *
     * 与 [UA]（移动端 `okhttp/...`）不同：对话网关认裸 `qoder`，
     * 换成移动端 UA 会被判客户端类型不符。所以单独一个键。
     */
    private val CHAT_UA: String
        get() = ChannelTuning.str(id, "ua.chat", "qoder")

    /** cosy 协议版本。上游按它决定字段集，改错会被判协议不兼容。 */
    private val COSY_VERSION: String
        get() = ChannelTuning.str(id, "cosyVersion", "0.11.0")

    /** 声明自己是什么机器。上游据此决定下发哪套能力。 */
    private val COSY_MACHINE_OS: String
        get() = ChannelTuning.str(id, "cosyMachineOs", "android")

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to CHAT_UA,
    )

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
     * 额度查询。
     *
     * 端点：GET https://openapi.qoder.com.cn/sash/api/v2/me/usage
     *
     * 响应结构：
     * - `displayMode == "enterprise"` → 企业号不提供额度，返回 null
     * - `qoderUsage.userQuota` → 套餐额度
     * - `qoderUsage.addOnQuota` → 资源包
     * - `qoderUsage.dedicatedResourcePackages[]` → 专属资源包
     *
     * 每个 quota 字段含 total / used / remaining / unit。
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
     * 每日签到。
     *
     * 端点：GET https://openapi.qoder.com.cn/sash/api/v1/me/campaigns?actionType=CLAIM_BENEFIT
     * 流程：查活动列表 → 找 actionType=="CLAIM_BENEFIT" 且 claimStatus=="CLAIMABLE" 的 → 领取
     *
     * ✅ 这是每日 100 Credits 的来源（roster 里 credits.claim=true）。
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

            // 顶层 claimable 是服务端算好的汇总（实测与逐条判断一致），
            // 但逐条扫描仍要做 —— 活动列表里可能同时有多个 CLAIM_BENEFIT。
            var target: JSONObject? = null
            var alreadyClaimed = false
            for (i in 0 until campaigns.length()) {
                val c = campaigns.optJSONObject(i) ?: continue
                if (c.optString("actionType") != "CLAIM_BENEFIT") continue
                when (c.optString("claimStatus")) {
                    "CLAIMABLE", "AVAILABLE" -> if (target == null) target = c
                    "CLAIMED", "CONFIRMED" -> alreadyClaimed = true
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
            // 实测响应结构（不是 data.amount，是顶层 benefit.amount）：
            // {"grantId":"...","status":"CLAIMED","replayed":false,
            //  "benefit":{"kind":"CREDITS","amount":100,...},
            //  "campaignId":"...","claimedAt":"...","expiresAt":"..."}
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("领取响应非 JSON")

            // replayed=true 表示这次是重放（之前已领过），不是新领取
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

            // 标记站内信已读（实测 POST 返回 204）。
            // **失败不影响签到结果** —— 这只是消红点，
            // 拿它把「签到成功」变成「签到失败」是错的。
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
     * 续期。
     *
     * 端点：`POST https://openapi.qoder.com.cn/api/v1/deviceToken/refresh`
     *
     * ## 实测确认（2026-11-27）
     *
     * 请求：
     * - Header `Authorization: Bearer <当前 access_token>`
     * - Body `{"refresh_token": "<refresh_token>"}`
     *
     * 响应：
     * ```json
     * {"device_token":"dt-xxx","refresh_token":"drt-yyy","token_type":"Bearer",
     *  "expires_at":"2026-12-27T15:20:46Z","refresh_token_expires_at":"2027-11-22T15:20:46Z"}
     * ```
     *
     * ## 三个坑
     * 1. **域名必须是 openapi**。`qoder.com.cn` 上同一路径会返回
     *    `401 User not authenticated` —— 因为那边走 CSRF + cookie 体系，
     *    openapi 走纯 Bearer。之前试错就卡在这里。
     * 2. **必须带旧 access_token 做 Bearer**。只传 refresh_token 也是 401。
     * 3. **refresh_token 会轮换**：响应里的 `drt-yyy` 是新的，
     *    旧的立即作废。必须立即持久化，否则下次续期必失败。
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

    /** ISO 时间串转毫秒。解析失败按 30 天兜底。 */
    private fun parseIsoTime(raw: String): Long {
        if (raw.isEmpty()) return TimeSource.millis() + 30L * 86_400_000L
        return runCatching {
            java.time.Instant.parse(raw).toEpochMilli()
        }.getOrElse { TimeSource.millis() + 30L * 86_400_000L }
    }

    /**
     * SASH 接口请求头。
     *
     * 对照实测抓包，**必须带这三个 cosy 头**，否则服务端不认：
     * - `cosy-clienttype`：额度查询用 10，活动/签到用 12
     * - `cosy-version`：客户端版本，写死 0.11.0
     * - `cosy-machineos`：android
     *
     * @param clientType 10 = 额度查询，12 = 活动/签到
     */
    private fun sashHeaders(account: Account, clientType: Int): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${account.accessToken}",
        "cosy-clienttype" to clientType.toString(),
        "cosy-version" to COSY_VERSION,
        "cosy-machineos" to COSY_MACHINE_OS,
        "User-Agent" to UA,
    )
}
