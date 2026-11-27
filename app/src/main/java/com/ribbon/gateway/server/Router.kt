package com.ribbon.gateway.server

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool

/**
 * 路由选号：把「模型名」变成「用哪个账号发请求」。
 *
 * ## 职责
 * - 解析模型名（`provider/model` / 裸名 / 友好名 / 显示名）
 * - 从账号池里选一个可用的账号
 * - 熔断：连续失败的账号暂时跳过
 * - 会话粘性：同一个对话留在同一个账号上
 *
 * ## 与旧项目的区别
 * 旧项目把路由逻辑塞在 `GatewayServer` 里（`resolveCandidates` + `resolveModel`），
 * 与 HTTP 服务、转发、统计混在一起。这里独立成类，只关心「选谁」。
 */
class Router(
    private val pool: AccountPool,
    private val breakers: com.ribbon.gateway.data.Breakers = com.ribbon.gateway.data.Breakers(),
    /**
     * 会话粘性存储。
     *
     * 上游缓存按账号隔离，中途换号等于作废整段对话的缓存，
     * 下一次请求要重算全部上下文 —— 延迟和费用都翻倍。
     * 所以同一个 sessionKey 必须尽量留在同一个账号上。
     *
     * null = 不启用粘性（测试或不需要的场景）。
     */
    private val sticky: com.ribbon.gateway.store.StickySessionStore? = null,
) {
    /** 轮询计数器：groupKey → 已发次数。ROUND_ROBIN 用它取模。 */
    private val roundRobinCounters = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()


    /**
     * 解析结果。
     *
     * @param provider 渠道 id。null 表示解析失败。
     * @param model 上游真实模型 id。
     * @param candidates 候选账号列表（按优先级排序）。
     */
    data class Resolution(
        val provider: String?,
        val model: String,
        val candidates: List<Account>,
        /**
         * 命中的路由组。null = 没走路由组，按客户端 provider 选。
         *
         * 带上它是为了让 [pick] 知道用哪个策略排序、轮询计数器用哪个 key ——
         * 同一个组内的号共用一个计数器，不同组互不干扰。
         */
        val group: com.ribbon.gateway.store.RoutingGroup? = null,
    )

    /**
     * 解析模型名并选出候选账号。
     *
     * @param raw 用户写的模型名（可能是 `provider/model`、裸名、友好名）。
     * @param sessionKey 会话标识，用于粘性路由。空串表示不粘。
     */
    fun resolve(raw: String, sessionKey: String = ""): Resolution {
        if (raw.isEmpty()) return Resolution(null, "", emptyList())

        // ① 路由组优先
        // 用户给组起个名当模型名用（如 "写代码"），命中就按组成员选号。
        // 这是「按路由组传」的实现点：组内的号用组的策略，
        // 组外的号才走客户端 provider。
        val group = com.ribbon.gateway.data.RoutingGroups.findAny(raw)
        if (group != null && group.enabled && group.members.isNotEmpty()) {
            // 组成员是 provider/model 对，逐个找对应账号
            val memberKeys = group.members.map { it.key }.toSet()
            val accounts = pool.usable().filter { acc ->
                memberKeys.any { k ->
                    val slash = k.indexOf('/')
                    if (slash <= 0) return@any false
                    k.substring(0, slash) == acc.provider &&
                        acc.knownModels.any { m -> m.equals(k.substring(slash + 1), ignoreCase = true) }
                }
            }
            // 组内一个号都没有时**不要**退回 provider 解析 ——
            // 那会绕开用户设定的组，静默用别的号。宁可报「组内无可用号」。
            val fallbackModel = group.members.firstOrNull()?.model.orEmpty()
            return Resolution(
                provider = group.members.firstOrNull()?.provider,
                model = fallbackModel,
                candidates = accounts,
                group = group,
            )
        }

        // ② 显式 provider/model
        val idx = raw.indexOf('/')
        if (idx > 0) {
            val provider = raw.substring(0, idx)
            val model = raw.substring(idx + 1)
            if (ChannelRegistry.byId(provider) != null) {
                val accounts = pool.byProvider(provider).filter { it.isUsable() }
                return Resolution(provider, model, accounts)
            }
        }

        // ② 裸名：在所有渠道的已知模型里找。
        // 多渠道同名模型时返回**全部候选**，不是只用第一个 ——
        // 否则「候选列表」语义不成立，故障转移也无从谈起。
        val bare = raw.substringAfterLast('/')
        val hits = pool.usable().filter { acc ->
            acc.knownModels.any { it.equals(bare, ignoreCase = true) }
        }
        if (hits.isNotEmpty()) {
            // provider 取第一个命中的（候选里可能跨渠道，调用方按 account.provider 区分）
            return Resolution(hits.first().provider, bare, hits)
        }

        // ③ 找不到
        RLog.w("Router", "模型名「$raw」未匹配到任何渠道")
        return Resolution(null, raw, emptyList())
    }

    /**
     * 从候选列表里选一个账号。
     *
     * ## 顺序
     * 1. **过滤**：`isUsable()` 且熔断器允许
     * 2. **粘性**：sessionKey 之前用过的号还在候选里就用它
     * 3. **策略**：按 [strategy] 排序后取第一个
     *
     * ## 为什么粘性优先于策略
     * 粘性是「不要打断已有对话」的硬约束，策略是「怎么分摊负载」的软偏好。
     * 为了负载均衡而打断用户的对话，代价是整段上下文重算 —— 不划算。
     * 但粘性只在「那个号还可用」时生效，它挂了照样按策略换。
     *
     * @param strategy 排序策略。null = FAILOVER（按优先级）
     * @param groupKey 轮询计数器的 key。同一路由组共用一个计数器。
     *        空串时用 candidates 的 provider 集合拼一个。
     */
    fun pick(
        candidates: List<Account>,
        sessionKey: String = "",
        strategy: com.ribbon.gateway.store.RoutingGroup.Strategy? = null,
        groupKey: String = "",
    ): Account? {
        if (candidates.isEmpty()) return null

        // ① 过滤：可用 + 熔断放行
        val alive = candidates.filter { acc ->
            acc.isUsable() && breakers.breakerFor(acc.provider, acc.uid).allowRequest()
        }
        if (alive.isEmpty()) return null

        // ② 粘性：之前那个号还在就用它
        if (sessionKey.isNotEmpty() && sticky != null) {
            val prev = sticky.get(sessionKey)
            if (prev != null) {
                val hit = alive.firstOrNull { keyOf(it) == prev }
                if (hit != null) {
                    // 不写日志：粘性命中是每个请求的正常路径，
                    // 写进去会把真正需要排查的续期/熔断日志淹没。
                    return hit
                }
                // 原号不可用了：清掉映射，下面按策略重选
                sticky.remove(sessionKey)
            }
        }

        // ③ 按策略排序
        val ordered = orderBy(alive, strategy, groupKey)
        val picked = ordered.firstOrNull()

        // ④ 记住这次选择，供下次粘性使用
        if (picked != null && sessionKey.isNotEmpty() && sticky != null) {
            sticky.put(sessionKey, keyOf(picked))
        }
        return picked
    }

    /** 账号的唯一键。与 [com.ribbon.gateway.store.StickySessionStore] 的存储格式一致。 */
    private fun keyOf(acc: Account): String = acc.provider + "/" + acc.uid

    /**
     * 按策略给候选排序。
     *
     * 四种策略的语义：
     * - **FAILOVER**：按剩余额度降序。额度多的先试，失败再换下一个。
     *   用额度而不是固定优先级，是因为固定顺序会让第一个号被持续打爆。
     * - **ROUND_ROBIN**：按计数器轮转。真正的「每次换一个」。
     * - **BALANCED**：随机打乱。让长期分布均匀，且不会所有客户端同时打同一个。
     * - **COST_FIRST**：免费额度多的优先。先用完免费的再花真钱。
     */
    private fun orderBy(
        list: List<Account>,
        strategy: com.ribbon.gateway.store.RoutingGroup.Strategy?,
        groupKey: String,
    ): List<Account> {
        if (list.size <= 1) return list
        return when (strategy) {
            com.ribbon.gateway.store.RoutingGroup.Strategy.ROUND_ROBIN -> {
                val key = groupKey.ifEmpty { list.joinToString(",") { it.provider } }
                val n = roundRobinCounters
                    .getOrPut(key) { java.util.concurrent.atomic.AtomicLong(0) }
                    .getAndIncrement()
                // 从第 n 个开始，环形遍历
                val start = ((n % list.size).toInt() + list.size) % list.size
                list.drop(start) + list.take(start)
            }

            com.ribbon.gateway.store.RoutingGroup.Strategy.BALANCED ->
                list.shuffled()

            com.ribbon.gateway.store.RoutingGroup.Strategy.COST_FIRST ->
                // 额度高的优先（免费额度通常也高），同额度保持原顺序
                list.sortedByDescending { creditsRankOf(it) }

            // FAILOVER 与 null 同义：额度降序
            else -> list.sortedByDescending { creditsRankOf(it) }
        }
    }

    companion object {
        /** 额度数据的有效期。 */
        private const val CREDITS_FRESH_MS = 6 * 3600_000L

        /**
         * 选号用的额度权重。AccountStore.creditsRank 转发到这里。
         *
         * 额度数据超过 6 小时视为过期，排在有效数据之后。
         */
        fun creditsRankOf(acc: Account): Double {
            val fresh = acc.creditsCheckedAtMs > 0L &&
                com.ribbon.gateway.core.TimeSource.millis() - acc.creditsCheckedAtMs <
                CREDITS_FRESH_MS
            if (!fresh) return -0.5
            return when {
                acc.credits > 0 -> acc.credits
                acc.credits == 0.0 -> -1.0
                else -> -0.5
            }
        }
    }

    /** 记录一次请求结果，驱动熔断状态机。 */
    fun reportResult(account: Account, success: Boolean) {
        breakers.breakerFor(account.provider, account.uid).let {
            if (success) it.onSuccess() else it.onFailure()
        }
    }
}
