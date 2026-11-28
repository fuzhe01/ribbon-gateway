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
 * 上游转发：把请求发给渠道，把响应流回给客户端。
 *
 * ## 职责
 * - 调 [ChatChannel.chat] 发请求
 * - 客户端要流式时把 SSE 流逐帧转发；客户端要非流式时把 SSE 聚合成一个 JSON
 * - 从上游 usage 提取 token 计数随结果回传
 * - 失败时只返回结构化结果，错误响应由调用方统一写（便于故障转移重试）
 */
class Forwarder {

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

    /**
     * 转发一次对话请求。
     *
     * 成功路径把响应写进 [out]；失败路径不写 [out]，由调用方决定重试或写错误。
     */
    suspend fun forward(
        channel: ChatChannel,
        account: Account,
        body: JSONObject,
        out: BufferedOutputStream,
    ): ForwardOutcome {
        val wantStream = body.optBoolean("stream", false)
        when (val result = channel.chat(account, body)) {
            is ChatResult.Streaming -> {
                // 上游可能回非流式 JSON（contentType 不是 event-stream），按普通 JSON 处理
                val isSse = result.contentType?.contains("event-stream", ignoreCase = true) == true
                if (!isSse) {
                    val text = try {
                        result.stream.readBytes().toString(Charsets.UTF_8)
                    } catch (e: Exception) {
                        runCatching { result.stream.close() }
                        RLog.e("Forwarder", "读取非流式响应失败", e)
                        return ForwardOutcome(false, 502, reason = "读取上游响应失败")
                    }
                    runCatching { result.stream.close() }
                    val parsed = runCatching { JSONObject(text) }.getOrNull()
                    // 200 里夹带 error JSON 的按失败处理，不当正文转发
                    if (parsed != null && parsed.has("error")) {
                        val kind = ErrorClassifier.classify(200, text)
                        val msg = parsed.optJSONObject("error")?.optString("message")
                            ?.takeIf { it.isNotEmpty() } ?: "上游返回错误"
                        return ForwardOutcome(false, 502, kind, msg)
                    }
                    val usage = parsed?.optJSONObject("usage")?.let { Usage.from(it) }
                    writeJsonResponse(out, text)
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
                // 写 SSE 响应头
                val head = ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
                out.write(head)
                out.flush()

                // 逐帧转发；带 usage 的帧顺手提取 token 计数
                val parser = SseParser()
                var interrupted = false
                var usage: Usage? = null
                try {
                    for (event in parser.parse(result.stream)) {
                        if (event.isDone) {
                            out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                            break
                        }
                        if (!event.isEmpty) {
                            if (event.data.contains("\"usage\"")) {
                                runCatching { JSONObject(event.data).optJSONObject("usage") }
                                    .getOrNull()?.let { usage = Usage.from(it) }
                            }
                            out.write("data: ${event.data}\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    }
                } catch (e: Exception) {
                    RLog.e("Forwarder", "流式转发中断", e)
                    interrupted = true
                } finally {
                    runCatching { result.stream.close() }
                }
                return ForwardOutcome(
                    !interrupted, 200,
                    reason = if (interrupted) "流式转发中断" else "",
                    promptTokens = usage?.prompt ?: 0L,
                    completionTokens = usage?.completion ?: 0L,
                    cachedTokens = usage?.cached ?: 0L,
                    totalTokens = usage?.total ?: 0L,
                    committed = true,
                )
            }
            is ChatResult.Failed -> {
                // code=-1 表示没走到网络层（DNS/连接失败），对外映射成 502
                val httpCode = if (result.code < 0) 502 else result.code
                return ForwardOutcome(false, httpCode, result.kind, result.message)
            }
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
                // 流里夹带的错误帧按失败返回，此时还没写客户端，可以换号重试
                if (frame.has("error")) {
                    val kind = ErrorClassifier.classify(200, event.data)
                    val msg = frame.optJSONObject("error")?.optString("message")
                        ?.takeIf { it.isNotEmpty() } ?: "上游返回错误"
                    return ForwardOutcome(false, 502, kind, msg)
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
        if (content.isEmpty() && reasoning.isEmpty() && usage == null) {
            return ForwardOutcome(false, 502, reason = "上游未返回内容")
        }
        val message = JSONObject().put("role", role).put("content", content.toString())
        if (reasoning.isNotEmpty()) message.put("reasoning_content", reasoning.toString())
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
        writeJsonResponse(out, completion.toString())
        val u = usage?.let { Usage.from(it) }
        return ForwardOutcome(
            true, 200, committed = true,
            promptTokens = u?.prompt ?: 0L,
            completionTokens = u?.completion ?: 0L,
            cachedTokens = u?.cached ?: 0L,
            totalTokens = u?.total ?: 0L,
        )
    }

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