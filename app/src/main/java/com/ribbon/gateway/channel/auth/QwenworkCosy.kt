package com.ribbon.gateway.channel.auth

import android.util.Base64
import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 千问办公的 cosy 协议编码器。
 *
 * ## 这套东西做什么
 * 阿里系客户端（Qoder Work / 千问办公）不发普通 JSON，而是：
 * 1. **自定义 base64 变体**编码请求体（倒序字母表 + 每 3 段重排）
 * 2. 把用户身份 AES 加密后 **RSA 包装密钥**
 * 3. 用 MD5 对「载荷 + 密钥 + 时间戳 + body + 路径」签名
 * 4. 塞进 `Authorization: Bearer COSY.<payload>.<sig>`
 *
 * ## 为什么要照抄而不是简化
 * 服务端会逐项校验：字母表不对 → body 解不出来；时间戳偏差过大 → 拒绝；
 * 签名串的字段顺序不对 → 签名不匹配。这不是「可选装饰」，
 * 每一处都参与校验，少一样就是 401 或业务码 101。
 */
object QwenworkCosy {

    /** 客户端版本。上游按这个决定返回哪些能力。 */
    const val APP_VERSION = "2.1.0"
    const val APP_RELEASE = "2.1.0"

    /** cosy 协议版本。 */
    const val COSY_VERSION = "1.1.59"

    const val CONTENT_TYPE = "application/json"

    /** Web 端 UA。访问 /user/info 这类网页端点时用。 */
    val WEB_UA: String get() = "qoderwork/" + APP_VERSION

    /**
     * 自定义 base64 字母表。
     *
     * 与标准 base64 的字符集完全不同 —— 顺序也被打乱过。
     * 用它编码的 body 只有同样用这张表的解码器能读。
     */
    private const val ALPHABET =
        "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!"

    private const val PAD = '$'

    /** 上游 RSA 公钥（用来包 AES 密钥）。硬编码在客户端里。 */
    private const val RSA_PUB_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDA8iMH5c02LilrsERw9t6Pv5Nc" +
            "4k6Pz1EaDicBMpdpxKduSZu5OANqUq8er4GM95omAGIOPOh+Nx0spthYA2BqGz+l" +
            "6HRkPJ7S236FZz73In/KVuLnwI8JJ2CbuJap8kvheCCZpmAWpb/cPx/3Vr/J6I17" +
            "XcW+ML9FoCI6AOvOzwIDAQAB"

    /**
     * 编码请求体。
     *
     * 两步：自定义 base64 → 三段重排。
     *
     * 重排的作用是打乱 base64 的分组边界，
     * 让标准的 base64 解码器读出来是垃圾。
     */
    fun encodeBody(text: String): String =
        swapThirds(segmentEncode(text.toByteArray(Charsets.UTF_8)))

