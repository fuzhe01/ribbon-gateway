package com.ribbon.gateway.store

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号池：所有渠道的账号集中管理。
 *
 * ## 职责边界
 * - **存**：`accounts.json`（原子写：tmp + rename）
 * - **读**：内存快照，按 provider 分组
 * - **状态**：可用性、限流、失效
 *
 * 不做的事：路由决策（那是 Router 的）、续期调度（那是 RefreshScheduler 的）、
 * 模型目录（那是 ModelCatalog 的）。
 *
 * ## 为什么用 ConcurrentHashMap + 快照
 * 读多写少：每次请求都要读账号列表，写只在登录/续期/删除时发生。
 * 快照读避免在请求路径上加锁。
 *
 * ## 与旧项目的区别
 * 旧项目（`AccountStore` 2620 行）把存储、迁移、校验、状态混在一起。
 * 这里拆成三层：
 * - [AccountPool]：只存账号
 * - [Migration]：版本迁移（独立，可测）
 * - [CredentialValidator]：凭据有效性判定（独立）
 */
class AccountPool(private val file: File) {

    /** 内存快照。key = "provider/uid"。 */
    private val accounts = ConcurrentHashMap<String, Account>()

    init {
        load()
    }

    /** 加载磁盘账号。文件不存在或损坏时从空池开始。 */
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
            // 文件损坏不能静默吞 —— 至少留一条日志
            com.ribbon.gateway.core.RLog.w("Pool", "账号文件加载失败: ${it.message}")
        }
    }

    /** 保存到磁盘（原子写）。 */
    private fun save() {
        runCatching {
            val arr = JSONArray()
            accounts.values.forEach { arr.put(it.toJson()) }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            // 原子替换：先写 tmp，再 rename。崩溃时不会留下半写状态。
            tmp.renameTo(file)
        }.onFailure {
            com.ribbon.gateway.core.RLog.e("Pool", "账号文件保存失败: ${it.message}")
        }
    }

    /** 添加或更新账号。 */
    fun put(account: Account) {
        accounts[keyOf(account.provider, account.uid)] = account
        save()
    }

    /** 删除账号。 */
    fun remove(provider: String, uid: String) {
        accounts.remove(keyOf(provider, uid))
        save()
    }

    /** 查询单个账号。 */
    fun get(provider: String, uid: String): Account? = accounts[keyOf(provider, uid)]

    /** 按渠道列出账号。 */
    fun byProvider(provider: String): List<Account> =
        accounts.values.filter { it.provider == provider }
            .sortedBy { it.uid }

    /** 列出所有账号（按 provider + uid 排序）。 */
    fun all(): List<Account> =
        accounts.values.sortedWith(compareBy({ it.provider }, { it.uid }))

    /** 列出可用账号（凭据有效 + 启用）。 */
    fun usable(nowMs: Long = System.currentTimeMillis()): List<Account> =
        all().filter { it.isUsable(nowMs) }

    /** 账号总数。 */
    fun size(): Int = accounts.size

    /** 渠道数（去重）。 */
    fun providerCount(): Int = accounts.values.map { it.provider }.distinct().size

    private fun keyOf(provider: String, uid: String): String = "$provider/$uid"

    companion object {
        /** 在 filesDir 下创建账号池。 */
        fun create(dir: File): AccountPool = AccountPool(File(dir, "accounts.json"))
    }
}
