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
import com.ribbon.gateway.channel.ChannelTuning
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
 * MagiCrew 国际（Magicrew 国际站）。
 *
 * 与 [MagicrewChannel] 同构，业务域名与登录页独立。
 * 登录走网页 localStorage 里的 JWT 与组织码，国际站对话强制要组织码。
 */
object MagicrewIntlChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        // 续期：网页登录只捕获 JWT 与组织码，续期所需的 mgw_ key 与 refresh_token 不在捕获体内。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
        creditUnit = "积分",
    )

    override val id = "magicrew-intl"

    /** 复用 ic_ch_magicrew：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_magicrew"
    override val displayName = "MagiCrew 国际"
    override val region = Channel.Region.INTL
    override val vendor = "Magicrew · 国际"
    override val brandColor = 0xFF9B7CFF
    override val loginKind = Channel.LoginKind.COOKIE

    /** 业务接口域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://magic-service.magicrew.ai")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/api/v1/flows/models")

    private val EP_CREDITS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/api/v1/quota/points/total")

    private val EP_CHECKIN: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN, "/api/v1/login-gift")

    /** 带 JWT 与组织码的请求头。JWT 裸放，不加 Bearer。 */
    private fun headers(account: Account, accept: String): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to accept,
        "Authorization" to account.accessToken,
        "Organization-Code" to orgOf(account),
    )

    /** 账号里的组织码。 */
    private fun orgOf(account: Account): String = account.extra.optString("org_code")

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account, "text/event-stream").toHeaders())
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
                RLog.e("MagicrewIntl", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 分类上游错误：业务码优先，国际站缺组织码的 500 裸文本单独处理。 */
    private fun classifyUpstream(code: Int, text: String, org: String): ErrorKind {
        val biz = runCatching { JSONObject(text) }.getOrNull()?.let { o ->
            when (o.optInt("code", -1)) {
                3102, 3103, 2155, 2179 -> ErrorKind.AuthInvalid
                3109 -> ErrorKind.PolicyBlocked
                else -> null
            }
        }
        if (biz != null) return biz
        // 国际站缺组织码时回 HTTP 500 裸文本 "Internal Server Error."，不是 JSON
        if (code == 500 && org.isEmpty() && !text.trimStart().startsWith("{")) {
            return ErrorKind.AuthInvalid
        }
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
                    ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS,
                        "models 字段缺失：" + text.take(160))
                    return@withContext emptyList()
                }
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val v = arr.optJSONObject(i)?.optString("value").orEmpty()
                        if (v.isNotEmpty()) add(v)
                    }
                }
                ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
                list
            }
        } catch (e: Exception) {
            RLog.e("MagicrewIntl", "拉模型列表失败", e)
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
                    RLog.w("MagicrewIntl", "额度 HTTP " + resp.code)
                    return@withContext null
                }
                val data = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("data")
                val total = parsePoints(data?.opt("total_points")) ?: return@withContext null
                Credits(total = total, unit = "积分")
            }
        } catch (e: Exception) {
            RLog.e("MagicrewIntl", "查询额度失败", e)
            null
        }
    }

    /** 把上游的积分字段读成数字；读不到返回 null。 */
    private fun parsePoints(v: Any?): Double? {
        val s = when (v) {
            is Number -> return if (Double.isFinite(v.toDouble())) v.toDouble() else null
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
            RLog.e("MagicrewIntl", "签到失败", e)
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
                RLog.w("MagicrewIntl", "localStorage 里 JWT 或组织码缺失")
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
                extra = JSONObject().put("org_code", org).put("login_via", "cookie"),
            )
        }

    /** 稳定 uid：取 JWT 的哈希，同一枚 JWT 始终指向同一个号。 */
    private fun uidOf(jwt: String): String =
        "magicrew-intl-" + MessageDigest.getInstance("SHA-256")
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
