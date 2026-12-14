package com.ribbon.gateway.net

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 加密原语。所有签名工具共用这两个函数，渠道不各写一遍 SHA-256 / HMAC-SHA256。
 */
object Crypto {

    /** SHA-256 哈希，返回小写 hex。 */
    fun sha256Hex(data: ByteArray): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(data))

    /** HMAC-SHA256，返回小写 hex。 */
    fun hmacSha256Hex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return toHex(mac.doFinal(data))
    }

    /**
     * 字节数组转小写 hex。
     * 必须按无符号取值：`"%02x".format(byte)` 会把 Byte 当有符号数，0xba 输出成 ffffffba。
     */
    fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return out.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"

    /**
     * 随机 hex 字符串。
     *
     * 用于请求 ID、会话 ID、trace ID。上游用它们做链路追踪。
     */
    fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        java.security.SecureRandom().nextBytes(bytes)
        return toHex(bytes)
    }

    /**
     * 按 RFC 3986 做百分号编码，与 Java `URLEncoder` 的区别：
     *
     * - 空格编码为 `%20`，不是 `+`
     * - `~` 不编码（URLEncoder 会编成 `%7E`，多数签名方案要求保留）
     * - 保留 `A-Z a-z 0-9 - . _ ~`
     *
     * 华为云 SDK-HMAC-SHA256 要求这种编码；AWS SigV4 也是同一套。
     */
    fun pctEncode(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            when {
                v in 'A'.code..'Z'.code || v in 'a'.code..'z'.code ||
                    v in '0'.code..'9'.code || v == '-'.code ||
                    v == '.'.code || v == '_'.code || v == '~'.code -> sb.append(v.toChar())
                else -> sb.append('%').append("%02X".format(v))
            }
        }
        return sb.toString()
    }

    /**
     * 把路径按 `/` 分段，每段单独 [pctEncode] 后重新拼回。
     *
     * 路径里的 `/` 是分隔符，不该被编码；但每段内部可能有需要编码的字符。
     * 整体编码会把 `/` 也编成 `%2F`，导致签名不匹配。
     */
    fun encodePath(path: String): String =
        path.split('/').joinToString("/") { pctEncode(it) }
}
