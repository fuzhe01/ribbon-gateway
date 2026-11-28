package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.SmsProtocol
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import com.ribbon.gateway.channel.CreditPackage

/**
 * AutoClaw（智谱 OpenClaw）。
 *
 * ## 端点
 * - 对话：`POST /autoclaw-proxy/proxy/autoclaw/v1/chat/completions`
 * - 模型表：`GET /autoclaw-proxy/proxy/autoclaw-model-config`
 * - 钱包：`GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw`
 * - 签到：`POST /autoclaw-proxy/proxy/autoclaw-task-complete`
 * - 续期：`POST /userapi/v1/refresh`
 * - 发码：`POST /userapi/v1/agent-send-code`
 * - 短信登录：`POST /userapi/v1/agent-login`
 *
 * ## 关键约束（实测）
 * 1. **两套签名**：chat 路径用 SHA-256 + 秒时间戳；/userapi/v1 用 MD5 + 毫秒时间戳
 * 2. **身份前缀**：首条 system 必须以 IDENTITY_PREFIX 开头，否则 406
 * 3. **max_tokens ≥ 10000**：低于此值上游回 406 空 body
 * 4. **UA 固定**：`autoglm_app/1.0`
 */
object AutoClawChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, SmsProtocol {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, repeatable = false),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "autoclaw"
    override val displayName = "AutoClaw"
    override val vendor = "智谱 · 国际"
    override val brandColor = 0xFFFC5D1E
    // 短信登录：旧项目 AutoClawClient.kt:46 声明 SMS，实现在 :713 / :739。
    override val loginKind = Channel.LoginKind.SMS
    override val defaultModel = "zai_auto"

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://autoglm-acceleration-api.zhipuai.cn")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions")

    /** 模型配置路径。旧项目 AutoClawClient.kt:82 EP_MODELS。 */
    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS,
            "/autoclaw-proxy/proxy/autoclaw-model-config")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/userapi/v1/refresh")

    private val EP_TASKS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASKS,
            "/autoclaw-proxy/proxy/autoclaw-task-list")

    private val EP_TASK_COMPLETE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASK_COMPLETE,
            "/autoclaw-proxy/proxy/autoclaw-task-complete")

    private val EP_WALLETS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/agent-assetmgr/api/v2/wallets")

    /** 发送短信验证码。 */
    private val EP_SMS_SEND: String
        get() = ChannelTuning.str(id, "epSmsSend", "/userapi/v1/agent-send-code")

    /** 提交短信验证码换票。 */
    private val EP_SMS_LOGIN: String
        get() = ChannelTuning.str(id, "epSmsLogin", "/userapi/v1/agent-login")

    // dex 逆向实测：官方硬编码。这两个参与签名，改错会 400002。
    private val SOURCE_ID: String
        get() = ChannelTuning.str(id, "sourceId", "autoclaw")

    private val CLIENT_VERSION: String
        get() = ChannelTuning.str(id, "clientVersion", "1.0.0")

    private val APP_ID: String
        get() = ChannelTuning.str(id, "appId", "100001")

    /**
     * 每日签到任务的固定 task_id。
     *
     * 上游任务列表里还有 daily_inspiration_center 等其他 daily 任务，
     * 不能「遍历取第一个 daily」，必须认准这个 id。
     */
    private val DAILY_SIGNIN_ID: String
        get() = ChannelTuning.str(id, "dailySigninId", "daily_signin")

    /** 续期签名密钥。参与 MD5(appId&ms&secret) 计算，改错会 400002。 */
    private val SIGN_SECRET: String
        get() = ChannelTuning.str(id, "signSecret", "f327a8dd69decacbd47a7e388731f788")

    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "autoglm_app/1.0")

    /** chat 路径的客户端版本（旧项目 AutoClawClient.kt:61）。 */
    private val CHAT_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "1.18.5")

    // 官方 system 身份前缀（逐字照抄，缺它 → 406）
    private const val IDENTITY_PREFIX =
        "You are a personal assistant running inside OpenClaw.\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    /** chat 路径签名：SHA-256 + 秒时间戳。 */
    private fun chatSign(ts: String): String =
        sha256Hex("$APP_ID&$ts&$SIGN_SECRET")

    /** /userapi/v1 签名：MD5 + 毫秒时间戳。 */
    private fun userApiSign(ts: String): String =
        md5Hex("$APP_ID&$ts&$SIGN_SECRET")

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** 无账号接口（发码 / 提交验证码）的请求头：SHA-256 签名 + 秒时间戳。 */
    private fun baseHeaders(): Map<String, String> {
        val ts = (TimeSource.millis() / 1000L).toString()
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to chatSign(ts),
        )
    }

    private fun chatHeaders(): Map<String, String> {
        val ts = (TimeSource.millis() / 1000L).toString()
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
            "User-Agent" to UA,
            "X-Version" to CHAT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to chatSign(ts),
        )
    }

    /** 模型目录名 → X-Request-Model 路由 ID（旧项目 AutoClawClient.kt:240-253）。 */
    private fun resolveRouteId(model: String): String {
        val m = model.trim()
        if (m.isEmpty()) return defaultModel
        if (m.startsWith("zai_") || m.startsWith("zaicoding_")) return m
        return when {
            m.equals("auto", true) || m.equals("main-auto", true) -> "zai_auto"
            m.contains("glm-5.3-flashx-legal") -> "zai_glm-5.3-flashx-legal"
            m.contains("glm-5.3-flash") -> "zai_glm-5.3-flash"
            m.contains("glm-5.3") -> "zaicoding_glm-5.3"
            m.contains("glm-x-preview") -> "zai_glm-x-preview"
            m.contains("auto-fast") -> "zai_auto-fast"
            else -> defaultModel
        }
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
        if (account.accessToken.isBlank()) {
            return ChatResult.Failed(code = 401, kind = ErrorKind.AuthInvalid, message = "AutoClaw 未登录")
        }
        val payload = JSONObject(body.toString())
        // 旧项目 AutoClawClient.kt:272-275：model 缺省补默认值，user 字段上游不认。
        val model = payload.optString("model").ifEmpty { defaultModel }
        payload.put("model", model)
        payload.remove("user")

        // 身份前缀：上游要求首条 system 以 IDENTITY_PREFIX 开头，否则 406。
        // 首条已是 system 但没带身份句 → 前置身份句、原内容保留在后（旧项目 :308-324）。
        // 完全没有 system → 重建数组把身份句插最前。
        // 注意：org.json 的 JSONArray.put(0, x) 是【覆盖第 0 条】不是插入，所以必须重建。
        val msgs = payload.optJSONArray("messages") ?: org.json.JSONArray()
        val first = msgs.optJSONObject(0)
        val firstIsSystem = first != null &&
            first.optString("role").equals("system", ignoreCase = true)
        if (firstIsSystem && first != null) {
            val old = first.optString("content")
            if (!old.startsWith("You are a personal assistant running inside OpenClaw.")) {
                first.put("content", IDENTITY_PREFIX + old)
            }
            payload.put("messages", msgs)
        } else {
            val withSystem = org.json.JSONArray()
            withSystem.put(JSONObject().put("role", "system").put("content", IDENTITY_PREFIX))
            for (i in 0 until msgs.length()) withSystem.put(msgs.get(i))
            payload.put("messages", withSystem)
        }

        // 流式请求要带 include_usage，否则拿不到 usage（旧项目 :326-328）。
        if (payload.optBoolean("stream", false) && !payload.has("stream_options")) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }

        // max_tokens 下限兜底：< 10000 上游回 406。
        // 归一化：Number / 字符串数字都处理；0 和负数也抬（上游同样拒）。
        val mtRaw = payload.opt("max_tokens")
        val mtVal = when (mtRaw) {
            is Number -> mtRaw.toLong()
            is String -> mtRaw.toLongOrNull()
            else -> null
        }
        if (mtVal != null && mtVal < 10_000L) {
            payload.put("max_tokens", 10_000)
        }

        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = chatHeaders() + mapOf(
            "Authorization" to account.accessToken,
            "X-Authorization" to account.accessToken,
            "X-Request-Model" to resolveRouteId(model),
        )

        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(raw.toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val body = resp.body
                if (body == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = body.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("AutoClaw", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    // ── 短信登录（旧项目 AutoClawClient.kt:713 sendSmsCode / :739 smsLogin）────────

    /** 发码时生成的 device_id，提交验证码时要原样带回。 */
    @Volatile
    private var pendingDeviceId: String = ""

    /** 发码时的手机号。 */
    @Volatile
    private var pendingPhone: String = ""

    /** 上游业务码。缺失返回 -1，与真正的 code=0 区分（旧项目 :809）。 */
    private fun codeOf(root: JSONObject?): Int {
        if (root == null || !root.has("code")) return -1
        return when (val c = root.opt("code")) {
            is Number -> c.toInt()
            is String -> c.trim().toIntOrNull() ?: -1
            else -> -1
        }
    }

    /** expires_at 单位判定：>1e12 当毫秒，>0 当秒乘 1000，否则 0。 */
    private fun expiresMsOf(v: Any?): Long {
        val n = when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return when {
            n > 1_000_000_000_000L -> n
            n > 0L -> n * 1000L
            else -> 0L
        }
    }

    /** 发送短信验证码，成功后保存 device_id 供提交时使用。 */
    override suspend fun sendCode(phone: String) = withContext(Dispatchers.IO) {
        val deviceId = com.ribbon.gateway.net.Crypto.randomHex(16)   // 32 位 hex
        val body = JSONObject()
            .put("phone", phone)
            .put("source_id", SOURCE_ID)
            .put("device_id", deviceId)
        val req = Request.Builder()
            .url(BASE.trimEnd('/') + EP_SMS_SEND)
            .headers(baseHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        resp.close()
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw IllegalStateException("响应不是 JSON")
        val code = codeOf(o)
        if (code != 0) {
            val msg = o.optString("msg").ifEmpty { o.optString("message") }
                .ifEmpty { "code=$code" }
            throw IllegalStateException(msg)
        }
        pendingDeviceId = deviceId
        pendingPhone = phone
    }

    /** 提交验证码换票。 */
    override suspend fun submit(phone: String, code: String): Account = withContext(Dispatchers.IO) {
        val codeNum = code.trim().toIntOrNull()
            ?: throw IllegalStateException("验证码要填 6 位数字")
        val deviceId = pendingDeviceId.ifEmpty {
            com.ribbon.gateway.net.Crypto.randomHex(16)
        }
        val usePhone = phone.ifEmpty { pendingPhone }
        val body = JSONObject()
            .put("phone", usePhone)
            .put("code", codeNum)
            .put("platform", "web")
            .put("source_id", SOURCE_ID)
            .put("device_id", deviceId)
        val req = Request.Builder()
            .url(BASE.trimEnd('/') + EP_SMS_LOGIN)
            .headers(baseHeaders().toHeaders())
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: Exception) {
            throw IllegalStateException(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val httpCode = resp.code
        val loc = resp.header("Location").orEmpty()
        resp.close()
        if (httpCode !in 200..299) {
            val hint = if (loc.isEmpty()) "" else "（被重定向到 $loc）"
            throw IllegalStateException("HTTP $httpCode$hint ${text.take(120)}".trim())
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw IllegalStateException("响应不是 JSON")
        val code2 = codeOf(o)
        if (code2 != 0) {
            val msg = o.optString("msg").ifEmpty { o.optString("message") }
                .ifEmpty { "code=$code2" }
            throw IllegalStateException(msg)
        }
        val data = o.optJSONObject("data")
            ?: throw IllegalStateException("响应缺少 data")
        val rawToken = data.optString("access_token").ifEmpty { data.optString("token") }
        // 上游可能带 Bearer 前缀，存库前剥掉
        val token = if (rawToken.startsWith("Bearer ", ignoreCase = true)) {
            rawToken.substring(7).trim()
        } else {
            rawToken.trim()
        }
        if (token.isEmpty()) throw IllegalStateException("响应缺少 access_token")
        val uid = data.optString("user_id")
            .ifEmpty { data.optString("uid") }
            .ifEmpty { usePhone }
        val nick = data.optString("user_name")
            .ifEmpty { data.optString("userName") }
            .ifEmpty { usePhone }
        val expiresMs = expiresMsOf(data.opt("expires_at"))
        pendingDeviceId = ""
        pendingPhone = ""
        Account(
            uid = uid,
            provider = id,
            nickname = nick,
            accessToken = token,
            refreshToken = data.optString("refresh_token"),
            expiresAtMs = expiresMs,
            issuedAtMs = TimeSource.millis(),
            extra = JSONObject().put("device_id", deviceId),
        )
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = BASE + EP_REFRESH
        val ts = TimeSource.millis().toString()  // 毫秒
        // 实测（2026-11-27）：这套头缺一个就 400001 Request data error。
        // 特别是 X-Product / X-Client-Type / X-Channel / X-Lang 这四个
        // 看起来像装饰，实际参与服务端校验。
        val deviceId = account.extra.optString("device_id")
            .ifEmpty { com.ribbon.gateway.net.Crypto.randomHex(32) }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to userApiSign(ts),  // MD5 + 毫秒
            "Authorization" to account.accessToken,
        )
        // 实测 body 必须有这三个字段，只有 refresh_token 会 400001
        val body = JSONObject()
            .put("refresh_token", account.refreshToken.replace("Bearer ", "").trim())
            .put("source_id", SOURCE_ID)
            .put("device_id", deviceId)
            .toString()
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            // 网络层失败 → 快速重试（60s）
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        // 凭据彻底失效 → 不重试，需用户重新登录
        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}: ${o.optString("message")}")
        }
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token")
            .ifEmpty { data.optString("token") }
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        // 实测 refresh 的 data 没有 expires_at，回落到 JWT exp（旧项目 :689-694）
        val expiresMs = expiresMsOf(data.opt("expires_at"))
            .takeIf { it > 0L } ?: jwtExpMs(newToken)
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token", account.refreshToken),
            expiresAtMs = expiresMs,
            issuedAtMs = TimeSource.millis(),
        )
    }

    /** 从 JWT payload 取 exp（毫秒）。解不出返回 0。 */
    private fun jwtExpMs(token: String): Long {
        val parts = token.trim().removePrefix("Bearer ").split(".")
        if (parts.size < 2) return 0L
        return runCatching {
            val p = parts[1]
            val padded = p + "=".repeat((4 - p.length % 4) % 4)
            val payload = String(
                android.util.Base64.decode(
                    padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP),
                Charsets.UTF_8,
            )
            val sec = JSONObject(payload).optLong("exp", 0L)
            if (sec > 0) sec * 1000L else 0L
        }.getOrDefault(0L)
    }

    /**
     * 积分余额。
     *
     * 端点：GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw
     * 响应：`{code:0, data:{total_balance}}`
     *
     * AutoClaw 有四类钱包（奖励/每日/签约/加油包），但上游只给 total_balance。
     * 这里只报总额 —— **不许编造分项**。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_WALLETS + "?biz_app_id=" + SOURCE_ID
        try {
            val req = Request.Builder()
                .url(url)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optInt("code") != 0) return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null
            val balance = data.optDouble("total_balance", -1.0)
            if (balance < 0) return@withContext null

            // 实测结构（schema_version = "wallets.v2"）：
            // {"total_balance":4792,"wallets":[
            //   {"public_wallet_type":"reward","display_name":"奖励积分",
            //    "balance":4792,"balance_view":"4792","display":true,"priority":10}, ...]}
            // 五类钱包：reward / daily / subscription / fuel_pack / other
            val packages = mutableListOf<CreditPackage>()
            data.optJSONArray("wallets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i) ?: continue
                    // display=false 的零余额钱包不展示，避免列一堆 0
                    if (!w.optBoolean("display", true)) continue
                    val name = w.optString("display_name").ifEmpty {
                        w.optString("public_wallet_type")
                    }
                    val b = w.optDouble("balance", 0.0)
                    packages.add(CreditPackage(name, b, b, 0.0, "积分"))
                }
            }
            if (packages.isEmpty()) {
                packages.add(CreditPackage("AutoClaw 积分", balance, balance, 0.0, "积分"))
            }
            Credits(total = balance, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("AutoClaw", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 端点：
     * - GET /autoclaw-proxy/proxy/autoclaw-task-list 查任务
     * - POST /autoclaw-proxy/proxy/autoclaw-task-complete 完成任务
     *
     * 签到是「完成任务」形态：列表里认准 task_id == daily_signin。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val listUrl = BASE + EP_TASKS
            val listReq = Request.Builder()
                .url(listUrl)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listText = listResp.body?.string().orEmpty()
            val listCode = listResp.code
            listResp.close()
            if (listCode !in 200..299) {
                return@withContext CheckinResult.Failed("任务列表查询失败 HTTP $listCode")
            }
            val listO = runCatching { JSONObject(listText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val tasks = listO.optJSONArray("data") ?: listO.optJSONArray("tasks")
                ?: return@withContext CheckinResult.NotEligible("无任务列表")

            // 实测（2026-11-27）任务结构：
            // {"data":[{"task_id":"daily_signin","title":"每日签到",
            //   "task_type":"daily","status":"incomplete","reward_points":200,
            //   "display":true,"client_triggered":true}, ...]}
            //
            // 字段名是 task_id / task_type，不是 id / type。
            // 签到任务固定 id = "daily_signin"，直接认准它，
            // 不要「遍历选第一个 daily」—— 实测有多个 daily 任务
            // （daily_inspiration_center 也是 daily），选错会去领别的。
            var dailyTaskId: String? = null
            var alreadyDone = false
            var rewardPoints = 0.0
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                if (task.optString("task_id") != DAILY_SIGNIN_ID) continue
                rewardPoints = task.optDouble("reward_points", 0.0)
                val status = task.optString("status")
                if (status == "completed" || status == "claimed") {
                    alreadyDone = true
                } else {
                    dailyTaskId = DAILY_SIGNIN_ID
                }
                break
            }
            if (dailyTaskId == null) {
                return@withContext if (alreadyDone) CheckinResult.AlreadyClaimed
                else CheckinResult.NotEligible("上游没有下发每日签到任务")
            }

            val completeUrl = BASE + EP_TASK_COMPLETE
            val body = JSONObject().put("task_id", dailyTaskId).toString()
            val completeReq = Request.Builder()
                .url(completeUrl)
                .headers(authHeaders(account).toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val completeResp = Http.client.newCall(completeReq).execute()
            val completeText = completeResp.body?.string().orEmpty()
            val completeCode = completeResp.code
            completeResp.close()
            if (completeCode !in 200..299) {
                return@withContext CheckinResult.Failed("完成任务失败 HTTP $completeCode")
            }
            val completeO = runCatching { JSONObject(completeText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (completeO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("业务码 ${completeO.optInt("code")}")
            }
            // 实测领取响应：
            // {"data":{"already_completed":false,"reward_points":200,
            //           "success":true,"task_id":"daily_signin"}}
            val cdata = completeO.optJSONObject("data") ?: completeO
            val cmsg = cdata.optString("msg")
                .ifEmpty { completeO.optString("msg") }
                .ifEmpty { cdata.optString("message") }
                .ifEmpty { completeO.optString("message") }
            // 上游拒绝客户端代触发（旧项目 :580-582）
            if (cmsg.contains("不支持客户端触发")) {
                return@withContext CheckinResult.Failed("这个任务要在客户端里操作，App 代不了")
            }
            if (cdata.optBoolean("already_completed", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            if (!cdata.optBoolean("success", false)) {
                return@withContext CheckinResult.Failed(cmsg.ifEmpty { "领取未成功" })
            }
            // 字段是 reward_points 不是 credit
            val gained = cdata.optDouble("reward_points", rewardPoints)
            CheckinResult.Claimed(credit = gained, unit = "积分")
        } catch (e: Exception) {
            RLog.e("AutoClaw", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** 带鉴权的请求头：chatHeaders 的 SHA-256 签名 + Authorization / X-Authorization。 */
    private fun authHeaders(account: Account): Map<String, String> =
        chatHeaders() + mapOf(
            "Authorization" to account.accessToken,
            "X-Authorization" to account.accessToken,
        )

    // ── 一次性任务（旧项目 AutoClawClient.kt）──────────────────────────

    /** 任务条目。旧项目 AutoClawClient.kt:483 TaskItem。 */
    data class TaskItem(
        val id: String,
        val title: String,
        val desc: String,
        val btnText: String,
        val points: Int,
        val type: String,
        val clientTriggered: Boolean,
        val status: String,
        val statusDesc: String,
        val currentCount: Int,
        val targetCount: Int,
        val url: String,
    )

    /** 最近一次任务列表调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /** 数字或数字字符串转 Double，非数字返回 null。旧项目 AutoClawClient.kt:820 numOf。 */
    private fun numOf(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** input 数组含 image 即支持图片输入。旧项目 AutoClawClient.kt:826 supportsImageInput。 */
    private fun supportsImageInput(e: JSONObject): Boolean {
        val arr = e.optJSONArray("input") ?: return false
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v is String && v.trim().equals("image", ignoreCase = true)) return true
        }
        return false
    }

    /** availability.from 未到的模型不展示。旧项目 AutoClawClient.kt:835 availabilityOpen。 */
    private fun availabilityOpen(e: JSONObject): Boolean {
        val a = e.optJSONObject("availability") ?: return true
        val raw = a.optString("from").trim()
        if (raw.isEmpty()) return true
        val fromMs = runCatching {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        }.getOrElse {
            runCatching { java.time.Instant.parse(raw.replace("Z", "+00:00")).toEpochMilli() }
                .getOrNull()
        } ?: return true
        return TimeSource.millis() >= fromMs
    }

    /** 模型列表：GET model-config；元数据写 ModelCatalog。旧项目 AutoClawClient.kt:364-436 fetchModels。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE.trimEnd('/') + EP_MODELS)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                        "HTTP ${resp.code} ${text.take(120)}")
                    return@withContext emptyList()
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                    ?: return@withContext emptyList()
                // 成功响应顶层只有 {"models":[...]} 没有 code；只有明确带 code 且非 0 才是错误（旧项目 :385）。
                if (root.has("code") && codeOf(root) != 0) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                        root.optString("msg").ifEmpty { "code=" + codeOf(root) })
                    return@withContext emptyList()
                }
                val arr = root.optJSONArray("models")
                    ?: root.optJSONArray("list")
                    ?: root.opt("data")?.let { data ->
                        when (data) {
                            is org.json.JSONArray -> data
                            is JSONObject -> data.optJSONArray("models")
                                ?: data.optJSONArray("list")
                                ?: data.optJSONArray("model_list")
                            else -> null
                        }
                    }
                    ?: return@withContext emptyList()
                val out = ArrayList<JSONObject>(arr.length())
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i) ?: continue
                    val mid = e.optString("id")
                        .ifEmpty { e.optString("model") }
                        .ifEmpty { e.optString("model_id") }
                        .ifEmpty { e.optString("name") }
                    if (mid.isEmpty()) continue
                    if (!availabilityOpen(e)) continue
                    val o = JSONObject().put("id", mid)
                    val name = e.optString("name")
                    if (name.isNotEmpty()) o.put("name", name)
                    val factor = numOf(e.opt("creditCostFactor"))
                    if (factor != null && factor > 0) {
                        o.put("credits", if (factor == Math.floor(factor))
                            "x" + factor.toLong().toString() else "x" + factor)
                    }
                    val tip = e.optString("tooltip")
                    if (tip.isNotEmpty()) o.put("describe", tip)
                    val ctx = numOf(e.opt("contextWindow"))
                    if (ctx != null && ctx > 0) o.put("max_input_tokens", ctx.toInt())
                    val mt = numOf(e.opt("maxTokens"))
                    if (mt != null && mt > 0) o.put("max_output_tokens", mt.toInt())
                    if (e.optBoolean("reasoning", false)) o.put("supports_reasoning", true)
                    if (supportsImageInput(e)) o.put("supports_images", true)
                    out.add(o)
                }
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out,
                )
                com.ribbon.gateway.channel.ChannelErrors.clearFor(
                    id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS)
                out.map { it.optString("id") }
            }
        } catch (e: Exception) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                id, account.uid, com.ribbon.gateway.channel.ChannelErrors.MODELS,
                e.message ?: "网络错误")
            emptyList()
        }
    }

    /** 拉取任务列表（含每日与一次性）。旧项目 AutoClawClient.kt:498 fetchTasks。 */
    suspend fun fetchTasks(account: Account): List<TaskItem>? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE.trimEnd('/') + EP_TASKS)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastTaskError = "HTTP ${resp.code} ${text.take(120)}"
                    return@withContext null
                }
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root == null) {
                    lastTaskError = "任务列表响应不是 JSON"
                    return@withContext null
                }
                if (root.has("code") && codeOf(root) != 0) {
                    lastTaskError = root.optString("msg").ifEmpty { "code=" + codeOf(root) }
                    return@withContext null
                }
                val arr = root.optJSONArray("data")
                    ?: root.optJSONArray("list")
                    ?: root.optJSONArray("tasks")
                    ?: root.optJSONObject("data")?.let { d ->
                        d.optJSONArray("list") ?: d.optJSONArray("tasks")
                    }
                if (arr == null) {
                    lastTaskError = "响应缺少任务数组"
                    return@withContext null
                }
                val out = ArrayList<TaskItem>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tid = o.optString("task_id").ifEmpty { o.optString("id") }
                    if (tid.isEmpty()) continue
                    if (!o.optBoolean("display", true)) continue
                    val meta = o.optJSONObject("metadata")
                    out.add(TaskItem(
                        id = tid,
                        title = o.optString("title").ifEmpty { tid },
                        desc = meta?.optString("task_desc").orEmpty()
                            .ifEmpty { o.optString("point_description") },
                        btnText = o.optString("btn_text"),
                        points = numOf(o.opt("reward_points"))?.toInt() ?: 0,
                        type = o.optString("task_type"),
                        clientTriggered = o.optBoolean("client_triggered", false),
                        status = o.optString("status"),
                        statusDesc = o.optString("status_description"),
                        currentCount = numOf(o.opt("current_count"))?.toInt() ?: 0,
                        targetCount = numOf(o.opt("target_count"))?.toInt() ?: 0,
                        url = meta?.optString("url").orEmpty(),
                    ))
                }
                lastTaskError = ""
                out
            }
        } catch (e: Exception) {
            lastTaskError = e.message ?: "网络错误"
            null
        }
    }

    /** 领取任务奖励。旧项目 AutoClawClient.kt:562 claimTask。 */
    suspend fun claimTask(account: Account, taskId: String): CheckinResult =
        withContext(Dispatchers.IO) {
            if (taskId.isEmpty()) return@withContext CheckinResult.Failed("任务 id 为空")
            try {
                val body = JSONObject().put("task_id", taskId).toString()
                val req = Request.Builder()
                    .url(BASE.trimEnd('/') + EP_TASK_COMPLETE)
                    .headers(authHeaders(account).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val root = runCatching { JSONObject(text) }.getOrNull()
                        ?: return@withContext CheckinResult.Failed("响应不是 JSON")
                    val data = root.optJSONObject("data") ?: root
                    val msg = data.optString("msg")
                        .ifEmpty { root.optString("msg") }
                        .ifEmpty { data.optString("message") }
                        .ifEmpty { root.optString("message") }
                    if (msg.contains("不支持客户端触发")) {
                        return@withContext CheckinResult.Failed("这个任务要在客户端里操作，App 代不了")
                    }
                    val already = data.optBoolean("already_completed", false)
                    val ok = data.optBoolean("success", false)
                    val points = numOf(data.opt("reward_points")) ?: 0.0
                    when {
                        already -> CheckinResult.AlreadyClaimed
                        ok && points > 0.0 -> CheckinResult.Claimed(points, "积分")
                        ok -> CheckinResult.Claimed(0.0, "积分")
                        !resp.isSuccessful -> CheckinResult.Failed(msg.ifEmpty { "HTTP ${resp.code}" })
                        else -> CheckinResult.Failed(msg.ifEmpty { "任务未完成" })
                    }
                }
            } catch (e: Exception) {
                CheckinResult.Failed(e.message ?: "网络错误")
            }
        }
}
