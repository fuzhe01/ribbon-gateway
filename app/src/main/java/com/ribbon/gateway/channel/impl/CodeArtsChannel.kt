package com.ribbon.gateway.channel.impl

import java.security.KeyPair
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
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Crypto
import com.ribbon.gateway.net.HuaweiSigner
import com.ribbon.gateway.net.Http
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
 * ## 端点
 * - 对话：`POST https://snap-access.cn-north-4.myhuaweicloud.com/api/v2/chat/completions`
 * - 账号信息：`GET /snap-manager/v1/statistics/plugin`
 * - 活动列表：`GET /v1/ops/delivery?channel=IDE`
 * - 领取：`POST /v1/ops/claim`
 * - 确认：`POST /v1/ops/confirm`
 *
 * ## 关键约束（实测）
 * 1. **尾斜杠必须补**：`/api/v2/chat/completions` → `/api/v2/chat/completions/`
 * 2. **只签 5 个头**：host / x-sdk-date / x-sdk-content-sha256 / x-security-token / content-type
 * 3. **UA 用 IDE 形状**：`CodeArts-Agent/1.0 (Windows NT 10.0; Win64; x64)`
 * 4. **maas_type: benefit 永不再发**：上游已下线该通道，带它会 404
 * 5. **会话 ID 复用**：Chat-Id / Session-Id 与 body.prompt_cache_key 一致，避免并发上限
 *
 * ## 与旧项目的区别
 * - 旧项目（`CodeArtsClient.kt`）1886 行，签名、登录、续期、对话、签到混在一起
 * - 这里拆成四个部分：对话、账号信息、签到、模型表（模型表在另一个文件）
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
            claimableTasks = true,  // 有任务中心
        ),
        refresh = com.ribbon.gateway.channel.RefreshCapability(
            supported = true,
            oneShot = true,         // refresh_token 一次性
            lifespanMs = 2 * 3600_000L,  // 2 小时
            renewAtPercent = 50,
            mode = com.ribbon.gateway.channel.RefreshCapability.RefreshMode.STS,
        ),
        supportsCredits = true,
        supportsModelList = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = false,
        supportsReasoningEffort = false,
        stickySession = true,       // 会话按账号隔离
    )

    /** 从 Account.extra 读出华为云三元组。所有请求共用这一个入口。 */
    /**
     * 从账号里取出华为云三元组。
     *
     * ## 两个来源都要看
     * 实测导入的账号把三元组存在 **accessToken 的 JSON 字符串里**：
     * ```json
     * {"nick":"CodeArts(G9MP3B)","st":"...","uid":"...","rt":"...",
     *  "cv":"...","sk":"...","ak":"...","exp":"...","jwk":"...","cid":"..."}
     * ```
     * 而登录流程写的是 `extra` 里的 ak/sk/st。
     *
     * 只读 extra 会让导入的账号签名失败（全空 → 401），
     * 所以两个地方都要查，extra 优先（那是新格式）。
     */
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

    /**
     * SNAP 网关域名。
     *
     * ⚠️ 这个值**参与签名**：华为云 SDK-HMAC-SHA256 把 host 算进
     * canonical request。改域名后签名自动跟着变，不用另外改签名逻辑。
     */
    private val SNAP: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://snap-access.cn-north-4.myhuaweicloud.com")

    /** STS 凭证域名。续期走它，与 SNAP 不同。 */
    private val STS_HOST: String
        get() = ChannelTuning.str(id, ChannelTuning.K_STS,
            "https://sts.cn-north-4.myhuaweicloud.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/v2/chat/completions")

    private val EP_ACCOUNT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/snap-manager/v1/statistics/plugin")

    private val EP_ACTIVITIES: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO, "/v1/ops/delivery")

    private val EP_CLAIM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM, "/v1/ops/claim")

    private val EP_CONFIRM: String
        get() = ChannelTuning.str(id, "epConfirm", "/v1/ops/confirm")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/v1/model/builtin")

    /** 已领取/已到账/已消耗 —— 都算「今天领过了」。 */
    private val CLAIMED_STATUSES = listOf("CLAIMED", "CONFIRMED", "CONSUMED")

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

    /**
     * SNAP 网关要求的额外头。
     *
     * 对照 pack.js 的 SNAP_EXTRA_HEADERS：不传会被网关拒
     * （Agent-Type 标识调用方是 PromptCenter 插件，X-Language 决定返回文案语言）。
     * **不参与签名** —— 只发不签。
     */
    private val SNAP_EXTRA = mapOf(
        "Agent-Type" to "PromptCenter",
        "X-Language" to "zh-cn",
    )

    /**
     * IDE 形状的 UA。
     *
     * 上游按 UA 决定是否放行，且拒绝信息伪装成签名错误 ——
     * 所以 UA 写错时的报错是「签名无效」，很容易误判成签名逻辑有问题。
     */
    private val USER_AGENT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA,
            "CodeArts-Agent/1.0 (Windows NT 10.0; Win64; x64)")

    // ── 登录：portal OAuth loopback + PKCE ─────────────────────────────

    private val LOCAL_HOST = "127.0.0.1"

    /** 本地回调端口。被占用时由共享层换临时端口。 */
    private val CALLBACK_PORT: Int
        get() = ChannelTuning.int(id, "callbackPort", 12800)

    /** portal 授权的 client_id（同时也是 uri_scheme）。 */
    private val OAUTH_CLIENT_ID: String
        get() = ChannelTuning.str(id, "oauthClientId", OAuthLoopback.OAUTH_CLIENT_ID)

    private val LOGIN_PLUGIN_NAME: String
        get() = ChannelTuning.str(id, "loginPluginName", "snap_vscode")

    private val LOGIN_PLUGIN_VERSION: String
        get() = ChannelTuning.str(id, "loginPluginVersion", "1.0.0")

    private val TICKET_PLUGIN_NAME: String
        get() = ChannelTuning.str(id, "ticketPluginName", OAuthLoopback.PLUGIN_NAME)

    private val TICKET_PLUGIN_VERSION: String
        get() = ChannelTuning.str(
            id, ChannelTuning.K_PLUGIN_VERSION_ALT, OAuthLoopback.PLUGIN_VERSION)

    /** 票据换凭据端点。回调只给 secret 时用它。 */
    private val EP_LOGIN_TICKET: String
        get() = ChannelTuning.str(id, "epLoginTicket", "/snap-manager/v1/login/ticket")

    /** 一次授权会话。换票要用到这里的 PKCE 与 DPoP 原值。 */
    data class LoginSession(
        val authUrl: String,
        val callbackPrefix: String,
        val port: Int,
        val pkce: Pkce.Pair,
        val dpop: DPop.KeyPairJwk,
        val ticketId: String,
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
        val session = LoginSession(
            authUrl = OAuthLoopback.buildOAuthLoginUrl(
                port = port,
                pkce = pkce,
                ticketId = ticketId,
                clientId = OAUTH_CLIENT_ID,
                pluginName = LOGIN_PLUGIN_NAME,
                pluginVersion = LOGIN_PLUGIN_VERSION,
            ),
            callbackPrefix = "http://$LOCAL_HOST:$port" + OAuthLoopback.OAUTH_CALLBACK_PATH,
            port = port,
            pkce = pkce,
            dpop = dpop,
            ticketId = ticketId,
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
            OAuthLoopback.exchangeAuthorizationCode(
                code = code,
                verifier = session.pkce.verifier,
                port = session.port,
                dpop = session.dpop,
                provider = id,
            )
        }.getOrElse { e ->
            RLog.e("CodeArts", "STS 换票失败：" + (e.message ?: e.javaClass.simpleName))
            return null
        }
        return accountFrom(OAuthLoopback.credentialFromToken(token, session.pkce, session.dpop))
    }

    /** ticket_id + secret 拉凭据，再折成账号。 */
    private suspend fun credentialByTicket(ticketId: String, secret: String): Account? {
        val cred = runCatching {
            BrowserLogin.pollForCredential(
                credentialUrl = SNAP + EP_LOGIN_TICKET,
                ticketId = ticketId,
                secret = secret,
                pluginName = TICKET_PLUGIN_NAME,
                pluginVersion = TICKET_PLUGIN_VERSION,
                maxAttempts = 30,
            )
        }.getOrElse { e ->
            RLog.e("CodeArts", "票据换凭据失败：" + (e.message ?: e.javaClass.simpleName))
            return null
        } ?: return null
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
        val uid = cred.optString("user_id").ifEmpty { ak.take(16) }
        val nick = cred.optString("user_name")
            .ifEmpty { com.ribbon.gateway.channel.auth.LoomyLogin.nicknameFallback(displayName, uid) }
        // accessToken 存旧项目格式的 JSON；extra 是当前读取入口，两处同源同值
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

    override suspend fun start(): OAuthStart {
        val session = buildAuthUrl()
        return OAuthStart(
            authUrl = session.authUrl,
            callbackPrefix = session.callbackPrefix,
            waitForCallback = true,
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
        val raw = body.toString().toByteArray(Charsets.UTF_8)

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
                "Chat-Id" to account.extra.optString("chat_id"),
                "Session-Id" to account.extra.optString("session_id"),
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
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                        retryAfter = resp.header("Retry-After"),
                    )
                }
                val body = resp.body
                if (body == null) {
                    resp.close()  // 不 close 会泄漏连接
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

    /**
     * 续期。
     *
     * 对照 pack.js 的 `exchangeRefreshToken` + `requestToken`：
     * 用 refresh_token + code_verifier + DPoP 私钥换新的 AK/SK/ST 三元组。
     *
     * ## 三件套缺一不可
     * - `refresh_token`：一次性，用掉就废
     * - `code_verifier`：登录时的 PKCE 原值
     * - `dpop_private_key_jwk`：登录时生成的 P-256 私钥
     *
     * ## 实测验证（2026-11-27）
     *
     * 手工构造 ES256 DPoP JWT 后请求 STS，服务端**接受签名**，
     * 返回 `STS5.1806 invalid refresh token: 'the refresh token has been used'`。
     *
     * 这说明：
     * 1. DPoP 签名协议实现正确（否则会报签名验证失败，不是 token 问题）
     * 2. refresh_token 确实是一次性的 —— 已用过的立即作废
     * 3. `STS5.1806` 这个错误码必须判为终态，不能重试
     *
     * 导入的账号里三元组的键名是 rt / cv / jwk（不是 extra 里的全名），
     * 所以两个来源都要查。
     *
     * 缺任何一个都返回 null（表示「无法续期」而非「失败」），
     * 让调度器跳过而不是反复重试。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        // 三件套可能在两处：extra（登录时写的）或 accessToken 的 JSON（导入的账号）。
        // 实测导入格式的键名不同：rt / cv / jwk。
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
                // 传 provider：让 STS 端点和 client_id 也能被调参覆盖
                provider = id,
            )
            // 新凭据写回。refresh_token 是一次性的，必须立即持久化
            account.copy(
                accessToken = cred.securityToken,
                refreshToken = cred.refreshToken,
                expiresAtMs = parseExpiry(cred.expiresAt),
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

    /** 从存储的 JWK JSON 恢复 DPoP 密钥对。 */
    private fun restoreDpop(jwkJson: String): com.ribbon.gateway.channel.auth.DPop.KeyPairJwk {
        val jwk = JSONObject(jwkJson)
        val d = java.util.Base64.getUrlDecoder().decode(jwk.getString("d"))
        val x = java.util.Base64.getUrlDecoder().decode(jwk.getString("x"))
        val y = java.util.Base64.getUrlDecoder().decode(jwk.getString("y"))

        val params = java.security.AlgorithmParameters.getInstance("EC")
        params.init(java.security.spec.ECGenParameterSpec("secp256r1"))
        val ecSpec = params.getParameterSpec(java.security.spec.ECParameterSpec::class.java)

        val privSpec = java.security.spec.ECPrivateKeySpec(
            java.math.BigInteger(1, d), ecSpec)
        val pubSpec = java.security.spec.ECPublicKeySpec(
            java.security.spec.ECPoint(
                java.math.BigInteger(1, x),
                java.math.BigInteger(1, y),
            ),
            ecSpec,
        )
        val kf = java.security.KeyFactory.getInstance("EC")
        // java.security.KeyPair 的构造器是 (PublicKey, PrivateKey)，公钥在前。
        val keyPair = KeyPair(kf.generatePublic(pubSpec), kf.generatePrivate(privSpec))
        return com.ribbon.gateway.channel.auth.DPop.KeyPairJwk(
            keyPair = keyPair,
            privateKeyJwk = jwkJson,
            publicKeyJwk = JSONObject()
                .put("kty", "EC").put("crv", "P-256")
                .put("x", jwk.getString("x")).put("y", jwk.getString("y"))
                .toString(),
        )
    }

    /** 解析 ISO 时间串为毫秒。失败按 24 小时兜底（华为 STS 默认寿命）。 */
    private fun parseExpiry(raw: String): Long {
        if (raw.isEmpty()) return TimeSource.millis() + 86_400_000L
        return runCatching {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        }.getOrElse { TimeSource.millis() + 86_400_000L }
    }

    /** 拉模型表并写目录。对照旧项目 CodeArtsClient.kt:1204-1241。 */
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

    /** 取常规时段的计费倍率。对照旧项目 CodeArtsClient.kt:1252-1267。 */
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
            if (!resp.isSuccessful) return@withContext null
            val text = resp.body?.string().orEmpty()
            resp.close()

            // **实测：metrics 和 package 都在顶层，没有 data 包裹**。
            // 顶层 keys: metrics / model_metrics / start_date / end_date /
            //            package / show / is_teadmin / is_white_list
            val root = JSONObject(text)
            val pkg = root.optJSONObject("package") ?: return@withContext null

            val isCredit = pkg.optBoolean("is_credit_package", false)
            if (!isCredit) return@withContext null

            // 实测四类积分包（全部是 usage*PackageCredit）：
            //   usageTotalPackageCredit      总额   600.00 / 剩 599.98 / 用 0.02
            //   usageBasicPackageCredit      基础   500.00 / 剩 500.00
            //   usageOnDemandPackageCredit   按需     0
            //   usageBonusPackageCredit      赠送   100.00 / 剩  99.98
            //
            // ⚠️ 只报 usageTotalPackageCredit 的 remain 作为总额 ——
            // 其余三类是它的**分项拆解**，加起来会重复计算。
            val metrics = root.optJSONArray("metrics") ?: return@withContext null
            var total = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until metrics.length()) {
                val m = metrics.optJSONObject(i) ?: continue
                val name = m.optString("name")
                if (!name.startsWith("usage") || !name.contains("PackageCredit")) continue

                val amount = m.optDouble("package_credit_amount", 0.0)
                val remain = m.optDouble("package_credit_remain", 0.0)
                if (amount <= 0 && remain <= 0) continue

                // 只有 Total 计入总额，其余是分项
                if (name == TOTAL_CREDIT_METRIC) total = remain

                packages.add(
                    CreditPackage(
                        name = creditMetricLabel(name),
                        remaining = remain,
                        total = amount,
                        used = m.optDouble("package_credit_used", 0.0),
                        unit = "credit",
                    )
                )
            }
            if (total <= 0 && packages.isNotEmpty()) {
                // 兜底：没有 Total 条目时用分项之和
                total = packages.sumOf { it.remaining }
            }
            Credits(total = total, unit = "credit", packages = packages)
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
            // 实测：metrics / package 在顶层，没有 data 包裹
            val infoRoot = JSONObject(infoText)
            val pkg = infoRoot.optJSONObject("package") ?: return@withContext null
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
            // 实测：items 在 **data.items**，不在顶层。
            // 响应：{"code":0,"message":"ok","data":{"channel":"IDE",
            //        "serverTime":...,"items":[{"campaignId":34,
            //        "type":"USER_LOGIN","title":"每日签到领100积分",
            //        "claimable":false,"status":"CONFIRMED"}]}}
            val actRoot = JSONObject(actText)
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

            // 实测字段：claimable 布尔 + status 字符串
            // status: ELIGIBLE / CLAIMED / CONFIRMED / CONSUMED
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
            // 签到是写操作：非 2xx 直接失败，不能走到 Claimed(0) 假装成功
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode: ${claimText.take(150)}")
            }
            val claimData = JSONObject(claimText).optJSONObject("data")

            // ④ 确认
            if (claimData?.opt("id") != null) {
                val confirmUrl = SNAP + EP_CONFIRM
                val confirmBody = JSONObject().put("campaignId", campaignId).toString()
                val confirmHeaders = HuaweiSigner.sign(cred, "POST", confirmUrl, confirmBody.toByteArray()) + SNAP_EXTRA
                Http.client.newCall(
                    Request.Builder().url(confirmUrl).headers(confirmHeaders.toHeaders())
                        .post(confirmBody.toRequestBody("application/json".toMediaType())).build()
                ).execute().close()
            }

            val credit = claimData?.optDouble("benefitAmount", 0.0)
                ?: activity.optDouble("benefitAmount", 0.0)
            CheckinResult.Claimed(credit = credit, unit = "credit")
        } catch (e: Exception) {
            RLog.e("CodeArts", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }
}
