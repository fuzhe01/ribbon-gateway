package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Grok Build（xAI CLI 通道）。
 *
 * ## 鉴权
 * 设备码 OAuth：`POST https://auth.x.ai/oauth2/device/code` 拿码，
 * 用户到 `verification_uri` 确认，再轮询 `POST https://auth.x.ai/oauth2/token` 换票。
 * access_token 到期用 refresh_token 续，上游每次续期都会轮换 refresh_token。
 *
 * ## 对话
 * 走 xAI 的 OpenAI 兼容端点，原生支持 tools 与 reasoning，
 * 因此模型目录标 `supports_tools`，上层能拿到标准 `tool_calls`。
 */
object GrokChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    com.ribbon.gateway.channel.auth.DeviceCodeProtocol {

    override val id = "grok"
    override val displayName = "Grok Build"
    override val vendor = "xAI · Grok"
    override val brandColor = 0xFF1A1A1A

    override val loginKind = Channel.LoginKind.DEVICE_CODE

    override val defaultModel = "grok-4.7"

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 3600_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = false,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "额度",
    )

    /** OAuth 参数。 */
    private const val CLIENT_ID = "b1a00492-073a-47ea-816f-4c329264a828"

    private const val SCOPE = "openid profile email offline_access grok-cli:access api:access " +
        "conversations:read conversations:write workspaces:read workspaces:write"

    private const val DEVICE_URL = "https://auth.x.ai/oauth2/device/code"

    private const val TOKEN_URL = "https://auth.x.ai/oauth2/token"

    /** 推理端点。 */
    private const val BASE_URL = "https://cli-chat-proxy.grok.com/v1"

    /** 上报给上游的客户端版本与 UA。 */
    private const val CLIENT_VERSION = "2.0.15"

    private const val USER_AGENT = "Cursor-CLI/unknown"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** 设备码授权结果。 */
    data class DeviceLogin(
        val userCode: String,
        val verifyUrl: String,
        val deviceCode: String,
        val intervalMs: Long,
        val expiresInMs: Long,
    )

    /** 申请设备码。 */
    suspend fun startDeviceLogin(): DeviceLogin = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", CLIENT_ID)
            .add("scope", SCOPE)
            .add("referrer", "grok-build")
            .build()
        val req = Request.Builder()
            .url(DEVICE_URL)
            .headers(deviceHeaders().toHeaders())
            .post(form)
            .build()
        val text = Http.client.newCall(req).executeCancellable().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("申请设备码失败（HTTP ${resp.code}）：${body.take(150)}")
            }
            body
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw IllegalStateException("设备码响应不是 JSON")
        val deviceCode = o.optString("device_code")
        val userCode = o.optString("user_code")
        val verify = o.optString("verification_uri")
        if (deviceCode.isEmpty() || userCode.isEmpty() || verify.isEmpty()) {
            throw IllegalStateException("设备码响应字段不完整")
        }
        DeviceLogin(
            userCode = userCode,
            verifyUrl = o.optString("verification_uri_complete").ifEmpty { verify },
            deviceCode = deviceCode,
            intervalMs = (o.optInt("interval", 5).coerceAtLeast(1)) * 1000L,
            expiresInMs = (o.optInt("expires_in", 1800).coerceAtLeast(60)) * 1000L,
        )
    }

    /** 设备码换票的轮询结果。 */
    sealed interface PollOutcome {
        data class Success(val account: Account) : PollOutcome
        /** 用户还没确认，继续等。 */
        data object Pending : PollOutcome
        data class Failed(val message: String) : PollOutcome
    }

    /**
     * 轮询一次设备码换票。
     * `authorization_pending` 表示用户还没确认；`slow_down` 也要继续等，只是放慢。
     */
    suspend fun pollDeviceLogin(login: DeviceLogin, nickname: String): PollOutcome =
        withContext(Dispatchers.IO) {
            val form = FormBody.Builder()
                .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                .add("client_id", CLIENT_ID)
                .add("device_code", login.deviceCode)
                .build()
            val req = Request.Builder()
                .url(TOKEN_URL)
                .headers(deviceHeaders().toHeaders())
                .post(form)
                .build()
            val pair = try {
                Http.client.newCall(req).executeCancellable().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withContext PollOutcome.Failed(e.message ?: "网络错误")
            }
            val (code, text) = pair
            if (code !in 200..299) {
                val err = runCatching { JSONObject(text) }.getOrNull()?.optString("error").orEmpty()
                return@withContext when (err) {
                    "authorization_pending", "slow_down" -> PollOutcome.Pending
                    "access_denied" -> PollOutcome.Failed("用户拒绝了授权")
                    "expired_token" -> PollOutcome.Failed("设备码已过期，请重新发起")
                    else -> PollOutcome.Failed("换票失败（HTTP $code）：${text.take(150)}")
                }
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext PollOutcome.Failed("换票响应不是 JSON")
            val access = o.optString("access_token")
            if (access.isEmpty()) return@withContext PollOutcome.Failed("换票响应缺少 access_token")
            val refresh = o.optString("refresh_token")
            val expiresIn = o.optInt("expires_in", 3600).toLong() * 1000
            PollOutcome.Success(
                Account(
                    uid = uidOf(o),
                    provider = id,
                    nickname = nickname.ifEmpty { "Grok" },
                    accessToken = access,
                    refreshToken = refresh,
                    expiresAtMs = TimeSource.millis() + expiresIn,
                    issuedAtMs = TimeSource.millis(),
                    knownModels = MODELS.map { it.first },
                )
            )
        }

    /** 账号 id 取 JWT 里的稳定标识，取不到用 token 短哈希。 */    private fun uidOf(token: JSONObject): String {        val idToken = token.optString("id_token")
        val sub = jwtClaim(idToken, "sub")
        if (sub.isNotEmpty()) return "grok-" + sub.takeLast(12)
        return "grok-" + sha256Hex(token.optString("access_token")).take(12)
    }

    /** 启动设备码登录，交给登录面板轮询。 */
    override suspend fun start(): com.ribbon.gateway.channel.auth.DeviceCodeSession {
        val login = startDeviceLogin()
        var nickname = ""
        return com.ribbon.gateway.channel.auth.DeviceCodeSession(
            userCode = login.userCode,
            verifyUrl = login.verifyUrl,
            intervalSec = (login.intervalMs / 1000L).toInt().coerceAtLeast(1),
            poll = {
                when (val r = pollDeviceLogin(login, nickname)) {
                    is PollOutcome.Pending -> null
                    is PollOutcome.Success -> {
                        nickname = r.account.nickname
                        r.account
                    }
                    is PollOutcome.Failed -> throw IllegalStateException(r.message)
                }
            },
        )
    }

    /** 设备码请求头。 */
    private fun deviceHeaders(): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "x-grok-client-version" to CLIENT_VERSION,
        "x-grok-client-surface" to "ui",
    )

    /** 推理请求头。 */
    private fun apiHeaders(account: Account): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "Authorization" to "Bearer " + account.accessToken,
        "User-Agent" to USER_AGENT,
        "x-grok-client-version" to CLIENT_VERSION,
    )

    /**
     * 模型目录。Build 的模型按账号档位动态下发，
     * 这里给基线清单，实际以 `/v1/models` 返回为准。
     */
    private val MODELS: List<Pair<String, String>> = listOf(
        "grok-4.7" to "Grok 4.7",
        "grok-4.6" to "Grok 4.6",
        "grok-composer-2.5-fast" to "Grok Composer 2.5 Fast",
    )

    /** 拉模型列表：Build 按账号下发，失败回落内置基线。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val remote = runCatching { requestModels(account) }.getOrDefault(emptyList())
        val ids = if (remote.isNotEmpty()) remote else MODELS.map { it.first }
        val rows = ids.map { mid ->
            JSONObject()
                .put("id", mid)
                .put("name", MODELS.firstOrNull { it.first == mid }?.second
                    ?: com.ribbon.gateway.data.ModelCatalog.prettyName(mid))
                // Build 原生返回 tool_calls，工具能力如实开启
                .put("supports_tools", true)
        }
        com.ribbon.gateway.data.ModelCatalog.clear(id)
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), rows,
        )
        ids
    }

    /** 请求上游模型清单，只取对话模型。 */
    private suspend fun requestModels(account: Account): List<String> {
        val req = Request.Builder()
            .url("$BASE_URL/models")
            .headers(apiHeaders(account).toHeaders())
            .get()
            .build()
        return Http.client.newCall(req).executeCancellable().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val text = resp.body?.string().orEmpty()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
            val data = root.optJSONArray("data") ?: return emptyList()
            val out = ArrayList<String>(data.length())
            for (i in 0 until data.length()) {
                val one = data.optJSONObject(i) ?: continue
                val mid = one.optString("id").trim()
                if (mid.isEmpty()) continue
                // 视频类不是对话模型
                val kind = one.optString("type").lowercase()
                if (kind == "video" || kind == "image") continue
                out.add(mid)
            }
            out
        }
    }

    /**
     * 对话：Build 用 OpenAI 兼容的 Responses/Chat 协议，请求体原样转发。
     * `stream` 默认开启，交给上层拆帧。
     */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            if (account.accessToken.isEmpty()) {
                return@withContext ChatResult.Failed(401, ErrorKind.AuthInvalid, "账号没有授权，请重新登录")
            }
            val up = JSONObject(body.toString())
            if (up.optString("model").isBlank()) up.put("model", defaultModel)
            val req = Request.Builder()
                .url("$BASE_URL/chat/completions")
                .headers(apiHeaders(account).toHeaders())
                .post(up.toString().toRequestBody(JSON))
                .build()
            val resp = try {
                Http.chatClient.newCall(req).executeCancellable()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RLog.e("Grok", "对话请求失败", e)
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

    /** 错误分类：权限不足按需要重新授权处理，不吃掉账号。 */
    private fun classify(http: Int, text: String): ErrorKind {
        val lower = text.lowercase()
        if (http == 403 && (lower.contains("permission-denied") || lower.contains("permission_denied"))) {
            return ErrorKind.AuthInvalid
        }
        return ErrorClassifier.classify(http, text)
    }

    /** 额度：Build 走订阅计费，没有公开的余额接口，如实返回 null。 */
    override suspend fun credits(account: Account): Credits? = null

    /**
     * 续期：用 refresh_token 换新票，上游每次都会轮换 refresh_token，必须写回。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("没有 refresh_token，请重新登录")
        }
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", CLIENT_ID)
            .add("refresh_token", rt)
            .build()
        val req = Request.Builder()
            .url(TOKEN_URL)
            .headers(mapOf("Accept" to "application/json", "User-Agent" to USER_AGENT).toHeaders())
            .post(form)
            .build()
        val (code, text) = try {
            Http.client.newCall(req).executeCancellable().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        if (code !in 200..299) {
            val err = runCatching { JSONObject(text) }.getOrNull()?.optString("error").orEmpty()
            throw if (err == "invalid_grant" || err == "access_denied" || code == 401) {
                com.ribbon.gateway.channel.RefreshFailure.TokenExpired(
                    "续期被拒（$err），请重新登录")
            } else {
                com.ribbon.gateway.channel.RefreshFailure.Other("续期失败（HTTP $code）")
            }
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("续期响应不是 JSON")
        val access = o.optString("access_token")
        if (access.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期响应缺少 access_token")
        }
        val newRefresh = o.optString("refresh_token").ifEmpty { rt }
        val expiresIn = o.optInt("expires_in", 3600).toLong() * 1000
        account.copy(
            accessToken = access,
            refreshToken = newRefresh,
            expiresAtMs = TimeSource.millis() + expiresIn,
            issuedAtMs = TimeSource.millis(),
        )
    }

    /** 到期时间取 access_token 的 exp，缺省按 lifespan 推。 */
    override fun expiresAt(account: Account): Long {
        if (account.expiresAtMs > 0) return account.expiresAtMs
        val exp = jwtClaim(account.accessToken, "exp")
        return if (exp.isNotEmpty()) exp.toLongOrNull()?.times(1000) ?: 0L else 0L
    }

    /** 读 JWT 里的某个声明，失败返回空串。 */
    private fun jwtClaim(token: String, key: String): String = runCatching {
        val seg = token.split(".").getOrNull(1) ?: return ""
        val padded = seg + "=".repeat((4 - seg.length % 4) % 4)
        val json = String(
            android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
        )
        JSONObject(json).optString(key)
    }.getOrDefault("")

    /** token 短哈希。 */
    private fun sha256Hex(raw: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(raw.hashCode().toUInt().toString(16))
}
