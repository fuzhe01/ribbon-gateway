package com.ribbon.gateway.channel

/**
 * 上游错误 → [ErrorKind] 的**统一分类器**。
 *
 * ## 旧项目的问题
 * `ap-aggregator-open` 里每个渠道有一个 `classifyError`，共 17 处定义
 * （16 个 Client + 1 个接口），各自解析上游响应。同一类错误在不同渠道下
 * 分类不同，界面显示的颜色和文案也不一致。
 *
 * 这里收敛成**一处**：按 HTTP 状态码 + 结构化字段判定，不靠 contains 上游文案。
 *
 * ## 判定顺序
 * 1. **结构化字段**（`error.code` / `error.type` / 业务码）—— 最可靠
 * 2. **HTTP 状态码**（429 / 401 / 403 / 5xx）
 * 3. **文本关键词** —— 最后兜底，且只用通用英文词（rate / quota / unauthorized）
 *
 * **禁止 contains 中文文案** —— 上游改一个字（「token 过期」→「凭证过期」）
 * 就静默失效，所有失效账号显示成正常。
 *
 * ## 判据
 * 每个分支必须能回答：**上游返回什么，我才走到这里？**
 * 答不出就是没实测过，不许写。
 */
object ErrorClassifier {

    /**
     * 分类一个失败响应。
     *
     * @param code HTTP 状态码。-1 表示没走到网络层（DNS、连接失败）。
     * @param body 响应体原文（可能为空、可能非 JSON）。
     * @return 结构化分类，界面按它决定颜色与文案。
     */
    fun classify(code: Int, body: String): ErrorKind {
        // ① 没走到网络层
        if (code < 0) return ErrorKind.Unknown

        // ② 结构化字段优先
        val parsed = parseJson(body)
        if (parsed != null) {
            val kind = fromStructured(parsed)
            if (kind != null) return kind
        }

        // ③ HTTP 状态码
        val byHttp = fromHttp(code)
        if (byHttp != null) return byHttp

        // ④ 通用英文关键词（不依赖具体文案）
        val text = body.lowercase()
        return when {
            "rate limit" in text || "too many requests" in text -> ErrorKind.RateLimited
            "quota" in text || "insufficient" in text || "exceeded" in text -> ErrorKind.Quota
            "unauthorized" in text || "invalid token" in text -> ErrorKind.AuthInvalid
            "forbidden" in text || "blocked" in text -> ErrorKind.PolicyBlocked
            "model not found" in text || "model does not exist" in text -> ErrorKind.ModelGone
            else -> ErrorKind.Unknown
        }
    }

    /**
     * 从结构化字段判定。
     *
     * 覆盖常见的 OpenAI / Anthropic / 华为云 格式。
     * 上游自定义的业务码由各渠道自行扩展 —— 这里只管通用的。
     */
    private fun fromStructured(o: org.json.JSONObject): ErrorKind? {
        // OpenAI: {"error": {"type": "...", "code": "..."}}
        val err = o.optJSONObject("error")
        if (err != null) {
            val type = err.optString("type").lowercase()
            val code = err.optString("code").lowercase()
            when {
                type.contains("insufficient_quota") || code.contains("quota") ->
                    return ErrorKind.Quota
                type.contains("rate_limit") || code.contains("rate_limit") ->
                    return ErrorKind.RateLimited
                type.contains("authentication") || code.contains("invalid_api_key") ->
                    return ErrorKind.AuthInvalid
                type.contains("permission") || code.contains("forbidden") ->
                    return ErrorKind.PolicyBlocked
                type.contains("not_found") || code.contains("model_not_found") ->
                    return ErrorKind.ModelGone
            }
        }

        // Anthropic: {"type": "error", "error": {"type": "..."}}
        val type = o.optString("type").lowercase()
        if (type == "error") {
            val nested = o.optJSONObject("error")?.optString("type")?.lowercase()
            when {
                nested?.contains("rate_limit") == true -> return ErrorKind.RateLimited
                nested?.contains("invalid_request") == true -> return ErrorKind.ParamError
                nested?.contains("authentication") == true -> return ErrorKind.AuthInvalid
                nested?.contains("permission") == true -> return ErrorKind.PolicyBlocked
            }
        }

        // 华为云: {"error_code": "APIG.0301", "error_msg": "..."}
        val errorCode = o.optString("error_code").lowercase()
        when {
            errorCode.contains("0301") || errorCode.contains("authentication") ->
                return ErrorKind.AuthInvalid
            errorCode.contains("0602") || errorCode.contains("token") ->
                return ErrorKind.AuthInvalid
            errorCode.contains("0403") || errorCode.contains("forbidden") ->
                return ErrorKind.PolicyBlocked
            errorCode.contains("0429") || errorCode.contains("throttled") ->
                return ErrorKind.RateLimited
        }

        // 通用顶层字段
        val code = o.optInt("code", -1)
        when (code) {
            401 -> return ErrorKind.AuthInvalid
            403 -> return ErrorKind.PolicyBlocked
            429 -> return ErrorKind.RateLimited
            404 -> return ErrorKind.ModelGone
        }

        return null
    }

    /**
     * 从 HTTP 状态码判定。
     *
     * 注意：403 可能是**凭据失效**也可能是**策略封禁**，取决于渠道。
     * 这里默认 PolicyBlocked；各渠道可以在调用前覆盖。
     */
    private fun fromHttp(code: Int): ErrorKind? = when (code) {
        401 -> ErrorKind.AuthInvalid
        403 -> ErrorKind.PolicyBlocked
        404 -> ErrorKind.ModelGone
        429 -> ErrorKind.RateLimited
        402 -> ErrorKind.Quota
        400 -> ErrorKind.ParamError
        else -> null
    }

    private fun parseJson(text: String): org.json.JSONObject? =
        runCatching { org.json.JSONObject(text) }.getOrNull()
}

/**
 * 为界面提供的文案映射。
 *
 * 文案与级别绑定：**颜色、文案、ErrorKind 三者必须一致**。
 * 改级别必须同时改颜色，反之亦然。
 */
fun ErrorKind.toDisplayText(): String = when (this) {
    ErrorKind.Quota -> "额度用尽"
    ErrorKind.PolicyBlocked -> "账号被限制"
    ErrorKind.ClientFingerprint -> "客户端指纹被拒"
    ErrorKind.AuthInvalid -> "凭据失效"
    ErrorKind.RateLimited -> "请求过于频繁"
    ErrorKind.ModelRateLimited -> "该模型限流"
    ErrorKind.Queued -> "上游排队中"
    ErrorKind.ModelGone -> "模型不可用"
    ErrorKind.ParamError -> "参数错误"
    ErrorKind.Unknown -> "未知错误"
}
