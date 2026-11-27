package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder

/**
 * OAuth loopback 登录的通用部分。
 *
 * 对照参考项目 `src/login.ts` / `src/oauth.ts`：
 * - `buildLoginUrl(port, ticketId)`     本地回调票据登录（CodeArts 旧通道）
 * - `buildOAuthLoginUrl(port, pkce, ticketId)`  PKCE 授权登录（CodeArts portal）
 * - `parseCredentialResponse(data)`     AK/SK/STS 三元组解析
 * - `exchangeAuthorizationCode(...)`    code + verifier 换 STS 票
 *
 * 「loopback」指回调地址是 `http://127.0.0.1:<port>/<path>`：用户授权完由上游
 * 跳回本机端口。Android 上没有常驻 HTTP 服务，所以由 WebView 拦这个地址，
 * 因此界面必须拿到和授权 URL 里同一套回调前缀 —— 用 [OAuthProtocol] 交出去。
 */
object OAuthLoopback {

    // ── CodeArts 票据登录（参考项目 login.ts） ─────────────────────────
    const val CODEARTS_LOGIN_BASE = "https://devcloud.cn-north-4.huaweicloud.com/doer/redirect"
    const val HUAWEI_AUTH_BASE = "https://auth.huaweicloud.com/authui/login.html"
    const val CREDENTIAL_ENDPOINT =
        "https://snap-access.cn-north-4.myhuaweicloud.com/snap-manager/v1/login/ticket"
    const val PLUGIN_NAME = "snap_jetbrains"
    const val PLUGIN_VERSION = "26.3.3"
    const val TICKET_CALLBACK_PATH = "/authentication"

    // ── CodeArts portal PKCE 登录（参考项目 oauth.ts） ─────────────────
    const val PORTAL_AUTHORIZE_BASE = "https://codearts.huaweicloud.com/portal/authorize"
    const val PORTAL_LOGIN_BASE = "https://codearts.huaweicloud.com/portal/login"
    const val LOGIN_PLUGIN_NAME = "snap_AIIDE"
    const val LOGIN_PLUGIN_VERSION = "5.2.0"
    const val OAUTH_THEME = "2"
    const val OAUTH_LOCALE = "zh-cn"
    const val OAUTH_CLIENT_ID = "codearts-agent"
    const val OAUTH_CALLBACK_PATH = "/oauth/callback"
    const val STS_TOKEN_ENDPOINT =
        "https://sts.cn-north-4.myhuaweicloud.com/v1/oauth2/tokens"

    /** 回调等待上限（与参考项目一致：180 秒）。 */
    const val CALLBACK_TIMEOUT_MS = 180_000L

    /** 回调端口下限。低于这个值由系统临时分配，上游可能不认。 */
    const val MIN_CALLBACK_PORT = 10_000

    /** 票据登录的两个地址。 */
    data class LoginUrls(val redirectUrl: String, val loginUrl: String)

    /**
     * 票据登录地址。
     *
     * 参照 `buildLoginUrl`：华为云统一登录页 → 回 devcloud 的 doer/redirect →
     * 再回本机 `:port/authentication`。
     */
    fun buildTicketLoginUrl(
        port: Int,
        ticketId: String,
        loginBase: String = CODEARTS_LOGIN_BASE,
        huaweiAuthBase: String = HUAWEI_AUTH_BASE,
        pluginName: String = PLUGIN_NAME,
        pluginVersion: String = PLUGIN_VERSION,
        callbackPath: String = TICKET_CALLBACK_PATH,
    ): LoginUrls {
        val callbackUrl = "http://127.0.0.1:$port$callbackPath"
        val redirectUrl = loginBase +
            "?IdeaType=jetbrains" +
            "&auth_callback_url=" + enc(callbackUrl) +
            "&plugin-name=" + pluginName +
            "&plugin-version=" + pluginVersion +
            "&ticket_id=" + enc(ticketId)
        return LoginUrls(redirectUrl, huaweiAuthBase + "?service=" + enc(redirectUrl))
    }

    /**
     * PKCE 授权地址。
     *
     * 参照 `buildOAuthLoginUrl`：portal 直接授权，回调到本机 `:port/oauth/callback`。
     */
    fun buildOAuthLoginUrl(
        port: Int,
        pkce: Pkce.Pair,
        ticketId: String,
        clientId: String = OAUTH_CLIENT_ID,
        authorizeBase: String = PORTAL_AUTHORIZE_BASE,
        theme: String = OAUTH_THEME,
        locale: String = OAUTH_LOCALE,
        pluginName: String = LOGIN_PLUGIN_NAME,
        pluginVersion: String = LOGIN_PLUGIN_VERSION,
    ): String = authorizeBase +
        "?theme=" + theme +
        "&locale=" + locale +
        "&uri_scheme=" + clientId +
        "&client_id=" + clientId +
        "&port=" + port +
        "&code_challenge=" + pkce.challenge +
        "&code_challenge_method=SHA-256" +
        "&ticket_id=" + ticketId +
        "&plugin-name=" + pluginName +
        "&plugin-version=" + pluginVersion

