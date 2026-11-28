package com.ribbon.gateway.net

/**
 * 华为云 SDK-HMAC-SHA256 签名器（规范：huaweicloudsdkcore/signer/signer.py），
 * 覆盖 CodeArts、果办等 snap-access / agentarts 网关渠道。
 * 契约：canonical_uri 末尾固定补 `/`；只签 host / x-sdk-date /
 * x-sdk-content-sha256 / x-security-token / content-type 五个头。
 * 网关另有 UA 白名单：非 IDE 形状 UA 被拒且报成签名错误（401）。
 */
object HuaweiSigner {

    data class Credential(
        val accessKey: String,
        val secretKey: String,
        /** 临时凭据的 security token。华为云签发的 AK/SK/ST 三元组只有 2 小时寿命。 */
        val securityToken: String = "",
    )

    /** 要参与签名的头。固定这五个，不接受外部增删。 */
    private val SIGNED_HEADER_KEYS = listOf(
        "host", "x-sdk-date", "x-sdk-content-sha256", "x-security-token", "content-type",
    )

    /**
     * 生成签名后的请求头。
     * @param body 请求体字节；GET 传空数组，空体的 SHA-256 也参与签名。
     * @param extra 额外发出的头（不参与签名）。
     */
    fun sign(
        cred: Credential,
        method: String,
        url: String,
        body: ByteArray = ByteArray(0),
        extra: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        val parsed = java.net.URI(url)
        val host = parsed.authority ?: parsed.host
        val date = utcTimestamp()
        val payloadHash = Crypto.sha256Hex(body)

        // 参与签名的头：就这五个
        val toSign = mutableMapOf<String, String>()
        toSign["host"] = host
        toSign["x-sdk-date"] = date
        toSign["x-sdk-content-sha256"] = payloadHash
        if (cred.securityToken.isNotEmpty()) toSign["x-security-token"] = cred.securityToken
        if (method.uppercase() != "GET") toSign["content-type"] = "application/json"

        // 排序后拼成 canonical headers
        val sortedKeys = toSign.keys.sorted()
        val headerLines = sortedKeys.joinToString("\n") { "$it:${toSign[it]}" }
        val signedList = sortedKeys.joinToString(";")

        // canonical request 七段：method / uri / query / headers / 空行 / signed / payloadHash
        // 尾斜杠在这里补
        val uri = (parsed.path ?: "/").let { if (it.endsWith("/")) it else "$it/" }
        val canonicalRequest = listOf(
            method.uppercase(),
            Crypto.encodePath(uri),
            canonicalQuery(parsed.rawQuery ?: ""),
            headerLines,
            "",
            signedList,
            payloadHash,
        ).joinToString("\n")

        val canonicalHash = Crypto.sha256Hex(canonicalRequest.toByteArray(Charsets.UTF_8))
        val stringToSign = "SDK-HMAC-SHA256\n$date\n$canonicalHash"
        val signature = Crypto.hmacSha256Hex(
            cred.secretKey.toByteArray(Charsets.UTF_8),
            stringToSign.toByteArray(Charsets.UTF_8),
        )

        // 组装最终头：签名的五个 + 额外头 + Authorization
        val out = LinkedHashMap<String, String>()
        out.putAll(toSign)
        out.putAll(extra)
        out["Authorization"] =
            "SDK-HMAC-SHA256 Access=${cred.accessKey}, SignedHeaders=$signedList, Signature=$signature"
        return out
    }

    /** 查询参数归一化：按键排序，键值各自 pctEncode（上游按此重算签名）。 */
    private fun canonicalQuery(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw.split("&").filter { it.isNotEmpty() }
            .map {
                val i = it.indexOf('=')
                val k = if (i < 0) it else it.substring(0, i)
                val v = if (i < 0) "" else it.substring(i + 1)
                Crypto.pctEncode(k) to Crypto.pctEncode(v)
            }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }
    }

    /** 华为云要求的时间格式：`yyyyMMdd'T'HHmmss'Z'`（UTC）。 */
    private fun utcTimestamp(): String =
        java.time.Instant.now().atOffset(java.time.ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
}
