package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences

/** 网络与网关偏好（端口、局域网开关）。 */
object NetworkPrefs {
    /** 界面显示的访问地址：允许局域网给真实 IP，否则给 127.0.0.1。 */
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

/** API Key 存储。空 key = 不校验，设置了 key 才校验。 */
object ApiKeyStore {
    /** 重新生成随机 key，旧 key 立即失效。 */
    fun regenerate(ctx: Context): String {
        val key = "rg-" + com.ribbon.gateway.net.Crypto.randomHex(24)
        set(ctx, key, noKey = false)
        return key
    }

    /** 设为「不校验 key」。 */
    fun setNoKey(ctx: Context) {
        set(ctx, key = "", noKey = true)
    }

    /** 开关「不校验 key」；关闭时若当前 key 为空则自动生成新 key。 */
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

/** 获取本机局域网 IP，读不到返回空串。 */
object LanAddress {
    fun realIp(): String {
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            if (ifaces == null) return ""
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.interfaceAddresses) {
                    val ip = addr.address.hostAddress.orEmpty()
                    if (ip.isNotEmpty() && !ip.startsWith("127.")) return ip
                }
            }
        } catch (e: Exception) {
            // 读不到返回空串，UI 显示「未检测到」
        }
        return ""
    }
}
