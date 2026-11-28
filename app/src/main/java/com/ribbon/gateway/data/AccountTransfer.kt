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

    /** 从 SAF URI 导入。支持 JSON 文件与 zip 包（取包内第一个 .json）。 */
    fun import(ctx: Context, store: AccountStore, uri: Uri): ImportResult {
        val bytes = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrElse { e ->
            return ImportResult(0, 0, 0, 0, emptyMap(), "读取文件失败：${e.message}")
        } ?: return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")
        if (bytes.isEmpty()) return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")

        // zip 魔数 PK\x03\x04：解包取第一个 .json 条目；其余按 UTF-8 JSON 文本
        val text = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
            val extracted = runCatching {
                java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                            return@use zis.readBytes().toString(Charsets.UTF_8)
                        }
                        entry = zis.nextEntry
                    }
                    null
                }
            }.getOrElse { e ->
                return ImportResult(0, 0, 0, 0, emptyMap(), "zip 解包失败：${e.message}")
            }
            extracted ?: return ImportResult(0, 0, 0, 0, emptyMap(),
                "zip 包里没有 .json 账号文件；请选导出的 JSON 文件或含它的 zip")
        } else {
            // 去掉 UTF-8 BOM：部分编辑器保存的 JSON 带 BOM，会让解析失败。
            bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
        }

        val arr = runCatching {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("accounts") ?: JSONArray()
        }.getOrElse {
            return ImportResult(0, 0, 0, 0, emptyMap(),
                "解析失败：不是账号 JSON（需要 {\"accounts\":[...]} 或裸数组）")
        }
        if (arr.length() == 0) {
            return ImportResult(0, 0, 0, 0, emptyMap(), "文件里没有账号条目")
        }

        var added = 0
        var updated = 0
        var failed = 0
        val channels = mutableMapOf<String, Int>()

        // 拿 pool 做实际写入。AccountStore 只是 UI 兼容层，真正落盘在 AccountPool。
        val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
            ?: return ImportResult(0, 0, 0, 0, emptyMap(), "无法获取账号池")
        val pool = app.pool

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: run { failed++; continue }
            val acc = runCatching { Account.fromJson(o) }.getOrNull()
            if (acc == null || acc.uid.isEmpty() || acc.provider.isEmpty()) {
                failed++
                continue
            }
            val existing = pool.get(acc.provider, acc.uid)
            if (existing != null) {
                // 覆盖凭据，保留本机的开关与优先级
                pool.put(acc.copy(enabled = existing.enabled, priority = existing.priority))
                updated++
            } else {
                pool.put(acc)
                added++
            }
            channels[acc.provider] = (channels[acc.provider] ?: 0) + 1
        }

        // 导入的号统一挂上自动续期调度。
        if (added + updated > 0) store.armAll()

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
            // "wt" 截断写：覆盖同名旧文件时不残留旧内容尾巴。
            val stream = ctx.contentResolver.openOutputStream(uri, "wt")
                ?: error("无法打开目标文件写入流")
            stream.bufferedWriter(Charsets.UTF_8).use {
                it.write(root.toString(2))
                it.flush()
            }
            accounts.size
        }.getOrElse { e ->
            RLog.e("Transfer", "导出失败", e)
            -1
        }
    }
}