    private fun segmentEncode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 4 / 3 + 8)
        var acc = 0
        var nb = 0
        for (b in bytes) {
            acc = ((acc shl 8) or (b.toInt() and 0xFF)) and 0xFFFFFF
            nb += 8
            while (nb >= 6) {
                nb -= 6
                sb.append(ALPHABET[(acc shr nb) and 63])
            }
        }
        if (nb > 0) sb.append(ALPHABET[(acc shl (6 - nb)) and 63])
        // 补齐到 4 的倍数，用 $ 而不是 =
        while (sb.length % 4 != 0) sb.append(PAD)
        return sb.toString()
    }

    /**
     * 三段重排：把字符串切成三等份，按 [3段][2段][1段] 顺序重排。
     *
     * 例：`[A][B][C]` → `[C][B][A]` 的环形移位。
     */
    private fun swapThirds(s: String): String {
        val t = s.length / 3
        if (t == 0) return s
        return s.substring(s.length - t) +
            s.substring(t, s.length - t) +
            s.substring(0, t)
    }

    /**
     * 把用户身份加密成上游认识的形态。
     *
     * 两级加密：
     * 1. 生成 16 字节随机 key，AES/CBC 加密 `{uid, name, email, security_oauth_token}`
     * 2. 用内置 RSA 公钥加密那个 key
     *
     * @return (加密后的身份 JSON 的 base64, RSA 包装后的 key 的 base64)
     */
    private fun userBlob(
        uid: String,
        name: String,
        email: String,
        access: String,
    ): Pair<String, String> {
        val raw = JSONObject()
            .put("uid", uid)
            .put("aid", "")
            .put("name", name)
            .put("email", email)
            .put("security_oauth_token", access)
            .toString()

        // key 和 IV 是同一个 16 字节串（上游就这么做的）
        val keyHex = UUID.randomUUID().toString().replace("-", "").take(16)
        val key = keyHex.toByteArray(Charsets.US_ASCII)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        val info = Base64.encodeToString(
            cipher.doFinal(raw.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )

        val spec = X509EncodedKeySpec(Base64.decode(RSA_PUB_B64, Base64.DEFAULT))
        val pub = KeyFactory.getInstance("RSA").generatePublic(spec)
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        rsa.init(Cipher.ENCRYPT_MODE, pub)
        val wrapped = Base64.encodeToString(rsa.doFinal(key), Base64.NO_WRAP)
        return info to wrapped
    }

    /**
     * 构造完整请求头。
     *
     * @param url 完整请求 URL（签名要用路径部分）
     * @param body 已编码的请求体
     * @param chat true = 对话请求（会砍掉几个头、加模型相关头）
     */
    fun headers(
        url: String,
        body: String,
        machineId: String,
        uid: String,
        name: String,
        email: String,
        access: String,
        chat: Boolean = false,
        modelKey: String = "",
    ): Map<String, String> {
        val ts = System.currentTimeMillis() / 1000
        val (info, blobKey) = userBlob(uid, name, email, access)

        val payloadJson = JSONObject()
            .put("version", "v1")
            .put("requestId", UUID.randomUUID().toString())
            .put("info", info)
            .put("cosyVersion", COSY_VERSION)
            .put("ideVersion", "")
            .toString()
        val payload = Base64.encodeToString(
            payloadJson.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )

        // 签名串的路径要剥掉 /algo 前缀 —— 上游就是这么算的，
        // 少剥一层签名就不匹配
        var path = runCatching { java.net.URI(url).path }.getOrNull().orEmpty()
        if (path.startsWith("/algo")) path = path.substring(5)

        // 字段顺序参与签名，不能调整
        val src = payload + "\n" + blobKey + "\n" + ts + "\n" + body + "\n" + path
        val sig = MessageDigest.getInstance("MD5")
            .digest(src.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        val m = LinkedHashMap<String, String>()
        m["Accept"] = if (chat) "text/event-stream" else "application/json"
        m["Accept-Encoding"] = "identity"
        m["Content-Type"] = CONTENT_TYPE
        m["Authorization"] = "Bearer COSY." + payload + "." + sig
        m["Cosy-Business-Product"] = "qoder_work"
        m["Cosy-Business-Type"] = "agent"
        m["Cosy-ClientIp"] = machineId
        m["Cosy-ClientType"] = "6"
        m["Cosy-Data-Policy"] = "disagree"
        m["Cosy-Date"] = ts.toString()
        m["Cosy-Key"] = blobKey
        m["Cosy-MachineId"] = machineId
        m["Cosy-MachineToken"] = machineId
        m["Cosy-MachineType"] = "5"
        m["Cosy-MachineOS"] = "aarch64_android"
        m["Cosy-Scene"] = "qwork"
        m["Cosy-User"] = uid
        m["Cosy-Version"] = COSY_VERSION
        m["Login-Version"] = "v2"
        m["User-Agent"] = "qoderwork/" + APP_VERSION
        m["X-Request-Id"] = UUID.randomUUID().toString()
        m["X-QwenWork-Version"] = APP_VERSION
        m["X-QwenWork-Release-Version"] = APP_RELEASE
        m["X-QwenWork-Build"] = APP_RELEASE.substringAfter('-', "")
        m["X-QwenWork-Platform"] = "android"
        m["X-QwenWork-Arch"] = "aarch64"
        m["X-QwenWork-Channel"] = "stable"

        if (chat) {
            // 对话请求砍掉这三个头 —— 上游对 SSE 走另一套校验
            m.remove("Cosy-ClientIp")
            m.remove("Cosy-MachineToken")
            m.remove("Cosy-MachineType")
            m["Cache-Control"] = "no-cache"
            m["X-Model-Key"] = modelKey
            m["X-Model-Source"] = "system"
        }
        return m
    }

    /**
     * 从 JWT 里读 (uid, name, email)。
     *
     * 千问办公的 access_token 是 JWT，claims 里有用户信息，
     * 不用额外调 /user/info 就能拿到构建头所需的三项。
     */
    fun jwtClaims(jwt: String): Triple<String, String, String> {
        return try {
            val parts = jwt.split(".")
            if (parts.size < 2) return Triple("", "", "")
            var p = parts[1].replace('-', '+').replace('_', '/')
            while (p.length % 4 != 0) p += "="
            val json = String(Base64.decode(p, Base64.DEFAULT), Charsets.UTF_8)
            val o = JSONObject(json)
            Triple(
                o.optString("user_id").ifEmpty { o.optString("sub") },
                o.optString("username"),
                o.optString("email"),
            )
        } catch (e: Exception) {
            Triple("", "", "")
        }
    }
}
