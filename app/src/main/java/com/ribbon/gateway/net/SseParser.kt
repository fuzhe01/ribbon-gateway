package com.ribbon.gateway.net

import java.io.InputStream
import java.nio.charset.Charset

/**
 * Server-Sent Events 流式解析器。**全项目共用**。
 *
 * ## 为什么单独成模块
 * 旧项目（`ap-aggregator-open`）里 **13 个渠道各自实现了一遍 SSE 拆帧**，
 * 每家的行为还不一样：有的按 `\n\n` 切、有的按 `\r\n\r\n` 切，
 * 有的处理 `data: ` 前缀、有的不处理。结果是同一条上游流在不同渠道下
 * 解析出的内容不一致，排查时无法复现。
 *
 * SSE 的规范是**固定的**（W3C EventSource），没有理由让渠道各自解释。
 *
 * ## 规范要点
 * - 事件之间用**空行**分隔（`\n\n` 或 `\r\n\r\n`）
 * - 每条事件由若干行组成，行首 `data:` / `event:` / `id:` / `retry:` 是字段
 * - 连续多行 `data:` 要**用换行符拼接**（不是只取第一行）
 * - 行首 `:` 开头是注释，忽略（心跳保活用）
 * - 末尾可能有 `[DONE]` 标记，不是 JSON 内容
 *
 * ## 用法
 * ```kotlin
 * val parser = SseParser()
 * for (event in parser.parse(stream)) {
 *     if (event.isDone) break
 *     // event.data 就是去掉了 `data: ` 前缀的载荷
 * }
 * ```
 */
class SseParser {

    /** 一条 SSE 事件。 */
    data class Event(
        /** 数据载荷（去掉 `data: ` 前缀、多行已按换行拼接）。 */
        val data: String,
        /** `event:` 字段，如 `message` / `error`。空串表示未指定。 */
        val type: String = "",
        /** `id:` 字段，用于断线重连时的 `Last-Event-ID`。 */
        val id: String = "",
    ) {
        /** 是否是 `[DONE]` 终止标记。 */
        val isDone: Boolean get() = data.trim() == "[DONE]"

        /** 是否空事件（只有心跳注释或空 data）。 */
        val isEmpty: Boolean get() = data.isBlank()
    }

    /**
     * 按行迭代事件。
     *
     * 用 `Sequence` 而不是一次性读完 —— 流式响应是**逐帧到达**的，
     * 调用方拿到一个事件就可以立刻转发，不用等整个流结束。
     *
     * 读完最后一条会自动关闭流。
     */
    fun parse(stream: InputStream): Sequence<Event> = sequence {
        // UTF-8 是 SSE 的默认编码；`ISO_8859_1` 不会处理中文
        val reader = stream.bufferedReader(Charsets.UTF_8)
        try {
            val dataLines = ArrayList<String>()
            var eventType = ""
            var eventId = ""

            fun flush(): Event? {
                if (dataLines.isEmpty() && eventType.isEmpty() && eventId.isEmpty()) return null
                val e = Event(
                    data = dataLines.joinToString("\n"),
                    type = eventType,
                    id = eventId,
                )
                dataLines.clear()
                eventType = ""
                eventId = ""
                return e
            }

            for (line in reader.lineSequence()) {
                when {
                    // 空行 = 事件边界
                    line.isEmpty() -> {
                        flush()?.let { yield(it) }
                    }
                    // 注释行（心跳）：忽略，不产生事件
                    line.startsWith(":") -> Unit
                    // data 行
                    line.startsWith("data:") -> {
                        // 规范：去掉前缀后，如果紧跟一个空格再去掉一个空格
                        val v = line.removePrefix("data:")
                        dataLines.add(if (v.startsWith(" ")) v.substring(1) else v)
                    }
                    line.startsWith("event:") -> {
                        eventType = line.removePrefix("event:").trim()
                    }
                    line.startsWith("id:") -> {
                        eventId = line.removePrefix("id:").trim()
                    }
                    // 未知字段按规范忽略
                    else -> Unit
                }
            }
            // 流结束时如果还有未刷出的事件，补一条（有些上游末尾不带空行）
            flush()?.let { yield(it) }
        } finally {
            reader.close()
        }
    }

    /**
     * 把一次请求的非流式响应也喂进来（只有一条事件）。
     *
     * 用于上游可能返回普通 JSON 而不是 SSE 的情况。
     */
    fun parseSingle(text: String): Event = Event(data = text)
}

/**
 * 把 [SseParser.Event] 序列化成标准 OpenAI 格式的一行。
 *
 * 上游格式不统一：有的 `data: {json}`，有的直接 `{json}`，有的带 `event:` 前缀。
 * 网关要对外暴露一致的格式，所以在这里归一，而不是在每个渠道里各做一次。
 */
fun SseParser.Event.toOpenAiLine(): String = "data: $data\n\n"
