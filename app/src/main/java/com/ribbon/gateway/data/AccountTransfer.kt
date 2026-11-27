package com.ribbon.gateway.data

import android.content.Context
import android.net.Uri
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import com.ribbon.gateway.store.AccountStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号导入导出。
 *
 * 只搬功能，不搬旧项目的复杂 JSON 容错层。
 * 导出格式：`{"version":1,"accounts":[...]}`，导入时接受这个格式或裸数组。
 */
object AccountTransfer {

    /** 导入结果。 */
    data class ImportResult(
        val total: Int,
        val added: Int,
        val updated: Int,
        val failed: Int,
        val channels: Map<String, Int> = emptyMap(),
        val error: String = "",
    )

    /** 从 SAF URI 导入。 */
    fun import(ctx: Context, store: AccountStore, uri: Uri): ImportResult {
        val text = runCatching {
            ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrElse { e ->
            return ImportResult(0, 0, 0, 0, emptyMap(), "读取文件失败：${e.message}")
        } ?: return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")

        val arr = runCatching {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("accounts") ?: JSONArray()
        }.getOrElse { e ->
            return ImportResult(0, 0, 0, 0, emptyMap(), "解析失败：${e.message}")
        }

        var added = 0
        var updated = 0
        var failed = 0
        val channels = mutableMapOf<String, Int>()

        // 拿 pool 做实际写入。AccountStore 只是 UI 兼容层，真正落盘在 AccountPool。
        val pool = (store as? com.ribbon.gateway.store.AccountStore)?.let { null }
            ?: run {
                // 通过 Application 拿 pool
                val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
                    ?: return ImportResult(0, 0, 0, 0, emptyMap(), "无法获取账号池")
                app.pool
            }

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: run { failed++; continue }
            val acc = runCatching { Account.fromJson(o) }.getOrNull()
            if (acc == null || acc.uid.isEmpty() || acc.provider.isEmpty()) {
                failed++
                continue
            }
            val existing = pool.get(acc.provider, acc.uid) != null
            if (existing) {
                pool.put(acc)  // 覆盖更新
                updated++
            } else {
                pool.put(acc)
                added++
            }
            channels[acc.provider] = (channels[acc.provider] ?: 0) + 1
        }

        return ImportResult(
            total = arr.length(),
            added = added,
            updated = updated,
            failed = failed,
            channels = channels,
        )
    }

    /**
     * 导出到 SAF URI。
     *
     * @return 写入的账号数。-1 表示失败。
     */
    fun export(
        ctx: Context,
        store: AccountStore,
        uri: Uri,
        provider: String? = null,
        includeDisabled: Boolean = false,
    ): Int {
        return runCatching {
            val accounts = store.snapshot().filter { acc ->
                (provider == null || acc.provider == provider) &&
                    (includeDisabled || acc.enabled)
            }
            val arr = JSONArray()
            accounts.forEach { arr.put(it.toJson()) }
            val root = JSONObject()
                .put("version", 1)
                .put("accounts", arr)
            ctx.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                it.write(root.toString(2))
            }
            accounts.size
        }.getOrElse { e ->
            RLog.e("Transfer", "导出失败", e)
            -1
        }
    }
}
