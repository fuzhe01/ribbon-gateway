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
 * Gemini Code Assist。
 *
 * ## 端点（对照 pack.js gemini.ts）
 * - 对话：`POST https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse`
 * - 配额：`GET /v1internal:retrieveUserQuotaSummary`
 * - 加载：`POST /v1internal:loadCodeAssist`
 *
 * ## 关键约束
 * 1. **身份头**：User-Agent=antigravity/4.3.0, x-client-name=antigravity, x-machine-id=cmdc-pak
 * 2. **SSE 流**：alt=sse
 * 3. **凭据是 JSON**：access_token / refresh_token / expires_in 等
 * 4. **会话 ID**：由 project + lane + firstUserText 哈希派生
 */
object GeminiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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
        stickySession = true,
    )

    override val id = "gemini"
    override val displayName = "Gemini Code Assist"
    override val vendor = "Google"
    override val brandColor = 0xFF4285F4
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "gemini-3-pro"

    private const val BASE = "https://daily-cloudcode-pa.googleapis.com"
    private const val EP_CHAT = "/v1internal:streamGenerateContent?alt=sse"
    private const val PROJECT = "aicode-consumers"

    /** 身份头：对照 pack.js GEMINI_IDENTITY_HEADERS。 */
    private fun identityHeaders(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "User-Agent" to "antigravity/4.3.0 (cmdc-pak)",
        "x-client-name" to "antigravity",
        "x-client-version" to "4.3.0",
        "x-machine-id" to "cmdc-pak",
        "x-vscode-sessionid" to "proxy",
        "Authorization" to "Bearer ${account.accessToken}",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(identityHeaders(account).toHeaders())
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
                RLog.e("Gemini", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun credits(account: Account): Credits? = null  // TODO
    override suspend fun checkin(account: Account): CheckinResult? = null  // TODO
}
