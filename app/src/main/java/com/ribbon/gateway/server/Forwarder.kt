package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import java.io.BufferedOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * 上游转发：调渠道 chat 发请求，流式逐帧转发 / 非流式聚合成 JSON，
 * 提取 usage 计数随结果回传；失败返回结构化结果，错误响应由调用方写。
 */
class Forwarder {

    /** 首帧超时看门狗：到期主动关流，解除底层阻塞读取。 */
    private val timeoutScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "forwarder-timeout").apply { isDaemon = true }
    }

    private fun scheduleStreamClose(
        stream: java.io.InputStream,
        delayMs: Long,
    ): java.util.concurrent.ScheduledFuture<*>? {
        if (delayMs <= 0L) return null
        return timeoutScheduler.schedule(
            { runCatching { stream.close() } },
            delayMs,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
    }

    /** 转发结果，调用方据此记录统计与决定是否换号重试。 */
    data class ForwardOutcome(
        val ok: Boolean,
        val httpCode: Int,
        val errorKind: com.ribbon.gateway.channel.ErrorKind? = null,
        val reason: String = "",
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val totalTokens: Long = 0L,
        /** 响应头已写给客户端。true 时不能再重试或补写错误响应。 */
        val committed: Boolean = false,
        /** 客户端断开导致的中止（写客户端 IOException），不是上游故障。 */
        val aborted: Boolean = false,
        /** 上游限流重置提示（秒）；写回冷却时取 min(该值, 本地上限)。 */
        val retryAfterSec: Long = 0L,
    )

    /** 上游 usage 计数。 */
    private data class Usage(
        val prompt: Long,
        val completion: Long,
        val cached: Long,
        val total: Long,
    ) {
        companion object {
            /** 从 usage JSON 提取计数，兼容 OpenAI 与 DeepSeek 的缓存字段。 */
            fun from(o: JSONObject): Usage {
                val prompt = o.optLong("prompt_tokens", 0L)
                val completion = o.optLong("completion_tokens", 0L)
                val cached = o.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens", 0L)
                    ?: o.optLong("prompt_cache_hit_tokens", 0L)
                val total = o.optLong("total_tokens", prompt + completion)
                return Usage(prompt, completion, cached, total)
            }
        }
    }

    /** 错误分类 → 对外 HTTP 码：载荷里没有原始状态码时按分类反推。 */
    private fun httpCodeOf(kind: com.ribbon.gateway.channel.ErrorKind): Int = when (kind) {
        com.ribbon.gateway.channel.ErrorKind.AuthInvalid -> 401
        com.ribbon.gateway.channel.ErrorKind.RateLimited,
        com.ribbon.gateway.channel.ErrorKind.ModelRateLimited,
        com.ribbon.gateway.channel.ErrorKind.Queued -> 429
        com.ribbon.gateway.channel.ErrorKind.Quota -> 402
        com.ribbon.gateway.channel.ErrorKind.PolicyBlocked -> 403
        else -> 502
    }

    /**
     * 上游业务码归一成合法 HTTP 状态码。
     *
     * 渠道会把上游业务码（如 TRAE 的 4001/2001）当 code 带出来，直接写进状态行
     * 会产出非法的 `HTTP/1.1 4001`，客户端解析即崩。只放行 100..599。
     */
    internal fun normalizeUpstreamStatus(code: Int): Int = normalizeStatus(code)

    companion object {
        /** 把任意业务码收敛成 100..599 内的合法 HTTP 状态码。 */
        @JvmStatic
        fun normalizeStatus(code: Int): Int {
            if (code in 100..599) return code
            return when {
                code >= 4000 && code < 5000 -> 400
                code >= 5000 && code < 6000 -> 502
                else -> 502
            }
        }
    }

    /**
     * 判定一帧/一段 JSON 是否错误载荷：error 对象、非空 error_code、
     * 或无 choices 时的非 0 数字 code。返回 (kind, message, httpCode)，非错误返回 null。
     * httpCode 优先取载荷自带的 4xx/5xx 状态码，否则按分类反推。
     */
    private fun errorPayloadOf(o: JSONObject, raw: String): Triple<com.ribbon.gateway.channel.ErrorKind, String, Int>? {
        val errObj = o.optJSONObject("error")
        val errorCode = o.optString("error_code").takeIf { it.isNotEmpty() && it != "null" }
        val bizCode = if (!o.has("choices") && o.has("code")) {
            when (val c = o.opt("code")) {
                is Number -> c.toInt().takeIf { it != 0 }
                is String -> c.trim().toIntOrNull()?.takeIf { it != 0 }
                else -> null
            }
        } else null
        if (errObj == null && errorCode == null && bizCode == null) return null
        val kind = ErrorClassifier.classify(200, raw)
        val msg = errObj?.optString("message")?.takeIf { it.isNotEmpty() }
            ?: o.optString("error_msg").takeIf { it.isNotEmpty() }
            ?: o.optString("message").takeIf { it.isNotEmpty() }
            ?: o.optString("msg").takeIf { it.isNotEmpty() }
            ?: "上游返回错误"
        val embedded = listOfNotNull(
            bizCode,
            (errObj?.opt("code") as? Number)?.toInt(),
            errObj?.optString("code")?.trim()?.toIntOrNull(),
            (o.opt("status") as? Number)?.toInt(),
            (o.opt("status_code") as? Number)?.toInt(),
        ).firstOrNull { it in 400..599 }
        return Triple(kind, msg, normalizeUpstreamStatus(embedded ?: httpCodeOf(kind)))
    }

    /**
     * 转发一次对话请求。
     *
     * 成功路径把响应写进 [out]；失败路径不写 [out]，由调用方决定重试或写错误。
     * [firstFrameTimeoutMs] 仅限制流式上游响应与首帧等待，首帧后不再限时。
     */
    suspend fun forward(
        channel: ChatChannel,
        account: Account,
        body: JSONObject,
        out: BufferedOutputStream,
        firstFrameTimeoutMs: Long = 0L,
    ): ForwardOutcome {
        val wantStream = body.optBoolean("stream", false)
        val startedAt = TimeSource.millis()
        val result = if (wantStream && firstFrameTimeoutMs > 0L) {
            kotlinx.coroutines.withTimeoutOrNull(firstFrameTimeoutMs) {
                channel.chat(account, body)
            }
        } else {
            channel.chat(account, body)
        }
        if (result == null) {
            return ForwardOutcome(false, 504, reason = "上游响应超时")
        }
        // 非流式读取受外层总时限控制：Job 结束时关闭上游流，读完后解绑
        val nonStreamBinding = (result as? ChatResult.Streaming)
            ?.takeIf { !wantStream }
            ?.let { streaming ->
                kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                    ?.invokeOnCompletion { runCatching { streaming.stream.close() } }
            }
        try {
        when (result) {
            is ChatResult.Streaming -> {
                // 上游可能回非流式 JSON（contentType 不是 event-stream），按普通 JSON 处理
                val isSse = result.contentType?.contains("event-stream", ignoreCase = true) == true
                if (!isSse) {
                    val left = firstFrameTimeoutMs - (TimeSource.millis() - startedAt)
                    val closeTask = if (wantStream && firstFrameTimeoutMs > 0L)
                        scheduleStreamClose(result.stream, left) else null
                    val text = try {
                        if (wantStream && firstFrameTimeoutMs > 0L) {
                            kotlinx.coroutines.withTimeoutOrNull(left.coerceAtLeast(1L)) {
                                result.stream.readBytes().toString(Charsets.UTF_8)
                            }
                        } else {
                            result.stream.readBytes().toString(Charsets.UTF_8)
                        }
                    } catch (e: Exception) {
                        runCatching { result.stream.close() }
                        if (wantStream && firstFrameTimeoutMs > 0L &&
                            TimeSource.millis() - startedAt >= firstFrameTimeoutMs
                        ) {
                            return ForwardOutcome(false, 504, reason = "上游首帧超时")
                        }
                        RLog.e("Forwarder", "读取非流式响应失败", e)
                        return ForwardOutcome(false, 502, reason = "读取上游响应失败")
                    }
                    closeTask?.cancel(false)
                    if (text == null) {
                        runCatching { result.stream.close() }
                        return ForwardOutcome(false, 504, reason = "上游首帧超时")
                    }
                    runCatching { result.stream.close() }
                    val parsed = runCatching { JSONObject(text) }.getOrNull()
                    // 200 里夹带错误 JSON（error / error_code / 非 0 code）按失败处理，不当正文转发
                    val errPayload = parsed?.let { errorPayloadOf(it, text) }
                    if (errPayload != null) {
                        return ForwardOutcome(false, errPayload.third, errPayload.first, errPayload.second)
                    }
                    // 空体或非 JSON：不能当成功正文交给客户端
                    if (parsed == null) {
                        return ForwardOutcome(false, 502, reason = "上游返回了无法识别的内容")
                    }
                    val usage = parsed.optJSONObject("usage")?.let { Usage.from(it) }
                    try {
                        writeJsonResponse(out, text)
                    } catch (io: java.io.IOException) {
                        RLog.w("Forwarder", "客户端断开，停止转发")
                        return clientAbortOutcome(usage)
                    }
                    return ForwardOutcome(
                        true, 200, committed = true,
                        promptTokens = usage?.prompt ?: 0L,
                        completionTokens = usage?.completion ?: 0L,
                        cachedTokens = usage?.cached ?: 0L,
                        totalTokens = usage?.total ?: 0L,
                    )
                }
                // 客户端要非流式：把上游 SSE 聚合成一个 chat.completion JSON
                if (!wantStream) {
                    return aggregate(result, body, out)
                }
                // SSE 响应头延迟到首帧写出：首帧前的错误还能换号重试。
                val head = ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)

                // 逐帧转发；带 usage 的帧顺手提取 token 计数。
                // 首帧前先判错：还没写响应头时错误可换号重试；写出后只能透传并标失败。
                val parser = SseParser()
                val events = parser.parse(result.stream).iterator()
                val firstLeft = firstFrameTimeoutMs - (TimeSource.millis() - startedAt)
                val firstCloseTask = if (firstFrameTimeoutMs > 0L)
                    scheduleStreamClose(result.stream, firstLeft) else null
                val firstEvent = try {
                    if (firstFrameTimeoutMs > 0L) {
                        kotlinx.coroutines.withTimeoutOrNull(firstLeft.coerceAtLeast(1L)) {
                            while (events.hasNext()) {
                                val e = events.next()
                                if (e.isDone || !e.isEmpty) return@withTimeoutOrNull e
                            }
                            null
                        }
                    } else null
                } catch (e: Exception) {
                    runCatching { result.stream.close() }
                    if (firstFrameTimeoutMs > 0L &&
                        TimeSource.millis() - startedAt >= firstFrameTimeoutMs
                    ) {
                        return ForwardOutcome(false, 504, reason = "上游首帧超时")
                    }
                    RLog.e("Forwarder", "读取上游首帧失败", e)
                    return ForwardOutcome(false, 502, reason = "读取上游首帧失败")
                }
                firstCloseTask?.cancel(false)
                if (firstFrameTimeoutMs > 0L && firstEvent == null) {
                    runCatching { result.stream.close() }
                    return ForwardOutcome(false, 504, reason = "上游首帧超时")
                }
                var interrupted = false
                var clientGone = false
                var headWritten = false
                var doneSeen = false
                var failKind: com.ribbon.gateway.channel.ErrorKind? = null
                var failReason = ""
                var contentAfterError = false
                var usage: Usage? = null
                try {
                    val eventSequence = sequence {
                        if (firstEvent != null) yield(firstEvent)
                        while (events.hasNext()) yield(events.next())
                    }
                    for (event in eventSequence) {
                        if (event.isDone) {
                            doneSeen = true
                            if (!headWritten) {
                                out.write(head)
                                headWritten = true
                            }
                            out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                            break
                        }
                        if (!event.isEmpty) {
                            val frame = runCatching { JSONObject(event.data) }.getOrNull()
                            if (frame != null) {
                                frame.optJSONObject("usage")?.let { usage = Usage.from(it) }
                                val errPayload = errorPayloadOf(frame, event.data)
                                if (errPayload != null && !headWritten) {
                                    // 错误先到且未写头：按失败返回，调用方换号
                                    return ForwardOutcome(
                                        false, errPayload.third, errPayload.first, errPayload.second,
                                    )
                                }
                                if (errPayload != null) {
                                    failKind = errPayload.first
                                    failReason = errPayload.second
                                    contentAfterError = false
                                } else if (failKind != null && frame.has("choices")) {
                                    // 错误帧之后又来了正常内容，正常 [DONE] 结束则不算账号故障
                                    contentAfterError = true
                                }
                            }
                            // 写客户端与读上游分开捕获：写失败 = 客户端断开（中止）
                            try {
                                if (!headWritten) {
                                    out.write(head)
                                    out.flush()
                                    headWritten = true
                                }
                                out.write("data: ${event.data}\n\n".toByteArray(Charsets.UTF_8))
                                out.flush()
                            } catch (io: java.io.IOException) {
                                RLog.w("Forwarder", "客户端断开，停止转发")
                                clientGone = true
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    RLog.e("Forwarder", "流式转发中断", e)
                    interrupted = true
                } finally {
                    runCatching { result.stream.close() }
                }
                if (!headWritten) {
                    // 上游一帧都没给：未写客户端，按失败处理可换号
                    return ForwardOutcome(false, 502, reason = "上游未返回内容")
                }
                if (clientGone) {
                    return ForwardOutcome(
                        false, 200, reason = "客户端断开",
                        promptTokens = usage?.prompt ?: 0L,
                        completionTokens = usage?.completion ?: 0L,
                        cachedTokens = usage?.cached ?: 0L,
                        totalTokens = usage?.total ?: 0L,
                        committed = true, aborted = true,
                    )
                }
                // 上游没发 [DONE] 就断流：补一个终止标记，客户端不用干等
                if (!interrupted && !doneSeen) {
                    runCatching {
                        out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
                // 中途错误但后续有正常内容并正常结束：视为恢复，不写账号健康
                if (doneSeen && contentAfterError) {
                    failKind = null
                    failReason = ""
                }
                val ok = !interrupted && failKind == null
                return ForwardOutcome(
                    ok, 200,
                    errorKind = failKind,
                    reason = when {
                        interrupted -> "流式转发中断"
                        failKind != null -> failReason
                        else -> ""
                    },
                    promptTokens = usage?.prompt ?: 0L,
                    completionTokens = usage?.completion ?: 0L,
                    cachedTokens = usage?.cached ?: 0L,
                    totalTokens = usage?.total ?: 0L,
                    committed = true,
                )
            }
            is ChatResult.Failed -> {
                // code<0 表示没走到网络层（DNS/连接失败）；上游业务码归一成合法 HTTP 码
                val httpCode = if (result.code < 0) 502 else normalizeUpstreamStatus(result.code)
                // Retry-After 可能是秒数或 HTTP 日期，只认纯数字秒
                val raSec = result.retryAfter?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                return ForwardOutcome(false, httpCode, result.kind, result.message,
                    retryAfterSec = raSec)
            }
        }
        } finally {
            nonStreamBinding?.dispose()
        }
    }

    /**
     * 把上游 SSE 帧聚合成一个 OpenAI chat.completion JSON 写给客户端。
     * content 逐帧拼接，usage 取最后一个带 usage 的帧。
     */
    private fun aggregate(
        result: ChatResult.Streaming,
        body: JSONObject,
        out: BufferedOutputStream,
    ): ForwardOutcome {
        val parser = SseParser()
        val content = StringBuilder()
        val reasoning = StringBuilder()
        // tool_calls 增量按 index 合并：id/name 取首个非空，arguments 逐段拼接。
        val toolIds = LinkedHashMap<Int, String>()
        val toolNames = LinkedHashMap<Int, String>()
        val toolArgs = LinkedHashMap<Int, StringBuilder>()
        var id = ""
        var model = body.optString("model")
        var created = 0L
        var role = "assistant"
        var finishReason = "stop"
        var usage: JSONObject? = null
        try {
            for (event in parser.parse(result.stream)) {
                if (event.isDone) break
                if (event.isEmpty) continue
                val frame = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
                // 流里夹带的错误帧（error / error_code / 非 0 code）按失败返回，
                // 此时还没写客户端，可以换号重试
                val errPayload = errorPayloadOf(frame, event.data)
                if (errPayload != null) {
                    return ForwardOutcome(false, errPayload.third, errPayload.first, errPayload.second)
                }
                if (id.isEmpty()) id = frame.optString("id")
                frame.optString("model").takeIf { it.isNotEmpty() }?.let { model = it }
                if (created == 0L) created = frame.optLong("created")
                frame.optJSONObject("usage")?.let { usage = it }
                val choice = frame.optJSONArray("choices")?.optJSONObject(0) ?: continue
                val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
                if (delta != null) {
                    delta.optString("role").takeIf { it.isNotEmpty() }?.let { role = it }
                    content.append(delta.optString("content"))
                    reasoning.append(delta.optString("reasoning_content"))
                    delta.optJSONArray("tool_calls")?.let { calls ->
                        for (i in 0 until calls.length()) {
                            val tc = calls.optJSONObject(i) ?: continue
                            val idx = tc.optInt("index", i)
                            tc.optString("id").takeIf { it.isNotEmpty() }
                                ?.let { toolIds.putIfAbsent(idx, it) }
                            val fn = tc.optJSONObject("function")
                            fn?.optString("name")?.takeIf { it.isNotEmpty() }
                                ?.let { toolNames.putIfAbsent(idx, it) }
                            val argPart = fn?.optString("arguments").orEmpty()
                            if (argPart.isNotEmpty()) {
                                toolArgs.getOrPut(idx) { StringBuilder() }.append(argPart)
                            } else {
                                toolArgs.putIfAbsent(idx, StringBuilder())
                            }
                        }
                    }
                }
                choice.optString("finish_reason")
                    .takeIf { it.isNotEmpty() && it != "null" }?.let { finishReason = it }
            }
        } catch (e: Exception) {
            RLog.e("Forwarder", "聚合读取上游流失败", e)
            return ForwardOutcome(false, 502, reason = "读取上游响应失败")
        } finally {
            runCatching { result.stream.close() }
        }
        if (content.isEmpty() && reasoning.isEmpty() && usage == null && toolArgs.isEmpty()) {
            return ForwardOutcome(false, 502, reason = "上游未返回内容")
        }
        val message = JSONObject().put("role", role)
        // 有 tool_calls 时 content 按 OpenAI 惯例置 null，无内容时给空串
        if (toolArgs.isNotEmpty()) {
            message.put("content", JSONObject.NULL)
        } else {
            message.put("content", content.toString())
        }
        if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
        if (toolArgs.isNotEmpty()) {
            val calls = JSONArray()
            toolArgs.keys.sorted().forEach { idx ->
                calls.put(JSONObject()
                    .put("id", toolIds[idx] ?: ("call_" + idx))
                    .put("type", "function")
                    .put("function", JSONObject()
                        .put("name", toolNames[idx].orEmpty())
                        .put("arguments", toolArgs[idx]?.toString().orEmpty())))
            }
            message.put("tool_calls", calls)
            // 上游没给 finish_reason 时按工具调用收尾
            if (finishReason == "stop") finishReason = "tool_calls"
        }
        val completion = JSONObject()
            .put("id", id.ifEmpty { "chatcmpl-" + java.util.UUID.randomUUID() })
            .put("object", "chat.completion")
            .put("created", if (created > 0L) created else TimeSource.millis() / 1000)
            .put("model", model)
            .put("choices", JSONArray().put(
                JSONObject().put("index", 0).put("message", message)
                    .put("finish_reason", finishReason)
            ))
        usage?.let { completion.put("usage", it) }
        val u = usage?.let { Usage.from(it) }
        try {
            writeJsonResponse(out, completion.toString())
        } catch (io: java.io.IOException) {
            RLog.w("Forwarder", "客户端断开，停止转发")
            return clientAbortOutcome(u)
        }
        return ForwardOutcome(
            true, 200, committed = true,
            promptTokens = u?.prompt ?: 0L,
            completionTokens = u?.completion ?: 0L,
            cachedTokens = u?.cached ?: 0L,
            totalTokens = u?.total ?: 0L,
        )
    }

    /** 非流式写客户端时断开，与 SSE 使用同一 committed/aborted 口径。 */
    private fun clientAbortOutcome(usage: Usage?) = ForwardOutcome(
        false, 200, reason = "客户端断开",
        promptTokens = usage?.prompt ?: 0L,
        completionTokens = usage?.completion ?: 0L,
        cachedTokens = usage?.cached ?: 0L,
        totalTokens = usage?.total ?: 0L,
        committed = true, aborted = true,
    )

    /** 写一个 200 JSON 响应。 */
    private fun writeJsonResponse(out: BufferedOutputStream, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        val head = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.write(payload)
        out.flush()
    }
}