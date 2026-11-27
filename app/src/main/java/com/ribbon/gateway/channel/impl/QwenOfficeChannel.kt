package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.QwenworkCosy
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 千问办公（阿里 · qwenwork）。
 *
 * ## 端点
 *
 * | 用途 | 域名 | 路径 |
 * |---|---|---|
 * | 对话 | `gateway.qwenwork.cn` | `/algo/api/v2/service/pro/sse/agent_chat_generation` |
 * | 模型列表 | `gateway.qwenwork.cn` | `/algo/api/v2/model/list?Encode=1` |
 * | 用户信息 | `qwenwork.cn` | `/user/info` |
 *
 * ## 协议特殊之处
 *
 * 这是全项目最复杂的一套鉴权 —— 不是 Bearer token，而是 **cosy 协议**：
 * 1. 请求体用自定义 base64 变体编码，再三段重排
 * 2. 用户身份 AES 加密，密钥用内置 RSA 公钥包装
 * 3. 用 MD5 对「载荷+密钥+时间戳+body+路径」签名
 * 4. 塞进 `Authorization: Bearer COSY.<payload>.<sig>`
 *
 * 细节见 [QwenworkCosy]。这套逻辑不能简化，每一处都参与服务端校验。
 *
 * ## 续期
 *
 * **该渠道不支持续期**（旧项目 `refreshPolicy(supported = false)`）。
 * cookie 失效只能重新登录 —— `/user/info` 只能验证 cookie 是否有效，
 * 不会返回新的 JWT。
 */
object QwenOfficeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = null,
        refresh = RefreshCapability(supported = false),
        supportsCredits = false,
        supportsStreaming = true,
        supportsModelList = true,
        stickySession = false,
    )

    override val id = "qwen_office"

    /** 复用 ic_ch_qwen：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_qwen"
    override val displayName = "千问办公"
    override val vendor = "阿里 · 千问办公"
    override val brandColor = 0xFF008F3A
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "flash"

    /** 对话网关。可调参。 */
    private val GATEWAY: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://gateway.qwenwork.cn")

    /**
     * 网页端域名。`/user/info` 在这，与 GATEWAY 不同。
     *
     * 走 authHost 键：两个域名必须能各改各的。
     */
    private val WEB_HOST: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://qwenwork.cn")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/algo/api/v2/service/pro/sse/agent_chat_generation" +
                "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1")

    /**
     * 模型列表。**GET 且 body 为空**。
     *
     * 实测用 POST 会 `405 Method Not Allowed`。
     * 签名串里的 body 部分传空串（不是 "{}"），传错签名就不匹配。
     */
    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS,
            "/algo/api/v2/model/list?Encode=1")

    private val JSON_TYPE = "application/json".toMediaType()

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val jwt = account.accessToken
            val (uid, name, email) = QwenworkCosy.jwtClaims(jwt)
            val machineId = account.extra.optString("machine_id")
                .ifEmpty { UUID.randomUUID().toString() }
            val model = body.optString("model").ifEmpty { defaultModel }

            // 上游要的请求体结构与 OpenAI 不同：包一层 agent 配置
            val up = JSONObject()
                .put("model", model)
                .put("agent", JSONObject().put("name", "qwen-work"))
                .put("messages", body.optJSONArray("messages") ?: JSONArray())
                .put("stream", true)

            val wire = QwenworkCosy.encodeBody(up.toString())
            val url = GATEWAY + EP_CHAT
            val headers = QwenworkCosy.headers(
                url = url, body = wire, machineId = machineId,
                uid = uid, name = name, email = email, access = jwt,
                chat = true, modelKey = model,
            )

            val req = Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                .post(wire.toRequestBody(JSON_TYPE))
                .build()

            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, err),
                        message = "HTTP " + resp.code + ": " + err.take(200),
                        raw = err,
                    )
                }
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown,
                        message = "上游没有响应体",
                    )
                }
                ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("QwenOffice", "请求失败", e)
                ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown,
                    message = e.message ?: "网络错误",
                )
            }
        }
    }

    /**
     * 拉取模型列表。
     *
     * 实测响应（13KB）：
     * ```json
     * {"chat":[],"developer":[],"assistant":[],"inline":[],"quest":[],"nap":[],
     *  "qwork":[{"key":"flash","display_name":"标准","format":"openai",
     *            "source":"system","enable":false,"is_default":true,
     *            "is_vl":true,"is_reasoning":true}, ...]}
     * ```
     *
     * 只取 `qwork` 数组 —— 其余字段是其他产品线的模型，与本渠道无关。
     */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val jwt = account.accessToken
        val (uid, name, email) = QwenworkCosy.jwtClaims(jwt)
        val machineId = account.extra.optString("machine_id")
            .ifEmpty { UUID.randomUUID().toString() }
        val url = GATEWAY + EP_MODELS
        // GET 请求 body 是空串，签名也用空串
        val headers = QwenworkCosy.headers(
            url = url, body = "", machineId = machineId,
            uid = uid, name = name, email = email, access = jwt,
        )
        try {
            val req = Request.Builder()
                .url(url)
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("QwenOffice", "模型列表失败 HTTP " + code)
                return@withContext emptyList()
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            val arr = o.optJSONArray("qwork") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val key = m.optString("key")
                    if (key.isNotEmpty()) add(key)
                }
            }
        } catch (e: Exception) {
            RLog.e("QwenOffice", "模型列表异常", e)
            emptyList()
        }
    }

    /**
     * 额度查询：**该渠道不提供**。
     *
     * 千问办公的额度在网页端账户页，没有 API 端点。
     * 旧项目也是 `supportsCredits = false`。
     */
    override suspend fun credits(account: Account): Credits? = null

    /**
     * 签到：**该渠道没有签到**。
     *
     * 旧项目 `refreshPolicy(supported=false)` 且无签到实现。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /**
     * 网页登录拿到的 cookie → 可用账号。
     *
     * 凭据是捕获体里的 JWT（可能在 cookie、localStorage 或请求体里）。
     * 找不到 JWT 返回 null —— 该渠道没有 refresh_token，取不到就没有凭据。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val cookie = raw.substringBefore("---STORAGE---").substringBefore("---REQUESTS---").trim()
        val jwt = JWT.find(raw)?.value ?: return null
        val (uidClaim, name, _) = QwenworkCosy.jwtClaims(jwt)
        val uid = "qwen-" + sha256Prefix(uidClaim.ifEmpty { jwt })
        return Account(
            uid = uid,
            provider = id,
            nickname = name.ifEmpty { nickname }.ifEmpty { "千问办公 " + uid.takeLast(6) },
            accessToken = jwt,
            refreshToken = cookie,
            expiresAtMs = jwtExpiresAt(jwt),
            extra = JSONObject().put("machine_id", UUID.randomUUID().toString()),
        )
    }

    private val JWT =
        Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}")

    /** JWT 的 exp 秒 → 毫秒；解析失败返回 0。 */
    private fun jwtExpiresAt(jwt: String): Long = runCatching {
        val parts = jwt.split(".")
        if (parts.size < 2) return 0L
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        val json = JSONObject(String(android.util.Base64.decode(
            padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)))
        json.optLong("exp", 0L) * 1000L
    }.getOrDefault(0L)

    private fun sha256Prefix(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /**
     * 续期：**不支持**。
     *
     * `/user/info` 只能验证 cookie 有效性，不返回新 JWT。
     * 实测：cookie 失效时返回 200 但响应体里没有 JWT，也没有 Set-Cookie。
     *
     * 返回 null 表示「无法续期」，调度器会跳过这个渠道。
     */
    override suspend fun refresh(account: Account): Account? = null
}
