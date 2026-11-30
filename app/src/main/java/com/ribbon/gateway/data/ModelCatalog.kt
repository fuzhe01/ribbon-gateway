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

    data class FetchTicket(val provider: String, val generation: Long)

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

    /** 各渠道最近一次拉取成功的时刻（毫秒）。用于 [isFresh] 判 TTL。 */
    private val fetchedAt = mutableMapOf<String, Long>()

    /** 各渠道当前拉取序号；旧序号的响应不再入库。 */
    private val fetchGenerations = mutableMapOf<String, Long>()

    /** 模型表缓存有效期；过期只标「可能已变」，旧列表仍可用。 */
    private val TTL_MS = 6 * 60 * 60 * 1000L

    /** 模型 key 格式：`provider/model`。 */
    fun allKeys(): List<String> = synchronized(lock) {
        entries.keys.toList().sorted()
    }

    fun entryOf(provider: String, model: String): Entry? = synchronized(lock) {
        entries["$provider/$model"]
    }

    /** 开始拉取某渠道的模型表；每次递增该渠道序号，旧 ticket 结果会被拒绝。 */
    fun beginFetch(provider: String): FetchTicket = synchronized(lock) {
        val next = (fetchGenerations[provider] ?: 0L) + 1L
        fetchGenerations[provider] = next
        FetchTicket(provider, next)
    }

    /** 当前序号是否仍是该渠道最新拉取；供池内模型写回校验。 */
    fun isCurrent(ticket: FetchTicket): Boolean = synchronized(lock) {
        fetchGenerations[ticket.provider] == ticket.generation
    }

    /** 写入拉取结果：按本轮集合替换该渠道条目。 */
    fun put(ticket: FetchTicket, models: List<JSONObject>): Boolean {
        synchronized(lock) {
            if (fetchGenerations[ticket.provider] != ticket.generation) return false
            val fresh = LinkedHashMap<String, Entry>()
            for (m in models) {
                val id = m.optString("id")
                if (id.isEmpty()) continue
                val raw = m.optString("name", id)
                fresh[id] = Entry(
                    // 渠道没给友好名（回传原样 id）时统一走 prettyName
                    name = if (raw.isBlank() || raw == id || raw == id.substringAfterLast('/')) {
                        prettyName(id)
                    } else raw,
                    credits = m.optString("credits", ""),
                    isFree = m.optBoolean("free", false),
                    maxInputTokens = m.optInt("max_input_tokens", 0),
                    maxOutputTokens = m.optInt("max_output_tokens", 0),
                    supportsReasoning = m.optBoolean("supports_reasoning", false),
                    supportsTools = m.optBoolean("supports_tools", false),
                    supportsImages = m.optBoolean("supports_images", false),
                )
            }
            if (fresh.isEmpty()) return false
            syncLocked(ticket.provider, fresh)
            return true
        }
    }

    /** 只登记模型 id（无元数据的渠道用）；命中项保留已有元数据，成功即更新 fetchedAt。 */
    fun putIds(ticket: FetchTicket, ids: List<String>): Boolean {
        synchronized(lock) {
            if (fetchGenerations[ticket.provider] != ticket.generation) return false
            val fresh = LinkedHashMap<String, Entry>()
            for (id in ids) {
                if (id.isEmpty()) continue
                fresh[id] = entries["${ticket.provider}/$id"] ?: Entry(name = prettyName(id))
            }
            if (fresh.isEmpty()) return false
            syncLocked(ticket.provider, fresh)
            return true
        }
    }

    /** 按本轮集合替换该渠道条目：旧的多余条目移除，命中项元数据由 fresh 带入；更新 fetchedAt。 */
    private fun syncLocked(provider: String, fresh: Map<String, Entry>) {
        entries.keys.removeAll { key ->
            key.startsWith("$provider/") &&
                key.substring(provider.length + 1) !in fresh.keys
        }
        fresh.forEach { (id, entry) -> entries["$provider/$id"] = entry }
        fetchedAt[provider] = com.ribbon.gateway.core.TimeSource.millis()
    }

    /** 渠道给的 name 就是原始 id 时，换成可读显示名。 */
    fun prettyName(id: String): String {
        val raw = id.substringAfterLast('/')
        ALIAS[raw.lowercase()]?.let { return it }
        // 分段：连字符/下划线切词，每段按词典或首字母大写处理
        val parts = raw.split('-', '_').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return raw
        return parts.joinToString("-") { p -> WORD[p.lowercase()] ?: capWord(p) }
    }

    private fun capWord(s: String): String {
        // 纯数字或带点的版本号原样保留
        if (s.all { it.isDigit() || it == '.' }) return s
        // 形如 4o / 5.2 / v3 的短代号原样
        if (s.length <= 3 && s.any { it.isDigit() }) return s.lowercase()
        return s.replaceFirstChar { it.uppercaseChar() }
    }

    /** 整串别名：上游内部代号 → 对外产品名。 */
    private val ALIAS = mapOf(
        "auto" to "Auto（自动选择）",
        "default-model" to "Auto（自动选择）",
        "fast-model" to "Fast（快速）",
        "balanced-model" to "Balanced（均衡）",
        "primary-model" to "Primary（旗舰）",
        "auto-chat" to "Auto Chat",
    )

    /** 词段词典：小写词 → 展示写法。 */
    private val WORD = mapOf(
        "gpt" to "GPT", "glm" to "GLM", "qwen" to "Qwen", "qwq" to "QwQ",
        "deepseek" to "DeepSeek", "kimi" to "Kimi", "minimax" to "MiniMax",
        "mimo" to "MiMo", "hy" to "Hunyuan", "hunyuan" to "Hunyuan",
        "claude" to "Claude", "gemini" to "Gemini", "grok" to "Grok",
        "llama" to "Llama", "mistral" to "Mistral", "doubao" to "Doubao",
        "step" to "Step", "ernie" to "ERNIE", "spark" to "Spark",
        "max" to "Max", "pro" to "Pro", "plus" to "Plus", "flash" to "Flash",
        "lite" to "Lite", "turbo" to "Turbo", "preview" to "Preview",
        "latest" to "Latest", "thinking" to "Thinking", "chat" to "Chat",
        "instruct" to "Instruct", "vision" to "Vision", "coder" to "Coder",
        "air" to "Air", "mini" to "Mini", "nano" to "Nano", "std" to "Std",
        "space" to "Space", "bunny" to "Bunny", "sonnet" to "Sonnet",
        "opus" to "Opus", "haiku" to "Haiku", "o4" to "o4", "o3" to "o3",
    )

    /** 清空某渠道的缓存。 */
    fun clear(provider: String) {
        synchronized(lock) {
            entries.keys.removeAll { it.startsWith("$provider/") }
        }
    }

    /** 全部渠道缓存标过期：旧条目仍可读，isFresh 变 false 触发重拉。 */
    fun invalidate() {
        synchronized(lock) {
            fetchedAt.clear()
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
