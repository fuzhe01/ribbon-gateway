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
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.CookieLoginChannel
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
import java.io.InputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MonkeyCode。
 *
 * ## 端点（对照 magpie-monkeycode 的 src/sites.mjs 与 AGENTS.md 0.1）
 * - 推理网关：`https://proxy.monkeycode-ai.com/v1`，路径 `/messages`
 * - 平台站：`https://monkeycode-ai.com`，额度 / 签到 / 换 Key 都在这边
 * - 登录：网页会话 cookie（`monkeycode_ai_session`）换网关 Key
 * - 协议：Anthropic
 */
object MonkeyCodeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true),
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
        creditUnit = "积分",
    )

    override val id = "monkeycode"
    override val displayName = "MonkeyCode"
    override val vendor = "MonkeyCode · 国内"
    override val brandColor = 0xFF7B5CFF

    /** 网页会话 cookie 名，平台只认它，不认网关 API Key。 */
    private const val SESSION_COOKIE = "monkeycode_ai_session"

    /** 登录失败码：上游用 10606 表达「账号或密码不对」。 */
    private const val PASSWORDS_MISMATCH = 10606

    /** 网关要求被签名的 prompt 非空，缺 system 时补这一句。 */
    private const val FALLBACK_SYSTEM = "You are a helpful assistant."

    /** PoW 单题尝试上限。 */
    private const val MAX_POW_ATTEMPTS_PER_QUESTION = 20_000_000

    /** 一次签到的累计尝试预算。 */
    private const val MAX_POW_ATTEMPTS_TOTAL = 5_000_000

    /** 上游未给 max_tokens 时的补值。 */
    private const val DEFAULT_MAX_TOKENS = 64_000

    /** 平台站出站 UA。 */
    private val UA: String
        get() = ChannelTuning.str(
            id, ChannelTuning.K_UA,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        )

    /** 推理网关 base（含 /v1）。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://proxy.monkeycode-ai.com/v1")

    /** 平台站 base。 */
    private val PLATFORM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://monkeycode-ai.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/messages")

    private val EP_EXCHANGE_KEY: String
        get() = "/api/v1/users/ohmyagent/api-keys"

    private val EP_PROFILE: String
        get() = "/api/v1/users/status"

    private val EP_WALLET: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/api/v1/users/wallet")

    private val EP_CHECKIN: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN, "/api/v1/users/wallet/checkin")

    private val EP_CHALLENGE: String = "/api/v1/public/captcha/challenge"

    private val EP_REDEEM: String = "/api/v1/public/captcha/redeem"

    private val EP_PASSWORD_LOGIN: String = "/api/v1/users/password-login"

    private val ANTHROPIC_VERSION: String
        get() = ChannelTuning.str(id, "anthropicVersion", "2023-06-01")

    private val JSON_MEDIA = "application/json".toMediaType()

    /** 登录方式：网页会话 cookie。 */
    override val loginKind = Channel.LoginKind.COOKIE

    // ── 请求头 ────────────────────────────────────────────────────────

    /** 平台站请求头。 */
    private fun platformHeaders(cookie: String): Map<String, String> = buildMap {
        if (cookie.isNotEmpty()) put("Cookie", cookie)
        put("Accept", "application/json")
        put("Referer", "$PLATFORM/")
        put("User-Agent", UA)
    }

    /** 网关请求头。签名基于最终序列化的 body 计算。 */
    private fun gatewayHeaders(account: Account, rawBody: String): Map<String, String> {
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "anthropic-version" to ANTHROPIC_VERSION,
            "x-api-key" to account.accessToken,
        )
        val secret = signingSecretOf(account)
        if (secret.isNotEmpty()) {
            val body = runCatching { JSONObject(rawBody) }.getOrDefault(JSONObject())
            var prompt = signingPrompt(body)
            if (prompt.isEmpty()) prompt = FALLBACK_SYSTEM
            h["X-OhMyAgent-Signature"] = "v1=" + hmacSha256Hex(secret, prompt)
        }
        return h
    }

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val model = body.optString("model")
        val anthropic = buildAnthropicBody(body, model)
        // 网关要求被签名的 prompt 非空，缺 system 时补一句再签。
        if (signingPrompt(anthropic).isEmpty()) anthropic.put("system", FALLBACK_SYSTEM)
        if (signingSecretOf(account).isEmpty()) {
            return ChatResult.Failed(
                code = -1, kind = ErrorKind.AuthInvalid,
                message = "MonkeyCode 凭据缺少 signing_secret，请重新登录",
            )
        }
        val raw = anthropic.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url("$BASE$EP_CHAT")
            .headers(gatewayHeaders(account, anthropic.toString()).toHeaders())
            .post(raw.toRequestBody(JSON_MEDIA))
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
                    stream = AnthropicSseToOpenAi(
                        SseParser().parse(respBody.byteStream()).iterator(), model),
                    contentType = "text/event-stream",
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("MonkeyCode", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** OpenAI 请求体 → Anthropic Messages 请求体。 */
    private fun buildAnthropicBody(openai: JSONObject, model: String): JSONObject {
        val out = JSONObject()
        out.put("model", model)
        out.put("max_tokens", openai.optInt("max_tokens", DEFAULT_MAX_TOKENS))
        out.put("stream", true)

        val systemTexts = mutableListOf<String>()
        openai.optString("system").takeIf { it.isNotEmpty() }?.let { systemTexts.add(it) }

        val srcMsgs = openai.optJSONArray("messages") ?: JSONArray()
        val msgs = JSONArray()
        val pendingToolResults = JSONArray()

        fun flushToolResults() {
            if (pendingToolResults.length() == 0) return
            msgs.put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray(pendingToolResults.toString())))
            while (pendingToolResults.length() > 0) pendingToolResults.remove(0)
        }

        for (i in 0 until srcMsgs.length()) {
            val m = srcMsgs.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "system" -> {
                    val c = contentToText(m.opt("content"))
                    if (c.isNotEmpty()) systemTexts.add(c)
                }
                "tool" -> pendingToolResults.put(JSONObject()
                    .put("type", "tool_result")
                    .put("tool_use_id", m.optString("tool_call_id"))
                    .put("content", contentToText(m.opt("content"))))
                "assistant" -> {
                    flushToolResults()
                    val blocks = JSONArray()
                    val text = contentToText(m.opt("content"))
                    if (text.isNotEmpty()) {
                        blocks.put(JSONObject().put("type", "text").put("text", text))
                    }
                    m.optJSONArray("tool_calls")?.let { tcs ->
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            val fn = tc.optJSONObject("function") ?: continue
                            val args = fn.optString("arguments")
                            val input = if (args.isEmpty()) JSONObject() else {
                                runCatching { JSONObject(args) }.getOrDefault(JSONObject())
                            }
                            blocks.put(JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.optString("id"))
                                .put("name", fn.optString("name"))
                                .put("input", input))
                        }
                    }
                    if (blocks.length() > 0) {
                        msgs.put(JSONObject().put("role", "assistant").put("content", blocks))
                    }
                }
                else -> {
                    flushToolResults()
                    val blocks = contentBlocks(m.opt("content"))
                    if (blocks.length() > 0) {
                        msgs.put(JSONObject().put("role", "user").put("content", blocks))
                    }
                }
            }
        }
        flushToolResults()

        if (systemTexts.isNotEmpty()) out.put("system", systemTexts.joinToString("\n\n"))
        out.put("messages", msgs)

        if (openai.has("temperature")) out.put("temperature", openai.optDouble("temperature"))
        if (openai.has("top_p")) out.put("top_p", openai.optDouble("top_p"))
        openai.opt("stop")?.let { st ->
            out.put("stop_sequences", if (st is JSONArray) st else JSONArray().put(st))
        }

        openai.optJSONArray("tools")?.let { tools ->
            val arr = JSONArray()
            for (i in 0 until tools.length()) {
                val fn = tools.optJSONObject(i)?.optJSONObject("function") ?: continue
                val params = fn.opt("parameters")
                arr.put(JSONObject()
                    .put("name", fn.optString("name"))
                    .put("description", fn.optString("description"))
                    .put("input_schema",
                        if (params is JSONObject) params else JSONObject().put("type", "object")))
            }
            if (arr.length() > 0) out.put("tools", arr)
        }
        applyToolChoice(out, openai)
        applyThinking(out, openai)
        return out
    }

    /** OpenAI tool_choice → Anthropic tool_choice。 */
    private fun applyToolChoice(out: JSONObject, openai: JSONObject) {
        val raw = if (openai.has("tool_choice")) openai.opt("tool_choice")
        else openai.opt("toolChoice")
        when (raw) {
            is String -> putToolChoice(out, raw.trim().lowercase(), "")
            is JSONObject -> {
                val type = raw.optString("type").trim().lowercase()
                val name = raw.optJSONObject("function")?.optString("name").orEmpty()
                    .ifEmpty { raw.optString("name") }
                putToolChoice(out, type, name)
            }
            else -> Unit
        }
    }

    private fun putToolChoice(out: JSONObject, type: String, name: String) {
        when (type) {
            "none" -> {
                out.remove("tools")
                out.put("tool_choice", JSONObject().put("type", "none"))
            }
            "auto", "required", "any" -> putChoiceIfTools(out, if (type == "required") "any" else type)
            "function", "tool" -> if (name.isNotEmpty()) putChoiceIfTools(out, "tool", name)
            else -> Unit
        }
    }

    private fun putChoiceIfTools(out: JSONObject, type: String, name: String = "") {
        val tools = out.optJSONArray("tools") ?: return
        if (tools.length() == 0) return
        val choice = JSONObject().put("type", type)
        if (name.isNotEmpty()) choice.put("name", name)
        out.put("tool_choice", choice)
    }

    /** reasoning_effort → Anthropic thinking。 */
    private fun applyThinking(out: JSONObject, openai: JSONObject) {
        val effort = openai.optString("reasoning_effort").trim().lowercase()
        when {
            effort == "none" || effort == "off" ->
                out.put("thinking", JSONObject().put("type", "disabled"))
            effort.isNotEmpty() ->
                out.put("thinking", JSONObject().put("type", "adaptive"))
            else -> Unit
        }
    }

    /** 取消息正文的纯文本。 */
    private fun contentToText(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> buildString {
            for (i in 0 until content.length()) {
                val p = content.optJSONObject(i) ?: continue
                if (p.optString("type") == "text" && !p.isNull("text")) append(p.optString("text"))
            }
        }
        else -> ""
    }

    /** 把 OpenAI 的 content 转成 Anthropic 的 content block 数组。 */
    private fun contentBlocks(content: Any?): JSONArray {
        val out = JSONArray()
        when (content) {
            is String -> if (content.isNotEmpty()) {
                out.put(JSONObject().put("type", "text").put("text", content))
            }
            is JSONArray -> {
                for (i in 0 until content.length()) {
                    val p = content.optJSONObject(i) ?: continue
                    when (p.optString("type")) {
                        "text" -> out.put(JSONObject()
                            .put("type", "text").put("text", p.optString("text")))
                        "image_url" -> {
                            val url = p.optJSONObject("image_url")?.optString("url").orEmpty()
                            val parsed = parseDataUri(url) ?: continue
                            out.put(JSONObject()
                                .put("type", "image")
                                .put("source", JSONObject()
                                    .put("type", "base64")
                                    .put("media_type", parsed.first)
                                    .put("data", parsed.second)))
                        }
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
        return out
    }

    /** "data:<mediaType>;base64,<payload>" → (mediaType, payload)。 */
    private fun parseDataUri(uri: String): Pair<String, String>? {
        if (!uri.startsWith("data:")) return null
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val meta = uri.substring(5, comma)
        val data = uri.substring(comma + 1)
        return meta.substringBefore(';').ifEmpty { "image/png" } to data
    }

    /** 网关签名用的 prompt：按上游同一套优先级取 system 文本。 */
    private fun signingPrompt(payload: JSONObject): String {
        val system = payload.opt("system")
        if (system is String && system.isNotEmpty()) return system
        if (system is JSONArray) {
            val t = firstTextOf(system)
            if (t.isNotEmpty()) return t
        }
        val instructions = payload.opt("instructions")
        if (instructions is JSONArray) {
            val parts = mutableListOf<String>()
            for (i in 0 until instructions.length()) {
                val t = textOfBlock(instructions.opt(i))
                if (t.isNotEmpty()) parts.add(t)
            }
            if (parts.isNotEmpty()) return parts.joinToString("\n")
        }
        payload.optJSONArray("messages")?.let { messages ->
            for (i in 0 until messages.length()) {
                val m = messages.optJSONObject(i) ?: continue
                if (m.optString("role") != "system") continue
                val t = firstTextOf(m.opt("content"))
                if (t.isNotEmpty()) return t
            }
        }
        payload.optJSONArray("input")?.let { input ->
            for (i in 0 until input.length()) {
                val m = input.optJSONObject(i) ?: continue
                val r = m.optString("role")
                if (r != "developer" && r != "system") continue
                val t = firstTextOf(m.opt("content"))
                if (t.isNotEmpty()) return t
            }
        }
        return ""
    }

    /** 单个内容块的文本。 */
    private fun textOfBlock(block: Any?): String = when (block) {
        is String -> block
        is JSONObject -> block.optString("text")
        else -> ""
    }

    /** 一段 content 里第一块文本。 */
    private fun firstTextOf(content: Any?): String {
        if (content is String) return content
        if (content !is JSONArray) return ""
        for (i in 0 until content.length()) {
            val t = textOfBlock(content.opt(i))
            if (t.isNotEmpty()) return t
        }
        return ""
    }

    /** Anthropic SSE → OpenAI chunk 流。 */
    private class AnthropicSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val model: String,
    ) : InputStream() {

        private val id = "chatcmpl-monkeycode-" + TimeSource.millis()
        private val created = TimeSource.millis() / 1000
        private val toolBlocks = HashMap<Int, Pair<String, String>>()
        private var buf = ByteArray(0)
        private var pos = 0
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) {
                val next = nextFrame() ?: return -1
                buf = next
                pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        private fun nextFrame(): ByteArray? {
            while (events.hasNext()) {
                val text = transform(events.next()) ?: continue
                return text.toByteArray(Charsets.UTF_8)
            }
            if (!finished) {
                finished = true
                return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun chunk(delta: JSONObject, finish: String?, usage: JSONObject? = null): String {
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", finish ?: JSONObject.NULL)))
            if (usage != null) o.put("usage", usage)
            return "data: $o\n\n"
        }

        private fun transform(e: SseParser.Event): String? {
            val obj = runCatching { JSONObject(e.data) }.getOrNull() ?: return null
            val type = e.type.ifEmpty { obj.optString("type") }
            when (type) {
                "content_block_start" -> {
                    val idx = obj.optInt("index", 0)
                    val block = obj.optJSONObject("content_block") ?: return null
                    if (block.optString("type") != "tool_use") return null
                    toolBlocks[idx] = block.optString("id") to block.optString("name")
                    return chunk(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                        .put("index", idx)
                        .put("id", block.optString("id"))
                        .put("type", "function")
                        .put("function", JSONObject()
                            .put("name", block.optString("name"))
                            .put("arguments", "")))), null)
                }
                "content_block_delta" -> {
                    val idx = obj.optInt("index", 0)
                    val d = obj.optJSONObject("delta") ?: return null
                    val delta = JSONObject()
                    when (d.optString("type")) {
                        "text_delta" -> delta.put("content", d.optString("text"))
                        "thinking_delta" -> delta.put("reasoning_content", d.optString("thinking"))
                        "input_json_delta" -> {
                            val pair = toolBlocks[idx] ?: ("" to "")
                            delta.put("tool_calls", JSONArray().put(JSONObject()
                                .put("index", idx)
                                .put("id", pair.first)
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", pair.second)
                                    .put("arguments", d.optString("partial_json")))))
                        }
                        else -> return null
                    }
                    return chunk(delta, null)
                }
                "message_delta" -> {
                    val d = obj.optJSONObject("delta") ?: return null
                    val finish = when (d.optString("stop_reason")) {
                        "end_turn", "stop_sequence" -> "stop"
                        "max_tokens" -> "length"
                        "tool_use" -> "tool_calls"
                        else -> "stop"
                    }
                    val usage = obj.optJSONObject("usage")?.let { u ->
                        val pt = u.optInt("input_tokens", -1)
                        val ct = u.optInt("output_tokens", -1)
                        if (pt < 0 && ct < 0) null else JSONObject().apply {
                            if (pt >= 0) put("prompt_tokens", pt)
                            if (ct >= 0) put("completion_tokens", ct)
                            if (pt >= 0 && ct >= 0) put("total_tokens", pt + ct)
                        }
                    }
                    return chunk(JSONObject(), finish, usage)
                }
                "message_stop" -> return null
                "error" -> {
                    val err = obj.optJSONObject("error")
                    val upstreamType = err?.optString("type").orEmpty()
                    val code = when (upstreamType) {
                        "invalid_request_error" -> 2013
                        "authentication_error", "permission_error" -> 401
                        "rate_limit_error" -> 429
                        "overloaded_error" -> 503
                        else -> err?.optInt("code", 0) ?: 0
                    }
                    val o = JSONObject()
                        .put("choices", JSONArray())
                        .put("error", JSONObject()
                            .put("message", err?.optString("message").orEmpty())
                            .put("type", "upstream_error")
                            .put("code", code))
                    return "data: $o\n\n"
                }
                else -> return null
            }
        }
    }

    // ── 登录 ──────────────────────────────────────────────────────────

    /** 平台响应：成功时 [data] 是解包后的对象，失败时 [error] 是原因。 */
    private data class PlatformResponse(
        val data: JSONObject?,
        val error: String,
        val setCookie: List<String> = emptyList(),
        val code: Int = 0,
    ) {
        val ok: Boolean get() = error.isEmpty()
    }

    /** PoW 累计尝试预算。 */
    private class PowBudget(var remaining: Int)

    /**
     * 网页登录捕获体 → 可用账号。
     *
     * 先拿 cookie 换网关 Key，再读平台用户资料，两样都齐才返回账号。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val cookie = normalizeCookie(raw)
        if (cookie.isEmpty()) return null
        val issued = exchangeSessionForKey(cookie) ?: return null
        val profile = fetchProfile(cookie)
        val uid = profile.first.ifEmpty { "monkeycode-" + sha256Hex(cookie).take(6) }
        return Account(
            uid = uid,
            provider = id,
            nickname = profile.second.ifEmpty { nickname }.ifEmpty { displayName },
            accessToken = issued.first,
            refreshToken = cookie,
            extra = JSONObject().put("signing_secret", issued.second),
        )
    }

    /**
     * 账号密码登录（纯 API，不开窗）。
     *
     * 链路：captcha challenge → 本地解 PoW → redeem → password-login 拿会话 cookie，
     * 再走 [loginFromCookie] 换 Key。密码只进请求体，不进日志与返回值。
     *
     * 需要 UI 层提供账号 / 密码输入面板来调用；浏览器捕获 cookie 的路径不依赖它。
     */
    suspend fun loginWithPassword(email: String, password: String): Account? {
        val account = email.trim()
        if (account.isEmpty() || password.isEmpty()) return null
        val captchaToken = captchaToken() ?: return null
        val cookie = passwordLogin(account, password, captchaToken) ?: return null
        return loginFromCookie(cookie, "")
    }

    /** 把用户粘贴的 cookie 串归一成可直接放进 Cookie 头的值。 */
    private fun normalizeCookie(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        if (text.lowercase().startsWith("cookie:")) {
            text = text.substring("cookie:".length).trim()
        }
        if (text.isEmpty()) return ""
        val eq = text.indexOf('=')
        if (eq > 0) {
            val name = text.substring(0, eq).trim()
            if (name.isNotEmpty() && (name.first().isLetter() || name.first() == '_')) return text
        }
        val value = text.replace("\r", "").replace("\n", "").trim()
        if (value.isEmpty()) return ""
        return "$SESSION_COOKIE=$value"
    }

    /** 取账号里的网页会话 cookie，没有返回空串。 */
    private fun sessionCookieOf(account: Account): String =
        normalizeCookie(account.refreshToken)

    /** 取账号里的网关签名密钥，没有返回空串。 */
    private fun signingSecretOf(account: Account): String =
        account.extra.optString("signing_secret").trim()

    /** 平台站请求并解 `{code,data,message}` 信封。 */
    private suspend fun platformCall(
        cookie: String,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
    ): PlatformResponse = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url("$PLATFORM$path")
            .headers(platformHeaders(cookie).toHeaders())
        if (body == null) {
            builder.method(method, null)
        } else {
            builder.method(
                method,
                body.toString().toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA),
            )
        }
        try {
            val resp = Http.client.newCall(builder.build()).execute()
            val text = resp.body?.string().orEmpty()
            val status = resp.code
            val cookieHeaders = resp.headers.values("Set-Cookie")
            resp.close()
            if (status !in 200..299) {
                return@withContext PlatformResponse(null, "平台接口返回 HTTP $status", cookieHeaders)
            }
            if (text.trim().isEmpty()) {
                return@withContext PlatformResponse(JSONObject(), "", cookieHeaders)
            }
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext PlatformResponse(
                    null, "平台接口返回非 JSON 响应（HTTP $status）", cookieHeaders)
            val code = json.optInt("code", 0)
            if (code != 0) {
                val msg = json.optString("message").trim().ifEmpty { "业务码 $code" }
                return@withContext PlatformResponse(
                    null, "平台接口拒绝：$msg", cookieHeaders, code)
            }
            val data = json.opt("data") as? JSONObject ?: json
            return@withContext PlatformResponse(data, "", cookieHeaders)
        } catch (e: Exception) {
            RLog.e("MonkeyCode", "平台请求失败", e)
            return@withContext PlatformResponse(null, e.message ?: "网络错误")
        }
    }

    /** 用网页会话 cookie 换网关 Key，返回 (api_key, signing_secret)。 */
    private suspend fun exchangeSessionForKey(cookie: String): Pair<String, String>? {
        val res = platformCall(cookie, EP_EXCHANGE_KEY, "POST", JSONObject())
        if (!res.ok) {
            RLog.e("MonkeyCode", "换网关 Key 失败：${res.error}")
            return null
        }
        val apiKey = res.data?.optString("api_key").orEmpty().trim()
        val secret = res.data?.optString("signing_secret").orEmpty().trim()
        if (apiKey.isEmpty() || secret.isEmpty()) return null
        return apiKey to secret
    }

    /** 读平台用户资料，返回 (用户 id, 昵称)；读不到返回空对。 */
    private suspend fun fetchProfile(cookie: String): Pair<String, String> {
        val res = platformCall(cookie, EP_PROFILE)
        if (!res.ok) return "" to ""
        val user = res.data?.optJSONObject("user") ?: return "" to ""
        val uid = user.optString("id").trim()
        // 上游实际下发的是 `name`，两个都认，再兜 display_name / username。
        val name = listOf("nickname", "name", "display_name", "username")
            .firstNotNullOfOrNull { user.optString(it).trim().takeIf { v -> v.isNotEmpty() } }
            .orEmpty()
        return uid to name
    }

    /** 走 challenge → 解 PoW → redeem，拿 captcha_token。 */
    private suspend fun captchaToken(): String? {
        val res = platformCall("", EP_CHALLENGE, "POST", JSONObject())
        if (!res.ok) {
            RLog.e("MonkeyCode", "获取验证题失败：${res.error}")
            return null
        }
        val token = res.data?.optString("token").orEmpty().trim()
        val challenge = res.data?.optJSONObject("challenge")
        if (token.isEmpty() || challenge == null) return null
        val count = challenge.optInt("c", -1)
        val saltLength = challenge.optInt("s", -1)
        val targetLength = challenge.optInt("d", -1)
        // 这三个数字直接决定本地计算量，越界就不解。
        if (count < 1 || count > 500 || saltLength < 1 || saltLength > 256
            || targetLength < 1 || targetLength > 16
        ) {
            return null
        }
        val solutions = solveChallenge(token, count, saltLength, targetLength) ?: return null
        val redeem = platformCall(
            "", EP_REDEEM, "POST",
            JSONObject().put("token", token).put("solutions", JSONArray(solutions)),
        )
        if (!redeem.ok) {
            RLog.e("MonkeyCode", "提交验证答案失败：${redeem.error}")
            return null
        }
        val captchaToken = redeem.data?.optString("token").orEmpty().trim()
            .ifEmpty { redeem.data?.optString("captcha_token").orEmpty().trim() }
        return captchaToken.ifEmpty { null }
    }

    /** 账号密码换会话 cookie；失败返回 null。 */
    private suspend fun passwordLogin(email: String, password: String, captchaToken: String): String? {
        val res = platformCall(
            "", EP_PASSWORD_LOGIN, "POST",
            JSONObject()
                .put("email", email)
                .put("password", password)
                .put("captcha_token", captchaToken),
        )
        // 账号或密码不对时上游回 code 10606，只记原因不记密码。
        if (res.code == PASSWORDS_MISMATCH) {
            RLog.e("MonkeyCode", "登录失败：账号或密码不对")
            return null
        }
        if (!res.ok) {
            RLog.e("MonkeyCode", "登录失败：${res.error}")
            return null
        }
        val wanted = SESSION_COOKIE
        for (line in res.setCookie) {
            val first = line.substringBefore(";").trim()
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            if (first.substring(0, eq).trim() != wanted) continue
            val value = first.substring(eq + 1).trim()
            if (value.isNotEmpty()) return "$wanted=$value"
        }
        // 有些部署把会话放在 body 里，两条都认。
        val fallback = res.data?.optString("token").orEmpty().trim()
            .ifEmpty { res.data?.optString("session").orEmpty().trim() }
        return fallback.ifEmpty { null }
    }

    /** FNV-1a 32 位。 */
    private fun fnv1a32(data: String): Int {
        var hash = 2166136261L.toInt()
        for (i in data.indices) {
            hash = (hash xor data[i].code) * 16777619
        }
        return hash
    }

    /** 由 seed 派生 length 位十六进制串（平台的 xorshift32 变体）。 */
    private fun prng(seed: String, length: Int): String {
        var state = fnv1a32(seed)
        val sb = StringBuilder()
        while (sb.length < length) {
            state = (state xor (state shl 13))
            state = (state xor (state ushr 17))
            state = (state xor (state shl 5))
            sb.append(Integer.toUnsignedString(state, 16).padStart(8, '0'))
        }
        return sb.substring(0, length)
    }

    /** 解 c 道 PoW，返回与题号同序的解。 */
    private fun solveChallenge(
        token: String,
        count: Int,
        saltLength: Int,
        targetLength: Int,
    ): List<Int>? {
        val budget = PowBudget(MAX_POW_ATTEMPTS_TOTAL)
        val solutions = mutableListOf<Int>()
        try {
            for (i in 0 until count) {
                val ordinal = i + 1
                val target = prng("$token${ordinal}d", targetLength)
                val salt = prng("$token$ordinal", saltLength)
                solutions.add(solveOne(salt, target, budget))
            }
        } catch (e: Exception) {
            RLog.e("MonkeyCode", "解开验证题失败", e)
            return null
        }
        return solutions
    }

    /** 找最小的 n，使 sha256(salt + n) 的十六进制前缀等于 target。 */
    private fun solveOne(salt: String, target: String, budget: PowBudget): Int {
        var n = 0
        while (n < MAX_POW_ATTEMPTS_PER_QUESTION) {
            budget.remaining -= 1
            if (budget.remaining < 0) {
                throw IllegalStateException("验证题累计求解次数超预算，上游可能提高了难度")
            }
            if (sha256Hex(salt + n.toString()).startsWith(target)) return n
            n++
        }
        throw IllegalStateException("验证题单题求解超上限，上游可能提高了难度")
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    /**
     * 钱包额度。
     *
     * 端点：GET /api/v1/users/wallet
     * 字段：`balance` / `daily_token_balance` / `daily_token_limit`，单位千分之一积分。
     * `balance` 缺失判失败返回 null，不回落成 0（0 的语义是「已用光」）。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = sessionCookieOf(account)
        if (cookie.isEmpty()) return@withContext null
        val res = platformCall(cookie, EP_WALLET)
        if (!res.ok) return@withContext null
        val raw = res.data ?: return@withContext null
        val milli = raw.opt("balance")?.let { readNumber(it) } ?: return@withContext null
        val dailyBalance = raw.opt("daily_token_balance")?.let { readNumber(it) }
        val dailyLimit = raw.opt("daily_token_limit")?.let { readNumber(it) }
        val packages = mutableListOf<CreditPackage>()
        if (dailyBalance != null && dailyLimit != null && dailyLimit > 0) {
            val remaining = Math.round(dailyBalance) / 1000.0
            val total = Math.round(dailyLimit) / 1000.0
            packages.add(
                CreditPackage(
                    name = "每日额度",
                    remaining = remaining,
                    total = total,
                    used = (total - remaining).coerceAtLeast(0.0),
                    unit = "积分",
                )
            )
        }
        Credits(
            total = Math.round(milli) / 1000.0,
            unit = "积分",
            packages = packages,
        )
    }

    /** 把 number | string 收敛成有限数字，其余返回 null。 */
    private fun readNumber(value: Any?): Double? = when (value) {
        is Number -> value.toDouble().takeIf { it.isFinite() }
        is String -> runCatching { value.trim().toDouble() }
            .getOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    // ── 签到 ──────────────────────────────────────────────────────────

    /**
     * 每日签到。
     *
     * 先 GET 判 `checked_in`，已签直接回 AlreadyClaimed，不发写请求；
     * 未签走 challenge → 解 PoW → redeem → POST checkin。
     */
    override suspend fun checkin(account: Account): CheckinResult = withContext(Dispatchers.IO) {
        val cookie = sessionCookieOf(account)
        if (cookie.isEmpty()) {
            return@withContext CheckinResult.Failed("没有网页会话 cookie，无法签到")
        }
        val status = platformCall(cookie, EP_CHECKIN)
        if (status.ok && status.data?.optBoolean("checked_in") == true) {
            return@withContext CheckinResult.AlreadyClaimed
        }
        val challenge = platformCall(cookie, EP_CHALLENGE, "POST", JSONObject())
        if (!challenge.ok) {
            return@withContext CheckinResult.Failed("获取签到验证题失败：${challenge.error}")
        }
        val token = challenge.data?.optString("token").orEmpty().trim()
        val shape = challenge.data?.optJSONObject("challenge")
        if (token.isEmpty() || shape == null) {
            return@withContext CheckinResult.Failed("签到验证题报文形态不认识")
        }
        val count = shape.optInt("c", -1)
        val saltLength = shape.optInt("s", -1)
        val targetLength = shape.optInt("d", -1)
        if (count < 1 || count > 500 || saltLength < 1 || saltLength > 256
            || targetLength < 1 || targetLength > 16
        ) {
            return@withContext CheckinResult.Failed("签到验证题参数超出合理范围")
        }
        val solutions = solveChallenge(token, count, saltLength, targetLength)
            ?: return@withContext CheckinResult.Failed("解开签到验证题失败")
        val redeem = platformCall(
            cookie, EP_REDEEM, "POST",
            JSONObject().put("token", token).put("solutions", JSONArray(solutions)),
        )
        if (!redeem.ok) {
            return@withContext CheckinResult.Failed("提交签到验证答案失败：${redeem.error}")
        }
        val captchaToken = redeem.data?.optString("token").orEmpty().trim()
            .ifEmpty { redeem.data?.optString("captcha_token").orEmpty().trim() }
        if (captchaToken.isEmpty()) {
            return@withContext CheckinResult.Failed("签到验证没有通过，验证题可能已过期")
        }
        val done = platformCall(
            cookie, EP_CHECKIN, "POST",
            JSONObject().put("captcha_token", captchaToken),
        )
        if (!done.ok) {
            return@withContext CheckinResult.Failed("签到失败：${done.error}")
        }
        // 上游奖励字段原样上报；报文没给就是 0，不编造数值。
        val credit = readRewardedCredit(done.data) ?: 0.0
        CheckinResult.Claimed(credit = credit, unit = "积分")
    }

    /** 从签到响应里取本次到账积分，只认明确的奖励字段名。 */
    private fun readRewardedCredit(data: JSONObject?): Double? {
        if (data == null) return null
        for (key in listOf("credit", "credits", "reward", "reward_credit", "amount", "points")) {
            val v = readNumber(data.opt(key)) ?: continue
            if (v > 0) return v
        }
        return null
    }

    // ── 工具 ──────────────────────────────────────────────────────────

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun hmacSha256Hex(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
