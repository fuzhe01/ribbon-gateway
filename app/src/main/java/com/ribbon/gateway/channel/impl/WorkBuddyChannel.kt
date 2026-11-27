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
 * WorkBuddy（腾讯 CodeBuddy）。
 *
 * ## 端点
 * - 对话：`POST https://copilot.tencent.com/v2/plugin/chat/completions`
 * - 续期：`POST /v2/plugin/auth/token/refresh`
 * - 配置：`GET /v3/config`
 *
 * ## 关键约束
 * 1. **UA 固定**：`CodeBuddyIDE/1.106.1`
 * 2. **X-Domain 头**：`copilot.tencent.com`
 * 3. **JWT 过期时间**：从 access_token 的 payload.exp 读
 * 4. **国内/国际共用端点**，但账号体系独立
 */
object WorkBuddyChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = true,
    )

    override val id = "buddy"
    override val displayName = "WorkBuddy 国内版"
    override val vendor = "腾讯"
    override val brandColor = 0xFF0A7AFF
    override val loginKind = Channel.LoginKind.BROWSER

    private const val BASE = "https://copilot.tencent.com"
    private const val EP_CHAT = "/v2/plugin/chat/completions"
    private const val EP_REFRESH = "/v2/plugin/auth/token/refresh"
    private const val UA = "CodeBuddyIDE/1.106.1"
    private const val DOMAIN = "copilot.tencent.com"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "User-Agent" to UA,
        "X-Domain" to DOMAIN,
        "Authorization" to "Bearer ${account.accessToken}",
    )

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
                RLog.e("WorkBuddy", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to UA,
            "X-Domain" to DOMAIN,
            "X-Refresh-Token" to account.refreshToken,
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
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
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token")
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token", account.refreshToken),
            expiresAtMs = jwtExpiresAt(newToken) ?: account.expiresAtMs,
            issuedAtMs = TimeSource.millis(),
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

    override suspend fun credits(account: Account): Credits? = null  // TODO
    override suspend fun checkin(account: Account): CheckinResult? = null  // TODO
}
