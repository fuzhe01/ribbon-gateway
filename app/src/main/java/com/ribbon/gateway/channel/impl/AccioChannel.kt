package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.OAuthLoopback
import com.ribbon.gateway.channel.auth.Pkce
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Crypto
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest

/**
 * Accio（阿里）。
 *
 * 端点与协议照参考项目 magpie-accio-auth：`src/login.mjs`（PKCE + loopback 换票）、
 * `src/chat.mjs`（Gemini 风格信封，内部转 OpenAI 流）、`src/api.mjs`（额度与用户信息）。
 *
 * 对话 token 在请求体的 `token` 字段，不放 Authorization 头。
 */
object AccioChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        // 续期会轮换 refresh_token（一次性），寿命按 1 小时口径、剩余两成时续。
        refresh = RefreshCapability(
            supported = true, oneShot = true,
            lifespanMs = 3_600_000L, renewAtPercent = 80,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsModelList = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = true,
        stickySession = false,
        creditUnit = "积分",
    )

    override val id = "accio"
    override val displayName = "Accio"
    override val region = Channel.Region.INTL
    override val vendor = "阿里"
    override val brandColor = 0xFFFF6A00

    /** OAuth 登录：PKCE 授权页 + 本机 loopback 回调换票。 */
    override val loginKind = Channel.LoginKind.OAUTH

    // ── 域名与端点 ──────────────────────────────────────────────────

    /** 业务网关：换票、续期、目录、对话、额度、用户信息。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://phoenix-gw.alibaba.com")

    /** 登录页域名：中国站 www.accio-ai.com，国际站 zh.accio.com，可用 webHost 覆盖。 */
    private val WEB: String
        get() = ChannelTuning.str(
            id, "webHost",
            if (region == Channel.Region.INTL) "https://zh.accio.com" else "https://www.accio-ai.com",
        )

    /** 登录站点标记，随账号落盘。 */
    private val LOGIN_SITE: String
        get() = if (region == Channel.Region.INTL) "global" else "cn"

    private val EP_TOKEN_EXCHANGE: String
        get() = ChannelTuning.str(id, "epTokenExchange", "/api/oauth/token")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/auth/refresh_token")

    private val EP_LLM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/adk/llm/generateContent")

    private val EP_CATALOG: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/api/llm/config/v2")

    private val EP_SUBSCRIPTION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/api/entitlement/currentSubscription")

    private val EP_USERINFO: String
        get() = ChannelTuning.str(id, "epUserinfo", "/api/auth/userinfo")

    /** loopback 回调路径。 */
    private val CALLBACK_PATH: String
        get() = ChannelTuning.str(id, "callbackPath", "/auth/callback")

    /** PKCE public client id。 */
    private val CLIENT_ID: String
        get() = ChannelTuning.str(id, "clientId", "accio-work")

    /** 对话请求带的应用标识。 */
    private val APP_KEY: String
        get() = ChannelTuning.str(id, "appKey", "OneChat")

    /** 对话请求带的客户端版本。 */
    private val APP_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "0.34.4")

    /** 进程内稳定的设备标识兜底值。 */
    private val fallbackUtdid: String by lazy { OAuthLoopback.randomHex(32) }

    /** 设备标识：缺 utdid 时阿里网关会回拦截页，可用 utdid 调参覆盖。 */
    private val DEVICE_UTDID: String
        get() = ChannelTuning.str(id, "utdid", fallbackUtdid)

    /** 回调端口缺省值，占用时由 OAuthLoopback 自动换端口。 */
    private val CALLBACK_PORT: Int
        get() = ChannelTuning.int(id, "callbackPort", 18083)

    /** 最近一次 start() 生成的 state 与 verifier，complete() 用它校验并消费。 */
    @Volatile private var pendingState: String = ""
    @Volatile private var pendingVerifier: String = ""
    @Volatile private var callbackPrefix: String = ""

    // ── OAuth 登录 ──────────────────────────────────────────────────

    /** 拼授权 URL：五个参数缺一不可，缺 code_challenge 会被登录页判为旧客户端。 */
    private fun buildAuthUrl(redirectUri: String, state: String, challenge: String): String {
        val q = listOf(
            "return_url" to redirectUri,
            "state" to state,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "client_id" to CLIENT_ID,
            "ttid" to "ttid_" + OAuthLoopback.randomHex(32),
            "language" to "zh",
        ).joinToString("&") { "${it.first}=${enc(it.second)}" }
        return "$WEB/login?$q"
    }

    /** 启动授权，立刻返回授权地址与 loopback 回调前缀。 */
    override suspend fun start(): OAuthStart {
        val pkce = Pkce.generate()
        val state = OAuthLoopback.randomHex(64)
        val port = OAuthLoopback.pickCallbackPort(CALLBACK_PORT)
        callbackPrefix = "http://127.0.0.1:$port$CALLBACK_PATH"
        pendingState = state
        pendingVerifier = pkce.verifier
        return OAuthStart(
            authUrl = buildAuthUrl(callbackPrefix, state, pkce.challenge),
            callbackPrefix = callbackPrefix,
            waitForCallback = true,
        )
    }

    /** 用回调里的授权码换票；state 必须原样匹配，用后立即消费。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val url = payload.orEmpty()
        if (url.isEmpty()) return@withContext null
        val code = OAuthLoopback.queryParam(url, "code")
        if (code.isEmpty()) {
            RLog.w("Accio", "登录回调里没有授权码")
            return@withContext null
        }
        val state = OAuthLoopback.queryParam(url, "state")
        val verifier = synchronized(this@AccioChannel) {
            if (state.isEmpty() || state != pendingState || pendingVerifier.isEmpty()) {
                RLog.w("Accio", "登录回调 state 校验失败")
                ""
            } else {
                val v = pendingVerifier
                pendingState = ""
                pendingVerifier = ""
                v
            }
        }
        if (verifier.isEmpty()) return@withContext null

        val data = exchangeCode(code, verifier, callbackPrefix) ?: return@withContext null
        val access = data.optString("accessToken")
        val refresh = data.optString("refreshToken")
        val expMs = expiresAtMs(data.opt("expiresAt"))
        if (access.isEmpty() || refresh.isEmpty() || expMs <= 0L) {
            RLog.w("Accio", "换票响应缺少 accessToken / refreshToken / expiresAt")
            return@withContext null
        }

        val uid = identityOf(access, refresh)
        val label = accountLabelOf(fetchUserInfo(access))
        val extra = JSONObject().put("region", LOGIN_SITE)
        data.optString("sgcookie").takeIf { it.isNotEmpty() }?.let { extra.put("sgcookie", it) }
        Account(
            uid = uid,
            provider = id,
            nickname = label.ifEmpty { displayName },
            accessToken = access,
            refreshToken = refresh,
            expiresAtMs = expMs,
            issuedAtMs = TimeSource.millis(),
            extra = extra,
        )
    }

    /** 授权码换票：POST {GATEWAY}/api/oauth/token，业务失败恒 HTTP 200，只看 success。 */
    private fun exchangeCode(code: String, verifier: String, redirectUri: String): JSONObject? {
        val body = JSONObject()
            .put("code", code)
            .put("codeVerifier", verifier)
            .put("clientId", CLIENT_ID)
            .put("redirectUri", redirectUri)
        val req = Request.Builder()
            .url(BASE + EP_TOKEN_EXCHANGE)
            .headers(jsonHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val status = resp.code
        resp.close()
        return unwrapEnvelope(EP_TOKEN_EXCHANGE, status, text)
    }

    /** 解析 `{success, code, message, data}` 信封；success 不为 true 返回 null。 */
    private fun unwrapEnvelope(path: String, status: Int, text: String): JSONObject? {
        val o = runCatching { JSONObject(text) }.getOrNull()
        if (o == null) {
            RLog.e("Accio", "$path 返回非 JSON（HTTP $status）：" + text.take(200))
            return null
        }
        if (o.optBoolean("success") != true) {
            RLog.e("Accio", "$path 失败：" + o.optString("code").ifEmpty { status.toString() } +
                " " + o.optString("message"))
            return null
        }
        return o.optJSONObject("data")
    }

    /** 上游秒级时间戳 / 日期串 → 毫秒；解析不出来返回 0。 */
    private fun expiresAtMs(raw: Any?): Long {
        if (raw is Number) {
            val n = raw.toLong()
            return if (n > 1_000_000_000_000L) n else n * 1000L
        }
        if (raw is String) {
            val s = raw.trim()
            s.toLongOrNull()?.let { n ->
                return if (n <= 0L) 0L else if (n > 1_000_000_000_000L) n else n * 1000L
            }
            return runCatching {
                java.time.Instant.parse(s).toEpochMilli()
            }.getOrElse {
                runCatching {
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse(s).time
                }.getOrDefault(0L)
            }
        }
        return 0L
    }

    /** 账号身份：access_token 里的 JWT 取 sub 等字段，取不到退回 refresh_token 哈希。 */
    private fun identityOf(access: String, refresh: String): String {
        jwtPayload(access)?.let { p ->
            for (k in listOf("sub", "userId", "uid", "accountId", "loginId")) {
                val v = p.opt(k)
                if (v != null && v != JSONObject.NULL) {
                    val s = v.toString()
                    if (s.isNotEmpty()) return "jwt-$k:$s"
                }
            }
        }
        if (refresh.isEmpty()) return ""
        return "sha256:" + Crypto.sha256Hex(refresh.toByteArray(Charsets.UTF_8)).take(12)
    }

    /** JWT payload 解析（不校验签名，只用来取身份）。 */
    private fun jwtPayload(token: String): JSONObject? = runCatching {
        val parts = token.split('.')
        if (parts.size != 3 || parts[1].isEmpty()) return null
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        JSONObject(String(java.util.Base64.getUrlDecoder().decode(padded), Charsets.UTF_8))
    }.getOrNull()

    /** 卡片显示名：手机号（去 +86）→ 邮箱 → userId → 空串。 */
    private fun accountLabelOf(info: JSONObject?): String {
        if (info == null) return ""
        val mobile = info.optString("maskedMobile").trim()
        if (mobile.isNotEmpty()) return mobile.replaceFirst(Regex("^\\+?86\\s*"), "")
        val mail = info.optString("email").ifEmpty { info.optString("desensitizedEmail") }.trim()
        if (mail.isNotEmpty()) return mail
        return info.optString("userId").trim()
    }

    /** 当前账号：POST /api/auth/userinfo，token 在 body 的 accessToken。 */
    private fun fetchUserInfo(accessToken: String): JSONObject? {
        val body = JSONObject().put("accessToken", accessToken)
        val req = Request.Builder()
            .url(BASE + EP_USERINFO)
            .headers(jsonHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return null
        val text = resp.body?.string().orEmpty()
        val status = resp.code
        resp.close()
        return unwrapEnvelope(EP_USERINFO, status, text)
    }

    // ── 续期 ────────────────────────────────────────────────────────

    /**
     * 续期：POST /api/auth/refresh_token，body `{accessToken, refreshToken}`。
     * 响应轮换 refresh_token，返回的新账号由调用方立即落盘。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) return@withContext null
        val body = JSONObject()
            .put("accessToken", account.accessToken)
            .put("refreshToken", rt)
        val req = Request.Builder()
            .url(BASE + EP_REFRESH)
            .headers(jsonHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val status = resp.code
        resp.close()

        val data = unwrapEnvelope(EP_REFRESH, status, text)
            ?: throw refreshFailure(status, text)

        val access = data.optString("accessToken")
        if (access.isEmpty()) {
            throw RefreshFailure.Other("续期响应缺少 accessToken")
        }
        val refreshToken = data.optString("refreshToken").ifEmpty { rt }
        val expMs = expiresAtMs(data.opt("expiresAt"))
        if (expMs <= 0L) {
            throw RefreshFailure.Other("续期响应缺少 expiresAt")
        }
        account.copy(
            accessToken = access,
            refreshToken = refreshToken,
            expiresAtMs = expMs,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 续期失败的分类：只把上游明说 refresh_token 不能用的判为终态。 */
    private fun refreshFailure(status: Int, text: String): RefreshFailure {
        if (status == 401 || status == 403) {
            return RefreshFailure.TokenExpired("续期被拒 HTTP $status，需重新登录")
        }
        val msg = runCatching { JSONObject(text) }.getOrNull()
            ?.let { "${it.optString("code")} ${it.optString("message")}".trim() }
            ?.ifEmpty { text.take(150) } ?: text.take(150)
        val lowered = msg.lowercase()
        val transient = listOf("rate limit", "ratelimit", "too many requests", "429", "throttl",
            "sentinel", "blocked by", "风控", "限流", "timeout", "timed out", "500", "502",
            "503", "504", "555", "bad gateway", "service unavailable")
            .any { lowered.contains(it) }
        if (transient) return RefreshFailure.Other("续期失败（暂时性）：$msg")
        val terminal = listOf("invalid_grant", "invalid refresh token", "invalid refresh_token",
            "refresh token has been used", "refresh_token has been used", "refresh token expired",
            "refresh_token expired", "expired refresh token", "not_login")
            .any { lowered.contains(it) }
        return if (terminal) RefreshFailure.TokenExpired("续期失败，需重新登录：$msg")
        else RefreshFailure.Other("续期失败：$msg")
    }

    // ── 模型列表 ────────────────────────────────────────────────────

    /** 一个模型的对外 slug 与上行 modelCode。 */
    private data class ModelRef(val slug: String, val code: String)

    /** 按账号保存 slug → modelCode 目录，账号之间不共享。 */
    private val modelIndex = java.util.concurrent.ConcurrentHashMap<String, List<ModelRef>>()

    /** 拉模型目录：POST /api/llm/config/v2，token 在 body，取 data[].modelList[]。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("token", account.accessToken)
        val req = Request.Builder()
            .url(BASE + EP_CATALOG)
            .headers(jsonHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull()
            ?: return@withContext emptyList()
        val text = resp.body?.string().orEmpty()
        val status = resp.code
        resp.close()

        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root == null || root.optBoolean("success") != true) {
            RLog.e("Accio", "$EP_CATALOG 失败 HTTP $status：" + text.take(200))
            return@withContext emptyList()
        }
        // 目录的 data 是数组（不是对象），不能走 unwrapEnvelope
        val groups = root.optJSONArray("data") ?: return@withContext emptyList()

        val entries = mutableListOf<Pair<ModelRef, Double>>()
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            val list = group.optJSONArray("modelList") ?: continue
            for (j in 0 until list.length()) {
                val raw = list.optJSONObject(j) ?: continue
                if (!raw.optBoolean("visible", false)) continue
                val code = raw.optString("modelCode")
                if (code.isEmpty()) continue
                val slug = slugOf(raw.optString("modelDisplayName").ifEmpty { code })
                val multiple = raw.optDouble("effectiveMultiple", Double.NaN)
                entries.add(ModelRef(slug, code) to multiple)
            }
        }
        val sorted = entries.sortedWith(compareBy(
            { if (it.second.isNaN()) Double.MAX_VALUE else it.second },
            { it.first.slug },
        ))
        val refs = sorted.map { it.first }
        modelIndex[account.uid] = refs
        refs.map { it.slug }
    }

    /** 展示名归一成 slug。 */
    private fun slugOf(name: String): String =
        name.lowercase().replace(Regex("[^a-z0-9]+"), "-")
            .replace(Regex("^-+|-+$"), "")

    /** 对外 slug → 上行 modelCode；查不到原样返回，不本地编造。 */
    private fun wireModelOf(account: Account, slug: String): String =
        modelIndex[account.uid]
            ?.firstOrNull { it.slug == slug }
            ?.code ?: slug

    // ── 对话 ────────────────────────────────────────────────────────

    /** 对话请求头：token 不放 Authorization，改带 utdid / version / appKey。 */
    private fun chatHeaders(account: Account): Map<String, String> {
        val h = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream",
            "utdid" to DEVICE_UTDID,
            "version" to APP_VERSION,
            "appKey" to APP_KEY,
        )
        val sg = account.extra.optString("sgcookie")
        if (sg.isNotEmpty()) h["sgcookie"] = sg
        return h
    }

    /** 对话：OpenAI 体转 Gemini 风格信封后发往网关，响应流转回 OpenAI chunk。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val model = body.optString("model").substringAfterLast('/').ifEmpty { "" }
        val wireModel = wireModelOf(account, model)
        val contents = JSONArray()
        var systemInstruction = ""
        val texts = buildContents(body, contents)
        if (texts.isNotEmpty()) systemInstruction = texts.joinToString("\n\n")

        val tools = buildTools(body)
        val maxTokens = body.optInt("max_tokens", -1)
            .takeIf { it > 0 }
            ?: body.optInt("max_completion_tokens", -1).takeIf { it > 0 }
            ?: 8192
        val stop = body.opt("stop")
        val stopSequences = when (stop) {
            is JSONArray -> stop
            is String -> if (stop.isEmpty()) JSONArray() else JSONArray().put(stop)
            else -> JSONArray()
        }

        val requestId = "req-" + TimeSource.millis() + "-" + java.util.UUID.randomUUID()
            .toString().take(8)
        val payload = JSONObject()
            .put("model", wireModel)
            .put("empid", "")
            .put("tenant", "")
            .put("iai_tag", "")
            .put("request_id", requestId)
            .put("user_request_id", requestId)
            .put("contents", contents)
            .put("max_output_tokens", maxTokens)
            .put("properties", JSONObject()
                .put("utdid", DEVICE_UTDID)
                .put("version", APP_VERSION)
                .put("appKey", APP_KEY)
                .put("normalized_response", "true"))
            .put("token", account.accessToken)
            .put("message_id", md5Hex(requestId + ":" + OAuthLoopback.randomHex(32)))
            .put("incremental", true)
        if (systemInstruction.isNotEmpty()) payload.put("system_instruction", systemInstruction)
        if (tools.length() > 0) payload.put("tools", tools)
        payload.put("stop_sequences", stopSequences)
        body.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
            ?.let { payload.put("temperature", it) }

        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(BASE + EP_LLM + "?sg_k=" + md5Hex(requestId))
            .headers(chatHeaders(account).toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (resp.isSuccessful && contentType.contains("text/event-stream")) {
                    val stream = resp.body?.byteStream()
                    if (stream == null) {
                        resp.close()
                        return@withContext ChatResult.Failed(
                            code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                    }
                    return@withContext ChatResult.Streaming(
                        stream = AccioSseToOpenAi(SseParser().parse(stream).iterator(), model),
                        contentType = "text/event-stream",
                        headers = resp.headers.toMap(),
                    )
                }
                val text = resp.body?.string().orEmpty()
                val code = resp.code
                resp.close()
                ChatResult.Failed(
                    code = code,
                    kind = ErrorClassifier.classify(code, text),
                    message = "HTTP $code: " + text.take(200),
                    raw = text,
                )
            } catch (e: Exception) {
                RLog.e("Accio", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** OpenAI 消息 → `{contents, systemInstruction}`，工具结果按 name 配对成 functionResponse。 */
    private fun buildContents(openai: JSONObject, contents: JSONArray): List<String> {
        val system = mutableListOf<String>()
        val toolNames = HashMap<String, String>()
        val pendingImages = ArrayList<JSONObject>()

        val src = openai.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until src.length()) {
            val m = src.optJSONObject(i) ?: continue
            if (m.optString("role") == "assistant") {
                val tcs = m.optJSONArray("tool_calls") ?: continue
                for (j in 0 until tcs.length()) {
                    val tc = tcs.optJSONObject(j) ?: continue
                    val fn = tc.optJSONObject("function") ?: continue
                    toolNames[tc.optString("id")] = fn.optString("name")
                }
            }
        }

        fun textOf(content: Any?): String = when (content) {
            is String -> content
            is JSONArray -> {
                val sb = StringBuilder()
                for (k in 0 until content.length()) {
                    val p = content.optJSONObject(k) ?: continue
                    if (p.optString("type") == "text") sb.append(p.optString("text"))
                }
                sb.toString()
            }
            else -> ""
        }

        fun collectToolImages(content: Any?) {
            if (content !is JSONArray) return
            for (k in 0 until content.length()) {
                val p = content.optJSONObject(k) ?: continue
                if (p.optString("type") != "image_url") continue
                val url = p.optJSONObject("image_url")?.optString("url").orEmpty()
                val m = Regex("^data:([^;,]+);base64,(.+)$", RegexOption.DOT_MATCHES_ALL)
                    .find(url) ?: continue
                pendingImages.add(JSONObject().put("mimeType", m.groupValues[1]).put("data", m.groupValues[2]))
            }
        }

        fun flushPendingImages() {
            if (pendingImages.isEmpty()) return
            val parts = JSONArray().put(JSONObject().put("text", "Attached image(s) from tool result:"))
            for (img in pendingImages) parts.put(JSONObject().put("inlineData", img))
            contents.put(JSONObject().put("role", "user").put("parts", parts))
            pendingImages.clear()
        }

        for (i in 0 until src.length()) {
            val m = src.optJSONObject(i) ?: continue
            when (m.optString("role")) {
                "system", "developer" -> {
                    val t = textOf(m.opt("content"))
                    if (t.isNotEmpty()) system.add(t)
                }
                "tool" -> {
                    collectToolImages(m.opt("content"))
                    val id = m.optString("tool_call_id")
                    val text = textOf(m.opt("content")).ifEmpty {
                        m.opt("content")?.toString().orEmpty()
                    }
                    contents.put(JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject()
                            .put("functionResponse", JSONObject()
                                .put("id", id)
                                .put("name", toolNames[id].orEmpty())
                                .put("responseJson", text)))))
                }
                "assistant" -> {
                    flushPendingImages()
                    val parts = JSONArray()
                    val t = textOf(m.opt("content"))
                    if (t.isNotEmpty()) parts.put(JSONObject().put("text", t))
                    val tcs = m.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (j in 0 until tcs.length()) {
                            val tc = tcs.optJSONObject(j) ?: continue
                            val fn = tc.optJSONObject("function") ?: continue
                            parts.put(JSONObject().put("functionCall", JSONObject()
                                .put("id", tc.optString("id"))
                                .put("name", fn.optString("name"))
                                .put("argsJson", fn.optString("arguments").ifEmpty { "{}" })))
                        }
                    }
                    if (parts.length() > 0) {
                        contents.put(JSONObject().put("role", "model").put("parts", parts))
                    }
                }
                else -> {
                    val parts = JSONArray()
                    val blocks = m.opt("content")
                    if (blocks is JSONArray) {
                        for (k in 0 until blocks.length()) {
                            val p = blocks.optJSONObject(k) ?: continue
                            if (p.optString("type") == "text") {
                                val t = p.optString("text")
                                if (t.isNotEmpty()) parts.put(JSONObject().put("text", t))
                                continue
                            }
                            if (p.optString("type") == "image_url") {
                                val url = p.optJSONObject("image_url")?.optString("url").orEmpty()
                                val m2 = Regex("^data:([^;,]+);base64,(.+)$", RegexOption.DOT_MATCHES_ALL)
                                    .find(url) ?: continue
                                parts.put(JSONObject().put("inlineData", JSONObject()
                                    .put("mimeType", m2.groupValues[1])
                                    .put("data", m2.groupValues[2])))
                            }
                        }
                    }
                    if (parts.length() > 0) {
                        contents.put(JSONObject().put("role", "user").put("parts", parts))
                        continue
                    }
                    val t = textOf(m.opt("content"))
                    if (t.isNotEmpty()) {
                        contents.put(JSONObject().put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", t))))
                    }
                }
            }
        }
        flushPendingImages()
        return system
    }

    /** OpenAI tools → Accio tools（参数序列化成 parametersJson 字符串）。 */
    private fun buildTools(openai: JSONObject): JSONArray {
        val arr = JSONArray()
        val tools = openai.optJSONArray("tools") ?: return arr
        for (i in 0 until tools.length()) {
            val fn = tools.optJSONObject(i)?.optJSONObject("function") ?: continue
            val name = fn.optString("name")
            if (name.isEmpty()) continue
            val params = fn.opt("parameters")
            val schema = if (params is JSONObject) params else JSONObject().put("type", "object")
            arr.put(JSONObject()
                .put("name", name)
                .put("description", fn.optString("description"))
                .put("parametersJson", schema.toString()))
        }
        return arr
    }

    /** MD5 hex。 */
    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Accio 帧 → OpenAI chunk 流。 */
    private class AccioSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val model: String,
    ) : InputStream() {

        private val id = "chatcmpl-accio-" + TimeSource.millis()
        private val created = TimeSource.millis() / 1000
        private val calls = LinkedHashMap<String, ToolCall>()
        private val pending = ArrayList<String>()
        private val usage = JSONObject()
        private var buf = ByteArray(0)
        private var pos = 0
        private var finished = false
        private var sawAny = false
        private var finishReason = ""

        private data class ToolCall(val name: String, val fragments: MutableList<String>)

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) {
                val next = nextFrame() ?: return -1
                buf = next
                pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        private fun nextFrame(): ByteArray? {
            while (events.hasNext()) {
                val ev = events.next()
                if (ev.isDone || ev.isEmpty) continue
                handle(ev.data)
                if (pending.isNotEmpty()) {
                    val out = pending.joinToString("")
                    pending.clear()
                    return out.toByteArray(Charsets.UTF_8)
                }
            }
            if (!finished) {
                finished = true
                pending.add(emitFinal())
                val out = pending.joinToString("")
                pending.clear()
                return out.toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun handle(raw: String) {
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
            val errCode = obj.optString("error_code").ifEmpty { obj.optString("errorCode") }
            val errMsg = obj.optString("error_message").ifEmpty { obj.optString("errorMessage") }
            if ((errCode.isNotEmpty() || errMsg.isNotEmpty()) && errCode != "200") {
                pending.add("data: " + JSONObject()
                    .put("choices", JSONArray())
                    .put("error", JSONObject()
                        .put("message", errMsg)
                        .put("type", "upstream_error")
                        .put("code", errCode)) + "\n\n")
                return
            }
            noteUsage(obj.optJSONObject("usage_metadata") ?: obj.optJSONObject("usageMetadata"))
            val reason = obj.optString("finish_reason").ifEmpty { obj.optString("finishReason") }
            if (reason.isNotEmpty()) finishReason = reason

            val content = obj.optJSONObject("content")
            val parts = content?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.has("text")) {
                        val t = part.optString("text")
                        if (t.isNotEmpty()) {
                            sawAny = true
                            val delta = if (part.optBoolean("thought", false)) {
                                JSONObject().put("reasoning_content", t)
                            } else {
                                JSONObject().put("content", t)
                            }
                            pending.add(chunk(delta, null))
                        }
                        continue
                    }
                    bufferCall(part.optJSONObject("functionCall") ?: part.optJSONObject("function_call"))
                }
            }
            bufferCall(obj.optJSONObject("function_call") ?: obj.optJSONObject("functionCall"))
        }

        private fun bufferCall(call: JSONObject?) {
            if (call == null) return
            val callId = call.optString("id").ifEmpty { "call_${calls.size}" }
            val name = call.optString("name")
            if (name.isEmpty()) return
            val args = call.optString("args_json").ifEmpty { call.optString("argsJson") }
            val state = calls.getOrPut(callId) { ToolCall(name, mutableListOf<String>()) }
            if (args.isNotEmpty()) state.fragments.add(args)
            sawAny = true
        }

        /** 各帧重复播报的 usage 取最大值。 */
        private fun noteUsage(raw: JSONObject?) {
            if (raw == null) return
            fun pick(vararg keys: String): Int? = keys
                .mapNotNull { raw.opt(it) as? Number }
                .firstOrNull { it.toInt() >= 0 }
                ?.toInt()
            val pairs = listOf(
                "prompt_tokens" to pick("prompt_token_count", "promptTokenCount"),
                "completion_tokens" to pick("candidates_token_count", "candidatesTokenCount"),
                "total_tokens" to pick("total_token_count", "totalTokenCount"),
                "reasoning_tokens" to pick("thoughts_token_count", "thoughtsTokenCount"),
            )
            for ((key, value) in pairs) {
                if (value != null && (usage.opt(key) == null || value > usage.optInt(key, 0))) {
                    usage.put(key, value)
                }
            }
        }

        private fun chunk(delta: JSONObject, finish: String?, usageOut: JSONObject? = null): String {
            val choice = JSONObject().put("index", 0).put("delta", delta)
            if (finish == null) choice.put("finish_reason", JSONObject.NULL) else choice.put("finish_reason", finish)
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(choice))
            if (usageOut != null) o.put("usage", usageOut)
            return "data: $o\n\n"
        }

        private fun emitFinal(): String {
            val sb = StringBuilder()
            var index = 0
            for ((callId, state) in calls) {
                sb.append(chunk(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
                    .put("index", index++)
                    .put("id", callId)
                    .put("type", "function")
                    .put("function", JSONObject()
                        .put("name", state.name)
                        .put("arguments", mergeToolArgs(state.fragments))))), null))
            }
            val finish = when (finishReason) {
                "MAX_TOKENS", "max_tokens" -> "length"
                else -> "stop"
            }
            sb.append(chunk(JSONObject(), finish))
            if (usage.length() > 0) {
                sb.append("data: " + JSONObject()
                    .put("id", id)
                    .put("object", "chat.completion.chunk")
                    .put("created", created)
                    .put("model", model)
                    .put("choices", JSONArray())
                    .put("usage", usage) + "\n\n")
            }
            if (!sawAny) {
                sb.append("data: " + JSONObject()
                    .put("choices", JSONArray())
                    .put("error", JSONObject()
                        .put("message", "Accio: 模型未返回任何内容块")
                        .put("type", "upstream_error")) + "\n\n")
            }
            sb.append("data: [DONE]\n\n")
            return sb.toString()
        }

        /** 工具参数分片合并：先判断是否逐帧累加，否则按前缀拼接。 */
        private fun mergeToolArgs(fragments: List<String>): String {
            val nonEmpty = fragments.filter { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) return ""
            var cumulative = true
            for (i in 1 until nonEmpty.size) {
                if (!nonEmpty[i].startsWith(nonEmpty[i - 1])) {
                    cumulative = false
                    break
                }
            }
            if (cumulative) return nonEmpty.last()
            var merged = ""
            for (fragment in nonEmpty) {
                merged = if (fragment.startsWith(merged)) fragment else merged + fragment
            }
            return merged
        }
    }

    // ── 额度 ────────────────────────────────────────────────────────

    /**
     * 额度：GET /api/entitlement/currentSubscription?accessToken=…，
     * 读 entitlement 下的 daily / monthly / referral 三个积分桶。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_SUBSCRIPTION + "?accessToken=" + enc(account.accessToken)
        val req = Request.Builder()
            .url(url)
            .headers(mapOf("Accept" to "application/json").toHeaders())
            .get()
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrNull() ?: return@withContext null
        val text = resp.body?.string().orEmpty()
        val status = resp.code
        resp.close()
        if (status !in 200..299) return@withContext null

        val data = unwrapEnvelope(EP_SUBSCRIPTION, status, text) ?: return@withContext null
        val entitlement = data.optJSONObject("entitlement")
        val packages = mutableListOf<CreditPackage>()
        var total = 0.0

        for ((key, label) in listOf("daily" to "每日积分", "monthly" to "每月积分", "referral" to "推荐积分")) {
            val bucket = entitlement?.optJSONObject(key) ?: continue
            val remaining = bucket.optDouble("remaining", Double.NaN)
            if (!remaining.isFinite()) continue
            val usedValue = bucket.optDouble("used", Double.NaN)
            val totalValue = bucket.optDouble("total", Double.NaN)
            val used = if (usedValue.isFinite()) usedValue
            else if (totalValue.isFinite() && totalValue > 0) (totalValue - remaining).coerceAtLeast(0.0)
            else 0.0
            val totalOut = if (totalValue.isFinite() && totalValue > 0) totalValue else remaining
            total += remaining
            packages.add(CreditPackage(
                name = "Accio · $label",
                remaining = remaining,
                total = totalOut,
                used = used,
                unit = "积分",
            ))
        }

        if (packages.isEmpty()) {
            val remaining = data.optDouble("remaining", Double.NaN)
            if (remaining.isFinite()) {
                total = remaining
                packages.add(CreditPackage(
                    name = "Accio 积分",
                    remaining = remaining,
                    total = Math.max(1.0, remaining),
                    used = 0.0,
                    unit = "积分",
                ))
            }
        }

        if (packages.isEmpty()) return@withContext null
        Credits(total = total, unit = "积分", packages = packages)
    }

    /**
     * 每日签到：两个真源（旧项目与 magpie-accio-auth）都没有签到端点，返回 null。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null

    // ── 工具 ────────────────────────────────────────────────────────

    private fun jsonHeaders(): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "application/json",
    )

    private fun enc(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
