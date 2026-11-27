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
 * AutoClaw（智谱 OpenClaw）。
 *
 * ## 端点
 * - 对话：`POST /autoclaw-proxy/proxy/autoclaw/v1/chat/completions`
 * - 模型表：`GET /autoclaw-proxy/proxy/autoclaw-model-config`
 * - 钱包：`GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw`
 * - 签到：`POST /autoclaw-proxy/proxy/autoclaw-task-complete`
 * - 续期：`POST /userapi/v1/refresh`
 *
 * ## 关键约束（实测）
 * 1. **两套签名**：chat 路径用 SHA-256 + 秒时间戳；/userapi/v1 用 MD5 + 毫秒时间戳
 * 2. **身份前缀**：首条 system 必须以 IDENTITY_PREFIX 开头，否则 406
 * 3. **max_tokens ≥ 10000**：低于此值上游回 406 空 body
 * 4. **UA 固定**：`autoglm_app/1.0`
 */
object AutoClawChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "autoclaw"
    override val displayName = "AutoClaw 国内版"
    override val vendor = "智谱 AutoGLM"
    override val brandColor = 0xFFFC5D1E
    override val loginKind = Channel.LoginKind.PASTE
    override val defaultModel = "zai_auto"

    private const val BASE = "https://autoglm-acceleration-api.zhipuai.cn"
    private const val EP_CHAT = "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions"
    private const val EP_REFRESH = "/userapi/v1/refresh"

    // dex 逆向实测：官方硬编码
    private const val APP_ID = "100001"
    private const val SIGN_SECRET = "f327a8dd69decacbd47a7e388731f788"
    private const val UA = "autoglm_app/1.0"

    // 官方 system 身份前缀（逐字照抄，缺它 → 406）
    private const val IDENTITY_PREFIX =
        "You are a personal assistant running inside OpenClaw.\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    /** chat 路径签名：SHA-256 + 秒时间戳。 */
    private fun chatSign(ts: String): String =
        sha256Hex("$APP_ID&$ts&$SIGN_SECRET")

    /** /userapi/v1 签名：MD5 + 毫秒时间戳。 */
    private fun userApiSign(ts: String): String =
        md5Hex("$APP_ID&$ts&$SIGN_SECRET")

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
            "X-Auth-Sign" to chatSign(ts),
        )
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val payload = JSONObject(body.toString())

        // 身份前缀：上游要求首条 system 以 IDENTITY_PREFIX 开头，否则 406。
        // 但 content 可能是数组（OpenAI 多模态格式），直接 put 会覆盖整个数组丢内容。
        // 策略：只在「完全没有 system」时插入一条；已有 system 时不动它的内容。
        val msgs = payload.optJSONArray("messages") ?: org.json.JSONArray()
        val hasSystem = (0 until msgs.length()).any {
            msgs.optJSONObject(it)?.optString("role") == "system"
        }
        if (!hasSystem) {
            // 注意：org.json 的 JSONArray.put(0, x) 是【覆盖第 0 条】不是插入！
            // 必须重建数组把 system 放最前，否则首条 user 消息会被吞掉。
            val withSystem = org.json.JSONArray()
            withSystem.put(JSONObject().put("role", "system").put("content", IDENTITY_PREFIX))
            for (i in 0 until msgs.length()) withSystem.put(msgs.get(i))
            payload.put("messages", withSystem)
        } else {
            payload.put("messages", msgs)
        }

        // max_tokens 下限兜底：< 10000 上游回 406。
        // 归一化：Number / 字符串数字都处理；0 和负数也抬（上游同样拒）。
        val mtRaw = payload.opt("max_tokens")
        val mtVal = when (mtRaw) {
            is Number -> mtRaw.toLong()
            is String -> mtRaw.toLongOrNull()
            else -> null
        }
        if (mtVal != null && mtVal < 10_000L) {
            payload.put("max_tokens", 10_000)
        }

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
                RLog.e("AutoClaw", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val ts = TimeSource.millis().toString()  // 毫秒
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to UA,
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to userApiSign(ts),  // MD5
            "Authorization" to account.accessToken,
        )
        val body = JSONObject().put("refresh_token", account.refreshToken).toString()
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            // 网络层失败 → 快速重试（60s）
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        // 凭据彻底失效 → 不重试，需用户重新登录
        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}: ${o.optString("message")}")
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
            issuedAtMs = TimeSource.millis(),
        )
    }

    override suspend fun credits(account: Account): Credits? = null  // TODO: 钱包接口
    override suspend fun checkin(account: Account): CheckinResult? = null  // TODO: 签到接口
}
