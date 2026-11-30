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
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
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
import java.security.MessageDigest

/**
 * Magicrew（超级麦吉），国内站。
 *
 * 两套凭据两种头：
 * - 业务接口（模型表/额度/签到）：`Authorization: Bearer <登录JWT>` + organization-code
 * - 模型网关 `/v1/chat/completions`：`Authorization: Bearer <mgw_ api_key>`，
 *   key 用 JWT 在 `/api/v1/model-gateway/tokens` 现签（2 小时），refresh_token 一次性轮换。
 * 边缘按 UA/Origin 拦：UA 用中性 `curl/8.0`，Origin 只认官网 `https://www.letsmagic.cn`。
 */
object MagicrewChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true,
            oneShot = true,             // refresh_token 一次性轮换
            lifespanMs = 2 * 3600_000L, // mgw_ key 2 小时
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
        creditUnit = "积分",
    )

    override val id = "magicrew"
    override val displayName = "超级麦吉"
    override val vendor = "Magicrew · 国内"
    override val brandColor = 0xFF7C5CFF
    override val loginKind = Channel.LoginKind.COOKIE

    /** 业务接口域名。 */
    private const val BASE = "https://openapi.letsmagic.cn"

    private const val EP_CHAT = "/v1/chat/completions"

    private const val EP_MODELS = "/api/v1/flows/models"

    private const val EP_CREDITS = "/api/v1/quota/points/total"

    private const val EP_CHECKIN = "/api/v1/login-gift"

    /** 网关 key 签发（POST，JWT）与续期（PUT，refresh_token）。 */
    private const val EP_GATEWAY_TOKENS = "/api/v1/model-gateway/tokens"

    /** 业务接口请求头：Bearer 登录 JWT + 组织码 + 中性 UA + 官网 Origin。 */
    private fun headers(account: Account, accept: String): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to accept,
        "Authorization" to "Bearer " + jwtOf(account),
        "Organization-Code" to orgOf(account),
        "User-Agent" to UA,
        "Origin" to WEB_ORIGIN,
    )

    /** 中性 UA：边缘对浏览器形状 UA 回 405 HTML。 */
    private const val UA = "curl/8.0"

    /** 国内站只认官网 Origin。 */
    private const val WEB_ORIGIN = "https://www.letsmagic.cn"

    /** 登录 JWT：extra.jwt 优先（续期后 accessToken 换成 mgw_ key），退回 accessToken。 */
    private fun jwtOf(account: Account): String {
        val j = account.extra.optString("jwt").trim()
        if (j.isNotEmpty()) return j
        return account.accessToken.trim().removePrefix("Bearer ").trim()
    }

    /** 账号里的组织码。 */
    private fun orgOf(account: Account): String = account.extra.optString("org_code")

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            // 网关 key：没过期直接用；否则用 refresh_token 续或拿 JWT 现签
            val keyResult = ensureGatewayKey(account)
            val key = keyResult.first
            if (key.isEmpty()) {
                val bizCode = keyResult.second
                val kind = when (bizCode) {
                    // 套餐限制：换 key 被拒，不是凭据失效
                    6006, 6008 -> ErrorKind.Quota
                    2155, 2179 -> ErrorKind.AuthInvalid
                    else -> ErrorKind.Unknown
                }
                return@withContext ChatResult.Failed(
                    code = if (bizCode > 0) bizCode else 401,
                    kind = kind,
                    message = "麦吉网关密钥不可用（code=$bizCode）",
                )
            }
            val up = rewriteBody(body)
            val url = BASE + EP_CHAT
            val raw = up.toString().toByteArray(Charsets.UTF_8)
            val req = Request.Builder()
                .url(url)
                .headers(gatewayHeaders(key).toHeaders())
                .post(raw.toRequestBody("application/json".toMediaType()))
                .build()

            try {
                val resp = Http.chatClient.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyUpstream(resp.code, text, orgOf(account)),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val ct = resp.header("Content-Type").orEmpty()
                if (!ct.contains("text/event-stream")) {
                    // 非 SSE 的 2xx 是错误 JSON，不能当流交出去
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classifyUpstream(resp.code, text, orgOf(account)),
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
                    contentType = ct,
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Magicrew", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }

    /** 模型网关请求头：Bearer mgw_ key，不带组织码（国内站）。 */
    private fun gatewayHeaders(apiKey: String): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer $apiKey",
        "User-Agent" to UA,
        "Origin" to WEB_ORIGIN,
    )

    /**
     * 请求体改写：max_tokens<512 抬到 512；stream:true 补 include_usage。
     * 上游对小 max_tokens 直接拒；usage 帧缺了统计拿不到 token 数。
     */
    private fun rewriteBody(body: JSONObject): JSONObject {
        val up = JSONObject(body.toString())
        val mt = up.optInt("max_tokens", 0)
        if (mt in 1..511) up.put("max_tokens", 512)
        if (up.optBoolean("stream", false) && !up.has("stream_options")) {
            up.put("stream_options", JSONObject().put("include_usage", true))
        }
        return up
    }

    /** 每账号网关 key 签发互斥锁：同号并发只签发一次。 */
    private val keyLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /** 取可用的 mgw_ key 与错误码：缓存未过期用缓存，否则续期/现签并写回账号池。 */
    private fun ensureGatewayKey(account: Account): Pair<String, Int> {
        fun cachedOf(a: Account): String {
            val c = a.accessToken.trim()
            return if (c.startsWith("mgw_") &&
                a.expiresAtMs > TimeSource.millis() + 60_000L) c else ""
        }
        val cached = cachedOf(account)
        if (cached.isNotEmpty()) return cached to -1
        val lock = keyLocks.computeIfAbsent(account.uid) { Any() }
        synchronized(lock) {
            // 双重检查：等锁期间并发请求可能已换好 key
            val latest = com.ribbon.gateway.ui.adapter.UiBridge.pool.get(id, account.uid) ?: account
            val again = cachedOf(latest)
            if (again.isNotEmpty()) return again to -1
            val rt = latest.extra.optString("mgw_refresh_token").trim()
            val issued = if (rt.isNotEmpty()) {
                when (val r = runCatching { refreshKey(rt) }.getOrNull()) {
                    is KeyOutcome.Ok -> r.key
                    is KeyOutcome.Fail -> {
                        val first = r.code
                        when (val r2 = runCatching { issueKey(latest) }.getOrNull()) {
                            is KeyOutcome.Ok -> r2.key
                            is KeyOutcome.Fail -> return "" to r2.code
                            else -> return "" to first
                        }
                    }
                    else -> {
                        // 网络异常：换 key 重试签发，仍失败返回 -1
                        when (val r2 = runCatching { issueKey(latest) }.getOrNull()) {
                            is KeyOutcome.Ok -> r2.key
                            is KeyOutcome.Fail -> return "" to r2.code
                            else -> return "" to -1
                        }
                    }
                }
            } else {
                when (val r = runCatching { issueKey(latest) }.getOrNull()) {
                    is KeyOutcome.Ok -> r.key
                    is KeyOutcome.Fail -> return "" to r.code
                    else -> null
                }
            }
            if (issued == null) {
                return "" to -1
            }
            persistKey(latest, issued)
            return issued.apiKey to -1
        }
    }

    /** 一把网关 key。 */
    private data class GatewayKey(
        val apiKey: String,
        val refreshToken: String,
        val expiresAtMs: Long,
    )

    /** POST /api/v1/model-gateway/tokens：用登录 JWT 签一把 mgw_ key（2 小时）。 */
    private fun issueKey(account: Account): KeyOutcome {
        val req = Request.Builder()
            .url(BASE + EP_GATEWAY_TOKENS)
            .headers(headers(account, "application/json").toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        return readKeyResponse(req)
    }

    /** PUT /api/v1/model-gateway/tokens：refresh_token 换新 key，不需要登录态。 */
    private fun refreshKey(refreshToken: String): KeyOutcome {
        val req = Request.Builder()
            .url(BASE + EP_GATEWAY_TOKENS)
            .headers(mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to UA,
                "Origin" to WEB_ORIGIN,
            ).toHeaders())
            .put(JSONObject().put("refresh_token", refreshToken)
                .toString().toRequestBody("application/json".toMediaType()))
            .build()
        return readKeyResponse(req)
    }

    /** 签发/续期结果：成功带 key，失败带 HTTP 或业务码。 */
    private sealed class KeyOutcome {
        data class Ok(val key: GatewayKey) : KeyOutcome()
        data class Fail(val code: Int) : KeyOutcome()
    }

    /** 解析签发/续期响应的 data.api_key / refresh_token / api_key_expires_at。 */
    private fun readKeyResponse(req: Request): KeyOutcome {
        Http.client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                RLog.w("Magicrew", "网关 key HTTP " + resp.code + " " + text.take(120))
                return KeyOutcome.Fail(resp.code)
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
            val d = o?.optJSONObject("data")
            if (d == null) {
                return KeyOutcome.Fail(o?.optInt("code", -1) ?: -1)
            }
            val key = d.optString("api_key").trim()
            if (key.isEmpty()) {
                return KeyOutcome.Fail(o?.optInt("code", -1) ?: -1)
            }
            return KeyOutcome.Ok(GatewayKey(
                apiKey = key,
                refreshToken = d.optString("refresh_token").trim(),
                expiresAtMs = keyExpiryMs(d.opt("api_key_expires_at")),
            ))
        }
    }

    /** 到期时间：毫秒数 / "yyyy-MM-dd HH:mm:ss" / ISO 都认；解析不出按 2 小时估。 */
    private fun keyExpiryMs(v: Any?): Long {
        if (v is Number && v.toLong() > 1_000_000_000_000L) return v.toLong()
        val s = v?.toString()?.trim().orEmpty()
        if (s.isNotEmpty()) {
            runCatching {
                val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                return f.parse(s)?.time ?: 0L
            }
            runCatching { return java.time.Instant.parse(s).toEpochMilli() }
            runCatching {
                return java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
            }
        }
        return TimeSource.millis() + 2 * 3600_000L
    }

    /** 新 key 写回账号池：accessToken 换 mgw_ key，JWT 与 refresh_token 落 extra。 */
    private fun persistKey(account: Account, key: GatewayKey) {
        runCatching {
            com.ribbon.gateway.ui.adapter.UiBridge.pool.update(id, account.uid) { cur ->
                val extra = JSONObject(cur.extra.toString())
                if (extra.optString("jwt").isEmpty() && !cur.accessToken.startsWith("mgw_")) {
                    extra.put("jwt", cur.accessToken)
                }
                if (key.refreshToken.isNotEmpty()) extra.put("mgw_refresh_token", key.refreshToken)
                cur.copy(
                    accessToken = key.apiKey,
                    refreshToken = key.refreshToken.ifEmpty { cur.refreshToken },
                    expiresAtMs = key.expiresAtMs,
                    issuedAtMs = TimeSource.millis(),
                    extra = extra,
                )
            }
        }.onFailure { RLog.w("Magicrew", "key 写回失败：" + it.message) }
    }

    /** 续期入口：refresh_token 换新 key；没有 refresh_token 时用 JWT 现签。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.extra.optString("mgw_refresh_token").trim()
        val issued = try {
            if (rt.isNotEmpty()) {
                when (val r = refreshKey(rt)) {
                    is KeyOutcome.Ok -> r.key
                    is KeyOutcome.Fail -> {
                        when (val r2 = issueKey(account)) {
                            is KeyOutcome.Ok -> r2.key
                            is KeyOutcome.Fail -> if (r2.code in setOf(401, 403, 2155, 2179)) {
                                throw RefreshFailure.TokenExpired("凭据已失效（code=${r2.code}）")
                            } else {
                                throw RefreshFailure.Other("网关 key 续期失败（code=${r2.code}）")
                            }
                        }
                    }
                }
            } else {
                when (val r = issueKey(account)) {
                    is KeyOutcome.Ok -> r.key
                    is KeyOutcome.Fail -> if (r.code in setOf(401, 403, 2155, 2179)) {
                        throw RefreshFailure.TokenExpired("凭据已失效（code=${r.code}）")
                    } else {
                        throw RefreshFailure.Other("网关 key 续期失败（code=${r.code}）")
                    }
                }
            }
        } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(e.message ?: "网络错误")
        }
        val extra = JSONObject(account.extra.toString())
        if (extra.optString("jwt").isEmpty() && !account.accessToken.startsWith("mgw_")) {
            extra.put("jwt", account.accessToken)
        }
        if (issued.refreshToken.isNotEmpty()) extra.put("mgw_refresh_token", issued.refreshToken)
        account.copy(
            accessToken = issued.apiKey,
            refreshToken = issued.refreshToken.ifEmpty { account.refreshToken },
            expiresAtMs = issued.expiresAtMs,
            issuedAtMs = TimeSource.millis(),
            extra = extra,
        )
    }

    /** 分类上游错误：业务码在 HTTP 200 的 JSON body 里，凭据类码优先。 */
    private fun classifyUpstream(code: Int, text: String, org: String): ErrorKind {
        val biz = runCatching { JSONObject(text) }.getOrNull()?.let { o ->
            when (o.optInt("code", -1)) {
                // 6006/6008 套餐限制；403 token无效、2155 用户不存在、2179 auth_token 不存在
                6006, 6008 -> ErrorKind.Quota
                403, 2155, 2179 -> ErrorKind.AuthInvalid
                else -> null
            }
        }
        if (biz != null) return biz
        return ErrorClassifier.classify(code, text)
    }

    // ── 模型列表 ──────────────────────────────────────────────────────

    /** 拉模型列表：取 `data.models[].value`。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_MODELS)
            .headers(headers(account, "application/json").toHeaders())
            .get()
            .build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                        "HTTP " + resp.code + ": " + text.take(160))
                    return@withContext emptyList()
                }
                val arr = runCatching { JSONObject(text) }.getOrNull()
                    ?.optJSONObject("data")?.optJSONArray("models")
                if (arr == null) {
                    // 业务码在顶层 code，非 0 时按真实原因报，不报「字段缺失」
                    val root = runCatching { JSONObject(text) }.getOrNull()
                    val bizCode = root?.optInt("code", 0) ?: 0
                    if (bizCode != 0) {
                        ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                            "业务码 $bizCode：" + root?.optString("message").orEmpty().take(120))
                    } else {
                        ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                            "models 字段缺失：" + text.take(160))
                    }
                    return@withContext emptyList()
                }
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val v = arr.optJSONObject(i)?.optString("value").orEmpty()
                        if (v.isNotEmpty()) add(v)
                    }
                }
                // 友好名进模型目录（label/display_name 优先，无则用 id）
                val meta = mutableListOf<JSONObject>()
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val v = m.optString("value")
                    if (v.isEmpty()) continue
                    val label = m.optString("label").ifEmpty { m.optString("display_name") }
                    if (label.isNotEmpty() && label != v) {
                        meta.add(JSONObject().put("id", v).put("name", label))
                    }
                }
                if (meta.isNotEmpty()) {
                    com.ribbon.gateway.data.ModelCatalog.put(
                        com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
                }
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
                list
            }
        } catch (e: Exception) {
            RLog.e("Magicrew", "拉模型列表失败", e)
            emptyList()
        }
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    /** 额度：`data.total_points`。读不到返回 null。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_CREDITS)
            .headers(headers(account, "application/json").toHeaders())
            .get()
            .build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.w("Magicrew", "额度 HTTP " + resp.code)
                    return@withContext null
                }
                val data = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("data")
                val total = parsePoints(data?.opt("total_points")) ?: return@withContext null
                Credits(total = total, unit = "积分")
            }
        } catch (e: Exception) {
            RLog.e("Magicrew", "查询额度失败", e)
            null
        }
    }

    /** 把上游的积分字段读成数字；读不到返回 null。 */
    private fun parsePoints(v: Any?): Double? {
        val s = when (v) {
            is Number -> return if (v.toDouble().isFinite()) v.toDouble() else null
            is String -> v
            else -> return null
        }
        var t = s.trim()
        if (t.isEmpty()) return null
        t = t.replace(Regex("[−–—－]"), "-")
            .replace(Regex("[,，\\s\\u00a0\\u2009\\u3000]"), "")
        var sign = 1.0
        val paren = Regex("^[（(]([^）)]*)[)）]$").find(t)
        if (paren != null) {
            sign = -1.0
            t = paren.groupValues[1]
        }
        val m = Regex("^[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)")
            .find(t.replace(Regex("^[¥$￥]"), ""))
        val n = m?.value?.toDoubleOrNull() ?: return null
        return if (n.isFinite()) sign * n else null
    }

    // ── 签到 ──────────────────────────────────────────────────────────

    /** 签到：`POST /api/v1/login-gift`，无请求体。已领取不是错误。 */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_CHECKIN)
            .headers(headers(account, "application/json").toHeaders())
            .post("".toRequestBody("application/json".toMediaType()))
            .build()
        try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext CheckinResult.Failed("HTTP " + resp.code)
                }
                val o = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext CheckinResult.Failed("响应不是 JSON")
                if (o.optInt("code", -1) != 1000) {
                    return@withContext CheckinResult.Failed(
                        o.optString("message").ifEmpty { "签到失败" })
                }
                val d = o.optJSONObject("data")
                    ?: return@withContext CheckinResult.Failed("响应缺少 data")
                if (d.optBoolean("granted", false)) {
                    CheckinResult.Claimed(credit = d.optDouble("point_amount", 0.0), unit = "积分")
                } else {
                    CheckinResult.AlreadyClaimed
                }
            }
        } catch (e: Exception) {
            RLog.e("Magicrew", "签到失败", e)
            CheckinResult.Failed(e.message ?: "签到失败")
        }
    }

    // ── 登录 ──────────────────────────────────────────────────────────

    /**
     * 网页登录捕获体 → 账号。
     *
     * 从 `---STORAGE---` 段的 `ls:` 行取 `MAGIC:user:authorization`（裸 JWT）
     * 与 `MAGIC:user:organizationCode`，两枚都有才算成功，缺一个返回 null。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val storage = CookieCredential.split(raw).storage
            if (storage.isEmpty()) return@withContext null
            val jwt = storageStr(storage, KEY_JWT)
            val org = storageStr(storage, KEY_ORG)
            if (jwt.isEmpty() || org.isEmpty() || !jwt.startsWith("eyJ")) {
                RLog.w("Magicrew", "localStorage 里 JWT 或组织码缺失")
                return@withContext null
            }
            val info = storageJson(storage, KEY_USER_INFO)
            val nick = LIST_NAME_KEYS.firstNotNullOfOrNull { key ->
                info?.optString(key)?.trim()?.takeIf { v -> v.isNotEmpty() }
            }.orEmpty()
                .ifEmpty { nickname }
                .ifEmpty { displayName }
            Account(
                uid = uidOf(jwt),
                provider = id,
                nickname = nick,
                accessToken = jwt,
                refreshToken = jwt,
                expiresAtMs = jwtExpMs(jwt),
                issuedAtMs = TimeSource.millis(),
                extra = JSONObject().put("org_code", org).put("login_via", "cookie")
                    .put("jwt", jwt),
            )
        }

    /** 稳定 uid：取 JWT 的哈希，同一枚 JWT 始终指向同一个号。 */
    private fun uidOf(jwt: String): String =
        "magicrew-" + MessageDigest.getInstance("SHA-256")
            .digest(jwt.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /** JWT 的 exp 转毫秒。解析失败返回 0。 */
    private fun jwtExpMs(token: String): Long = runCatching {
        val seg = token.split(".")[1]
        val padded = seg + "=".repeat((4 - seg.length % 4) % 4)
        JSONObject(String(
            android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        )).optLong("exp", 0L) * 1000
    }.getOrDefault(0L)

    // ── 捕获体解析 ────────────────────────────────────────────────────

    private const val KEY_JWT = "MAGIC:user:authorization"
    private const val KEY_ORG = "MAGIC:user:organizationCode"
    private const val KEY_USER_INFO = "MAGIC:user:userInfo"

    private val LIST_NAME_KEYS = listOf("phone", "email", "nickname", "real_name")

    /** storage 段里某个 localStorage 键的原始值。 */
    private fun storageRaw(storage: String, key: String): String {
        for (line in storage.split("\n")) {
            val t = line.trim()
            if (!t.startsWith("ls:")) continue
            val rest = t.substring(3)
            val eq = rest.indexOf('=')
            if (eq <= 0) continue
            if (rest.substring(0, eq) != key) continue
            return rest.substring(eq + 1).trim()
        }
        return ""
    }

    /** 取字符串值；值是 JSON 对象时取它的 value 字段。 */
    private fun storageStr(storage: String, key: String): String {
        val raw = storageRaw(storage, key)
        if (raw.isEmpty()) return ""
        return runCatching { JSONObject(raw).optString("value") }.getOrDefault(raw)
    }

    /** 取 JSON 对象值；值带 value 字段时取 value。 */
    private fun storageJson(storage: String, key: String): JSONObject? {
        val raw = storageRaw(storage, key)
        if (raw.isEmpty()) return null
        return runCatching {
            val o = JSONObject(raw)
            o.optJSONObject("value") ?: o
        }.getOrNull()
    }
}
