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

/**
 * Gemini Code Assist。
 *
 * ## 端点（对照 pack.js gemini.ts）
 * - 对话：`POST https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse`
 * - 配额：`GET /v1internal:retrieveUserQuotaSummary`
 * - 加载：`POST /v1internal:loadCodeAssist`
 *
 * ## 关键约束
 * 1. **身份头**：User-Agent=antigravity/4.3.0, x-client-name=antigravity, x-machine-id=cmdc-pak
 * 2. **SSE 流**：alt=sse
 * 3. **凭据是 JSON**：access_token / refresh_token / expires_in 等
 * 4. **会话 ID**：由 project + lane + firstUserText 哈希派生
 */
object GeminiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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
        stickySession = true,
    )

    override val id = "gemini"
    override val displayName = "Gemini Code Assist"
    override val region = Channel.Region.INTL
    override val vendor = "Google"
    override val brandColor = 0xFF4285F4
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "gemini-3-pro"

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://daily-cloudcode-pa.googleapis.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/v1internal:streamGenerateContent?alt=sse")

    private val EP_QUOTA: String
        get() = ChannelTuning.str(id, "epQuota", "/v1internal:retrieveUserQuotaSummary")

    /**
     * 配额查询域名。
     *
     * **与对话不同**：对话走 daily-cloudcode-pa.googleapis.com，
     * 配额走 daily-cloudcode-pa.sandbox.googleapis.com。
     * 混用会 404，所以走 authHost 键各改各的。
     */
    private val QUOTA_BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST,
            "https://daily-cloudcode-pa.sandbox.googleapis.com")
    private const val PROJECT = "aicode-consumers"

    /** 身份头：对照 pack.js GEMINI_IDENTITY_HEADERS。 */
    private fun identityHeaders(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "User-Agent" to "antigravity/4.3.0 (cmdc-pak)",
        "x-client-name" to "antigravity",
        "x-client-version" to "4.3.0",
        "x-machine-id" to "cmdc-pak",
        "x-vscode-sessionid" to "proxy",
        "Authorization" to "Bearer ${account.accessToken}",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(identityHeaders(account).toHeaders())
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
                RLog.e("Gemini", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 配额查询。
     *
     * 端点：POST https://daily-cloudcode-pa.sandbox.googleapis.com/v1internal:retrieveUserQuotaSummary
     *
     * 关键点（对照 pack.js requestQuotaSummary）：
     * - **必须带 project**：空对象 `{}` 对第二个账号会 403
     * - 身份头与推理请求完全一致（5 个伪装头）
     * - 响应按 bucket 分组：gemini-5h（5 小时窗口）/ gemini-weekly（周窗口）
     * - 每个窗口的 remainingFraction 是 0..1 的小数，转成百分比
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = QUOTA_BASE + EP_QUOTA
        val project = account.extra.optString("project").ifEmpty { PROJECT }
        val body = JSONObject().put("project", project).toString()

        try {
            val req = Request.Builder()
                .url(url)
                .headers(identityHeaders(account).toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("Gemini", "配额查询失败 HTTP $code")
                return@withContext null
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            val windows = parseQuotaWindows(o)
            val packages = mutableListOf<CreditPackage>()
            windows.fiveHour?.let { packages.add(it) }
            windows.weekly?.let { packages.add(it) }
            if (packages.isEmpty()) return@withContext null
            // 总配额 = 各窗口剩余百分比的平均值
            val total = packages.sumOf { it.remaining } / packages.size
            Credits(
                total = Math.round(total * 100) / 100.0,
                unit = "%",
                packages = packages,
            )
        } catch (e: Exception) {
            RLog.e("Gemini", "配额查询失败", e)
            null
        }
    }

    /** 解析配额窗口。 */
    private fun parseQuotaWindows(o: JSONObject): QuotaWindows {
        var fiveHour: CreditPackage? = null
        var weekly: CreditPackage? = null
        val groups = o.optJSONArray("groups") ?: return QuotaWindows(null, null)
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            val buckets = group.optJSONArray("buckets") ?: continue
            for (j in 0 until buckets.length()) {
                val bucket = buckets.optJSONObject(j) ?: continue
                val bucketId = bucket.optString("bucketId")
                val fraction = bucket.optDouble("remainingFraction", -1.0)
                if (bucketId.isEmpty() || fraction < 0) continue
                val remaining = (Math.min(fraction, 1.0) * 100).let { Math.round(it * 100) / 100.0 }
                val pkg = CreditPackage(
                    name = when (bucketId) {
                        BUCKET_FIVE_HOUR -> "5 小时窗口"
                        BUCKET_WEEKLY -> "周窗口"
                        else -> bucketId
                    },
                    remaining = remaining,
                    total = 100.0,
                    used = 100.0 - remaining,
                    unit = "%",
                )
                when (bucketId) {
                    BUCKET_FIVE_HOUR -> if (fiveHour == null) fiveHour = pkg
                    BUCKET_WEEKLY -> if (weekly == null) weekly = pkg
                }
            }
        }
        return QuotaWindows(fiveHour, weekly)
    }

    private data class QuotaWindows(val fiveHour: CreditPackage?, val weekly: CreditPackage?)

    /**
     * Gemini 没有每日签到接口。
     *
     * 它的额度是 5 小时窗口 + 周窗口的滚动配额，由服务端自动重置，
     * 不需要手动领取。返回 null 表示「该渠道无签到」。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null

    const val BUCKET_FIVE_HOUR = "gemini-5h"
    const val BUCKET_WEEKLY = "gemini-weekly"
}
