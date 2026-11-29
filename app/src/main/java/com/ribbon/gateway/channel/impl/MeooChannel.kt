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
            // 上游 start 只认 message 字符串 + model：取最后一条 user 文本直发，
            // 多轮上下文由 taskId 续接（上游服务端保存全部历史）
            val model = body.optString("model").ifEmpty { defaultModel }
            // 客户端带 tools 时走文本桥接：上游只认固定内置工具集，自定义函数靠提示词约定输出 JSON
            val bridged = body.optJSONArray("tools")?.length()?.let { it > 0 } == true
            val message = if (bridged) bridgeText(body) else lastUserText(body)
            if (message.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = 400,
                    kind = ErrorKind.ParamError,
                    message = "Meoo：请求缺少 user 消息文本",
                )
            }
            // 桥接每轮自带完整历史，不复用 taskId；普通对话靠 taskId 续接上游上下文
            val priorTask = if (bridged) "" else account.extra.optString("meoo_task_id")
            when (val started = postStart(cookie, message, model, priorTask)) {
                is StartOutcome.Streaming -> started.result
                is StartOutcome.Tasked -> {
                    if (!bridged) persistTask(account, started.taskId)
                    awaitReply(cookie, started.taskId, model, started.baseline, bridged)
                }
                is StartOutcome.Failed -> started.result
            }
        }

    /**
     * 工具桥接请求体：工具定义 + 裸 JSON 输出约定 + 扁平化历史。
     * 上游不套代码块围栏，指令必须明确要裸 JSON。
     */
    private fun bridgeText(body: JSONObject): String {
        val sb = StringBuilder()
        val tools = body.optJSONArray("tools")
        if (tools != null && tools.length() > 0) {
            val defs = JSONArray()
            for (i in 0 until tools.length()) {
                val t = tools.optJSONObject(i) ?: continue
                val f = t.optJSONObject("function") ?: t
                defs.put(JSONObject()
                    .put("name", f.optString("name"))
                    .put("description", f.optString("description"))
                    .put("parameters", f.optJSONObject("parameters") ?: JSONObject()))
            }
            sb.append("可用工具（JSON Schema）：").append(defs.toString()).append("\n\n")
            sb.append("需要调用工具时，只输出裸 JSON，不要代码块围栏，不要解释，不要自己执行工具：")
                .append("{\"tool_calls\":[{\"name\":\"工具名\",\"arguments\":{...}}]}\n")
                .append("不需要工具时正常回答。\n\n")
        }
        val arr = body.optJSONArray("messages")
        if (arr != null && arr.length() > 0) {
            sb.append("对话历史：\n")
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val role = m.optString("role")
                val text = contentToText(m.opt("content"))
                when (role) {
                    "system" -> if (text.isNotEmpty()) sb.append(text).append("\n\n")
                    "user" -> sb.append("user: ").append(text).append('\n')
                    "assistant" -> {
                        val calls = m.optJSONArray("tool_calls")
                        if (calls != null && calls.length() > 0) {
                            val out = JSONArray()
                            for (j in 0 until calls.length()) {
                                val c = calls.optJSONObject(j) ?: continue
                                val f = c.optJSONObject("function") ?: continue
                                out.put(JSONObject().put("name", f.optString("name"))
                                    .put("arguments", runCatching {
                                        JSONObject(f.optString("arguments"))
                                    }.getOrDefault(JSONObject())))
                            }
                            sb.append("assistant: ")
                                .append(JSONObject().put("tool_calls", out).toString()).append('\n')
                        }
                        if (text.isNotEmpty()) sb.append("assistant: ").append(text).append('\n')
                    }
                    "tool" -> sb.append("tool(").append(m.optString("name", "result"))
                        .append("): ").append(text).append('\n')
                }
            }
            sb.append("\n请继续。")
        }
        return sb.toString().trim()
    }

    /** 桥接模式下从正文抓 tool_calls JSON 转工具帧；抓不到或普通模式就交正文流。 */
    private fun finishReply(text: String, model: String, bridged: Boolean): ChatResult {
        if (!bridged) return ChatResult.Streaming(openAiStream(text, model), "text/event-stream")
        val m = Regex("\\{[\\s\\S]*\"tool_calls\"[\\s\\S]*\\}").find(text)
            ?: return ChatResult.Streaming(openAiStream(text, model), "text/event-stream")
        val obj = runCatching { JSONObject(m.value) }.getOrNull()
        val arr = obj?.optJSONArray("tool_calls")
            ?: return ChatResult.Streaming(openAiStream(text, model), "text/event-stream")
        val calls = JSONArray()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val name = c.optString("name")
            if (name.isEmpty()) continue
            calls.put(JSONObject()
                .put("id", "call_" + java.util.UUID.randomUUID().toString().replace("-", "").take(24))
                .put("type", "function")
                .put("function", JSONObject().put("name", name)
                    .put("arguments", (c.optJSONObject("arguments") ?: JSONObject()).toString())))
        }
        if (calls.length() == 0) {
            return ChatResult.Streaming(openAiStream(text, model), "text/event-stream")
        }
        return ChatResult.Streaming(toolCallStream(calls, model), "text/event-stream")
    }

    /** 工具调用帧的 OpenAI SSE 流，finish_reason=tool_calls。 */
    private fun toolCallStream(calls: JSONArray, model: String): ByteArrayInputStream {
        val id = "chatcmpl-meoo-" + System.currentTimeMillis()
        val created = System.currentTimeMillis() / 1000
        val sb = StringBuilder()
        fun frame(delta: JSONObject, finish: String?) {
            val choice = JSONObject().put("index", 0).put("delta", delta)
            if (finish != null) choice.put("finish_reason", finish)
            sb.append("data: ").append(JSONObject()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model)
                .put("choices", JSONArray().put(choice)).toString()).append("\n\n")
        }
        frame(JSONObject().put("role", "assistant"), null)
        val indexed = JSONArray()
        for (i in 0 until calls.length()) {
            val c = calls.getJSONObject(i)
            indexed.put(JSONObject()
                .put("index", i)
                .put("id", c.optString("id"))
                .put("type", "function")
                .put("function", c.optJSONObject("function") ?: JSONObject()))
        }
        frame(JSONObject().put("tool_calls", indexed), null)
        frame(JSONObject(), "tool_calls")
        sb.append("data: [DONE]\n\n")
        return ByteArrayInputStream(sb.toString().toByteArray(Charsets.UTF_8))
    }

    /** 会话 taskId 落账号 extra，下一轮续接上游上下文。 */
    private fun persistTask(account: Account, taskId: String) {
        if (taskId.isEmpty()) return
        runCatching {
            val extra = JSONObject(account.extra.toString()).put("meoo_task_id", taskId)
            com.ribbon.gateway.ui.adapter.UiBridge.pool.put(account.copy(extra = extra))
        }.onFailure { RLog.w("Meoo", "taskId 写回失败：" + it.message) }
    }

    /** 取最后一条 user 文本。 */
    private fun lastUserText(body: JSONObject): String {
        val arr = body.optJSONArray("messages") ?: return body.optString("message").trim()
        var text = ""
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            if (!m.optString("role").equals("user", ignoreCase = true)) continue
            text = contentToText(m.opt("content"))
        }
        return text.trim()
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

    /** 建任务的结果。baseline = 发请求前上游已有的消息数（多轮续接时跳过旧消息）。 */
    private sealed interface StartOutcome {
        class Streaming(val result: ChatResult) : StartOutcome
        class Tasked(val taskId: String, val baseline: Int) : StartOutcome
        class Failed(val result: ChatResult) : StartOutcome
    }

    /** POST `/api/assistant/start` 建任务；带旧 taskId 续接上游会话上下文。 */
    private fun postStart(cookie: String, message: String, model: String, priorTask: String): StartOutcome {
        // 续接时先取旧消息数作基线，轮询只消费新增消息
        var baseline = 0
        if (priorTask.isNotEmpty()) {
            val old = fetchMessages(cookie, priorTask)
            baseline = old?.optJSONObject("data")?.optJSONArray("messages")?.length() ?: 0
        }
        val startBody = JSONObject().put("message", message).put("model", model)
        if (priorTask.isNotEmpty()) startBody.put("taskId", priorTask)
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
            if (taskId.isNotEmpty()) return StartOutcome.Tasked(taskId, baseline)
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

    /**
     * 轮询 messages 消费本轮新增消息：上游 agent 在一次任务内自主循环工具调用，
     * 客户端只读不写。跳过 baseline 之前的旧消息；把本轮 assistant 正文与
     * 未配对结果的 tool_calls 依次输出。最后一条 assistant 无 tool_calls 即本轮结束。
     */
    private suspend fun awaitReply(
        cookie: String, taskId: String, model: String, baseline: Int, bridged: Boolean = false,
    ): ChatResult {
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        var consumed = baseline
        val pending = StringBuilder()
        while (System.currentTimeMillis() < deadline) {
            val root = fetchMessages(cookie, taskId)
            if (root != null) {
                if (isNeedLogin(root)) {
                    return ChatResult.Failed(401, ErrorKind.AuthInvalid, "登录态已失效，请重新登录")
                }
                val msgs = root.optJSONObject("data")?.optJSONArray("messages")
                if (msgs != null && msgs.length() > consumed) {
                    // 收集本轮已完成的 tool_call_id（tool 结果消息配对）
                    val answered = HashSet<String>()
                    for (i in baseline until msgs.length()) {
                        val m = msgs.optJSONObject(i) ?: continue
                        if (m.optString("role").equals("tool", ignoreCase = true)) {
                            m.optString("tool_call_id").takeIf { it.isNotEmpty() }
                                ?.let { answered.add(it) }
                        }
                    }
                    var lastAssistantDone = false
                    for (i in consumed until msgs.length()) {
                        val m = msgs.optJSONObject(i) ?: continue
                        if (!m.optString("role").equals("assistant", ignoreCase = true)) continue
                        val status = m.optString("status")
                        if (status.isNotEmpty() && status != "complete") continue
                        consumed = i + 1
                        val content = m.optString("content")
                        if (content.isNotEmpty()) {
                            if (pending.isNotEmpty()) pending.append("\n\n")
                            pending.append(content)
                        }
                        val calls = m.optJSONArray("tool_calls")
                        val unanswered = JSONArray()
                        if (calls != null) {
                            for (j in 0 until calls.length()) {
                                val c = calls.optJSONObject(j) ?: continue
                                if (c.optString("id") !in answered) unanswered.put(c)
                            }
                        }
                        if (unanswered.length() > 0) {
                            // 工具还在跑：等下一轮配对，不提前交卷
                            lastAssistantDone = false
                        } else {
                            lastAssistantDone = true
                        }
                    }
                    if (lastAssistantDone && pending.isNotEmpty()) {
                        return finishReply(pending.toString(), model, bridged)
                    }
                }
            }
            kotlinx.coroutines.delay(POLL_INTERVAL_MS)
        }
        if (pending.isNotEmpty()) {
            return finishReply(pending.toString(), model, bridged)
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
                        // 上游内置工具由 agent 自主调用，不接受客户端自定义 tools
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
