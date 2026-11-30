package com.ribbon.gateway.store

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 路由组：多渠道模型串成一条链，对外暴露 group/<名> 模型名，按策略选成员。
 * 这里只存配置，解析与排序在 Router。
 */
data class RoutingGroup(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val members: List<GroupMember> = emptyList(),
    val strategy: Strategy = Strategy.FAILOVER,
    val maxOutputTokens: Int = 0,
) {
    /** 显示名（界面用；为空时回退到 [id]）。 */
    val displayName: String get() = name.ifEmpty { id }

    /** 路由策略 id（持久化与界面用字符串，避免枚举名改动破坏存储）。 */
    val routeStrategy: String get() = strategy.name.lowercase()

    enum class Strategy {
        /** 故障转移：按优先级依次试，失败才换下一个。 */
        FAILOVER,
        /** 轮询：每次换一个。 */
        ROUND_ROBIN,
        /** 均衡：随机选，偏向闲置久的。 */
        BALANCED,
        /** 成本优先：选倍率最低的。 */
        COST_FIRST,
    }

    /** 对外暴露的模型名。 */
    val exposedId: String get() = "group/$id"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("enabled", enabled)
        put("strategy", strategy.name)
        put("max_output_tokens", maxOutputTokens)
        put("members", JSONArray().also { arr ->
            members.forEach { arr.put(it.toJson()) }
        })
    }

    companion object {
        fun fromJson(o: JSONObject): RoutingGroup = RoutingGroup(
            id = o.optString("id"),
            name = o.optString("name"),
            enabled = o.optBoolean("enabled", true),
            strategy = runCatching { Strategy.valueOf(o.optString("strategy")) }
                .getOrDefault(Strategy.FAILOVER),
            maxOutputTokens = o.optInt("max_output_tokens", 0),
            members = o.optJSONArray("members")?.let { arr ->
                (0 until arr.length()).map { GroupMember.fromJson(arr.getJSONObject(it)) }
            } ?: emptyList(),
        )
    }
}

data class GroupMember(
    val provider: String,
    val model: String,
    val priority: Int = 100,
    val weight: Int = 1,
    val maxOutputTokens: Int = 0,
    /** 上下文窗口大小（tokens）。0 = 未知。 */
    val contextTokens: Int = 0,
) {
    val key: String get() = "$provider/$model"

    fun toJson(): JSONObject = JSONObject().apply {
        put("provider", provider)
        put("model", model)
        put("priority", priority)
        put("weight", weight)
        put("max_output_tokens", maxOutputTokens)
        put("context_tokens", contextTokens)
    }

    companion object {
        fun fromJson(o: JSONObject): GroupMember = GroupMember(
            provider = o.optString("provider"),
            model = o.optString("model"),
            priority = o.optInt("priority", 100),
            weight = o.optInt("weight", 1),
            maxOutputTokens = o.optInt("max_output_tokens", 0),
            contextTokens = o.optInt("context_tokens", 0),
        )
    }
}

/**
 * 路由组存储。原子写（tmp + rename）。
 */
class RoutingGroupStore(private val file: File) {
    private val groups = java.util.concurrent.ConcurrentHashMap<String, RoutingGroup>()

    init { load() }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val g = RoutingGroup.fromJson(arr.getJSONObject(i))
                groups[g.id] = g
            }
        }.onFailure {
            com.ribbon.gateway.core.RLog.w("Groups", "路由组加载失败: ${it.message}")
        }
    }

    /** 原子写（tmp + rename，rename 失败回退 copy）；返回是否真实写成功。 */
    private fun save(): Boolean {
        return runCatching {
            val arr = JSONArray()
            groups.values.forEach { arr.put(it.toJson()) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            true
        }.onFailure {
            com.ribbon.gateway.core.RLog.e("Groups", "路由组保存失败: ${it.message}")
        }.getOrDefault(false)
    }

    fun all(): List<RoutingGroup> = groups.values.sortedBy { it.id }
    fun find(id: String): RoutingGroup? = groups[id]?.takeIf { it.enabled }

    /** 写成功返回 true；失败回滚内存并返回 false。 */
    fun put(group: RoutingGroup): Boolean {
        val prev = groups.put(group.id, group)
        if (save()) return true
        if (prev == null) groups.remove(group.id) else groups[group.id] = prev
        return false
    }

    /** 删除成功返回 true；写盘失败回滚内存。组不存在无需写盘，返回 true。 */
    fun remove(id: String): Boolean {
        val prev = groups.remove(id) ?: return true
        if (save()) return true
        groups[id] = prev
        return false
    }

    companion object {
        fun create(dir: File): RoutingGroupStore = RoutingGroupStore(File(dir, "routing_groups.json"))
    }
}
