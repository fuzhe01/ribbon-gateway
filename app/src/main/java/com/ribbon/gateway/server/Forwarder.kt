package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import java.io.BufferedOutputStream
import org.json.JSONObject

/**
 * 上游转发：把请求发给渠道，把响应流回给客户端。
 *
 * ## 职责
 * - 调 [ChatChannel.chat] 发请求
 * - 成功时把 SSE 流逐帧转发给客户端
 * - 失败时归一错误格式
 *
 * ## 与旧项目的区别
 * 旧项目把转发逻辑塞在 `GatewayServer.forwardStream` / `forwardAsStream` 里，
 * 与 HTTP 服务、路由、统计混在一起。这里独立成类，只关心「怎么转」。
 */
class Forwarder {

    /**
     * 转发一次对话请求。
     *
     * @param channel 渠道实现（必须实现 [ChatChannel]）。
     * @param account 用哪个账号。
     * @param body OpenAI 格式的请求体。
     * @param out 客户端的输出流。
     */
    suspend fun forward(
        channel: ChatChannel,
        account: Account,
        body: JSONObject,
        out: BufferedOutputStream,
    ) {
        when (val result = channel.chat(account, body)) {
            is ChatResult.Streaming -> {
                // 上游可能回非流式 JSON（contentType 不是 event-stream）。
                // 那种情况不能当 SSE 拆帧，要原样读出来包成一条 data: 事件。
                val isSse = result.contentType?.contains("event-stream", ignoreCase = true) == true
                if (!isSse) {
                    val text = runCatching { result.stream.readBytes().toString(Charsets.UTF_8) }
                        .getOrDefault("")
                    runCatching { result.stream.close() }
                    val payload = text.toByteArray(Charsets.UTF_8)
                    val head = ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json; charset=utf-8\r\n" +
                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                    out.write(head); out.write(payload); out.flush()
                    return
                }
                // 写 SSE 响应头
                val head = ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
                out.write(head)
                out.flush()

                // 逐帧转发
                val parser = SseParser()
                try {
                    for (event in parser.parse(result.stream)) {
                        if (event.isDone) {
                            out.write("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                            break
                        }
                        if (!event.isEmpty) {
                            out.write("data: ${event.data}\n\n".toByteArray(Charsets.UTF_8))
                            out.flush()
                        }
                    }
                } catch (e: Exception) {
                    RLog.e("Forwarder", "流式转发中断", e)
                } finally {
                    runCatching { result.stream.close() }
                }
            }
            is ChatResult.Failed -> {
                // code=-1 表示没走到网络层（DNS/连接失败），对外映射成 502 Bad Gateway。
                // 直接拼 "HTTP/1.1 -1 Error" 是非法状态行，客户端会解析失败。
                val httpCode = if (result.code < 0) 502 else result.code
                val error = JSONObject().put("error", JSONObject()
                    .put("message", result.message)
                    .put("type", result.kind.name.lowercase())
                    .put("code", result.code))
                val payload = error.toString().toByteArray(Charsets.UTF_8)
                val head = ("HTTP/1.1 $httpCode Error\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
                out.write(head)
                out.write(payload)
                out.flush()
            }
        }
    }
}
