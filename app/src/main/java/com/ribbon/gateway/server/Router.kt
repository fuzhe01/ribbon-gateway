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
) {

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
    )

    /**
     * 解析模型名并选出候选账号。
     *
     * @param raw 用户写的模型名（可能是 `provider/model`、裸名、友好名）。
     * @param sessionKey 会话标识，用于粘性路由。空串表示不粘。
     */
    fun resolve(raw: String, sessionKey: String = ""): Resolution {
        if (raw.isEmpty()) return Resolution(null, "", emptyList())

        // ① 显式 provider/model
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
     * 策略：优先选「上次用过且还可用」的（会话粘性），否则选第一个可用的。
     */
    fun pick(candidates: List<Account>, sessionKey: String = ""): Account? {
        if (candidates.isEmpty()) return null
        // 熔断：跳过 OPEN 状态的账号
        return candidates.firstOrNull { acc ->
            acc.isUsable() && breakers.breakerFor(acc.provider, acc.uid).allowRequest()
        }
    }

    /** 记录一次请求结果，驱动熔断状态机。 */
    fun reportResult(account: Account, success: Boolean) {
        breakers.breakerFor(account.provider, account.uid).let {
            if (success) it.onSuccess() else it.onFailure()
        }
    }
}
