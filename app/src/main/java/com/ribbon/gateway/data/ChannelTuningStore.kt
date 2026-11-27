package com.ribbon.gateway.data

import android.content.Context
import com.ribbon.gateway.channel.ChannelTuning

/**
 * 渠道调参存储。
 *
 * 键格式：`provider/key` → value（SharedPreferences）。
 *
 * ## 与旧项目的区别
 * 旧项目在每次 `set` / `clear` 后调 `ChannelTuning.invalidate()` 清缓存。
 * 新的 [ChannelTuning] 不缓存（每次现读 SharedPreferences），
 * 所以这里不需要 invalidate —— 改完立刻生效。
 */
object ChannelTuningStore {
    private const val FILE = "channel_tuning"

    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 读某渠道某键的覆盖值。null 表示没覆盖。 */
    fun get(ctx: Context, provider: String, key: String): String? =
        sp(ctx).getString("$provider/$key", null)?.takeIf { it.isNotBlank() }

    /** 写入覆盖值。空串 = 删除（恢复默认）。 */
    fun set(ctx: Context, provider: String, key: String, value: String) {
        val editor = sp(ctx).edit()
        if (value.isBlank()) {
            editor.remove("$provider/$key")
        } else {
            editor.putString("$provider/$key", value.trim())
        }
        editor.apply()
    }

    /**
     * 清空某渠道的全部覆盖值。
     *
     * 按 `"$provider/"` 前缀扫描删除，**不是**按 [ChannelTuning.K_ALL] 枚举 ——
     * K_ALL 只是「调参页显示哪些键」的清单，用它枚举会漏掉动态键
     * （如某渠道拼出的 `ua.market`）。
     *
     * 分隔符 `/` 保证 `buddy/` 不会命中 `buddy_intl/...`，渠道之间不误删。
     */
    fun clear(ctx: Context, provider: String) {
        val prefs = sp(ctx)
        val editor = prefs.edit()
        for (k in prefs.all.keys.filter { it.startsWith("$provider/") }) {
            editor.remove(k)
        }
        editor.apply()
    }

    /**
     * 该渠道是否有任何覆盖值（含动态键）。
     *
     * 判据必须与 [clear] 的前缀扫描逐字一致，否则会出现
     * 「按钮说没有、clear 却能清掉」的分裂。
     */
    fun hasAnyKey(ctx: Context, provider: String): Boolean =
        sp(ctx).all.keys.any { it.startsWith("$provider/") }

    /** 注入读取器到 [ChannelTuning]。App 启动时调一次。 */
    fun attach(ctx: Context) {
        val app = ctx.applicationContext
        ChannelTuning.reader = { provider, key -> get(app, provider, key) }
    }
}
