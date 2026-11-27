package com.ribbon.gateway.channel

import android.content.Context

/**
 * 协议规则（远程下发的调参覆盖）。
 *
 * ## 用途
 * 上游端点变更时，不必等 App 更新 —— 拉一份规则包覆盖
 * [ChannelTuning] 的默认值。
 *
 * ## 与旧项目的区别
 * 旧项目实现了一套完整的**签名验证包**（388 行）：
 * - 二进制信封（magic + 长度 + 签名 + 载荷）
 * - RSA-2048 验签（信任锚硬编码为某个 GitHub 仓库的 key SHA256）
 * - 防重放、大小上限、键白名单、值内容黑名单（禁 token/cookie 等）
 * - 从 `raw.githubusercontent.com/apagg/protocol-rules/` 拉取
 *
 * 那套机制的问题：**信任锚指向旧项目的私有仓库**，新项目用不了；
 * 而且验签失败的降级路径复杂，出问题时很难定位是「没拉到」还是「验签没过」。
 *
 * 这里只保留**接口形状**，实际规则从本地 asset 读（`protocol_rules.json`）。
 * 需要远程下发时再补验签 —— 但那时应该用**自己仓库**的 key。
 */
object ProtocolRules {

    private const val ASSET = "protocol_rules.json"

    /** 已加载的规则：provider → (key → value)。 */
    @Volatile private var rules: Map<String, Map<String, String>> = emptyMap()

    /** 规则来源描述（界面显示用）。 */
    @Volatile private var sourceLabel: String = "内置"

    /** 最后一条状态（界面显示用）。 */
    @Volatile private var lastResult: String = "未加载"

    /** 规则版本（界面显示用）。 */
    @Volatile private var version: String = "-"

    /** 加载规则。App 启动时调一次。 */
    fun attach(ctx: Context) {
        val text = runCatching {
            ctx.assets.open(ASSET).bufferedReader().use { it.readText() }
        }.getOrNull()
        if (text == null) {
            lastResult = "无内置规则"
            return
        }
        runCatching {
            val root = org.json.JSONObject(text)
            version = root.optString("version", "-")
            val providers = root.optJSONObject("rules") ?: org.json.JSONObject()
            val out = mutableMapOf<String, Map<String, String>>()
            for (p in providers.keys()) {
                val perProvider = providers.optJSONObject(p) ?: continue
                val map = mutableMapOf<String, String>()
                for (k in perProvider.keys()) {
                    // 只接受白名单里的键（与 ChannelTuning.K_ALL 对齐）
                    if (k !in ChannelTuning.K_ALL) continue
                    val v = perProvider.optString(k)
                    if (v.isNotEmpty()) map[k] = v
                }
                if (map.isNotEmpty()) out[p] = map
            }
            rules = out
            sourceLabel = "内置"
            lastResult = "已加载 ${out.size} 个渠道"
        }.onFailure {
            lastResult = "解析失败：${it.message}"
        }
    }

    /** 规则版本。 */
    fun ruleVersion(): String = version

    /** 规则来源。 */
    fun origin(): String = sourceLabel

    /** 最后一条状态。 */
    fun status(): String = lastResult

    /**
     * 读规则值。
     *
     * @return null 表示该 provider 没有这个键的规则。
     */
    fun str(provider: String, key: String): String? = rules[provider]?.get(key)

    /**
     * 异步刷新规则。
     *
     * 当前实现只重新读 asset —— 远程下发未实现。
     * 保留接口是为了让 UI 的「刷新」按钮有东西可调。
     */
    fun refreshAsync(ctx: Context, onDone: (String) -> Unit) {
        Thread {
            attach(ctx)
            onDone(lastResult)
        }.start()
    }

    /** 同步刷新（阻塞，供后台任务用）。 */
    fun refreshBlocking(ctx: Context): String {
        attach(ctx)
        return lastResult
    }
}
