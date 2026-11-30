package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64

/**
 * DPoP（OAuth 2.0 持有证明）JWS 签名，手工拼 base64url。
 * Header {alg:ES256, typ:dpop+jwt, jwk:公钥}；
 * Payload {htm, htu, iat, jti}；签名 ES256（ECDSA P-256 + SHA-256）。
 */
object DPop {

    /** DPoP 密钥对（P-256）：登录时生成，续期复用同一对密钥。 */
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

    /** P-256 阶 n 与 n/2：S 大于 n/2 时取 n-S（低 S 归一，JWS 验签方要求）。 */
    private val P256_N = java.math.BigInteger(
        "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
    private val P256_HALF = P256_N.shiftRight(1)

    /**
     * DER 签名 → R||S 定长拼接。
     *
     * Android 的 `Signature.sign()` 返回 DER 编码（SEQUENCE{INTEGER r, INTEGER s}），
     * 而 JWS 要求固定 32+32 字节。不转换的话服务端验签失败。
     * S 做低值归一：s > n/2 时用 n-s，两种取值数学等价但验签方只收低值。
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
        var s = java.math.BigInteger(1, out.copyOfRange(32, 64))
        if (s > P256_HALF) s = P256_N.subtract(s)
        val sBytes = s.toByteArray()
        val fixed = ByteArray(32)
        val src = if (sBytes.size > 32) sBytes.copyOfRange(sBytes.size - 32, sBytes.size) else sBytes
        System.arraycopy(src, 0, fixed, 32 - src.size, src.size)
        System.arraycopy(fixed, 0, out, 32, 32)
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

    /** 导出 EC 私钥为 JWK（含 x/y/d，续期恢复与 DPoP 头都用得到）。 */
    private fun ecPrivateToJwk(kp: KeyPair): String {
        val priv = kp.private as ECPrivateKey
        val pub = kp.public as ECPublicKey
        val d = trimTo32(priv.s.toByteArray())
        val x = trimTo32(pub.w.affineX.toByteArray())
        val y = trimTo32(pub.w.affineY.toByteArray())
        return JSONObject()
            .put("kty", "EC")
            .put("crv", "P-256")
            .put("x", b64url(x))
            .put("y", b64url(y))
            .put("d", b64url(d))
            .toString()
    }

    /** 从落盘 JWK 恢复密钥对；只含 d 的旧数据由 d 推导公钥点。 */
    fun restoreKeyPair(jwkJson: String): KeyPairJwk {
        val jwk = JSONObject(jwkJson)
        val d = BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("d")))
        val params = AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec(CURVE)) }
            .getParameterSpec(ECParameterSpec::class.java)
        val kf = KeyFactory.getInstance("EC")
        val priv = kf.generatePrivate(ECPrivateKeySpec(d, params))
        val point = if (jwk.has("x") && jwk.has("y")) {
            ECPoint(
                BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("x"))),
                BigInteger(1, Base64.getUrlDecoder().decode(jwk.getString("y"))),
            )
        } else {
            publicPointFromD(d)
        }
        val pub = kf.generatePublic(ECPublicKeySpec(point, params))
        val kp = KeyPair(pub, priv)
        return KeyPairJwk(
            keyPair = kp,
            privateKeyJwk = ecPrivateToJwk(kp),
            publicKeyJwk = ecPublicToJwk(kp),
        )
    }

    /** P-256 曲线参数：素数 p、系数 a、基点 G。 */
    private val P256_P = BigInteger(
        "FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val P256_A = BigInteger.valueOf(-3).mod(P256_P)
    private val P256_GX = BigInteger(
        "6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16)
    private val P256_GY = BigInteger(
        "4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16)

    /** 由私钥 d 推导公钥点 d×G（仿射 double-and-add）。 */
    fun publicPointFromD(d: BigInteger): ECPoint {
        var rx: BigInteger? = null
        var ry: BigInteger? = null
        var qx = P256_GX
        var qy = P256_GY
        val k = d.mod(P256_N)
        for (i in 0 until k.bitLength()) {
            if (k.testBit(i)) {
                if (rx == null) {
                    rx = qx; ry = qy
                } else if (rx == qx) {
                    if (ry == qy) {
                        val lam = qx.multiply(qx).multiply(BigInteger.valueOf(3)).add(P256_A)
                            .multiply(qy.shiftLeft(1).modInverse(P256_P)).mod(P256_P)
                        val nx = lam.multiply(lam).subtract(qx.shiftLeft(1)).mod(P256_P)
                        val ny = lam.multiply(qx.subtract(nx)).subtract(qy).mod(P256_P)
                        rx = nx; ry = ny
                    } else {
                        rx = null; ry = null
                    }
                } else {
                    val lam = qy.subtract(ry!!)
                        .multiply(qx.subtract(rx).modInverse(P256_P)).mod(P256_P)
                    val nx = lam.multiply(lam).subtract(rx).subtract(qx).mod(P256_P)
                    val ny = lam.multiply(rx.subtract(nx)).subtract(ry).mod(P256_P)
                    rx = nx; ry = ny
                }
            }
            val lam = qx.multiply(qx).multiply(BigInteger.valueOf(3)).add(P256_A)
                .multiply(qy.shiftLeft(1).modInverse(P256_P)).mod(P256_P)
            val nx = lam.multiply(lam).subtract(qx.shiftLeft(1)).mod(P256_P)
            val ny = lam.multiply(qx.subtract(nx)).subtract(qy).mod(P256_P)
            qx = nx; qy = ny
        }
        return ECPoint(rx!!, ry!!)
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
 * 华为云 STS OAuth 2.0 续期：POST /v1/oauth2/tokens，form-urlencoded body + DPoP 头。
 * refresh_token 一次性，新值须立即持久化；invalid_grant / ExpiredRefreshToken /
 * STS5.1806 为终态错误，不重试。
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
     * 用 refresh_token 换新凭据。dpop 为登录时生成的密钥对，续期复用。
     * @throws TokenExpired refresh_token 已失效（不重试）
     * @throws java.io.IOException 网络层失败（可重试）
     */
    fun refresh(
        refreshToken: String,
        codeVerifier: String,
        dpop: DPop.KeyPairJwk,
        provider: String = "",
    ): Credential {
        // DPoP 签名要签完整 URL（含 host 和 path），所以必须用同一个值。
        val endpoint = ENDPOINT
        val clientId = CLIENT_ID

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
            RLog.e("HuaweiSts", "续期失败 HTTP $code: $errorCode $error ${errorMsg.take(200)}")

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

        // STS 响应契约：credentials.access_key_id / secret_access_key /
        // security_token / expiration；refresh_token 在响应顶层。
        val ak = creds.optString("access_key_id")
        val sk = creds.optString("secret_access_key")
        if (ak.isEmpty() || sk.isEmpty()) {
            throw java.io.IOException("STS 响应缺少 access_key_id/secret_access_key")
        }
        return Credential(
            accessKeyId = ak,
            secretAccessKey = sk,
            securityToken = creds.optString("security_token"),
            expiresAt = creds.optString("expiration"),
            refreshToken = data!!.optString("refresh_token").ifEmpty { refreshToken },
        )
    }
}
