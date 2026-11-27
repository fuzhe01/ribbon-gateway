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
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.CookieCredential
import com.ribbon.gateway.channel.auth.CookieLoginChannel
import com.ribbon.gateway.core.RLog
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

/**
 * 豆包 · 字节跳动。真源：reference/xdpool/doubao-auth.ts、doubao-quota.ts、doubao-automation.ts。
 *
 * - 登录：浏览器登录后取 cookie，四个必需 cookie 齐了才算成功
 * - 鉴权：Cookie 头，不用 Bearer
 * - 额度：POST product_line=membership，读 window_limit_section / incentive_quota_section
 * - 签到：上游无可用端点（710010702），只有活动任务领取
 */
object DoubaoChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        // 每日签到端点不可用；可领的是活动任务
        checkin = CheckinCapability(daily = false, repeatable = false, claimableTasks = true),
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        stickySession = false,
        creditUnit = "额度",
    )

    override val id = "doubao"
    override val displayName = "豆包"
    override val vendor = "字节跳动"
    override val brandColor = 0xFF325AB4
    override val loginKind = Channel.LoginKind.COOKIE
    override val region = Channel.Region.CN

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://www.doubao.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    /** 额度路径。常量在缺失的 doubao-upstream.ts 里，留调参覆盖。 */
    private val EP_QUOTA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "")

    /** 桌面客户端版本号，拼进 UA 尾部。 */
    private val VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "2.31.4")

    /** 客户端 UA，必须以 SamanthaDoubao/版本 结尾。 */
    private val UA: String
        get() = ChannelTuning.str(
            id, ChannelTuning.K_UA,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36 SamanthaDoubao/$VERSION",
        )

    /** 登录态必需的四个 cookie（doubao-auth.ts REQUIRED）。 */
    private val REQUIRED_COOKIES = listOf("sessionid", "sessionid_ss", "sid_tt", "uid_tt")

    /** 请求头（doubao-auth.ts buildHeaders）。Referer 必须是 chrome://，UA 尾部带 SamanthaDoubao。 */
    private fun buildHeaders(cookie: String, extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf(
            "User-Agent" to UA,
            "Referer" to "chrome://doubao-chat/",
            "accept" to "*/*",
            "accept-language" to "zh-CN,zh;q=0.9",
            "sec-ch-ua" to "\"Chromium\";v=\"147\", \"Not.A/Brand\";v=\"8\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\"",
            "sec-fetch-dest" to "empty",
            "sec-fetch-mode" to "cors",
            "sec-fetch-site" to "same-origin",
            "agw-js-conv" to "str",
            "cookie" to cookie,
        ) + extra

    /** 账号里的整串 cookie。 */
    private fun cookieOf(account: Account): String =
        account.accessToken.ifEmpty { account.refreshToken }

    /** sessionUsable：sessionid 非空即可发请求。 */
    private fun sessionUsable(cookie: String): Boolean =
        CookieCredential.cookieValue(cookie, "sessionid").isNotEmpty()

    /** 捕获体 → name/value 表，同名先出现的优先。 */
    private fun pickPairs(raw: String): LinkedHashMap<String, String> {
        val pairs = LinkedHashMap<String, String>()
        for (kv in raw.split(";")) {
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) continue
            val name = t.substring(0, i).trim()
            val value = t.substring(i + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (!pairs.containsKey(name)) pairs[name] = value
        }
        return pairs
    }

    /** 拼 Cookie 头。 */
    private fun cookieHeader(pairs: Map<String, String>): String =
        pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }

    /** 缺哪些必需 cookie。 */
    private fun missingCookies(pairs: Map<String, String>): List<String> =
        REQUIRED_COOKIES.filter { pairs[it].isNullOrEmpty() }

    /** 稳定 uid：按 sessionid 取哈希。 */
    private fun uidOf(sessionId: String): String {
        val hex = MessageDigest.getInstance("SHA-256")
            .digest(sessionId.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }
        return "$id-$hex"
    }

    /** 网页登录捕获体 → 账号。四个必需 cookie 缺一即失败。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? {
        val captured = CookieCredential.split(raw)
        if (captured.cookie.isEmpty()) return null
        val pairs = pickPairs(captured.cookie)
        val missing = missingCookies(pairs)
        if (missing.isNotEmpty()) {
            RLog.w("Doubao", "登录态不完整，缺 cookie：" + missing.joinToString(", "))
            return null
        }
        val header = cookieHeader(pairs)
        val sessionId = pairs["sessionid"].orEmpty()
        val uid = uidOf(sessionId)
        return Account(
            uid = uid,
            provider = id,
            nickname = nickname.ifEmpty { displayName + " " + uid.takeLast(6) },
            accessToken = header,
            refreshToken = header,
            extra = JSONObject()
                .put("login_via", "cookie")
                .put("ua", UA)
                .put("client_version", VERSION)
                .put("ms_token", pairs["msToken"].orEmpty()),
        )
    }

    /** 额度查询 URL：带 msToken 时补到 query。 */
    private fun quotaUrl(cookie: String): String {
        val url = BASE + EP_QUOTA
        val token = CookieCredential.cookieValue(cookie, "msToken")
        if (token.isEmpty()) return url
        return url + (if (url.contains('?')) "&" else "?") + "msToken=" + token
    }

    /** 发起对话。 */
    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val cookie = cookieOf(account)
        if (!sessionUsable(cookie)) {
            return ChatResult.Failed(
                code = -1, kind = ErrorKind.AuthInvalid, message = "缺少 sessionid，请重新登录",
            )
        }
        val req = Request.Builder()
            .url(BASE + EP_CHAT)
            .headers(
                buildHeaders(
                    cookie,
                    mapOf("Content-Type" to "application/json", "Accept" to "text/event-stream"),
                ).toHeaders()
            )
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return withContext(Dispatchers.IO) {
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = classify(resp.code, text),
                        message = "HTTP ${resp.code}: ${text.take(200)}",
                        raw = text,
                    )
                }
                val respBody = resp.body
                if (respBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = respBody.byteStream(),
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Doubao", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 业务码分类：指纹被拒会伪装成限流码。 */
    private fun classify(httpCode: Int, text: String): ErrorKind {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val biz = o?.optString("code").orEmpty().ifEmpty { o?.optString("status_code").orEmpty() }
        return when (biz) {
            "710022004" -> ErrorKind.ClientFingerprint
            "710020202" -> ErrorKind.ParamError
            "2035" -> ErrorKind.AuthInvalid
            else -> ErrorClassifier.classify(httpCode, text)
        }
    }

    /** 额度查询（doubao-quota.ts fetchQuota）。路径未配置时不发请求。 */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val cookie = cookieOf(account)
        if (!sessionUsable(cookie)) return@withContext null
        if (EP_QUOTA.isEmpty()) {
            RLog.w("Doubao", "额度路径未配置，跳过查询")
            return@withContext null
        }
        val req = Request.Builder()
            .url(quotaUrl(cookie))
            .headers(buildHeaders(cookie, mapOf("content-type" to "application/json")).toHeaders())
            .post(JSONObject().put("product_line", "membership").toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val data = runCatching { JSONObject(text) }.getOrNull()?.optJSONObject("data")
                ?: return@withContext null
            val packages = mutableListOf<CreditPackage>()
            collectWindows(data.optJSONObject("window_limit_section"), packages)
            collectWindows(data.optJSONObject("incentive_quota_section"), packages)
            if (packages.isEmpty()) return@withContext null
            Credits(total = packages.sumOf { it.remaining }, unit = "额度", packages = packages)
        } catch (e: Exception) {
            RLog.e("Doubao", "查询额度失败", e)
            null
        }
    }

    /** 把一个 section 的窗口收进明细表。 */
    private fun collectWindows(section: JSONObject?, out: MutableList<CreditPackage>) {
        val groups = section?.optJSONArray("window_limit_groups") ?: return
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            val label = group.optString("feature_group_name")
            val limits = group.optJSONArray("window_limits") ?: continue
            for (j in 0 until limits.length()) {
                val w = limits.optJSONObject(j) ?: continue
                windowPackage(w, label)?.let { out.add(it) }
            }
        }
    }

    /** 单个消费窗口 → 额度明细。只认 window_type 1/2/3。 */
    private fun windowPackage(w: JSONObject, label: String): CreditPackage? {
        val type = w.optInt("window_type", 0)
        val name = when (type) {
            1 -> "5 小时额度"
            2 -> "每周额度"
            3 -> "活动赠送额度"
            else -> return null
        }
        val usedAmount = parseAmount(w.opt("used_amount"))
        val totalAmount = parseAmount(w.opt("total_amount"))
        val fromAmounts = if (usedAmount != null && totalAmount != null && totalAmount > 0) {
            (usedAmount / totalAmount * 100).coerceIn(0.0, 100.0)
        } else null
        val usedPercent = if (w.has("used_percent")) {
            w.optDouble("used_percent", 0.0)
        } else fromAmounts ?: 0.0
        val total = totalAmount ?: 100.0
        val used = usedAmount ?: (total * usedPercent / 100.0)
        val remaining = (total - used).coerceAtLeast(0.0)
        return CreditPackage(
            name = label.ifEmpty { name },
            remaining = remaining,
            total = total,
            used = used,
            unit = if (totalAmount != null) "额度" else "%",
        )
    }

    /** 解析 "2,100" 这类格式化数值。 */
    private fun parseAmount(value: Any?): Double? {
        if (value is Number) return value.toDouble().takeIf { it.isFinite() }
        val s = value as? String ?: return null
        val digits = s.filter { it.isDigit() || it == '.' }
        if (digits.isEmpty()) return null
        return digits.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    /** 每日签到：上游对所有账号都回 710010702，没有可用端点。 */
    override suspend fun checkin(account: Account): CheckinResult? = null
}