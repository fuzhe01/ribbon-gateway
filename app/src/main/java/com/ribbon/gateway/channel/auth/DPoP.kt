package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * DPoP（Demonstrating Proof-of-Possession）JWS 签名。
 *
 * ## 协议来源
 * 对照 pack.js 的 `signDpopJws` / `generateDpopKeyPair`（华为云 CodeArts 登录）。
 *
 * ## DPoP 是什么
 * 一种 OAuth 2.0 的持有证明机制：客户端用私钥签一个 JWT，
 * 服务端用 JWT 头里带的公钥验签，证明「这个请求确实来自持有私钥的客户端」。
 * 防止 refresh_token 被窃取后重放。
 *
 * ## JWT 结构
 * - Header：`{"alg":"ES256","typ":"dpop+jwt","jwk":{公钥 JWK}}`
 * - Payload：`{"htm":"POST","htu":"<tokenURL>","iat":<秒>,"jti":"<随机hex>"}`
 * - 签名：ES256（ECDSA P-256 + SHA-256）
 *
 * ## 为什么不用 JWT 库
 * 项目没有 JWT 依赖，且 DPoP 的 payload 只有 4 个字段，
 * 手工拼 base64url 比引一个库更轻。
 */
object DPop {

    /**
     * DPoP 密钥对（P-256）。
     *
     * 登录时生成，之后一直用同一对密钥续期 ——
     * 换密钥会让服务端认不出是同一客户端。
     */
    data class KeyPairJwk(
        val keyPair: KeyPair,
        /** 私钥 JWK（JSON 字符串），持久化用。 */
        val privateKeyJwk: String,
        /** 公钥 JWK（JSON 字符串），JWT 头里带。 */
        val publicKeyJwk: String,
    )

    private const val CURVE = "secp256r1"
    private const val ALG = "ES256"

    /** 生成新的 P-256 密钥对。 */
    fun generateKeyPair(): KeyPairJwk {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE))
        val kp = kpg.generateKeyPair()
        return KeyPairJwk(
            keyPair = kp,
            privateKeyJwk = ecPrivateToJwk(kp),
            publicKeyJwk = ecPublicToJwk(kp),
        )
    }

    /**
     * 签名生成 DPoP JWT。
     *
     * @param kp 密钥对
     * @param htm HTTP 方法（大写）
     * @param htu 目标 URL（不带 query）
     */
    fun sign(kp: KeyPairJwk, htm: String, htu: String): String {
        val header = JSONObject()
            .put("alg", ALG)
            .put("typ", "dpop+jwt")
            .put("jwk", JSONObject(kp.publicKeyJwk))
            .toString()
        val payload = JSONObject()
            .put("htm", htm)
            .put("htu", htu)
            .put("iat", System.currentTimeMillis() / 1000)
            .put("jti", com.ribbon.gateway.net.Crypto.randomHex(32))
            .toString()

        val signingInput = "${b64url(header.toByteArray())}.${b64url(payload.toByteArray())}"

        // ES256 = ECDSA with SHA-256
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(kp.keyPair.private)
        signer.update(signingInput.toByteArray(Charsets.US_ASCII))
        val derSig = signer.sign()

        // JWS 要求签名的 R||S 定长拼接，不是 DER
        val rawSig = derToRaw(derSig)
        return "$signingInput.${b64url(rawSig)}"
    }

    /** base64url 编码（无 padding）。 */
    private fun b64url(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(data)

    /**
     * DER 签名 → R||S 定长拼接。
     *
     * Android 的 `Signature.sign()` 返回 DER 编码（SEQUENCE{INTEGER r, INTEGER s}），
     * 而 JWS 要求固定 32+32 字节。不转换的话服务端验签失败。
     */
    private fun derToRaw(der: ByteArray): ByteArray {
        var offset = 0
        require(der[offset++] == 0x30.toByte()) { "不是 DER SEQUENCE" }
        // 跳过长度（可能是长格式）
        if (der[offset].toInt() and 0x80 != 0) {
            offset += (der[offset].toInt() and 0x7F) + 1
        } else {
            offset++
        }
        val out = ByteArray(64)
        // R
        require(der[offset++] == 0x02.toByte()) { "缺少 R INTEGER" }
        val rLen = der[offset++].toInt()
        offset += copyFixed(der, offset, rLen, out, 0)
        // S
        require(der[offset++] == 0x02.toByte()) { "缺少 S INTEGER" }
        val sLen = der[offset++].toInt()
        copyFixed(der, offset, sLen, out, 32)
        return out
    }

    /** 把 [len] 字节的整数拷到 [out] 的 [dest] 起 32 字节（右对齐，去前导 0）。 */
    private fun copyFixed(src: ByteArray, srcOff: Int, len: Int, out: ByteArray, dest: Int): Int {
        // 去掉前导 0
        var start = srcOff
        var l = len
        while (l > 32) {
            start++
            l--
        }
        System.arraycopy(src, start, out, dest + (32 - l), l)
        return len
    }

    /** 导出 EC 公钥为 JWK。 */
    private fun ecPublicToJwk(kp: KeyPair): String {
        val pub = kp.public as ECPublicKey
        val x = pub.w.affineX.toByteArray().let { trimTo32(it) }
        val y = pub.w.affineY.toByteArray().let { trimTo32(it) }
        return JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("x", b64url(x))
            .put("y", b64url(y))
            .toString()
    }

    /** 导出 EC 私钥为 JWK。 */
    private fun ecPrivateToJwk(kp: KeyPair): String {
        val priv = kp.private as ECPrivateKey
        val d = trimTo32(priv.s.toByteArray())
        return JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("d", b64url(d))
            .toString()
    }

    /** 把 BigInteger 的字节数组裁成 32 字节（去前导 0 或补 0）。 */
    private fun trimTo32(b: ByteArray): ByteArray {
        val out = ByteArray(32)
        if (b.size > 32) {
            System.arraycopy(b, b.size - 32, out, 0, 32)
        } else {
            System.arraycopy(b, 0, out, 32 - b.size, b.size)
        }
        return out
    }
}

