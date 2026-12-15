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
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Crypto
import com.ribbon.gateway.net.HuaweiSigner
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.BrowserLogin
import com.ribbon.gateway.channel.auth.DPop
import com.ribbon.gateway.channel.auth.OAuthLoopback
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.Pkce

/**
 * CodeArts（华为云）。
 *
 * 端点：对话 /api/v2/chat/completions，账号信息 /snap-manager/v1/statistics/plugin，
 * 活动 /v1/ops/delivery，领取 /v1/ops/claim，确认 /v1/ops/confirm。
 * 签名只覆盖 host / x-sdk-date / x-sdk-content-sha256 / x-security-token / content-type
 * 五个头，canonical URI 末尾补斜杠；UA 必须是 IDE 形状。
 */
object CodeArtsChannel : Channel, ChatChannel, CredentialChannel,
    com.ribbon.gateway.channel.ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = com.ribbon.gateway.channel.ChannelCapabilities(
        checkin = com.ribbon.gateway.channel.CheckinCapability(
            daily = true,
            repeatable = false,
            activityScoped = true,  // 活动按账号灰度下发
            autoDailyGrant = false,
        ),
        refresh = com.ribbon.gateway.channel.RefreshCapability(
            supported = true,
            oneShot = true,         // refresh_token 一次性
            lifespanMs = 2 * 3600_000L,  // 2 小时
            renewAtPercent = 50,
            mode = com.ribbon.gateway.channel.RefreshCapability.RefreshMode.STS,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsModelList = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = false,
        supportsReasoningEffort = false,
        stickySession = true,       // 会话按账号隔离
    )

    /** 从账号读华为云三元组：extra 优先，其次 accessToken 里的凭据 JSON。 */
    private fun credentialOf(account: Account): HuaweiSigner.Credential {
        val fromExtra = account.extra
        if (fromExtra.optString("ak").isNotEmpty()) {
            return HuaweiSigner.Credential(
                accessKey = fromExtra.optString("ak"),
                secretKey = fromExtra.optString("sk"),
                securityToken = fromExtra.optString("st"),
            )
        }
        // 回退：accessToken 是 JSON 时从中取
        val tokenJson = runCatching { JSONObject(account.accessToken) }.getOrNull()
        if (tokenJson != null) {
            return HuaweiSigner.Credential(
                accessKey = tokenJson.optString("ak"),
                secretKey = tokenJson.optString("sk"),
                securityToken = tokenJson.optString("st"),
            )
        }
        // 都取不到：返回空三元组，调用方会拿到 401 并标失效
        return HuaweiSigner.Credential("", "", "")
    }

    override val id = "codearts"
    override val displayName = "CodeArts"
    override val vendor = "华为云"
    override val brandColor = 0xFFC7000B
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "deepseek-v4.1-flash"

    /** 按 refresh_token 里的 IAM 用户名重算 uid，供导入旧包时收敛重复号。 */
    override fun canonicalUid(account: Account): String? {
        val rt = account.extra.optString("refresh_token").ifEmpty { account.refreshToken }
        if (rt.isEmpty()) return null
        return identityOf(rt)
    }

    /** SNAP 网关域名。参与 SDK-HMAC-SHA256 签名的 canonical request。 */
    private const val SNAP = "https://snap-access.cn-north-4.myhuaweicloud.com"

    /** STS 凭证域名。续期走它，与 SNAP 不同。 */
    private const val STS_HOST = "https://sts.cn-north-4.myhuaweicloud.com"

    private const val EP_CHAT = "/api/v2/chat/completions"

    private const val EP_ACCOUNT = "/snap-manager/v1/statistics/plugin"

    private const val EP_ACTIVITIES = "/v1/ops/delivery"

    private const val EP_CLAIM = "/v1/ops/claim"

    private const val EP_CONFIRM = "/v1/ops/confirm"

    private const val EP_MODELS = "/v1/model/builtin"

    /** 已领取/已到账/已消耗 —— 都算「今天领过了」。 */
    private val CLAIMED_STATUSES = listOf("CLAIMED", "CONFIRMED", "CONSUMED")

    /** 领取接口的业务码：40001 表示尚未到达权益刷新时间，即当天已领过。 */
    private val ALREADY_CLAIMED_CODES = listOf(40001)

    /** 总额指标名。其余三类是它的分项拆解，不重复计入总额。 */
    private const val TOTAL_CREDIT_METRIC = "usageTotalPackageCredit"

    /** 积分指标名 → 中文标签。 */
    private fun creditMetricLabel(name: String): String = when (name) {
        TOTAL_CREDIT_METRIC -> "总额度"
        "usageBasicPackageCredit" -> "基础套餐"
        "usageOnDemandPackageCredit" -> "按需付费"
        "usageBonusPackageCredit" -> "赠送额度"
        else -> name
    }

    /** SNAP 网关要求的额外头（只发不签）。 */
    private val SNAP_EXTRA = mapOf(
        "Agent-Type" to "PromptCenter",
        "X-Language" to "zh-cn",
    )

    /** IDE 形状的 UA，上游按它放行请求。 */
    private const val USER_AGENT = "CodeArts-Agent/1.0 (Windows NT 10.0; Win64; x64)"

    // ── 登录：portal OAuth loopback + PKCE ─────────────────────────────

    private val LOCAL_HOST = "127.0.0.1"

    /** 本地回调端口。被占用时由共享层换临时端口。 */
    private const val CALLBACK_PORT = 12800

    /** portal 授权的 client_id（同时也是 uri_scheme）。 */
    private const val OAUTH_CLIENT_ID = "codearts-agent"

    /** 授权回调路径。 */
    private const val OAUTH_CALLBACK_PATH = "/oauth/callback"

    /** STS 换票端点。 */
    private const val STS_TOKEN_ENDPOINT =
        "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens"

    private const val LOGIN_PLUGIN_NAME = "snap_AIIDE"

    private const val LOGIN_PLUGIN_VERSION = "5.2.0"

    /** 票据换凭据端点。回调只给 secret 时用它。 */
    private const val EP_LOGIN_TICKET = "/snap-manager/v1/login/ticket"

    /** 一次授权会话。换票要用到这里的 PKCE 与 DPoP 原值。 */
    data class LoginSession(
        val authUrl: String,
        val callbackPrefix: String,
        val port: Int,
        val pkce: Pkce.Pair,
        val dpop: DPop.KeyPairJwk,
        val ticketId: String,
        val state: String,
    )

    /** 回调里的凭据。三种至少有一样才能换票。 */
    data class CallbackData(
        val code: String,
        val secret: String,
        val token: String,
    )

    @Volatile
    private var pending: LoginSession? = null

    private val sessionLock = Any()

    /** 构造授权地址，并记住本次会话。 */
    fun buildAuthUrl(): LoginSession {
        val port = OAuthLoopback.pickCallbackPort(CALLBACK_PORT)
        val pkce = Pkce.generate()
        val dpop = DPop.generateKeyPair()
        val ticketId = java.util.UUID.randomUUID().toString()
        val state = Crypto.randomHex(16)
        val callbackUrl = "http://$LOCAL_HOST:$port" + OAUTH_CALLBACK_PATH
        // portal 授权参数集：theme/locale/uri_scheme/client_id/port/PKCE/ticket_id/
        // auth_callback_url/state/plugin 身份，逐个 pct 编码后拼接。
        val query = listOf(
            "theme" to "2",
            "locale" to "zh-cn",
            "uri_scheme" to OAUTH_CLIENT_ID,
            "client_id" to OAUTH_CLIENT_ID,
            "port" to port.toString(),
            "code_challenge" to pkce.challenge,
            "code_challenge_method" to "SHA-256",
            "ticket_id" to ticketId,
            "auth_callback_url" to callbackUrl,
            "state" to state,
            "plugin-name" to LOGIN_PLUGIN_NAME,
            "plugin-version" to LOGIN_PLUGIN_VERSION,
        ).joinToString("&") { (k, v) -> Crypto.pctEncode(k) + "=" + Crypto.pctEncode(v) }
        val session = LoginSession(
            authUrl = "https://codearts.huaweicloud.com/portal/authorize?$query",
            callbackPrefix = callbackUrl,
            port = port,
            pkce = pkce,
            dpop = dpop,
            ticketId = ticketId,
            state = state,
        )
        synchronized(sessionLock) { pending = session }
        RLog.i("CodeArts", "授权地址已生成 端口=$port")
        return session
    }

    /** 本次会话的回调前缀。界面开内置浏览器时用它。 */
    fun sessionCallbackPrefix(): String =
        synchronized(sessionLock) { pending?.callbackPrefix.orEmpty() }

    /** 解析回调 URL。三种凭据全空返回 null。 */
    fun parseCallback(url: String): CallbackData? {
        val data = CallbackData(
            code = OAuthLoopback.queryParam(url, "code"),
            secret = OAuthLoopback.queryParam(url, "secret"),
            token = OAuthLoopback.queryParam(url, "token")
                .ifEmpty { OAuthLoopback.queryParam(url, "access_token") }
                .ifEmpty { OAuthLoopback.queryParam(url, "authCode") },
        )
        return if (data.code.isEmpty() && data.secret.isEmpty() && data.token.isEmpty()) {
            null
        } else {
            data
        }
    }

    /** code 走 STS 换票，secret 走票据轮询。 */
    suspend fun exchange(data: CallbackData): Account? = withContext(Dispatchers.IO) {
        val session = synchronized(sessionLock) { pending }
        if (session == null) {
            RLog.e("CodeArts", "授权会话已丢失，请重新发起登录")
            return@withContext null
        }
        when {
            data.code.isNotEmpty() -> exchangeCode(data.code, session)
            data.secret.isNotEmpty() -> credentialByTicket(session.ticketId, data.secret)
            else -> {
                RLog.e("CodeArts", "回调只有 token，无 code/secret，无法换票")
                null
            }
        }
    }

    /** 授权码换 STS 凭据，再折成账号。 */
    private fun exchangeCode(code: String, session: LoginSession): Account? {
        val token = runCatching {
            postToken(
                body = formOf(
                    "client_id" to OAUTH_CLIENT_ID,
                    "code" to code,
                    "code_verifier" to session.pkce.verifier,
                    "grant_type" to "authorization_code",
                    "redirect_uri" to "http://$LOCAL_HOST:${session.port}$OAUTH_CALLBACK_PATH",
                ),
                dpop = session.dpop,
            )
        }.getOrElse { e ->
            RLog.e("CodeArts", "STS 换票失败：" + (e.message ?: e.javaClass.simpleName))
            return null
        }
        return accountFrom(credentialFromToken(token, session.pkce, session.dpop))
    }

    /**
     * 换票响应折成凭据：AK / SK / ST / expires_at 与续期材料
     * refresh_token、code_verifier、dpop_private_key_jwk。
     */
    private fun credentialFromToken(
        token: JSONObject,
        pkce: Pkce.Pair,
        dpop: DPop.KeyPairJwk,
    ): JSONObject {
        val c = token.optJSONObject("credentials") ?: JSONObject()
        return JSONObject()
            .put("access_key_id", c.optString("access_key_id"))
            .put("secret_access_key", c.optString("secret_access_key"))
            .put("security_token", c.optString("security_token"))
            .put("expires_at", c.optString("expiration"))
            .put("refresh_token", token.optString("refresh_token"))
            .put("code_verifier", pkce.verifier)
            .put("dpop_private_key_jwk", dpop.privateKeyJwk)
    }

    /** 带 DPoP 证明的表单 POST 到 STS，返回解析后的 JSON。 */
    private fun postToken(body: String, dpop: DPop.KeyPairJwk): JSONObject {
        val req = Request.Builder()
            .url(STS_TOKEN_ENDPOINT)
            .headers(
                mapOf(
                    "DPoP" to DPop.sign(dpop, "POST", STS_TOKEN_ENDPOINT),
                    "Content-Type" to "application/x-www-form-urlencoded",
                ).toHeaders()
            )
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse { e ->
            throw java.io.IOException("换票请求失败：" + (e.message ?: e.javaClass.simpleName))
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        val data = runCatching { JSONObject(text) }.getOrNull()
        if (code !in 200..299 || data == null || data.optJSONObject("credentials") == null) {
            val hint = data?.optString("error_code").orEmpty().ifEmpty {
                data?.optString("error").orEmpty()
            }
            RLog.e("CodeArts", "换票失败 HTTP $code: ${text.take(200)}")
            throw java.io.IOException("换票失败 HTTP $code $hint".trim())
        }
        return data
    }

    /** 表单拼接，键值都按 RFC 3986 编码。 */
    private fun formOf(vararg pairs: kotlin.Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

    private fun enc(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8")
            .replace("+", "%20")
            .replace("!", "%21")
            .replace("'", "%27")
            .replace("(", "%28")
            .replace(")", "%29")
            .replace("*", "%2A")

    /** ticket_id + secret 拉凭据，再折成账号。 */
    private suspend fun credentialByTicket(ticketId: String, secret: String): Account? {
        val cred = runCatching {
            BrowserLogin.pollForCredential(
                credentialUrl = SNAP + EP_LOGIN_TICKET,
                ticketId = ticketId,
                secret = secret,
                pluginName = LOGIN_PLUGIN_NAME,
                pluginVersion = LOGIN_PLUGIN_VERSION,
                maxAttempts = 120,
            )
        }.getOrElse { e ->
            RLog.e("CodeArts", "票据换凭据失败：" + (e.message ?: e.javaClass.simpleName))
            return null
        } ?: return null
        // 票据凭据没有续期三件套：cv/jwk 用本次会话的值补上，rt 取响应顶层（可能为空）。
        if (cred.optString("code_verifier").isEmpty()) {
            val session = synchronized(sessionLock) { pending }
            if (session != null) {
                cred.put("code_verifier", session.pkce.verifier)
                cred.put("dpop_private_key_jwk", session.dpop.privateKeyJwk)
            }
        }
        return accountFrom(cred)
    }

    /** 凭据 JSON 折成账号。缺 AK/SK 或到期时间无效返回 null。 */
    private fun accountFrom(cred: JSONObject): Account? {
        val ak = cred.optString("access_key_id")
        val sk = cred.optString("secret_access_key")
        val st = cred.optString("security_token")
        if (ak.isEmpty() || sk.isEmpty()) {
            RLog.e("CodeArts", "登录响应缺 AK/SK，未建立账号")
            return null
        }
        val expMs = loginExpirationMs(cred.optString("expires_at"))
        if (expMs <= TimeSource.millis()) {
            RLog.e("CodeArts", "登录响应缺有效 expiration，未建立账号")
            return null
        }
        val rt = cred.optString("refresh_token")
        val cv = cred.optString("code_verifier")
        val jwk = cred.optString("dpop_private_key_jwk")
        val uid = stableUid(rt, cred.optString("user_id"), ak)
        val nick = cred.optString("user_name")
            .ifEmpty { com.ribbon.gateway.channel.auth.LoomyLogin.nicknameFallback(displayName, uid) }
        // accessToken 存凭据 JSON（导入格式兼容）；extra 是当前读取入口，两处同源同值
        val blob = JSONObject()
            .put("ak", ak).put("sk", sk).put("st", st).put("exp", expMs)
            .put("rt", rt).put("cv", cv).put("jwk", jwk)
            .put("uid", uid).put("nick", nick).put("cid", OAUTH_CLIENT_ID)
        return Account(
            uid = uid,
            provider = id,
            nickname = nick,
            accessToken = blob.toString(),
            refreshToken = rt,
            expiresAtMs = expMs,
            issuedAtMs = TimeSource.millis(),
            extra = JSONObject()
                .put("ak", ak).put("sk", sk).put("st", st)
                .put("refresh_token", rt)
                .put("code_verifier", cv)
                .put("dpop_private_key_jwk", jwk),
        )
    }

    /** 到期时间：支持毫秒/秒时间戳与 ISO 串，解析不出返回 0。 */
    private fun loginExpirationMs(raw: String): Long {
        if (raw.isEmpty()) return 0L
        raw.toLongOrNull()?.let { return if (it < 1_000_000_000_000L) it * 1000 else it }
        val iso = raw.trim().replace(' ', 'T')
        return runCatching {
            java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        }.getOrElse {
            runCatching { java.time.Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
        }
    }

    /**
     * 账号标识。
     *
     * 华为云 STS 临时 AK 每次换票都会变，不能当身份；principal_id 只到华为云账号级，
     * 同一账号下多个 IAM 子用户会撞成一条，所以取 principal_urn 里的 IAM 用户名
     * （形如 hw035236724），它才是一个登录主体稳定唯一的键。
     */
    private fun stableUid(refreshToken: String, userId: String, ak: String): String {
        if (userId.isNotEmpty()) return userId
        identityOf(refreshToken)?.let { return it }
        return ak.take(16)
    }

    /** 从 refresh_token 的 JWT 里取 IAM 用户名；取不到退 principal_id。 */
    private fun identityOf(refreshToken: String): String? {
        val obj = userProfileOf(refreshToken) ?: return null
        val urn = obj.optString("principal_urn")
        if (urn.isNotEmpty()) {
            val name = urn.substringAfter(":user:", "")
            if (name.isNotEmpty()) return name
        }
        return obj.optString("principal_id").ifEmpty { null }
    }

    /** 解 refresh_token 的 JWT payload 里的 user_profile。 */
    private fun userProfileOf(refreshToken: String): JSONObject? {
        val parts = refreshToken.split('.')
        if (parts.size < 2) return null
        val payload = runCatching {
            val raw = android.util.Base64.decode(
                parts[1],
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
            )
            JSONObject(String(raw, Charsets.UTF_8))
        }.getOrNull() ?: return null
        val profile = payload.optString("user_profile")
        if (profile.isEmpty()) return null
        return runCatching { JSONObject(profile) }.getOrNull()
    }

    override suspend fun start(): OAuthStart {
        val session = buildAuthUrl()
        return OAuthStart(
            authUrl = session.authUrl,
            callbackPrefix = session.callbackPrefix,
            waitForCallback = true,
            expectState = session.state,
            stateOverwrittenByUpstream = true,
        )
    }

    override suspend fun complete(payload: String?): Account? {
        if (payload.isNullOrEmpty()) return null
        val data = parseCallback(payload)
        if (data == null) {
            RLog.e("CodeArts", "回调里没有 code/secret")
            return null
        }
        return exchange(data)
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = SNAP + EP_CHAT
        // 会话亲和：Chat-Id/Session-Id 复用 prompt_cache_key，缺省时按账号+模型确定性生成
        val up = JSONObject(body.toString())
        val model = up.optString("model").ifEmpty { defaultModel }
        up.put("model", model).put("stream", true)
        val sessionId = up.optString("prompt_cache_key").ifEmpty {
            Crypto.sha256Hex(
                ("codearts-session|" + account.uid + "|" + model).toByteArray(Charsets.UTF_8)
            ).take(32)
        }
        up.put("chat_id", sessionId)
        if (up.optString("prompt_cache_key").isEmpty()) up.put("prompt_cache_key", sessionId)
        up.put("tool_stream", true)
        if (!up.has("temperature")) up.put("temperature", 0)
        if (!up.has("stream_options")) {
            up.put("stream_options", JSONObject().put("include_usage", true))
        }
        if (!up.has("enable_thinking")) up.put("enable_thinking", false)
        val raw = up.toString().toByteArray(Charsets.UTF_8)

        // 签名
        val cred = credentialOf(account)
        val headers = HuaweiSigner.sign(
            cred = cred,
            method = "POST",
            url = url,
            body = raw,
            extra = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/event-stream",
                "app-id" to "CodeAgent3.0",
                "is_confidential" to "false",
                "x-snap-traceid" to Crypto.randomHex(16),
                "X-Language" to "zh-cn",
                "Chat-Id" to sessionId,
                "Session-Id" to sessionId,
                "lang" to "en",
            ),
        )

        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.chatClient.newCall(req).executeCancellable()
                if (!resp.isSuccessful) {
                    val text = resp.readTextCancellable()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyFailure(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                        retryAfter = resp.header("Retry-After"),
                    )
                }
                // 200 但非 SSE：读 body 判业务错误，不当流交出
                val ctype = resp.header("Content-Type").orEmpty()
                if (!ctype.contains("event-stream", ignoreCase = true)) {
                    val text = resp.readTextCancellable()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyFailure(resp.code, text),
                        message = "上游返回非对话格式：" + text.take(200),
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
                RLog.e("CodeArts", "请求失败", e)
                ChatResult.Failed(
                    code = -1,
                    kind = ErrorKind.Unknown,
                    message = e.message ?: "网络错误",
                )
            }
        }
    }

    /** 华为云错误码分类：结构化 error_code / 响应体关键词优先，其余交统一分类器。 */
    private fun classifyFailure(httpCode: Int, text: String): ErrorKind {
        val l = text.lowercase()
        return when {
            // 签名校验失败是请求级可恢复错误，不标凭据失效（先于 401 兜底）
            "apig.0301" in l || "apigw.0301" in l -> ErrorKind.Unknown
            // STS 临时凭据过期：可续期恢复，不标凭据失效（authInvalid 会挡掉自动续期）
            "apig.0602" in l || "apigw.0602" in l || "security token has expired" in l ->
                ErrorKind.Unknown
            // 无权调用该模型
            "tm.000010051" in l || "tm.000010001" in l ||
                "inferhub.4004.200" in l || "benefit not found" in l -> ErrorKind.ModelGone
            // 额度用尽 / 套餐限制
            "14018" in text || httpCode == 402 || "4291" in l ||
                ("insufficient" in l && "quota" in l) ||
                Regex("\"code\"\\s*:\\s*\"?1005\"?").containsMatchIn(text) -> ErrorKind.Quota
            "001001020" in l || "not multimodal" in l -> ErrorKind.ParamError
            "001001005" in l || "param is invalid" in l -> ErrorKind.ParamError
            "00001041" in l || "81111" in l || "tpm" in l || "rate limit" in l ||
                "throttl" in l || "too many requests" in l -> ErrorKind.ModelRateLimited
            // 401 多半是 STS 过期（可续期），不标死；真失效由续期链的 TokenExpired 判
            httpCode == 401 -> ErrorKind.Unknown
            // token expired 可续期；signature fail 是请求级问题——都不标死
            httpCode == 403 && ("token expired" in l || "signature fail" in l) ->
                ErrorKind.Unknown
            httpCode == 403 && ("invalid token" in l ||
                "token is invalid" in l || "unauthorized" in l) ->
                ErrorKind.AuthInvalid
            httpCode == 403 || httpCode == 429 -> ErrorKind.ModelRateLimited
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /**
     * 续期：用 refresh_token + code_verifier + DPoP 私钥换新的 AK/SK/ST 三元组。
     * 三件套从 extra 或 accessToken 的凭据 JSON（键名 rt/cv/jwk）读取，缺一返回 null。
     * refresh_token 一次性，新值立即写回。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        // 三件套可能在 extra（全名键）或 accessToken 凭据 JSON（rt/cv/jwk）里
        val tokenJson = runCatching { JSONObject(account.accessToken) }.getOrNull()
        val refreshToken = account.extra.optString("refresh_token")
            .ifEmpty { tokenJson?.optString("rt").orEmpty() }
            .ifEmpty { account.refreshToken }
        val codeVerifier = account.extra.optString("code_verifier")
            .ifEmpty { tokenJson?.optString("cv").orEmpty() }
        val dpopJwk = account.extra.optString("dpop_private_key_jwk")
            .ifEmpty { tokenJson?.optString("jwk").orEmpty() }

        if (refreshToken.isEmpty() || codeVerifier.isEmpty() || dpopJwk.isEmpty()) {
            RLog.w("CodeArts", "缺少续期三件套 refresh_token/code_verifier/dpop_jwk，跳过续期")
            return@withContext null
        }

        // 从存储的 JWK 恢复密钥对
        val dpop = runCatching { restoreDpop(dpopJwk) }.getOrElse { e ->
            RLog.e("CodeArts", "DPoP 私钥恢复失败", e)
            return@withContext null
        }

        try {
            val cred = com.ribbon.gateway.channel.auth.HuaweiSts.refresh(
                refreshToken = refreshToken,
                codeVerifier = codeVerifier,
                dpop = dpop,
                provider = id,
            )
            // 新凭据写回两处存储：extra 与 accessToken 凭据 JSON 同步更新；
            // 原本不是凭据 JSON 的账号保持原样，只走 extra。
            val expMs = parseExpiry(cred.expiresAt)
            val newBlob = tokenJson?.apply {
                put("ak", cred.accessKeyId)
                put("sk", cred.secretAccessKey)
                put("st", cred.securityToken)
                put("exp", expMs)
                put("rt", cred.refreshToken)
            }
            account.copy(
                accessToken = newBlob?.toString() ?: account.accessToken,
                refreshToken = cred.refreshToken,
                expiresAtMs = expMs,
                issuedAtMs = TimeSource.millis(),
                authInvalid = false,
                extra = JSONObject(account.extra.toString()).apply {
                    put("ak", cred.accessKeyId)
                    put("sk", cred.secretAccessKey)
                    put("st", cred.securityToken)
                    put("refresh_token", cred.refreshToken)
                },
            )
        } catch (e: com.ribbon.gateway.channel.auth.HuaweiSts.TokenExpired) {
            // 终态：refresh_token 已废，不重试
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(e.message ?: "refresh_token 失效")
        } catch (e: java.io.IOException) {
            // 网络层：可重试
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        } catch (e: Exception) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other(e.message ?: "未知错误")
        }
    }

    /** 从存储的 JWK JSON 恢复 DPoP 密钥对（兼容只含 d 的旧数据）。 */
    private fun restoreDpop(jwkJson: String): com.ribbon.gateway.channel.auth.DPop.KeyPairJwk =
        com.ribbon.gateway.channel.auth.DPop.restoreKeyPair(jwkJson)

    /** 解析到期时间（ISO 串或秒/毫秒时间戳）为毫秒。失败按 24 小时兜底。 */
    private fun parseExpiry(raw: String): Long {
        if (raw.isEmpty()) return TimeSource.millis() + 86_400_000L
        raw.trim().toLongOrNull()?.let {
            return if (it < 1_000_000_000_000L) it * 1000 else it
        }
        val iso = raw.trim().replace(' ', 'T')
        return runCatching {
            java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()
        }.getOrElse {
            runCatching { java.time.Instant.parse(iso).toEpochMilli() }
                .getOrDefault(TimeSource.millis() + 86_400_000L)
        }
    }

    /** 拉模型表并写目录。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val url = SNAP + EP_MODELS
        val cred = credentialOf(account)
        val headers = HuaweiSigner.sign(cred, "GET", url, ByteArray(0)) + SNAP_EXTRA
        try {
            val req = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val ok = resp.isSuccessful
            resp.close()
            if (!ok) return@withContext emptyList()
            val arr = runCatching { JSONObject(text).optJSONArray("builtinModels") }.getOrNull()
                ?: return@withContext emptyList()
            val out = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val mid = firstStr(m, "model_id", "modelId", "id", "model_name", "name")
                if (mid.isEmpty()) continue
                val o = JSONObject()
                    .put("id", mid)
                    .put("name", firstStr(m, "model_name", "modelName", "name", "display_name").ifEmpty { mid })
                firstInt(m, "context_window", "contextWindow", "max_input_tokens")
                    .takeIf { it > 0 }?.let { o.put("max_input_tokens", it) }
                // max_output_tokens 语义无歧义在前，max_tokens 可能是总上下文同义词
                firstInt(m, "max_output_tokens", "max_tokens", "maxTokens")
                    .takeIf { it > 0 }?.let { o.put("max_output_tokens", it) }
                m.opt("supports_images")?.let { if (it is Boolean && it) o.put("supports_images", true) }
                ratioOf(m.optJSONArray("credit"))?.let { o.put("credits", "x$it") }
                out.add(o)
            }
            if (out.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out)
            }
            out.map { it.optString("id") }
        } catch (e: Exception) {
            RLog.e("CodeArts", "拉模型表失败", e)
            emptyList()
        }
    }

    /** 依次取第一个非空字符串字段。 */
    private fun firstStr(o: JSONObject, vararg keys: String): String {
        for (k in keys) o.optString(k).takeIf { it.isNotBlank() }?.let { return it.trim() }
        return ""
    }

    /** 依次取第一个数字字段。 */
    private fun firstInt(o: JSONObject, vararg keys: String): Int {
        for (k in keys) { val v = o.opt(k); if (v is Number) return v.toInt() }
        return 0
    }

    /** 取常规时段的计费倍率。 */
    private fun ratioOf(credit: org.json.JSONArray?): String? {
        if (credit == null) return null
        for (i in 0 until credit.length()) {
            val t = credit.optJSONObject(i) ?: continue
            val slot = t.opt("time_slot_id")
            val regular = slot == null || slot == JSONObject.NULL ||
                (slot is String && (slot.isEmpty() || slot == "default"))
            if (!regular) continue
            val raw = t.optString("ratio_display").trim()
            if (raw.isEmpty()) continue
            val num = Regex("^([0-9]+(?:\\.[0-9]+)?)x?$").find(raw)?.groupValues?.get(1)
                ?: continue
            return num
        }
        return null
    }

    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = SNAP + EP_ACCOUNT
        val cred = credentialOf(account)
        val headers = HuaweiSigner.sign(cred, "GET", url, ByteArray(0)) + SNAP_EXTRA

        try {
            val req = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
            val resp = Http.client.newCall(req).execute()
            val ok = resp.isSuccessful
            val text = resp.body?.string().orEmpty()
            resp.close()
            if (!ok) return@withContext null

            // metrics / package 在顶层，兼容 data 包裹形态
            val root = JSONObject(text)
            val data = root.optJSONObject("data") ?: root
            val pkg = data.optJSONObject("package") ?: return@withContext null

            val isCredit = pkg.optBoolean("is_credit_package", false)
            if (!isCredit) return@withContext null

            // 四类积分包：Total 是总额，其余三类是它的分项拆解，不重复计入总额
            val metrics = data.optJSONArray("metrics") ?: return@withContext null
            var total: Double? = null
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until metrics.length()) {
                val m = metrics.optJSONObject(i) ?: continue
                val name = m.optString("name")
                if (!name.startsWith("usage") || !name.contains("PackageCredit")) continue

                val amount = m.optDouble("package_credit_amount", 0.0)
                val remain = m.optDouble("package_credit_remain", 0.0)
                if (amount <= 0 && remain <= 0) continue

                if (name == TOTAL_CREDIT_METRIC) total = remain

                packages.add(
                    CreditPackage(
                        name = creditMetricLabel(name),
                        remaining = remain,
                        total = amount,
                        used = m.optDouble("package_credit_used", 0.0),
                        unit = "积分",
                    )
                )
            }
            // 余额字段缺失判失败，不落 0；没有 Total 条目时用分项之和
            val fallback = if (packages.isNotEmpty()) packages.sumOf { it.remaining } else null
            val resolved = (total ?: fallback) ?: return@withContext null
            Credits(total = resolved, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("CodeArts", "查询额度失败", e)
            null
        }
    }

    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            // ① 查账号信息，判断是否积分计费
            val cred = credentialOf(account)
            val infoUrl = SNAP + EP_ACCOUNT
            val infoHeaders = HuaweiSigner.sign(cred, "GET", infoUrl, ByteArray(0)) + SNAP_EXTRA
            val infoResp = Http.client.newCall(
                Request.Builder().url(infoUrl).headers(infoHeaders.toHeaders()).get().build()
            ).execute()
            val infoText = infoResp.body?.string().orEmpty()
            infoResp.close()
            val infoRoot = JSONObject(infoText)
            val infoData = infoRoot.optJSONObject("data") ?: infoRoot
            val pkg = infoData.optJSONObject("package") ?: return@withContext null
            if (!pkg.optBoolean("is_credit_package", false)) {
                return@withContext CheckinResult.NotEligible("非积分计费账号")
            }

            // ② 拉活动列表，找每日签到
            val actUrl = SNAP + EP_ACTIVITIES + "?channel=IDE"
            val actHeaders = HuaweiSigner.sign(cred, "GET", actUrl, ByteArray(0)) + SNAP_EXTRA
            val actResp = Http.client.newCall(
                Request.Builder().url(actUrl).headers(actHeaders.toHeaders()).get().build()
            ).execute()
            val actText = actResp.body?.string().orEmpty()
            actResp.close()
            val actRoot = JSONObject(actText)
            if (actRoot.has("code") && actRoot.optInt("code", 0) != 0) {
                return@withContext CheckinResult.Failed(
                    "活动列表查询失败：" + actRoot.optString("message").take(120))
            }
            // items 在 data.items，兼容顶层形态
            val items = actRoot.optJSONObject("data")?.optJSONArray("items")
                ?: actRoot.optJSONArray("items")
                ?: return@withContext CheckinResult.Failed("活动列表缺少 items")

            var activity: JSONObject? = null
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("type") == "USER_LOGIN") {
                    activity = item
                    break
                }
            }
            if (activity == null) return@withContext CheckinResult.NotEligible("未找到每日签到活动")

            // claimable 布尔 + status 字符串（ELIGIBLE / CLAIMED / CONFIRMED / CONSUMED）
            if (!activity.optBoolean("claimable", false)) {
                val status = activity.optString("status")
                return@withContext if (status in CLAIMED_STATUSES) {
                    CheckinResult.AlreadyClaimed
                } else {
                    CheckinResult.NotEligible("当前不可领取 status=" + status)
                }
            }

            // ③ 领取
            val campaignId = activity.optString("campaignId")
            if (campaignId.isEmpty()) return@withContext CheckinResult.Failed("活动缺少 campaignId")
            val claimUrl = SNAP + EP_CLAIM
            val claimBody = JSONObject().put("campaignId", campaignId).put("channel", "IDE").toString()
            val claimHeaders = HuaweiSigner.sign(cred, "POST", claimUrl, claimBody.toByteArray()) + SNAP_EXTRA
            val claimResp = Http.client.newCall(
                Request.Builder().url(claimUrl).headers(claimHeaders.toHeaders())
                    .post(claimBody.toRequestBody("application/json".toMediaType())).build()
            ).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            // 签到是写操作：非 2xx 或业务码非 0 都判失败
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode: ${claimText.take(150)}")
            }
            val claimRoot = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("领取响应不是 JSON")
            if (claimRoot.has("code") && claimRoot.optInt("code", -1) != 0) {
                // 40001 是「今天已领过」，业务上属于成功而非失败
                if (claimRoot.optInt("code", 0) in ALREADY_CLAIMED_CODES) {
                    return@withContext CheckinResult.AlreadyClaimed
                }
                return@withContext CheckinResult.Failed(
                    claimRoot.optString("message").ifEmpty { "领取失败 code=" + claimRoot.optInt("code") })
            }
            val claimData = claimRoot.optJSONObject("data")

            // ④ 确认（带重试，确认失败判失败）
            if (claimData?.opt("id") != null) {
                val confirmUrl = SNAP + EP_CONFIRM
                val confirmBody = JSONObject().put("campaignId", campaignId).toString()
                var confirmed = false
                repeat(4) { attempt ->
                    if (confirmed) return@repeat
                    if (attempt > 0) kotlinx.coroutines.delay(1200L)
                    val confirmHeaders = HuaweiSigner.sign(
                        cred, "POST", confirmUrl, confirmBody.toByteArray()) + SNAP_EXTRA
                    val cResp = Http.client.newCall(
                        Request.Builder().url(confirmUrl).headers(confirmHeaders.toHeaders())
                            .post(confirmBody.toRequestBody("application/json".toMediaType())).build()
                    ).execute()
                    val cText = cResp.body?.string().orEmpty()
                    val cOk = cResp.isSuccessful
                    cResp.close()
                    if (cOk && runCatching { JSONObject(cText).optInt("code", -1) }.getOrDefault(-1) == 0) {
                        confirmed = true
                    }
                }
                if (!confirmed) {
                    return@withContext CheckinResult.Failed("签到确认失败，请稍后重试")
                }
            }

            val credit = claimData?.optDouble("benefitAmount", 0.0)?.takeIf { it > 0 }
                ?: activity.optDouble("benefitAmount", 0.0)
            CheckinResult.Claimed(credit = credit, unit = "积分")
        } catch (e: Exception) {
            RLog.e("CodeArts", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * 只读查询签到状态：拉活动列表找每日签到，不发领取请求。
     * 活动按账号灰度下发，没下发时 active=false，界面据此隐藏入口。
     */
    override suspend fun checkinStatus(
        account: Account,
    ): com.ribbon.gateway.store.CheckinStatus? = withContext(Dispatchers.IO) {
        try {
            val cred = credentialOf(account)
            val actUrl = SNAP + EP_ACTIVITIES + "?channel=IDE"
            val actHeaders = HuaweiSigner.sign(cred, "GET", actUrl, ByteArray(0)) + SNAP_EXTRA
            val actResp = Http.client.newCall(
                Request.Builder().url(actUrl).headers(actHeaders.toHeaders()).get().build()
            ).execute()
            val actText = actResp.body?.string().orEmpty()
            val actCode = actResp.code
            actResp.close()
            if (actCode !in 200..299) return@withContext null
            val actRoot = runCatching { JSONObject(actText) }.getOrNull() ?: return@withContext null
            if (actRoot.has("code") && actRoot.optInt("code", -1) != 0) return@withContext null
            val items = actRoot.optJSONObject("data")?.optJSONArray("items")
                ?: actRoot.optJSONArray("items")
                ?: return@withContext null

            var activity: JSONObject? = null
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optString("type") == "USER_LOGIN") {
                    activity = item
                    break
                }
            }
            val status = activity?.optString("status").orEmpty()
            // 只认状态串：活动在但账号没资格时 claimable 也是 false，据此判「已签」会误报
            val claimed = activity != null && status in CLAIMED_STATUSES
            com.ribbon.gateway.store.CheckinStatus(
                active = activity != null,
                todayCheckedIn = claimed,
                atMs = TimeSource.millis(),
            )
        } catch (e: Exception) {
            RLog.e("CodeArts", "查询签到状态失败", e)
            null
        }
    }
}
