package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.core.RLog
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
 * TRAE（字节跳动）。
 *
 * ## 端点
 * - 对话：`POST https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat`
 *
 * ## 关键约束（对照 pack.js 实测）
 * 1. **鉴权头**：`Authorization: Cloud-IDE-JWT <token>`（不是 Bearer！）
 *    + X-Cloudide-Token + X-Ide-Token + X-Uid + X-App-Id + X-Ide-Version 等一整套 SOLO 头
 * 2. **请求体 SOLO 变换**：stream:true + function:"solo_work_lite" + config_name
 *    + content 转 [{type:"text",text:...}] 数组 + tool_calls 的 function→function_call
 * 3. **响应是私有 SSE**：event:output / event:token_usage / event:done / event:error
 *    需要渠道内转换成 OpenAI chunk 再交出
 */
object TraeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false, autoDailyGrant = true),
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "trae"
    override val displayName = "TRAE"
    override val vendor = "字节跳动"
    override val brandColor = 0xFF00BFA6
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "DeepSeek-V4-Flash-Official"

    private const val BASE = "https://trae-api-cn.mchost.guru"
    private const val EP_CHAT = "/api/agent/v3/llm_utils_chat"
    private const val FUNCTION = "solo_work_lite"

    /** SOLO 头：Cloud-IDE-JWT 而非 Bearer，加一整套设备指纹。 */
    private fun soloHeaders(account: Account): Map<String, String> {
        val uid = account.extra.optString("uid")
        val machineId = account.extra.optString("machine_id")
        val deviceId = account.extra.optString("device_id")
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", "text/event-stream")
            put("User-Agent", "TRAE-SOLO/1.0")
            put("Authorization", "Cloud-IDE-JWT ${account.accessToken}")
            put("X-Cloudide-Token", account.accessToken)
            put("X-Ide-Token", account.accessToken)
            put("X-Uid", uid)
            put("X-App-Id", "trae")
            put("X-App-Version", "default")
            put("X-Ide-Version", "1.107.1")
            put("X-Ide-Version-Code", "110701")
            put("X-App-Version-Code", "110701")
            put("X-Ide-Version-Type", "stable")
            put("X-Device-Type", "macos")
            put("X-OS-Version", "15.0")
            put("X-Device-Brand", "Apple")
            put("Request-Traffic-Type", "prod")
            if (machineId.isNotEmpty()) put("X-Machine-Id", machineId)
            if (deviceId.isNotEmpty()) put("X-Device-Id", deviceId)
        }
    }

    /** 请求体 SOLO 变换：content 转数组、tool_calls 改 function_call、加 function/config_name。 */
    private fun transformBody(body: JSONObject): JSONObject {
        val out = JSONObject(body.toString())
        out.put("stream", true)
        out.put("function", FUNCTION)
        val model = out.optString("model")
        val baseModel = if (model.contains("__")) model.split("__")[0] else model
        out.put("config_name", baseModel.ifEmpty { defaultModel })
        out.put("model", baseModel.ifEmpty { defaultModel })

        // content 转 [{type:"text",text:...}] 数组
        val msgs = out.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until msgs.length()) {
            val msg = msgs.getJSONObject(i)
            val content = msg.opt("content")
            if (content is String) {
                msg.put("content", JSONArray().put(JSONObject().put("type", "text").put("text", content)))
            }
            // assistant 的 tool_calls：function → function_call
            if (msg.optString("role") == "assistant") {
                val tcs = msg.optJSONArray("tool_calls")
                if (tcs != null) {
                    for (j in 0 until tcs.length()) {
                        val tc = tcs.getJSONObject(j)
                        val fn = tc.optJSONObject("function")
                        if (fn != null) {
                            tc.put("function_call", fn)
                            tc.remove("function")
                        }
                    }
                }
            }
        }
        return out
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val soloBody = transformBody(body)
        val raw = soloBody.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(soloHeaders(account).toHeaders())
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
                // TRAE 返回私有 SSE，需要转成 OpenAI 格式再交出
                val openAiStream = convertSoloToOpenAi(respBody.byteStream(), soloBody.optString("model"))
                ChatResult.Streaming(
                    stream = openAiStream,
                    contentType = "text/event-stream",
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("TRAE", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 把 TRAE 的私有 SSE 转成 OpenAI chunk 格式。
     *
     * SOLO 事件：
     * - event:output data:{"response":"增量","reasoning_content":"思考增量"}
     * - event:token_usage data:{"prompt_tokens":N,"completion_tokens":M}
     * - event:done data:{"finish_reason":"stop"}
     * - event:error data:{"code":4008,"message":"..."}
     */
    private fun convertSoloToOpenAi(stream: InputStream, model: String): InputStream {
        val parser = SseParser()
        val chunks = mutableListOf<String>()
        val id = "chatcmpl-trae-${System.currentTimeMillis()}"
        val created = System.currentTimeMillis() / 1000

        for (event in parser.parse(stream)) {
            when (event.type) {
                "output" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
                    val delta = JSONObject()
                    data.optString("response").takeIf { it.isNotEmpty() }?.let { delta.put("content", it) }
                    data.optString("reasoning_content").takeIf { it.isNotEmpty() }?.let { delta.put("reasoning_content", it) }
                    if (delta.length() > 0) {
                        val chunk = JSONObject()
                            .put("id", id).put("object", "chat.completion.chunk")
                            .put("created", created).put("model", model)
                            .put("choices", JSONArray().put(JSONObject()
                                .put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)))
                        chunks.add("data: $chunk\n\n")
                    }
                }
                "done" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull()
                    val reason = data?.optString("finish_reason", "stop") ?: "stop"
                    val chunk = JSONObject()
                        .put("id", id).put("object", "chat.completion.chunk")
                        .put("created", created).put("model", model)
                        .put("choices", JSONArray().put(JSONObject()
                            .put("index", 0).put("delta", JSONObject()).put("finish_reason", reason)))
                    chunks.add("data: $chunk\n\n")
                    chunks.add("data: [DONE]\n\n")
                }
                "error" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull()
                    val msg = data?.optString("message", "上游错误") ?: "上游错误"
                    val err = JSONObject().put("error", JSONObject()
                        .put("message", msg).put("type", "upstream_error"))
                    chunks.add("data: $err\n\n")
                    chunks.add("data: [DONE]\n\n")
                }
            }
        }
        return ByteArrayInputStream(chunks.joinToString("").toByteArray(Charsets.UTF_8))
    }

    override suspend fun credits(account: Account): Credits? = null
    override suspend fun checkin(account: Account): CheckinResult? = null
}
