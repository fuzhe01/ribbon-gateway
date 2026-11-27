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
 * Meoo（秒悟）。
 *
 * ## 端点
 *
 * | 用途 | 路径 |
 * |---|---|
 * | 用户信息 | `/api/v1/user/me` |
 * | 权益清单 | `/api/mc/entitlement/get` |
 * | 模型列表 | `/api/v1/agent/models` |
 * | 对话 | `/api/assistant/start` |
 *
 * ## 鉴权：只有 Cookie
 *
 * 实测：账号的 `access_token` **是空的**，全靠 `refresh_token` 里的
 * `oneday_sid=...` cookie。只带空 Bearer 会 401，
 * 带 Cookie 才能拿到用户信息和权益。
 *
 * ## 额度在权益里
 *
 * 没有独立的余额端点，额度是 `/api/mc/entitlement/get` 的
 * `benefits[]` 里的 `model_credits`（模型消耗）+ `daily_login`（每日登录赠送）。
 */
object MeooChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false, repeatable = false),
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 7L * 24 * 60 * 60 * 1000,
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "meoo"
    override val displayName = "Meoo 秒悟"
    override val vendor = "Meoo · 秒悟"
    override val brandColor = 0xFF6366F1
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "claude-sonnet-4"

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://meoo.com")

    private val EP_USER: String
        get() = ChannelTuning.str(id, "epUser", "/api/v1/user/me")

    private val EP_ENTITLEMENT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/api/mc/entitlement/get")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/api/v1/agent/models")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/assistant/start")

    /** 需要登录时上游返回的标记。 */
    private const val CODE_NEED_LOGIN = "NEED_LOGIN"

    /** 权益里代表「积分」的两类。 */
    private const val BENEFIT_MODEL_CREDITS = "model_credits"
    private const val BENEFIT_DAILY_LOGIN = "daily_login"

    private fun cookieOf(account: Account): String =
        account.refreshToken.ifEmpty { account.accessToken }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(BASE + EP_CHAT)
                .headers(
                    mapOf(
                        "Cookie" to cookieOf(account),
                        "Content-Type" to "application/json",
                        "Accept" to "text/event-stream",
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
                RLog.e("Meoo", "对话请求失败", e)
                ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 实测响应 `/api/mc/entitlement/get`：
     * ```json
     * {"success":true,"data":{"planCode":"free","planName":"Free 免费版",
     *  "benefits":[
     *    {"typeCode":"model_credits","typeName":"构建使用的模型消耗",
     *     "valueType":"QUOTA","quota":18000,"used":0},
     *    {"typeCode":"daily_login","typeName":"每日登录赠送积分",
     *     "valueType":"QUOTA","quota":2000,"used":0}, ...]}}
     * ```
     *
     * 只取 `model_credits` 和 `daily_login` 两类 ——
     * 其余是云函数数量、存储空间这类**能力上限**，不是积分。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_ENTITLEMENT)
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
            if (!o.optBoolean("success", false)) return@withContext null
            val d = o.optJSONObject("data") ?: return@withContext null
            val benefits = d.optJSONArray("benefits") ?: return@withContext null

            var total = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until benefits.length()) {
                val b = benefits.optJSONObject(i) ?: continue
                val type = b.optString("typeCode")
                // 只认积分类型，其余是能力上限
                if (type != BENEFIT_MODEL_CREDITS && type != BENEFIT_DAILY_LOGIN) continue
                // LIMIT / BOOLEAN 类型不是额度
                if (b.optString("valueType") != "QUOTA") continue

                val quota = b.optDouble("quota", 0.0)
                val used = b.optDouble("used", 0.0)
                val remain = (quota - used).coerceAtLeast(0.0)
                if (quota <= 0) continue

                total += remain
                packages.add(
                    CreditPackage(
                        name = b.optString("typeName").ifEmpty { type },
                        remaining = remain,
                        total = quota,
                        used = used,
                        unit = "积分",
                    )
                )
            }
            Credits(total = total, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("Meoo", "查询额度失败", e)
            null
        }
    }

    /** Meoo 的 daily_login 是登录即送，不是手动签到。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /**
     * 网页登录拿到的 cookie → 可用账号。
     *
     * 用 cookie 请求 `/api/v1/user/me` 取 uid 与昵称。
     * 该渠道 access_token 就是整串 cookie（上游只认 Cookie 头）。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val clean = raw.substringBefore("---STORAGE---").trim()
            if (clean.isEmpty()) return@withContext null
            val req = Request.Builder()
                .url(BASE + EP_USER)
                .headers(
                    mapOf(
                        "Cookie" to clean,
                        "Accept" to "application/json",
                    ).toHeaders()
                )
                .get()
                .build()
            val me = runCatching {
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val text = resp.body?.string().orEmpty()
                    JSONObject(text).optJSONObject("data")
                }
            }.getOrNull() ?: return@withContext null
            val uid = me.optString("user_id")
                .ifEmpty { me.optString("userId") }
                .ifEmpty { me.optString("open_id") }
                .ifEmpty { me.optString("id") }
            if (uid.isEmpty()) return@withContext null
            val nick = me.optString("nick_name")
                .ifEmpty { me.optString("nickName") }
                .ifEmpty { me.optString("nickname") }
                .ifEmpty { me.optString("name") }
                .ifEmpty { nickname }
                .ifEmpty { uid }
            Account(
                uid = uid,
                provider = id,
                nickname = nick,
                accessToken = clean,
                refreshToken = clean,
            )
        }

    /**
     * 续期。
     *
     * 拿 cookie 请求 `/api/v1/user/me`：
     * - 返回真实用户数据 → cookie 还有效，从 Set-Cookie 取新值
     * - 返回 `data:null` + `redirectUrl` → 未登录，必须重新登录
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            RLog.w("Meoo", "无 cookie，跳过续期")
            return@withContext null
        }
        val req = Request.Builder()
            .url(BASE + EP_USER)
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
        // data:null 说明未登录
        val data = o.optJSONObject("data")
        if (data == null || !o.optBoolean("success", false)) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("登录态已失效")
        }
        val newCookie = setCookies
            .firstOrNull { it.contains("oneday_sid", ignoreCase = true) }
            ?.substringBefore(';')
            ?: cookie
        account.copy(
            refreshToken = newCookie,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }
}
