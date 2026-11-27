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
import java.security.MessageDigest

/**
 * AutoClaw 国内（智谱 OpenClaw 国内站）。
 *
 * 与 [AutoClawChannel] 同构，端点和账号体系独立。
 * 端点：`https://autoglm-acceleration-api.zhipuai.cn`
 */
object AutoClawCNChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "autoclaw-cn"
    override val displayName = "AutoClaw 国内"
    override val vendor = "智谱 AutoGLM"
    override val brandColor = 0xFF60A5FA
    override val loginKind = Channel.LoginKind.PASTE
    override val defaultModel = "zai_auto"

    private const val BASE = "https://autoglm-acceleration-api.zhipuai.cn"
    private const val EP_CHAT = "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions"
    private const val EP_REFRESH = "/userapi/v1/refresh"
    private const val UA = "autoglm_app/1.0"
    private const val APP_ID = "100001"
    private const val SIGN_SECRET = "f327a8dd69decacbd47a7e388731f788"
    private const val IDENTITY_PREFIX =
        "You are a personal assistant running inside OpenClaw.\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun chatHeaders(): Map<String, String> {
        val ts = (TimeSource.millis() / 1000L).toString()
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
            "User-Agent" to UA,
            "X-Version" to "1.18.5",
            "X-Tm" to "mac",
            "X-Product" to "autoclaw",
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to sha256Hex("$APP_ID&$ts&$SIGN_SECRET"),
        )
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val payload = JSONObject(body.toString())
        val msgs = payload.optJSONArray("messages") ?: org.json.JSONArray()
        val hasSystem = (0 until msgs.length()).any {
            msgs.optJSONObject(it)?.optString("role") == "system"
        }
        if (!hasSystem) {
            msgs.put(0, JSONObject().put("role", "system").put("content", IDENTITY_PREFIX))
        }
        payload.put("messages", msgs)
        val mt = payload.opt("max_tokens")
        val mtVal = when (mt) {
            is Number -> mt.toLong()
            is String -> mt.toLongOrNull()
            else -> null
        }
        if (mtVal != null && mtVal < 10_000L) payload.put("max_tokens", 10_000)

        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = chatHeaders() + mapOf(
            "Authorization" to account.accessToken,
            "X-Authorization" to account.accessToken,
            "X-Request-Model" to payload.optString("model"),
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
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
                RLog.e("AutoClawCN", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val ts = TimeSource.millis().toString()
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to UA,
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to md5Hex("$APP_ID&$ts&$SIGN_SECRET"),
            "Authorization" to account.accessToken,
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try { Http.client.newCall(req).execute() }
            catch (e: java.io.IOException) { throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误") }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code == 401 || code == 403) throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}")
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token")
        if (newToken.isEmpty()) throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token", account.refreshToken),
            expiresAtMs = data.optLong("expires_at", account.expiresAtMs),
            issuedAtMs = TimeSource.millis(),
        )
    }

    override suspend fun credits(account: Account): Credits? = null
    override suspend fun checkin(account: Account): CheckinResult? = null
}
