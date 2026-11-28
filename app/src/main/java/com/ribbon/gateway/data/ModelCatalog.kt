package com.ribbon.gateway.data

import org.json.JSONObject
import com.ribbon.gateway.core.TimeSource

/**
 * 模型目录缓存：列出模型 key、查展示信息、登记异步拉取结果。
 * 数据源是各渠道的 knownModels，缓存避免每次 UI 刷新重新拼。
 */
object ModelCatalog {

    data class Entry(
        val name: String,
        /** 上游标的额度提示（如「免费」「10 次/天」）。空串 = 未标注。 */
        val credits: String = "",
        /** 是否免费额度。false = 未知或收费。 */
        val isFree: Boolean = false,
        val maxInputTokens: Int = 0,
        val maxOutputTokens: Int = 0,
        val supportsReasoning: Boolean = false,
        val supportsTools: Boolean = false,
        val supportsImages: Boolean = false,
    )

    data class FetchTicket(val provider: String)

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

    /** 各渠道最近一次拉取成功的时刻（毫秒）。用于 [isFresh] 判 TTL。 */
    private val fetchedAt = mutableMapOf<String, Long>()

    /** 模型表缓存有效期；过期只标「可能已变」，旧列表仍可用。 */
    private val TTL_MS = 6 * 60 * 60 * 1000L

    /** 模型 key 格式：`provider/model`。 */
    fun allKeys(): List<String> = synchronized(lock) {
        entries.keys.toList().sorted()
    }

    fun entryOf(provider: String, model: String): Entry? = synchronized(lock) {
        entries["$provider/$model"]
    }

    /** 开始拉取某渠道的模型表；拉取在渠道层做，结果用 [put] 写入。 */
    fun beginFetch(provider: String): FetchTicket = FetchTicket(provider)

    /** 写入拉取结果。 */
    fun put(ticket: FetchTicket, models: List<JSONObject>): Boolean {
        synchronized(lock) {
            var any = false
            for (m in models) {
                val id = m.optString("id")
                if (id.isEmpty()) continue
                val entry = Entry(
                    name = m.optString("name", id),
                    credits = m.optString("credits", ""),
                    isFree = m.optBoolean("free", false),
                    maxInputTokens = m.optInt("max_input_tokens", 0),
                    maxOutputTokens = m.optInt("max_output_tokens", 0),
                    supportsReasoning = m.optBoolean("supports_reasoning", false),
                    supportsTools = m.optBoolean("supports_tools", false),
                    supportsImages = m.optBoolean("supports_images", false),
                )
                entries["${ticket.provider}/$id"] = entry
                any = true
            }
            if (any) fetchedAt[ticket.provider] = com.ribbon.gateway.core.TimeSource.millis()
            return any
        }
    }

    /** 只登记模型 id（无元数据的渠道用）；已有条目的元数据保留。 */
    fun putIds(ticket: FetchTicket, ids: List<String>): Boolean {
        synchronized(lock) {
            var any = false
            for (id in ids) {
                if (id.isEmpty()) continue
                val key = "${ticket.provider}/$id"
                if (entries.containsKey(key)) continue
                entries[key] = Entry(name = id)
                any = true
            }
            if (any) fetchedAt[ticket.provider] = com.ribbon.gateway.core.TimeSource.millis()
            return any
        }
    }

    /** 清空某渠道的缓存。 */
    fun clear(provider: String) {
        synchronized(lock) {
            entries.keys.removeAll { it.startsWith("$provider/") }
        }
    }

    /** 某渠道已拉到的模型列表：model → Entry，按渠道分组供界面展开。 */
    fun entriesOf(provider: String): Map<String, Entry> = synchronized(lock) {
        entries.filterKeys { it.startsWith("$provider/") }
            .mapKeys { it.key.removePrefix("$provider/") }
    }

    /** 某渠道的模型列表是否在 TTL 内；过期仍可用，只标「可能已变」。 */
    fun isFresh(provider: String): Boolean {
        val at = fetchedAt[provider] ?: return false
        return com.ribbon.gateway.core.TimeSource.millis() - at < TTL_MS
    }

}
