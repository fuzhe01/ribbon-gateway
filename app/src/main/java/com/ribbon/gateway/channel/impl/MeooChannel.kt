package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * Meoo 秒悟渠道。
 *
 * 端点：`/api/v1/user/me` 用户信息、`/api/mc/entitlement/get` 权益、
 * `/api/v1/agent/models` 模型、`/api/assistant/start` 建任务、
 * `/api/v1/agent/chat/messages` 取正文。
 *
 * 鉴权只有 Cookie（`oneday_sid`），access_token 为空串。
 */
object MeooChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        // 每日登录积分由服务端发放，没有手动签到接口
        checkin = CheckinCapability(daily = false, autoDailyGrant = true),
        // Cookie 型凭据上游不提供换票端点
        refresh = RefreshCapability(supported = false, oneShot = false),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "meoo"
    override val displayName = "Meoo 秒悟"
    override val vendor = "Meoo · 秒悟"
    override val brandColor = 0xFF6366F1
    override val loginKind = Channel.LoginKind.COOKIE
    override val defaultModel = "auto"

    /** 主域名。 */
    private val BASE: String
        get() {
            val v = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://meoo.com").trim()
            if (v.isEmpty()) return "https://meoo.com"
            val withScheme = if (v.startsWith("http")) v else "https://$v"
            return withScheme.trimEnd('/')
        }

    /** 用户信息路径。 */
    private val EP_USER: String
        get() = ep("epUser", "/api/v1/user/me")

    /** 权益路径。 */
    private val EP_ENTITLEMENT: String
        get() = ep(ChannelTuning.K_EP_CREDITS, "/api/mc/entitlement/get")

    /** 模型列表路径。 */
    private val EP_MODELS: String
        get() = ep(ChannelTuning.K_EP_MODELS, "/api/v1/agent/models")

    /** 建任务路径。 */
    private val EP_CHAT: String
        get() = ep(ChannelTuning.K_EP_CHAT, "/api/assistant/start")

    /** 取消息路径。 */
    private val EP_MESSAGES: String
        get() = ep("epMessages", "/api/v1/agent/chat/messages")

    private fun ep(key: String, fallback: String): String {
        val raw = ChannelTuning.str(id, key, fallback).trim()
        if (raw.isEmpty()) return fallback
        return if (raw.startsWith("/")) raw else "/$raw"
    }

    private const val CODE_NEED_LOGIN = "NEED_LOGIN"

    /** 权益里代表积分的两类。 */
    private const val BENEFIT_MODEL_CREDITS = "model_credits"
    private const val BENEFIT_DAILY_LOGIN = "daily_login"

    private const val POLL_INTERVAL_MS = 1_500L
    private const val POLL_TIMEOUT_MS = 90_000L

    private val UA_DEFAULT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.6099.291 Safari/537.36"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** 上游要求的浏览器指纹头。 */
    private fun headers(cookie: String, accept: String): Headers = Headers.Builder()
        .add("Accept", accept)
        .add("Accept-Language", "zh-CN,zh;q=0.9")
        .add("User-Agent", ChannelTuning.str(id, ChannelTuning.K_UA, UA_DEFAULT))
        .add("Content-Type", "application/json")
        .add("Origin", BASE)
        .add("Referer", BASE + "/")
        .add("Sec-Fetch-Site", "same-origin")
        .add("Sec-Fetch-Mode", "cors")
        .add("Sec-Fetch-Dest", "empty")
        .add("sec-ch-ua", "\"Chromium\";v=\"120\", \"Not_A Brand\";v=\"8\", \"Google Chrome\";v=\"120\"")
        .add("sec-ch-ua-mobile", "?0")
        .add("sec-ch-ua-platform", "\"Windows\"")
        .add("Cookie", cookie)
        .build()

    /** 取账号 cookie。 */
    private fun cookieOf(account: Account): String =
        CookieCredential.split(account.refreshToken.ifEmpty { account.accessToken }).cookie

    /** 取第一个非空字段。 */
    private fun strOf(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            val v = o.optString(k)
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    /** 判断响应是不是登录态失效。 */
    private fun isNeedLogin(root: JSONObject?): Boolean {
        if (root == null) return false
        val err = root.optJSONObject("error")
        if (err != null && err.optString("code") == CODE_NEED_LOGIN) return true
        val data = root.optJSONObject("data")
        return data != null && data.optString("redirectUrl").isNotEmpty()
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = 401,
                    kind = ErrorKind.AuthInvalid,
                    message = "Meoo 未登录：账号没有 Cookie",
                )
            }
            // 上游 start 只认 message 字符串 + model
            val model = body.optString("model").ifEmpty { defaultModel }
            val message = lastUserText(body)
            if (message.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = 400,
                    kind = ErrorKind.ParamError,
                    message = "Meoo：请求缺少 user 消息文本",
                )
            }
            when (val started = postStart(cookie, message, model)) {
                is StartOutcome.Streaming -> started.result
                is StartOutcome.Tasked -> awaitReply(cookie, started.taskId, model)
                is StartOutcome.Failed -> started.result
            }
        }

    /** 取最后一条 user 文本。 */
    private fun lastUserText(body: JSONObject): String {
        val arr = body.optJSONArray("messages") ?: return body.optString("message")
        var text = ""
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (!m.optString("role").equals("user", ignoreCase = true)) continue
            text = when (val c = m.opt("content")) {
                is String -> c
                is JSONArray -> buildString {
                    for (j in 0 until c.length()) {
                        val part = c.optJSONObject(j) ?: continue
                        if (part.optString("type") == "text") append(part.optString("text"))
                    }
                }
                else -> ""
            }
        }
        return text
    }

    /** 建任务的结果。 */
    private sealed interface StartOutcome {
        class Streaming(val result: ChatResult) : StartOutcome
        class Tasked(val taskId: String) : StartOutcome
        class Failed(val result: ChatResult) : StartOutcome
    }

    /** POST `/api/assistant/start` 建任务。 */
    private fun postStart(cookie: String, message: String, model: String): StartOutcome {
        val startBody = JSONObject().put("message", message).put("model", model)
        val req = Request.Builder()
            .url(BASE + EP_CHAT)
            .headers(headers(cookie, "application/json"))
            .post(startBody.toString().toRequestBody(JSON))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: Exception) {
            RLog.e("Meoo", "对话请求失败", e)
            return StartOutcome.Failed(
                ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            )
        }
        if (resp.isSuccessful) {
            val ctype = resp.header("Content-Type").orEmpty().lowercase()
            if (ctype.contains("event-stream")) {
                val stream = resp.body?.byteStream()
                if (stream != null) {
                    return StartOutcome.Streaming(
                        ChatResult.Streaming(stream, resp.header("Content-Type"), resp.headers.toMap())
                    )
                }
                resp.close()
                return StartOutcome.Failed(
                    ChatResult.Failed(-1, ErrorKind.Unknown, "上游返回 SSE 但没有内容")
                )
            }
            val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
            resp.close()
            val taskId = taskIdOf(runCatching { JSONObject(text) }.getOrNull())
            if (taskId.isNotEmpty()) return StartOutcome.Tasked(taskId)
            return StartOutcome.Failed(
                ChatResult.Failed(200, ErrorKind.Unknown, "上游返回了无法识别的内容：" + text.take(300), text)
            )
        }
        val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
        val code = resp.code
        resp.close()
        if (isNeedLogin(runCatching { JSONObject(text) }.getOrNull())) {
            return StartOutcome.Failed(
                ChatResult.Failed(401, ErrorKind.AuthInvalid, "登录态已失效，请重新登录", text)
            )
        }
        return StartOutcome.Failed(
            ChatResult.Failed(
                code = code,
                kind = ErrorClassifier.classify(code, text),
                message = "HTTP " + code + ": " + text.take(200),
                raw = text,
            )
        )
    }

    /** 轮询 messages 直到 assistant 正文完成。 */
    private fun awaitReply(cookie: String, taskId: String, model: String): ChatResult {
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val root = fetchMessages(cookie, taskId)
            if (root != null) {
                if (isNeedLogin(root)) {
                    return ChatResult.Failed(401, ErrorKind.AuthInvalid, "登录态已失效，请重新登录")
                }
                val msgs = root.optJSONObject("data")?.optJSONArray("messages")
                if (msgs != null) {
                    for (i in 0 until msgs.length()) {
                        val m = msgs.optJSONObject(i) ?: continue
                        if (!m.optString("role").equals("assistant", ignoreCase = true)) continue
                        val status = m.optString("status")
                        if (status.isNotEmpty() && status != "complete") continue
                        val content = m.optString("content")
                        if (content.isEmpty()) continue
                        return ChatResult.Streaming(openAiStream(content, model), "text/event-stream")
                    }
                }
            }
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return ChatResult.Failed(-1, ErrorKind.Unknown, "等待 Meoo 生成正文超时，taskId=" + taskId)
    }

    /** 取一次消息列表。 */
    private fun fetchMessages(cookie: String, taskId: String): JSONObject? {
        val url = BASE + EP_MESSAGES +
            "?change_id=0&task_id=" + java.net.URLEncoder.encode(taskId, "UTF-8") +
            "&page=1&page_size=100"
        val req = Request.Builder()
            .url(url)
            .headers(headers(cookie, "application/json"))
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.w("Meoo", "messages HTTP " + resp.code + " " + text.take(120))
                    return null
                }
                runCatching { JSONObject(text) }.getOrNull()
            }
        } catch (e: Exception) {
            RLog.w("Meoo", "messages 请求失败：" + (e.message ?: "网络错误"))
            null
        }
    }

    /** 把正文包成 OpenAI chunk 的 SSE 流。 */
    private fun openAiStream(content: String, model: String): ByteArrayInputStream {
        val id = "chatcmpl-meoo-" + System.currentTimeMillis()
        val created = System.currentTimeMillis() / 1000
        val sb = StringBuilder()
        fun frame(delta: JSONObject, finish: String?) {
            val choice = JSONObject().put("index", 0).put("delta", delta)
            if (finish != null) choice.put("finish_reason", finish)
            val chunk = JSONObject()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model)
                .put("choices", JSONArray().put(choice))
            sb.append("data: ").append(chunk.toString()).append("\n\n")
        }
        frame(JSONObject().put("role", "assistant"), null)
        var pos = 0
        while (pos < content.length) {
            val end = (pos + 200).coerceAtMost(content.length)
            frame(JSONObject().put("content", content.substring(pos, end)), null)
            pos = end
        }
        frame(JSONObject(), "stop")
        sb.append("data: [DONE]\n\n")
        return ByteArrayInputStream(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** 从响应里取 taskId。 */
    private fun taskIdOf(root: JSONObject?): String {
        if (root == null) return ""
        val direct = strOf(root, "taskId", "task_id", "id", "sessionId", "session_id")
        if (direct.isNotEmpty()) return direct
        val data = root.optJSONObject("data") ?: return ""
        return strOf(
            data, "taskId", "task_id", "id", "sessionId", "session_id", "projectId", "project_id"
        )
    }

    override suspend fun fetchModels(account: Account): List<String> =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) return@withContext emptyList()
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(headers(cookie, "application/json"))
                .get()
                .build()
            try {
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        RLog.w("Meoo", "模型列表失败 HTTP " + resp.code)
                        return@withContext emptyList()
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                    val arr = root?.optJSONObject("data")?.optJSONArray("models")
                        ?: return@withContext emptyList()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val m = arr.optJSONObject(i) ?: continue
                            val key = strOf(m, "key", "value", "apiModelId")
                            if (key.isNotEmpty()) add(key)
                        }
                    }
                }
            } catch (e: Exception) {
                RLog.e("Meoo", "模型列表失败", e)
                emptyList()
            }
        }

    /** 额度查询，额度在 benefits 里。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_ENTITLEMENT)
            .headers(headers(cookieOf(account), "application/json"))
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
                if (type != BENEFIT_MODEL_CREDITS && type != BENEFIT_DAILY_LOGIN) continue
                if (b.optString("valueType") != "QUOTA") continue

                val quota = b.optDouble("quota", 0.0)
                val used = b.optDouble("used", 0.0)
                if (quota <= 0) continue
                val remain = (quota - used).coerceAtLeast(0.0)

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

    /** Meoo 没有手动签到接口。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 网页登录捕获体 → 账号，cookie 即凭据。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val cookie = CookieCredential.split(raw).cookie
            if (cookie.isEmpty()) return@withContext null
            val me = userMe(cookie) ?: return@withContext null
            val uid = strOf(me, "user_id", "userId", "open_id", "openId", "id")
            if (uid.isEmpty()) return@withContext null
            val nick = strOf(me, "nick_name", "nickName", "nickname", "name", "user_name")
                .ifEmpty { nickname }
                .ifEmpty { uid }
            Account(
                uid = uid,
                provider = id,
                nickname = nick,
                // 本项目 isUsable 以 accessToken 非空为准，cookie 同时存两份
                accessToken = cookie,
                refreshToken = cookie,
                extra = JSONObject().put("login_via", "cookie"),
            )
        }

    /** 用 cookie 取用户信息。 */
    private fun userMe(cookie: String): JSONObject? {
        val req = Request.Builder()
            .url(BASE + EP_USER)
            .headers(headers(cookie, "application/json"))
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.w("Meoo", "用户信息 HTTP " + resp.code)
                    return null
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (isNeedLogin(root)) return null
                root?.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.e("Meoo", "取用户信息失败", e)
            null
        }
    }
}
