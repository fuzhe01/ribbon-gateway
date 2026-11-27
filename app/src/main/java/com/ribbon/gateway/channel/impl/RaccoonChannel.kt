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
import com.ribbon.gateway.channel.ChannelTuning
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
 * Raccoon（小浣熊）。
 *
 * ## 端点
 * - 对话：`POST https://xiaohuanxiong.com/api/web/desktop/v1/chat/completions`
 *
 * ## 关键约束
 * 1. **Bearer 鉴权**
 * 2. **JWT 过期时间**：从 access_token 的 payload.exp 读
 * 3. **手机端密文**：AES-128-CFB（仅登录用，对话不需要）
 */
object RaccoonChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "raccoon"
    override val displayName = "Raccoon"
    override val vendor = "小浣熊"
    override val brandColor = 0xFF8B5CF6
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://xiaohuanxiong.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/api/web/desktop/v1/chat/completions")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH,
            "/api/web/auth/v1/refresh")

    private val EP_BALANCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/web/points/v1/balance")

    private val EP_LOGIN_GRANT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/api/web/desktop/v1/login/points/grant")

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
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
                RLog.e("Raccoon", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 续期。
     *
     * 端点：`POST https://xiaohuanxiong.com/api/web/auth/v1/refresh`
     *
     * ## 实测结论（2026-11-27）
     *
     * `refresh_token` 字段里存的往往是**整串 cookie**：
     * `registration_source=web; _c_WBKFRo=xxx; xhx_token=eyJ...`
     *
     * 把整串当 refresh_token 发会 `400 params_invalid_error`
     * （"param token invalid format invalid"）。
     *
     * **真正的续期值是 accessToken**（它就等于 cookie 里的 `xhx_token`）。
     * 用它请求能拿到 200，响应里有新的 access_token + refresh_token。
     *
     * 实测还发现：如果原 token 未过期，返回的 access_token 与原来**相同**，
     * 但 refresh_token 会换成新的 JWT —— 说明这是「刷新」而非「重签」。
     *
     * ## Cookie 头
     * refresh_token 含 `=` 说明是 cookie 串，那种情况下要同时发 `Cookie` 头 ——
     * 上游的会话校验依赖它。
     *
     * 响应：`{code:0, data:{access_token | token, refresh_token}}`
     * 注意 access_token 字段有两种名字，取到哪个用哪个。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        // 实测（2026-11-27）：
        // - refresh_token 字段里存的往往是**整串 cookie**（含 xhx_token / _c_WBKFRo 等），
        //   不是专门的续期票
        // - 真正的续期值是 accessToken（= cookie 里的 xhx_token）
        // - 用 cookie 串本身当 refresh_token 会 400 params_invalid_error
        //
        // 所以优先级：raccoon_refresh_token 键 → accessToken
        val fromCookie = cookieValue(account.refreshToken, "raccoon_refresh_token")
        val refreshValue = fromCookie.ifEmpty { account.accessToken }
        if (refreshValue.isEmpty()) return@withContext null

        val body = JSONObject().put("refresh_token", refreshValue).toString()
        val hb = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "Authorization" to "Bearer " + account.accessToken,
        )
        if (account.refreshToken.contains('=')) {
            hb["Cookie"] = account.refreshToken
        }

        val req = Request.Builder()
            .url(BASE + EP_REFRESH)
            .headers(hb.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val bizCode = o.optInt("code", -1)
        if (bizCode != 0) {
            // 200003 = 登录态已过期，终态
            if (bizCode == 200003) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                    "登录态已过期，需重新登录"
                )
            }
            throw com.ribbon.gateway.channel.RefreshFailure.Other(
                "业务码 " + bizCode + ": " + o.optString("message")
            )
        }
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        // 字段名有两种：access_token 或 token
        val newAccess = data.optString("access_token").ifEmpty { data.optString("token") }
        if (newAccess.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        account.copy(
            accessToken = newAccess,
            refreshToken = data.optString("refresh_token").ifEmpty { account.refreshToken },
            expiresAtMs = jwtExp(newAccess).takeIf { it > 0 } ?: account.expiresAtMs,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /**
     * 网页登录拿到的捕获体 → 可用账号。
     *
     * 凭据优先取 cookie 里的 `xhx_token`，其次捕获体里的 access_token。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val cookie = raw.substringBefore("---STORAGE---").substringBefore("---REQUESTS---").trim()
        val fromCookie = cookieValue(cookie, "xhx_token")
            .ifEmpty { cookieValue(cookie, "raccoon_token") }
        val token = fromCookie.ifEmpty {
            Regex("\"access_token\"\\s*:\\s*\"([^\"]+)\"")
                .find(raw)?.groupValues?.get(1).orEmpty()
        }
        if (token.isEmpty()) return null
        val uid = "raccoon-" + java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { "小浣熊 " + uid.takeLast(6) },
            accessToken = token,
            refreshToken = cookie,
            expiresAtMs = jwtExp(token),
        )
    }

    private fun cookieValue(raw: String, key: String): String {
        if (raw.isEmpty()) return ""
        for (part in raw.split(';')) {
            val kv = part.trim()
            val eq = kv.indexOf('=')
            if (eq <= 0) continue
            if (kv.substring(0, eq).trim() == key) {
                return kv.substring(eq + 1).trim()
            }
        }
        return ""
    }

    /** JWT 的 exp 转毫秒。解析失败返回 0。 */
    private fun jwtExp(token: String): Long = runCatching {
        val seg = token.split(".")[1]
        val padded = seg + "=".repeat((4 - seg.length % 4) % 4)
        val json = String(
            android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        )
        JSONObject(json).optLong("exp", 0L) * 1000
    }.getOrDefault(0L)

    /**
     * 积分余额。
     *
     * 端点：GET /api/web/points/v1/balance
     * 响应：`{data:{available_points, reward_points, daily_points, topup_points, monthly_points}}`
     *
     * 四类积分分开计：奖励 / 每日 / 会员 / 充值。
     * 服务端只给 total 不给分项时，也要有一个「可用积分」包，否则 UI 空列表。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_BALANCE
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            // 业务码是数字 code:0 + 字符串 biz_code:"OK"，两个都要看 ——
            // 实测 HTTP 200 也可能是业务失败。
            if (o.optInt("code", -1) != 0) return@withContext null
            if (o.optString("biz_code") != "OK") return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null
            val available = data.optDouble("available_points", -1.0)
            if (available < 0) return@withContext null

            val packages = mutableListOf<CreditPackage>()
            listOf(
                "奖励积分" to data.optDouble("reward_points", -1.0),
                "每日积分" to data.optDouble("daily_points", -1.0),
                "会员积分" to data.optDouble("monthly_points", -1.0),
                "充值积分" to data.optDouble("topup_points", -1.0),
            ).forEach { (name, v) ->
                if (v >= 0 && !(name == "会员积分" && v == 0.0)) {
                    packages.add(CreditPackage(name, v, v, 0.0, "point"))
                }
            }
            if (packages.isEmpty()) {
                packages.add(CreditPackage("可用积分", available, available, 0.0, "point"))
            }
            Credits(total = available, unit = "point", packages = packages)
        } catch (e: Exception) {
            RLog.e("Raccoon", "查询积分失败", e)
            null
        }
    }

    /**
     * 桌面端登录奖励（每账号一次）。
     *
     * 端点：POST /api/web/desktop/v1/login/points/grant
     * 响应：`{data:{granted:true, popup:{points:N}}}`
     * granted != true → 已领取（每号一次，不是每日）
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val url = BASE + EP_LOGIN_GRANT
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $code")
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (o.optInt("code", -1) != 0) {
                return@withContext CheckinResult.Failed("业务码 " + o.optInt("code"))
            }
            val data = o.optJSONObject("data")
            if (data?.optBoolean("granted", false) != true) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            val points = data.optJSONObject("popup")?.optDouble("points", 0.0) ?: 0.0
            CheckinResult.Claimed(credit = points, unit = "point")
        } catch (e: Exception) {
            RLog.e("Raccoon", "领取登录奖励失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }
}
