package com.ribbon.gateway.channel

/**
 * 错误类型名 ↔ [ErrorKind] 的双向映射。
 *
 * ## 与 [ErrorClassifier] 的关系
 * [ErrorClassifier] 从**上游响应**分类出 ErrorKind（HTTP 状态码 + 结构化字段 + 关键词）。
 * 这个类做**存储层反序列化**：账号的 `lastErrorKind` 字段存的是类型名，
 * 读取时需要反查回 ErrorKind。两者职责不重叠。
 *
 * 照搬旧项目，无屎山。
 */
object ChannelErrorText {
    const val KIND_QUOTA = "Quota"
    const val KIND_POLICY_BLOCKED = "PolicyBlocked"
    const val KIND_CLIENT_FINGERPRINT = "ClientFingerprint"
    const val KIND_AUTH_INVALID = "AuthInvalid"
    const val KIND_RATE_LIMITED = "RateLimited"
    const val KIND_MODEL_RATE_LIMITED = "ModelRateLimited"
    const val KIND_QUEUED = "Queued"
    const val KIND_MODEL_GONE = "ModelGone"
    const val KIND_PARAM_ERROR = "ParamError"
    const val KIND_UNKNOWN = "Unknown"

    /** 类型名 → ErrorKind。空串或无法识别的名字返回 null（界面显示「未判定」）。 */
    fun kindOf(name: String): ErrorKind? = when (name) {
        KIND_QUOTA -> ErrorKind.Quota
        KIND_POLICY_BLOCKED -> ErrorKind.PolicyBlocked
        KIND_CLIENT_FINGERPRINT -> ErrorKind.ClientFingerprint
        KIND_AUTH_INVALID -> ErrorKind.AuthInvalid
        KIND_RATE_LIMITED -> ErrorKind.RateLimited
        KIND_MODEL_RATE_LIMITED -> ErrorKind.ModelRateLimited
        KIND_QUEUED -> ErrorKind.Queued
        KIND_MODEL_GONE -> ErrorKind.ModelGone
        KIND_PARAM_ERROR -> ErrorKind.ParamError
        KIND_UNKNOWN -> ErrorKind.Unknown
        else -> null
    }

    /** ErrorKind → 类型名。写入存储时用。 */
    fun nameOf(kind: ErrorKind): String = when (kind) {
        ErrorKind.Quota -> KIND_QUOTA
        ErrorKind.PolicyBlocked -> KIND_POLICY_BLOCKED
        ErrorKind.ClientFingerprint -> KIND_CLIENT_FINGERPRINT
        ErrorKind.AuthInvalid -> KIND_AUTH_INVALID
        ErrorKind.RateLimited -> KIND_RATE_LIMITED
        ErrorKind.ModelRateLimited -> KIND_MODEL_RATE_LIMITED
        ErrorKind.Queued -> KIND_QUEUED
        ErrorKind.ModelGone -> KIND_MODEL_GONE
        ErrorKind.ParamError -> KIND_PARAM_ERROR
        ErrorKind.Unknown -> KIND_UNKNOWN
    }
}
