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
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.UUID

/**
 * ZCode（智谱）。
 *
 * ## 端点（对照 pack.js 的 zcode-login.ts / zcode-upstream.ts / zcode-adapter.ts）
 * | 用途 | 方法 | URL |
 * |---|---|---|
 * | 登录初始化 | POST | `zcode.z.ai/api/v1/oauth/cli/init` |
 * | 登录轮询 | GET | `zcode.z.ai/api/v1/oauth/cli/poll/{flow_id}` |
 * | 对话 | POST | `zcode.z.ai/api/v1/zcode-plan/anthropic/v1/messages` |
 * | 额度 | GET | `zcode.z.ai/api/v1/zcode-plan/billing/balance` |
 * | 模型列表 | GET | `zcode.z.ai/api/v1/client/configs` |
 *
 * ## 关键约束
 * 1. 对话是 **Anthropic Messages 协议**，不是 OpenAI：请求体要转，响应流要转回 OpenAI chunk
 * 2. 鉴权 Bearer 用 `zcode_jwt`（登录轮询下发），有效期取 JWT 的 exp
 * 3. 每请求必带 `X-Device-Mid`，缺了上游回 HTTP 400 code 3001
 * 4. 没有本机服务：上游就是 zcode.z.ai 公网域名，不存在 127.0.0.1 端口
 */
