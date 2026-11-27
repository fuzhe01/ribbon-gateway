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
 * Cline。
 *
 * ## 端点（对照 pack.js cline.ts）
 * - 对话：`POST https://api.cline.bot/api/v1/chat/completions`
 * - 模型列表：`GET /api/v1/models`
 *
 * ## 关键约束
 * 1. **Bearer + tokenPrefix**：token 可能不带前缀，需要补
 * 2. **Accept: application/json**（不是 event-stream）
 * 3. **免费模型**：`:free` 后缀 / `cline-free/` 前缀
 */
object ClineChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
    )

    override val id = "cline"
    override val displayName = "Cline"
    override val vendor = "Cline"
    override val brandColor = 0xFF22C55E
    override val loginKind = Channel.LoginKind.BROWSER

    private const val BASE = "https://api.cline.bot"
    private const val EP_CHAT = "/api/v1/chat/completions"
    private const val TOKEN_PREFIX = "cline_"

    private fun authValue(token: String): String =
        if (token.startsWith(TOKEN_PREFIX)) token else "$TOKEN_PREFIX$token"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${authValue(account.accessToken)}",
        "Accept" to "application/json",
        "Content-Type" to "application/json",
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
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun credits(account: Account): Credits? = null  // TODO
    override suspend fun checkin(account: Account): CheckinResult? = null  // TODO
}
