package com.ribbon.gateway.data

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import org.json.JSONObject

/**
 * 模型探测执行器。
 *
 * 对照旧项目 ModelProbeRunner，只保留 UI 用到的 [Blocked] / [Outcome]。
 *
 * 探测流程：取账号 → 找渠道 → 发最小请求 → 记录结果。
 * 任何一步不满足就返回 [Blocked]，不产生探测结果。
 */
object ModelProbeRunner {

    /** 探测被阻止的原因。 */
    sealed class Blocked {
        /** 没有注册这个渠道。 */
        object NoChannel : Blocked()

        /** 该渠道没有可用账号。 */
        object NoAccount : Blocked()

        /** 该渠道没有已知模型。 */
        object EmptyList : Blocked()
    }

    /** 探测结束。 */
    sealed class Outcome {
        /** 探测完成，有结果。 */
        data class Done(val results: List<ModelProbe.Result>) : Outcome()

        /** 探测被阻止。 */
        data class Stop(val reason: Blocked) : Outcome()
    }

    /**
     * 对某渠道的所有模型做一次探测。
     *
     * @param pool 账号池。
     * @param provider 渠道 id。
     * @return 探测结果或阻止原因。
     */
    suspend fun probe(pool: AccountPool, provider: String): Outcome {
        val channel = ChannelRegistry.byId(provider) as? ChatChannel
            ?: return Outcome.Stop(Blocked.NoChannel)

        val accounts = pool.byProvider(provider).filter { it.isUsable() }
        if (accounts.isEmpty()) return Outcome.Stop(Blocked.NoAccount)

        var modelList = emptyList<String>()
        for (acc in accounts) {
            if (acc.knownModels.isNotEmpty()) {
                modelList = acc.knownModels
                break
            }
        }
        if (modelList.isEmpty()) return Outcome.Stop(Blocked.EmptyList)

        val account = accounts.first()
        var results = emptyList<ModelProbe.Result>()
        for (model in modelList) {
            val r = probeOne(channel, account, model)
            results = results + r
            ModelProbe.put(r)
        }
        return Outcome.Done(results)
    }

    /**
     * 探测单个模型。
     *
     * 发一个最小请求，根据响应分类状态。
     * 探测请求本身失败 → UNCLASSIFIED（不误判为 NO_ACCESS）。
     */
    private suspend fun probeOne(channel: ChatChannel, account: Account, model: String): ModelProbe.Result {
        val body = JSONObject()
            .put("model", model)
            .put("messages", org.json.JSONArray().put(
                JSONObject().put("role", "user").put("content", "hi")
            ))
            .put("max_tokens", 1)

        return try {
            val result = channel.chat(account, body)
            when (result) {
                is com.ribbon.gateway.channel.ChatResult.Streaming -> {
                    result.stream.close()
                    ModelProbe.Result(account.provider, model, ModelProbe.State.OK)
                }
                is com.ribbon.gateway.channel.ChatResult.Failed -> {
                    val state = when (result.kind) {
                        com.ribbon.gateway.channel.ErrorKind.Quota -> ModelProbe.State.QUOTA
                        com.ribbon.gateway.channel.ErrorKind.RateLimited -> ModelProbe.State.RATE_LIMITED
                        com.ribbon.gateway.channel.ErrorKind.PolicyBlocked -> ModelProbe.State.NO_ACCESS
                        else -> ModelProbe.State.UNCLASSIFIED
                    }
                    ModelProbe.Result(account.provider, model, state, result.message)
                }
            }
        } catch (e: Exception) {
            RLog.e("ModelProbe", "探测失败 $model", e)
            ModelProbe.Result(account.provider, model, ModelProbe.State.UNCLASSIFIED, e.message ?: "")
        }
    }
}
