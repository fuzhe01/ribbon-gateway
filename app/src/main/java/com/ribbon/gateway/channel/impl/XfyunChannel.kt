package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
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

/**
 * 讯飞星辰（xfyun）。
 *
 * ## 端点
 *
 * | 用途 | 域名 | 路径 |
 * |---|---|---|
 * | 额度 | `agent.xfyun.cn/xingchen-studio` | `/points/balance` |
 * | 对话 | `maas-api.cn-huabei-1.xf-yun.com` | `/v1/chat/completions` |
 * | 模型配置 | `maas-api.cn-huabei-1.xf-yun.com` | `/bot/models/configs` |
 *
 * ## 鉴权：Cookie 不是 Bearer
 *
 * 实测关键点：**必须用 Cookie**。
 * - 只用 `Authorization: Bearer <token>` → `{"code":80000,"desc":"登录异常"}`
 * - 带 `Cookie: sso_sessionid=...` → `{"code":0,"desc":"成功"}`
 *
 * 账号里的 `access_token` 是 `xxx:yyy` 格式（不是标准 JWT），
 * 真正的会话在 `refresh_token` 的 cookie 里。
 */
object XfyunChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false, repeatable = false),
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 30L * 24 * 60 * 60 * 1000,
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "xfyun"
    override val displayName = "讯飞星辰"
    override val vendor = "讯飞 · 星辰"
    override val brandColor = 0xFF1E6FFF
    // 讯飞星辰走网页 SSO，不是独立短信接口。
    // 标 SMS 但无 SmsProtocol 实现 → 点登录直接抛错。
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "generalv3.5"

    /** 星辰工作台：额度 / 会员信息。可调参。 */
    private val WORKSPACE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://agent.xfyun.cn/xingchen-studio")

    /** MAAS 网关：对话 / 模型配置。与 WORKSPACE 不同。 */
    private val MAAS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST,
            "https://maas-api.cn-huabei-1.xf-yun.com")

    private val EP_CREDITS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/points/balance")

    private val EP_MEMBERSHIP: String
        get() = ChannelTuning.str(id, "epMembership", "/membership/me")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    private val EP_CONFIGS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/bot/models/configs")

    /** 成功码是数字 0，配合 flag=true。 */
    private const val OK_CODE = 0

    /**
     * 会话 cookie。
     *
     * 账号里 refresh_token 存的就是 `sso_sessionid=...` 这类串。
     * access_token 是 `xxx:yyy` 格式，不能单独当 Bearer 用。
     */
    private fun cookieOf(account: Account): String =
        account.refreshToken.ifEmpty { account.accessToken }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(MAAS + EP_CHAT)
                .headers(
                    mapOf(
                        "Authorization" to "Bearer " + account.accessToken,
                        "Content-Type" to "application/json",
                        "Accept" to "text/event-stream",
                        "Cookie" to cookieOf(account),
                    ).toHeaders()
                )
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, err),
                        message = "HTTP " + resp.code + ": " + err.take(200),
                        raw = err,
                    )
                }
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游没有响应体",
                    )
                }
                ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Xfyun", "对话请求失败", e)
                ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 实测响应：
     * ```json
     * {"flag":true,"code":0,"desc":"成功","data":{
     *   "totalAmount":1400,"totalBalance":1400,
     *   "memberTotal":0,"memberBalance":0,
     *   "buyTotal":0,"buyBalance":0,
     *   "activityTotal":1400,"activityBalance":1400,
     *   "activityNextExpireTime":"2026-12-25T02:19:08"}}
     * ```
     *
     * 三类额度分开算：会员 / 购买 / 活动赠送。
     * `totalBalance` 是汇总，分项加起来应该等于它。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(WORKSPACE + EP_CREDITS)
            .headers(
                mapOf(
                    "Cookie" to cookieOf(account),
                    "Accept" to "application/json",
                ).toHeaders()
            )
            .get()
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (!o.optBoolean("flag", false)) return@withContext null
            if (o.optInt("code", -1) != OK_CODE) return@withContext null
            val d = o.optJSONObject("data") ?: return@withContext null

            val total = d.optDouble("totalBalance", 0.0)
            val packages = mutableListOf<CreditPackage>()

            // 三类分开列，零余额的不展示
            val member = d.optDouble("memberBalance", 0.0)
            if (member > 0) {
                packages.add(
                    CreditPackage(
                        "会员额度", member,
                        d.optDouble("memberTotal", member), 0.0, "积分",
                    )
                )
            }
            val buy = d.optDouble("buyBalance", 0.0)
            if (buy > 0) {
                packages.add(
                    CreditPackage(
                        "购买额度", buy,
                        d.optDouble("buyTotal", buy), 0.0, "积分",
                    )
                )
            }
            val activity = d.optDouble("activityBalance", 0.0)
            if (activity > 0) {
                packages.add(
                    CreditPackage(
                        "活动赠送", activity,
                        d.optDouble("activityTotal", activity), 0.0, "积分",
                    )
                )
            }
            if (packages.isEmpty() && total > 0) {
                packages.add(CreditPackage("可用积分", total, total, 0.0, "积分"))
            }
            Credits(total = total, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("Xfyun", "查询额度失败", e)
            null
        }
    }

    /** 讯飞星辰没有每日签到。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /**
     * 网页登录拿到的 cookie → 可用账号。
     *
     * 用 cookie 请求模型配置，取其中一条的 `api_key` 当 Bearer；
     * 整串 cookie 存进 refreshToken，续期与对话都靠它。
     *
     * 取不到 api_key 返回 null（该账号没有任何可用模型）。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val clean = raw.substringBefore("---STORAGE---").trim()
            if (clean.isEmpty()) return@withContext null
            val list = fetchConfigList(clean) ?: return@withContext null
            val bearer = bearerOf(list)
            if (bearer.isEmpty()) {
                RLog.w("Xfyun", "cookie 有效但模型配置里没有 api_key")
                return@withContext null
            }
            val seed = cookieValue(clean, "account_id")
                .ifEmpty { cookieValue(clean, "ssoSessionId") }
                .ifEmpty { cookieValue(clean, "sso_sessionid") }
            if (seed.isEmpty()) return@withContext null
            Account(
                uid = "xfyun-" + sha256Prefix(seed),
                provider = id,
                nickname = nickname.ifEmpty { "星辰 " + seed.takeLast(6) },
                accessToken = bearer,
                refreshToken = clean,
                expiresAtMs = TimeSource.millis() + 365L * 24 * 3600 * 1000,
            )
        }

    /** 模型配置列表。 */
    private fun fetchConfigList(cookie: String): List<JSONObject>? {
        val root = workspaceCall(cookie, EP_CONFIGS) ?: return null
        val arr = root.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    /** 从配置列表里取 api_key，优先当前模型。 */
    private fun bearerOf(list: List<JSONObject>): String {
        fun keyOf(o: JSONObject): String =
            o.optString("api_key").ifEmpty { o.optString("apiKey") }
        for (prefer in listOf(true, false)) {
            for (m in list) {
                val hit = if (prefer) {
                    m.optBoolean("is_current", false) || m.optBoolean("isCurrent", false)
                } else {
                    m.optBoolean("is_default", false) || m.optBoolean("isDefault", false)
                }
                if (!hit) continue
                val k = keyOf(m)
                if (k.isNotEmpty()) return k
            }
        }
        for (m in list) {
            val k = keyOf(m)
            if (k.isNotEmpty()) return k
        }
        return ""
    }

    /** 工作台接口调用，cookie 鉴权。 */
    private fun workspaceCall(cookie: String, path: String): JSONObject? {
        val req = Request.Builder()
            .url(WORKSPACE + path)
            .headers(
                mapOf(
                    "Accept" to "application/json, text/plain, */*",
                    "Cookie" to cookie,
                    "clientType" to "21",
                    "X-Client-Type" to "web",
                    "studioVersion" to "3.4.4",
                    "Lang-Code" to "zh",
                    "User-Agent" to "AStudio/3.4.4",
                ).toHeaders()
            )
            .get()
            .build()
        return runCatching {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return@use null
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return@use null
                if (root.optInt("code", 0) != 0) return@use null
                if (root.has("flag") && !root.optBoolean("flag", true)) return@use null
                root
            }
        }.getOrNull()
    }

    /** 取 cookie 里某个键的值。 */
    private fun cookieValue(cookie: String, key: String): String {
        for (kv in cookie.split(";")) {
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) continue
            if (!t.substring(0, i).trim().equals(key, ignoreCase = true)) continue
            val v = t.substring(i + 1).trim()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun sha256Prefix(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /**
     * 续期。
     *
     * 讯飞用 SSO cookie 续期：拿现有 cookie 请求会员信息，
     * 上游会在 Set-Cookie 里下发新的 sessionid。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            RLog.w("Xfyun", "无 cookie，跳过续期")
            return@withContext null
        }
        val req = Request.Builder()
            .url(WORKSPACE + EP_MEMBERSHIP)
            .headers(
                mapOf(
                    "Cookie" to cookie,
                    "Accept" to "application/json",
                ).toHeaders()
            )
            .get()
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        // 收集 Set-Cookie 里的新 sessionid
        val setCookies = resp.headers("Set-Cookie")
        resp.close()

        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.has("code") && o.optInt("code", -1) != OK_CODE) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                o.optString("desc").ifEmpty { "业务码 " + o.optInt("code") }
            )
        }
        // 没有新 cookie 说明原 cookie 还有效，原样返回
        val newCookie = setCookies
            .firstOrNull { it.contains("sso_sessionid", ignoreCase = true) }
            ?.substringBefore(';')
            ?: cookie
        account.copy(
            refreshToken = newCookie,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }
}
