package com.ribbon.gateway.net

/**
 * 华为云 SDK-HMAC-SHA256 签名器。
 *
 * 覆盖 CodeArts、果办等走 snap-access / agentarts 网关的渠道。
 *
 * ## 规范来源
 * 官方实现：`huaweicloudsdkcore/signer/signer.py`。
 * 参考实现（已实测可用）：XD Pool 的 `pack.js`（`signRequestHuawei`）。
 *
 * ## 两个必须照做的点
 *
 * **① 路径必须补尾斜杠**
 * `/api/v2/chat/completions` → `/api/v2/chat/completions/`。
 * 官方 SDK 的 `canonical_uri` 末尾固定加一个 `/`，上游按这个值重算。
 * 少了就是 `verify ak sk signature fail`。
 *
 * **② 只签 5 个头，不是全部**
 * 参考实现从一个空 Map 开始，只放 host / x-sdk-date / x-sdk-content-sha256 /
 * x-security-token / content-type，然后把签名结果合并到实际要发的那堆头上。
 *
 * 也就是说：**签名的集合比发出的集合小**，上游认这种不一致。
 * 把所有头都签进去不是错，但任何头被 OkHttp 规范化都会变成签名失败。
 *
 * ## 一个反直觉的细节
 * 网关对 **User-Agent 有白名单**：harness 形状的 UA 会被拒，
 * 且拒绝信息伪装成签名错误。IDE 形状的 UA（`CodeArts-Agent/1.0 (...)`）能过。
 * 这与签名算法无关，但表现为 401 —— 排查时很容易误判为 AK/SK 问题。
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
     *
     * @param cred 凭据三元组。
     * @param method HTTP 方法，大写。
     * @param url 完整 URL（含查询参数）。
     * @param body 请求体字节。GET 传空数组 —— **空体的 SHA-256 也要签**，
     *             上游只看这个头在不在 SignedHeaders 里，不看 body 有没有内容。
     * @param extra 额外要发出的头（不参与签名）。
     * @return 完整请求头，直接用 OkHttp 的 `Headers.Builder` 装载即可。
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

    /**
     * 查询参数归一化：按键排序，键和值各自 [Crypto.pctEncode]。
     *
     * 上游按排序后的结果重算签名。顺序不一致就会 verify fail。
     */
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
