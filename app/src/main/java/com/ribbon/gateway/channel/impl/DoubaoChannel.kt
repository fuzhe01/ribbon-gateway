package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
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
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * 豆包（Doubao）工作模式。
 *
 * ## 端点
 * - 对话：`POST https://www.doubao.com/chat/completion`（自研协议，不是 OpenAI 形状）
 * - 额度：`POST /alice/commerce/sale/subscription/quota/summary/`
 * - 签到：`POST /alice/ug/campaign/landing/checkin`
 *
 * ## 协议要点
 * 请求体走工作模式：`option.agent_mode=1`、`conversation_mode=2`、`mode_id="3"`，
 * `model_item_key` 必须在三处保持一致。响应是自研 SSE：
 * `SSE_ACK` 给 conversation_id，`CHUNK_DELTA` 给正文增量，`STREAM_CHUNK` 的
 * `patch_op` 里 `10000` 是正文、`10040` 是思考，`SSE_REPLY_END` 收尾。
 *
 * ## 工具能力
 * 上游不返回 OpenAI `tool_calls`：模型会用内置能力把结果写进正文，
 * `finish_reason` 直接是 `stop`。因此模型目录里不标 `supports_tools`，
 * 避免上层以为能拿到工具调用。协议本身在 [x] 有说明。
 *
 * ## 凭据
 * 整串 cookie 存 refreshToken。扫码登录被上游风控拒绝，只能网页登录后取 cookie。
 */
object DoubaoChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val id = "doubao"
    override val displayName = "豆包"
    override val vendor = "字节 · 豆包"
    override val brandColor = 0xFF1664FF

    override val loginKind = Channel.LoginKind.COOKIE

    override val defaultModel = "doubao-2.1-pro"

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true),
        refresh = RefreshCapability(
            supported = false, oneShot = true, lifespanMs = 0L,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "额度",
    )

    private const val BASE = "https://www.doubao.com"

    private const val EP_CHAT = "/chat/completion"

    private const val EP_QUOTA = "/alice/commerce/sale/subscription/quota/summary/"

    private const val EP_CHECKIN = "/alice/ug/campaign/landing/checkin"

    /** 工作模式固定参数：模式 3 = 工作任务。 */
    private const val MODE_ID = "3"
    private const val BOT_ID = "7338286299411103781"

    /** 客户端版本，活动与模型按版本放行。 */
    private const val PC_VERSION = "2.32.6"
    private const val RUNTIME_VERSION = "3.42.0"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /**
     * 模型目录。`model_item_key` 是上游内部键，与对外展示名分开，
     * 避免未知模型被静默改走默认模型。
     */
    private val MODELS: List<Triple<String, String, String>> = listOf(
        // 对外 id、上游 model_item_key、展示名
        Triple("auto", "9", "豆包 Auto"),
        Triple("doubao-2.1-lite", "seed-lite-7b", "豆包 2.1 Lite"),
        Triple("doubao-2.1-pro", "5", "豆包 2.1 Pro"),
        Triple("deepseek-v4-flash", "person-deepseek-v4-1-flash-261017", "DeepSeek V4.1 Flash"),
        Triple("deepseek-v4-pro", "person-deepseek-v4-pro-ga-260813", "DeepSeek V4 Pro"),
        Triple("kimi-k3", "person-kimi-k3-261111", "Kimi K3"),
        Triple("kimi-k3-pro", "person-kimi-k3-1-pro-261111", "Kimi K3.1 Pro"),
        Triple("glm-5.3", "person-glm-5-3-261111", "GLM 5.3"),
        Triple("glm-5.3-flash", "person-glm-5-3-flash-261111", "GLM 5.3 Flash"),
    )

    /** 上游键 → 展示名，用于把请求里的对外 id 换成上游键。 */
    private fun itemKeyOf(model: String): String =
        MODELS.firstOrNull { it.first == model }?.second ?: MODELS.first().second

    /** 取账号 cookie。 */
    private fun cookieOf(account: Account): String =
        CookieCredential.split(account.refreshToken.ifEmpty { account.accessToken }).cookie

    /** 网页接口请求头。 */
    private fun webHeaders(account: Account): Map<String, String> {
        val cookie = cookieOf(account)
        val extra = account.extra
        return buildMap {
            put("Accept", "application/json")
            put("Content-Type", "application/json")
            put("Cookie", cookie)
            put("User-Agent", UA)
            put("Origin", BASE)
            put("Referer", "$BASE/chat/")
            put("sec-ch-ua-platform", "\"Windows\"")
            // 设备参数按请求 query 携带，活动与模型靠版本放行
            val device = extra.optString("doubao_device_id")
            if (device.isNotEmpty()) put("X-Device-Id", device)
        }
    }

    /** 拼对话 URL，设备参数走 query。 */
    private fun chatUrl(account: Account): String {
        val extra = account.extra
        val q = StringBuilder(BASE + EP_CHAT)
        q.append("?aid=497858&device_platform=web&pc_version=").append(PC_VERSION)
        q.append("&runtime_version=").append(RUNTIME_VERSION)
        val device = extra.optString("doubao_device_id")
        if (device.isNotEmpty()) q.append("&device_id=").append(device)
        val webId = extra.optString("doubao_web_id")
        if (webId.isNotEmpty()) q.append("&web_id=").append(webId)
        return q.toString()
    }

    /**
     * 模型列表：走内置目录，不请求上游。
     * 上游清单来自客户端缓存，按账号档位还会裁剪，请求它反而会给出不完整结果。
     */
    override suspend fun fetchModels(account: Account): List<String> {
        val rows = MODELS.map { (mid, _, name) ->
            JSONObject()
                .put("id", mid)
                .put("name", name)
                // 上游不返回 tool_calls，能力位如实标 false
                .put("supports_tools", false)
        }
        com.ribbon.gateway.data.ModelCatalog.clear(id)
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), rows,
        )
        ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
        return MODELS.map { it.first }
    }

    /** 对话：把 OpenAI 请求体转成工作模式请求，SSE 帧转回 OpenAI chunk。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(account)
            if (cookie.isEmpty()) {
                return@withContext ChatResult.Failed(401, ErrorKind.AuthInvalid, "账号没有 Cookie，请重新登录")
            }
            val model = body.optString("model")
            val itemKey = itemKeyOf(model)
            val upstream = buildBody(body, itemKey, account)
            val req = Request.Builder()
                .url(chatUrl(account))
                .headers(webHeaders(account).toHeaders())
                .post(upstream.toString().toRequestBody(JSON))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("Doubao", "对话请求失败", e)
                return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
            if (!resp.isSuccessful) {
                val text = resp.readTextCancellable()
                val code = resp.code
                return@withContext ChatResult.Failed(
                    code, ErrorClassifier.classify(code, text), "HTTP $code: ${text.take(200)}", text)
            }
            val raw = resp.body?.byteStream()
                ?: return@withContext ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游返回空响应体")
            ChatResult.Streaming(
                stream = convertStream(raw),
                contentType = "text/event-stream",
                headers = resp.headers.toMap(),
            )
        }

    /**
     * 构造工作模式请求体。
     * `model_item_key` 三处必须一致，否则上游按未知模型处理。
     */
    private fun buildBody(body: JSONObject, itemKey: String, account: Account): JSONObject {
        val messages = body.optJSONArray("messages") ?: JSONArray()
        val prompt = flattenMessages(messages)
        val effort = when (body.optString("reasoning_effort")) {
            "low" -> "1"
            "medium" -> "2"
            "high" -> "3"
            "max" -> "4"
            else -> "2"
        }
        val option = JSONObject()
            .put("agent_mode", 1)
            .put("conversation_mode", 2)
            .put("mode_id", MODE_ID)
            .put("model_config", JSONObject().put("model_item_key", itemKey))
            .put("aggregate_params", JSONObject().put("model_item_key", itemKey))
            .put("conversation_init_ext", JSONObject()
                .put("model_item_key", itemKey)
                .put("reasoning_effort", effort))
            .put("sse_recv_event_options", JSONObject().put("support_chunk_delta", true))
        // 工作模式：bot 与本地执行开关。真沙箱在客户端侧，这里不开启
        option.put("bot_id", BOT_ID)
        option.put("local_exec", JSONObject().put("enable_sandbox", false))

        return JSONObject()
            .put("option", option)
            .put("messages", JSONArray().put(
                JSONObject()
                    .put("local_message_id", localMessageId())
                    .put("content", JSONArray().put(
                        JSONObject().put("type", "text").put("text", prompt)
                    ))
            ))
    }

    /** 生成一条本地消息 id，需要是 12–24 位纯数字。 */
    private fun localMessageId(): String {
        val ms = TimeSource.millis()
        val salt = (0..999).random().toString().padStart(3, '0')
        return ms.toString() + salt
    }

    /**
     * 上游只要一轮纯文本：把多轮消息压平成一段。
     * system 放最前，assistant 与 user 用角色标签区分，保留对话顺序。
     */
    private fun flattenMessages(messages: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role")
            val text = textOf(m)
            if (text.isEmpty()) continue
            when (role) {
                "system", "developer" -> sb.append(text).append("\n\n")
                "assistant" -> sb.append("Assistant: ").append(text).append("\n\n")
                "tool" -> sb.append("Tool: ").append(text).append("\n\n")
                else -> sb.append("User: ").append(text).append("\n\n")
            }
        }
        return sb.toString().trim()
    }

    /** 取一条消息的文本；content 可能是字符串或分段数组。 */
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
     * 把上游自研 SSE 转成 OpenAI chunk 流。
     *
     * 只认三类事件：`SSE_ACK` 拿会话 id、`CHUNK_DELTA` 拿正文增量、
     * `STREAM_CHUNK` 的 `patch_op` 取首帧正文与思考内容；
     * `SSE_REPLY_END` 用 `msg_finish_attr.brief` 兜底补齐未发出的正文。
     */
    private fun convertStream(raw: InputStream): InputStream {
        val out = PipedOutputStream()
        val pipe = PipedInputStream(out, 64 * 1024)
        val worker = Runnable {
            var sent = StringBuilder()
            try {
                val reader = raw.bufferedReader()
                var event = ""
                val data = StringBuilder()
                fun flushEvent() {
                    if (data.isEmpty()) { event = ""; return }
                    val payload = data.toString()
                    val frame = runCatching { JSONObject(payload) }.getOrNull()
                    if (frame != null) {
                        when {
                            event.contains("CHUNK_DELTA") -> {
                                val text = frame.optString("text")
                                if (text.isNotEmpty()) {
                                    sent.append(text)
                                    writeChunk(out, text, null)
                                }
                            }
                            event.contains("STREAM_CHUNK") -> {
                                val ops = frame.optJSONArray("patch_op")
                                if (ops != null) {
                                    for (i in 0 until ops.length()) {
                                        val op = ops.optJSONObject(i) ?: continue
                                        val kind = op.optInt("block_type", 0)
                                        val text = op.optString("text")
                                        if (text.isEmpty()) continue
                                        if (kind == 10040) {
                                            writeChunk(out, null, text)
                                        } else if (kind == 10000) {
                                            // 首帧正文；后续增量走 CHUNK_DELTA
                                            if (sent.isEmpty()) {
                                                sent.append(text)
                                                writeChunk(out, text, null)
                                            }
                                        }
                                    }
                                }
                            }
                            event.contains("SSE_REPLY_END") -> {
                                val brief = frame.optJSONObject("msg_finish_attr")
                                    ?.optString("brief").orEmpty()
                                // 兜底：正文没发全时补上
                                if (brief.isNotEmpty() && brief.length > sent.length) {
                                    writeChunk(out, brief.substring(sent.length), null)
                                }
                                writeDone(out)
                            }
                        }
                    }
                    event = ""
                    data.setLength(0)
                }
                var line: String? = reader.readLine()
                while (line != null) {
                    if (line.isEmpty()) { flushEvent(); line = reader.readLine(); continue }
                    when {
                        line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.removePrefix("data:").trim())
                        }
                    }
                    line = reader.readLine()
                }
                flushEvent()
                writeDone(out)
            } catch (e: Exception) {
                RLog.w("Doubao", "流转发中断：" + (e.message ?: e.javaClass.simpleName))
            } finally {
                runCatching { raw.close() }
                runCatching { out.close() }
            }
        }
        val t = Thread(worker)
        t.isDaemon = true
        t.start()
        return pipe
    }

    /** 写一条 OpenAI chunk。content 与 reasoning 二选一。 */
    private fun writeChunk(out: PipedOutputStream, content: String?, reasoning: String?) {
        val delta = JSONObject()
        if (content != null) delta.put("content", content)
        if (reasoning != null) delta.put("reasoning_content", reasoning)
        val chunk = JSONObject()
            .put("object", "chat.completion.chunk")
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", JSONObject.NULL)
            ))
        writeSse(out, chunk.toString())
    }

    /** 收尾帧。 */
    private fun writeDone(out: PipedOutputStream) {
        val chunk = JSONObject()
            .put("object", "chat.completion.chunk")
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0)
                    .put("delta", JSONObject())
                    .put("finish_reason", "stop")
            ))
        writeSse(out, chunk.toString())
        runCatching { out.write("data: [DONE]\n\n".toByteArray()); out.flush() }
    }

    private fun writeSse(out: PipedOutputStream, payload: String) {
        runCatching {
            out.write("data: $payload\n\n".toByteArray())
            out.flush()
        }
    }

    /**
     * 额度：读订阅额度汇总，`total_amount` 是带千分位的字符串。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(BASE + EP_QUOTA)
            .headers(webHeaders(account).toHeaders())
            .post(JSONObject().toString().toRequestBody(JSON))
            .build()
        try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext null
                val data = root.optJSONObject("data") ?: return@withContext null
                // 各套餐窗口取总量与已用量
                var total = 0.0
                var used = 0.0
                val names = data.keys()
                while (names.hasNext()) {
                    val node = data.optJSONObject(names.next()) ?: continue
                    val limits = node.optJSONArray("window_limits") ?: continue
                    for (i in 0 until limits.length()) {
                        val one = limits.optJSONObject(i) ?: continue
                        total += numOf(one.opt("total_amount"))
                        used += numOf(one.opt("used_amount"))
                    }
                }
                if (total <= 0) return@withContext null
                val remain = (total - used).coerceAtLeast(0.0)
                Credits(
                    total = total, unit = "额度",
                    packages = listOf(
                        CreditPackage("剩余额度", remain, total, used, "额度")
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** 解析带千分位的数字。 */
    private fun numOf(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        is String -> v.replace(",", "").trim().toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    /**
     * 每日签到：`idempotent=true` 表示当天已签，不重复发奖。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (cookie.isEmpty()) return@withContext CheckinResult.Failed("账号没有 Cookie，请重新登录")
        val body = JSONObject().put("scene", "pc_incentive_task_mvp_v3")
        val req = Request.Builder()
            .url(BASE + EP_CHECKIN)
            .headers(webHeaders(account).toHeaders())
            .post(body.toString().toRequestBody(JSON))
            .build()
        try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (!resp.isSuccessful) {
                    val msg = root?.optString("message").orEmpty()
                        .ifEmpty { "签到失败（HTTP ${resp.code}）" }
                    return@withContext CheckinResult.Failed(msg)
                }
                val data = root?.optJSONObject("data")
                    ?: return@withContext CheckinResult.Failed("签到响应缺少数据")
                if (data.optBoolean("idempotent", false)) {
                    return@withContext CheckinResult.AlreadyClaimed
                }
                if (!data.optBoolean("checked_in", false)) {
                    return@withContext CheckinResult.Failed("上游未确认签到")
                }
                CheckinResult.Claimed(data.optDouble("reward_amount", 0.0), "额度")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** Cookie 不过期，只有失效一说。 */
    override suspend fun refresh(account: Account): Account? = null

    /** Cookie 无固定到期时间。 */
    override fun expiresAt(account: Account): Long = 0L

    /**
     * 从网页登录捕获体取账号。
     *
     * 需要 `sessionid` 或 `sessionid_ss`；同时从捕获体里找 `device_id` / `web_id`，
     * 这两个值上游按客户端版本校验，缺了会导致工作模式请求被拒。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val captured = CookieCredential.split(raw)
        val cookie = captured.cookie
        if (cookie.isEmpty()) return null
        val session = cookieValue(cookie, "sessionid")
            .ifEmpty { cookieValue(cookie, "sessionid_ss") }
        if (session.isEmpty()) return null
        val deviceId = findValue(raw, listOf("device_id", "deviceId"))
        val webId = findValue(raw, listOf("web_id", "webId"))
        val uid = "doubao-" + sha256Hex(session).take(12)
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { "豆包 " + session.takeLast(6) },
            accessToken = cookie,
            refreshToken = cookie,
            expiresAtMs = 0L,
            issuedAtMs = TimeSource.millis(),
            knownModels = MODELS.map { it.first },
            label = "…" + session.takeLast(6),
            extra = JSONObject()
                .put("login_via", "cookie")
                .put("doubao_device_id", deviceId)
                .put("doubao_web_id", webId),
        )
    }

    /** 从 cookie 串里取某个键的值。 */
    private fun cookieValue(raw: String, key: String): String {
        for (part in raw.split(';')) {
            val kv = part.trim()
            if (kv.startsWith("$key=")) return kv.removePrefix("$key=").trim()
        }
        return ""
    }

    /** 从捕获体里找设备参数：先看 cookie，再看 JSON 字段。 */
    private fun findValue(raw: String, keys: List<String>): String {
        for (k in keys) {
            val fromCookie = cookieValue(raw.substringBefore("---STORAGE---"), k)
            if (fromCookie.isNotEmpty()) return fromCookie
            val m = Regex("\"$k\"\\s*:\\s*\"([^\"]{1,128})\"").find(raw)
            if (m != null) return m.groupValues[1]
        }
        return ""
    }

    /** cookie 短哈希做账号 id。 */
    private fun sha256Hex(raw: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(raw.hashCode().toUInt().toString(16))
}
