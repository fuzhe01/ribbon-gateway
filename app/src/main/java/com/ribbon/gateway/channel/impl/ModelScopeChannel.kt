package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 魔搭 ModelScope：官方 OpenAI 兼容推理网关，鉴权用账号 access token。
 *
 * 国内站与国际站是两个 provider（账号池、模型目录、签到范围各自独立）：
 * 两站的身份 id 空间互不相通，同一个人在两地可能有不同 token。
 */
class ModelScopeChannel(
    override val id: String,
    override val displayName: String,
    private val apiBase: String,
    private val siteBase: String,
    override val vendor: String,
) : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val brandColor = 0xFF615CED

    /** 用账号 access token 鉴权，属于 API Key 类登录。 */
    override val loginKind = Channel.LoginKind.API_KEY

    override val supportsApiKeyLogin = true

    override val defaultModel = "Qwen/Qwen3.5-27B"

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true),
        refresh = RefreshCapability(
            supported = false, oneShot = true, lifespanMs = 0L,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "魔粒",
    )

    private const val EP_MODELS = "/models"

    private const val EP_CHAT = "/chat/completions"

    /** 目录里必须过滤掉的非对话模态。 */
    private val EXCLUDED = Regex(
        "embed|rerank|bge|vector|whisper|stt|tts|asr|speech|audio|image|video|" +
            "vision|ocr|translate|transliter|diariz|judge|reranker",
        RegexOption.IGNORE_CASE,
    )

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** 取账号 token。 */
    private fun keyOf(account: Account): String =
        account.accessToken.ifEmpty { account.refreshToken }

    /** 官方推理网关的鉴权头。 */
    private fun apiHeaders(key: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $key",
        "Accept" to "application/json",
    )

    /**
     * 拉模型列表。`/v1/models` 是匿名接口，不带 token 也能取到同一份清单；
     * 只保留 `Owner/Name` 形式的对话模型，过滤掉向量、语音、生图等非对话 id。
     */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val key = keyOf(account)
        val req = Request.Builder()
            .url(apiBase + EP_MODELS)
            .headers((if (key.isEmpty()) mapOf("Accept" to "application/json")
            else apiHeaders(key)).toHeaders())
            .get()
            .build()
        val body = try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    ChannelErrors.reportFor(
                        id, account.uid, ChannelErrors.MODELS,
                        "模型列表 HTTP ${resp.code}：" + text.take(120),
                    )
                    return@withContext emptyList()
                }
                text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS, e.message ?: "网络错误")
            return@withContext emptyList()
        }
        val ids = parseModelIds(body)
        if (ids.isEmpty()) {
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.MODELS, "上游模型列表为空")
            return@withContext emptyList()
        }
        val rows = ids.map { mid ->
            JSONObject()
                .put("id", mid)
                .put("name", com.ribbon.gateway.data.ModelCatalog.prettyName(mid))
                // 官方兼容端点原生支持 tools
                .put("supports_tools", true)
        }
        com.ribbon.gateway.data.ModelCatalog.clear(id)
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), rows,
        )
        ChannelErrors.clearFor(id, account.uid, ChannelErrors.MODELS)
        ids
    }

    /** 从 `/models` 响应体里取对话模型 id。 */
    private fun parseModelIds(body: String): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until data.length()) {
            val mid = data.optJSONObject(i)?.optString("id").orEmpty().trim()
            if (mid.isEmpty()) continue
            // 完整仓库 id 形如 Owner/Name，其他都不是模型
            if (!mid.contains('/')) continue
            if (EXCLUDED.containsMatchIn(mid)) continue
            out.add(mid)
        }
        return out.toList()
    }

    /** 对话：官方端点是 OpenAI 兼容的，原样透传请求体。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val key = keyOf(account)
            if (key.isEmpty()) {
                return@withContext ChatResult.Failed(401, ErrorKind.AuthInvalid, "账号没有可用的 Token")
            }
            val up = JSONObject(body.toString())
            if (up.optString("model").isBlank()) up.put("model", defaultModel)
            val req = Request.Builder()
                .url(apiBase + EP_CHAT)
                .headers(apiHeaders(key).toHeaders())
                .post(up.toString().toRequestBody(JSON))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("ModelScope", "对话请求失败", e)
                return@withContext ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
            if (resp.isSuccessful) {
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(resp.code, ErrorKind.Unknown, "上游返回空响应体")
                }
                return@withContext ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            }
            val text = resp.readTextCancellable()
            val code = resp.code
            ChatResult.Failed(code, classify(code, text), "HTTP $code: ${text.take(200)}", text)
        }

    /**
     * 错误分类。余额或额度耗尽用 429 返回，属于计费状态而非临时限流：
     * 按限流处理会让调度器把整个号池刷一遍，这里单独识别。
     */
    private fun classify(http: Int, text: String): ErrorKind {
        val lower = text.lowercase()
        if (lower.contains("insufficient balance") ||
            lower.contains("insufficient_quota") ||
            lower.contains("exceeded your current quota")
        ) {
            return ErrorKind.Quota
        }
        // 邮箱未验证属于账号状态问题，换号无益
        if (http == 403 && lower.contains("email verification")) {
            return ErrorKind.AuthInvalid
        }
        return com.ribbon.gateway.channel.ErrorClassifier.classify(http, text)
    }

    /**
     * 额度：账号余额由站点接口提供，这里只读令牌可用性对应的账户信息。
     * 取不到就返回 null，界面不显示额度而不是编一个数字。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val key = keyOf(account)
        if (key.isEmpty()) return@withContext null
        val req = Request.Builder()
            .url(siteBase + "/api/v1/users/me")
            .headers(apiHeaders(key).toHeaders())
            .get()
            .build()
        try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext null
                val data = root.optJSONObject("data") ?: root
                val balance = when {
                    data.has("magicube_balance") -> data.optDouble("magicube_balance", -1.0)
                    data.has("balance") -> data.optDouble("balance", -1.0)
                    else -> -1.0
                }
                if (balance < 0 || !balance.isFinite()) return@withContext null
                Credits(
                    total = balance, unit = "魔粒",
                    packages = listOf(
                        com.ribbon.gateway.channel.CreditPackage(
                            "魔粒余额", balance, balance, 0.0, "魔粒",
                        )
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 每日签到：站点签到接口按日发放魔粒。
     * 端点与请求体以站点实际接口为准，失败如实返回不伪造成功。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val key = keyOf(account)
        if (key.isEmpty()) return@withContext CheckinResult.Failed("账号没有可用的 Token")
        val headers = apiHeaders(key).toMutableMap()
        headers["Content-Type"] = "application/json"
        val req = Request.Builder()
            .url(siteBase + "/api/v1/users/sign")
            .headers(headers.toHeaders())
            .post(JSONObject().toString().toRequestBody(JSON))
            .build()
        try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (!resp.isSuccessful) {
                    val msg = root?.optString("message").orEmpty()
                        .ifEmpty { root?.optString("error").orEmpty() }
                        .ifEmpty { "签到失败（HTTP ${resp.code}）" }
                    return@withContext CheckinResult.Failed(msg)
                }
                if (root != null && root.has("success") && !root.optBoolean("success", true)) {
                    val msg = root.optString("message").ifEmpty { "签到未成功" }
                    return@withContext CheckinResult.Failed(msg)
                }
                val data = root?.optJSONObject("data")
                val gained = data?.optDouble("magicube", data.optDouble("points", 0.0)) ?: 0.0
                if (gained > 0) CheckinResult.Claimed(gained, "魔粒")
                else CheckinResult.AlreadyClaimed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** Token 不过期；失效时只能重新签发。 */
    override suspend fun refresh(account: Account): Account? = null

    /** Token 失效按需要重新登录处理，不做续期。 */
    override fun expiresAt(account: Account): Long = 0L

    /** 用粘贴的 Token 建账号，顺带拉一次模型列表验证可用性。 */
    suspend fun loginFromApiKey(raw: String, nickname: String): Account? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        val probe = Account(
            uid = "probe",
            provider = id,
            nickname = "",
            accessToken = key,
            refreshToken = "",
            expiresAtMs = 0L,
            issuedAtMs = com.ribbon.gateway.core.TimeSource.millis(),
        )
        val models = runCatching { fetchModels(probe) }.getOrNull() ?: return null
        if (models.isEmpty()) return null
        return Account(
            uid = id + "-" + sha256Hex(key).take(12),
            provider = id,
            nickname = nickname.ifEmpty { "魔搭 " + key.takeLast(4) },
            accessToken = key,
            refreshToken = "",
            expiresAtMs = 0L,
            issuedAtMs = com.ribbon.gateway.core.TimeSource.millis(),
            knownModels = models,
            label = "…" + key.takeLast(4),
            extra = JSONObject().put("login_via", "api_key").put("cred_kind", "api_key"),
        )
    }

    /** Token 短哈希做账号 id。 */
    private fun sha256Hex(raw: String): String = runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }.getOrDefault(raw.hashCode().toUInt().toString(16))

    companion object {
        /** 国内站。 */
        val CN = ModelScopeChannel(
            id = "modelscope",
            displayName = "魔搭 ModelScope",
            apiBase = "https://api-inference.modelscope.cn/v1",
            siteBase = "https://www.modelscope.cn",
            vendor = "ModelScope · 国内站",
        )

        /** 国际站（模型名带 `-intl` 后缀，见 ProviderRegistry）。 */
        val INTL = ModelScopeChannel(
            id = "modelscope-intl",
            displayName = "魔搭 ModelScope 国际版",
            apiBase = "https://api-inference.modelscope.ai/v1",
            siteBase = "https://modelscope.ai",
            vendor = "ModelScope · 国际站",
        )
    }
}
