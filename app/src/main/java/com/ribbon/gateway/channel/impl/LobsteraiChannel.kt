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
 * LobsterAI（龙虾 AI）。
 *
 * ## 端点（对照 pack.js lobsterai.ts）
 * - 对话：`POST /api/proxy/v1/chat/completions`
 * - 模型列表：`GET /api/models/available`
 * - 续期：`POST /api/auth/refresh`
 * - 兑换：`POST /api/auth/exchange`
 *
 * ## 关键约束（对照 pack.js）
 * 1. **Bearer 鉴权** + UA（product.userAgent）
 * 2. **客户端版本头**：X-LobsterAI-Client-Version + X-LobsterAI-Client-Capabilities
 * 3. **chat 的 Accept**：`text/event-stream, application/json`（models 是 application/json）
 * 4. **业务码**：code==0 成功，msg/message 字段
 * 5. **续期**：refresh_token 换 access_token
 */
object LobsteraiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "lobsterai"
    override val displayName = "Lobsterai"
    override val vendor = "龙虾 AI"
    override val brandColor = 0xFFFF5722
    override val loginKind = Channel.LoginKind.BROWSER

    private const val BASE = "https://lobsterai.com"
    private const val EP_CHAT = "/api/proxy/v1/chat/completions"
    private const val EP_REFRESH = "/api/auth/refresh"
    private const val UA = "LobsterAI/1.0.0"
    private const val CLIENT_VERSION = "1.0.0"
    private const val CLIENT_CAPABILITIES = "chat,stream"

    /** chat 头：Accept 用 text/event-stream，带客户端版本。 */
    private fun chatHeaders(account: Account): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${account.accessToken}",
        "Accept" to "text/event-stream, application/json",
        "Content-Type" to "application/json",
        "User-Agent" to UA,
        "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
        "X-LobsterAI-Client-Version" to CLIENT_VERSION,
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(chatHeaders(account).toHeaders())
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
                RLog.e("Lobsterai", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 续期：对照 pack.js lobsteraiRefresh，refresh_token 换新 access_token。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val headers = mapOf(
            "Authorization" to "Bearer ${account.accessToken}",
            "Content-Type" to "application/json",
            "User-Agent" to UA,
            "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
            "X-LobsterAI-Client-Version" to CLIENT_VERSION,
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
        if (o.optInt("code") != 0) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}: ${o.optString("msg")}")
        }
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token")
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token", account.refreshToken),
            expiresAtMs = data.optLong("expires_at", account.expiresAtMs),
        )
    }

    override suspend fun credits(account: Account): Credits? = null  // TODO
    override suspend fun checkin(account: Account): CheckinResult? = null  // TODO
}
