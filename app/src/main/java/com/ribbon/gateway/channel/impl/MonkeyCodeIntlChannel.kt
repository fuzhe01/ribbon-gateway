package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.auth.CookieCredential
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

/**
 * MonkeyCode 国际（MonkeyCode 国际站）。
 *
 * 平台 `monkeycode-ai.net`，推理网关 `proxy.monkeycode-ai.net`，Anthropic 协议。
 * 凭据是国际站自己的网页会话 cookie 换出的网关 API Key。
 */
object MonkeyCodeIntlChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        // 续期未实现：未拿到官方续期端点。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        creditUnit = "积分",
        stickySession = false,
    )

    override val id = "monkeycode-intl"

    /** 复用 ic_ch_monkeycode：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_monkeycode"
    override val displayName = "MonkeyCode"
    override val region = Channel.Region.INTL
    override val vendor = "MonkeyCode 团队 · 国际"
    override val brandColor = 0xFF9B7CFF

    /** 网页登录。凭据是国际站自己的会话 cookie，登录后换网关 Key。 */
    override val loginKind = Channel.LoginKind.COOKIE

    /** 国际站网页会话 cookie 名（与国内站同名，但两边不通用）。 */
    private const val SESSION_COOKIE = "monkeycode_ai_session"

    /** 平台站域名。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://monkeycode-ai.net")

    /** 推理网关域名。 */
    private val GATEWAY: String
        get() = ChannelTuning.str(id, "gatewayHost", "https://proxy.monkeycode-ai.net")

    /** 对话路径。 */
    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/messages")

    /** 会话 cookie 换网关密钥。 */
    private val EP_API_KEYS: String
        get() = ChannelTuning.str(id, "epApiKeys", "/api/v1/users/ohmyagent/api-keys")

    /** 当前用户资料。 */
    private val EP_STATUS: String
        get() = ChannelTuning.str(id, "epStatus", "/api/v1/users/status")

    /** 钱包。 */
    private val EP_WALLET: String
        get() = ChannelTuning.str(id, "epWallet", "/api/v1/users/wallet")

    /** Anthropic 协议版本号。 */
    private val ANTHROPIC_VERSION: String
        get() = ChannelTuning.str(id, "anthropicVersion", "2023-06-01")

    /** 上游未给 max_tokens 时的补值（Anthropic 必填）。 */
    private const val DEFAULT_MAX_TOKENS = 8192

    private val JSON_MEDIA = "application/json".toMediaType()

    /** Anthropic 对话请求头。 */
    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "x-api-key" to account.accessToken,
        "anthropic-version" to ANTHROPIC_VERSION,
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val model = body.optString("model")
        val anthropic = buildAnthropicBody(body, model)
        val raw = anthropic.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url("$GATEWAY$EP_CHAT")
            .headers(headers(account).toHeaders())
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
                RLog.e("MonkeyCodeIntl", "请求失败", e)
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

    /** Anthropic SSE → OpenAI chunk 流。 */
    private class AnthropicSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val model: String,
    ) : InputStream() {

        private val id = "chatcmpl-monkeycode-intl-" + TimeSource.millis()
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

    /** 网页登录捕获体 → 账号：会话 cookie 换网关 Key，再读用户资料。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val cookie = sessionCookieOf(raw)
            if (cookie.isEmpty()) return@withContext null
            val key = platformData(cookie, EP_API_KEYS, JSONObject()) ?: return@withContext null
            val apiKey = key.optString("api_key")
            if (apiKey.isEmpty()) {
                RLog.w("MonkeyCodeIntl", "换网关密钥响应里没有 api_key")
                return@withContext null
            }
            val profile = platformData(cookie, EP_STATUS)
            val user = profile?.optJSONObject("user")
            val uid = user?.optString("id").orEmpty()
                .ifEmpty { "monkeycode-intl-" + sha256Hex(cookie).take(12) }
            val name = listOf("name", "nickname", "display_name", "username")
                .firstNotNullOfOrNull { k ->
                    user?.optString(k).orEmpty().takeIf { it.isNotEmpty() }
                }
                .orEmpty()
            Account(
                uid = uid,
                provider = id,
                nickname = name.ifEmpty { nickname },
                accessToken = apiKey,
                refreshToken = cookie,
                extra = JSONObject()
                    .put("login_via", "cookie")
                    .put("signing_secret", key.optString("signing_secret")),
            )
        }

    /** 额度查询：钱包余额与每日 token 额度。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext null
        val data = platformData(cookie, EP_WALLET) ?: return@withContext null
        if (!data.has("balance")) return@withContext null
        val milli = data.optDouble("balance", Double.NaN)
        if (milli.isNaN()) return@withContext null

        val packages = mutableListOf<CreditPackage>()
        if (data.has("daily_token_limit")) {
            val limit = data.optDouble("daily_token_limit", Double.NaN)
            if (!limit.isNaN() && limit > 0) {
                val used = data.optDouble("daily_token_balance", 0.0)
                packages.add(CreditPackage(
                    name = "每日额度",
                    remaining = (limit - used).coerceAtLeast(0.0),
                    total = limit,
                    used = used,
                    unit = "tokens",
                ))
            }
        }
        Credits(total = milli / 1000.0, unit = "积分", packages = packages)
    }

    /** 每日签到。上游验证题要本地解 PoW，本渠道未实现。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 取会话 cookie 串（只保留国际站认识的那一枚）。 */
    private fun sessionCookieOf(raw: String): String {
        val cookie = CookieCredential.split(raw).cookie
        val value = CookieCredential.cookieValue(cookie, SESSION_COOKIE)
        return if (value.isEmpty()) "" else "$SESSION_COOKIE=$value"
    }

    /** 取账号里存的会话 cookie。 */
    private fun cookieOf(account: Account): String =
        sessionCookieOf(account.refreshToken.ifEmpty { account.accessToken })

    /** 带会话 cookie 请求平台接口，返回信封里的 data 对象。 */
    private fun platformData(cookie: String, path: String, body: JSONObject? = null): JSONObject? {
        val builder = Request.Builder()
            .url(BASE + path)
            .header("Accept", "application/json")
            .header("Cookie", cookie)
        val req = if (body == null) builder.get().build()
        else builder.post(body.toString().toRequestBody(JSON_MEDIA)).build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    RLog.w("MonkeyCodeIntl", "平台接口 HTTP " + resp.code + " " + path)
                    return null
                }
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
                if (root.has("code") && root.optInt("code", 0) != 0) {
                    RLog.w("MonkeyCodeIntl", "平台接口失败 " + path + "：" + root.optString("message"))
                    return null
                }
                root.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.w("MonkeyCodeIntl", "平台接口请求失败 " + path + "：" + (e.message ?: "网络错误"))
            null
        }
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
