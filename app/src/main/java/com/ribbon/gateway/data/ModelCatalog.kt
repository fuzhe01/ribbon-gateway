package com.ribbon.gateway.data

import org.json.JSONObject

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
        val credits: String,
        val isFree: Boolean,
        val maxInputTokens: Int = 0,
        val maxOutputTokens: Int = 0,
        val supportsReasoning: Boolean = false,
        val supportsTools: Boolean = false,
        val supportsImages: Boolean = false,
    )

    data class FetchTicket(val provider: String)

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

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
            return any
        }
    }

    /** 清空某渠道的缓存。 */
    fun clear(provider: String) {
        synchronized(lock) {
            entries.keys.removeAll { it.startsWith("$provider/") }
        }
    }
}
