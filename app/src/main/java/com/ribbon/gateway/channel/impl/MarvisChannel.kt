package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.auth.OAuthLoopback
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.util.Locale

/**
 * Marvis（腾讯 · 应用宝 AI）。
 *
 * 端点：
 * | 用途 | 方法 | 路径 |
 * |---|---|---|
 * | 对话 | POST | `/v1/chat/completions` |
 * | 额度 | POST | `/v3/marvis_get_wallet` |
 * | 登录回调换票 | GET | `/marvis_client_login/marvis_oauth?login_type=` |
 *
 * 登录：QQ / 微信 OAuth，回调落在 `yybadaccess.3g.qq.com/marvis_client_login/marvis_oauth`，
 * 服务端用 Set-Cookie 下发 openid / accesstoken / refreshtoken。
 *
 * 对话要带设备指纹：`Ual-Access-MarvisExt` 里的 qimei36 与 uskey 由腾讯 QIMEI SDK 现算。
 * 本项目已内置该 SDK（app/libs/qimei-classes.jar + jniLibs/libqimei.so），取不到指纹时不发假票，只省略该头。
 */
object MarvisChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        // 续期：老端点 marvis_refresh_token 只验票不签新票，
        // 新端点 /v3/mobile_marvis_refresh_token 要求请求体带 qimei36 设备指纹。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        supportsTools = true,
        supportsImages = true,
        stickySession = false,
        creditUnit = "tokens",
    )

    override val id = "marvis"
    override val displayName = "腾讯 Marvis"
    override val vendor = "腾讯 · 应用宝 AI"
    override val brandColor = 0xFF0052D9

    /** QQ / 微信 OAuth。 */
    override val loginKind = Channel.LoginKind.OAUTH

    override val defaultModel = "main-auto"

    // ── 端点与常量 ─────────────────────────────────────────────────

    /** 对话与业务域名。 */
    private const val BASE = "https://yybadaccess.3g.qq.com"

    /** 登录域名。 */
    private const val AUTH_BASE = "https://yybadaccess.3g.qq.com"

    private const val EP_CHAT = "/v1/chat/completions"

    private const val EP_CREDITS = "/v3/marvis_get_wallet"

    /** 登录回调路径，同时作为 WebView 的回调前缀。 */
    private const val OAUTH_REDIRECT_PATH = "/marvis_client_login/marvis_oauth"

    /** 客户端 UA，对话用。 */
    private const val CLIENT_UA = "AsyncOpenAI/Python 2.32.0"

    /** 浏览器 UA，登录与业务接口用。 */
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Marvis/1.60.3300.408 Chrome/152.0.7977.130 Electron/44.7.0 Safari/537.36"

    private const val CLIENT_VERSION = "1.60.3300.765"

    private const val OS_VERSION = "Windows-10-10.0.26200"

    /** 默认登录方式：QC = QQ，WX = 微信。 */
    private const val DEFAULT_LOGIN_TYPE = "QC"

    private const val QQ_APP_ID = "1903794758"

    private const val WX_APP_ID = "wxb650708317d56f88"

    private const val ACCESS_KEY = "fpzkeTlcGLVP37qiOWd29MyaOqaJYxMi"

    private const val BUSINESS_ID = "marvis_client"

    private val SAFE_FIRST_LINE = "You are Marvis, Tencent's AI assistant."

    private const val CODE_AUTH_EXPIRED = 4100403
    private const val CODE_RISK = 4100404
    private const val CODE_MODEL = 4100402
    private const val CODE_MODEL_ID = 4130001
    private const val CODE_PARAM = 3000101

    private const val UID_QQ = "qq:"
    private const val UID_WX = "wx:"

    /** extra 里的键：设备 guid 与登录方式（1 = QQ，2 = 微信）。 */
    private const val K_MACHINE_ID = "machine_id"
    private const val K_DEVICE_ID = "device_id"

    private val JSON = "application/json; charset=utf-8".toMediaType()

    // ── 模型槽位 ───────────────────────────────────────────────────

    private data class Slot(
        val id: String,
        val display: String,
        val context: Int,
        val vision: Boolean,
    )

    /** 上游按槽位 id 计费与路由，本地表是唯一来源（无 /models 接口）。 */
    private val MODEL_TABLE = listOf(
        Slot("main-auto", "deepseek-v4-1-flash-261017", 1_000_000, true),
        Slot("deepseek-v4-pro-external", "deepseek-v4-1-flash-261017-antidowngrade", 1_000_000, true),
        Slot("hy3-preview-agent", "deepseek-v4-flash-ga-260731", 1_000_000, false),
        Slot("hy3-preview-agent-real", "hy3", 1_000_000, false),
        Slot("claude-sonnet-4-6", "claude-sonnet-4-6", 1_000_000, true),
        Slot("claude-opus-4-6", "claude-opus-4-6", 1_000_000, true),
        Slot("gpt-5.4", "gpt-5.4-2026-03-05", 1_000_000, true),
        Slot("hunyuan-turbos-vision", "HY-Vision-2.0-instruct", 32_000, true),
    )

    private val SLOT_BY_DISPLAY: Map<String, String> = MODEL_TABLE.associate { it.display.lowercase() to it.id }

    private val LEGACY_SLOT: Map<String, String> = mapOf(
        "deepseek-v4-pro-202606" to "deepseek-v4-pro-external",
        "deepseek-v4-1-flash-261017 (防降级)" to "deepseek-v4-pro-external",
        "deepseek-v4-1-flash-261017-antidowngrade" to "deepseek-v4-pro-external",
    )

    /** 已确认持续不可用的模型。 */
    private val UNAVAILABLE_MODELS = setOf("kimi-k2.5")

    /** 上游模型名/序号 → 槽位 id。 */
    fun canonicalModelId(model: Any?): String {
        val raw = model?.toString().orEmpty().trim()
        if (raw.isEmpty()) return defaultModel
        MODEL_TABLE.firstOrNull { it.id.equals(raw, ignoreCase = true) }?.let { return it.id }
        if (raw.all { it.isDigit() }) {
            raw.toIntOrNull()?.let { i -> MODEL_TABLE.getOrNull(i)?.let { return it.id } }
        }
        SLOT_BY_DISPLAY[raw.lowercase()]?.let { return it }
        LEGACY_SLOT[raw.lowercase()]?.let { return it }
        return raw
    }

    override suspend fun fetchModels(account: Account): List<String> {
        val out = MODEL_TABLE.map { s ->
            JSONObject()
                .put("id", s.id)
                .put("name", s.display)
                .put("max_input_tokens", s.context)
                .put("max_output_tokens", 32_000)
                .put("supports_reasoning", true)
                .put("supports_tools", s.id != "hunyuan-turbos-vision")
                .put("supports_images", s.vision)
                .put("free", true)
        }
        com.ribbon.gateway.data.ModelCatalog.put(
            com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out)
        return MODEL_TABLE.map { it.id }
    }

    // ── 凭据 ───────────────────────────────────────────────────────

    private data class Creds(
        val openid: String,
        val accessToken: String,
        val guid: String,
        val loginType: String,
    )

    private fun credsOf(account: Account): Creds = Creds(
        openid = openidOf(account.uid),
        accessToken = account.accessToken,
        guid = normalizeGuid(account.extra.optString(K_MACHINE_ID).ifEmpty { account.uid }),
        loginType = account.extra.optString(K_DEVICE_ID).ifEmpty { "1" },
    )

    private fun openidOf(uid: String): String = when {
        uid.startsWith(UID_QQ) -> uid.removePrefix(UID_QQ)
        uid.startsWith(UID_WX) -> uid.removePrefix(UID_WX)
        else -> uid
    }

    private fun uidOf(loginType: String, openid: String): String =
        if (loginType == "2") UID_WX + openid else UID_QQ + openid

    // ── 登录：QQ / 微信 OAuth ───────────────────────────────────────

    /** 一次授权请求的参数。 */
    data class AuthAttempt(
        val url: String,
        val loginType: String,
        val guid: String,
        val state: String,
    )

    /** 回调里取出的三件事。 */
    data class Callback(
        val code: String,
        val loginType: String,
        val state: String,
    )

    /** 登录回调地址。 */
    private fun redirectBase(): String = AUTH_BASE + OAUTH_REDIRECT_PATH

    /** 设备 guid（32 位 hex）。 */
    private fun deviceGuid(): String = OAuthLoopback.randomHex(16)

    /** 任意串归一成 32 位 hex guid。 */
    private fun normalizeGuid(raw: String): String {
        val t = raw.trim().lowercase()
        if (t.matches(Regex("[0-9a-f]{32}"))) return t
        if (t.isEmpty()) return deviceGuid()
        val md = java.security.MessageDigest.getInstance("MD5")
        return md.digest(t.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /**
     * 拼授权页地址。
     *
     * QQ：`graph.qq.com/oauth2.0/show`；微信：`open.weixin.qq.com/connect/qrconnect`。
     * 两者回调都带 `?login_type=`，换票时原样带回。
     */
    fun buildAuthUrl(loginType: String = DEFAULT_LOGIN_TYPE, guid: String = deviceGuid()): AuthAttempt {
        val kind = if (loginType.equals("WX", ignoreCase = true)) "WX" else "QC"
        val redirect = redirectBase() + "?login_type=" + kind
        val enc = java.net.URLEncoder.encode(redirect, "UTF-8")
        if (kind == "WX") {
            val url = "https://open.weixin.qq.com/connect/qrconnect?appid=" + WX_APP_ID +
                "&redirect_uri=" + enc +
                "&response_type=code&scope=snsapi_login&state=" + guid
            return AuthAttempt(url, kind, guid, guid)
        }
        val state = String.format(Locale.US, "%.7f", Math.random() * 100.0)
        val url = "https://graph.qq.com/oauth2.0/show?which=Login&display=pc&response_type=code" +
            "&client_id=" + QQ_APP_ID +
            "&redirect_uri=" + enc +
            "&state=" + state
        return AuthAttempt(url, kind, guid, state)
    }

    /** 从回调 URL 取 code / login_type / state。 */
    fun parseCallback(url: String, fallback: AuthAttempt? = null): Callback {
        val code = OAuthLoopback.queryParam(url, "code")
        val rawType = OAuthLoopback.queryParam(url, "login_type")
        val state = OAuthLoopback.queryParam(url, "state")
        return Callback(
            code = code,
            loginType = if (rawType.equals("WX", ignoreCase = true)) "WX" else "QC",
            state = state.ifEmpty { fallback?.state.orEmpty() },
        )
    }

    /** 换票专用 client：不跟随重定向，保留 302 响应上的 Set-Cookie。 */
    private val noRedirectClient by lazy {
        Http.client.newBuilder().followRedirects(false).build()
    }

    /**
     * 用回调 code 换登录态。
     *
     * GET `/marvis_client_login/marvis_oauth?login_type=&code=&state=`，
     * 成功时服务端回 302 + Set-Cookie（openid / accesstoken / refreshtoken / logintype），
     * 也兼容 JSON 形态（`{code:0, user_info:{access_token, openid}}`）。
     */
    fun exchange(cb: Callback, guid: String, nickname: String = ""): Account? {
        val code = cb.code.trim()
        if (code.isEmpty()) {
            RLog.w("Marvis", "登录回调里没有 code，需重新授权")
            return null
        }
        val g = normalizeGuid(guid)
        val query = buildString {
            append("login_type=").append(cb.loginType)
            append("&code=").append(java.net.URLEncoder.encode(code, "UTF-8"))
            if (cb.state.isNotEmpty()) {
                append("&state=").append(java.net.URLEncoder.encode(cb.state, "UTF-8"))
            }
        }
        val req = Request.Builder()
            .url(redirectBase() + "?" + query)
            .headers(
                mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
                    "User-Agent" to BROWSER_UA,
                    "Ual-Access-Guid" to g,
                ).toHeaders()
            )
            .get()
            .build()

        val resp = runCatching { noRedirectClient.newCall(req).execute() }.getOrElse { e ->
            RLog.e("Marvis", "换取登录态网络失败：" + (e.message ?: e.javaClass.simpleName))
            return null
        }
        return resp.use {
            val jar = parseSetCookies(it)
            val status = it.code
            val text = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
            accountFromJar(jar, cb.loginType, g, nickname)?.let { acc -> return acc }
            if (status in 300..399) {
                val loc = it.header("Location").orEmpty()
                RLog.e("Marvis", "换取返回 $status 但无登录 Cookie（Location=$loc）")
                return null
            }
            val root = runCatching { JSONObject(text) }.getOrNull() ?: run {
                RLog.e("Marvis", "登录接口既非 302+Cookie 也非 JSON（HTTP $status）")
                return null
            }
            val biz = root.optInt("code", 0)
            val info = root.optJSONObject("user_info") ?: root.optJSONObject("data")
            val access = str(info, "access_token", "accessToken")
            val openid = str(info, "openid", "openId", "open_id")
            if (biz == 0 && access.isNotEmpty() && openid.isNotEmpty()) {
                val lt = if (cb.loginType == "WX") "2" else "1"
                return buildAccount(
                    openid = openid,
                    accessToken = access,
                    refreshToken = str(info, "refresh_token", "refreshToken"),
                    loginType = lt,
                    guid = g,
                    nickname = nickname.ifEmpty { str(info, "nick_name", "nickname") },
                    absExpire = str(info, "access_token_expire_time"),
                    relSec = num(info, "expires_in"),
                )
            }
            RLog.e("Marvis", "换票失败 code=$biz " + root.optString("msg").take(100))
            null
        }
    }

    /** 登录态 Cookie → 账号。 */
    private fun accountFromJar(
        jar: Map<String, String>,
        loginType: String,
        guid: String,
        nickname: String,
    ): Account? {
        val openid = jar["openid"].orEmpty()
        val access = jar["accesstoken"].orEmpty().ifEmpty { jar["access_token"].orEmpty() }
        if (openid.isEmpty() || access.isEmpty()) return null
        val cookieType = jar["logintype"].orEmpty()
        val lt = if (loginType == "WX" || cookieType == "2" || cookieType.startsWith("WX", true)) "2" else "1"
        return buildAccount(
            openid = openid,
            accessToken = access,
            refreshToken = jar["refreshtoken"].orEmpty(),
            loginType = lt,
            guid = guid,
            nickname = nickname.ifEmpty { decode(jar["nickname"].orEmpty()) },
            absExpire = jar["access_token_expire_time"].orEmpty(),
            relSec = null,
        )
    }

    private fun buildAccount(
        openid: String,
        accessToken: String,
        refreshToken: String,
        loginType: String,
        guid: String,
        nickname: String,
        absExpire: String,
        relSec: Double?,
    ): Account {
        val lt = if (loginType == "2") "2" else "1"
        val exp = expiresAtOf(absExpire, relSec)
        return Account(
            uid = uidOf(lt, openid),
            provider = id,
            nickname = nickname.ifEmpty { "Marvis " + openid.take(6) },
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = exp,
            issuedAtMs = TimeSource.millis(),
            enabled = true,
            extra = JSONObject()
                .put(K_MACHINE_ID, guid)
                .put(K_DEVICE_ID, lt),
        )
    }

    /** 授权入口：QQ 或微信授权页。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val at = buildAuthUrl(DEFAULT_LOGIN_TYPE)
        pending = at
        OAuthStart(
            authUrl = at.url,
            callbackPrefix = redirectBase(),
            waitForCallback = true,
        )
    }

    /** 授权完成：解析回调并换票。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val url = payload.orEmpty()
        if (url.isEmpty()) {
            RLog.w("Marvis", "授权结束但没有回调地址")
            return@withContext null
        }
        val at = pending
        val cb = parseCallback(url, at)
        if (cb.code.isEmpty()) {
            RLog.w("Marvis", "回调地址里没有 code")
            return@withContext null
        }
        exchange(cb, at?.guid ?: deviceGuid())
    }

    /** 最近一次授权请求，供回调缺 state / guid 时兜底。 */
    @Volatile private var pending: AuthAttempt? = null

    // ── 对话 ───────────────────────────────────────────────────────

    /** 一次请求内共用的 id 套：签 uskey 与请求头必须是同一套。 */
    private data class MarvisIds(val nonce: String, val conv: String, val resp: String) {
        fun busInfo(model: String, openid: String): String = listOf(
            "marvisAgentTag=main",
            "marvisConversationID=$conv",
            "marvisResponseID=$resp",
            "marvisScene=agent_chat",
            "model=$model",
            "nonce=$nonce",
            "originOpenID=$openid",
        ).joinToString("&")
    }

    private fun newIds(): MarvisIds = MarvisIds(
        nonce = java.util.UUID.randomUUID().toString(),
        conv = "conv_" + java.util.UUID.randomUUID().toString().replace("-", ""),
        resp = "resp_" + java.util.UUID.randomUUID().toString().replace("-", ""),
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val creds = credsOf(account)
        if (creds.accessToken.isEmpty() || creds.openid.isEmpty()) {
            return ChatResult.Failed(-1, ErrorKind.AuthInvalid, "这个 Marvis 账号没有登录态，请重新登录")
        }
        val slot = canonicalModelId(body.optString("model"))
        if (UNAVAILABLE_MODELS.contains(slot.lowercase())) {
            return ChatResult.Failed(
                404, ErrorKind.ModelGone,
                "模型「${slot.take(60)}」在 Marvis 上已确认持续不可用，请换一个槽位")
        }
        body.put("model", slot)
        ensureToolTypes(body)

        val url = BASE + EP_CHAT
        var ids = newIds()
        var retriedRisk = false
        var retriedFilter = false
        var httpCode = -1
        var text = ""

        return withContext(Dispatchers.IO) {
            while (true) {
                val req = Request.Builder()
                    .url(url)
                    .headers(llmHeaders(creds, slot, ids))
                    .post(body.toString().toRequestBody(JSON))
                    .build()
                val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse { e ->
                    return@withContext ChatResult.Failed(
                        -1, ErrorKind.Unknown, e.message ?: "网络请求失败")
                }
                if (resp.isSuccessful) {
                    // 200 但非 SSE：可能是错误 JSON，判错后再交出
                    val ctype = resp.header("Content-Type").orEmpty()
                    if (!ctype.contains("event-stream", ignoreCase = true)) {
                        val errText = readBody(resp)
                        val o = runCatching { JSONObject(errText) }.getOrNull()
                        if (o != null && (o.has("error") || o.has("error_code") ||
                                o.optJSONObject("Response")?.has("Error") == true ||
                                (o.has("code") && codeOf(o.opt("code")) != 0))
                        ) {
                            val biz = codeOf(o.opt("code"))
                                .let { if (it != 0) it else codeOf(o.optJSONObject("error")?.opt("code")) }
                            return@withContext ChatResult.Failed(
                                resp.code, kindOf(biz, resp.code, errText),
                                errText.take(200), errText)
                        }
                        return@withContext ChatResult.Streaming(
                            stream = errText.byteInputStream(Charsets.UTF_8),
                            contentType = ctype,
                            headers = resp.headers.toMap(),
                        )
                    }
                    val stream = resp.body?.byteStream()
                    if (stream == null) {
                        resp.close()
                        return@withContext ChatResult.Failed(
                            resp.code, ErrorKind.Unknown, "上游返回成功但没有响应体")
                    }
                    return@withContext ChatResult.Streaming(
                        stream = normalizeErrorFrames(stream),
                        contentType = resp.header("Content-Type"),
                        headers = resp.headers.toMap(),
                    )
                }
                httpCode = resp.code
                text = readBody(resp)
                if (!retriedRisk && isRiskBlock(text)) {
                    retriedRisk = true
                    ids = newIds()
                    continue
                }
                if (!retriedFilter && isContentFilter(httpCode, text) && rewriteFirstLine(body)) {
                    retriedFilter = true
                    ids = newIds()
                    continue
                }
                break
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            val bizCode = codeOf(root?.opt("code"))
                .let { if (it != 0) it else codeOf(root?.optJSONObject("error")?.opt("code")) }
            val msg = (root?.optString("msg").orEmpty())
                .ifEmpty { root?.optString("message").orEmpty() }
                .ifEmpty { root?.optJSONObject("error")?.optString("message").orEmpty() }
                .ifEmpty { text.take(300) }
            val kind = kindOf(bizCode, httpCode, text)
            RLog.w("Marvis", "请求失败 HTTP $httpCode code=$bizCode: " + msg.take(150))
            ChatResult.Failed(code = httpCode, kind = kind, message = msg, raw = text)
        }
    }

    /** 业务码优先，其次 HTTP 码，最后通用分类。 */
    private fun kindOf(bizCode: Int, httpCode: Int, text: String): ErrorKind = when {
        bizCode == CODE_AUTH_EXPIRED -> ErrorKind.AuthInvalid
        bizCode == CODE_RISK -> ErrorKind.PolicyBlocked
        bizCode == CODE_MODEL || bizCode == CODE_MODEL_ID -> ErrorKind.ModelGone
        bizCode == CODE_PARAM -> ErrorKind.ParamError
        httpCode == 401 -> ErrorKind.AuthInvalid
        httpCode == 403 -> ErrorKind.PolicyBlocked
        httpCode == 402 -> ErrorKind.Quota
        httpCode == 429 -> ErrorKind.ModelRateLimited
        httpCode == 400 || httpCode == 422 -> ErrorKind.ParamError
        else -> ErrorClassifier.classify(httpCode, text)
    }

    /** 对话请求头。 */
    private fun llmHeaders(creds: Creds, model: String, ids: MarvisIds): Headers {
        val b = Headers.Builder()
            .add("Accept", "application/json")
            .add("Content-Type", "application/json")
            .add("User-Agent", CLIENT_UA)
            .add("X-Stainless-Lang", "python")
            .add("X-Stainless-Package-Version", "2.32.0")
            .add("X-Stainless-OS", "Windows")
            .add("X-Stainless-Arch", "other:amd64")
            .add("X-Stainless-Runtime", "CPython")
            .add("X-Stainless-Runtime-Version", "3.11.9")
            .add("X-Stainless-Async", "async:asyncio")
            .add("X-Stainless-Raw-Response", "true")
            .add("X-Stainless-Read-Timeout", "600.0")
            .add("X-Stainless-Retry-Count", "0")
            .add("Authorization", "Bearer placeholder")
            .add("Ual-Access-Openid", creds.openid)
            .add("Ual-Access-Access-Token", creds.accessToken)
            .add("Ual-Access-Login-Type", creds.loginType)
            .add("Ual-Access-Guid", creds.guid)
            .add("Ual-Access-Requestid", ids.resp)
            .add("Marvis-AgentTag", "main")
            .add("Marvis-Conversation-ID", ids.conv)
            .add("Marvis-Response-ID", ids.resp)
            .add("Marvis-Scene", "agent_chat")
            .add("Marvis-Protocol-Version", "1000")
            .add("Marvis-Model-Level", "1")
            .add("X-Device-GUID", creds.guid)
        marvisExt(creds, model, ids)?.let { b.add("Ual-Access-MarvisExt", it) }
        return b.build()
    }

    /**
     * `Ual-Access-MarvisExt`：设备指纹。
     *
     * uskey 由 QIMEI SDK 的 `X.uk(appKey, bus_info, businessId, q36, appVersion)` 现算，
     * 与 bus_info 里的 nonce/conv/resp 一一对应。取不到就返回 null（不发假票）。
     */
    private fun marvisExt(creds: Creds, model: String, ids: MarvisIds): String? {
        val ticket = newUskey(ids.busInfo(model, creds.openid)) ?: return null
        val q36 = qimei36() ?: return null
        return JSONObject()
            .put("osVersion", OS_VERSION)
            .put("guid", creds.guid)
            .put("uskey", ticket)
            .put("qimei36", q36)
            .put("nonce", ids.nonce)
            .put("reqScene", 1)
            .put("taskType", "user")
            .put("clientVersion", CLIENT_VERSION)
            .put("isIoa", false)
            .toString()
    }

    /** QIMEI 设备指纹 q36。取不到返回 null（不编造）。 */
    private fun qimei36(): String? {
        q36Cache?.let { if (it.isNotEmpty()) return it }
        val ctx = appContext() ?: return null
        return runCatching {
            val sdkClass = Class.forName("com.tencent.qimei.sdk.QimeiSDK")
            val sdk = sdkClass.getMethod("getInstance", String::class.java)
                .invoke(null, QIMEI_APP_KEY)
            if (sdk != null) {
                runCatching {
                    val strategy = sdk.javaClass.getMethod("getStrategy").invoke(sdk)
                    strategy?.javaClass
                        ?.getMethod("setUserAgreePrivacy", Boolean::class.javaPrimitiveType)
                        ?.invoke(strategy, true)
                }
                sdk.javaClass.getMethod("init", android.content.Context::class.java).invoke(sdk, ctx)
            }
            // SDK 自己会把算好的值落在 qm_global_sp，q36 是 36 位 hex
            val cached = ctx.getSharedPreferences("qm_global_sp", android.content.Context.MODE_PRIVATE)
                .all.values
                .filterIsInstance<String>()
                .firstOrNull { it.length == 36 && it.all { c -> c.isDigit() || c in 'a'..'f' } }
            if (cached != null) {
                q36Cache = cached
                cached
            } else {
                val q = Class.forName("com.tencent.qimei.ao.d").getMethod("a", String::class.java)
                    .invoke(null, QIMEI_APP_KEY)
                val v = q?.javaClass?.getMethod("getQimei36")?.invoke(q) as? String
                if (v.isNullOrEmpty()) null else v.also { q36Cache = it }
            }
        }.getOrElse { e ->
            RLog.w("Marvis", "qimei36 计算失败：" + e.javaClass.simpleName)
            null
        }
    }

    /** 设备指纹票据。取不到返回 null。 */
    private fun newUskey(busInfo: String): String? {
        val q36 = qimei36() ?: return null
        return runCatching {
            val x = Class.forName("com.tencent.qimei.codez.jni.X")
            val t = x.getMethod(
                "uk",
                String::class.java, String::class.java, String::class.java,
                String::class.java, String::class.java,
            ).invoke(null, QIMEI_APP_KEY, busInfo, QIMEI_BUSINESS_ID, q36, QIMEI_APP_VERSION) as? String
            // 空 / ERR_ 前缀 / 纯负数都是 SDK 错误哨兵，不是票，不发假票
            if (t.isNullOrEmpty() || t.startsWith("ERR_") ||
                (t.startsWith("-") && t.drop(1).isNotEmpty() && t.drop(1).all { it.isDigit() })) null else t
        }.getOrElse { e ->
            RLog.w("Marvis", "uskey 取不到：" + e.javaClass.simpleName)
            null
        }
    }

    /** 进程 Context，供 QIMEI SDK 初始化用。 */
    private fun appContext(): android.content.Context? = runCatching {
        val clazz = Class.forName("android.app.ActivityThread")
        val thread = clazz.getMethod("currentActivityThread").invoke(null)
        clazz.getMethod("getApplication").invoke(thread) as? android.content.Context
    }.getOrNull()

    @Volatile private var q36Cache: String? = null

    private const val QIMEI_APP_KEY = "0AND06Y3ZQ1G2QP2"
    private const val QIMEI_BUSINESS_ID = "7800255"
    private const val QIMEI_APP_VERSION = "9321390"

    /** 工具参数补 `type: object`，上游 schema 校验要求。 */
    private fun ensureToolTypes(body: JSONObject) {
        val tools = body.optJSONArray("tools") ?: return
        for (i in 0 until tools.length()) {
            val params = tools.optJSONObject(i)?.optJSONObject("function")?.optJSONObject("parameters")
                ?: continue
            withObjectType(params)
        }
    }

    private fun withObjectType(schema: JSONObject) {
        if (!schema.has("type") && schema.optJSONObject("properties") != null) {
            schema.put("type", "object")
        }
        schema.optJSONObject("properties")?.let { props ->
            for (k in props.keys()) {
                props.optJSONObject(k)?.let { withObjectType(it) }
            }
        }
        for (key in arrayOf("items", "additionalProperties", "not", "if", "then", "else")) {
            schema.optJSONObject(key)?.let { withObjectType(it) }
        }
        for (key in arrayOf("anyOf", "oneOf", "allOf", "prefixItems")) {
            val arr = schema.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { withObjectType(it) }
            }
        }
    }

    /** 首条 system 换成上游允许的第一行，规避内容过滤。 */
    private fun rewriteFirstLine(body: JSONObject): Boolean {
        val msgs = body.optJSONArray("messages")
        if (msgs != null) {
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                if (m.optString("role") != "system") continue
                val content = m.opt("content")
                if (content !is String || content.isEmpty()) return false
                if (content.startsWith(SAFE_FIRST_LINE)) return false
                m.put("content", SAFE_FIRST_LINE + tailOf(content))
                return true
            }
        }
        val sys = body.opt("system")
        if (sys is String && sys.isNotEmpty() && !sys.startsWith(SAFE_FIRST_LINE)) {
            body.put("system", SAFE_FIRST_LINE + tailOf(sys))
            return true
        }
        return false
    }

    private fun tailOf(content: String): String {
        val cut = content.indexOf('\n')
        return if (cut < 0) "" else content.substring(cut)
    }

    /** 内容过滤：403 + 上游文案。 */
    private fun isContentFilter(httpCode: Int, text: String): Boolean {
        if (httpCode != 403) return false
        val t = text.lowercase()
        return t.contains("非法请求") || t.contains("permission_error") || t.contains("content_filter")
    }

    /** 风控拦截。 */
    private fun isRiskBlock(text: String): Boolean {
        val t = text.lowercase()
        return t.contains(CODE_RISK.toString()) || t.contains("风控拦截")
    }

    // ── 额度 ───────────────────────────────────────────────────────

    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val creds = credsOf(account)
        if (creds.accessToken.isEmpty() || creds.openid.isEmpty()) return@withContext null
        val payload = "{}"
        val req = Request.Builder()
            .url(BASE + EP_CREDITS)
            .headers(businessHeaders(creds, payload))
            .post(payload.toRequestBody(JSON))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse { e ->
            RLog.w("Marvis", "额度查询网络失败：" + (e.message ?: e.javaClass.simpleName))
            return@withContext null
        }
        resp.use {
            val text = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
            if (!it.isSuccessful) {
                RLog.w("Marvis", "额度查询 HTTP ${it.code}: " + text.take(120))
                return@withContext null
            }
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            val code = root.optInt("code", 0)
            if (code != 0) {
                RLog.w("Marvis", "额度查询 code=$code " + root.optString("msg").take(80))
                return@withContext null
            }
            val data = root.optJSONObject("data") ?: root.optJSONObject("wallet")
                ?: return@withContext null
            buildCredits(data)
        }
    }

    /** 钱包字段 → 额度快照。 */
    private fun buildCredits(data: JSONObject): Credits? {
        val total = numOrNull(data, "total_tokens", "totalTokens") ?: return null
        val used = num(data, "used_tokens", "usedTokens")
        val frozen = num(data, "frozen_tokens", "frozenTokens")
        val avail = numOrNull(data, "avail_tokens", "availTokens")
            ?: (total - used).coerceAtLeast(0.0)
        val pkgs = ArrayList<CreditPackage>(2)
        pkgs.add(
            CreditPackage(
                name = "令牌钱包",
                remaining = avail,
                total = total,
                used = used,
                unit = "tokens",
            )
        )
        if (frozen > 0.0) {
            pkgs.add(
                CreditPackage(
                    name = "冻结中",
                    remaining = frozen,
                    total = frozen,
                    used = frozen,
                    unit = "tokens",
                )
            )
        }
        return Credits(total = avail, unit = "tokens", packages = pkgs)
    }

    // ── 业务接口签名 ───────────────────────────────────────────────

    /** 业务接口头：timestamp + nonce + MD5(query + ts + accessKey + nonce)。 */
    private fun businessHeaders(creds: Creds, query: String): Headers {
        val ts = TimeSource.millis().toString()
        val nonce = (1000 + (Math.random() * 9000).toInt()).toString()
        return Headers.Builder()
            .add("Accept", "*/*")
            .add("Content-Type", "application/json; charset=utf-8")
            .add("User-Agent", BROWSER_UA)
            .add("Ual-Access-Businessid", BUSINESS_ID)
            .add("Ual-Access-Timestamp", ts)
            .add("Ual-Access-Nonce", nonce)
            .add("Ual-Access-Signature", ualSignature(query, ts, nonce))
            .add("Ual-Access-Guid", creds.guid)
            .add("Ual-Access-Access-Token", creds.accessToken)
            .add("Ual-Access-Login-Type", creds.loginType)
            .add("Ual-Access-Openid", creds.openid)
            .build()
    }

    private fun ualSignature(query: String, timestamp: String, nonce: String): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val d = md.digest((query + timestamp + ACCESS_KEY + nonce).toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    // ── 小工具 ─────────────────────────────────────────────────────

    private fun parseSetCookies(resp: Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in resp.headers.names()) {
            if (!name.equals("Set-Cookie", ignoreCase = true)) continue
            for (line in resp.headers.values(name)) {
                val pair = line.substringBefore(';')
                val i = pair.indexOf('=')
                if (i <= 0) continue
                val k = pair.substring(0, i).trim()
                val v = pair.substring(i + 1).trim()
                if (k.isEmpty() || out.containsKey(k)) continue
                out[k] = v
            }
        }
        return out
    }

    private fun str(o: JSONObject?, vararg keys: String): String {
        if (o == null) return ""
        for (k in keys) {
            val v = o.optString(k)
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun numOrNull(o: JSONObject?, vararg keys: String): Double? {
        if (o == null) return null
        for (k in keys) {
            if (!o.has(k)) continue
            val v = o.optDouble(k, Double.NaN)
            if (!v.isNaN()) return v
        }
        return null
    }

    private fun num(o: JSONObject?, vararg keys: String): Double =
        numOrNull(o, *keys) ?: 0.0

    private fun codeOf(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull() ?: 0
        else -> 0
    }

    private fun expiresAtOf(rawAbs: String, relSec: Double?): Long {
        val abs = rawAbs.trim().toLongOrNull() ?: 0L
        if (abs > 0L) return if (abs > 1_000_000_000_000L) abs else abs * 1000L
        if (relSec != null && relSec > 0.0) {
            return TimeSource.millis() + (relSec * 1000.0).toLong()
        }
        return 0L
    }

    private fun decode(raw: String): String {
        if (raw.isEmpty()) return ""
        return runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun readBody(resp: Response): String {
        val t = runCatching { resp.body?.string().orEmpty() }.getOrElse { e ->
            RLog.w("Marvis", "读响应体失败（HTTP ${resp.code}）：" + (e.message ?: e.javaClass.simpleName))
            ""
        }
        runCatching { resp.close() }
        return t
    }

    /**
     * 流内错误帧归一：腾讯云网关的 {"Response":{"Error":{Code,Message}}} 与
     * error_code / 非 0 code 帧转成 {"error":{message}}，Forwarder 据此判失败换号。
     * 正常帧原样透传，逐帧转换不整段缓冲。
     */
    private fun normalizeErrorFrames(src: java.io.InputStream): java.io.InputStream {
        val events = com.ribbon.gateway.net.SseParser().parse(src)
        val sb = StringBuilder()
        val iter = events.iterator()
        return object : java.io.InputStream() {
            private var buf = ByteArray(0)
            private var pos = 0
            private fun fill(): Boolean {
                while (iter.hasNext()) {
                    val ev = iter.next()
                    if (ev.isDone) { sb.append("data: [DONE]\n\n"); break }
                    if (ev.isEmpty) continue
                    val o = runCatching { JSONObject(ev.data) }.getOrNull()
                    if (o != null) {
                        val respErr = o.optJSONObject("Response")?.optJSONObject("Error")
                        val hasErr = respErr != null || o.has("error_code") ||
                            (o.has("code") && !o.has("choices") && codeOf(o.opt("code")) != 0)
                        if (hasErr && !o.has("error")) {
                            val msg = respErr?.optString("Message").orEmpty()
                                .ifEmpty { o.optString("error_msg") }
                                .ifEmpty { o.optString("msg") }
                                .ifEmpty { ev.data.take(200) }
                            val codeText = respErr?.optString("Code").orEmpty()
                                .ifEmpty { o.optString("error_code") }
                            val err = JSONObject().put("error", JSONObject()
                                .put("message", msg.take(200))
                                .put("code", codeText))
                            sb.append("data: ").append(err).append("\n\n")
                            continue
                        }
                    }
                    sb.append("data: ").append(ev.data).append("\n\n")
                }
                if (sb.isEmpty()) return false
                buf = sb.toString().toByteArray(Charsets.UTF_8)
                sb.setLength(0)
                pos = 0
                return true
            }
            override fun read(): Int {
                if (pos >= buf.size && !fill()) return -1
                return buf[pos++].toInt() and 0xFF
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (pos >= buf.size && !fill()) return -1
                val n = minOf(len, buf.size - pos)
                System.arraycopy(buf, pos, b, off, n)
                pos += n
                return n
            }
            override fun close() { runCatching { src.close() } }
        }
    }
}