    /** 授权结束后的落地页。参照 `buildPortalLoginResultUrl`。 */
    fun buildPortalLoginResultUrl(
        succeeded: Boolean,
        clientId: String = OAUTH_CLIENT_ID,
        locale: String = OAUTH_LOCALE,
        loginBase: String = PORTAL_LOGIN_BASE,
    ): String = loginBase + "?login_succeed=" + succeeded +
        "&uri_scheme=" + clientId + "&locale=" + locale

    /**
     * 端口是否可绑。
     *
     * 用来在授权前确认回调端口没被别的进程占着 —— 被占着时上游回调会打到别人身上，
     * 用户侧表现为「授权完成但没反应」。
     */
    fun portFree(port: Int): Boolean = runCatching {
        ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        }
        true
    }.getOrDefault(false)

    /**
     * 挑一个回调端口。
     *
     * 先试 [preferred]；不可用就取系统临时端口，低于 [MIN_CALLBACK_PORT] 时
     * 在 `[MIN_CALLBACK_PORT, 65536)` 里随机重试（对照 `listenOnCallbackPort`）。
     */
    fun pickCallbackPort(preferred: Int): Int {
        if (preferred in MIN_CALLBACK_PORT..65535 && portFree(preferred)) return preferred
        val ephemeral = runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrDefault(0)
        if (ephemeral >= MIN_CALLBACK_PORT) return ephemeral
        repeat(16) {
            val candidate = MIN_CALLBACK_PORT + SecureRandomHolder.next(65536 - MIN_CALLBACK_PORT)
            if (portFree(candidate)) return candidate
        }
        return preferred
    }

    /** 随机 hex。登录时给 state / machineId / ticketId 用。 */
    fun randomHex(n: Int): String {
        val bytes = ByteArray((n + 1) / 2)
        SecureRandomHolder.fill(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(n)
    }

    /** 从 URL 取查询参数。取不到返回空串。 */
    fun queryParam(url: String, key: String): String {
        val q = url.indexOf('?')
        if (q < 0) return ""
        val query = url.substring(q + 1).substringBefore('#')
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq) != key) continue
            return runCatching {
                URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrDefault(pair.substring(eq + 1))
        }
        return ""
    }

    /** URL 的 host（小写），取不到返回空串。 */
    fun hostOf(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty().lowercase()
    }.getOrDefault("")

    /** URL 的 path，取不到返回空串。 */
    fun pathOf(url: String): String = runCatching {
        java.net.URI(url).path.orEmpty()
    }.getOrDefault("")

    /** URL 的端口，取不到返回 -1。 */
    fun portOf(url: String): Int = runCatching {
        java.net.URI(url).port
    }.getOrDefault(-1)

    /**
     * 是不是某个 loopback 回调。
     *
     * @param callbackPrefix 形如 `http://127.0.0.1:18080/authorize`。
     */
    fun isLoopbackCallback(url: String, callbackPrefix: String): Boolean {
        if (callbackPrefix.isEmpty()) return false
        val host = hostOf(url)
        if (host != "127.0.0.1") return false
        val port = portOf(url)
        val prefixPort = portOf(callbackPrefix)
        if (prefixPort in 1..65535 && port != prefixPort) return false
        val prefixPath = pathOf(callbackPrefix)
        return prefixPath.isEmpty() || pathOf(url) == prefixPath
    }

    /**
     * 解析 AK/SK/STS 三元组。
     *
     * 支持两种上游形状：`{credential:{access,secret,securitytoken}}` 与
     * `{result:{accessKeyId,secretAccessKey,securityToken}}`。
     * 解析逻辑与 [BrowserLogin.parseCredential] 是同一份，这里只做入口转发。
     */
    fun parseCredential(data: JSONObject): JSONObject? = BrowserLogin.parseCredential(data)

    /** 凭据到期毫秒。解析失败按一天后兜底（同 [BrowserLogin.expiresAt]）。 */
    fun expiresAtMs(credential: JSONObject): Long = BrowserLogin.expiresAt(credential)

    /**
     * 用 code + verifier 换 STS 票。
     *
     * 对照 `exchangeAuthorizationCode` + `requestToken`：body 是 form-urlencoded，
     * 必须带 DPoP 头。返回上游原始 JSON（`credentials` / `refresh_token`）。
     *
     * @param provider 渠道 id，用于读调参覆盖（STS 域名、客户端 id）。
     * @throws java.io.IOException 网络失败或上游拒绝。
     */
    fun exchangeAuthorizationCode(
        code: String,
        verifier: String,
        port: Int,
        dpop: DPop.KeyPairJwk,
        provider: String = "",
    ): JSONObject {
        val endpoint = stsEndpoint(provider)
        val clientId = if (provider.isEmpty()) OAUTH_CLIENT_ID else {
            ChannelTuning.str(provider, "stsClientId", OAUTH_CLIENT_ID)
        }
        val redirectUri = "http://127.0.0.1:$port$OAUTH_CALLBACK_PATH"
        val body = formOf(
            "client_id" to clientId,
            "code" to code,
            "code_verifier" to verifier,
            "grant_type" to "authorization_code",
            "redirect_uri" to redirectUri,
        )
        return postToken(endpoint, body, dpop)
    }

    /**
     * 把换票响应折成账号凭据。
     *
     * 输出字段对齐参考项目 `credentialFromTokenResponse`：
     * `access_key_id` / `secret_access_key` / `security_token` / `expires_at` /
     * `refresh_token` / `code_verifier` / `dpop_private_key_jwk`。
     * 后三个是续期材料，必须随账号一起落盘，否则续期拿不到。
     */
    fun credentialFromToken(
        token: JSONObject,
        pkce: Pkce.Pair,
        dpop: DPop.KeyPairJwk,
    ): JSONObject {
        val c = token.optJSONObject("credentials") ?: JSONObject()
        return JSONObject()
            .put("access_key_id", c.optString("access_key_id"))
            .put("secret_access_key", c.optString("secret_access_key"))
            .put("security_token", c.optString("security_token"))
            .put("expires_at", c.optString("expiration"))
            .put("refresh_token", token.optString("refresh_token"))
            .put("code_verifier", pkce.verifier)
            .put("dpop_private_key_jwk", dpop.privateKeyJwk)
    }

    /** STS 换票端点，可被调参覆盖（华为云换 region 时只改这两项）。 */
    private fun stsEndpoint(provider: String): String {
        if (provider.isEmpty()) return STS_TOKEN_ENDPOINT
        val host = ChannelTuning.str(provider, ChannelTuning.K_STS,
            "https://sts.cn-north-4.myhuaweicloud.com")
        val path = ChannelTuning.str(provider, ChannelTuning.K_EP_REFRESH, "/v1/oauth2/tokens")
        return host.trimEnd('/') + path
    }

    private fun postToken(
        endpoint: String,
        body: String,
        dpop: DPop.KeyPairJwk,
    ): JSONObject {
        val proof = DPop.sign(dpop, "POST", endpoint)
        val req = Request.Builder()
            .url(endpoint)
            .headers(
                mapOf(
                    "DPoP" to proof,
                    "Content-Type" to "application/x-www-form-urlencoded",
                ).toHeaders()
            )
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val resp = runCatching { Http.client.newCall(req).execute() }.getOrElse { e ->
            throw java.io.IOException("换票请求失败：" + (e.message ?: e.javaClass.simpleName))
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        val data = runCatching { JSONObject(text) }.getOrNull()
        if (code !in 200..299 || data == null || data.optJSONObject("credentials") == null) {
            val hint = data?.optString("error_code").orEmpty().ifEmpty {
                data?.optString("error").orEmpty()
            }
            RLog.e("OAuthLoopback", "换票失败 HTTP $code: ${text.take(200)}")
            throw java.io.IOException("换票失败 HTTP $code ${hint}".trim())
        }
        return data
    }

    private fun formOf(vararg pairs: kotlin.Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

    /** RFC 3986 编码。 */
    private fun enc(v: String): String =
        java.net.URLEncoder.encode(v, "UTF-8")
            .replace("+", "%20")
            .replace("!", "%21")
            .replace("'", "%27")
            .replace("(", "%28")
            .replace(")", "%29")
            .replace("*", "%2A")

    /** 内部随机源，集中一处便于替换。 */
    private object SecureRandomHolder {
        private val random = java.security.SecureRandom()
        fun fill(b: ByteArray) = random.nextBytes(b)
        fun next(bound: Int): Int = random.nextInt(bound)
    }
}

/** 授权页启动结果。 */
data class OAuthStart(
    /** 要打开的授权地址。 */
    val authUrl: String,

    /** 回调前缀，形如 `http://127.0.0.1:18080/authorize`。空串表示上游不会回调到本机。 */
    val callbackPrefix: String,

    /**
     * true = 等回调 URL（loopback 型）；
     * false = 用户关掉授权页后由 [OAuthProtocol.complete] 自己轮询（poll 型，如 WorkBuddy）。
     */
    val waitForCallback: Boolean = true,
)

/**
 * 授权页登录协议。
 *
 * 渠道实现这个接口后把 `loginKind` 标成 `Channel.LoginKind.OAUTH`。
 * 界面流程：`start()` 拿授权地址 → 内置浏览器打开 → 拿到回调（或用户关闭）
 * → `complete(payload)` 换账号。
 */
interface OAuthProtocol {

    /** 启动授权，返回授权地址与回调前缀。失败抛异常。 */
    suspend fun start(): OAuthStart

    /**
     * 完成登录。
     *
     * @param payload 回调 URL；poll 型渠道传空串或 null（表示「用户已关闭授权页」）。
     *                实现方应在内部把 cookie 兜底也算上。
     * @return 账号；没拿到凭据返回 null，失败抛异常。
     */
    suspend fun complete(payload: String?): Account?
}
