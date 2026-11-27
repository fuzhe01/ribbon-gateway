package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.DeviceCodeProtocol
import com.ribbon.gateway.channel.auth.DeviceCodeSession
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Cline（api.cline.bot）。
 *
 * 登录走 WorkOS 设备码：拿 user_code → 用户在浏览器里确认 → 轮询 WorkOS 换
 * access/refresh token → 到 `/api/v1/auth/register` 换 Cline 自己的令牌。
 */
object ClineChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    DeviceCodeProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 3_600_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
        creditUnit = "USD",
    )

    override val id = "cline"
    override val displayName = "Cline"
    override val region = Channel.Region.INTL
    override val vendor = "Cline Bot"
    override val brandColor = 0xFF5B5BD6

    /** WorkOS 设备码登录。 */
    override val loginKind = Channel.LoginKind.DEVICE_CODE

    // ── 端点（可调参）──────────────────────────────────────────────

    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://api.cline.bot")

    private val WORKOS_BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://api.workos.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/v1/chat/completions")

    private val EP_BALANCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/v1/users/{accountId}/balance")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/api/v1/models")

    private val EP_RECOMMENDED: String
        get() = ChannelTuning.str(id, "epRecommendedModels",
            "/api/v1/ai/cline/recommended-models")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/v1/auth/refresh")

    private val EP_REGISTER: String
        get() = ChannelTuning.str(id, "epRegister", "/api/v1/auth/register")

    private val EP_DEVICE_AUTH: String
        get() = ChannelTuning.str(id, "epDeviceAuth", "/user_management/authorize/device")

    private val EP_DEVICE_TOKEN: String
        get() = ChannelTuning.str(id, "epDeviceToken", "/user_management/authenticate")

    private val CLIENT_ID: String
        get() = ChannelTuning.str(id, "workosClientId", "client_01K3A541FN8TA3EPPHTD2325AR")

    /** 授权头前缀。不带前缀的令牌要补上。 */
    private val TOKEN_PREFIX: String
        get() = ChannelTuning.str(id, "tokenPrefix", "workos:")

    private const val DEVICE_EXPIRES_MS = 300_000L
    private const val DEVICE_INTERVAL_SEC = 5

    private val JSON = "application/json".toMediaType()
    private val FORM = "application/x-www-form-urlencoded".toMediaType()

    private fun enc(v: String): String = java.net.URLEncoder.encode(v, "UTF-8")

    private fun authValue(token: String): String {
        val t = token.trim()
        if (t.isEmpty()) return ""
        return if (t.startsWith(TOKEN_PREFIX)) t else TOKEN_PREFIX + t
    }

    /** 客户端标识头。 */
    private fun clientHeaders(): Map<String, String> = mapOf(
        "HTTP-Referer" to ChannelTuning.str(id, "referer", "https://cline.bot"),
        "X-Title" to ChannelTuning.str(id, "clientTitle", "Cline"),
        "X-IS-MULTIROOT" to "false",
        "X-CLIENT-TYPE" to ChannelTuning.str(id, "clientType", "cline-sdk"),
    )

    private fun headers(account: Account): Map<String, String> =
        mapOf(
            "Authorization" to "Bearer ${authValue(account.accessToken)}",
            "Accept" to "application/json",
        ) + clientHeaders()

    // ── 对话 ──────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(
                (headers(account) + mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "text/event-stream",
                )).toHeaders()
            )
            .post(raw.toRequestBody(JSON))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    val code = resp.code
                    resp.close()
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.CHAT,
                        "HTTP $code: " + text.take(160))
                    return@withContext ChatResult.Failed(
                        code = code,
                        kind = ErrorClassifier.classify(code, text),
                        message = "HTTP $code: ${text.take(200)}",
                        raw = text,
                        retryAfter = null,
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
                RLog.e("Cline", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown,
                    message = e.message ?: "网络错误")
            }
        }
    }

    // ── 额度 ──────────────────────────────────────────────────────

    /**
     * 账户余额（USD）。
     *
     * `GET /api/v1/users/{accountId}/balance` → `{success, data:{balance}}`，
     * balance 要除以 [BALANCE_SCALE]。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val userId = account.extra.optString("account_id").trim()
        if (userId.isEmpty()) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS,
                "凭据缺少 account_id，无法查余额")
            return@withContext null
        }
        val url = BASE + EP_BALANCE.replace("{accountId}", enc(userId))
        try {
            val (code, text) = getRaw(url, account)
            if (code !in 200..299) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS,
                    "HTTP $code: " + text.take(160))
                return@withContext null
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext null
            if (!o.optBoolean("success", true) && o.optString("error").isNotEmpty()) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS,
                    o.optString("error").take(160))
                return@withContext null
            }
            val data = o.optJSONObject("data") ?: return@withContext null
            val raw = data.optDouble("balance", -1.0)
            if (raw < 0) {
                ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS, "响应缺少 balance 字段")
                return@withContext null
            }
            val total = Math.round(raw / BALANCE_SCALE * 100) / 100.0
            Credits(
                total = total,
                unit = "USD",
                packages = listOf(
                    CreditPackage(
                        name = "Cline 账户余额",
                        remaining = total,
                        total = total,
                        used = 0.0,
                        unit = "USD",
                    )
                ),
            )
        } catch (e: Exception) {
            RLog.e("Cline", "查询余额失败", e)
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.CREDITS,
                e.message ?: "查询余额失败")
            null
        }
    }

    /** Cline 按量计费，没有签到接口。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 上游余额缩放因子：十万分之一美元。 */
    const val BALANCE_SCALE = 1e5

    // ── 模型 ──────────────────────────────────────────────────────

    /**
     * 模型 id 列表。
     *
     * 主源 `GET /api/v1/models`（需鉴权，取 `data[].id`），
     * 拿不到时退到免鉴权的推荐目录（free / recommended / clinePass 三段）。
     */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val out = LinkedHashSet<String>()
        val (code, text) = getRaw(BASE + EP_MODELS, account)
        if (code in 200..299) {
            val arr = runCatching { JSONObject(text).optJSONArray("data") }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val mid = arr.optJSONObject(i)?.optString("id").orEmpty().trim()
                    if (mid.isNotEmpty()) out.add(mid)
                }
            }
        } else {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                "HTTP $code: " + text.take(160))
        }
        if (out.isEmpty()) {
            val (c2, t2) = getRaw(BASE + EP_RECOMMENDED, null)
            if (c2 in 200..299) {
                val o = runCatching { JSONObject(t2) }.getOrNull()
                for (key in listOf("free", "recommended", "clinePass")) {
                    val arr = o?.optJSONArray(key) ?: continue
                    for (i in 0 until arr.length()) {
                        val mid = arr.optJSONObject(i)?.optString("id").orEmpty().trim()
                        if (mid.isNotEmpty()) out.add(mid)
                    }
                }
            }
        }
        out.toList()
    }

    // ── 续期 ──────────────────────────────────────────────────────

    /** refresh_token 换新令牌：`POST /api/v1/auth/refresh`。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken.trim()
        if (rt.isEmpty()) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.REFRESH, "无 refresh_token")
            return@withContext null
        }
        val body = JSONObject()
            .put("refreshToken", rt)
            .put("grantType", "refresh_token")
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_REFRESH)
            .headers(
                (clientHeaders() + mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                )).toHeaders()
            )
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON))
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
            throw RefreshFailure.TokenExpired("续期被拒 HTTP $code")
        }
        if (code !in 200..299) {
            throw RefreshFailure.Other("续期失败 HTTP $code：" + text.take(160))
        }
        val payload = TokenPayload.parse(runCatching { JSONObject(text) }.getOrNull())
        if (payload.accessToken.isEmpty()) {
            throw RefreshFailure.TokenExpired("续期响应缺少访问令牌")
        }
        val extra = JSONObject(account.extra.toString())
        payload.accountId?.let { extra.put("account_id", it) }
        payload.email?.let { extra.put("email", it) }
        val now = TimeSource.millis()
        account.copy(
            accessToken = authValue(payload.accessToken),
            refreshToken = payload.refreshToken ?: rt,
            expiresAtMs = payload.expiresAtMs ?: account.expiresAtMs,
            issuedAtMs = now,
            authInvalid = false,
            extra = extra,
        )
    }

    // ── 设备码登录 ────────────────────────────────────────────────

    override suspend fun start(): DeviceCodeSession = withContext(Dispatchers.IO) {
        val auth = requestDeviceAuthorization()
        DeviceCodeSession(
            userCode = auth.userCode,
            verifyUrl = auth.verifyUrl,
            intervalSec = auth.intervalSec,
            poll = { pollDeviceToken(auth) },
        )
    }

    /** 一次设备码授权的会话参数。 */
    private class DeviceAuth(
        val deviceCode: String,
        val userCode: String,
        val verifyUrl: String,
        val expiresInMs: Long,
        val intervalSec: Int,
    )

    /** 申请设备码：`POST $WORKOS_BASE/user_management/authorize/device`。 */
    private fun requestDeviceAuthorization(): DeviceAuth {
        val form = "client_id=" + enc(CLIENT_ID)
        val req = Request.Builder()
            .url(WORKOS_BASE + EP_DEVICE_AUTH)
            .headers(
                mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Accept" to "application/json",
                ).toHeaders()
            )
            .post(form.toRequestBody(FORM))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            val detail = runCatching { JSONObject(text).optString("error_description") }
                .getOrNull().orEmpty()
            throw IllegalStateException(
                "设备码授权失败（HTTP $code）" + if (detail.isEmpty()) "" else "：$detail"
            )
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw IllegalStateException("设备码响应不是 JSON")
        val deviceCode = o.optString("device_code")
        val userCode = o.optString("user_code")
        val verifyUrl = o.optString("verification_uri_complete")
            .ifEmpty { o.optString("verification_uri") }
        if (deviceCode.isEmpty() || userCode.isEmpty() || verifyUrl.isEmpty()) {
            throw IllegalStateException("设备码授权响应缺少必要字段")
        }
        val expires = o.optLong("expires_in", 0L).let { if (it > 0) it * 1000 else DEVICE_EXPIRES_MS }
        val interval = o.optInt("interval", 0).let { if (it > 0) it else DEVICE_INTERVAL_SEC }
        return DeviceAuth(deviceCode, userCode, verifyUrl, expires, interval)
    }

    /**
     * 轮询 WorkOS 换令牌，成功后到 `/api/v1/auth/register` 换 Cline 令牌。
     *
     * 返回 null = 用户还没确认。
     */
    private suspend fun pollDeviceToken(auth: DeviceAuth): Account? {
        val deadline = TimeSource.millis() + auth.expiresInMs
        var interval = auth.intervalSec
        while (TimeSource.millis() <= deadline) {
            val r = withContext(Dispatchers.IO) { requestDeviceToken(auth) }
            if (r.code in 200..299) {
                if (r.access.isEmpty() || r.refresh.isEmpty()) {
                    throw IllegalStateException("WorkOS 令牌响应缺少必要字段")
                }
                return withContext(Dispatchers.IO) { registerTokens(r.access, r.refresh) }
            }
            when (r.error) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 1
                "access_denied", "expired_token", "invalid_grant" ->
                    throw IllegalStateException(
                        "授权失败：" + r.description.ifEmpty { r.error }
                    )
                else -> throw IllegalStateException(
                    "轮询令牌失败（HTTP ${r.code}）" +
                        if (r.description.isEmpty()) "" else "：" + r.description
                )
            }
            delay(interval * 1000L)
        }
        throw IllegalStateException("登录等待已超时，请重新发起登录")
    }

    /** 一次令牌轮询的结果。 */
    private class DeviceTokenOutcome(
        val code: Int,
        val access: String = "",
        val refresh: String = "",
        val error: String = "",
        val description: String = "",
    )

    /** 轮询一次：`POST $WORKOS_BASE/user_management/authenticate`。 */
    private fun requestDeviceToken(auth: DeviceAuth): DeviceTokenOutcome {
        val form = "grant_type=" + enc(DEVICE_GRANT) +
            "&device_code=" + enc(auth.deviceCode) +
            "&client_id=" + enc(CLIENT_ID)
        val req = Request.Builder()
            .url(WORKOS_BASE + EP_DEVICE_TOKEN)
            .headers(
                mapOf(
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "Accept" to "application/json",
                ).toHeaders()
            )
            .post(form.toRequestBody(FORM))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        val o = runCatching { JSONObject(text) }.getOrNull() ?: JSONObject()
        return DeviceTokenOutcome(
            code = code,
            access = o.optString("access_token"),
            refresh = o.optString("refresh_token"),
            error = o.optString("error"),
            description = o.optString("error_description"),
        )
    }

    /** 用 WorkOS 令牌换 Cline 令牌并组装账号。 */
    private fun registerTokens(access: String, refresh: String): Account {
        val body = JSONObject()
            .put("accessToken", access)
            .put("refreshToken", refresh)
            .toString()
        val req = Request.Builder()
            .url(BASE + EP_REGISTER)
            .headers(
                (clientHeaders() + mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                )).toHeaders()
            )
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            throw IllegalStateException("令牌注册失败（HTTP $code）：" + text.take(200))
        }
        val payload = TokenPayload.parse(runCatching { JSONObject(text) }.getOrNull())
        val token = payload.accessToken.ifEmpty { access }
        val refreshToken = payload.refreshToken ?: refresh
        val accountId = payload.accountId.orEmpty()
        val email = payload.email.orEmpty()
        val nickname = email.ifEmpty { payload.displayName ?: accountId }
        val extra = JSONObject()
        if (accountId.isNotEmpty()) extra.put("account_id", accountId)
        if (email.isNotEmpty()) extra.put("email", email)
        return Account(
            uid = accountId.ifEmpty { email }.ifEmpty { "cline-" + TimeSource.millis() },
            provider = id,
            nickname = nickname,
            accessToken = authValue(token),
            refreshToken = refreshToken,
            expiresAtMs = payload.expiresAtMs ?: 0L,
            issuedAtMs = TimeSource.millis(),
            extra = extra,
        )
    }

    private const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

    // ── 令牌响应解析 ──────────────────────────────────────────────

    /** `{accessToken, refreshToken, expiresAt, userInfo{...}}`，也接受 `data` 包一层。 */
    private class TokenPayload(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtMs: Long?,
        val accountId: String?,
        val email: String?,
        val displayName: String?,
    ) {
        companion object {
            fun parse(o: JSONObject?): TokenPayload {
                if (o == null) return TokenPayload("", null, null, null, null, null)
                val inner = o.optJSONObject("data") ?: o
                val user = inner.optJSONObject("userInfo")
                val accountId = (if (user == null) null else readString(user, "clineUserId", "accountId"))
                    ?: readString(inner, "accountId", "account_id")
                val email = (if (user == null) null else readString(user, "email"))
                    ?: readString(inner, "email")
                val first = if (user == null) null else readString(user, "firstName")
                val last = if (user == null) null else readString(user, "lastName")
                val display = listOfNotNull(first, last).joinToString(" ").trim()
                val expiresRaw = inner.optString("expiresAt")
                    .ifEmpty { inner.optString("expires_at") }
                    .ifEmpty { inner.optString("expire_time") }
                return TokenPayload(
                    accessToken = readString(inner, "accessToken", "access_token").orEmpty(),
                    refreshToken = readString(inner, "refreshToken", "refresh_token"),
                    expiresAtMs = parseTimestamp(expiresRaw),
                    accountId = accountId,
                    email = email,
                    displayName = display.ifEmpty { null },
                )
            }
        }
    }

    /** 发一次 GET，返回 (状态码, 响应体)。account 为 null 时不带鉴权头。 */
    private fun getRaw(url: String, account: Account?): Pair<Int, String> {
        val h = if (account == null) clientHeaders() else headers(account)
        val req = Request.Builder().url(url).headers(h.toHeaders()).get().build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        return code to text
    }
}

/** 按候选键取第一个非空字符串。 */
private fun readString(o: JSONObject, vararg keys: String): String? {
    for (k in keys) {
        val v = o.optString(k).trim()
        if (v.isNotEmpty()) return v
    }
    return null
}

/** 秒 / 毫秒数字或 ISO 串 → 毫秒。 */
private fun parseTimestamp(raw: String): Long? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    val numeric = t.toLongOrNull()
    if (numeric != null) {
        if (numeric <= 0L) return null
        return if (numeric < 1_000_000_000_000L) numeric * 1000 else numeric
    }
    return runCatching { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() }
        .recoverCatching { java.time.Instant.parse(t).toEpochMilli() }
        .getOrNull()
}
