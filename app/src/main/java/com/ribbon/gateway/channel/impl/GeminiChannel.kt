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
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.OAuthLoopback
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Gemini Code Assist。对照参考项目 gemini.ts / gemini-auth.ts / gemini-oauth.ts。
 *
 * - 对话：`POST https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse`
 * - 配额：`POST https://daily-cloudcode-pa.sandbox.googleapis.com/v1internal:retrieveUserQuotaSummary`
 * - 项目号探测：`POST <sandbox|daily>/v1internal:loadCodeAssist`
 * - 登录：Google OAuth loopback，code 换 access_token / refresh_token
 */
object GeminiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = RefreshCapability(
            supported = true,
            lifespanMs = 3600_000L,
            renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        supportsTools = true,
        supportsReasoningEffort = true,
        stickySession = true,
    )

    override val id = "gemini"
    override val displayName = "Gemini Code Assist"
    override val region = Channel.Region.INTL
    override val vendor = "Google"
    override val brandColor = 0xFF4285F4
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "gemini-3.8-flash"

    // ── 域名与端点（可调参） ────────────────────────────────────────

    /** 对话域名。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://daily-cloudcode-pa.googleapis.com")

    /** 配额与 loadCodeAssist 域名，与对话不同。 */
    private val QUOTA_BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST,
            "https://daily-cloudcode-pa.sandbox.googleapis.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/v1internal:streamGenerateContent?alt=sse")

    private val EP_QUOTA: String
        get() = ChannelTuning.str(id, "epQuota", "/v1internal:retrieveUserQuotaSummary")

    private val EP_LOAD_ASSIST: String
        get() = ChannelTuning.str(id, "epLoadCodeAssist", "/v1internal:loadCodeAssist")

    /** Google 授权页。 */
    private val AUTH_ENDPOINT: String
        get() = ChannelTuning.str(id, "googleAuthEndpoint",
            "https://accounts.google.com/o/oauth2/v2/auth")

    /** Google 令牌端点（换票与续期共用）。 */
    private val TOKEN_ENDPOINT: String
        get() = ChannelTuning.str(id, "googleTokenEndpoint",
            "https://oauth2.googleapis.com/token")

    /** Google 用户信息端点，身份兜底用。 */
    private val USERINFO_ENDPOINT: String
        get() = ChannelTuning.str(id, "googleUserinfoEndpoint",
            "https://www.googleapis.com/oauth2/v2/userinfo")

    private val CLIENT_ID: String
        get() = ChannelTuning.str(id, "googleClientId",
            "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com")

    private val CLIENT_SECRET: String
        get() = ChannelTuning.str(id, "googleClientSecret",
            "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")

    private val SCOPES: List<String> = listOf(
        "openid",
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/userinfo.email",
        "https://www.googleapis.com/auth/userinfo.profile",
        "https://www.googleapis.com/auth/cclog",
        "https://www.googleapis.com/auth/experimentsandconfigs",
    )

    private const val CALLBACK_PATH = "/oauth-callback"
    private const val REDIRECT_HOST = "localhost"
    private const val PREFERRED_CALLBACK_PORT = 0
    private const val PROJECT = "aicode-consumers"
    private const val SESSION_LANE_INFER = "infer"
    private const val LOAD_ASSIST_BODY = "{\"metadata\":{\"ideType\":\"ANTIGRAVITY\"}}"
    private const val UPSTREAM_MODEL = "gemini-3.8-flash"
    private const val MAX_OUTPUT_TOKENS = 64_000
    private const val BUCKET_FIVE_HOUR = "gemini-5h"
    private const val BUCKET_WEEKLY = "gemini-weekly"

    /** 思考档位后缀，与上游模型名一一对应。 */
    private val EFFORT_TIERS = listOf("low", "medium", "high", "tiered")

    /** 本次授权的 state 与回调地址，换票时要用同一份 redirect_uri。 */
    @Volatile private var pendingState = ""
    @Volatile private var pendingRedirectUri = ""

    /** 项目号缓存，按账号标识存。 */
    private val projectCache = mutableMapOf<String, String>()

    /** 身份头：对照 GEMINI_IDENTITY_HEADERS，流式不带 Accept。 */
    private fun identityHeaders(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to ChannelTuning.str(id, ChannelTuning.K_UA, "antigravity/4.3.0 (cmdc-pak)"),
        "x-client-name" to ChannelTuning.str(id, "clientName", "antigravity"),
        "x-client-version" to ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "4.3.0"),
        "x-machine-id" to ChannelTuning.str(id, "machineId", "cmdc-pak"),
        "x-vscode-sessionid" to ChannelTuning.str(id, "vscodeSessionId", "proxy"),
    )

    // ── 对话 ────────────────────────────────────────────────────────

    /** 发一次对话：OpenAI 请求体转成上游信封，响应流转回 OpenAI chunk。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val requested = body.optString("model").ifEmpty { defaultModel }
        if (canonicalModel(requested) != UPSTREAM_MODEL) {
            return ChatResult.Failed(
                code = 404, kind = ErrorKind.ModelGone,
                message = "gemini 仅支持 $UPSTREAM_MODEL",
            )
        }
        val url = "$BASE$EP_CHAT"
        val envelope = translateRequest(account, body)
        if ((envelope.optJSONObject("request")?.optJSONArray("contents")?.length() ?: 0) == 0) {
            return ChatResult.Failed(
                code = 400, kind = ErrorKind.ParamError,
                message = "messages 里没有可用内容",
            )
        }
        val model = requested
        val raw = envelope.toString().toByteArray(Charsets.UTF_8)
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
                    stream = convertToOpenAi(respBody.byteStream(), model),
                    contentType = "text/event-stream",
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Gemini", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** OpenAI 请求体 → `{model, project, request:{...}, requestId, userAgent}`。 */
    private fun translateRequest(account: Account, body: JSONObject): JSONObject {
        val messages = body.optJSONArray("messages") ?: JSONArray()
        val contents = JSONArray()
        val systemTexts = mutableListOf<String>()
        val toolNames = mutableMapOf<String, String>()

        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val calls = msg.optJSONArray("tool_calls")
            if (calls != null) {
                for (j in 0 until calls.length()) {
                    val call = calls.optJSONObject(j) ?: continue
                    val fn = call.optJSONObject("function") ?: continue
                    toolNames[call.optString("id")] = fn.optString("name")
                }
            }
        }

        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role")
            if (role == "system") {
                contentText(msg.opt("content")).takeIf { it.isNotEmpty() }?.let { systemTexts.add(it) }
                continue
            }
            val parts = JSONArray()
            appendContentParts(parts, msg.opt("content"))
            if (role == "assistant") {
                val calls = msg.optJSONArray("tool_calls")
                if (calls != null) {
                    for (j in 0 until calls.length()) {
                        val call = calls.optJSONObject(j) ?: continue
                        val fn = call.optJSONObject("function") ?: continue
                        parts.put(JSONObject().put("functionCall", JSONObject()
                            .put("name", fn.optString("name"))
                            .put("args", parseArgs(fn.optString("arguments")))))
                    }
                }
            }
            if (role == "tool") {
                val name = toolNames[msg.optString("tool_call_id")].orEmpty()
                if (name.isNotEmpty()) {
                    parts.put(JSONObject().put("functionResponse", JSONObject()
                        .put("name", name)
                        .put("response", JSONObject()
                            .put("content", contentText(msg.opt("content"))))))
                }
            }
            if (parts.length() == 0) continue
            contents.put(JSONObject()
                .put("role", if (role == "assistant") "model" else "user")
                .put("parts", parts))
        }

        val project = projectOf(account)
        val tier = effortTier(body)
        val request = JSONObject()
            .put("contents", contents)
            .put("generationConfig", generationConfig(body, tier))
            .put("sessionId", deriveSessionId(project, firstUserText(contents), SESSION_LANE_INFER))
        if (systemTexts.isNotEmpty()) {
            request.put("systemInstruction", JSONObject()
                .put("role", "system")
                .put("parts", JSONArray().put(JSONObject().put("text", systemTexts.joinToString("\n")))))
        }
        val tools = body.optJSONArray("tools")
        if (tools != null && tools.length() > 0) {
            val declarations = JSONArray()
            for (i in 0 until tools.length()) {
                val tool = tools.optJSONObject(i) ?: continue
                val fn = tool.optJSONObject("function") ?: continue
                declarations.put(JSONObject()
                    .put("name", fn.optString("name"))
                    .put("description", fn.optString("description"))
                    .put("parameters", sanitizeSchema(fn.optJSONObject("parameters") ?: JSONObject())))
            }
            if (declarations.length() > 0) {
                request.put("tools", JSONArray().put(JSONObject()
                    .put("functionDeclarations", declarations)))
                request.put("toolConfig", toolConfig(body.opt("tool_choice")))
            }
        }

        return JSONObject()
            .put("model", upstreamModel(body.optString("model").ifEmpty { defaultModel }, tier))
            .put("project", project)
            .put("request", request)
            .put("requestId", newRequestId())
            .put("userAgent", "antigravity")
    }

    /** 把一条消息的 content（字符串或分块数组）追加成 parts。 */
    private fun appendContentParts(parts: JSONArray, content: Any?) {
        when (content) {
            is String -> if (content.isNotEmpty()) parts.put(JSONObject().put("text", content))
            is JSONArray -> for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> {
                        val text = block.optString("text")
                        if (text.isNotEmpty()) parts.put(JSONObject().put("text", text))
                    }
                    "image_url" -> {
                        val url = block.optJSONObject("image_url")?.optString("url").orEmpty()
                        inlineImage(url)?.let { parts.put(it) }
                    }
                }
            }
        }
    }

    /** data URL 图片转 inlineData；外链图片上游不收，跳过。 */
    private fun inlineImage(url: String): JSONObject? {
        if (!url.startsWith("data:")) {
            RLog.w("Gemini", "图片不是内联 base64，已跳过")
            return null
        }
        val comma = url.indexOf(',')
        if (comma <= 0) return null
        val header = url.substring(5, comma)
        val mime = header.substringBefore(';').ifEmpty { "image/png" }
        val data = url.substring(comma + 1).replace("\n", "").replace("\r", "")
        if (data.isEmpty()) return null
        return JSONObject().put("inlineData", JSONObject().put("mimeType", mime).put("data", data))
    }

    /** 取一条消息里的纯文本。 */
    private fun contentText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> {
            val out = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                if (block.optString("type") == "text") out.append(block.optString("text"))
            }
            out.toString()
        }
        else -> ""
    }

    /** 工具参数 JSON 串解析成对象。 */
    private fun parseArgs(raw: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    /** 首条用户文本，会话 ID 派生用。 */
    private fun firstUserText(contents: JSONArray): String {
        for (i in 0 until contents.length()) {
            val content = contents.optJSONObject(i) ?: continue
            val role = content.optString("role")
            if (role.isNotEmpty() && role != "user") continue
            val parts = content.optJSONArray("parts") ?: continue
            for (j in 0 until parts.length()) {
                val text = parts.optJSONObject(j)?.optString("text").orEmpty()
                if (text.isNotEmpty()) return text
            }
        }
        return ""
    }

    /** FNV-1a 64 位哈希，输出有符号十进制串。 */
    private fun deriveSessionId(project: String, firstUserText: String, lane: String): String {
        var hash = -3750763034362895579L
        val input = "$project\u0000$lane\u0000$firstUserText"
        for (byte in input.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash.toString()
    }

    /** 思考档位：模型名后缀优先，其次 reasoning_effort。 */
    private fun effortTier(body: JSONObject): String {
        val model = body.optString("model")
        for (tier in EFFORT_TIERS) {
            if (model.endsWith("-$tier")) return tier
        }
        val effort = body.optString("reasoning_effort")
        return if (effort in EFFORT_TIERS) effort else "medium"
    }

    /** 去掉思考档位后缀后的模型 id。 */
    private fun canonicalModel(modelId: String): String {
        for (suffix in EFFORT_TIERS) {
            if (modelId.endsWith("-$suffix")) return modelId.dropLast(suffix.length + 1)
        }
        return modelId
    }

    /** 上游模型名：规范 id 再拼当前档位。 */
    private fun upstreamModel(modelId: String, tier: String): String {
        val canonical = canonicalModel(modelId).ifEmpty { UPSTREAM_MODEL }
        return "$canonical-$tier"
    }

    /** generationConfig：输出上限、温度、思考预算。 */
    private fun generationConfig(body: JSONObject, tier: String): JSONObject {
        val maxTokens = body.optInt("max_tokens", 0).let {
            if (it > 0) it else body.optInt("max_completion_tokens", 0)
        }.let { if (it > 0) it else MAX_OUTPUT_TOKENS }
        val thinking = JSONObject().put("includeThoughts", true)
        val budget = when (tier) {
            "low" -> 1_000
            "high" -> 10_000
            "tiered" -> -1
            else -> 4_000
        }
        if (budget >= 0) thinking.put("thinkingBudget", budget)
        val config = JSONObject()
            .put("maxOutputTokens", maxTokens)
            .put("thinkingConfig", thinking)
        if (body.has("temperature")) config.put("temperature", body.optDouble("temperature"))
        return config
    }

    /** tool_choice → functionCallingConfig。 */
    private fun toolConfig(choice: Any?): JSONObject {
        var mode = "AUTO"
        var name = ""
        when (choice) {
            is String -> when (choice) {
                "none" -> mode = "NONE"
                "any", "required" -> mode = "ANY"
            }
            is JSONObject -> {
                when (choice.optString("type")) {
                    "none" -> mode = "NONE"
                    "any" -> mode = "ANY"
                    "function" -> {
                        mode = "ANY"
                        name = choice.optJSONObject("function")?.optString("name").orEmpty()
                    }
                }
                if (name.isEmpty()) name = choice.optString("name")
            }
        }
        val calling = JSONObject().put("mode", mode)
        if (mode == "ANY" && name.isNotEmpty()) {
            calling.put("allowedFunctionNames", JSONArray().put(name))
        }
        return JSONObject().put("functionCallingConfig", calling)
    }

    /** 清洗工具 schema：白名单外的键会让上游 400。 */
    private fun sanitizeSchema(schema: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = schema.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in SCHEMA_KEYS) continue
            val value = schema.opt(key)
            when (key) {
                "properties" -> {
                    val src = value as? JSONObject ?: continue
                    val props = JSONObject()
                    val names = src.keys()
                    while (names.hasNext()) {
                        val name = names.next()
                        val child = src.optJSONObject(name) ?: continue
                        props.put(name, sanitizeSchema(child))
                    }
                    out.put("properties", props)
                }
                "items" -> when (value) {
                    is JSONObject -> out.put("items", sanitizeSchema(value))
                    is JSONArray -> {
                        val items = JSONArray()
                        for (i in 0 until value.length()) {
                            value.optJSONObject(i)?.let { items.put(sanitizeSchema(it)) }
                        }
                        out.put("items", items)
                    }
                }
                "anyOf" -> {
                    val src = value as? JSONArray ?: continue
                    val list = JSONArray()
                    for (i in 0 until src.length()) {
                        src.optJSONObject(i)?.let { list.put(sanitizeSchema(it)) }
                    }
                    out.put("anyOf", list)
                }
                "type" -> when (value) {
                    is String -> out.put("type", value)
                    is JSONArray -> {
                        val types = mutableListOf<String>()
                        for (i in 0 until value.length()) {
                            value.optString(i).takeIf { it.isNotEmpty() }?.let { types.add(it) }
                        }
                        val nonNull = types.filter { it != "null" }
                        if (nonNull.isNotEmpty()) out.put("type", nonNull.first())
                        if (nonNull.size != types.size) out.put("nullable", true)
                    }
                }
                "enum" -> {
                    val src = value as? JSONArray ?: continue
                    val list = JSONArray()
                    var allStrings = true
                    for (i in 0 until src.length()) {
                        val item = src.opt(i)
                        if (item !is String) { allStrings = false; break }
                        list.put(item)
                    }
                    if (allStrings) out.put("enum", list)
                }
                else -> out.put(key, value)
            }
        }
        return out
    }

    private val SCHEMA_KEYS = setOf(
        "type", "format", "description", "nullable", "enum", "items",
        "minItems", "maxItems", "properties", "required", "minProperties",
        "maxProperties", "minLength", "maxLength", "pattern", "anyOf",
        "propertyOrdering", "minimum", "maximum",
    )

    /** 请求 ID：`agent/<毫秒>/<随机 hex>`。 */
    private fun newRequestId(): String =
        "agent/${TimeSource.millis()}/${OAuthLoopback.randomHex(8)}"

    /** 上游 SSE 帧转 OpenAI chunk 流。 */
    private fun convertToOpenAi(stream: InputStream, model: String): InputStream {
        val parser = SseParser()
        val chunks = mutableListOf<String>()
        val id = "chatcmpl-gemini-${TimeSource.millis()}"
        val created = TimeSource.millis() / 1000
        var finishReason = "stop"
        var toolCount = 0
        var usage: JSONObject? = null

        fun emit(delta: JSONObject, finish: String? = null) {
            val choice = JSONObject().put("index", 0).put("delta", delta)
            choice.put("finish_reason", finish ?: JSONObject.NULL)
            val chunk = JSONObject()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model)
                .put("choices", JSONArray().put(choice))
            chunks.add("data: $chunk\n\n")
        }

        for (event in parser.parse(stream)) {
            if (event.isDone || event.isEmpty) continue
            val frame = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
            val error = frame.optJSONObject("error")
            if (error != null) {
                val err = JSONObject().put("error", JSONObject()
                    .put("message", error.optString("message", "上游错误"))
                    .put("type", "upstream_error"))
                chunks.add("data: $err\n\n")
                chunks.add("data: [DONE]\n\n")
                return ByteArrayInputStream(chunks.joinToString("").toByteArray(Charsets.UTF_8))
            }
            val inner = frame.optJSONObject("response") ?: frame
            inner.optJSONObject("usageMetadata")?.let { usage = readUsage(it) }
            val candidates = inner.optJSONArray("candidates") ?: continue
            val candidate = candidates.optJSONObject(0) ?: continue
            val reason = candidate.optString("finishReason")
            if (reason.isNotEmpty()) {
                finishReason = if (reason.uppercase() == "MAX_TOKENS") "length" else "stop"
            }
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: continue
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val call = part.optJSONObject("functionCall")
                if (call != null) {
                    val index = toolCount++
                    val delta = JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                        .put("index", index)
                        .put("id", "gemini_tool_${TimeSource.millis().toString(36)}_$index")
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", call.optString("name"))
                            .put("arguments", (call.optJSONObject("args") ?: JSONObject()).toString()))))
                    emit(delta)
                    continue
                }
                val text = part.optString("text")
                if (text.isEmpty()) continue
                val delta = JSONObject()
                if (part.optBoolean("thought", false)) delta.put("reasoning_content", text)
                else delta.put("content", text)
                emit(delta)
            }
        }

        emit(JSONObject(), if (toolCount > 0) "tool_calls" else finishReason)
        usage?.let {
            val chunk = JSONObject()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model)
                .put("choices", JSONArray())
                .put("usage", it)
            chunks.add("data: $chunk\n\n")
        }
        chunks.add("data: [DONE]\n\n")
        return ByteArrayInputStream(chunks.joinToString("").toByteArray(Charsets.UTF_8))
    }

    /** usageMetadata → OpenAI usage。 */
    private fun readUsage(raw: JSONObject): JSONObject {
        val prompt = raw.optInt("promptTokenCount", 0)
        val cached = raw.optInt("cachedContentTokenCount", 0)
        val out = JSONObject()
            .put("prompt_tokens", (prompt - cached).coerceAtLeast(0))
            .put("completion_tokens", raw.optInt("candidatesTokenCount", 0))
            .put("total_tokens", raw.optInt("totalTokenCount", 0))
        if (cached > 0) {
            out.put("prompt_tokens_details", JSONObject().put("cached_tokens", cached))
        }
        val thoughts = raw.optInt("thoughtsTokenCount", 0)
        if (thoughts > 0) {
            out.put("completion_tokens_details", JSONObject().put("reasoning_tokens", thoughts))
        }
        return out
    }

    // ── 项目号 ──────────────────────────────────────────────────────

    /** 取账号的项目号：extra → loadCodeAssist 探测 → 默认值。 */
    private fun projectOf(account: Account): String = synchronized(projectCache) {
        val key = account.uid.ifEmpty { account.accessToken.takeLast(16) }
        projectCache[key]?.let { return@synchronized it }
        val fromExtra = account.extra.optString("cloudaicompanionProject")
            .ifEmpty { account.extra.optString("project") }
        if (fromExtra.isNotEmpty()) {
            projectCache[key] = fromExtra
            return@synchronized fromExtra
        }
        val probed = probeProject(account)
        projectCache[key] = probed
        probed
    }

    /** loadCodeAssist 探测项目号，先 sandbox 再 daily。 */
    private fun probeProject(account: Account): String {
        for (base in listOf(QUOTA_BASE, BASE)) {
            val req = Request.Builder()
                .url(base + EP_LOAD_ASSIST)
                .headers(identityHeaders(account).toHeaders())
                .post(LOAD_ASSIST_BODY.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: continue
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299 || text.isEmpty()) continue
            val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val project = o.optString("cloudaicompanionProject").ifEmpty {
                o.optJSONObject("currentTier")?.optString("cloudaicompanionProject").orEmpty()
            }
            return project.ifEmpty { PROJECT }
        }
        RLog.w("Gemini", "项目号探测失败，用默认项目号")
        return PROJECT
    }

    // ── 配额 ────────────────────────────────────────────────────────

    /** 配额查询：sandbox 域名的 retrieveUserQuotaSummary，body 必须带 project。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = QUOTA_BASE + EP_QUOTA
        val body = JSONObject().put("project", projectOf(account)).toString()
        try {
            val req = Request.Builder()
                .url(url)
                .headers(identityHeaders(account).toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("Gemini", "配额查询失败 HTTP $code: ${quotaHint(text)}")
                return@withContext null
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            val packages = parseQuotaPackages(o)
            if (packages.isEmpty()) return@withContext null
            Credits(
                total = Math.round(packages.sumOf { it.remaining } / packages.size).toDouble(),
                unit = "%",
                packages = packages,
            )
        } catch (e: Exception) {
            RLog.e("Gemini", "配额查询失败", e)
            null
        }
    }

    /** 从错误响应里取上游 reason，便于区分缺订阅与凭据失效。 */
    private fun quotaHint(text: String): String {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return text.take(200)
        val error = o.optJSONObject("error") ?: return text.take(200)
        val details = error.optJSONArray("details")
        if (details != null) {
            for (i in 0 until details.length()) {
                val reason = details.optJSONObject(i)?.optString("reason").orEmpty()
                if (reason.isNotEmpty()) return reason
            }
        }
        return error.optString("message").ifEmpty { text.take(200) }
    }

    /** groups/buckets → 5 小时窗口与周窗口两个额度包。 */
    private fun parseQuotaPackages(o: JSONObject): List<CreditPackage> {
        var fiveHour: CreditPackage? = null
        var weekly: CreditPackage? = null
        val groups = o.optJSONArray("groups") ?: return emptyList()
        for (i in 0 until groups.length()) {
            val buckets = groups.optJSONObject(i)?.optJSONArray("buckets") ?: continue
            for (j in 0 until buckets.length()) {
                val bucket = buckets.optJSONObject(j) ?: continue
                val bucketId = bucket.optString("bucketId")
                if (bucketId.isEmpty() || !bucket.has("remainingFraction")) continue
                val fraction = bucket.optDouble("remainingFraction", -1.0)
                if (!fraction.isFinite()) continue
                val remaining = Math.round(fraction.coerceIn(0.0, 1.0) * 100).toDouble()
                val pkg = CreditPackage(
                    name = when (bucketId) {
                        BUCKET_FIVE_HOUR -> "5 小时窗口"
                        BUCKET_WEEKLY -> "周窗口"
                        else -> bucketId
                    },
                    remaining = remaining,
                    total = 100.0,
                    used = 100.0 - remaining,
                    unit = "%",
                )
                when (bucketId) {
                    BUCKET_FIVE_HOUR -> if (fiveHour == null) fiveHour = pkg
                    BUCKET_WEEKLY -> if (weekly == null) weekly = pkg
                }
            }
        }
        return listOfNotNull(fiveHour, weekly)
    }

    /** 无每日签到，配额由服务端滚动重置。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 上游只有这一个模型，思考档位靠模型名后缀区分。 */
    override suspend fun fetchModels(account: Account): List<String> =
        EFFORT_TIERS.map { "$UPSTREAM_MODEL-$it" }

    /** 凭据到期时间。 */
    override fun expiresAt(account: Account): Long = account.expiresAtMs

    // ── OAuth loopback ──────────────────────────────────────────────

    /** 启动 Google 授权：本机回调端口 + state。 */
    override suspend fun start(): OAuthStart {
        val port = OAuthLoopback.pickCallbackPort(PREFERRED_CALLBACK_PORT)
        val redirectUri = "http://$REDIRECT_HOST:$port$CALLBACK_PATH"
        val state = OAuthLoopback.randomHex(16)
        pendingState = state
        pendingRedirectUri = redirectUri
        val query = listOf(
            "client_id" to CLIENT_ID,
            "response_type" to "code",
            "redirect_uri" to redirectUri,
            "scope" to SCOPES.joinToString(" "),
            "state" to state,
            "access_type" to "offline",
            "include_granted_scopes" to "true",
            "prompt" to "consent",
        ).joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        return OAuthStart(
            authUrl = "$AUTH_ENDPOINT?$query",
            callbackPrefix = redirectUri,
            waitForCallback = true,
        )
    }

    /** 回调换账号：校验 state，用 code 换 token。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val url = payload.orEmpty()
        if (url.isEmpty()) return@withContext null
        val failure = OAuthLoopback.queryParam(url, "error")
        if (failure.isNotEmpty()) {
            RLog.w("Gemini", "授权被拒绝：$failure")
            return@withContext null
        }
        val code = OAuthLoopback.queryParam(url, "code")
        if (code.isEmpty()) {
            RLog.w("Gemini", "回调里没有 authorization code")
            return@withContext null
        }
        val state = OAuthLoopback.queryParam(url, "state")
        if (pendingState.isNotEmpty() && state.isNotEmpty() && state != pendingState) {
            RLog.w("Gemini", "回调 state 与本次授权不一致")
            return@withContext null
        }
        val redirectUri = pendingRedirectUri.ifEmpty {
            "http://$REDIRECT_HOST:${OAuthLoopback.portOf(url)}$CALLBACK_PATH"
        }
        return@withContext runCatching { exchangeCode(code, redirectUri) }
            .onFailure { RLog.e("Gemini", "换票失败", it) }
            .getOrNull()
    }

    /** code 换 token，并补齐账号身份。 */
    private fun exchangeCode(code: String, redirectUri: String): Account? {
        val grant = postTokenForm(mapOf(
            "client_id" to CLIENT_ID,
            "client_secret" to CLIENT_SECRET,
            "code" to code,
            "grant_type" to "authorization_code",
            "redirect_uri" to redirectUri,
        )) ?: return null
        val accessToken = grant.optString("access_token")
        if (accessToken.isEmpty()) {
            RLog.w("Gemini", "令牌端点没返回 access_token")
            return null
        }
        val refreshToken = grant.optString("refresh_token")
        val expiresIn = grant.optInt("expires_in", 3600).let { if (it > 0) it else 3600 }
        val now = TimeSource.millis()
        var identity = identityFromIdToken(grant.optString("id_token"))
        if (identity.first.isEmpty() || identity.second.isEmpty()) {
            val user = fetchUserInfo(accessToken)
            if (identity.first.isEmpty()) identity = user.first to identity.second
            if (identity.second.isEmpty()) identity = identity.first to user.second
        }
        val sub = identity.first
        val email = identity.second
        return Account(
            uid = sub.ifEmpty { email.ifEmpty { "gemini-$now" } },
            provider = id,
            nickname = email.ifEmpty { sub.ifEmpty { displayName } },
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = now + expiresIn * 1000L,
            issuedAtMs = now,
            extra = JSONObject()
                .put("login_via", "oauth")
                .put("email", email)
                .put("sub", sub)
                .put("scope", grant.optString("scope")),
        )
    }

    /** 续期：refresh_token 换新 access_token。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        if (account.refreshToken.isEmpty()) {
            throw RefreshFailure.TokenExpired("缺少 refresh_token，需要重新登录")
        }
        val raw = try {
            postTokenForm(mapOf(
                "client_id" to CLIENT_ID,
                "client_secret" to CLIENT_SECRET,
                "refresh_token" to account.refreshToken,
                "grant_type" to "refresh_token",
            ))
        } catch (e: RefreshFailure) {
            throw e
        } catch (e: Exception) {
            throw RefreshFailure.Network(e.message ?: "续期请求失败")
        }
        val grant = raw ?: throw RefreshFailure.Other("令牌端点返回无法解析")
        val accessToken = grant.optString("access_token")
        if (accessToken.isEmpty()) throw RefreshFailure.Other("令牌端点没返回 access_token")
        val expiresIn = grant.optInt("expires_in", 3600).let { if (it > 0) it else 3600 }
        val now = TimeSource.millis()
        account.copy(
            accessToken = accessToken,
            refreshToken = grant.optString("refresh_token").ifEmpty { account.refreshToken },
            expiresAtMs = now + expiresIn * 1000L,
            issuedAtMs = now,
        )
    }

    /** 向 Google 令牌端点发 form 请求，返回原始 JSON。 */
    private fun postTokenForm(form: Map<String, String>): JSONObject? {
        val body = form.entries.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        val req = Request.Builder()
            .url(TOKEN_ENDPOINT)
            .headers(mapOf("Content-Type" to "application/x-www-form-urlencoded").toHeaders())
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        val data = runCatching { JSONObject(text) }.getOrNull()
        if (code !in 200..299 || data == null) {
            val err = data?.optString("error").orEmpty()
            val desc = data?.optString("error_description").orEmpty()
            val detail = listOf(err, desc).filter { it.isNotEmpty() }.joinToString(": ")
            RLog.e("Gemini", "令牌请求失败 HTTP $code $detail")
            if (err == "invalid_grant" || err == "invalid_client") {
                throw RefreshFailure.TokenExpired(detail.ifEmpty { "凭据已失效，需要重新登录" })
            }
            return null
        }
        return data
    }

    /** 从 id_token 解出 sub / email。 */
    private fun identityFromIdToken(idToken: String): Pair<String, String> {
        if (idToken.isEmpty()) return "" to ""
        val parts = idToken.split(".")
        if (parts.size < 2) return "" to ""
        val payload = runCatching {
            val bytes = java.util.Base64.getUrlDecoder().decode(parts[1])
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull() ?: return "" to ""
        return payload.optString("sub") to payload.optString("email")
    }

    /** userinfo 兜底拉身份。 */
    private fun fetchUserInfo(accessToken: String): Pair<String, String> {
        val req = Request.Builder()
            .url(USERINFO_ENDPOINT)
            .headers(mapOf("Authorization" to "Bearer $accessToken").toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse {
            RLog.w("Gemini", "userinfo 请求失败：${it.message}")
            return "" to ""
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code !in 200..299) {
            RLog.w("Gemini", "userinfo 返回 HTTP $code")
            return "" to ""
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return "" to ""
        return o.optString("id") to o.optString("email")
    }

    /** RFC 3986 编码。 */
    private fun enc(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
}