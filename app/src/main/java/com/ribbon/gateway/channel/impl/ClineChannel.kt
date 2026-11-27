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
import com.ribbon.gateway.channel.CreditPackage

/**
 * Cline。
 *
 * ## 端点（对照 pack.js cline.ts）
 * - 对话：`POST https://api.cline.bot/api/v1/chat/completions`
 * - 模型列表：`GET /api/v1/models`
 *
 * ## 关键约束
 * 1. **Bearer + tokenPrefix**：token 可能不带前缀，需要补
 * 2. **Accept: application/json**（不是 event-stream）
 * 3. **免费模型**：`:free` 后缀 / `cline-free/` 前缀
 */
object ClineChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        // 续期：**未实现**。
        // 这里原本有一段 supported = true 的占位声明（lifespanMs 与其他
        // 12 个渠道一模一样，是复制粘贴留下的），但渠道类里没有
        // override refresh。声明支持却不实现会让续期调度器为它排队、
        // 每轮到点就失败一次，白占定时器槽位且日志里看不出原因。
        // 真要做时：先拿到官方续期端点与实测响应，再一起改这两处。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
    )

    override val id = "cline"
    override val displayName = "Cline"
    override val region = Channel.Region.INTL
    override val vendor = "Cline Bot"
    override val brandColor = 0xFF22C55E
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://api.cline.bot")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/v1/chat/completions")

    private val EP_BALANCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/v1/users/{accountId}/balance")
    private const val TOKEN_PREFIX = "cline_"

    private fun authValue(token: String): String =
        if (token.startsWith(TOKEN_PREFIX)) token else "$TOKEN_PREFIX$token"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${authValue(account.accessToken)}",
        "Accept" to "application/json",
        "Content-Type" to "application/json",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(headers(account).toHeaders())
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
                RLog.e("Cline", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 账户余额（USD）。
     *
     * 端点：GET https://api.cline.bot/api/v1/users/me/balance
     * 响应：`{"success":true,"data":{"balance":<原始值>}}`
     * 余额要除以 [BALANCE_SCALE] 才是美元金额。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val userId = account.extra.optString("account_id")
        if (userId.isEmpty()) return@withContext null
        // 路径里带的是**账号 id**，不是 `me`：pack.js 是
        // `${apiBase}/api/v1/users/${encodeURIComponent(userId)}/balance`。
        val url = BASE + EP_BALANCE.replace(
            "{accountId}",
            java.net.URLEncoder.encode(userId.trim(), "UTF-8"),
        )
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optBoolean("success", true).not() && o.optString("error").isNotEmpty()) {
                return@withContext null
            }
            val data = o.optJSONObject("data") ?: return@withContext null
            val raw = data.optDouble("balance", -1.0)
            if (raw < 0) return@withContext null
            val total = Math.round(raw / BALANCE_SCALE * 100) / 100.0
            Credits(
                total = total,
                unit = "USD",
                packages = listOf(
                    CreditPackage(
                        name = "Cline 账户余额",
                        remaining = total,
                        total = total,
                        used = 0.0,
                        unit = "USD",
                    )
                ),
            )
        } catch (e: Exception) {
            RLog.e("Cline", "查询余额失败", e)
            null
        }
    }

    /**
     * Cline 没有每日签到接口。
     *
     * 它是纯按量计费（USD 余额），没有积分活动。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /**
     * 上游余额的缩放因子。对照 pack.js 的 `CLINE_BALANCE_SCALE = 1e5`
     * （cline-credits.ts：`rawBalance / CLINE_BALANCE_SCALE`）。
     *
     * ⚠️ 不是 1：上游返回的是**十万分之一美元**的整数计数，
     * 除以 1e5 才是 USD。写成 1 会让 $12.34 显示成 $1,234,000。
     */
    const val BALANCE_SCALE = 1e5
}
