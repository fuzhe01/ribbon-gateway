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
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.auth.BuddyLogin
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

/**
 * WorkBuddy 国际版（腾讯）。
 *
 * 与 [WorkBuddyChannel]（国内版）同构，端点 `www.workbuddy.ai`、账号体系独立。
 * 国际版没有每日签到接口。
 */
object WorkBuddyIntlChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),  // 国际版无签到
        // 旧项目 WorkBuddyIntlClient.refreshPolicy：续期只换票，不延长有效期。
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 31_536_000_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.FIXED,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = true,
    )

    override val id = "workbuddy"

    /** 复用 ic_ch_buddy_intl：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_buddy_intl"
    override val displayName = "WorkBuddy"
    override val region = Channel.Region.INTL
    override val vendor = "腾讯 · 国际"
    override val brandColor = 0xFF0B63CE

    /** 与国内版同出 BuddyChannel 基类，登录走授权 state + 轮询换票。 */
    override val loginKind = Channel.LoginKind.OAUTH

    /** 授权登录协议，端点由 [BuddyLogin] 按 provider 取。 */
    val loginProtocol: OAuthProtocol
        get() = BuddyLogin.oauthProtocol(id)

    /** OAuth 入口：打开授权页，流程交给 [loginProtocol]。 */
    override suspend fun start(): OAuthStart = loginProtocol.start()

    /** OAuth 完成：用回调内容换账号。 */
    override suspend fun complete(payload: String?): Account? = loginProtocol.complete(payload)

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://www.workbuddy.ai")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v2/chat/completions")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH,
            "/v2/plugin/auth/token/refresh")

    private val EP_USER_RESOURCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/v2/billing/meter/get-user-resource")

    /** 国际版客户端标识。 */
    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA,
            "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2")

    private val IDE_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_IDE_VERSION, "5.5.2")

    /** 上游计费接口的部署类型。 */
    private const val DEPLOYMENT_TYPE = "SaaS"

    /** 进 X-Product-Code 头的产品码。 */
    private const val PRODUCT_CODE = "workbuddy"

    /** 进 X-Product / X-IDE-Name / X-IDE-Type 头的产品名。 */
    private const val PRODUCT = "WorkBuddy"

    /**
     * `X-Domain` 头的值。
     *
     * **从 [BASE] 派生**：这两处必须一致，分开写会出现
     * 「改了 BASE 忘了改 X-Domain」→ 上游 403。
     */
    private val DOMAIN: String
        get() = BASE.removePrefix("https://").removePrefix("http://").trimEnd('/')

    private val convSalt: String = java.util.UUID.randomUUID().toString().substring(0, 8)

    private val convSeq = java.util.concurrent.atomic.AtomicLong(0)

    /** 把种子散列成 UUID 形状的字符串。 */
    private fun convUuid(seed: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seed.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(36)
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            sb.append(Character.forDigit((d[i].toInt() and 0xFF) shr 4, 16))
            sb.append(Character.forDigit(d[i].toInt() and 0x0F, 16))
        }
        return sb.toString()
    }

    /** 会话 ID：同账号固定，作为上游的提示缓存键。 */
    private fun convId(account: Account): String =
        convUuid("workbuddy-intl-conv|" + account.uid.ifEmpty { "acc" })

    /**
     * 对话请求头。
     *
     * 国际网关硬校验渠道指纹：缺 X-Product-Code / X-IDE-* / 三个会话 ID
     * 中任意一个，每轮都返回 400 / 11128（pack.js:36086-36098）。
     */
    private fun headers(account: Account): Map<String, String> {
        val n = convSeq.incrementAndGet()
        val seed = "workbuddy-intl-req|" + account.uid + "|" + convSalt + "|" + n
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "User-Agent" to UA,
            "X-Domain" to DOMAIN,
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Product-Code" to PRODUCT_CODE,
            "X-Product" to PRODUCT,
            "X-Agent-Purpose" to "conversation",
            "X-IDE-Name" to PRODUCT,
            "X-IDE-Type" to PRODUCT,
            "X-IDE-Version" to IDE_VERSION,
            "X-Conversation-ID" to convId(account),
            "X-Conversation-Request-ID" to convUuid(seed),
            "X-Conversation-Message-ID" to convUuid(seed + "|msg"),
        )
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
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
                RLog.e("WorkBuddyIntl", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 续期：用 refresh_token 换新票，到期时间不变（固定到期点）。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val headers = mapOf(
            "Authorization" to "Bearer " + account.accessToken,
            "X-Domain" to DOMAIN,
            "User-Agent" to UA,
            "X-Product-Code" to PRODUCT_CODE,
            "X-Product" to DEPLOYMENT_TYPE,
            "Accept" to "application/json",
            "X-User-Id" to account.uid,
            "X-Refresh-Token" to account.refreshToken,
            "X-Auth-Refresh-Source" to "ide-main",
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(ByteArray(0).toRequestBody())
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
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw RefreshFailure.Other("响应非 JSON")
        val data = o.optJSONObject("data")
            ?: throw RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("accessToken")
        if (newToken.isEmpty()) {
            throw RefreshFailure.Other("响应缺少 accessToken")
        }
        val expiresIn = data.optString("expiresIn").toLongOrNull() ?: 0L
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refreshToken").ifEmpty { account.refreshToken },
            expiresAtMs = if (expiresIn > 0) {
                TimeSource.millis() + expiresIn * 1000
            } else {
                jwtExpiresAt(newToken) ?: account.expiresAtMs
            },
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 从 JWT 的 payload.exp 读过期时间（毫秒）。 */
    private fun jwtExpiresAt(token: String): Long? {
        val parts = token.split(".")
        if (parts.size < 2) return null
        return runCatching {
            val payload = String(android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE))
            JSONObject(payload).optLong("exp", 0L) * 1000L
        }.getOrNull()?.takeIf { it > 0 }
    }

    /**
     * 积分余额。
     *
     * 端点路径与国内版同名，但必须打在国际域名上，不能复用国内版的解析。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_USER_RESOURCE
        val req = Request.Builder()
            .url(url)
            .headers(billingHeaders(account).toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optInt("code") != 0) return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null
            val response = data.optJSONObject("Response") ?: return@withContext null
            val inner = response.optJSONObject("Data") ?: return@withContext null
            val accounts = inner.optJSONArray("Accounts") ?: return@withContext null
            var total = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until accounts.length()) {
                val item = accounts.getJSONObject(i)
                val name = item.optString("SubProductName")
                    .ifEmpty { item.optString("PackageName") }
                    .ifEmpty { item.optString("PackageCode") }
                if (name.isEmpty()) continue
                val unit = item.optString("CapacityUnit").ifEmpty { item.optString("OriginUnit") }
                val expiredTime = item.optString("ExpiredTime")
                val statusRaw = item.opt("Status")?.toString().orEmpty()
                val isExpiredStatus = statusRaw == "3" || statusRaw.equals("EXPIRED", ignoreCase = true)
                val deductionEnd = item.optLong("DeductionEndTime", 0L)
                val expiredAt = if (expiredTime.isNotEmpty()) {
                    runCatching {
                        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").parse(
                            expiredTime.replace(" ", "T")
                        ).time
                    }.getOrDefault(0L)
                } else 0L
                val active = !isExpiredStatus &&
                    !(expiredAt > 0 && TimeSource.millis() >= expiredAt) &&
                    !(deductionEnd > 0 && TimeSource.millis() >= deductionEnd)
                val remaining = item.optDouble("CycleCapacityRemain", 0.0)
                val amount = item.optDouble("CycleCapacitySize", 0.0)
                if (active && remaining > 0) total += remaining
                packages.add(
                    CreditPackage(
                        name = name,
                        remaining = remaining,
                        total = amount,
                        used = item.optDouble("CycleCapacityUsed", 0.0),
                        unit = unit.ifEmpty { "credit" },
                    )
                )
            }
            Credits(total = Math.round(total * 100) / 100.0, unit = "credit", packages = packages)
        } catch (e: Exception) {
            RLog.e("WorkBuddyIntl", "查询积分失败", e)
            null
        }
    }

    /** 计费请求头。 */
    private fun billingHeaders(account: Account): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${account.accessToken}")
        put("Accept", "application/json")
        put("Content-Type", "application/json")
        put("User-Agent", UA)
        put("X-Domain", DOMAIN)
        put("X-Product", DEPLOYMENT_TYPE)
        put("X-Product-Code", PRODUCT_CODE)
        if (account.uid.isNotEmpty() && !account.uid.startsWith("buddy-")) put("X-User-Id", account.uid)
        val eid = account.enterpriseId
        if (eid.isNotEmpty()) {
            put("X-Enterprise-Id", eid)
            put("X-Tenant-Id", eid)
        }
    }

    /**
     * 国际版**没有**每日签到接口（roster: credits={'status':true}，无 claim）。
     *
     * 返回 null 表示「该渠道无签到」，不是未实现。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
