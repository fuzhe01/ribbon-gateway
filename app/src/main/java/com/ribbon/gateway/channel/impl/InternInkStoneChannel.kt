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
 * 登录拿 uaa-token cookie，同一个凭据覆盖四条链路：
 * 对话 /v1/chat/completions、模型列表 /v1/models、积分 /api/tokenplan/v1/credits/balance、
 * 用量 /api/tokenplan/v1/usage/summary。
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

    override val defaultModel = "deepseek-v4.1-flash-1017"

    /** 业务后端：对话、模型、积分、用量都在这个 host。 */
    private const val API = "https://d.intern-ai.org.cn"

    private const val EP_CHAT = "/v1/chat/completions"

    private const val EP_BALANCE = "/api/tokenplan/v1/credits/balance"

    private const val EP_PACKAGES = "/api/tokenplan/v1/credits/packages"

    private const val EP_USER_INFO = "/api/user-center/v1/users/getUserInfo"

    /** 公开模型列表：无需登录，用于拉模型目录。 */
    private const val EP_PUBLIC_MODELS = "https://d.intern-ai.org.cn/api/tokenplan/v1/public/models"

    /** cookie 寿命。平台会话有效期未公开，按 30 天算。 */
    private const val COOKIE_TTL_MS = 30L * 24L * 60L * 60L * 1000L

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

    // ── 凭据 ──────────────────────────────────────────────────────────

    /** 账号里的会话 cookie（refreshToken 存整串）。 */
    private fun cookieOf(account: Account): String = account.refreshToken.ifEmpty { account.accessToken }

    /** 认证头：Bearer 传 uaa-token。 */
    private fun authHeader(account: Account): String = "Bearer ${account.accessToken}"

    private fun headersOf(account: Account, accept: String = "application/json"): Map<String, String> =
        mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Accept" to accept,
            "Authorization" to authHeader(account),
            "Cookie" to cookieOf(account),
            "Accept-Language" to "zh-CN",
        )

    /** 抓网页登录捕获体 → 账号。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val captured = CookieCredential.split(raw)
        val cookie = captured.cookie
        if (cookie.isEmpty()) return null
        val token = CookieCredential.cookieValue(cookie, "uaa-token")
        if (token.isEmpty()) return null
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
            extra = JSONObject().put("login_via", "cookie"),
        )
    }

    /** 查用户信息，返回 (昵称, 手机号)。查不到返回 null。 */
    private suspend fun fetchUserInfo(token: String, cookie: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(API + EP_USER_INFO)
                .headers(
                    mapOf(
                        "Authorization" to "Bearer $token",
                        "Cookie" to cookie,
                        "Accept" to "application/json",
                    ).toHeaders()
                )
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
            .joinToString("") { "%02x".format(it) }

    // ── 对话 ──────────────────────────────────────────────────────────

    override suspend fun chat(account: Account, body: JSONObject): ChatResult =
        withContext(Dispatchers.IO) {
            val url = API + EP_CHAT
            val req = body.optJSONObject("model")?.optString("model").orEmpty()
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
        val balance = getJson(account, EP_BALANCE) ?: return@withContext null
        val data = balance.optJSONObject("data") ?: return@withContext null
        val total = data.optDouble("balance", Double.NaN)
        val packages = fetchPackages(account)
        Credits(
            total = if (total.isNaN()) -1.0 else total,
            unit = "墨点",
            packages = packages,
        )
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
                    .url(API + path)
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

    /**
     * 续期：平台会话靠重新网页登录续，凭据本身不换票。
     */
    override suspend fun refresh(account: Account): Account? = null
}
