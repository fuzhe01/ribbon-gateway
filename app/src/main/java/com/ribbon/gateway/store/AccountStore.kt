package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.core.RLog

/**
 * 账号存储（UI 兼容层）。
 *
 * 对照旧项目 AccountStore，只保留 UI 用到的成员：
 * - [get]：从 Application 拿实例
 * - [snapshot]：全部账号
 * - [byProvider]：按渠道列账号
 * - [totalCredits]：额度总和
 * - [CheckinSummary]：签到汇总
 *
 * 真正的存储在 [AccountPool]，这里做一层包装，让 UI 代码无需改接口。
 */
class AccountStore(private val pool: AccountPool) {

    /** 签到汇总。 */
    data class CheckinSummary(
        val total: Int,
        val claimed: Int,
        val already: Int,
        val inactive: Int,
        val failed: Int,
        val gainedCredits: Double,
    )

    fun snapshot(): List<Account> = pool.all()

    fun byProvider(provider: String): List<Account> = pool.byProvider(provider)

    /**
     * 额度总和。
     *
     * 从缓存的额度快照累加。额度查询是异步的（走各渠道的 credits()），
     * 结果缓存在 `Account.extra` 的 `credits_total` 字段。
     * 没查过或查不到的按 0 计 —— **不许编造**，查不到就是没有。
     */
    fun totalCredits(): Double {
        var total = 0.0
        for (acc in pool.all()) {
            if (!acc.enabled || acc.authInvalid) continue
            total += acc.extra.optDouble("credits_total", 0.0)
        }
        return total
    }

    /** 签到全部。占位实现：返回全 0 汇总。 */
    fun checkinAll(
        provider: String? = null,
        onProgress: (Int, Int) -> Unit,
        onDone: (CheckinSummary) -> Unit,
        shouldContinue: () -> Boolean = { true },
    ) {
        onDone(CheckinSummary(0, 0, 0, 0, 0, 0.0))
    }

    companion object {
        private const val KEY = "account_store"

        @Volatile private var instance: AccountStore? = null

        fun get(ctx: Context): AccountStore {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
                    ?: run {
                        RLog.e("AccountStore", "无法获取 RibbonApp 实例")
                        throw IllegalStateException("RibbonApp 未初始化")
                    }
                val store = AccountStore(app.pool)
                instance = store
                return store
            }
        }

        /** 测试或手动重置时清除实例。 */
        fun reset() {
            instance = null
        }
    }
}
