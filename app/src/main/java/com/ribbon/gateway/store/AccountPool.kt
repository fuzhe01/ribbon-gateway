package com.ribbon.gateway.store

import com.ribbon.gateway.core.TimeSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号池：accounts.json 原子写（tmp + rename），内存快照按 provider 分组读，
 * 维护可用性/限流/失效状态。路由决策在 Router，续期调度在 RefreshScheduler。
 */
class AccountPool(private val file: File) {

    /** 内存快照。key = "provider/uid"。 */
    private val accounts = ConcurrentHashMap<String, Account>()

    /** 快照重建锁；保证 accounts 变更与不可变快照一致。 */
    private val snapshotLock = Any()

    /** 不可变排序快照；读路径不排序、不清理、不分配列表。 */
    @Volatile
    private var allSnapshot: List<Account> = emptyList()

    @Volatile
    private var providerSnapshot: Map<String, List<Account>> = emptyMap()

    /** 数据版本，put/remove/update 后递增；路由索引按它失效。 */
    @Volatile
    var revision: Long = 0L
        private set

    /** 写盘串行锁：保护 tmp 写入 + rename 整段。 */
    private val saveLock = Any()

    /** 最近一次写盘是否失败。写成功即复位。 */
    @Volatile
    var isDegraded: Boolean = false
        private set

    init {
        load()
        rebuildSnapshots()
    }

    /** 重建排序快照；顺带把过期冷却条目从内存清掉（不触发落盘）。 */
    private fun rebuildSnapshots() {
        synchronized(snapshotLock) {
            val now = TimeSource.millis()
            val sorted = accounts.values.map { acc ->
                val pruned = acc.pruneExpiredCooldown(now)
                if (pruned !== acc) accounts[keyOf(acc.provider, acc.uid)] = pruned
                pruned
            }.sortedWith(compareBy({ it.provider }, { it.uid }))
            allSnapshot = sorted
            providerSnapshot = sorted.groupBy { it.provider }
            revision++
        }
    }

    /** 加载磁盘账号。文件损坏时备份为 .corrupt-<时间戳> 再从空池开始。 */
    private fun load() {
        if (!file.exists()) return
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val a = Account.fromJson(arr.getJSONObject(i))
                accounts[keyOf(a.provider, a.uid)] = a
            }
        }.onFailure {
            // 损坏原件留档供恢复，空池启动；下次写盘成功前保持降级标记
            accounts.clear()
            val bak = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
            runCatching { file.renameTo(bak) }
            isDegraded = true
            com.ribbon.gateway.core.RLog.w(
                "Pool", "账号文件损坏，已备份为 ${bak.name}，从空池启动: ${it.message}")
        }
    }

    /** 保存到磁盘：串行锁内原子写（tmp + rename），rename 失败回退 copy。 */
    fun save() {
        synchronized(saveLock) {
            runCatching {
                val arr = JSONArray()
                accounts.values.forEach { arr.put(it.toJson()) }
                val text = arr.toString(2)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    // rename 失败（跨挂载/目标占用）：copy 覆盖后删 tmp
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
                isDegraded = false
                mirrorToWorkspace(text)
            }.onFailure {
                isDegraded = true
                com.ribbon.gateway.core.RLog.e("Pool", "账号文件保存失败: ${it.message}")
            }
        }
    }

    /** 镜像最新账号到外部存储工作区；无权限时静默跳过，只在状态变化时记一条日志。 */
    private var mirrorFailed = false
    private fun mirrorToWorkspace(text: String) {
        if (!android.os.Environment.isExternalStorageManager()) {
            if (!mirrorFailed) {
                mirrorFailed = true
                com.ribbon.gateway.core.RLog.w("Pool", "工作区镜像未启用：请在保活页授予全部文件访问")
            }
            return
        }
        runCatching {
            val dir = android.os.Environment.getExternalStorageDirectory()
            val out = File(dir, "AI工作区/ribbon-gateway/accounts-latest.json")
            out.parentFile?.mkdirs()
            val tmp = File(out.parentFile, out.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            if (mirrorFailed) {
                mirrorFailed = false
                com.ribbon.gateway.core.RLog.i("Pool", "工作区镜像已恢复")
            }
        }.onFailure {
            if (!mirrorFailed) {
                mirrorFailed = true
                com.ribbon.gateway.core.RLog.w("Pool", "工作区镜像写入失败: ${it.message}")
            }
        }
    }

    /** 添加或更新账号。 */
    fun put(account: Account) {
        accounts[keyOf(account.provider, account.uid)] = account
        rebuildSnapshots()
        save()
    }

    /**
     * 原子读-改-写：transform 在 map 的 compute 内执行，并发修改不互相覆盖。
     * 账号不存在返回 null（不复活已删账号）；transform 返回原对象时不落盘。
     */
    fun update(provider: String, uid: String, transform: (Account) -> Account): Account? {
        var changed = false
        val updated = accounts.compute(keyOf(provider, uid)) { _, cur ->
            if (cur == null) null
            else transform(cur).also { changed = it !== cur }
        }
        if (updated != null && changed) {
            rebuildSnapshots()
            save()
        }
        return updated
    }

    /** 删除账号。 */
    fun remove(provider: String, uid: String) {
        accounts.remove(keyOf(provider, uid))
        rebuildSnapshots()
        save()
    }

    /** 查询单个账号。 */
    fun get(provider: String, uid: String): Account? = accounts[keyOf(provider, uid)]

    /** 按渠道列出账号。 */
    fun byProvider(provider: String): List<Account> =
        accounts.values.filter { it.provider == provider }
            .sortedBy { it.uid }

    /** 列出所有账号（按 provider + uid 排序），顺带清掉已过期的模型冷却条目。 */
    fun all(): List<Account> =
        accounts.values.map { it.pruneExpiredCooldown() }
            .sortedWith(compareBy({ it.provider }, { it.uid }))

    /** 列出可用账号（凭据有效 + 启用）。 */
    fun usable(nowMs: Long = TimeSource.millis()): List<Account> =
        all().filter { it.isUsable(nowMs) }

    /**
     * 凭据是否可用于发请求（只判凭据，不判 enabled/风控/限流）。
     *
     * 与 [Account.isUsable] 的分工：那个还看 enabled 和风控，
     * 这个只回答「凭据本身还能不能用」——UI 用它区分「号被停用」和「凭据过期」。
     */
    fun isCredentialUsable(a: Account, nowMs: Long = TimeSource.millis()): Boolean =
        a.accessToken.isNotEmpty() && (a.expiresAtMs == 0L || a.expiresAtMs > nowMs)

    /** 账号总数。 */
    fun size(): Int = accounts.size

    private fun keyOf(provider: String, uid: String): String = "$provider/$uid"

    companion object {
        /** 在 filesDir 下创建账号池。 */
        fun create(dir: File): AccountPool = AccountPool(File(dir, "accounts.json"))
    }
}
