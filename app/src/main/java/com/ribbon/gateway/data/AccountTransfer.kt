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

    /** 从 SAF URI 导入。支持 JSON 文件、zip 账号包（manifest + accounts 目录每号一文件）与裸数组。 */
    fun import(ctx: Context, store: AccountStore, uri: Uri): ImportResult {
        val bytes = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrElse { e ->
            return ImportResult(0, 0, 0, 0, emptyMap(), "读取文件失败：${e.message}")
        } ?: return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")
        if (bytes.isEmpty()) return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")

        // zip 魔数 PK\x03\x04：收集全部 .json 账号条目（manifest.json 跳过）
        val arr = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
            val collected = JSONArray()
            var plainWrapper: JSONObject? = null
            val ok = runCatching {
                java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                            val text = zis.readBytes().toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
                            val o = runCatching { JSONObject(text) }.getOrNull()
                            if (o != null) {
                                when {
                                    entry.name.equals("manifest.json", ignoreCase = true) -> Unit
                                    o.has("accounts") -> plainWrapper = o
                                    o.optString("uid").isNotEmpty() -> collected.put(o)
                                }
                            } else {
                                val a = runCatching { JSONArray(text) }.getOrNull()
                                if (a != null) for (i in 0 until a.length()) {
                                    a.optJSONObject(i)?.let { collected.put(it) }
                                }
                            }
                        }
                        entry = zis.nextEntry
                    }
                }
            }.isSuccess
            if (!ok) return ImportResult(0, 0, 0, 0, emptyMap(), "zip 解包失败")
            plainWrapper?.optJSONArray("accounts")?.let { inner ->
                for (i in 0 until inner.length()) inner.optJSONObject(i)?.let { collected.put(it) }
            }
            if (collected.length() == 0) {
                return ImportResult(0, 0, 0, 0, emptyMap(),
                    "zip 包里没有账号条目；请选导出的账号文件")
            }
            collected
        } else {
            val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            runCatching {
                val trimmed = text.trim()
                when {
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    else -> {
                        val o = JSONObject(trimmed)
                        o.optJSONArray("accounts")
                            ?: if (o.optString("uid").isNotEmpty()) JSONArray().put(o) else JSONArray()
                    }
                }
            }.getOrElse {
                return ImportResult(0, 0, 0, 0, emptyMap(),
                    "解析失败：不是账号 JSON（需要 {\"accounts\":[...]}、裸数组或单账号对象）")
            }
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

        // 导入的号统一挂上自动续期调度，并把 knownModels 灌进模型目录供裸名路由。
        if (added + updated > 0) {
            store.armAll()
            for (acc in pool.all()) {
                if (acc.knownModels.isEmpty()) continue
                runCatching {
                    ModelCatalog.putIds(ModelCatalog.beginFetch(acc.provider), acc.knownModels)
                }
            }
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
    /**
     * 导出为 zip 包。
     *
     * 包内结构：
     * · `manifest.json` —— 包信息与各渠道计数
     * · `<渠道id>/<uid>.json` —— 每渠道一个目录，每号一个文件
     *
     * 导入端认这个结构，也认裸 JSON。
     */
    /**
     * 导出用的账号 JSON：只写凭据，不写运行期状态。
     *
     * 不含：enabled、priority、label、credits、credit_detail、checkin_info、
     * known_models、model_cooldown、last_error_kind、last_error_msg、
     * risk_active、risk_clear_at、rate_limited_until、last_known_page_url。
     */
    private fun exportJson(acc: Account): JSONObject = JSONObject().apply {
        put("uid", acc.uid)
        put("provider", acc.provider)
        put("nickname", acc.nickname)
        put("access_token", acc.accessToken)
        put("refresh_token", acc.refreshToken)
        put("expires_at", acc.expiresAtMs)
        put("issued_at", acc.issuedAtMs)
        put("refresh_expires_at", acc.refreshExpiresAtMs)
        put("enterprise_id", acc.enterpriseId)
        if (acc.extra.length() > 0) put("extra", acc.extra)
    }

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
            val byProvider = accounts.groupBy { it.provider }
            // "wt" 截断写：覆盖同名旧文件时不残留旧内容尾巴。
            val stream = ctx.contentResolver.openOutputStream(uri, "wt")
                ?: error("无法打开目标文件写入流")
            java.util.zip.ZipOutputStream(stream).use { zos ->
                val manifest = JSONObject()
                    .put("version", 1)
                    .put("exported_at", System.currentTimeMillis())
                    .put("total", accounts.size)
                val counts = JSONObject()
                for ((prov, list) in byProvider) {
                    counts.put(prov, list.size)
                    for (acc in list) {
                        // 文件名用 uid，去掉路径分隔符与非法字符
                        val safe = acc.uid.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        zos.putNextEntry(java.util.zip.ZipEntry("$prov/$safe.json"))
                        zos.write(exportJson(acc).toString(2).toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                }
                manifest.put("channels", counts)
                zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
                zos.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.finish()
            }
            accounts.size
        }.getOrElse { e ->
            RLog.e("Transfer", "导出失败", e)
            -1
        }
    }
}