object ZCodeChannel :
    Channel,
    ChatChannel,
    CredentialChannel,
    ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        // 领取免费额度（billing/claim）要阿里云 captcha，Android 端产不出 param，故不接签到。
        checkin = null,
        // 上游不发 refresh_token 续期接口，到期只能重新登录。
        refresh = null,
        supportsCredits = true,
        supportsModelList = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
        creditUnit = "tokens",
        // 上游按模型限流（code 3009），同渠道同模型必须串行发车
        serializeUpstream = true,
    )

    override val id = "zcode"
    override val displayName = "ZCode"
    override val vendor = "智谱"
    override val brandColor = 0xFF3B6EF6
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "GLM-5.3-Flash"

    /** 上游主域名：登录、对话、额度、模型列表都在这。 */
    private const val ORIGIN = "https://zcode.z.ai"

    /** 对话地址（start-plan 通道）。 */
    private const val EP_CHAT = "/api/v1/zcode-plan/anthropic/v1/messages"

    /** 对话地址（coding-plan 通道，域名也不同）。 */
    private const val CODING_PLAN_HOST = "https://api.z.ai"

    private const val EP_CODING_PLAN_CHAT = "/api/anthropic/v1/messages"

    private const val EP_BALANCE = "/api/v1/zcode-plan/billing/balance"

    private const val EP_CONFIGS = "/api/v1/client/configs"

    private const val EP_LOGIN_INIT = "/api/v1/oauth/cli/init"

    private const val EP_LOGIN_POLL = "/api/v1/oauth/cli/poll"

    /** 客户端版本。进 UA 与 X-ZCode-App-Version。 */
    private const val APP_VERSION = "3.14.3"

    private const val UA = "ZCode/$APP_VERSION"

    private const val PLATFORM = "win32"

    private const val OS_CATEGORY = "windows"

    private const val CLIENT_LANGUAGE = "zh-CN"

    private const val CLIENT_TIMEZONE = "Asia/Shanghai"

    /** 登录用的第三方 provider。 */
    private const val LOGIN_PROVIDER = "bigmodel"

    /** 支持的思考档位，顺序即上游 reasoning.levels。 */
    private val REASONING_LEVELS: List<String> = listOf("low", "high", "max")

    /** 授权流程的整体等待上限。 */
    private const val LOGIN_TIMEOUT_MS = 300_000L

    /** coding-plan 通道支持的模型。 */
    private val CODING_PLAN_MODELS = setOf("glm-5.3", "glm-5.3-flash")

    /** 上游风控拦截码（unusual activity）。 */
    private const val CODE_UNUSUAL_ACTIVITY = 3012

    /** 上游 captcha 校验失败码。 */
    private const val CODE_CAPTCHA_FAILED = 3007

    /** 上游并发限流码。 */
    private const val CODE_CONCURRENCY_LIMIT = 3009

    /** 凭据失效码。 */
    private const val CODE_AUTH_INVALID = 1002

    private const val JSON_TYPE = "application/json"

    // ── 凭据字段 ────────────────────────────────────────────────────

    /** 主凭据：登录下发的 zcode_jwt。 */
    private fun tokenOf(account: Account): String = account.accessToken.trim()

    /** coding-plan 通道自己的 key，登录成功后落到 extra。 */
    private fun codingPlanKeyOf(account: Account): String {
        val e = account.extra
        return e.optString("coding_plan_key_zai")
            .ifEmpty { e.optString("coding_plan_key_bigmodel") }
            .trim()
    }

    /**
     * 设备标识。
     *
     * 登录时自己生成一份写进 extra 并长期复用；老账号没有时按 uid 派生，
     * 保证每次请求都一样（上游只要求稳定，不校验具体值）。
     */
    private fun deviceMidOf(account: Account): String {
        val saved = account.extra.optString("device_mid").trim()
        if (saved.isNotEmpty()) return saved
        val seed = account.uid.ifEmpty { account.accessToken }
        return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
    }

    /** 本次请求走哪个通道：模型在 coding-plan 白名单且手上有 key 才切。 */
    private fun planOf(account: Account, model: String): String {
        val key = model.trim().lowercase()
        if (key in CODING_PLAN_MODELS && codingPlanKeyOf(account).isNotEmpty()) return "coding-plan"
        return "start-plan"
    }

    /** 请求头。coding-plan 通道不发 HTTP-Referer。 */
    private fun headers(
        account: Account,
        auth: String,
        plan: String,
        accept: String,
    ): Map<String, String> = buildMap {
        put("Content-Type", JSON_TYPE)
        put("Accept", accept)
        put("User-Agent", UA)
        put("X-ZCode-App-Version", APP_VERSION)
        put("X-Release-Channel", "stable")
        put("X-Client-Language", CLIENT_LANGUAGE)
        put("X-Client-Timezone", CLIENT_TIMEZONE)
        put("X-Device-Mid", deviceMidOf(account))
        put("X-Platform", PLATFORM)
        put("X-Os-Category", OS_CATEGORY)
        put("anthropic-version", "2023-06-01")
        // coding-plan 通道不带 Referer（参考 buildChannelRequest）。
        if (plan != "coding-plan") put("HTTP-Referer", ORIGIN)
        if (auth.isNotEmpty()) put("Authorization", "Bearer $auth")
    }

    // ── 对话 ────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val jwt = tokenOf(account)
            if (jwt.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.AuthInvalid,
                    message = "ZCode 账号没有登录态，请重新登录",
                )
            }
            val model = body.optString("model").ifEmpty { defaultModel }
            val plan = planOf(account, model)
            val auth = if (plan == "coding-plan") codingPlanKeyOf(account) else jwt
            val url = if (plan == "coding-plan") {
                CODING_PLAN_HOST + EP_CODING_PLAN_CHAT
            } else {
                ORIGIN + EP_CHAT
            }
            val wire = buildBody(body, model)

            val req = try {
                Request.Builder()
                    .url(url)
                    .headers(headers(account, auth, plan, "text/event-stream").toHeaders())
                    .post(wire.toString().toByteArray(Charsets.UTF_8)
                        .toRequestBody(JSON_TYPE.toMediaType()))
                    .build()
            } catch (e: Throwable) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = "请求构造失败：" + (e.message ?: e.javaClass.simpleName),
                )
            }

            val resp = try {
                Http.client.newCall(req).execute()
            } catch (e: Exception) {
                RLog.e("ZCode", "请求失败", e)
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = e.message ?: "网络错误",
                )
            }

            if (!resp.isSuccessful) {
                val text = resp.body?.string().orEmpty()
                resp.close()
                return@withContext ChatResult.Failed(
                    code = resp.code,
                    kind = classify(resp.code, text),
                    message = describe(resp.code, text),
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
                stream = toOpenAiStream(respBody.byteStream(), model),
                contentType = "text/event-stream",
                headers = resp.headers.toMap(),
            )
        }
    }

    /** 错误分类：先看上游业务码，认不出再交给统一分类器。 */
    private fun classify(code: Int, body: String): ErrorKind {
        val biz = runCatching { JSONObject(body).optInt("code", -1) }.getOrDefault(-1)
        return when (biz) {
            CODE_UNUSUAL_ACTIVITY -> ErrorKind.PolicyBlocked
            CODE_CAPTCHA_FAILED, CODE_CONCURRENCY_LIMIT -> ErrorKind.RateLimited
            CODE_AUTH_INVALID -> ErrorKind.AuthInvalid
            1005, 1113 -> ErrorKind.Quota
            else -> ErrorClassifier.classify(code, body)
        }
    }

    /** 错误文案：业务码翻译成人话，其余带上 HTTP 状态与原文。 */
    private fun describe(code: Int, body: String): String {
        val biz = runCatching { JSONObject(body).optInt("code", -1) }.getOrDefault(-1)
        val msg = runCatching {
            JSONObject(body).optString("msg").ifEmpty { JSONObject(body).optString("message") }
        }.getOrDefault("")
        val suffix = msg.ifEmpty { body.trim().take(200) }
        return when (biz) {
            CODE_UNUSUAL_ACTIVITY ->
                "上游风控拦截（3012 unusual activity），有账号冷却惩罚，请勿连续重试。原始响应：$suffix"
            CODE_CAPTCHA_FAILED ->
                "上游要求阿里云 captcha 校验（3007），本渠道暂不支持，请稍后重试。原始响应：$suffix"
            CODE_CONCURRENCY_LIMIT ->
                "上游并发限流（3009 model concurrency limit exceeded），请稍后重试。原始响应：$suffix"
            1005 -> "额度用尽（1005 exceed quota limit）。原始响应：$suffix"
            1113 -> "余额不足（1113）。原始响应：$suffix"
            CODE_AUTH_INVALID -> "凭据失效（1002），请重新登录。原始响应：$suffix"
            else -> if (code > 0) "HTTP $code：$suffix" else suffix
        }
    }

    // ── 请求体：OpenAI → Anthropic Messages ─────────────────────────

    /** OpenAI 请求体转成 Anthropic Messages 请求体。 */
    private fun buildBody(body: JSONObject, model: String): JSONObject {
        val out = JSONObject()
        out.put("model", model)
        out.put("stream", true)
        out.put("max_tokens", maxTokensOf(body))

        val temp = body.optDouble("temperature", -1.0)
        if (temp >= 0) out.put("temperature", temp)
        val topP = body.optDouble("top_p", -1.0)
        if (topP >= 0) out.put("top_p", topP)

        stopSequencesOf(body)?.let { if (it.length() > 0) out.put("stop_sequences", it) }

        val split = splitMessages(body)
        if (split.first.length() > 0) out.put("system", split.first)
        out.put("messages", split.second)

        val tools = toolsOf(body)
        if (tools.length() > 0) out.put("tools", tools)

        effortOf(body)?.let { out.put("output_config", JSONObject().put("effort", it)) }
        return out
    }

    /** 输出上限，缺省 8192（与上游适配器一致）。 */
    private fun maxTokensOf(body: JSONObject): Int {
        val a = body.optInt("max_completion_tokens", 0)
        if (a > 0) return a
        val b = body.optInt("max_tokens", 0)
        return if (b > 0) b else 8192
    }

    /** stop 归一成数组（上游只收 stop_sequences）。 */
    private fun stopSequencesOf(body: JSONObject): JSONArray? {
        val raw = body.opt("stop") ?: return null
        val arr = JSONArray()
        when (raw) {
            is String -> if (raw.isNotEmpty()) arr.put(raw)
            is JSONArray -> for (i in 0 until raw.length()) {
                val s = raw.optString(i)
                if (s.isNotEmpty()) arr.put(s)
            }
            else -> return null
        }
        return arr
    }

    /** 思考档位，不在支持列表里就不下发。 */
    private fun effortOf(body: JSONObject): String? {
        val raw = body.optString("reasoning_effort")
            .ifEmpty { body.optJSONObject("reasoning")?.optString("effort").orEmpty() }
            .trim()
        if (raw.isEmpty()) return null
        return if (REASONING_LEVELS.contains(raw)) raw else null
    }

    /** 拆出 system 块数组与 messages 数组。 */
    private fun splitMessages(body: JSONObject): Pair<JSONArray, JSONArray> {
        val system = JSONArray()
        val messages = JSONArray()

        val topSystem = body.optString("system")
        if (topSystem.isNotEmpty()) {
            system.put(JSONObject().put("type", "text").put("text", topSystem))
        }

        val src = body.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until src.length()) {
            val m = src.optJSONObject(i) ?: continue
            val role = m.optString("role").ifEmpty { "user" }

            if (role == "system" || role == "developer") {
                val text = contentText(m.opt("content"))
                if (text.isNotEmpty()) {
                    system.put(JSONObject().put("type", "text").put("text", text))
                }
                continue
            }

            if (role == "tool") {
                val callId = m.optString("tool_call_id").ifEmpty { m.optString("toolCallId") }
                if (callId.isEmpty()) continue
                val result = JSONObject()
                    .put("type", "tool_result")
                    .put("tool_use_id", callId)
                    .put("content", contentText(m.opt("content")))
                pushToolResult(messages, result)
                continue
            }

            if (role == "assistant") {
                val blocks = JSONArray()
                val text = contentText(m.opt("content"))
                if (text.isNotEmpty()) {
                    blocks.put(JSONObject().put("type", "text").put("text", text))
                }
                val calls = m.optJSONArray("tool_calls") ?: m.optJSONArray("toolCalls")
                if (calls != null) {
                    for (k in 0 until calls.length()) {
                        val c = calls.optJSONObject(k) ?: continue
                        val fn = c.optJSONObject("function")
                        val name = fn?.optString("name").orEmpty().ifEmpty { c.optString("name") }
                        if (name.isEmpty()) continue
                        val argsRaw = fn?.opt("arguments") ?: c.opt("arguments")
                        blocks.put(JSONObject()
                            .put("type", "tool_use")
                            .put("id", c.optString("id").ifEmpty { "call_${i}_$k" })
                            .put("name", name)
                            .put("input", parseArgs(argsRaw)))
                    }
                }
                if (blocks.length() == 0) continue
                messages.put(JSONObject().put("role", "assistant").put("content", blocks))
                continue
            }

            val content = m.opt("content")
            if (content is String) {
                if (content.isNotEmpty()) messages.put(JSONObject().put("role", "user").put("content", content))
                continue
            }
            val blocks = userBlocks(content)
            if (blocks.length() == 0) continue
            messages.put(JSONObject().put("role", "user").put("content", blocks))
        }

        markSystemCache(system)
        return system to messages
    }

    /** tool_result 并入上一条 user 消息，否则新建一条。 */
    private fun pushToolResult(messages: JSONArray, block: JSONObject) {
        val last = if (messages.length() > 0) messages.optJSONObject(messages.length() - 1) else null
        val lastContent = last?.opt("content")
        if (last != null && last.optString("role") == "user" && lastContent is JSONArray) {
            lastContent.put(block)
            return
        }
        messages.put(JSONObject().put("role", "user").put("content", JSONArray().put(block)))
    }

    /** user 消息内容块：文本 + data URL 图片。 */
    private fun userBlocks(content: Any?): JSONArray {
        val blocks = JSONArray()
        if (content !is JSONArray) {
            val text = contentText(content)
            if (text.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", text))
            return blocks
        }
        for (i in 0 until content.length()) {
            val b = content.optJSONObject(i) ?: continue
            when (b.optString("type")) {
                "text", "input_text" -> {
                    val text = b.optString("text")
                    if (text.isNotEmpty()) blocks.put(JSONObject().put("type", "text").put("text", text))
                }
                "image_url", "image", "input_image" -> imageBlockOf(b)?.let { blocks.put(it) }
            }
        }
        return blocks
    }

    /** data URL 转 Anthropic base64 图片块。 */
    private fun imageBlockOf(block: JSONObject): JSONObject? {
        val raw = block.opt("image_url") ?: block.opt("image")
        val url = when (raw) {
            is String -> raw
            is JSONObject -> raw.optString("url")
            else -> ""
        }
        if (url.isEmpty()) return null
        val idx = url.indexOf(";base64,")
        if (!url.startsWith("data:") || idx < 0) return null
        val mediaType = url.substring(5, idx).ifEmpty { "image/jpeg" }
        val data = url.substring(idx + 8)
        if (data.isEmpty()) return null
        return JSONObject()
            .put("type", "image")
            .put("source", JSONObject()
                .put("type", "base64")
                .put("media_type", if (mediaType == "image/*") "image/jpeg" else mediaType)
                .put("data", data))
    }

    /** tool_calls 的 arguments 归一成对象。 */
    private fun parseArgs(raw: Any?): JSONObject = when (raw) {
        null -> JSONObject()
        is JSONObject -> raw
        is String -> runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        else -> JSONObject()
    }

    /** system 最后一块打 cache_control。 */
    private fun markSystemCache(system: JSONArray) {
        if (system.length() == 0) return
        val last = system.optJSONObject(system.length() - 1) ?: return
        last.put("cache_control", JSONObject().put("type", "ephemeral"))
    }

    /** OpenAI tools → Anthropic tools，最后一条打 cache_control。 */
    private fun toolsOf(body: JSONObject): JSONArray {
        val choice = body.optString("tool_choice").ifEmpty { body.optString("toolChoice") }
        if (choice == "none") return JSONArray()
        val raw = body.optJSONArray("tools") ?: return JSONArray()
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val t = raw.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function")
            val name = fn?.optString("name").orEmpty().ifEmpty { t.optString("name") }.trim()
            if (name.isEmpty()) continue
            val item = JSONObject()
                .put("name", name)
                .put("input_schema", schemaOf(fn?.opt("parameters") ?: t.opt("parameters")))
            val desc = fn?.optString("description").orEmpty().ifEmpty { t.optString("description") }
            if (desc.isNotEmpty()) item.put("description", desc)
            out.put(item)
        }
        if (out.length() > 0) {
            out.optJSONObject(out.length() - 1)
                ?.put("cache_control", JSONObject().put("type", "ephemeral"))
        }
        return out
    }

    /** 参数结构补全 type / properties。 */
    private fun schemaOf(raw: Any?): JSONObject {
        val o = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        } ?: return JSONObject().put("type", "object").put("properties", JSONObject())
        if (!o.has("type")) o.put("type", "object")
        if (!o.has("properties")) o.put("properties", JSONObject())
        return o
    }

    /** content 归一成纯文本。 */
    private fun contentText(c: Any?): String = when (c) {
        null -> ""
        is String -> c
        is JSONArray -> {
            val sb = StringBuilder()
            for (i in 0 until c.length()) {
                val b = c.optJSONObject(i)
                if (b == null) {
                    sb.append(c.optString(i))
                    continue
                }
                val t = b.optString("text")
                if (t.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append("\n")
                    sb.append(t)
                }
            }
            sb.toString()
        }
        is JSONObject -> c.optString("text").ifEmpty { c.optString("content") }
        else -> c.toString()
    }

    // ── 响应流：Anthropic SSE → OpenAI chunk ────────────────────────

    /**
     * 把上游 Anthropic 事件流实时转成 OpenAI chunk。
     *
     * 边收边转（管道 + 后台线程），不缓存整条回复。
     */
    private fun toOpenAiStream(up: InputStream, model: String): InputStream {
        val reader = PipedInputStream(16 * 1024)
        val writer = PipedOutputStream(reader)
        Thread {
            val id = "chatcmpl-zcode-" + TimeSource.millis()
            val created = TimeSource.millis() / 1000
            var finishReason = "stop"
            var usage: JSONObject? = null
            var sawContent = false
            val toolIndexByBlock = HashMap<Int, Int>()

            fun emit(chunk: JSONObject) {
                writer.write("data: $chunk\n\n".toByteArray(Charsets.UTF_8))
                writer.flush()
            }

            fun emitDelta(delta: JSONObject) {
                val chunk = JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", model)
                    .put("choices", JSONArray().put(JSONObject()
                        .put("index", 0)
                        .put("delta", delta)
                        .put("finish_reason", JSONObject.NULL)))
                emit(chunk)
                if (delta.length() > 0) sawContent = true
            }

            try {
                for (event in SseParser().parse(up)) {
                    if (event.isEmpty) continue
                    val o = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
                    val type = o.optString("type").ifEmpty { event.type }
                    when (type) {
                        "error" -> {
                            val err = o.optJSONObject("error")
                            val msg = err?.optString("message").orEmpty().ifEmpty { event.data.take(300) }
                            emit(JSONObject().put("error", JSONObject()
                                .put("message", msg)
                                .put("type", err?.optString("type").orEmpty().ifEmpty { "upstream_error" })))
                            break
                        }

                        "content_block_start" -> {
                            val blockIndex = o.optInt("index", 0)
                            val block = o.optJSONObject("content_block") ?: continue
                            if (block.optString("type") == "tool_use") {
                                val toolIndex = toolIndexByBlock.size
                                toolIndexByBlock[blockIndex] = toolIndex
                                emitDelta(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                                    .put("index", toolIndex)
                                    .put("id", block.optString("id").ifEmpty { "call_$blockIndex" })
                                    .put("type", "function")
                                    .put("function", JSONObject()
                                        .put("name", block.optString("name"))
                                        .put("arguments", "")))))
                            }
                        }

                        "content_block_delta" -> {
                            val blockIndex = o.optInt("index", 0)
                            val delta = o.optJSONObject("delta") ?: continue
                            when (delta.optString("type")) {
                                "text_delta" -> {
                                    val t = delta.optString("text")
                                    if (t.isNotEmpty()) emitDelta(JSONObject().put("content", t))
                                }
                                "thinking_delta" -> {
                                    val t = delta.optString("thinking")
                                    if (t.isNotEmpty()) emitDelta(JSONObject().put("reasoning_content", t))
                                }
                                "input_json_delta" -> {
                                    val partial = delta.optString("partial_json")
                                    if (partial.isNotEmpty()) {
                                        emitDelta(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                                            .put("index", toolIndexByBlock[blockIndex] ?: 0)
                                            .put("function", JSONObject().put("arguments", partial)))))
                                    }
                                }
                            }
                        }

                        "message_start" -> {
                            o.optJSONObject("message")?.optJSONObject("usage")?.let { usage = it }
                        }

                        "message_delta" -> {
                            o.optJSONObject("usage")?.let { usage = it }
                            val stop = o.optJSONObject("delta")?.optString("stop_reason").orEmpty()
                            if (stop.isNotEmpty()) {
                                finishReason = when (stop) {
                                    "max_tokens" -> "length"
                                    "tool_use" -> "tool_calls"
                                    else -> "stop"
                                }
                            }
                        }
                    }
                }

                usage?.let { u ->
                    val input = u.optInt("input_tokens", 0)
                    val output = u.optInt("output_tokens", 0)
                    emit(JSONObject()
                        .put("id", id)
                        .put("object", "chat.completion.chunk")
                        .put("created", created)
                        .put("model", model)
                        .put("choices", JSONArray())
                        .put("usage", JSONObject()
                            .put("prompt_tokens", input)
                            .put("completion_tokens", output)
                            .put("total_tokens", input + output)))
                }

                if (!sawContent && finishReason == "stop") {
                    RLog.w("ZCode", "上游返回了空响应")
                }

                val tail = JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", model)
                    .put("choices", JSONArray().put(JSONObject()
                        .put("index", 0)
                        .put("delta", JSONObject())
                        .put("finish_reason", finishReason)))
                emit(tail)
                writer.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                writer.flush()
            } catch (e: Exception) {
                RLog.w("ZCode", "转换上游流中断：" + (e.message ?: e.javaClass.simpleName))
            } finally {
                runCatching { writer.close() }
                runCatching { up.close() }
            }
        }.apply {
            isDaemon = true
            name = "zcode-sse"
        }.start()
        return reader
    }

    // ── 额度 ────────────────────────────────────────────────────────

    /** 余额：GET billing/balance，按 balances[] 汇总可用量与分项。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val jwt = tokenOf(account)
        if (jwt.isEmpty()) return@withContext null

        val req = Request.Builder()
            .url(ORIGIN + EP_BALANCE)
            .headers(headers(account, jwt, "start-plan", "application/json").toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull()
            ?: return@withContext null
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            RLog.w("ZCode", "额度查询失败 HTTP $code：${text.take(150)}")
            return@withContext null
        }
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: return@withContext null

        // 企业账号的 balances 恒为空，返回 null 以免被当成额度用尽。
        if (data.optString("displayMode") == "enterprise") return@withContext null

        val arr = data.optJSONArray("balances") ?: return@withContext null
        val packages = mutableListOf<CreditPackage>()
        var remaining = 0.0
        var unit = "tokens"
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val avail = b.optDouble("available_units", Double.NaN)
                .let { if (it.isNaN()) b.optDouble("remaining_units", 0.0) else it }
            val sum = b.optDouble("total_units", 0.0)
            val used = b.optDouble("used_units", 0.0)
            remaining += avail
            b.optString("unit_type").takeIf { it.isNotEmpty() }?.let { unit = it }
            packages.add(CreditPackage(
                name = b.optString("show_name").ifEmpty { b.optString("plan_id") }.ifEmpty { "额度包" },
                remaining = avail,
                total = sum,
                used = used,
                unit = b.optString("unit_type").ifEmpty { unit },
            ))
        }
        if (packages.isEmpty()) return@withContext null
        Credits(total = remaining, unit = unit, packages = packages)
    }

    /** 签到：上游是「领取免费额度计划」，需要阿里云 captcha 头，本端产不出，故不提供。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 模型列表：GET client/configs 的 data.builtinModels。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val jwt = tokenOf(account)
        if (jwt.isEmpty()) return@withContext emptyList()
        val url = ORIGIN + EP_CONFIGS +
            "?app_version=" + java.net.URLEncoder.encode(APP_VERSION, "UTF-8") +
            "&platform=unknown"
        val req = Request.Builder()
            .url(url)
            .headers(headers(account, jwt, "start-plan", "application/json").toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull()
            ?: return@withContext emptyList()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) return@withContext emptyList()
        val raw = runCatching { JSONObject(text).optJSONObject("data")?.opt("builtinModels") }
            .getOrNull() ?: return@withContext emptyList()

        val ids = mutableListOf<String>()
        val entries: List<Any?> = when (raw) {
            is JSONArray -> (0 until raw.length()).map { raw.opt(it) }
            is JSONObject -> raw.keys().asSequence().map { raw.opt(it) }.toList()
            else -> emptyList()
        }
        for (item in entries) {
            val o = item as? JSONObject ?: continue
            val modelId = o.optString("modelId").ifEmpty { o.optString("id") }
            if (modelId.isNotEmpty()) ids.add(modelId)
        }
        ids
    }

    // ── 登录：CLI 授权流（init → 浏览器授权 → poll） ────────────────

    /** 一次进行中的授权。 */
    private data class PendingFlow(
        val flowId: String,
        val flowSecret: String,
        val deadlineMs: Long,
        val intervalSec: Int,
    )

    @Volatile
    private var pending: PendingFlow? = null

    /** 轮询结果。 */
    private sealed interface PollResult {
        data object Pending : PollResult
        data class Ready(val account: Account) : PollResult
        data class Fail(val message: String) : PollResult
    }

    /** 登录头：Bearer 是自己生成的 flow secret，不是用户凭据。 */
    private fun loginHeaders(flowSecret: String): Map<String, String> = mapOf(
        "Content-Type" to JSON_TYPE,
        "Authorization" to "Bearer $flowSecret",
        "User-Agent" to UA,
        "HTTP-Referer" to ORIGIN,
        "X-ZCode-App-Version" to APP_VERSION,
        "X-Platform" to PLATFORM,
    )

    /** 授权入口：POST oauth/cli/init，拿到 flow_id 与授权页地址。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val flowSecret = randomHex(64)
        val body = JSONObject().put("provider", LOGIN_PROVIDER).toString()
        val req = Request.Builder()
            .url(ORIGIN + EP_LOGIN_INIT)
            .headers(loginHeaders(flowSecret).toHeaders())
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody(JSON_TYPE.toMediaType()))
            .build()

        val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse { e ->
            throw IllegalStateException("连不上 ZCode 授权服务：" + (e.message ?: e.javaClass.simpleName))
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            throw IllegalStateException("授权初始化失败（HTTP $code）：" + text.take(200))
        }
        val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            ?: throw IllegalStateException("授权初始化响应缺 data：" + text.take(200))

        val flowId = data.optString("flow_id")
        val authorizeUrl = data.optString("authorize_url")
        if (flowId.isEmpty()) {
            throw IllegalStateException("授权初始化响应缺 flow_id：" +
                data.optString("msg").ifEmpty { text.take(160) })
        }
        if (!authorizeUrl.startsWith("https://")) {
            throw IllegalStateException("授权初始化响应缺合法的 authorize_url")
        }

        val serverDeadline = data.optLong("expires_at", 0L)
            .takeIf { it > 0 }
            ?.times(1000)
            ?.minus(1000)
            ?: Long.MAX_VALUE
        val interval = data.optInt("poll_interval_sec", 2).coerceAtLeast(1)
        pending = PendingFlow(
            flowId = flowId,
            flowSecret = flowSecret,
            deadlineMs = minOf(TimeSource.millis() + LOGIN_TIMEOUT_MS, serverDeadline),
            intervalSec = interval,
        )
        RLog.i("ZCode", "授权流程已建：flow $flowId，间隔 ${interval}s")

        OAuthStart(authUrl = authorizeUrl, callbackPrefix = "", waitForCallback = false)
    }

    /** 等用户授权完成，轮询到凭据就返回账号。 */
    override suspend fun complete(payload: String?): Account? {
        val flow = pending ?: throw IllegalStateException("授权流程未启动，请重新发起登录")
        while (TimeSource.millis() < flow.deadlineMs) {
            when (val r = pollOnce(flow)) {
                is PollResult.Ready -> {
                    pending = null
                    return r.account
                }
                is PollResult.Fail -> throw IllegalStateException(r.message)
                is PollResult.Pending -> Unit
            }
            delay(flow.intervalSec * 1000L)
        }
        throw IllegalStateException("授权超时，请重新发起登录")
    }

    /** 轮询一次。 */
    private suspend fun pollOnce(flow: PendingFlow): PollResult = withContext(Dispatchers.IO) {
        val url = ORIGIN + EP_LOGIN_POLL + "/" +
            java.net.URLEncoder.encode(flow.flowId, "UTF-8")
        val req = Request.Builder()
            .url(url)
            .headers(loginHeaders(flow.flowSecret).toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }
            .getOrElse { return@withContext PollResult.Pending }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        if (code in 400..499 && code != 408 && code != 429) {
            return@withContext PollResult.Fail("轮询被拒（HTTP $code）：" + text.take(200))
        }
        if (code !in 200..299) return@withContext PollResult.Pending

        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return@withContext PollResult.Pending
        if (root.optInt("code", -1) != 0) return@withContext PollResult.Pending
        val data = root.optJSONObject("data") ?: return@withContext PollResult.Pending

        when (data.optString("status")) {
            "pending" -> return@withContext PollResult.Pending
            "failed" -> return@withContext PollResult.Fail("用户拒绝了授权或授权失败")
            "ready" -> Unit
            else -> {
                val s = data.optString("status")
                if (s.isEmpty()) return@withContext PollResult.Pending
                return@withContext PollResult.Fail("轮询响应状态无法识别：$s")
            }
        }

        val jwt = data.optString("token")
        val user = data.optJSONObject("user")
        val userId = user?.optString("user_id").orEmpty().ifEmpty { user?.optString("id").orEmpty() }
        val bigmodel = data.optJSONObject("bigmodel")
        val zai = data.optJSONObject("zai")
        val bigmodelToken = accessTokenOf(bigmodel)
        val zaiToken = accessTokenOf(zai)

        if (jwt.isEmpty() || userId.isEmpty()) {
            return@withContext PollResult.Fail("轮询响应缺关键字段（token / user_id）")
        }
        if (bigmodelToken.isEmpty() && zaiToken.isEmpty()) {
            return@withContext PollResult.Fail("轮询响应缺第三方 access_token（zai 与 bigmodel 均为空）")
        }

        val nick = user?.optString("name").orEmpty()
            .ifEmpty { user?.optString("email").orEmpty() }
            .ifEmpty { userId }
        val refresh = bigmodel?.optString("refresh_token").orEmpty()
            .ifEmpty { bigmodel?.optString("refreshToken").orEmpty() }
            .ifEmpty { zai?.optString("refresh_token").orEmpty() }
            .ifEmpty { zai?.optString("refreshToken").orEmpty() }

        val extra = JSONObject()
            .put("device_mid", UUID.randomUUID().toString())
            .put("user_id", userId)
            .put("app_version", APP_VERSION)
            .put("login_via", "oauth")
        if (bigmodelToken.isNotEmpty()) {
            extra.put("bigmodel_access_token", bigmodelToken).put("zai_access_token", zaiToken)
        } else {
            extra.put("zai_access_token", zaiToken)
        }

        val account = Account(
            uid = userId,
            provider = id,
            nickname = nick,
            accessToken = jwt,
            refreshToken = refresh,
            expiresAtMs = jwtExpMs(jwt),
            issuedAtMs = TimeSource.millis(),
            extra = extra,
        )
        // coding-plan key 不是登录下发的，用 OAuth token 现换；换不到只影响
        // coding-plan 通道，start-plan 照常可用，所以失败不牵连登录。
        runCatching { resolveCodingPlanKey(account) }
            .onSuccess { key ->
                if (key.isNotEmpty()) {
                    val field = if (zaiToken.isNotEmpty()) "coding_plan_key_zai"
                        else "coding_plan_key_bigmodel"
                    extra.put(field, key)
                }
            }
            .onFailure { RLog.w("ZCode", "coding-plan key 换取异常：${it.message}") }
        PollResult.Ready(account)
    }

    /**
     * 用登录拿到的第三方 OAuth token 换 coding-plan API key。
     * 流程：客户信息选默认机构/项目 → 列 api_keys 找 zcode-api-key → copy 取 secret。
     * 返回 "apiKey.secret"；任何一步缺料返回空串。
     */
    private fun resolveCodingPlanKey(account: Account): String {
        val e = account.extra
        val token = e.optString("zai_access_token").ifEmpty { e.optString("bigmodel_access_token") }
        if (token.isEmpty()) return ""
        val headers = mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to JSON_TYPE,
            "User-Agent" to UA,
            "X-Platform" to PLATFORM,
            "X-Device-Mid" to deviceMidOf(account),
        )
        fun getJson(url: String): JSONObject? {
            val req = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
            return try {
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                }
            } catch (ex: Exception) {
                RLog.w("ZCode", "biz GET 失败：${ex.message}")
                null
            }
        }
        val info = getJson("$CODING_PLAN_HOST/api/biz/customer/getCustomerInfo") ?: return ""
        val orgs = info.optJSONObject("data")?.optJSONArray("organizations") ?: return ""
        var orgId = ""; var projId = ""
        var fallbackOrg = ""; var fallbackProj = ""
        for (i in 0 until orgs.length()) {
            val o = orgs.optJSONObject(i) ?: continue
            val oid = o.optString("organizationId")
            if (oid.isEmpty()) continue
            val projects = o.optJSONArray("projects") ?: continue
            for (j in 0 until projects.length()) {
                val p = projects.optJSONObject(j) ?: continue
                if (p.optString("projectType").trim() == "2") continue
                val pid = p.optString("projectId")
                if (pid.isEmpty()) continue
                if (fallbackOrg.isEmpty()) { fallbackOrg = oid; fallbackProj = pid }
                if (o.optString("organizationName").contains("默认机构")) {
                    orgId = oid
                    projId = if (p.optString("projectName").contains("默认项目")) pid
                        else projId.ifEmpty { pid }
                    if (p.optString("projectName").contains("默认项目")) break
                }
            }
            if (orgId.isNotEmpty() && projId.isNotEmpty()) break
        }
        if (orgId.isEmpty() || projId.isEmpty()) { orgId = fallbackOrg; projId = fallbackProj }
        if (orgId.isEmpty() || projId.isEmpty()) return ""
        val enc = { s: String -> java.net.URLEncoder.encode(s, "UTF-8") }
        val listUrl = "$CODING_PLAN_HOST/api/biz/v1/organization/${enc(orgId)}/projects/${enc(projId)}/api_keys"
        val listReq = Request.Builder().url(listUrl).headers(headers.toHeaders()).get().build()
        val entries = try {
            Http.client.newCall(listReq).execute().use { resp ->
                if (!resp.isSuccessful) return ""
                runCatching { org.json.JSONArray(resp.body?.string().orEmpty()) }.getOrNull()
            }
        } catch (ex: Exception) { null } ?: return ""
        var apiKey = ""
        for (i in 0 until entries.length()) {
            val en = entries.optJSONObject(i) ?: continue
            if (en.optString("name") == "zcode-api-key") {
                apiKey = en.optString("apiKey").trim()
                break
            }
        }
        if (apiKey.isEmpty()) return ""
        val copied = getJson("$listUrl/copy/${enc(apiKey)}") ?: return ""
        val secret = copied.optString("secretKey").trim()
        if (secret.isEmpty()) return ""
        return "$apiKey.$secret"
    }

    /** 第三方 token：access_token / accessToken 两种键都认。 */
    private fun accessTokenOf(block: JSONObject?): String {
        if (block == null) return ""
        return block.optString("access_token").ifEmpty { block.optString("accessToken") }
    }

    /** JWT 的 exp → 毫秒。解析不出返回 0（界面按未知处理）。 */
    private fun jwtExpMs(token: String): Long {
        val parts = token.split(".")
        if (parts.size < 2) return 0L
        val payload = parts[1]
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        val json = runCatching {
            val raw = android.util.Base64.decode(
                padded,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
            )
            JSONObject(String(raw, Charsets.UTF_8))
        }.getOrNull() ?: return 0L
        val exp = json.optLong("exp", 0L)
        return if (exp > 0) exp * 1000 else 0L
    }

    /** 随机 hex，登录时给 flow secret 用。 */
    private fun randomHex(n: Int): String {
        val bytes = ByteArray((n + 1) / 2)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(n)
    }
}