/**
 * 华为云 STS OAuth 2.0 续期。
 *
 * ## 端点
 * `POST https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens`
 *
 * ## 关键约束（对照 pack.js requestToken）
 * 1. **body 是 form-urlencoded**，不是 JSON
 * 2. **必须带 DPoP 头**（JWT 签名）
 * 3. **refresh_token 一次性**：用掉就作废，新值必须立即持久化
 * 4. 特定错误码是终态（`invalid_grant` / `ExpiredRefreshToken` / `STS5.1806`），
 *    重试一万次也没用
 */
object HuaweiSts {

    private const val ENDPOINT = "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens"
    private const val CLIENT_ID = "codearts-agent"

    /** 续期结果。 */
    data class Credential(
        val accessKeyId: String,
        val secretAccessKey: String,
        val securityToken: String,
        val expiresAt: String,
        val refreshToken: String,
    )

    /** 终态错误：refresh_token 已废，需重新登录。 */
    class TokenExpired(message: String) : Exception(message)

    /**
     * 用 refresh_token 换新凭据。
     *
     * @param dpop DPoP 密钥对（登录时生成，续期时复用）
     * @param provider 渠道 id。给了就按它读 ChannelTuning 覆盖值，
     *        没给就用默认端点 —— 保持对旧调用的兼容。
     * @throws TokenExpired refresh_token 已失效（不重试）
     * @throws java.io.IOException 网络层失败（可重试）
     */
    fun refresh(
        refreshToken: String,
        codeVerifier: String,
        dpop: DPop.KeyPairJwk,
        provider: String = "",
    ): Credential {
        // 端点可被调参覆盖：华为云换 region 时只改 stsHost + epRefresh。
        // DPoP 签名要签完整 URL（含 host 和 path），所以必须用同一个值。
        val endpoint = if (provider.isEmpty()) {
            ENDPOINT
        } else {
            val host = com.ribbon.gateway.channel.ChannelTuning.str(
                provider, com.ribbon.gateway.channel.ChannelTuning.K_STS,
                "https://sts.cn-north-4.myhuaweicloud.com",
            )
            val path = com.ribbon.gateway.channel.ChannelTuning.str(
                provider, com.ribbon.gateway.channel.ChannelTuning.K_EP_REFRESH,
                "/v1/oauth2/tokens",
            )
            host.trimEnd('/') + path
        }
        val clientId = if (provider.isEmpty()) CLIENT_ID else {
            com.ribbon.gateway.channel.ChannelTuning.str(provider, "stsClientId", CLIENT_ID)
        }

        val body = listOf(
            "client_id" to clientId,
            "code_verifier" to codeVerifier,
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
        ).joinToString("&") { (k, v) ->
            "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }

        val proof = DPop.sign(dpop, "POST", endpoint)
        val req = Request.Builder()
            .url(endpoint)
            .headers(
                mapOf(
                    "DPoP" to proof,
                    "Content-Type" to "application/x-www-form-urlencoded",
                ).toHeaders()
            )
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()

        val resp = Http.client.newCall(req).execute()
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        val data = runCatching { JSONObject(text) }.getOrNull()
        val creds = data?.optJSONObject("credentials")
        if (code !in 200..299 || creds == null) {
            val errorCode = data?.optString("error_code").orEmpty()
            val error = data?.optString("error").orEmpty()
            val errorMsg = data?.optString("error_msg").orEmpty()
            RLog.e("HuaweiSts", "续期失败 HTTP $code: $text")

            // 终态：refresh_token 用过了 / 过期了，重试无意义
            if (error == "invalid_grant" ||
                errorCode.contains("ExpiredRefreshToken") ||
                errorCode.contains("STS5.1806") ||
                errorMsg.contains("refresh token has been used", ignoreCase = true)
            ) {
                throw TokenExpired("refresh_token 已失效 $errorCode，请重新登录")
            }
            throw java.io.IOException("STS 续期失败 HTTP $code: $errorCode $errorMsg")
        }

        return Credential(
            accessKeyId = creds.optString("access"),
            secretAccessKey = creds.optString("secret"),
            securityToken = creds.optString("securitytoken")
                .ifEmpty { creds.optString("securityToken") },
            expiresAt = creds.optString("expires_at").ifEmpty { creds.optString("expiresAt") },
            refreshToken = creds.optString("refresh_token").ifEmpty { refreshToken },
        )
    }
}
