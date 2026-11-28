package com.ribbon.gateway.data

import org.json.JSONObject
import com.ribbon.gateway.core.TimeSource

/**
 * 模型目录。
 *
 * 对照旧项目 ModelCatalog，只保留 UI 用到的成员：
 * - `allKeys()`：列出所有已缓存的模型 key
 * - `entryOf(provider, model)`：查单个模型的展示信息
 * - `beginFetch(provider)` / `put(ticket, models)`：异步拉取模型表
 *
 * 数据源是各渠道的 knownModels（Account.knownModels）。
 * 这里做一层缓存，避免每次 UI 刷新都重新拼。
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

    /** 模型表缓存有效期。上游加新模型不会让旧的失效，过期只是「可能已变」。 */
    private val TTL_MS = 6 * 60 * 60 * 1000L

    /** 模型 key 格式：`provider/model`。 */
    fun allKeys(): List<String> = synchronized(lock) {
        entries.keys.toList().sorted()
    }

    fun entryOf(provider: String, model: String): Entry? = synchronized(lock) {
        entries["$provider/$model"]
    }

    /**
     * 开始拉取某渠道的模型表。
     *
     * 返回 ticket，拉到结果后调 [put] 写入。
     * 拉取本身在渠道层做，这里只做缓存管理。
     */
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

    /**
     * 写入模型 id 列表（只有 id，没有元数据）。
     *
     * 与 [put] 的分工：那个吃上游返回的完整 JSON（有名字/上下文长度等）；
     * 这个只登记 id —— 有些渠道的模型列表接口只给 id 数组。
     * 已有条目的元数据保留，只补新 id；否则会把渠道写入的名字/费率抹掉。
     */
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

    /**
     * 某渠道已拉到的模型列表：model → Entry。
     *
     * 与 [allKeys] 的区别：这个按渠道分组，界面按渠道展开时用。
     */
    fun entriesOf(provider: String): Map<String, Entry> = synchronized(lock) {
        entries.filterKeys { it.startsWith("$provider/") }
            .mapKeys { it.key.removePrefix("$provider/") }
    }

    /**
     * 某渠道的模型列表是否还新鲜（在 TTL 内）。
     *
     * 过期的列表仍可用，只是标记为「可能已变」——
     * 上游加新模型不会让旧的失效，只是少了新的。
     */
    fun isFresh(provider: String): Boolean {
        val at = fetchedAt[provider] ?: return false
        return com.ribbon.gateway.core.TimeSource.millis() - at < TTL_MS
    }

}
