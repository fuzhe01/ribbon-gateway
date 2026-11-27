package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 网络与网关偏好。
 *
 * 对照旧项目 NetworkPrefs，只保留 UI 实际用到的成员。
 */
object NetworkPrefs {
    /**
     * 界面上显示的访问地址。
     *
     * 允许局域网时给真实 IP，否则给 127.0.0.1 ——
     * 用户拿这个地址填到别的客户端里，显示错了就连不上。
     */
    fun displayHost(ctx: android.content.Context): String =
        if (allowLan(ctx)) LanAddress.realIp().ifEmpty { "127.0.0.1" } else "127.0.0.1"

    private const val FILE = "network"
    private const val KEY_PORT = "port"
    private const val KEY_LAN = "allow_lan"
    const val DEFAULT_PORT = 8790
    const val PORT_MIN = 1024
    const val PORT_MAX = 65535 - 9

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun port(ctx: Context): Int = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT)

    fun setPort(ctx: Context, port: Int) {
        sp(ctx).edit().putInt(KEY_PORT, port).apply()
    }

    fun allowLan(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LAN, false)

    fun setAllowLan(ctx: Context, allow: Boolean) {
        sp(ctx).edit().putBoolean(KEY_LAN, allow).apply()
    }
}

/**
 * API Key 存储。
 *
 * 对照旧项目 ApiKeyStore，只保留 UI 用到的 `get` / `isNoKey`。
 *
 * 空 key = 不校验（方便本地调试）。用户设置了 key 才校验。
 */
object ApiKeyStore {
    /**
     * 重新生成一个随机 key。
     *
     * 用于「怀疑 key 泄露了」的场景 —— 换掉之后旧客户端立刻 401。
     */
    fun regenerate(ctx: Context): String {
        val key = "rg-" + com.ribbon.gateway.net.Crypto.randomHex(24)
        set(ctx, key, noKey = false)
        return key
    }

    /** 设为「不校验 key」（局域网内图省事）。 */
    fun setNoKey(ctx: Context) {
        set(ctx, key = "", noKey = true)
    }

    /**
     * 开关「不校验 key」。界面用这个双向版本。
     *
     * 关掉时如果当前 key 是空的，自动生成一个新的 ——
     * 否则会落到「noKey=false 且 key 为空」的状态，
     * 而空 key 的语义就是「不校验」，开关看起来打开了其实没生效。
     */
    fun setNoKey(ctx: Context, enabled: Boolean) {
        if (enabled) {
            set(ctx, key = "", noKey = true)
        } else {
            val cur = get(ctx)
            if (cur.isEmpty()) regenerate(ctx) else set(ctx, key = cur, noKey = false)
        }
    }

    private const val FILE = "api_key.txt"
    private const val PREF = "access_key"
    private const val K_KEY = "key"
    private const val K_NOKEY = "no_key"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun get(ctx: Context): String = sp(ctx).getString(K_KEY, "") ?: ""

    fun isNoKey(ctx: Context): Boolean = sp(ctx).getBoolean(K_NOKEY, false)

    fun set(ctx: Context, key: String, noKey: Boolean) {
        sp(ctx).edit().putString(K_KEY, key).putBoolean(K_NOKEY, noKey).apply()
    }
}

/**
 * 获取本机局域网 IP。
 *
 * 对照旧项目 LanAddress。
 */
object LanAddress {
    fun realIp(): String {
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            if (ifaces == null) return ""
            // Java Enumeration 的判定方法叫 hasMoreElements，不是 hasElements
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.interfaceAddresses) {
                    val ip = addr.address.hostAddress.orEmpty()
                    if (ip.isNotEmpty() && !ip.startsWith("127.")) return ip
                }
            }
        } catch (e: Exception) {
            // 读不到就返回空，UI 会显示「未检测到」
        }
        return ""
    }
}
