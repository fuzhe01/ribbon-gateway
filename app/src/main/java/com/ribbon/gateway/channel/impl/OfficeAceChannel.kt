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
import com.ribbon.gateway.channel.RefreshFailure
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.OAuthLoopback
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.Pkce
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Crypto
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 果办（华为云 · OfficeAce）。
 *
 * - 登录：auth/state 取云端 state（32 位 hex）→ PKCE + DPoP → STS 换票 →
 *   client-permission-validate 取模型凭据。poll 型：上游不回调本机，
 *   complete(null) 内部轮询 auth/code；会话材料一次 start() 生成并持有。
 * - 对话：Basic appKey:appSecret，OpenAI 形状透传。
 * - 额度/签到：V11-HMAC-SHA256 签名。
 * - 续期：refresh_token + DPoP 换新 AK/SK/ST，oneShot 1h。
 */
object OfficeAceChannel : Channel, ChatChannel, CredentialChannel,
    ChannelWithCapabilities, OAuthProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false, activityScoped = true),
        refresh = RefreshCapability(
            supported = true, oneShot = true,
            lifespanMs = 3600_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.STS,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsModelList = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "officeace"
    override val displayName = "果办"
    override val vendor = "华为云 · OfficeAce"
    override val brandColor = 0xFFC7000B
    override val loginKind = Channel.LoginKind.OAUTH
    override val iconName = "ic_ch_officeace"

    /** 控制面域名（auth/state、auth/code、权限校验、时钟探测）。 */
    private const val CONTROL = "https://agentarts.cn-southwest-2.myhuaweicloud.com"

    /** 华为云统一鉴权域名。 */
    private const val AUTH_HOST = "https://auth.huaweicloud.com"

    /** STS 换票/续期域名。 */
    private const val STS = "https://sts.cn-north-4.myhuaweicloud.com"

    /** 推理网关兜底域名；账号 blob 里的 gateway 优先。 */
    private const val DEFAULT_GATEWAY =
        "https://modelgw-0004.officeace.cn-southwest-2.huaweicloud-agentarts.com"

    /** OAuth client_id。 */
    private const val CLIENT_ID = "pdp5_for_agentarts"

    /** V11 签名 scope 的 region。 */
    private const val SIGN_REGION = "cn-southwest-2"

    /** OAuth redirect_uri 路径（云端回调，非本机）。 */
    private const val REDIRECT_PATH = "/v1/claw/auth/callback"

    /** 上游按 UA 白名单放行，IDE 形状的 UA 能过。 */
    private const val UA = "CodeArts-Agent/1.0 (Windows NT 10.0; Win64; x64)"

    private const val EP_AUTH_STATE = "/v1/claw/auth/state"

    private const val EP_AUTH_CODE = "/v1/claw/auth/code"

    private const val EP_TOKENS = "/v1/oauth2/tokens"

    private const val EP_PERMISSION = "/v1/claw/client-permission-validate"

    private const val EP_MODELS = "/v2/models"

    private const val EP_RATES = "/v1/model-token-rates"

    private const val EP_CHAT = "/v2/chat/completions"

    private const val EP_SUBSCRIPTION = "/v1/subscription"

    private const val EP_BONUS_CLAIM = "/v1/subscription/bonus/claim"

    // ── 账号 blob ──────────────────────────────────────────────────

    /** accessToken 存 JSON blob（appKey/appSecret/gateway/ak/sk/st/pid/exp/rt/cv/jwk/uid/nick/cid）。 */
    private fun blob(acc: Account): JSONObject =
        runCatching { JSONObject(acc.accessToken) }.getOrDefault(JSONObject())

    private fun str(o: JSONObject, k: String): String = o.optString(k, "")
    private fun lng(o: JSONObject, k: String): Long = o.optLong(k, 0L)

    /** 打包账号 blob。 */
    private fun pack(
        appKey: String, appSecret: String, gateway: String,
        ak: String, sk: String, st: String, projectId: String,
        expMs: Long, rt: String, cv: String, jwk: String,
        uid: String, nick: String, cid: String,
    ): String = JSONObject()
        .put("appKey", appKey).put("appSecret", appSecret).put("gateway", gateway)
        .put("ak", ak).put("sk", sk).put("st", st).put("pid", projectId)
        .put("exp", expMs).put("rt", rt).put("cv", cv).put("jwk", jwk)
        .put("uid", uid).put("nick", nick).put("cid", cid).toString()

    /** 对话/模型表鉴权：Basic base64(appKey:appSecret)。 */
    private fun basic(acc: Account): String {
        val b = blob(acc)
        val raw = "${str(b, "appKey")}:${str(b, "appSecret")}"
        return "Basic " + Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    /** 推理网关地址：blob.gateway 优先，去掉尾部 /v2。 */
    private fun gateway(acc: Account): String {
        var g = str(blob(acc), "gateway").ifEmpty { DEFAULT_GATEWAY }.trimEnd('/')
        if (g.endsWith("/v2")) g = g.dropLast(3)
        return g
    }

    // ── 华为云签名 ─────────────────────────────────────────────────
    // net/HuaweiSigner 只实现 SDK-HMAC-SHA256 且固定签 5 个头；本渠道的
    // V11-HMAC-SHA256（派生密钥 + scope）与 v4 全头签名不同构，单独实现。

    private fun hmacBytes(key: ByteArray, msg: String): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(msg.toByteArray(Charsets.UTF_8))
    }

    private fun hmacHex(key: ByteArray, msg: String): String =
        hmacBytes(key, msg).joinToString("") { "%02x".format(it) }

    /** UTC 时间戳 yyyyMMdd'T'HHmmss'Z'。 */
    private fun sdkDate(): String =
        java.time.Instant.ofEpochMilli(TimeSource.millis()).atOffset(java.time.ZoneOffset.UTC)
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))

    /** canonical URI：分段编码 + 补尾斜杠。 */
    private fun canonicalUri(path: String): String {
        val j = Crypto.encodePath(path)
        return if (j.endsWith("/")) j else "$j/"
    }

    /** canonical query：键值各自编码后排序。 */
    private fun canonicalQuery(raw: String): String {
        if (raw.isEmpty()) return ""
        val pairs = raw.split("&").filter { it.isNotEmpty() }.map {
            val i = it.indexOf('=')
            Crypto.pctEncode(if (i < 0) it else it.substring(0, i)) to
                Crypto.pctEncode(if (i < 0) "" else it.substring(i + 1))
        }.sortedWith(compareBy({ it.first }, { it.second }))
        return pairs.joinToString("&") { "${it.first}=${it.second}" }
    }

    /** canonical headers：小写键排序，值去 CR/LF。 */
    private fun canonicalHeaders(h: Map<String, String>): Pair<String, String> {
        val low = h.mapKeys { it.key.lowercase(java.util.Locale.US) }
            .mapValues { it.value.replace("\r", "").replace("\n", "").trim() }
        val keys = low.keys.sorted()
        return keys.joinToString("") { "$it:${low[it]}\n" } to keys.joinToString(";")
    }

    /** 拆 URL 的 path 与 query。 */
    private fun pathQuery(url: String): Pair<String, String> {
        val noScheme = url.substringAfter("://")
        val i = noScheme.indexOf('/')
        if (i < 0) return "/" to ""
        val rest = noScheme.substring(i)
        val q = rest.indexOf('?')
        return if (q < 0) rest to "" else rest.substring(0, q) to rest.substring(q + 1)
    }

    private data class SignCred(val ak: String, val sk: String, val st: String, val pid: String)

    private fun signCred(acc: Account): SignCred {
        val b = blob(acc)
        return SignCred(str(b, "ak"), str(b, "sk"), str(b, "st"), str(b, "pid"))
    }

    /** SDK-HMAC-SHA256（v4）签名头，权限校验用。 */
    private fun v4Headers(
        cred: SignCred, method: String, url: String,
        base: Map<String, String>, payload: ByteArray, date: String,
    ): Map<String, String> {
        val merged = base.toMutableMap()
        merged["X-Sdk-Date"] = date
        if (cred.st.isNotEmpty()) merged["X-Security-Token"] = cred.st
        merged["host"] = url.substringAfter("://").substringBefore('/')
        if (cred.pid.isNotEmpty()) merged["X-Project-ID"] = cred.pid
        val hash = Crypto.sha256Hex(payload)
        val (path, query) = pathQuery(url)
        val (ch, signed) = canonicalHeaders(merged)
        val canonical = listOf(method.uppercase(java.util.Locale.US), canonicalUri(path),
            canonicalQuery(query), ch, signed, hash).joinToString("\n")
        val sts = "SDK-HMAC-SHA256\n$date\n${Crypto.sha256Hex(canonical.toByteArray(Charsets.UTF_8))}"
        merged["Authorization"] = "SDK-HMAC-SHA256 Access=${cred.ak}, " +
            "SignedHeaders=$signed, Signature=${hmacHex(cred.sk.toByteArray(Charsets.UTF_8), sts)}"
        return merged
    }

    /** V11-HMAC-SHA256 签名头（派生密钥 + region scope），额度/签到用。 */
    private fun v11Headers(
        cred: SignCred, method: String, url: String,
        base: Map<String, String>, payload: ByteArray, date: String,
    ): Map<String, String> {
        val merged = base.toMutableMap()
        merged["X-Sdk-Date"] = date
        if (cred.st.isNotEmpty()) merged["X-Security-Token"] = cred.st
        merged["host"] = url.substringAfter("://").substringBefore('/')
        if (cred.pid.isNotEmpty()) merged["X-Project-ID"] = cred.pid
        val hash = Crypto.sha256Hex(payload)
        val (path, query) = pathQuery(url)
        val (ch, signed) = canonicalHeaders(merged)
        val canonical = listOf(method.uppercase(java.util.Locale.US), canonicalUri(path),
            canonicalQuery(query), ch, signed, hash).joinToString("\n")
        val scope = "${date.substring(0, 8)}/$SIGN_REGION/apic"
        val sts = "V11-HMAC-SHA256\n$date\n$scope\n${Crypto.sha256Hex(canonical.toByteArray(Charsets.UTF_8))}"
        val step1 = hmacBytes(cred.ak.toByteArray(Charsets.UTF_8), cred.sk)
        val derived = hmacBytes(step1, scope + "\u0001").copyOf(32)
            .joinToString("") { "%02x".format(it) }
        val sig = hmacHex(derived.toByteArray(Charsets.UTF_8), sts)
        merged["Authorization"] = "V11-HMAC-SHA256 Credential=${cred.ak}/$scope, " +
            "SignedHeaders=$signed, Signature=$sig"
        return merged
    }

    /** V11 签名请求，成功返回响应体文本。 */
    private fun v11Call(
        acc: Account, method: String, url: String,
        base: Map<String, String>, body: String?,
    ): String? {
        val raw = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val fullBase = if (base.keys.any { it.equals("Content-Type", true) }) base
            else base + ("Content-Type" to "application/json;charset=utf8")
        val signedContentType = fullBase.entries
            .firstOrNull { it.key.equals("Content-Type", true) }?.value
            ?: "application/json;charset=utf8"
        val heads = v11Headers(signCred(acc), method, url, fullBase, raw, sdkDate())
        val req = Request.Builder().url(url).headers(heads.toHeaders()).header("User-Agent", UA)
        when (method.uppercase(java.util.Locale.US)) {
            "POST" -> req.post(body.orEmpty().toRequestBody(signedContentType.toMediaType()))
            else -> req.get()
        }
        return runCatching {
            val resp = Http.client.newCall(req.build()).execute()
            val t = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("OfficeAce", "$method HTTP $code ${t.take(150)}")
                return null
            }
            t
        }.getOrElse {
            RLog.e("OfficeAce", "$method 请求异常: ${it.javaClass.simpleName}")
            null
        }
    }

    // ── DPoP（ES256，低 S 归一 + 服务器时钟）─────────────────────────
    // auth/DPoP.kt 的 sign 用本机时钟且不归一 S；上游对这两点有要求，单独实现。

    private val P256_N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
    private val P256_HALF = P256_N.shiftRight(1)

    private fun b64url(b: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    private fun b64urlDecode(s: String): ByteArray = Base64.getUrlDecoder().decode(s)

    /** BigInteger → 定长 32 字节。 */
    private fun int32(v: BigInteger): ByteArray {
        val raw = v.toByteArray(); val out = ByteArray(32)
        val src = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        System.arraycopy(src, 0, out, 32 - src.size, src.size); return out
    }

    /** 生成 P-256 私钥 JWK（含 d，落盘续期复用）。 */
    private fun newDpopJwk(): String {
        val kp = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = kp.public as ECPublicKey; val pri = kp.private as ECPrivateKey
        return JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", b64url(int32(pub.w.affineX))).put("y", b64url(int32(pub.w.affineY)))
            .put("d", b64url(int32(pri.s))).toString()
    }

    private fun ecParams(): java.security.spec.ECParameterSpec =
        java.security.AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(java.security.spec.ECParameterSpec::class.java)

    private fun ecPrivateKey(jwk: JSONObject): ECPrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(
            ECPrivateKeySpec(BigInteger(1, b64urlDecode(jwk.optString("d"))), ecParams())) as ECPrivateKey

    /** DER 签名拆出 (r, s)。 */
    private fun derToRS(der: ByteArray): Pair<BigInteger, BigInteger> {
        var i = 0
        fun read(): BigInteger {
            while (der[i].toInt() and 0xFF != 0x02) i++
            i++; val len = der[i++].toInt() and 0xFF
            val v = BigInteger(1, der.copyOfRange(i, i + len)); i += len; return v
        }
        return read() to read()
    }

    // 服务器时钟偏差缓存（进程级，非 per-account）。
    @Volatile private var serverSkewSec: Long? = null
    @Volatile private var serverSkewAtMs: Long = 0L
    private const val SKEW_MAX_AGE_MS = 10 * 60 * 1000L

    private fun noteServerClock(dateMs: Long) {
        if (dateMs <= 0L) return
        serverSkewSec = (TimeSource.millis() - dateMs) / 1000L
        serverSkewAtMs = TimeSource.millis()
    }

    /** 解析响应 Date 头为毫秒。 */
    private fun serverDateMs(headers: okhttp3.Headers): Long = runCatching {
        val raw = headers["Date"] ?: return 0L
        java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
            .parse(raw.trim())?.time ?: 0L
    }.getOrDefault(0L)

    /** 服务器当前秒：缓存偏差有效就用，否则探测。 */
    private fun serverNowSec(): Long {
        val skew = serverSkewSec
        if (skew != null && serverSkewAtMs > 0L &&
            TimeSource.millis() - serverSkewAtMs <= SKEW_MAX_AGE_MS) {
            return TimeSource.millis() / 1000L - skew
        }
        return probeServerNowSec()
    }

    /** GET 控制面读 Date 头探测时钟；失败回退本机时钟。 */
    private fun probeServerNowSec(): Long {
        val skew = runCatching {
            val resp = Http.client.newCall(
                Request.Builder().url(CONTROL).header("User-Agent", UA).get().build()
            ).execute()
            val ms = serverDateMs(resp.headers)
            resp.close()
            if (ms > 0L) { noteServerClock(ms); serverSkewSec } else null
        }.getOrNull()
        return if (skew != null) TimeSource.millis() / 1000L - skew
               else TimeSource.millis() / 1000L
    }

    /** DPoP proof JWT：ES256、低 S 归一、iat 用服务器时间。 */
    private fun dpopProof(jwkStr: String, tokenUrl: String): String {
        val jwk = JSONObject(jwkStr)
        val pub = JSONObject().put("kty", "EC").put("crv", "P-256")
            .put("x", jwk.optString("x")).put("y", jwk.optString("y"))
        val header = JSONObject().put("alg", "ES256").put("typ", "dpop+jwt").put("jwk", pub)
        val payload = JSONObject().put("htm", "POST").put("htu", tokenUrl)
            .put("iat", serverNowSec()).put("jti", Crypto.randomHex(16))
        val input = "${b64url(header.toString().toByteArray(Charsets.UTF_8))}." +
            b64url(payload.toString().toByteArray(Charsets.UTF_8))
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(ecPrivateKey(jwk)); update(input.toByteArray(Charsets.US_ASCII)); sign()
        }
        val (r, s0) = derToRS(der)
        val s = if (s0 > P256_HALF) P256_N.subtract(s0) else s0
        return "$input.${b64url(int32(r) + int32(s))}"
    }

    // ── 登录（poll 型）─────────────────────────────────────────────

    /** 一次登录会话：start() 一次生成并持有，complete() 复用同一套材料。 */
    private data class LoginSession(
        val authUrl: String,
        val state: String, val verifier: String, val jwk: String,
    )

    @Volatile private var pending: LoginSession? = null
    private val sessionLock = Any()

    /** 云端 state 必须是 32 位小写 hex。 */
    private val STATE_RE = Regex("^[0-9a-f]{32}$")

    /** POST auth/state 取云端 state，顺带记录时钟偏差。 */
    private fun fetchState(): String {
        val req = Request.Builder().url(CONTROL + EP_AUTH_STATE)
            .header("User-Agent", UA)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return runCatching {
            val resp = Http.client.newCall(req).execute()
            val body = resp.body?.string().orEmpty()
            val code = resp.code
            serverDateMs(resp.headers).takeIf { it > 0L }?.let { noteServerClock(it) }
            resp.close()
            if (code !in 200..299) {
                RLog.e("OfficeAce", "auth/state 失败 HTTP $code")
                return ""
            }
            val state = runCatching { JSONObject(body).optString("state").trim() }.getOrDefault("")
            if (!STATE_RE.matches(state)) {
                RLog.e("OfficeAce", "auth/state 返回非法 state（须 32 位小写 hex）")
                return ""
            }
            state
        }.getOrElse {
            RLog.e("OfficeAce", "auth/state 异常: ${it.javaClass.simpleName}")
            ""
        }
    }

    /** 构造授权地址：authorize 直链（PKCE SHA-256 + 云端 state）。 */
    private fun buildSession(state: String): LoginSession {
        val pkce = Pkce.generate()
        val authorize = AUTH_HOST + "/authui/v1/oauth2/authorize?" + listOf(
            "client_id" to CLIENT_ID, "code_challenge" to pkce.challenge,
            "code_challenge_method" to "SHA-256", "state" to state,
            "scope" to "openid", "redirect_uri" to "$CONTROL$REDIRECT_PATH",
            "response_type" to "code",
        ).joinToString("&") { "${Crypto.pctEncode(it.first)}=${Crypto.pctEncode(it.second)}" }
        return LoginSession(
            authUrl = authorize,
            state = state, verifier = pkce.verifier, jwk = newDpopJwk(),
        )
    }

    /** 启动授权：云端 state + 会话材料一次生成落盘。授权页登录成功后 302 到控制面回调地址。 */
    override suspend fun start(): OAuthStart = withContext(Dispatchers.IO) {
        val state = fetchState()
        if (state.isEmpty()) throw IllegalStateException("云端 state 获取失败，请重试登录")
        val session = buildSession(state)
        synchronized(sessionLock) { pending = session }
        RLog.i("OfficeAce", "授权会话已就绪")
        OAuthStart(
            authUrl = session.authUrl,
            callbackPrefix = "$CONTROL$REDIRECT_PATH",
            waitForCallback = true,
            expectState = state,
        )
    }

    /** 完成登录：payload 是回调 URL 时直接取 code，否则轮询 auth/code。 */
    override suspend fun complete(payload: String?): Account? = withContext(Dispatchers.IO) {
        val session = synchronized(sessionLock) { pending }
            ?: throw IllegalStateException("授权会话未启动，请重新发起登录")
        var code = ""
        if (!payload.isNullOrEmpty()) {
            val gotState = OAuthLoopback.queryParam(payload, "state")
            if (gotState.isNotEmpty() && gotState != session.state) {
                RLog.w("OfficeAce", "回调 state 不匹配，忽略")
            } else {
                code = OAuthLoopback.queryParam(payload, "code")
            }
        }
        if (code.isEmpty()) code = pollAuthCode(session)
        if (code.isEmpty()) return@withContext null
        val acc = finishLogin(code, session)
        if (acc != null) synchronized(sessionLock) { pending = null }
        acc
    }

    /** 轮询 auth/code：200/202 取 code，400 终态，404 过宽限期终态。
     *  deadline 600s / 间隔 2.5s / 404 宽限 60s。 */
    private suspend fun pollAuthCode(session: LoginSession): String {
        val startAt = TimeSource.millis()
        val deadline = startAt + 600_000L
        val graceMs = 60_000L
        while (TimeSource.millis() < deadline) {
            val req = Request.Builder()
                .url(CONTROL + EP_AUTH_CODE + "?state=" + Crypto.pctEncode(session.state))
                .header("Accept", "application/json").header("User-Agent", UA).get().build()
            val outcome = runCatching {
                val resp = Http.client.newCall(req).execute()
                val body = resp.body?.string().orEmpty()
                val http = resp.code
                serverDateMs(resp.headers).takeIf { it > 0L }?.let { noteServerClock(it) }
                resp.close()
                Triple(http, body, TimeSource.millis() - startAt)
            }.getOrNull()
            if (outcome != null) {
                val (http, body, waited) = outcome
                when {
                    http == 200 || http == 202 -> {
                        val o = runCatching { JSONObject(body) }.getOrNull()
                        val code = o?.optString("code").orEmpty()
                            .ifEmpty { o?.optString("authorization_code").orEmpty() }
                            .ifEmpty { o?.optString("auth_code").orEmpty() }
                        if (code.isNotEmpty()) return code
                    }
                    http == 400 -> throw IllegalStateException("授权 state 格式非法，请重新登录")
                    http == 404 && waited > graceMs ->
                        throw IllegalStateException("授权已超时（state 已失效），请重新登录")
                }
            }
            delay(2500L)
        }
        throw IllegalStateException("授权超时（10 分钟内没拿到凭据），请确认已在授权页点「确认授权」后重试")
    }

    /** code 换 STS 凭据 → 权限校验取模型凭据 → 建账号。 */
    private fun finishLogin(code: String, s: LoginSession): Account? {
        val url = STS + EP_TOKENS
        val form = listOf(
            "client_id" to CLIENT_ID, "code" to code,
            "code_verifier" to s.verifier, "grant_type" to "authorization_code",
            "redirect_uri" to "$CONTROL$REDIRECT_PATH",
        ).joinToString("&") { "${Crypto.pctEncode(it.first)}=${Crypto.pctEncode(it.second)}" }
        val req = Request.Builder().url(url)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", dpopProof(s.jwk, url))
            .header("User-Agent", UA)
            .post(form.toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType()))
            .build()
        val tokens = runCatching {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val http = resp.code
            serverDateMs(resp.headers).takeIf { it > 0L }?.let { noteServerClock(it) }
            resp.close()
            if (http !in 200..299) {
                RLog.e("OfficeAce", "STS 换票失败 HTTP $http")
                return null
            }
            JSONObject(text)
        }.getOrElse {
            RLog.e("OfficeAce", "STS 换票异常: ${it.javaClass.simpleName}")
            return null
        }

        val c = tokens.optJSONObject("credentials") ?: JSONObject()
        val ak = c.optString("access_key_id"); val sk = c.optString("secret_access_key")
        val st = c.optString("security_token")
        if (ak.isEmpty() || sk.isEmpty()) {
            RLog.e("OfficeAce", "换票响应缺 access_key_id/secret_access_key")
            return null
        }
        val pid = c.optString("project_id").ifEmpty { tokens.optString("project_id") }
        val rt = tokens.optString("refresh_token")
        val expMs = expirationMs(c.optString("expiration"))

        // 权限校验：v4 签名 GET，取 model_app_key/secret 与网关地址。
        val pUrl = CONTROL + EP_PERMISSION
        val pReq = Request.Builder().url(pUrl).headers(
            v4Headers(SignCred(ak, sk, st, pid), "GET", pUrl,
                mapOf("Content-Type" to "application/json;charset=utf8"), ByteArray(0), sdkDate())
                .toHeaders())
            .header("User-Agent", UA).get().build()
        val info = runCatching {
            val resp = Http.client.newCall(pReq).execute()
            val text = resp.body?.string().orEmpty()
            val http = resp.code
            resp.close()
            if (http !in 200..299) {
                RLog.e("OfficeAce", "权限校验失败 HTTP $http")
                JSONObject()
            } else runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        }.getOrDefault(JSONObject())
        val sub = info.optJSONObject("subscription") ?: JSONObject()
        val mi = info.optJSONObject("model_info") ?: sub.optJSONObject("model_info") ?: JSONObject()
        val auth = mi.optJSONObject("model_auth_info") ?: JSONObject()
        val appKey = auth.optString("model_app_key")
        val appSecret = auth.optString("model_app_secret")
        var gw = mi.optString("model_api_url_base").trim().trimEnd('/')
        if (gw.isNotEmpty() && !gw.startsWith("http")) gw = "https://$gw"
        if (appKey.isEmpty() || appSecret.isEmpty()) {
            RLog.e("OfficeAce", "权限校验未返回 model_app_key/model_app_secret（可能未开通）")
            return null
        }
        val uid = info.optString("account_id").ifEmpty { info.optString("principal_id") }
        val accUid = uid.ifEmpty { ak.take(16) }
        val nick = info.optString("user_name").ifEmpty { accUid }
        val b = pack(appKey, appSecret, gw, ak, sk, st, pid, expMs, rt, s.verifier, s.jwk,
            uid, nick, CLIENT_ID)
        return Account(
            uid = accUid, provider = id, nickname = nick,
            accessToken = b, refreshToken = rt,
            expiresAtMs = expMs, issuedAtMs = TimeSource.millis(),
        )
    }

    /** 到期时间：秒/毫秒时间戳或 ISO 串。 */
    private fun expirationMs(raw: String): Long {
        if (raw.isEmpty()) return 0L
        raw.toLongOrNull()?.let { return if (it < 1_000_000_000_000L) it * 1000 else it }
        return runCatching { java.time.Instant.parse(raw.replace("Z", "+00:00")).toEpochMilli() }
            .getOrDefault(0L)
    }

    // ── 对话 ───────────────────────────────────────────────────────

    /** OpenAI body 透传，仅置 stream=true 并去掉 max_completion_tokens；
     *  max_tokens 不改写（用户参数原样发）。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val up = JSONObject()
        for (k in body.keys().asSequence()) up.put(k, body.opt(k))
        up.put("stream", true)
        up.remove("max_completion_tokens")
        val url = gateway(account) + EP_CHAT
        val req = Request.Builder().url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("Authorization", basic(account))
            .header("User-Agent", UA)
            .post(up.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    val http = resp.code
                    val retryAfter = resp.header("Retry-After")
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = http,
                        kind = classifyBiz(http, text),
                        message = "HTTP $http: ${text.take(200)}",
                        raw = text,
                        retryAfter = retryAfter,
                    )
                }
                val respBody = resp.body
                if (respBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                val contentType = resp.header("Content-Type")
                // 非 SSE 的 200 响应可能是业务错误 JSON，不能当流交出。
                if (contentType?.contains("event-stream", ignoreCase = true) != true) {
                    val text = respBody.string()
                    resp.close()
                    val o = runCatching { JSONObject(text) }.getOrNull()
                    if (o != null && (o.has("error") || o.has("error_code") ||
                            (o.has("code") && !o.has("choices")))
                    ) {
                        return@withContext ChatResult.Failed(
                            code = 200, kind = classifyBiz(200, text),
                            message = text.take(200), raw = text)
                    }
                    return@withContext ChatResult.Streaming(
                        stream = text.byteInputStream(Charsets.UTF_8),
                        contentType = contentType,
                        headers = resp.headers.toMap(),
                    )
                }
                ChatResult.Streaming(
                    stream = respBody.byteStream(),
                    contentType = contentType,
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("OfficeAce", "对话请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    // ── 错误分类 ───────────────────────────────────────────────────

    // 上游业务码常量。
    private const val BIZ_MODEL_REJECT = 81004
    private const val BIZ_THROTTLE = 81111
    private const val BIZ_TOO_LARGE = 81113
    private const val BIZ_BAD_PARAM = 81001
    private const val BIZ_AUTH_DEAD = 1009
    private const val BIZ_CREDIT = 1008

    /** 响应文本 → 业务码。 */
    private fun bizCodeOf(text: String, http: Int): Int {
        val l = text.lowercase(java.util.Locale.US)
        return when {
            "81004" in l || "81009" in l -> BIZ_MODEL_REJECT
            "81113" in l -> BIZ_TOO_LARGE
            "81001" in l -> BIZ_BAD_PARAM
            "81111" in l || "81114" in l || "rate limit" in l -> BIZ_THROTTLE
            "insufficient balance" in l || "余额不足" in l -> BIZ_CREDIT
            "apig.1009" in l || "apigw.1009" in l ||
                "apig.0303" in l || "apigw.0303" in l ||
                "appkey or appsecret is invalid" in l -> BIZ_AUTH_DEAD
            http == 401 -> BIZ_AUTH_DEAD
            http == 403 -> BIZ_THROTTLE
            else -> -1
        }
    }

    /** 业务码 → ErrorKind；无业务码走通用分类器。 */
    private fun classifyBiz(http: Int, text: String): ErrorKind {
        return when (bizCodeOf(text, http)) {
            BIZ_MODEL_REJECT, BIZ_BAD_PARAM, BIZ_TOO_LARGE -> ErrorKind.ParamError
            BIZ_AUTH_DEAD -> ErrorKind.AuthInvalid
            BIZ_THROTTLE -> ErrorKind.ModelRateLimited
            BIZ_CREDIT -> ErrorKind.Quota
            else -> if (http == 429) ErrorKind.RateLimited
                    else ErrorClassifier.classify(http, text)
        }
    }

    // ── 续期 ───────────────────────────────────────────────────────

    /** refresh_token + DPoP 换新 AK/SK/ST；refresh_token 一次性，新值立即写回。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val b = blob(account)
        val rt = str(b, "rt").ifEmpty { account.refreshToken }
        val jwk = str(b, "jwk")
        if (rt.isEmpty() || jwk.isEmpty()) {
            throw RefreshFailure.TokenExpired("缺少 refresh_token 或 DPoP 私钥，请重新登录")
        }
        val url = STS + EP_TOKENS
        val form = listOf(
            "client_id" to str(b, "cid").ifEmpty { CLIENT_ID },
            "grant_type" to "refresh_token", "refresh_token" to rt,
        ).joinToString("&") { "${Crypto.pctEncode(it.first)}=${Crypto.pctEncode(it.second)}" }
        val req = Request.Builder().url(url)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", dpopProof(jwk, url))
            .header("User-Agent", UA)
            .post(form.toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val http = resp.code
        serverDateMs(resp.headers).takeIf { it > 0L }?.let { noteServerClock(it) }
        resp.close()
        val root = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        if (http !in 200..299) {
            val err = root.optString("error").ifEmpty { root.optString("error_code") }
            val msg = root.optString("error_description").ifEmpty { root.optString("error_msg") }
            val low = (err + " " + msg).lowercase(java.util.Locale.US)
            if (err == "invalid_grant" || "refresh token" in low || "invalid_grant" in low) {
                throw RefreshFailure.TokenExpired("refresh_token 已失效，请重新登录")
            }
            throw RefreshFailure.Other("续期失败 HTTP $http")
        }
        val c = root.optJSONObject("credentials") ?: JSONObject()
        val ak = c.optString("access_key_id"); val sk = c.optString("secret_access_key")
        if (ak.isEmpty() || sk.isEmpty()) {
            throw RefreshFailure.Other("续期响应缺凭据")
        }
        val st = c.optString("security_token")
        val pid = c.optString("project_id").ifEmpty { str(b, "pid") }
        val expMs = expirationMs(c.optString("expiration")).takeIf { it > 0 } ?: lng(b, "exp")
        val newRt = root.optString("refresh_token").ifEmpty { rt }
        val nb = pack(str(b, "appKey"), str(b, "appSecret"), str(b, "gateway"),
            ak, sk, st, pid, expMs, newRt, str(b, "cv"), jwk,
            str(b, "uid"), str(b, "nick"), str(b, "cid").ifEmpty { CLIENT_ID })
        account.copy(
            accessToken = nb, refreshToken = newRt,
            expiresAtMs = expMs, issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 凭据到期时间。 */
    override fun expiresAt(account: Account): Long =
        account.expiresAtMs.takeIf { it > 0 } ?: lng(blob(account), "exp")

    // ── 模型列表 ───────────────────────────────────────────────────

    /** GET {gateway}/v2/models（Basic 鉴权）+ 倍率表，元数据写 ModelCatalog。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(gateway(account) + EP_MODELS)
                .header("Authorization", basic(account)).header("Accept", "application/json")
                .header("User-Agent", UA).get().build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("OfficeAce", "模型表失败 HTTP $code")
                return@withContext emptyList()
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            val items = o.optJSONArray("data") ?: o.optJSONArray("models")
                ?: return@withContext emptyList()
            // 倍率表：model_name → cost_coefficient
            val rates = HashMap<String, Double>()
            runCatching {
                val t = v11Call(account, "GET", gateway(account) + EP_RATES,
                    mapOf("Content-Type" to "application/json"), null) ?: return@runCatching
                val arr = JSONObject(t).optJSONArray("models") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val it = arr.optJSONObject(i) ?: continue
                    val name = it.optString("model_name").trim().lowercase(java.util.Locale.US)
                    val co = it.opt("cost_coefficient")
                    if (name.isNotEmpty() && co is Number) rates[name] = co.toDouble()
                }
            }
            val out = mutableListOf<JSONObject>()
            for (i in 0 until items.length()) {
                val m = items.optJSONObject(i) ?: continue
                val mid = firstStr(m, "id", "model", "model_name")
                if (mid.isEmpty()) continue
                val mo = JSONObject().put("id", mid)
                    .put("name", m.optString("name").ifEmpty { mid })
                firstInt(m, "context_length", "max_context_tokens", "max_input_tokens")
                    .takeIf { it > 0 }?.let { mo.put("max_input_tokens", it) }
                firstInt(m, "max_output_tokens", "max_tokens")
                    .takeIf { it > 0 }?.let { mo.put("max_output_tokens", it) }
                val img = m.opt("supports_images") ?: m.opt("vision")
                if (img is Boolean && img) mo.put("supports_images", true)
                val toolCall = m.opt("supports_tool_call") ?: m.opt("tool_call")
                if (toolCall is Boolean && toolCall) mo.put("supports_tools", true)
                val reasoning = m.opt("supports_reasoning") ?: m.opt("reasoning")
                if (reasoning is Boolean && reasoning) mo.put("supports_reasoning", true)
                rates[mid.trim().lowercase(java.util.Locale.US)]?.let {
                    mo.put("credits", "x" + it.toString().removeSuffix(".0"))
                }
                out.add(mo)
            }
            if (out.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out)
            }
            out.map { it.optString("id") }
        } catch (e: Exception) {
            RLog.e("OfficeAce", "模型表异常", e)
            emptyList()
        }
    }

    private fun firstStr(o: JSONObject, vararg k: String): String {
        for (x in k) o.optString(x).takeIf { it.isNotBlank() }?.let { return it.trim() }
        return ""
    }

    private fun firstInt(o: JSONObject, vararg k: String): Int {
        for (x in k) { val v = o.opt(x); if (v is Number) return v.toInt() }
        return 0
    }

    // ── 额度 ───────────────────────────────────────────────────────

    /** GET {gateway}/v1/subscription（V11 签名）。 */
    private fun subscription(acc: Account): JSONObject? {
        val t = v11Call(acc, "GET", gateway(acc) + EP_SUBSCRIPTION,
            mapOf("x-subscription-type" to "v2"), null) ?: return null
        return runCatching { JSONObject(t) }.getOrNull()
    }

    private fun num(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    private fun looseNum(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun isoSec(s: String): Long = runCatching {
        java.time.Instant.parse(s.trim().replace("Z", "+00:00")).epochSecond
    }.getOrDefault(0L)

    /** 订阅体 → 各积分包（skus.quotas 的 officeace_points + bonus_skus）。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val sub = subscription(account) ?: return@withContext null
        val nowSec = TimeSource.millis() / 1000
        val pkgs = mutableListOf<CreditPackage>()
        var total = 0.0
        var used = 0.0
        val skus = sub.optJSONArray("skus")
        if (skus != null) for (i in 0 until skus.length()) {
            val sku = skus.optJSONObject(i) ?: continue
            val quotas = sku.optJSONArray("quotas") ?: continue
            for (j in 0 until quotas.length()) {
                val q = quotas.optJSONObject(j) ?: continue
                if (q.optString("sku_attr_code") != "officeace_points") continue
                val totalV = looseNum(q.opt("sku_value"))
                val usedV = looseNum(q.opt("current_value"))
                if (totalV == null && usedV == null) continue
                val expSec = isoSec(q.optString("expired_time"))
                if (expSec in 1..nowSec) continue
                val name = sku.optString("sku_name").takeIf { it.isNotEmpty() } ?: continue
                val remainV = maxOf(0.0, (totalV ?: 0.0) - (usedV ?: 0.0))
                total += totalV ?: 0.0; used += usedV ?: 0.0
                pkgs.add(CreditPackage(
                    name = name, remaining = remainV,
                    total = totalV ?: 0.0, used = usedV ?: 0.0, unit = "积分",
                ))
            }
        }
        val bonuses = sub.optJSONArray("bonus_skus")
        if (bonuses != null) for (i in 0 until bonuses.length()) {
            val bo = bonuses.optJSONObject(i) ?: continue
            val totalV = looseNum(bo.opt("points"))
            val usedV = looseNum(bo.opt("current_value"))
            if (totalV == null && usedV == null) continue
            val expSec = isoSec(bo.optString("expired_time"))
            if (expSec in 1..nowSec) continue
            val name = bo.optString("activity_name").takeIf { it.isNotEmpty() } ?: continue
            val remainV = maxOf(0.0, (totalV ?: 0.0) - (usedV ?: 0.0))
            total += totalV ?: 0.0; used += usedV ?: 0.0
            pkgs.add(CreditPackage(
                name = name, remaining = remainV,
                total = totalV ?: 0.0, used = usedV ?: 0.0, unit = "积分",
            ))
        }
        if (pkgs.isEmpty()) return@withContext null
        Credits(total = maxOf(0.0, total - used), unit = "积分", packages = pkgs)
    }

    // ── 签到 ───────────────────────────────────────────────────────

    /** 北京时区的日界。 */
    private fun beijingDay(epochSec: Long): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        return fmt.format((epochSec + 8 * 3600) * 1000L)
    }

    private fun todayBeijing(): String = beijingDay(TimeSource.millis() / 1000)

    /** 是否每日签到类活动。 */
    private fun dailyActivity(b: JSONObject): Boolean {
        val res = b.optString("cbc_resource_id").lowercase(java.util.Locale.US)
        val act = b.optString("activity_id").lowercase(java.util.Locale.US)
        val name = b.optString("activity_name")
        return "daily" in res || "checkin" in res || "daily" in act || "checkin" in act ||
            "签到" in name || "每日" in name
    }

    /** 找每日签到 bonus（可含已过期的最近一条）。 */
    private fun dailyBonus(sub: JSONObject?, includeExpired: Boolean = false): JSONObject? {
        val arr = sub?.optJSONArray("bonus_skus") ?: return null
        val now = TimeSource.millis() / 1000
        var stale: JSONObject? = null
        var staleEff = -1L
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            if (!dailyActivity(b)) continue
            val end = isoSec(b.optString("expired_time"))
            if (end in 1..now) {
                if (includeExpired) {
                    val eff = isoSec(b.optString("effective_time"))
                    if (eff > staleEff) { staleEff = eff; stale = b }
                }
                continue
            }
            return b
        }
        return stale
    }

    /** POST {gateway}/v1/subscription/bonus/claim 领取，按快照判今日发放。 */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val t = v11Call(account, "POST", gateway(account) + EP_BONUS_CLAIM,
            mapOf("x-subscription-type" to "v2",
                "Content-Type" to "application/json;charset=utf8"), "{}")
            ?: return@withContext CheckinResult.Failed("签到请求失败")
        var sub = runCatching { JSONObject(t) }.getOrNull()
        var hasSnapshot = (sub?.optJSONArray("bonus_skus")?.length() ?: 0) > 0
        var src = "claim"
        if (!hasSnapshot) {
            val s2 = subscription(account)
            if (s2 != null && (s2.optJSONArray("bonus_skus")?.length() ?: 0) > 0) {
                sub = s2; hasSnapshot = true; src = "subscription"
            }
        }
        val d = (if (hasSnapshot) dailyBonus(sub, includeExpired = true) else null)
            ?: return@withContext CheckinResult.NotEligible("上游未返回每日签到活动")
        val eff = isoSec(d.optString("effective_time"))
        val isToday = eff > 0 && beijingDay(eff) == todayBeijing()
        val gained = maxOf(0.0, num(d.opt("points")) - num(d.opt("current_value")))
        if (src == "claim" && isToday) return@withContext CheckinResult.Claimed(gained, "积分")
        if (isToday) return@withContext CheckinResult.AlreadyClaimed
        // 回退查订阅且生效时间不是今天：本次没领到，不能报成功
        if (src != "claim") {
            return@withContext CheckinResult.Failed("领取后未查到今日签到记录，请到积分页核对")
        }
        val dayKey = todayBeijing()
        if (claimedTodayUids[account.uid] == dayKey) return@withContext CheckinResult.AlreadyClaimed
        claimedTodayUids[account.uid] = dayKey
        CheckinResult.Claimed(gained, "积分")
    }

    /** 本进程今日已成功签到的账号（防重复领取）。 */
    private val claimedTodayUids = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 只读签到状态：GET subscription 的 bonus_skus 判今日是否已领，不 POST claim。 */
    override suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? =
        withContext(Dispatchers.IO) {
            val sub = subscription(account) ?: return@withContext null
            val now = TimeSource.millis()
            val d = dailyBonus(sub, includeExpired = true)
                ?: return@withContext com.ribbon.gateway.store.CheckinStatus(
                    active = false, todayCheckedIn = false, atMs = now,
                )
            val eff = isoSec(d.optString("effective_time"))
            val isToday = eff > 0 && beijingDay(eff) == todayBeijing()
            com.ribbon.gateway.store.CheckinStatus(
                active = true, todayCheckedIn = isToday, atMs = now,
            )
        }
}