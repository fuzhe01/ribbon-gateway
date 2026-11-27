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
import com.ribbon.gateway.channel.RefreshCapability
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
 * MiniMax（MiniMax）。
 *
 * ## 端点
 * - 对话：`POST https://api.minimaxi.com/v1/chat/completions`
 *
 * ## 关键约束
 * 1. **Bearer 鉴权**
 * 2. **JWT 过期时间**：从 access_token 的 payload.exp 读
 * 3. **流式响应**：text/event-stream
 */
object MiniMaxChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "minimax"
    override val displayName = "MiniMax"
    override val vendor = "MiniMax"
    override val brandColor = 0xFFFF6B00
    override val loginKind = Channel.LoginKind.BROWSER

    // 对照 pack.js MINIMAX.apiHost
    private const val BASE = "https://agent.minimax.cn"
    // 对话走 /mavis/api/v1/llm/v1/messages（不是 /v1/chat/completions）
    private const val EP_CHAT = "/mavis/api/v1/llm/v1/messages"
    private const val EP_SIGNIN_STATUS = "/minimax-cloud/api/v1/signin/status"
    private const val EP_SIGNIN_CLAIM = "/minimax-cloud/api/v1/signin/claim"
    private const val EP_CREDIT_DETAILS = "/minimax-cloud/api/v1/credit/details"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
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
                RLog.e("MiniMax", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 积分余额。
     *
     * 端点：GET /minimax-cloud/api/v1/credit/details
     * 响应包在 data 字段里（unwrapEnvelopeData）。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_CREDIT_DETAILS"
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
            val data = o.optJSONObject("data") ?: o
            val total = data.optDouble("total_credits", 0.0)
                .ifZero { data.optDouble("totalCredits", 0.0) }
                .ifZero { data.optDouble("balance", 0.0) }
            if (total == 0.0) return@withContext null
            Credits(total = total, unit = "credit")
        } catch (e: Exception) {
            RLog.e("MiniMax", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 端点：
     * - GET /minimax-cloud/api/v1/signin/status（带时区参数）
     * - POST /minimax-cloud/api/v1/signin/claim
     *
     * 响应关键字段：claim_result（1=已领取 / 2=领取成功）、points（本次获得）
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            // ① 查签到状态
            val statusUrl = "$BASE$EP_SIGNIN_STATUS?timezone=${timezoneId()}"
            val statusReq = Request.Builder()
                .url(statusUrl)
                .headers(headers(account).toHeaders())
                .get()
                .build()
            val statusResp = Http.client.newCall(statusReq).execute()
            val statusText = statusResp.body?.string().orEmpty()
            val statusCode = statusResp.code
            statusResp.close()
            if (statusCode !in 200..299) {
                return@withContext CheckinResult.Failed("查状态失败 HTTP $statusCode")
            }
            val statusO = runCatching { JSONObject(statusText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val statusData = statusO.optJSONObject("data") ?: statusO

            // 已签到的判据：status 字段或 claimable
            if (!statusData.optBoolean("claimable", true)) {
                return@withContext CheckinResult.AlreadyClaimed
            }

            // ② 领取
            val claimUrl = "$BASE$EP_SIGNIN_CLAIM?timezone=${timezoneId()}"
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(headers(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode")
            }
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val claimData = claimO.optJSONObject("data") ?: claimO

            when (claimData.optInt("claim_result", -1)) {
                1 -> CheckinResult.AlreadyClaimed
                2 -> CheckinResult.Claimed(
                    credit = claimData.optDouble("points", 0.0),
                    unit = "point",
                )
                else -> CheckinResult.Failed("签到响应缺少有效的 claim_result")
            }
        } catch (e: Exception) {
            RLog.e("MiniMax", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** 本地时区 ID（MiniMax 签到接口要带时区，否则按 UTC 算日期）。 */
    private fun timezoneId(): String = java.util.TimeZone.getDefault().id
}
