package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource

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
     * 从 [Account.credits] 累加。额度查询是异步的（走各渠道的 credits()），
     * 结果写回账号本身。只算新鲜的（6 小时内查过），过期按 0 计。
     * 没查过或查不到的按 0 计 —— **不许编造**，查不到就是没有。
     */
    fun totalCredits(): Double {
        var total = 0.0
        for (acc in pool.all()) {
            if (!acc.enabled || acc.authInvalid) continue
            // 只累加新鲜额度（6 小时内查过的），过期的按 0 计
            if (acc.creditsCheckedAtMs > 0 &&
                TimeSource.millis() - acc.creditsCheckedAtMs < 6 * 3600_000L) {
                total += acc.credits.coerceAtLeast(0.0)
            }
        }
        return total
    }

    /**
     * 额度排名权重。越大越优先。
     *
     * - 免费额度模型 → 0（最高优先，不消耗额度）
     * - 额度新鲜且 > 0 → 实际额度
     * - 额度为 0 → -1.0（最低）
     * - 额度过期或未知 → -0.5
     */
    fun creditsRank(a: Account): Double {
        val fresh = a.creditsCheckedAtMs > 0 &&
            TimeSource.millis() - a.creditsCheckedAtMs < 6 * 3600_000L
        if (!fresh) return -0.5
        return when {
            a.credits > 0 -> a.credits
            a.credits == 0.0 -> -1.0
            else -> -0.5
        }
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

        // ── 选号策略 ────────────────────────────────────────────────
        const val STRATEGY_STICKY_UNTIL_UNAVAILABLE = "sticky_until_unavailable"
        const val STRATEGY_USAGE = "usage"
        const val STRATEGY_ROTATE = "rotate"

        /** 旧版遗留策略名，行为等同 [STRATEGY_USAGE]。**不是新策略**，界面选不到。 */
        const val STRATEGY_SMART = "smart"
        const val STRATEGY_ORDER = "order"
        const val STRATEGY_PACE = "pace"

        val STRATEGIES = listOf(
            STRATEGY_STICKY_UNTIL_UNAVAILABLE,
            STRATEGY_USAGE,
            STRATEGY_ROTATE,
        )

        /**
         * 归一化策略名。
         *
         * **旧值映射必须保留**：smart/order/pace 是旧版遗留名，
         * 存储里可能有这些值，读出来要认。落到 else 会静默变成「稳定优先」，
         * 而用户从没改过设置。
         */
        fun normalizeStrategyId(id: String): String = when (id) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
            STRATEGY_ROTATE -> STRATEGY_ROTATE
            STRATEGY_USAGE -> STRATEGY_USAGE
            STRATEGY_SMART, STRATEGY_ORDER, STRATEGY_PACE -> STRATEGY_USAGE
            else -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
        }

        fun strategyLabel(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "稳定优先"
            STRATEGY_USAGE -> "额度优先"
            STRATEGY_ROTATE -> "轮询"
            else -> id
        }

        fun strategyHint(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "同一会话固定一个号，只有它失效才换"
            STRATEGY_USAGE -> "余额最多的先用"
            STRATEGY_ROTATE -> "每个请求换一个号，把负载摊平"
            else -> ""
        }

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
