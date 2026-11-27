package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import okhttp3.Headers.Companion.toHeaders
import okhttp3.Request
import org.json.JSONObject

/**
 * 登录协议抽象。
 *
 * ## 三种登录方式（对应用户要求）
 * - [LoginKind.BROWSER]：内置浏览器 + 回调，本文件 [BrowserLogin] 提供
 * - [LoginKind.SMS]：手机号 + 验证码，各渠道自己实现（端点差异大）
 * - [LoginKind.DEVICE_CODE]：设备码 + 轮询，各渠道自己实现
 *
 * ## 与旧项目的区别
 * 旧项目把登录逻辑散在各 `XxxClient.startLogin()` 里，每个渠道一份，
 * UI 直接调实现类。这里抽出协议层：
 * - [TicketPoller]：通用的「拿 ticket → 轮询凭据」模式（CodeArts 系）
 * - [DeviceCodeFlow]：通用的设备码流程（PKCE S256）
 *
 * 渠道只需提供端点常量和响应解析，不重复写轮询循环。
 */
object BrowserLogin {

    /**
     * ticket 轮询登录。
     *
     * 对照 pack.js 的 `pollForCredential`：
     * 拿到 ticket 后按 1 秒间隔轮询，最多 [maxAttempts] 次，
     * 每次拿到凭据就返回，超时抛异常。
     *
     * 为什么用轮询而不是回调：上游的凭据是「用户完成授权后服务端才生成」的，
     * 客户端只能问「好了没」。这是 OAuth device flow 的变体。
     */
    suspend fun pollForCredential(
        credentialUrl: String,
        ticketId: String,
        secret: String,
        pluginName: String,
        pluginVersion: String,
        maxAttempts: Int = 120,
        intervalMs: Long = 1000L,
    ): JSONObject? {
        val url = "$credentialUrl?ticket_id=$ticketId&secret=$secret"
        val headers = mapOf(
            "Content-Type" to "application/json;charset=UTF-8",
            "plugin-name" to pluginName,
            "plugin-version" to pluginVersion,
        )
        repeat(maxAttempts) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(intervalMs)
            try {
                val req = Request.Builder().url(url).headers(headers.toHeaders()).get().build()
                val resp = Http.client.newCall(req).execute()
                val text = resp.body?.string().orEmpty()
                val ok = resp.isSuccessful
                resp.close()
                if (!ok) return@repeat
                val data = runCatching { JSONObject(text) }.getOrNull() ?: return@repeat
                val cred = parseCredential(data)
                if (cred != null) return cred
            } catch (e: Exception) {
                // 网络抖动继续轮询，不中断
                RLog.w("BrowserLogin", "轮询失败（第 ${attempt + 1} 次）: ${e.message}")
            }
        }
        RLog.e("BrowserLogin", "登录超时（$maxAttempts 次轮询未拿到凭据）")
        return null
    }

    /**
     * 解析凭据响应。
     *
     * 对照 pack.js 的 `parseCredentialResponse`，支持两种上游格式：
     * - `{credential: {access, secret, securitytoken, expires_at}}`
     * - `{result: {accessKeyId, secretAccessKey, securityToken, expiration}}`
     *
     * 统一输出华为云三元组 + 用户信息。
     */
    fun parseCredential(data: JSONObject): JSONObject? {
        data.optJSONObject("credential")?.let { c ->
            val access = c.optString("access")
            val st = c.optString("securitytoken").ifEmpty { c.optString("securityToken") }
            if (access.isNotEmpty() && st.isNotEmpty()) {
                return JSONObject()
                    .put("access_key_id", access)
                    .put("secret_access_key", c.optString("secret"))
                    .put("security_token", st)
                    .put("expires_at", c.optString("expires_at").ifEmpty { c.optString("expiresAt") })
                    .put("domain_id", data.optString("domain_id"))
                    .put("user_id", data.optString("user_id"))
                    .put("user_name", data.optString("user_name"))
            }
        }
        data.optJSONObject("result")?.let { r ->
            val ak = r.optString("accessKeyId")
            val st = r.optString("securityToken")
            if (ak.isNotEmpty() && st.isNotEmpty()) {
                return JSONObject()
                    .put("access_key_id", ak)
                    .put("secret_access_key", r.optString("secretAccessKey"))
                    .put("security_token", st)
                    .put("expires_at", r.optString("expiration").ifEmpty { r.optString("expiresAt") })
            }
        }
        return null
    }

    /**
     * 从凭据里读到期时间。
     *
     * 上游给的是 ISO 时间串，解析失败时按「一天后」兜底 ——
     * 华为云 STS 默认就是 24 小时，比返回 0（永久）安全。
     */
    fun expiresAt(cred: JSONObject): Long {
        val raw = cred.optString("expires_at")
        if (raw.isNotEmpty()) {
            val parsed = runCatching {
                java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return TimeSource.millis() + 86_400_000L
    }
}

/**
 * 设备码登录流程。
 *
 * 对照 pack.js 的 OAuth device flow：生成 PKCE 对 → 打开授权页 → 轮询 token。
 * MiniMax / Qoder / Cline 都用这套。
 */
object DeviceCodeFlow {

    /** PKCE 对。 */
    data class Pkce(val verifier: String, val challenge: String)

    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    /**
     * 生成 PKCE S256 对。
     *
     * verifier 长度 43–128（RFC 7636），challenge = BASE64URL(SHA256(verifier))。
     */
    fun createPkce(length: Int = 64): Pkce {
        val bytes = ByteArray(length)
        java.security.SecureRandom().nextBytes(bytes)
        val verifier = buildString {
            for (b in bytes) append(ALPHABET[(b.toInt() and 0xFF) % ALPHABET.length])
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.UTF_8))
        val challenge = android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE)
            .trimEnd('=')
            .replace('+', '-')
            .replace('/', '_')
        return Pkce(verifier, challenge)
    }

    /** 设备码会话。 */
    data class Session(
        val pkce: Pkce,
        val nonce: String,
        val machineId: String,
    ) {
        companion object {
            fun create(): Session = Session(
                pkce = createPkce(),
                nonce = java.util.UUID.randomUUID().toString(),
                machineId = java.util.UUID.randomUUID().toString(),
            )
        }
    }
}

/**
 * 短信登录的通用部分。
 *
 * 发送验证码和提交验证的**端点各渠道不同**，但流程一样：
 * 发送 → 等用户输入 → 提交 → 拿凭据。
 * 渠道实现 [SmsProtocol] 提供两个端点。
 */
interface SmsProtocol {
    /** 发送验证码。失败抛异常。 */
    suspend fun sendCode(phone: String)

    /** 提交验证码，返回凭据。失败抛异常。 */
    suspend fun submit(phone: String, code: String): String
}

/**
 * 设备码登录协议。
 *
 * 渠道实现 [start] 返回「用户码 + 轮询函数」：
 * - 用户码显示给用户，让他在别处输入
 * - 轮询函数被 UI 反复调用，拿到凭据时返回非 null
 *
 * 为什么用「返回闭包」而不是「一次性拿结果」：
 * 设备码登录是异步的，用户可能在任意时刻完成输入。
 * 轮询函数让 UI 自己控制节奏（Compose 的 LaunchedEffect 里跑）。
 */
interface DeviceCodeProtocol {
    /**
     * 启动设备码流程。
     *
     * @return (用户码, 轮询函数)。轮询函数返回 null 表示还没好，
     *         返回非 null 表示拿到凭据。
     */
    suspend fun start(): Pair<String, () -> Result<String?>>
}
