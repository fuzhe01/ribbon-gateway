package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 腾讯元宝（Yuanbao）纯对话渠道。
 *
 * ## 端点
 * - 建会话：`POST /api/user/agent/conversation/create`
 * - 对话：`POST /api/chat/{chatId}`（自研 SSE，不是 OpenAI 形状）
 * - 清理：`POST /api/user/agent/conversation/v1/clear`
 *
 * ## 鉴权
 * 请求头必须带 `x-uskey`，该值由网页端请求携带、无法自行生成，
 * 只能网页登录后从请求里截取，整串存进账号。
 *
 * ## 工具能力
 * 上游没有 OpenAI `tool_calls`，模型目录标 `supports_tools: false`。
 * `-search` 变体通过 `supportFunctions: ["supportInternetSearch"]` 触发联网，
 * 检索结果由模型内嵌进正文，不单独返回来源列表。
 */
object YuanbaoChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val id = "yuanbao"
    override val displayName = "腾讯元宝"
    override val vendor = "腾讯 · 元宝"
    override val brandColor = 0xFF0052D9

    override val loginKind = Channel.LoginKind.COOKIE

    override val defaultModel = "hunyuan"

    override val capabilities = ChannelCapabilities(
        refresh = RefreshCapability(
            supported = false, oneShot = true, lifespanMs = 0L,
        ),
        supportsCredits = false,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "",
    )

    private const val BASE = "https://yuanbao.tencent.com"

    private const val EP_CREATE = "/api/user/agent/conversation/create"

    private const val EP_CHAT = "/api/chat/"

    private const val EP_CLEAR = "/api/user/agent/conversation/v1/clear"

    /** 默认智能体。 */
    private const val AGENT_ID = "naQivTmsDa"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /**
     * 模型目录：对外 id、上游 chatModelId、是否联网。
     * 搜索版与非搜索版是同一个上游模型，只差 `supportFunctions`。
     */
    private val MODELS: List<Triple<String, String, Boolean>> = listOf(
        Triple("hunyuan", "hunyuan_gpt_175B_0404", false),
        Triple("hunyuan-search", "hunyuan_gpt_175B_0404", true),
        Triple("hunyuan-t1", "hunyuan_t1", false),
        Triple("hunyuan-t1-search", "hunyuan_t1", true),
        Triple("deepseek-v3", "deep_seek_v3", false),
        Triple("deepseek-v3-search", "deep_seek_v3", true),
        Triple("deepseek-r1", "deep_seek", false),
        Triple("deepseek-r1-search", "deep_seek", true),
    )

    /** 取模型参数；未知模型回落默认。 */
    private fun modelOf(model: String): Triple<String, String, Boolean> =
        MODELS.firstOrNull { it.first == model } ?: MODELS.first()

    /** 账号 cookie。 */
    private fun cookieOf(account: Account): String =
        CookieCredential.split(account.refreshToken.ifEmpty { account.accessToken }).cookie

    /** 网页接口请求头；`x-uskey` 从账号里取。 */
    private fun webHeaders(account: Account): Map<String, String> {
        val cookie = cookieOf(account)
        val uskey = account.extra.optString("yuanbao_uskey")
        return buildMap {
            put("Accept", "application/json, text/plain, */*")
            put("Content-Type", "application/json")
            put("Cookie", cookie)
            put("User-Agent", UA)
            put("Origin", BASE)
            put("Referer", "$BASE/chat/$AGENT_ID")
            if (uskey.isNotEmpty()) put("x-uskey", uskey)
            // 网页端固定携带的渠道标识，缺了会被判非浏览器上下文
            put("x-source", "web")
            put("x-requested-with", "XMLHttpRequest")
        }
    }

    /**
     * 模型列表：内置目录，不请求上游。
     * 上游没有模型清单接口，联网开关是请求参数而非模型。
     */
    override suspend fun fetchModels(account: Account): List<String> {
        val rows = MODELS.map { (mid, _, _) ->
            JSONObject()
                .put("id", mid)
                .put("name", com.ribbon.gateway.data.ModelCatalog.prettyName(mid))
                // 上游不返回 tool_calls
                .put("supports_tools", false)
        }
        com.ribbon.gateway.data.ModelCatalog.clear(id)
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), rows,
        )
        return MODELS.map { it.first }
    }

    /** 对话：建会话后发一条 prompt，把上游 SSE 转成 OpenAI chunk。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) {
                return@withContext ChatResult.Failed(401, ErrorKind.AuthInvalid, "账号没有 Cookie，请重新登录")
            }
            if (account.extra.optString("yuanbao_uskey").isEmpty()) {
                return@withContext ChatResult.Failed(
                    401, ErrorKind.AuthInvalid,
                    "账号缺少 x-uskey，请重新网页登录后再试")
            }
            val (_, chatModelId, search) = modelOf(body.optString("model"))
            val chatId = try {
                createConversation(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext ChatResult.Failed(-1, ErrorKind.Unknown,
                    "建会话失败：" + (e.message ?: "未知错误"))
            }
            val prompt = flattenMessages(body.optJSONArray("messages") ?: JSONArray())
            val up = JSONObject()
                .put("model", "gpt_175B_0404")
                .put("prompt", prompt)
                .put("displayPrompt", prompt)
                .put("displayPromptType", 1)
                .put("plugin", "Adaptive")
                .put("agentId", AGENT_ID)
                .put("chatModelId", chatModelId)
                .put("supportHint", 1)
                .put("version", "v2")
            if (search) {
                up.put("supportFunctions", JSONArray().put("supportInternetSearch"))
            }
            val req = Request.Builder()
                .url(BASE + EP_CHAT + chatId)
                .headers(webHeaders(account).toHeaders())
                .post(up.toString().toRequestBody(JSON))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) {
                cleanupConversation(account, chatId)
                throw e
            } catch (e: Exception) {
                RLog.e("Yuanbao", "对话请求失败", e)
                cleanupConversation(account, chatId)
                return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
            if (!resp.isSuccessful) {
                val text = resp.readTextCancellable()
                val code = resp.code
                cleanupConversation(account, chatId)
                return@withContext ChatResult.Failed(
                    code, classify(code, text), "HTTP $code: ${text.take(200)}", text)
            }
            val stream = resp.body?.byteStream()
            if (stream == null) {
                cleanupConversation(account, chatId)
                return@withContext ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游返回空响应体")
            }
            ChatResult.Streaming(
                stream = convertStream(stream, account, chatId),
                contentType = "text/event-stream",
                headers = resp.headers.toMap(),
            )
        }

    /** 建会话，返回 chatId。 */
    private suspend fun createConversation(account: Account): String {
        val req = Request.Builder()
            .url(BASE + EP_CREATE)
            .headers(webHeaders(account).toHeaders())
            .post(JSONObject().put("agentId", AGENT_ID).toString().toRequestBody(JSON))
            .build()
        val text = Http.client.newCall(req).executeCancellable().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}：${body.take(120)}")
            }
            body
        }
        val id = runCatching { JSONObject(text) }.getOrNull()?.optString("id").orEmpty()
        if (id.isEmpty()) throw IllegalStateException("响应缺少会话 id")
        return id
    }

    /** 删掉临时会话，避免网页端会话列表膨胀。 */
    private fun cleanupConversation(account: Account, chatId: String) {
        runCatching {
            val req = Request.Builder()
                .url(BASE + EP_CLEAR)
                .headers(webHeaders(account).toHeaders())
                .post(JSONObject()
                    .put("conversationIds", JSONArray().put(chatId))
                    .put("uiOptions", JSONObject().put("noToast", true))
                    .toString().toRequestBody(JSON))
                .build()
            Http.client.newCall(req).execute().close()
        }
    }

    /** 多轮压平成单条 prompt。 */
    private fun flattenMessages(messages: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val text = textOf(m)
            if (text.isEmpty()) continue
            when (m.optString("role")) {
                "system", "developer" -> sb.append(text).append("\n\n")
                "assistant" -> sb.append("助手：").append(text).append("\n\n")
                else -> sb.append(text).append("\n\n")
            }
        }
        return sb.toString().trim()
    }

    /** 取一条消息的文本。 */
    private fun textOf(m: JSONObject): String {
        val c = m.opt("content") ?: return ""
        if (c is String) return c.trim()
        if (c is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until c.length()) {
                val part = c.optJSONObject(i) ?: continue
                val t = part.optString("text")
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString().trim()
        }
        return ""
    }

    /**
     * 上游 SSE 是 `data: {json}` 行；把每帧内容取出来转成 OpenAI chunk。
     * 正文优先取 `content`，没有就取增量 `msg`。
     */
    private fun convertStream(
        raw: java.io.InputStream,
        account: Account,
        chatId: String,
    ): java.io.InputStream {
        val out = java.io.PipedOutputStream()
        val pipe = java.io.PipedInputStream(out, 64 * 1024)
        val worker = Runnable {
            var sent = StringBuilder()
            try {
                val reader = raw.bufferedReader()
                var line: String? = reader.readLine()
                while (line != null) {
                    val t = line.trim()
                    if (t.startsWith("data:")) {
                        val payload = t.removePrefix("data:").trim()
                        if (payload == "[DONE]") {
                            writeDone(out)
                            break
                        }
                        val frame = runCatching { JSONObject(payload) }.getOrNull()
                        if (frame != null) {
                            val text = textOfFrame(frame)
                            if (text.isNotEmpty()) {
                                sent.append(text)
                                writeChunk(out, text)
                            }
                            if (frame.has("stopReason")) writeDone(out)
                        }
                    }
                    line = reader.readLine()
                }
                writeDone(out)
            } catch (e: Exception) {
                RLog.w("Yuanbao", "流转发中断：" + (e.message ?: e.javaClass.simpleName))
            } finally {
                runCatching { raw.close() }
                runCatching { out.close() }
                cleanupConversation(account, chatId)
            }
        }
        val th = Thread(worker)
        th.isDaemon = true
        th.start()
        return pipe
    }

    /** 从一帧里取正文文本。 */
    private fun textOfFrame(frame: JSONObject): String {
        // 直接给 content
        val content = frame.optString("content")
        if (content.isNotEmpty()) return content
        // 增量帧：message_list 里取最后一条 assistant 的新增文本
        val list = frame.optJSONArray("message_list") ?: return ""
        for (i in list.length() - 1 downTo 0) {
            val msg = list.optJSONObject(i) ?: continue
            val text = msg.optString("content")
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    /** 写一条 OpenAI chunk。 */
    private fun writeChunk(out: java.io.PipedOutputStream, content: String) {
        val chunk = JSONObject()
            .put("object", "chat.completion.chunk")
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0)
                    .put("delta", JSONObject().put("content", content))
                    .put("finish_reason", JSONObject.NULL)
            ))
        runCatching { out.write("data: $chunk\n\n".toByteArray()); out.flush() }
    }

    /** 收尾帧。 */
    private fun writeDone(out: java.io.PipedOutputStream) {
        val chunk = JSONObject()
            .put("object", "chat.completion.chunk")
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0)
                    .put("delta", JSONObject())
                    .put("finish_reason", "stop")
            ))
        runCatching {
            out.write("data: $chunk\n\n".toByteArray())
            out.write("data: [DONE]\n\n".toByteArray())
            out.flush()
        }
    }

    /** 错误分类。 */
    private fun classify(http: Int, text: String): ErrorKind {
        val lower = text.lowercase()
        if (http == 401 || lower.contains("uskey") || lower.contains("登录已失效")) {
            return ErrorKind.AuthInvalid
        }
        return ErrorClassifier.classify(http, text)
    }

    /** 网页 Cookie 不过期，只能失效后重登。 */
    override suspend fun refresh(account: Account): Account? = null

    override fun expiresAt(account: Account): Long = 0L

    /**
     * 从网页登录捕获体建账号。
     *
     * 必须同时拿到 cookie 与 `x-uskey`：后者来自请求头，WebView 捕获体里带 `---REQUESTS---` 段时才有。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val captured = CookieCredential.split(raw)
        val cookie = captured.cookie
        if (cookie.isEmpty()) return null
        val uskey = findHeader(raw, "x-uskey")
        val uid = "yuanbao-" + sha256Hex(cookie).take(12)
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { "元宝 " + uid.takeLast(6) },
            accessToken = cookie,
            refreshToken = cookie,
            expiresAtMs = 0L,
            issuedAtMs = TimeSource.millis(),
            knownModels = MODELS.map { it.first },
            label = "…" + uid.takeLast(6),
            extra = JSONObject()
                .put("login_via", "cookie")
                .put("yuanbao_uskey", uskey),
        )
    }

    /** 从捕获体里找某个请求头的值。 */
    private fun findHeader(raw: String, name: String): String {
        val re = Regex("(?i)[\"']?" + Regex.escape(name) + "[\"']?\\s*[:=]\\s*[\"']([^\"']{8,2048})[\"']")
        re.find(raw)?.let { return it.groupValues[1].trim() }
        // curl 形态：-H 'x-uskey: xxx'
        val re2 = Regex("(?i)" + Regex.escape(name) + ":\\s*([^\\s\"']{8,2048})")
        re2.find(raw)?.let { return it.groupValues[1].trim() }
        return ""
    }

    /** cookie 短哈希做账号 id。 */
    private fun sha256Hex(raw: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(raw.hashCode().toUInt().toString(16))
}
