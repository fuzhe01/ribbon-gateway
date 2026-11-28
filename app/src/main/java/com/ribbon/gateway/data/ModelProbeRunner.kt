package com.ribbon.gateway.data

import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import org.json.JSONObject

/**
 * 模型探测执行器：取账号 → 找渠道 → 发最小请求 → 记录结果。
 * 任何一步不满足返回 [Blocked]，不产生探测结果。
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

    /** 校验结果弹窗的单行：模型名 + 状态 + 原因。 */
    data class ProbeRow(val name: String, val state: ModelProbe.State, val reason: String)

    /** 把探测结果压成一句话：可用几个、不可用按原因归类计数。 */
    fun summarize(results: List<ModelProbe.Result>): String {
        if (results.isEmpty()) return "没有探测到任何模型"
        val ok = results.count { it.state == ModelProbe.State.OK }
        val total = results.size
        if (ok == total) return "全部 " + total + " 个模型可用"

        // 按状态归类，只列非 OK 的
        val byState = results
            .filter { it.state != ModelProbe.State.OK }
            .groupingBy { it.state }
            .eachCount()
        val parts = byState.entries
            .sortedByDescending { it.value }
            .map { (st, n) -> stateLabel(st) + " " + n + " 个" }
        return "可用 " + ok + "/" + total + "，" + parts.joinToString("，")
    }

    /** 状态的中文说明。 */
    fun stateLabel(state: ModelProbe.State): String = when (state) {
        ModelProbe.State.OK -> "可用"
        ModelProbe.State.NO_ACCESS -> "未开通"
        ModelProbe.State.QUOTA -> "额度用尽"
        ModelProbe.State.RATE_LIMITED -> "限流"
        ModelProbe.State.ACCOUNT_INVALID -> "账号失效"
        ModelProbe.State.UNCLASSIFIED -> "无法判定"
    }

    /** 校验调用方给定的模型清单；[onProgress] 每完成一个模型回调一次。 */
    suspend fun run(
        ctx: android.content.Context,
        provider: String,
        models: List<String>,
        onProgress: () -> Unit = {},
    ): Outcome {
        if (models.isEmpty()) return Outcome.Stop(Blocked.EmptyList)
        val channel = ChannelRegistry.byId(provider) as? ChatChannel
            ?: return Outcome.Stop(Blocked.NoChannel)
        val store = com.ribbon.gateway.store.AccountStore.get(ctx)
        val account = store.byProvider(provider).firstOrNull { it.isUsable() }
            ?: return Outcome.Stop(Blocked.NoAccount)
        val results = mutableListOf<ModelProbe.Result>()
        for ((idx, m) in models.withIndex()) {
            // 串行 + 间隔，避免探测本身触发限流。
            if (idx > 0) runCatching { kotlinx.coroutines.delay(400) }
            val r = probeOne(channel, account, m)
            results += r
            ModelProbe.put(r)
            onProgress()
        }
        return Outcome.Done(results)
    }

    /** 对某渠道的所有已知模型做一次探测。 */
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
     * 探测单个模型：发最小请求，流式结果读首帧再判定。
     * 探测请求本身失败 → UNCLASSIFIED（不误判为 NO_ACCESS）。
     */
    private suspend fun probeOne(channel: ChatChannel, account: Account, model: String): ModelProbe.Result {
        // max_tokens=10000 + stream=true：AutoClaw 对 <10000 直接回 406；
        // 按实际产出计费，代价可忽略。
        val body = JSONObject()
            .put("model", model)
            .put("messages", org.json.JSONArray().put(
                JSONObject().put("role", "user").put("content", "hi")
            ))
            .put("max_tokens", 10_000)
            .put("stream", true)

        return try {
            val result = channel.chat(account, body)
            when (result) {
                is com.ribbon.gateway.channel.ChatResult.Streaming -> {
                    val verdict = firstEventVerdict(account.provider, model, result.stream)
                    runCatching { result.stream.close() }
                    verdict
                }
                is com.ribbon.gateway.channel.ChatResult.Failed -> {
                    ModelProbe.Result(account.provider, model, stateOf(result.kind), result.message)
                }
            }
        } catch (e: Exception) {
            RLog.e("ModelProbe", "探测失败 $model", e)
            ModelProbe.Result(account.provider, model, ModelProbe.State.UNCLASSIFIED, e.message ?: "")
        }
    }

    /** ErrorKind → 探测状态。 */
    private fun stateOf(kind: com.ribbon.gateway.channel.ErrorKind): ModelProbe.State = when (kind) {
        com.ribbon.gateway.channel.ErrorKind.Quota -> ModelProbe.State.QUOTA
        com.ribbon.gateway.channel.ErrorKind.RateLimited,
        com.ribbon.gateway.channel.ErrorKind.ModelRateLimited -> ModelProbe.State.RATE_LIMITED
        com.ribbon.gateway.channel.ErrorKind.AuthInvalid -> ModelProbe.State.ACCOUNT_INVALID
        com.ribbon.gateway.channel.ErrorKind.PolicyBlocked,
        com.ribbon.gateway.channel.ErrorKind.ModelGone -> ModelProbe.State.NO_ACCESS
        else -> ModelProbe.State.UNCLASSIFIED
    }

    /**
     * 读 SSE 流判定：拿到 choices 判 OK，错误帧按分类器归类；
     * 最多读 40 行 / 16KB，读不到可辨识事件记 UNCLASSIFIED。
     */
    private fun firstEventVerdict(
        provider: String,
        model: String,
        src: java.io.InputStream,
    ): ModelProbe.Result {
        var lines = 0
        var chars = 0
        return try {
            val reader = src.bufferedReader(Charsets.UTF_8)
            // 任务制渠道首帧前有多条 signaling 帧，窗口放宽到 40 行/16KB
            while (lines < 40 && chars < 16384) {
                val line = reader.readLine() ?: break
                lines++
                chars += line.length
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val o = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                if (o.optJSONArray("choices") != null) {
                    return ModelProbe.Result(provider, model, ModelProbe.State.OK)
                }
                if (isErrorEvent(o)) {
                    val msg = errorTextOf(o)
                    // 分类器认不出的业务码错误帧按「未开通」记，带原因供用户核对。
                    val kind = com.ribbon.gateway.channel.ErrorClassifier.classify(200, payload)
                    val state = if (kind == com.ribbon.gateway.channel.ErrorKind.Unknown) {
                        ModelProbe.State.NO_ACCESS
                    } else {
                        stateOf(kind)
                    }
                    return ModelProbe.Result(provider, model, state, msg)
                }
            }
            ModelProbe.Result(provider, model, ModelProbe.State.UNCLASSIFIED, "流里没有可辨识的首帧")
        } catch (t: Throwable) {
            ModelProbe.Result(provider, model, ModelProbe.State.UNCLASSIFIED, t.javaClass.simpleName)
        }
    }

    /** 该 SSE 事件是否是错误帧（error 对象 / error_code / 非 0 业务码）。 */
    private fun isErrorEvent(o: JSONObject): Boolean {
        if (o.optJSONObject("error") != null) return true
        if (o.optString("type").equals("error", ignoreCase = true)) return true
        val errCode = o.optString("error_code")
        if (errCode.isNotEmpty() && errCode != "0") return true
        val code = o.opt("code")
        if (code is Number && code.toInt() != 0) return true
        if (code is String && code.trim().toIntOrNull()?.let { it != 0 } == true) return true
        return false
    }

    /** 错误帧的用户可读原因。 */
    private fun errorTextOf(o: JSONObject): String {
        val err = o.optJSONObject("error")
        val fromErr = err?.optString("message").orEmpty()
            .ifEmpty { err?.optString("code").orEmpty() }
        return fromErr
            .ifEmpty { o.optString("error_msg") }
            .ifEmpty { o.optString("message") }
            .ifEmpty { o.optString("desc") }
            .ifEmpty { o.optString("error_code") }
            .ifEmpty { "上游返回错误帧" }
    }
}
