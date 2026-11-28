package com.ribbon.gateway.data

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import java.io.File
import org.json.JSONObject

/**
 * 模型探测结果缓存：记录每个模型在当前账号下可用/限流/额度用尽的判定，
 * 落盘后下次进页面直接显示。
 */
object ModelProbe {

    /** 探测状态。 */
    enum class State {
        /** 可用。 */
        OK,

        /** 未开通（账号没开通这个模型）。 */
        NO_ACCESS,

        /** 额度用尽。 */
        QUOTA,

        /** 限流。 */
        RATE_LIMITED,

        /** 账号凭据失效（不是模型问题，重新登录可恢复）。 */
        ACCOUNT_INVALID,

        /** 无法判定（探测请求本身失败）。 */
        UNCLASSIFIED,
    }

    /** 单个模型的探测结果。 */
    data class Result(
        val provider: String,
        val model: String,
        val state: State,
        val message: String = "",
        val atMs: Long = TimeSource.millis(),
    ) {
        val key: String get() = "$provider/$model"

        fun toJson(): JSONObject = JSONObject().apply {
            put("provider", provider)
            put("model", model)
            put("state", state.name)
            put("message", message)
            put("at", atMs)
        }

        companion object {
            fun fromJson(o: JSONObject): Result = Result(
                provider = o.optString("provider"),
                model = o.optString("model"),
                state = runCatching { State.valueOf(o.optString("state")) }
                    .getOrDefault(State.UNCLASSIFIED),
                message = o.optString("message"),
                atMs = o.optLong("at", 0L),
            )
        }
    }

    private const val FILE = "model_probe.json"
    private var file: File? = null
    private val results = mutableMapOf<String, Result>()
    private val lock = Any()

    fun attach(dir: File) {
        synchronized(lock) {
            file = File(dir, FILE)
            load()
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.exists()) return
        runCatching {
            val arr = org.json.JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val r = Result.fromJson(arr.getJSONObject(i))
                results[r.key] = r
            }
        }.onFailure {
            RLog.w("ModelProbe", "探测结果加载失败: ${it.message}")
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val arr = org.json.JSONArray()
            synchronized(lock) {
                results.values.forEach { arr.put(it.toJson()) }
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            RLog.e("ModelProbe", "探测结果保存失败: ${it.message}")
        }
    }

    fun get(provider: String, model: String): Result? = synchronized(lock) {
        results["$provider/$model"]
    }

    fun put(r: Result) {
        synchronized(lock) {
            results[r.key] = r
        }
        save()
    }

    /** 清掉某渠道的所有探测结果（渠道重配或重新登录后调用）。 */
    fun clear(provider: String) {
        synchronized(lock) {
            results.keys.removeAll { it.startsWith("$provider/") }
        }
        save()
    }
}
