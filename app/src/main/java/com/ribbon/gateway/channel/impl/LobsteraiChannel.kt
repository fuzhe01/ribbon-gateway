package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.OAuthLoopback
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
import java.util.UUID

/**
 * LobsterAI（有道）。
 *
 * 域名与端点全部取自参考项目 `vendor/channel-pack/src/lobsterai*.ts`
 * （打包产物 `reference/xdpool/pack.js`）：
 * - 接口域名 `https://lobsterai-server.youdao.com`（pack.js:36658）
 * - 登录页 `https://lobsterai.youdao.com/portal#/login`（pack.js:36659、45043）
 * - 对话 `/api/proxy/v1/chat/completions`（pack.js:36418）
 * - 模型 `/api/models/available`（pack.js:36417）
 * - 登录换票 `/api/auth/exchange`（pack.js:36415）
 * - 续期 `/api/auth/refresh`（pack.js:36416）
 * - 积分 `/api/user/profile-summary`（pack.js:57981）
 * - 签到 `/api/client-activities/slot` → `/{code}/context` → `/{code}/actions/check_in`
 *   （pack.js:57979-58085）
 *
 * 登录是 loopback 换票：授权页授权后回调 `http://127.0.0.1:<port>/auth/callback?code=&state=`，
 * 再用 code 换 accessToken / refreshToken（pack.js:45040-45091）。
 *
 * 鉴权口径：Bearer + `User-Agent`，对话与模型列表另带
 * `X-LobsterAI-Client-Version` / `X-LobsterAI-Client-Capabilities`（pack.js:36567-36594）。
 * 续期、换票用匿名头（不带 Authorization），body 走 keyfrom 三件套。
 */
object LobsteraiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false, activityScoped = true),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsModelList = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "lobsterai"
    override val displayName = "LobsterAI"
    override val vendor = "有道"
    override val brandColor = 0xFFFF6A00

    /** 浏览器授权后回调本机端口，用 authCode 换票。 */
    override val loginKind = Channel.LoginKind.OAUTH

    /** 接口域名。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://lobsterai-server.youdao.com")

    /** 登录页域名。 */
    private val PORTAL: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://lobsterai.youdao.com")

    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "LobsterAI/0.1.0")

    /** 声明客户端能力，服务端按它过滤模型集合。 */
    private val CLIENT_CAPABILITIES: String
        get() = ChannelTuning.str(id, "clientCapabilities", "kimi-k3-agentic-v1,thinking-level-control-v1")

    /** 客户端版本兜底值，取不到远端版本时用它。 */
    private val CLIENT_VERSION_FALLBACK: String
        get() = ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "2026.9.4")

    /** 客户端版本号查询接口。 */
    private val VERSION_API: String
        get() = ChannelTuning.str(id, "clientVersionApi",
            "https://api-overmind.youdao.com/openapi/get/luna/hardware/lobsterai/prod/update")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/api/proxy/v1/chat/completions")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/api/models/available")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/auth/refresh")

    private val EP_EXCHANGE: String
        get() = ChannelTuning.str(id, "epAuthExchange", "/api/auth/exchange")

    private val EP_PROFILE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/user/profile-summary")

    private val EP_ACTIVITY_SLOT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/api/client-activities/slot")

    /** 活动上下文：`{code}/context`。 */
    private val EP_ACTIVITY_CONTEXT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASKS, "/api/client-activities")

    /** 签到动作：`{code}/actions/check_in`。 */
    private val EP_ACTIVITY_CHECKIN: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM, "/actions/check_in")

    /** loopback 回调路径。 */
    private val CALLBACK_PATH: String
        get() = ChannelTuning.str(id, "callbackPath", "/auth/callback")

    /** 本地回调端口。 */
    private const val CALLBACK_PORT = 18083

    // ── 客户端版本号 ────────────────────────────────────────────────

    @Volatile private var cachedVersion: String = ""
    @Volatile private var cachedVersionAtMs: Long = 0L
    @Volatile private var versionFetching: Boolean = false

    /** 缓存有效期。 */
    private const val VERSION_TTL_MS = 12L * 60 * 60 * 1000

    /** 已解析的版本号；没解析过返回兜底值。非阻塞，供界面调用。 */
    fun clientVersion(): String {
        val now = TimeSource.millis()
        val v = cachedVersion
        if (v.isNotEmpty() && now - cachedVersionAtMs < VERSION_TTL_MS) return v
        warmVersionAsync()
        return v.ifEmpty { CLIENT_VERSION_FALLBACK }
    }

    /** 拉取版本号（阻塞，只在 IO 线程调用）。 */
    private fun resolveVersion(): String {
        val now = TimeSource.millis()
        val v = cachedVersion
        if (v.isNotEmpty() && now - cachedVersionAtMs < VERSION_TTL_MS) return v
        val fetched = fetchVersion()
        if (fetched.isNotEmpty()) {
            cachedVersion = fetched
            cachedVersionAtMs = TimeSource.millis()
            return fetched
        }
        return CLIENT_VERSION_FALLBACK
    }

    /** 后台预热版本号，避免界面线程发网络。 */
    private fun warmVersionAsync() {
        if (versionFetching) return
        versionFetching = true
        runCatching {
            Thread({
                runCatching {
                    val fetched = fetchVersion()
                    if (fetched.isNotEmpty()) {
                        cachedVersion = fetched
                        cachedVersionAtMs = TimeSource.millis()
                    }
                }
                versionFetching = false
            }, "lobsterai-version").apply { isDaemon = true; start() }
        }.onFailure { versionFetching = false }
    }

    /** 从更新接口取 `data.value.version`。 */
    private fun fetchVersion(): String {
        val req = Request.Builder()
            .url(VERSION_API)
            .headers(mapOf("Accept" to "application/json", "User-Agent" to UA).toHeaders())
            .get()
            .build()
        return runCatching {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return ""
            val version = JSONObject(text).optJSONObject("data")
                ?.optJSONObject("value")
                ?.optString("version")
                .orEmpty()
            if (!Regex("""^(\d+(?:\.\d+)*)(?:-[0-9A-Za-z.-]+)?$""").matches(version)) "" else version
        }.getOrDefault("")
    }

    // ── 请求头 ─────────────────────────────────────────────────────

    /** 账号鉴权头。 */
    private fun authHeaders(account: Account, accept: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${account.accessToken}",
        "Accept" to accept,
        "Content-Type" to "application/json",
        "User-Agent" to UA,
    )

    /** 对话头：Accept 收流，并声明客户端能力与版本。 */
    private fun chatHeaders(account: Account, version: String): Map<String, String> =
        authHeaders(account, "text/event-stream, application/json") + mapOf(
            "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
            "X-LobsterAI-Client-Version" to version,
        )

    /** 模型列表头。 */
    private fun modelsHeaders(account: Account, version: String): Map<String, String> =
        authHeaders(account, "application/json") + mapOf(
            "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
            "X-LobsterAI-Client-Version" to version,
        )

    /** 匿名头：换票与续期不带 Authorization。 */
    private fun anonymousHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "User-Agent" to UA,
    )

    // ── 登录 ───────────────────────────────────────────────────────

    /** 一次登录会话的会话标识，换票与后续续期都要带。 */
    private data class LoginSession(
        val uuid: String,
        val firstKeyfrom: String,
        val latestKeyfrom: String,
    )

    @Volatile private var pendingSession: LoginSession? = null
    @Volatile private var pendingState: String = ""
    @Volatile private var callbackPrefix: String = ""

    /** 本次登录的回调前缀，界面要用它拦回调。 */
    fun sessionCallbackPrefix(): String = callbackPrefix

    /** 本次登录的 state，回调缺 state 时用它。 */
    fun sessionState(): String = pendingState

    /** 构造授权地址，同时生成本次会话的 uuid / keyfrom 与回调端口。 */
    fun buildLoginUrl(): OAuthStart {
        val now = TimeSource.millis()
        val session = LoginSession(
            uuid = UUID.randomUUID().toString(),
            firstKeyfrom = now.toString(),
            latestKeyfrom = now.toString(),
        )
        val state = UUID.randomUUID().toString()
        pendingSession = session
        pendingState = state
        val port = OAuthLoopback.pickCallbackPort(CALLBACK_PORT)
        callbackPrefix = "http://127.0.0.1:$port$CALLBACK_PATH"
        val query = buildString {
            append("source=electron")
            append("&redirect_uri=").append(enc(callbackPrefix))
            append("&state=").append(enc(state))
        }
        return OAuthStart(
            authUrl = "$PORTAL/portal#/login?$query",
            callbackPrefix = callbackPrefix,
            waitForCallback = true,
        )
    }

    /** OAuth 入口：给界面拿授权地址与回调前缀。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        resolveVersion()
        buildLoginUrl()
    }

    /** OAuth 完成：用回调 URL 里的 code 换账号。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        loginFromCallback(payload.orEmpty(), displayName)
    }

    /**
     * 从回调 URL 换账号。
     *
     * @param callbackUrl 形如 `http://127.0.0.1:18083/auth/callback?code=xxx&state=yyy`。
     */
    suspend fun loginFromCallback(callbackUrl: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val code = OAuthLoopback.queryParam(callbackUrl, "code")
            if (code.isEmpty()) {
                RLog.w("Lobsterai", "登录回调里没有 code")
                return@withContext null
            }
            val gotState = OAuthLoopback.queryParam(callbackUrl, "state")
            val expect = pendingState
            if (expect.isNotEmpty() && gotState.isNotEmpty() && gotState != expect) {
                RLog.w("Lobsterai", "登录回调 state 不匹配")
                return@withContext null
            }
            val session = pendingSession ?: LoginSession(
                uuid = UUID.randomUUID().toString(),
                firstKeyfrom = TimeSource.millis().toString(),
                latestKeyfrom = TimeSource.millis().toString(),
            )
            exchangeAuthCode(code, session, nickname)
        }

    /** `POST /api/auth/exchange`，body 为 authCode + keyfrom 三件套 + 版本。 */
    private fun exchangeAuthCode(code: String, session: LoginSession, nickname: String): Account? {
        val version = resolveVersion()
        val body = JSONObject()
            .put("authCode", code)
            .put("firstKeyfrom", session.firstKeyfrom)
            .put("latestKeyfrom", session.latestKeyfrom)
            .put("uuid", session.uuid)
            .put("version", version)
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_EXCHANGE)
            .headers(anonymousHeaders().toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val httpCode = resp.code
        resp.close()
        if (httpCode !in 200..299) {
            RLog.e("Lobsterai", "换取凭据失败 HTTP $httpCode ${text.take(150)}")
            return null
        }
        val data = envelopeData(text)
        if (data == null) {
            RLog.e("Lobsterai", "换取凭据响应异常 ${text.take(150)}")
            return null
        }
        val access = data.optString("accessToken")
        if (access.isEmpty()) {
            RLog.e("Lobsterai", "换取凭据响应缺少 accessToken")
            return null
        }
        val user = data.optJSONObject("user") ?: JSONObject()
        val expiresIn = data.optDouble("expiresIn", 0.0)
        val now = TimeSource.millis()
        val expiresAt = if (expiresIn > 0) now + (expiresIn * 1000).toLong() else 0L
        val userId = user.optString("userId")
        val yid = user.optString("yid")
        val uid = user.optString("id").ifEmpty { userId }.ifEmpty { yid }
            .ifEmpty { sha256Short(access) }
        return Account(
            uid = uid,
            provider = id,
            nickname = maskPhoneTail(user.optString("nickname")).ifEmpty { nickname },
            accessToken = access,
            refreshToken = data.optString("refreshToken"),
            expiresAtMs = expiresAt,
            issuedAtMs = now,
            enabled = true,
            extra = JSONObject()
                .put("uuid", session.uuid)
                .put("first_keyfrom", session.firstKeyfrom)
                .put("latest_keyfrom", session.latestKeyfrom)
                .put("user_id", userId)
                .put("yid", yid),
        )
    }

    // ── 对话 ───────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val req = Request.Builder()
            .url(BASE + EP_CHAT)
            .headers(chatHeaders(account, clientVersion()).toHeaders())
            .post(body.toString().toByteArray(Charsets.UTF_8)
                .toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classify(resp.code, text),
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
                RLog.e("Lobsterai", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    // ── 续期 ───────────────────────────────────────────────────────

    /** `POST /api/auth/refresh`，refreshToken 换新 accessToken。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val refreshToken = account.refreshToken
        if (refreshToken.isEmpty()) {
            throw RefreshFailure.TokenExpired("缺少 refresh_token，请重新登录")
        }
        val version = resolveVersion()
        val body = JSONObject()
            .put("firstKeyfrom", account.extra.optString("first_keyfrom"))
            .put("latestKeyfrom", account.extra.optString("latest_keyfrom"))
            .put("version", version)
            .put("refreshToken", refreshToken)
            .apply {
                account.extra.optString("uuid").takeIf { it.isNotEmpty() }?.let { put("uuid", it) }
                account.extra.optString("user_id").takeIf { it.isNotEmpty() }?.let { put("userId", it) }
            }
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_REFRESH)
            .headers(anonymousHeaders().toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code == 401 || code == 403) {
            throw RefreshFailure.TokenExpired("HTTP $code")
        }
        val data = envelopeData(text)
            ?: throw RefreshFailure.Other("续期失败 HTTP $code: ${text.take(120)}")
        val newToken = data.optString("accessToken")
        if (newToken.isEmpty()) {
            throw RefreshFailure.TokenExpired("续期响应缺少 accessToken")
        }
        val expiresIn = data.optDouble("expiresIn", 0.0)
        val now = TimeSource.millis()
        val expiresAt = when {
            expiresIn > 0 -> now + (expiresIn * 1000).toLong()
            else -> account.expiresAtMs
        }
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refreshToken").ifEmpty { account.refreshToken },
            expiresAtMs = expiresAt,
        )
    }

    // ── 积分 ───────────────────────────────────────────────────────

    /** `GET /api/user/profile-summary`，取总积分与各积分包。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_PROFILE)
            .headers(authHeaders(account, "application/json").toHeaders())
            .get()
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val data = envelopeData(text) ?: return@withContext null
            val packages = mutableListOf<CreditPackage>()
            val items = data.optJSONArray("creditItems")
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val remaining = item.optDouble("creditsRemaining", 0.0)
                    val type = item.optString("type")
                    val label = item.optString("label")
                    packages.add(
                        CreditPackage(
                            name = label.ifEmpty { type }.ifEmpty { "积分包" },
                            remaining = remaining,
                            total = 0.0,
                            used = 0.0,
                            unit = "credit",
                        )
                    )
                }
            }
            // 同一包名下取最大剩余量当额度面值，其余记为已用。
            val faceByGroup = mutableMapOf<String, Double>()
            for (p in packages) {
                val cur = faceByGroup[p.name] ?: 0.0
                if (p.remaining > cur) faceByGroup[p.name] = p.remaining
            }
            val normalized = packages.map { p ->
                val face = faceByGroup[p.name] ?: 0.0
                if (face > 0) {
                    p.copy(total = round(face), used = round(maxOf(0.0, face - p.remaining)))
                } else p
            }
            val total = round(data.optDouble("totalCreditsRemaining", 0.0))
            if (total == 0.0 && normalized.isEmpty()) return@withContext null
            Credits(total = total, unit = "credit", packages = normalized)
        } catch (e: Exception) {
            RLog.e("Lobsterai", "查询积分失败", e)
            null
        }
    }

    // ── 签到 ───────────────────────────────────────────────────────

    /**
     * 每日签到，三步：
     * 1. `GET /api/client-activities/slot` 取 slotState / activityCode / configRevision
     * 2. `GET /api/client-activities/{code}/context` 取 claimedToday / actions
     * 3. `POST /api/client-activities/{code}/actions/check_in` 领取
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val version = resolveVersion()
            val slotQuery = buildString {
                append("placement=desktop_sidebar")
                append("&clientVersion=").append(enc(version))
                append("&containerApiVersion=2")
                append("&platform=win32")
            }
            val slotResp = getJson(BASE + EP_ACTIVITY_SLOT + "?" + slotQuery, account)
                ?: return@withContext CheckinResult.Failed("活动点位查询失败")
            val slotData = slotResp.optJSONObject("data")
                ?: return@withContext CheckinResult.NotEligible("无活动点位")
            val slotState = slotData.optString("slotState")
            val activity = slotData.optJSONObject("activity") ?: JSONObject()
            val activityCode = activity.optString("activityCode")
            val configRevision = activity.optLong("configRevision", 0L)
            if (slotState != "available" || activityCode.isEmpty()) {
                return@withContext CheckinResult.NotEligible("无可用活动 slotState=$slotState")
            }

            val ctxUrl = BASE + EP_ACTIVITY_CONTEXT + "/" + enc(activityCode) +
                "/context?configRevision=" + configRevision
            val ctxResp = getJson(ctxUrl, account)
                ?: return@withContext CheckinResult.Failed("活动上下文查询失败")
            val ctxData = ctxResp.optJSONObject("data")
                ?: return@withContext CheckinResult.NotEligible("无活动上下文")
            val claimedToday = ctxData.optJSONObject("state")?.optBoolean("claimedToday", false) == true
            if (claimedToday) return@withContext CheckinResult.AlreadyClaimed
            val actions = ctxData.optJSONArray("actions")
            val canCheckIn = actions != null && (0 until actions.length())
                .any { actions.optString(it) == "check_in" }
            if (!canCheckIn) return@withContext CheckinResult.NotEligible("当前不可签到")

            val claimBody = JSONObject()
                .put("configRevision", configRevision)
                .put("idempotencyKey", UUID.randomUUID().toString())
                .put("payload", JSONObject())
                .toString()
            val claimUrl = BASE + EP_ACTIVITY_CONTEXT + "/" + enc(activityCode) + EP_ACTIVITY_CHECKIN
            val claimResp = postJson(claimUrl, account, claimBody)
                ?: return@withContext CheckinResult.Failed("领取失败")
            val result = claimResp.optJSONObject("data")?.optJSONObject("result") ?: JSONObject()
            val gained = listOf("creditsGranted", "rewardCredits", "credits")
                .firstNotNullOfOrNull { key ->
                    val v = result.optDouble(key, Double.NaN)
                    if (v.isNaN()) null else v
                } ?: 0.0
            CheckinResult.Claimed(credit = gained, unit = "credit")
        } catch (e: Exception) {
            RLog.e("Lobsterai", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    // ── 模型列表 ───────────────────────────────────────────────────

    /** `GET /api/models/available`，query 是 keyfrom 身份载荷。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val version = resolveVersion()
            val query = keyfromQuery(account, version)
            val url = if (query.isEmpty()) BASE + EP_MODELS else BASE + EP_MODELS + "?" + query
            val req = Request.Builder()
                .url(url)
                .headers(modelsHeaders(account, version).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("Lobsterai", "模型列表失败 HTTP $code")
                return@withContext emptyList()
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            if (o.optInt("code", -1) != 0) return@withContext emptyList()
            val arr = o.optJSONArray("data")
                ?: o.optJSONObject("data")?.optJSONArray("data")
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val modelId = item.optString("modelId")
                    if (modelId.isNotEmpty()) add(modelId)
                }
            }
        } catch (e: Exception) {
            RLog.e("Lobsterai", "模型列表异常", e)
            emptyList()
        }
    }

    /** 凭据到期时间。 */
    override fun expiresAt(account: Account): Long = account.expiresAtMs

    // ── 内部工具 ───────────────────────────────────────────────────

    /** keyfrom 身份载荷，拼成 URL query（空值不拼）。 */
    private fun keyfromQuery(account: Account, version: String): String {
        val pairs = listOf(
            "firstKeyfrom" to account.extra.optString("first_keyfrom"),
            "latestKeyfrom" to account.extra.optString("latest_keyfrom"),
            "version" to version,
            "uuid" to account.extra.optString("uuid"),
            "userId" to account.extra.optString("user_id"),
        )
        return pairs.filter { it.second.isNotEmpty() }
            .joinToString("&") { enc(it.first) + "=" + enc(it.second) }
    }

    /** GET 一个业务响应，成功返回整个 JSON 对象。 */
    private fun getJson(url: String, account: Account): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .headers(authHeaders(account, "application/json").toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) return null
        return envelopeOk(text)
    }

    /** POST 一个业务响应，成功返回整个 JSON 对象。 */
    private fun postJson(url: String, account: Account, body: String): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .headers(authHeaders(account, "application/json").toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) return null
        return envelopeOk(text)
    }

    /** 解包：code==0 且 data 是对象才算成功。 */
    private fun envelopeData(text: String): JSONObject? = envelopeOk(text)?.optJSONObject("data")

    /** 解包：code==0（data 允许为空）。 */
    private fun envelopeOk(text: String): JSONObject? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return if (o.optInt("code", -1) == 0) o else null
    }

    /** 额度耗尽文案。 */
    private val CREDIT_MARKERS = listOf(
        "insufficient credit", "no credit", "credit exhausted", "out of credit",
        "quota exceeded", "quota exhaust", "payment required", "credit not enough",
        "not enough credit", "freecreditsused", "free credits used", "free quota",
        "quota used up", "upgrade your plan", "upgrade to continue",
        "积分不足", "额度不足", "余额不足", "积分用完", "额度用尽",
        "没有积分", "积分耗尽", "额度已用完", "升级套餐",
    )

    /** 会话失效标记。 */
    private val SESSION_DEAD_MARKERS = listOf(
        "40100", "40101", "token rejected", "refresh token was rejected",
    )

    /** 上游错误分类。 */
    private fun classify(httpCode: Int, body: String): ErrorKind {
        if (httpCode == 402) return ErrorKind.Quota
        val lower = body.lowercase()
        if (CREDIT_MARKERS.any { lower.contains(it.lowercase()) || body.contains(it) }) {
            return ErrorKind.Quota
        }
        if (SESSION_DEAD_MARKERS.any { body.contains(it) }) return ErrorKind.AuthInvalid
        return when {
            httpCode == 429 -> ErrorKind.RateLimited
            httpCode == 404 -> ErrorKind.ModelGone
            httpCode == 401 || httpCode == 403 -> ErrorKind.AuthInvalid
            httpCode >= 500 -> ErrorKind.Unknown
            httpCode >= 400 -> ErrorKind.ParamError
            else -> ErrorKind.Unknown
        }
    }

    /** 昵称是手机号时只留前 3 后 2 位。 */
    private fun maskPhoneTail(value: String): String {
        val trimmed = value.trim()
        if (!Regex("""^1\d{10}$""").matches(trimmed)) return trimmed
        val stars = "*".repeat(trimmed.length - 5)
        return trimmed.take(3) + stars + trimmed.takeLast(2)
    }

    /** accessToken 派生 uid。 */
    private fun sha256Short(value: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            .take(16)
    }.getOrDefault(value.take(16))

    private fun round(value: Double): Double = Math.round(value * 100) / 100.0

    /** RFC 3986 编码。 */
    private fun enc(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8")
            .replace("+", "%20")
            .replace("!", "%21")
            .replace("'", "%27")
            .replace("(", "%28")
            .replace(")", "%29")
            .replace("*", "%2A")
}
