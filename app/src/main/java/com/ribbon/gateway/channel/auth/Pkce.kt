package com.ribbon.gateway.channel.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * PKCE（RFC 7636）code_verifier / code_challenge 生成。
 *
 * 对照参考项目 `generatePkcePair`：verifier = base64url(随机 48 字节)，
 * challenge = base64url(SHA-256(verifier))，都不带 padding。
 */
object Pkce {

    /** 一对 PKCE 值。 */
    data class Pair(val verifier: String, val challenge: String)

    private const val VERIFIER_BYTES = 48

    /** 生成一对新的 PKCE 值。 */
    fun generate(): Pair {
        val bytes = ByteArray(VERIFIER_BYTES)
        SecureRandom().nextBytes(bytes)
        val verifier = b64url(bytes)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Pair(verifier, b64url(digest))
    }

    /** base64url 编码，无 padding。 */
    fun b64url(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)
}
