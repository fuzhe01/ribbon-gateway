package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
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
        // 每日登录积分：GET entitlement/init 触发发放，按发放记录判今日已领
        checkin = CheckinCapability(daily = true, repeatable = false),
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
    private const val BASE = "https://meoo.com"

    /** 用户信息路径。 */
    private const val EP_USER = "/api/v1/user/me"

    /** 权益路径。 */
    private const val EP_ENTITLEMENT = "/api/mc/entitlement/get"

    /** 权益初始化路径：触发每日登录积分发放。 */
    private const val EP_ENTITLEMENT_INIT = "/api/mc/entitlement/init"

    /** 模型列表路径。 */
    private const val EP_MODELS = "/api/v1/agent/models"

    /** 建任务路径。 */
    private const val EP_CHAT = "/api/assistant/start"

    /** 取消息路径。 */
    private const val EP_MESSAGES = "/api/v1/agent/chat/messages"

    private const val CODE_NEED_LOGIN = "NEED_LOGIN"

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
        .add("User-Agent", UA_DEFAULT)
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
            // 上游 start 只认 message 字符串 + model：带 tools 时把工具定义与历史
            // 拼成结构化提示词，让模型按 JSON 约定输出工具调用
            val model = body.optString("model").ifEmpty { defaultModel }
            val hasTools = (body.optJSONArray("tools")?.length() ?: 0) > 0
            val message = if (hasTools) buildToolPrompt(body) else lastUserText(body)
            if (message.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = 400,
                    kind = ErrorKind.ParamError,
                    message = "Meoo：请求缺少 user 消息文本",
                )
            }
            when (val started = postStart(cookie, message, model)) {
                is StartOutcome.Streaming -> started.result
                is StartOutcome.Tasked -> awaitReply(cookie, started.taskId, model, hasTools)
                is StartOutcome.Failed -> started.result
            }
        }

    /** 工具定义 + 多轮历史 → 单条结构化提示词。 */
    private fun buildToolPrompt(body: JSONObject): String {
        val sb = StringBuilder()
        sb.append("请把对话中需要的外部操作转成函数调用。可用函数（JSON）：\n")
        val tools = body.optJSONArray("tools") ?: JSONArray()
        val defs = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            val f = t.optJSONObject("function") ?: t
            val name = f.optString("name")
            if (name.isEmpty()) continue
            val d = JSONObject().put("name", name)
            f.optString("description").takeIf { it.isNotEmpty() }?.let { d.put("description", it) }
            f.optJSONObject("parameters")?.let { d.put("parameters", it) }
            defs.put(d)
        }
        sb.append(defs.toString()).append("\n\n")
        val msgs = body.optJSONArray("messages")
        if (msgs != null && msgs.length() > 0) {
            sb.append("对话记录：\n")
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                when (m.optString("role", "user").lowercase()) {
                    "system" -> sb.append("要求：").append(contentToText(m.opt("content"))).append('\n')
                    "user" -> sb.append("用户：").append(contentToText(m.opt("content"))).append('\n')
                    "assistant" -> {
                        val calls = m.optJSONArray("tool_calls")
                        if (calls != null) {
                            for (j in 0 until calls.length()) {
                                val c = calls.optJSONObject(j) ?: continue
                                val f = c.optJSONObject("function") ?: continue
                                val args = runCatching {
                                    JSONObject(f.optString("arguments", "{}"))
                                }.getOrDefault(JSONObject())
                                sb.append("助手调用：").append(JSONObject()
                                    .put("tool_calls", JSONArray().put(JSONObject()
                                        .put("name", f.optString("name"))
                                        .put("arguments", args))))
                                    .append('\n')
                            }
                        }
                        val text = contentToText(m.opt("content"))
                        if (text.isNotEmpty()) sb.append("助手：").append(text).append('\n')
                    }
                    "tool" -> sb.append("函数返回：").append(contentToText(m.opt("content"))).append('\n')
                }
            }
            sb.append('\n')
        }
        val example = JSONObject().put("tool_calls", JSONArray().put(JSONObject()
            .put("name", "函数名").put("arguments", JSONObject().put("参数名", "参数值"))))
        sb.append("输出规则：\n")
        sb.append("- 需要调用函数时：只输出一行 JSON ").append(example)
            .append("，不要解释，不要用代码块\n")
        sb.append("- 已有函数返回结果时：用一句话自然语言回答，不要输出 JSON\n")
        sb.append("- 不需要函数时：直接自然语言回答")
        return sb.toString()
    }

    /** content 字符串或 [{type:text}] 数组 → 纯文本。 */
    private fun contentToText(c: Any?): String = when (c) {
        is String -> c
        is JSONArray -> buildString {
            for (j in 0 until c.length()) {
                val part = c.optJSONObject(j) ?: continue
                if (part.optString("type") == "text") append(part.optString("text"))
            }
        }
        else -> ""
    }

    /** 正文里提取 tool_calls JSON（容错 markdown 围栏与前后混文）。 */
    private fun toolCallsOf(content: String): JSONArray? {
        var t = content.trim()
        // 剥 markdown 围栏
        val fence = Regex("```(?:json)?\\s*([\\s\\S]*?)```").find(t)
        if (fence != null) t = fence.groupValues[1].trim()
        // 找第一个含 tool_calls/tool_call 键的 JSON 对象
        var start = t.indexOf('{')
        while (start >= 0) {
            var depth = 0
            var end = -1
            var inStr = false
            var esc = false
            for (i in start until t.length) {
                val ch = t[i]
                if (esc) { esc = false; continue }
                when {
                    ch == '\\' && inStr -> esc = true
                    ch == '"' -> inStr = !inStr
                    inStr -> Unit
                    ch == '{' -> depth++
                    ch == '}' -> { depth--; if (depth == 0) { end = i; break } }
                }
            }
            if (end < 0) return null
            val candidate = t.substring(start, end + 1)
            val o = runCatching { JSONObject(candidate) }.getOrNull()
            if (o != null) {
                val arr = o.optJSONArray("tool_calls")
                if (arr != null && arr.length() > 0) return normalizeCalls(arr)
                val single = o.optJSONObject("tool_call")
                if (single != null) return normalizeCalls(JSONArray().put(single))
            }
            start = t.indexOf('{', start + 1)
        }
        return null
    }

    /** 调用数组 → OpenAI tool_calls 形状（补 id/type，arguments 转字符串）。 */
    private fun normalizeCalls(arr: JSONArray): JSONArray? {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.optString("name")
                .ifEmpty { c.optJSONObject("function")?.optString("name").orEmpty() }
            if (name.isEmpty()) continue
            val rawArgs = c.opt("arguments") ?: c.optJSONObject("function")?.opt("arguments")
            val args = when (rawArgs) {
                is JSONObject -> rawArgs.toString()
                is String -> rawArgs
                null, JSONObject.NULL -> "{}"
                else -> rawArgs.toString()
            }
            out.put(JSONObject()
                .put("id", c.optString("id").ifEmpty { "call_meoo_" + System.currentTimeMillis() + "_" + i })
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", args)))
        }
        return if (out.length() > 0) out else null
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
                kind = classifyFailure(code, text),
                message = "HTTP " + code + ": " + text.take(200),
                raw = text,
            )
        )
    }

    /** 429 只冷单模型；其余交统一分类器。 */
    private fun classifyFailure(http: Int, text: String): ErrorKind = when (http) {
        429 -> ErrorKind.ModelRateLimited
        else -> ErrorClassifier.classify(http, text)
    }

    /** 轮询 messages 直到 assistant 正文完成；工具模式下解析 tool_calls JSON。 */
    private suspend fun awaitReply(
        cookie: String, taskId: String, model: String, toolMode: Boolean = false,
    ): ChatResult {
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
                        if (toolMode) {
                            val calls = toolCallsOf(content)
                            if (calls != null) {
                                return ChatResult.Streaming(
                                    toolCallStream(calls, model), "text/event-stream")
                            }
                        }
                        return ChatResult.Streaming(openAiStream(content, model), "text/event-stream")
                    }
                }
            }
            kotlinx.coroutines.delay(POLL_INTERVAL_MS)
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

    /** tool_calls 数组 → OpenAI chunk 流（finish_reason=tool_calls）。 */
    private fun toolCallStream(calls: JSONArray, model: String): ByteArrayInputStream {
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
        frame(JSONObject().put("tool_calls", calls), null)
        frame(JSONObject(), "tool_calls")
        sb.append("data: [DONE]\n\n")
        return ByteArrayInputStream(sb.toString().toByteArray(Charsets.UTF_8))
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
                    if (isNeedLogin(root)) return@withContext emptyList()
                    val arr = root?.optJSONObject("data")?.optJSONArray("models")
                        ?: return@withContext emptyList()
                    val out = mutableListOf<JSONObject>()
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val key = strOf(m, "key", "value", "apiModelId")
                        if (key.isEmpty()) continue
                        val o = JSONObject().put("id", key)
                            .put("name", strOf(m, "label", "name").ifEmpty { key })
                        numOf(m, "context_window")?.takeIf { it > 0 }
                            ?.let { o.put("max_input_tokens", it.toInt()) }
                        numOf(m, "max_token")?.takeIf { it > 0 }
                            ?.let { o.put("max_output_tokens", it.toInt()) }
                        m.optJSONArray("features")?.let { feats ->
                            for (j in 0 until feats.length()) {
                                val f = feats.optString(j)
                                if (f.contains("思考") || f.contains("推理")) {
                                    o.put("supports_reasoning", true)
                                }
                            }
                        }
                        if (m.optBoolean("multimodal", false)) o.put("supports_images", true)
                        // 工具走提示词桥接：正文 JSON 转 tool_calls 帧
                        o.put("supports_tools", true)
                        out.add(o)
                    }
                    if (out.isNotEmpty()) {
                        com.ribbon.gateway.data.ModelCatalog.put(
                            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out)
                    }
                    out.map { it.optString("id") }
                }
            } catch (e: Exception) {
                RLog.e("Meoo", "模型列表失败", e)
                emptyList()
            }
        }

    /** 额度查询：userPointInfo.account.availableBalance，get 取不到时补查 init。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext null
        val ent = entitlementGet(cookie) ?: entitlementInit(cookie) ?: return@withContext null
        val account0 = ent.optJSONObject("userPointInfo")?.optJSONObject("account")
        val balance = numOf(account0, "availableBalance", "balance") ?: return@withContext null
        if (balance < 0) return@withContext null
        val planCode = strOf(ent, "planCode")
        val planName = if (planCode.isEmpty() || planCode == "free") displayName
            else "$displayName · $planCode"
        Credits(
            total = balance, unit = "积分",
            packages = listOf(
                CreditPackage(
                    name = planName, remaining = balance, total = balance,
                    used = 0.0, unit = "积分",
                )
            ),
        )
    }

    /** GET entitlement/get 的 data；失败或需登录返回 null。 */
    private fun entitlementGet(cookie: String): JSONObject? =
        entitlementCall(cookie, EP_ENTITLEMENT)

    /** GET entitlement/init 的 data；触发每日登录积分发放。 */
    private fun entitlementInit(cookie: String): JSONObject? =
        entitlementCall(cookie, EP_ENTITLEMENT_INIT)

    private fun entitlementCall(cookie: String, path: String): JSONObject? {
        val req = Request.Builder()
            .url(BASE + path)
            .headers(headers(cookie, "application/json"))
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return null
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
                if (isNeedLogin(root)) return null
                root.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.w("Meoo", "权益接口失败：" + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    /** 数字或数字字符串转 Double；缺失返回 null。 */
    private fun numOf(o: JSONObject?, vararg keys: String): Double? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toDouble().takeIf { it.isFinite() }
                is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
                else -> Unit
            }
        }
        return null
    }

    /** 今日登录积分发放记录。 */
    private data class DailyGrant(val amount: Double, val effectiveMs: Long)

    /** 从 activeGrants 里找 DAILY_LOGIN 发放，取最晚生效时间。 */
    private fun dailyGrantOf(ent: JSONObject): DailyGrant? {
        val grants = ent.optJSONObject("userPointInfo")?.optJSONArray("activeGrants") ?: return null
        for (i in 0 until grants.length()) {
            val g = grants.optJSONObject(i) ?: continue
            if (g.optString("sourceType") != "DAILY_LOGIN") continue
            val total = numOf(g, "totalInitialAmount") ?: 0.0
            var effMs = 0L
            g.optJSONArray("grantDetails")?.let { details ->
                for (j in 0 until details.length()) {
                    val d = details.optJSONObject(j) ?: continue
                    val e = isoMsOf(d.optString("effectiveDate"))
                    if (e > effMs) effMs = e
                }
            }
            return DailyGrant(total, effMs)
        }
        return null
    }

    /** 无时区 ISO 串按上海时区解析为毫秒。 */
    private fun isoMsOf(raw: String): Long = runCatching {
        java.time.LocalDateTime
            .parse(raw.trim().substringBefore('.').take(19))
            .atZone(java.time.ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun todayBeijingStartMs(): Long =
        java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
            .atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli()

    /** 当前余额；取不到返回 null。 */
    private fun balanceOf(cookie: String): Double? {
        val ent = entitlementGet(cookie) ?: return null
        return numOf(ent.optJSONObject("userPointInfo")?.optJSONObject("account"),
            "availableBalance", "balance")
    }

    /**
     * 每日登录积分：先查发放状态，今日已领直接返回；
     * 未领则 GET init 触发发放，按余额差与发放记录判定结果。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) {
            return@withContext CheckinResult.Failed("账号没有 Cookie，请重新登录")
        }
        val before = entitlementGet(cookie)
            ?: return@withContext CheckinResult.Failed("读不到今日发放状态，本次未签到")
        val todayStart = todayBeijingStartMs()
        val grantBefore = dailyGrantOf(before)
        if (grantBefore != null && grantBefore.effectiveMs >= todayStart) {
            return@withContext CheckinResult.AlreadyClaimed
        }
        if (before.optJSONObject("userPointInfo") == null) {
            return@withContext CheckinResult.Failed("上游没有给出今日发放状态，未发起签到")
        }
        val balBefore = balanceOf(cookie)
        val after = entitlementInit(cookie)
            ?: return@withContext CheckinResult.Failed("触发发放失败，请稍后重试")
        if (!after.optBoolean("initialized", false)) {
            return@withContext CheckinResult.NotEligible("额度尚未初始化")
        }
        val afterFull = entitlementGet(cookie) ?: after
        val grantAfter = dailyGrantOf(afterFull)
        val granted = grantAfter != null && grantAfter.effectiveMs >= todayStart
        val amount = grantAfter?.amount ?: 0.0
        val balAfter = balanceOf(cookie)
        val delta = if (balBefore != null && balAfter != null) balAfter - balBefore else null
        when {
            delta != null && delta > 0.0 -> CheckinResult.Claimed(delta, "积分")
            granted && amount > 0.0 && delta == null -> CheckinResult.Claimed(amount, "积分")
            else -> CheckinResult.AlreadyClaimed
        }
    }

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
