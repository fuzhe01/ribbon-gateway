package com.ribbon.gateway.store

import java.io.File
import org.json.JSONObject

/**
 * 会话粘性：同一个对话留在同一个账号上。
 *
 * ## 为什么需要
 * 上游缓存按账号隔离。中途换号等于把整段对话的缓存作废，
 * 下一次请求要重新计算全部上下文，延迟和费用都翻倍。
 *
 * ## 与旧项目的区别
 * 旧项目（`StickySession.kt`）把存储和判定混在一起。这里只存映射，
 * 判定交给 [Router]。
 */
class StickySessionStore(private val file: File) {
    /** sessionKey → "provider/uid" */
    private val map = java.util.concurrent.ConcurrentHashMap<String, String>()

    init { load() }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            for (key in o.keys()) {
                map[key] = o.optString(key)
            }
        }.onFailure {
            com.ribbon.gateway.core.RLog.w("Sticky", "会话映射加载失败: ${it.message}")
        }
    }

    private fun save() {
        runCatching {
            val o = JSONObject()
            map.forEach { (k, v) -> o.put(k, v) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(o.toString(2), Charsets.UTF_8)
            tmp.renameTo(file)
        }.onFailure {
            com.ribbon.gateway.core.RLog.e("Sticky", "会话映射保存失败: ${it.message}")
        }
    }

    fun get(sessionKey: String): String? = map[sessionKey]
    fun put(sessionKey: String, accountKey: String) { map[sessionKey] = accountKey; save() }
    fun remove(sessionKey: String) { map.remove(sessionKey); save() }

    fun clearAll() { map.clear(); save() }

    companion object {
        fun create(dir: File): StickySessionStore = StickySessionStore(File(dir, "sticky_sessions.json"))
    }
}
