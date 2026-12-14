package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书生·端砚（Intern InkStone，上海人工智能实验室）：墨点计费的科研模型平台。
 *
 * 两种凭据：
 * - uaa-token（网页登录拿到的 cookie）：覆盖对话、模型、积分、额度领取全部链路。
 * - API Key（平台签发，明文只显示一次）：只覆盖对话与模型。
 */
object InternInkStoneChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        // 墨点按套餐发放，没有每日签到接口
        checkin = null,
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = COOKIE_TTL_MS,
            renewAtPercent = 70,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        supportsTools = true,
        supportsReasoningEffort = true,
        creditUnit = "墨点",
    )

    override val id = "intern"
    override val displayName = "书生·端砚"
    override val vendor = "上海AI Lab · 墨点"
    override val brandColor = 0xFF1F6FEB

    /** 网页登录：OpenXLab SSO，登录后 cookie 里带 uaa-token。 */
    override val loginKind = Channel.LoginKind.COOKIE

    /** 支持粘贴 API Key 增号，不要求重新网页登录。 */
    override val supportsApiKeyLogin = true

    override val defaultModel = "deepseek-v4.1-flash-1017"

    /** 平台 OpenAI 网关：只认平台签发的 API Key。 */
    private const val API_GATEWAY = "https://discovery-api.intern-ai.org.cn"

    /** 会话与对话服务：uua-token 走这里。 */
    private const val ORBIT_API = "https://discovery.intern-ai.org.cn/api/orbit/v1"

    private const val EP_CHAT = "/v1/chat/completions"

    private const val EP_MODELS = "/v1/models"

    private const val EP_BALANCE = "/api/tokenplan/v1/credits/balance"

    private const val EP_PACKAGES = "/api/tokenplan/v1/credits/packages"

    private const val EP_FREE_GRANT = "/api/tokenplan/v1/users/free-grant"

    private const val EP_FREE_GRANT_STATUS = "/api/tokenplan/v1/users/free-grant-status"

    private const val EP_USER_INFO = "/api/user-center/v1/users/getUserInfo"

    /** 集成与额度接口：uua-token 走这个 host。 */
    private const val USER_API = "https://discovery.intern-ai.org.cn"

    /** SSO 换票：授权页跳回带 code，用它换 uaa-token。 */
    private const val WEB_AUTH = "https://discovery.intern-ai.org.cn"
    private const val EP_USERS_AUTH = "/api/user-center/v1/users/auth"

    /** 从 URL 里取 code 的兜底匹配。 */
    private val CODE_PATTERN = Regex("[?&#]code=([A-Za-z0-9._-]+)")

    /** 日志标签。 */
    private const val TAG = "Intern"

    /** 公开模型列表：无需登录，用于拉模型目录。 */
    private const val EP_PUBLIC_MODELS = "https://d.intern-ai.org.cn/api/tokenplan/v1/public/models"

    /** cookie 寿命。平台会话有效期未公开，按 30 天算。 */
    private const val COOKIE_TTL_MS = 30L * 24L * 60L * 60L * 1000L

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    // ── 凭据 ──────────────────────────────────────────────────────────

    /**
     * 账号是不是 API Key 模式。
     * API Key 走网关域名，只覆盖对话与模型；积分与额度领取需要 uaa-token。
     */
    private fun isApiKey(account: Account): Boolean =
        account.extra.optString("cred_kind") == "api_key"

    /** 这个账号该打哪个 host。 */
    private fun apiBaseOf(account: Account): String =
        if (isApiKey(account)) API_GATEWAY else USER_API

    /** 认证头：两种模式都是 Bearer。 */
    private fun authHeader(account: Account): String = "Bearer ${account.accessToken}"

    private fun headersOf(account: Account, accept: String = "application/json"): Map<String, String> =
        mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Accept" to accept,
            "Authorization" to authHeader(account),
            "Accept-Language" to "zh-CN",
        )

    /**
     * 授权跳回 URL 里的 code → 账号。
     *
     * SSO 登录成功后跳回 discovery 的 chat 应用并带上 code，
     * 用 code 换 uaa-token，再拿 token 查用户信息。
     */
    suspend fun loginFromCode(raw: String, nickname: String): Account? {
        val text = raw.trim()
        // query 取不到时退到整串匹配，兜住 code 落在 fragment 里的情况
        val code = runCatching {
            android.net.Uri.parse(text).getQueryParameter("code").orEmpty()
        }.getOrDefault("").ifEmpty {
            CODE_PATTERN.find(text)?.groupValues?.getOrNull(1).orEmpty()
        }.ifEmpty { return null }
        // 服务端只认平铺的 code；包一层 data 会返回 400 invalidate param failed
        val body = JSONObject().put("code", code).toString()
        val req = Request.Builder()
            .url(WEB_AUTH + EP_USERS_AUTH)
            .post(body.toRequestBody(JSON_TYPE))
            .headers(
                mapOf(
                    "Accept" to "application/json",
                    "Accept-Language" to "zh-CN",
                    "Origin" to WEB_AUTH,
                    "Referer" to "$WEB_AUTH/chat/",
                ).toHeaders(),
            )
            .build()
        val resp = runCatching { Http.client.newCall(req).executeCancellable() }.getOrNull()
            ?: return null
        val bodyText = runCatching { resp.readTextCancellable() }.getOrDefault("")
        runCatching { resp.close() }
        val json = runCatching { JSONObject(bodyText) }.getOrNull() ?: run {
            RLog.w(TAG, "SSO 换票响应不是 JSON：${bodyText.take(120)}")
            return null
        }
        if (json.optInt("code", -1) != 0) {
            RLog.w(TAG, "SSO 换票失败 code=${json.optInt("code")} msg=${json.optString("msg")}")
            return null
        }
        val token = json.optJSONObject("data")?.optString("token").orEmpty()
        if (token.isEmpty()) {
            RLog.w(TAG, "SSO 换票响应缺 token 字段")
            return null
        }
        return buildCookieAccount(token, "uaa-token=$token", nickname)
    }

    /** 抓网页登录捕获体 → 账号。捕获体是授权跳回 URL 时改走 code 换票。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val text = raw.trim()
        if (text.startsWith("http://") || text.startsWith("https://")) {
            return loginFromCode(text, nickname)
        }
        val captured = CookieCredential.split(text)
        val cookie = captured.cookie
        // 只剩 WAF / 统计 cookie 说明页面还没登录，换票只会拿到认证失败
        if (cookie.isBlank()) {
            RLog.w(TAG, "捕获体不含 cookie，页面尚未登录")
            return null
        }
        // 登录态可能只在 localStorage 里（SSO 页把 uaa-token 写进 ls 而不是 cookie）
        val fromCookie = CookieCredential.cookieValue(cookie, "uaa-token")
        var token = fromCookie.ifEmpty {
            runCatching {
                Regex("(?:^|\\n)ls:uaa-token=([^\\n\\s]+)")
                    .find(captured.storage)?.groupValues?.getOrNull(1).orEmpty()
            }.getOrDefault("")
        }
        if (token.isEmpty()) {
            // cookie 里没有具名 token 时，挑长值逐个验真（sso 域下发的会话名不固定）
            var tried = 0
            for (cand in candidateTokens(cookie)) {
                if (tried >= 3) break
                tried++
                if (fetchUserInfo(cand, cookie) != null) {
                    token = cand
                    break
                }
            }
        }
        if (token.isEmpty()) return null
        return buildCookieAccount(token, "uaa-token=$token", nickname)
    }

    /** cookie 里形似凭据的长值，交给接口验真后再用。 */
    private fun candidateTokens(cookie: String): List<String> =
        cookie.split(";")
            .map { it.trim() }
            .filter { it.contains('=') }
            .map { it.substringAfter('=').trim() }
            .filter { v ->
                v.length in 20..4096 &&
                    Regex("^[A-Za-z0-9._~+/=%-]+$").matches(v)
            }
            .distinct()

    /** uaa-token → 账号：查用户信息补昵称与手机号，查不到用兜底名。 */
    private suspend fun buildCookieAccount(
        token: String,
        cookie: String,
        nickname: String,
    ): Account {
        val uid = "intern-" + sha256Hex(token).take(12)
        val user = runCatching { fetchUserInfo(token, cookie) }.getOrNull()
        val name = user?.first ?: nickname.ifEmpty { "书生·端砚 " + uid.takeLast(6) }
        val phone = user?.second.orEmpty()
        return Account(
            uid = uid,
            provider = id,
            nickname = name,
            accessToken = token,
            refreshToken = cookie,
            expiresAtMs = com.ribbon.gateway.core.TimeSource.millis() + COOKIE_TTL_MS,
            issuedAtMs = com.ribbon.gateway.core.TimeSource.millis(),
            label = phone,
            extra = JSONObject().put("login_via", "cookie").put("cred_kind", "uaa_token"),
        )
    }

    /**
     * 粘贴 API Key → 账号。
     *
     * Key 的有效性用网关的模型列表验证；拿不到列表返回 null。
     * Key 明文只在这里用一次，落盘前只留哈希与后四位。
     */
    suspend fun loginFromApiKey(raw: String, nickname: String): Account? {
        val key = raw.trim()
        if (key.isEmpty()) return null
        val models = runCatching { probeApiKey(key) }.getOrNull() ?: return null
        if (models.isEmpty()) return null
        val uid = "intern-" + sha256Hex(key).take(12)
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { "端砚 Key " + key.takeLast(4) },
            accessToken = key,
            refreshToken = "",
            // API Key 不过期，有效期由平台侧控制
            expiresAtMs = 0L,
            issuedAtMs = com.ribbon.gateway.core.TimeSource.millis(),
            knownModels = models,
            label = "…" + key.takeLast(4),
            extra = JSONObject().put("login_via", "api_key").put("cred_kind", "api_key"),
        )
    }

    /** 用 API Key 拉一次模型列表，顺带验证 key 是否有效。 */
    private suspend fun probeApiKey(key: String): List<String> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(API_GATEWAY + EP_MODELS)
            .headers(
                mapOf(
                    "Authorization" to "Bearer $key",
                    "Accept" to "application/json",
                ).toHeaders()
            )
            .get()
            .build()
        val resp = Http.client.newCall(req).executeCancellable()
        val text = resp.readTextCancellable()
        resp.close()
        if (!resp.isSuccessful) return@withContext emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
        val arr = root.optJSONArray("data") ?: return@withContext emptyList()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id") }
            .filter { it.isNotEmpty() }
    }

    /** 查用户信息，返回 (昵称, 手机号)。查不到返回 null。 */
    private suspend fun fetchUserInfo(token: String, cookie: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(USER_API + EP_USER_INFO)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            runCatching {
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                resp.close()
                if (!resp.isSuccessful) return@runCatching null
                val root = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching null
                val data = root.optJSONObject("data") ?: return@runCatching null
                val nickname = data.optString("nickname")
                    .ifEmpty { data.optString("name") }
                    .ifEmpty { data.optString("username") }
                val phone = data.optString("phone").ifEmpty { data.optString("mobile") }
                if (nickname.isEmpty() && phone.isEmpty()) null else nickname to phone
            }.getOrNull()
        }

    private fun sha256Hex(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { b ->
                val v = b.toInt() and 0xFF
                "0123456789abcdef"[v ushr 4].toString() + "0123456789abcdef"[v and 0x0F]
            }

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            // 短信号走会话服务：先建会话，再按会话协议发消息
            if (!isApiKey(account)) return@withContext orbitChat(account, body)
            val url = apiBaseOf(account) + EP_CHAT
            val req = body.optString("model")
            val payload = JSONObject(body.toString())
            // 平台只认自己的模型 id；带后缀的路由名去掉
            if (req.contains("__")) payload.put("model", req.substringBefore("__"))
            if (!payload.has("stream")) payload.put("stream", true)
            val raw = payload.toString().toByteArray(Charsets.UTF_8)
            val request = Request.Builder()
                .url(url)
                .headers(headersOf(account, "text/event-stream, application/json").toHeaders())
                .post(raw.toRequestBody(JSON_TYPE))
                .build()
            val resp = try {
                Http.chatClient.newCall(request).executeCancellable()
            } catch (e: Exception) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
            if (!resp.isSuccessful) {
                val text = resp.readTextCancellable()
                val code = resp.code
                report(account.uid, "HTTP $code")
                return@withContext ChatResult.Failed(
                    code = code,
                    kind = ErrorClassifier.classify(code, text),
                    message = errorMessage(code, text),
                    raw = text,
                    retryAfter = resp.header("Retry-After"),
                )
            }
            val contentType = resp.header("Content-Type").orEmpty()
            if (!contentType.contains("event-stream", ignoreCase = true) &&
                !contentType.contains("json", ignoreCase = true)) {
                resp.close()
                return@withContext ChatResult.Failed(
                    code = 502, kind = ErrorKind.Unknown,
                    message = "上游返回了非流式内容（$contentType）")
            }
            ChatResult.Streaming(
                stream = resp.body!!.byteStream(),
                contentType = contentType,
                headers = resp.headers.toMap(),
            )
        }

    /**
     * 会话服务对话：建会话 → 发消息 → 把回答帧转成 OpenAI chunk。
     *
     * 每次对话新建一个会话，服务端按 chat_id 串联上下文。
     */
    private suspend fun orbitChat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val chatId = newOrbitChat(account)
                ?: return@withContext ChatResult.Failed(
                    code = 502, kind = ErrorKind.Unknown, message = "新建会话失败")
            val model = body.optString("model").ifEmpty { "Default" }
            val query = lastUserText(body)
            if (query.isEmpty()) {
                return@withContext ChatResult.Failed(
                    code = 400, kind = ErrorKind.ParamError, message = "没有可发送的内容")
            }
            val payload = JSONObject()
                .put("query", query)
                .put("chat_id", chatId)
                .put("thinking_mode", false)
                .put("planning_mode", false)
                .put("model", model)
            val request = Request.Builder()
                .url(ORBIT_API + "/chat")
                .headers(headersOf(account, "text/event-stream, application/json").toHeaders())
                .post(payload.toString().toByteArray(Charsets.UTF_8).toRequestBody(JSON_TYPE))
                .build()
            val resp = try {
                Http.chatClient.newCall(request).executeCancellable()
            } catch (e: Exception) {
                return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
            if (!resp.isSuccessful) {
                val text = resp.readTextCancellable()
                val code = resp.code
                report(account.uid, "HTTP $code")
                return@withContext ChatResult.Failed(
                    code = code,
                    kind = ErrorClassifier.classify(code, text),
                    message = errorMessage(code, text),
                    raw = text,
                )
            }
            val stream = resp.body?.byteStream()
                ?: return@withContext ChatResult.Failed(
                    code = 502, kind = ErrorKind.Unknown, message = "上游返回空响应体")
            ChatResult.Streaming(
                stream = OrbitSseToOpenAi(
                    com.ribbon.gateway.net.SseParser().parse(stream).iterator(), model, source = stream),
                contentType = "text/event-stream",
                headers = resp.headers.toMap(),
            )
        }

    /** 新建会话，返回会话 id。 */
    private suspend fun newOrbitChat(account: Account): Long? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(ORBIT_API + "/chat/new")
                .headers(headersOf(account).toHeaders())
                .post("{}".toByteArray(Charsets.UTF_8).toRequestBody(JSON_TYPE))
                .build()
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            resp.close()
            if (!resp.isSuccessful) return@runCatching null
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching null
            root.optJSONObject("data")?.optLong("id")?.takeIf { it > 0 }
        }.getOrNull()
    }

    /** 取 OpenAI 请求体里最后一条用户消息。 */
    private fun lastUserText(body: JSONObject): String {
        val msgs = body.optJSONArray("messages") ?: return body.optString("query")
        for (i in msgs.length() - 1 downTo 0) {
            val m = msgs.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            val content = m.opt("content")
            when (content) {
                is String -> if (content.isNotEmpty()) return content
                is JSONArray -> {
                    val sb = StringBuilder()
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j) ?: continue
                        if (part.optString("type") == "text") sb.append(part.optString("text"))
                    }
                    if (sb.isNotEmpty()) return sb.toString()
                }
            }
        }
        return body.optString("query")
    }

    /** 上游错误转成人话。 */
    private fun errorMessage(code: Int, text: String): String {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val msg = o?.optString("msg")?.ifEmpty { o?.optString("message") }.orEmpty()
        val err = o?.optJSONObject("error")?.optString("message").orEmpty()
        val biz = o?.optString("msgCode").orEmpty()
        val detail = msg.ifEmpty { err }
        return when {
            code == 401 -> "登录态已失效，请重新登录（$biz）"
            code == 403 -> "无权访问该模型（$biz）"
            code == 429 -> "请求过于频繁或额度不足（$biz）"
            detail.isNotEmpty() -> "HTTP $code：$detail"
            else -> "HTTP $code"
        }
    }

    private fun report(uid: String, msg: String) {
        ChannelErrors.reportFor(id, uid, ChannelErrors.CHAT, msg)
    }

    // ── 模型列表 ──────────────────────────────────────────────────────

    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        // 短信号走会话服务，那边的模型名带中文前缀，和公开目录不是一套
        if (!isApiKey(account)) {
            val orbit = fetchOrbitModels(account)
            if (orbit.isNotEmpty()) return@withContext orbit
        }
        val ids = fetchPublicModels()
        if (ids.isEmpty()) return@withContext emptyList()
        // 公开列表带能力元数据，一并写进模型目录
        val meta = fetchPublicModelMeta()
        if (meta.isNotEmpty()) {
            com.ribbon.gateway.data.ModelCatalog.put(
                com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
        }
        ids
    }

    /** 会话服务的模型列表（uuu-token 身份可见）。 */
    private suspend fun fetchOrbitModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(ORBIT_API + "/models")
                .headers(headersOf(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            resp.close()
            if (!resp.isSuccessful) return@runCatching emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching emptyList()
            val arr = root.optJSONObject("data")?.optJSONArray("models")
                ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name") }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    /** 公开模型目录：无需登录。 */
    private suspend fun fetchPublicModels(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$EP_PUBLIC_MODELS?page=1&page_size=100")
                .header("Accept", "application/json")
                .get()
                .build()
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            resp.close()
            if (!resp.isSuccessful) return@runCatching emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching emptyList()
            val data = root.optJSONObject("data") ?: return@runCatching emptyList()
            val arr = data.optJSONArray("models") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id") }
                .filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    /** 公开模型目录的元数据：视觉 / 工具 / 上下文长度。 */
    private suspend fun fetchPublicModelMeta(): List<JSONObject> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("$EP_PUBLIC_MODELS?page=1&page_size=100")
                .header("Accept", "application/json")
                .get()
                .build()
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            resp.close()
            if (!resp.isSuccessful) return@runCatching emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@runCatching emptyList()
            val arr = root.optJSONObject("data")?.optJSONArray("models") ?: return@runCatching emptyList()
            val out = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val mid = m.optString("id")
                if (mid.isEmpty()) continue
                val o = JSONObject().put("id", mid)
                    .put("name", m.optString("display_name").ifEmpty { mid })
                val inputTypes = m.optJSONArray("input_types")
                val supportsImages = inputTypes != null &&
                    (0 until inputTypes.length()).any { inputTypes.optString(it) == "image" }
                if (supportsImages) o.put("supports_images", true)
                val caps = m.optJSONArray("capabilities")
                val capTexts = if (caps == null) emptyList() else
                    (0 until caps.length()).map { caps.optString(it) }
                if (capTexts.any { it.contains("工具调用") || it.contains("Tool calling") }) {
                    o.put("supports_tools", true)
                }
                if (capTexts.any { it.contains("深度思考") || it.contains("思考") }) {
                    o.put("supports_reasoning", true)
                }
                m.optInt("context_length", 0).takeIf { it > 0 }
                    ?.let { o.put("max_input_tokens", it) }
                out.add(o)
            }
            out
        }.getOrDefault(emptyList())
    }

    // ── 额度 ──────────────────────────────────────────────────────────

    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        // API Key 调不到积分接口，上游也没有按 key 查余额的端点
        if (isApiKey(account)) return@withContext null
        val balance = getJson(account, EP_BALANCE) ?: return@withContext null
        val data = balance.optJSONObject("data") ?: return@withContext null
        // 余额字段是 available_credits；取不到判失败，不回落到 0
        val total = data.optDouble("available_credits", Double.NaN)
        if (total.isNaN()) return@withContext null
        Credits(
            total = total,
            unit = "墨点",
            packages = fetchPackages(account),
        )
    }

    // ── 新人免费额度 ──────────────────────────────────────────────────

    /** 新人免费额度的状态。 */
    data class FreeGrant(
        /** 是否已领过。 */
        val received: Boolean,
        /** 领到的是哪个套餐。 */
        val packageId: String = "",
        /** 领取时间（毫秒）。0 = 未知。 */
        val receivedAtMs: Long = 0L,
    ) {
        /** 还能直接领。 */
        val claimable: Boolean get() = !received
    }

    /** 查新人免费额度状态；查不到返回 null。 */
    suspend fun freeGrantStatus(account: Account): FreeGrant? = withContext(Dispatchers.IO) {
        if (isApiKey(account)) return@withContext null
        val root = getJson(account, EP_FREE_GRANT_STATUS) ?: return@withContext null
        // 状态接口只认 code == 0
        if (root.optInt("code", -1) != 0) return@withContext null
        val data = root.optJSONObject("data") ?: return@withContext null
        FreeGrant(
            received = data.optBoolean("has_received", false),
            packageId = data.optString("pkg_id"),
            receivedAtMs = parseGrantTime(data.optString("received_at")),
        )
    }

    /** 领取时间在响应里是 "yyyy-MM-dd HH:mm:ss" 文本，解析不出按 0（未知）。 */
    private fun parseGrantTime(raw: String): Long {
        if (raw.isEmpty()) return 0L
        return runCatching {
            java.time.LocalDateTime
                .parse(raw.trim().replace(' ', 'T'))
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrDefault(0L)
    }

    /**
     * 领取新人免费额度。一次性、幂等：领过的号上游返回已领。
     * @return (是否成功, 提示文案)
     */
    suspend fun claimFreeGrant(account: Account): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isApiKey(account)) {
            return@withContext false to "API Key 模式领不了额度，请用网页登录的账号"
        }
        val root = runCatching { postJson(account, EP_FREE_GRANT) }.getOrNull()
            ?: return@withContext false to "领取失败：网络异常"
        if (root.optInt("code", -1) != 0) {
            val msg = root.optString("msg").ifEmpty { "领取失败" }
            return@withContext false to msg
        }
        val data = root.optJSONObject("data")
        val received = data?.optBoolean("has_received", false) ?: false
        val pkg = data?.optString("pkg_id").orEmpty()
        // grant_check 非空表示上游还要过验证，passed=false 就是没通过
        val check = data?.optJSONObject("grant_check")
        val passed = check?.optBoolean("passed", true) ?: true
        when {
            received -> true to ("领取成功" + if (pkg.isNotEmpty()) "，套餐 $pkg" else "")
            !passed -> false to ("领取未通过验证：" + check?.optString("reason").orEmpty().ifEmpty { "原因未知" })
            else -> false to "领取未生效，请稍后重试"
        }
    }

    /** 墨点套餐明细。 */
    private suspend fun fetchPackages(account: Account): List<CreditPackage> = withContext(Dispatchers.IO) {
        val root = getJson(account, "$EP_PACKAGES?page=1&page_size=50") ?: return@withContext emptyList()
        val arr = root.optJSONObject("data")?.optJSONArray("items")
            ?: root.optJSONObject("data")?.optJSONArray("packages")
            ?: return@withContext emptyList()
        val out = mutableListOf<CreditPackage>()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val name = p.optString("pkg_name").ifEmpty { p.optString("name") }
            if (name.isEmpty()) continue
            val remaining = p.optDouble("remaining_credits", Double.NaN)
            val total = p.optDouble("total_credits", Double.NaN)
            if (remaining.isNaN() && total.isNaN()) continue
            val rem = if (remaining.isNaN()) 0.0 else remaining
            val tot = if (total.isNaN()) rem else total
            out.add(CreditPackage(
                name = name,
                remaining = rem,
                total = tot,
                used = (tot - rem).coerceAtLeast(0.0),
                unit = "墨点",
            ))
        }
        out
    }

    // ── 通用请求 ──────────────────────────────────────────────────────

    /** 带凭据的 GET，返回解析后的 JSON。失败返回 null。 */
    private suspend fun getJson(account: Account, path: String): JSONObject? =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(USER_API + path)
                    .headers(headersOf(account).toHeaders())
                    .get()
                    .build()
                val resp = Http.client.newCall(req).executeCancellable()
                val text = resp.readTextCancellable()
                resp.close()
                if (!resp.isSuccessful) return@runCatching null
                runCatching { JSONObject(text) }.getOrNull()
            }.getOrNull()
        }

    /** 带凭据的 POST（空体），返回解析后的 JSON。 */
    private suspend fun postJson(account: Account, path: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(USER_API + path)
                .headers(headersOf(account).toHeaders())
                .post("{}".toRequestBody(JSON_TYPE))
                .build()
            val resp = Http.client.newCall(req).executeCancellable()
            val text = resp.readTextCancellable()
            resp.close()
            if (!resp.isSuccessful) return@withContext null
            runCatching { JSONObject(text) }.getOrNull()
        }

    /**
     * 续期：平台会话靠重新网页登录续，凭据本身不换票。
     */
    override suspend fun refresh(account: Account): Account? = null

    /**
     * 会话服务的 SSE 转 OpenAI chunk。
     *
     * 上游每帧带 answer 字段；message_end 之后收尾。
     */
    private class OrbitSseToOpenAi(
        private val events: Iterator<com.ribbon.gateway.net.SseParser.Event>,
        private val model: String,
        private val source: java.io.InputStream,
    ) : java.io.InputStream() {

        private val id = "chatcmpl-intern-" + com.ribbon.gateway.core.TimeSource.millis()
        private val created = com.ribbon.gateway.core.TimeSource.millis() / 1000
        private var buf = ByteArray(0)
        private var pos = 0
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun close() {
            finished = true
            runCatching { source.close() }
            super.close()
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
                val text = transform(events.next()) ?: continue
                return text.toByteArray(Charsets.UTF_8)
            }
            if (!finished) {
                finished = true
                return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun chunk(delta: JSONObject, finish: String?): String {
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", finish ?: JSONObject.NULL)))
            return "data: $o\n\n"
        }

        private fun transform(e: com.ribbon.gateway.net.SseParser.Event): String? {
            val obj = runCatching { JSONObject(e.data) }.getOrNull() ?: return null
            return when (obj.optString("event")) {
                "message" -> {
                    val answer = obj.optString("answer")
                    if (answer.isEmpty()) null
                    else chunk(JSONObject().put("content", answer), null)
                }
                "message_end" -> chunk(JSONObject(), "stop")
                "error" -> {
                    val msg = obj.optString("msg").ifEmpty { "上游会话错误" }
                    chunk(JSONObject().put("content", "错误：$msg"), "stop")
                }
                else -> null
            }
        }
    }
}
