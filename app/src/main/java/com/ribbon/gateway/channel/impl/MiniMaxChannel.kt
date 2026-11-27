package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.core.ifZero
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
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.ChannelTuning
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
    override val displayName = "MiniMax Code"
    override val vendor = "MiniMax"
    override val brandColor = 0xFFFF6B00
    override val loginKind = Channel.LoginKind.BROWSER

    /** agent 服务域名：对话 / 额度 / 签到都在这。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://agent.minimax.cn")

    /** 对话走 /mavis/api/v1/llm/v1/messages（不是 /v1/chat/completions）。 */
    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/mavis/api/v1/llm/v1/messages")

    private val EP_SIGNIN_STATUS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/minimax-cloud/api/v1/signin/status")

    private val EP_SIGNIN_CLAIM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/minimax-cloud/api/v1/signin/claim")

    /**
     * 续期走 account 域名 + /oauth2/token，**不是 agent 域名**。
     *
     * 两个域名必须能各改各的，所以走 authHost 键。
     */
    private val ACCOUNT_BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://account.minimax.cn")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/oauth2/token")

    private val CLIENT_ID: String
        get() = ChannelTuning.str(id, "clientId", "mcode-public")

    private val SCOPE: String
        get() = ChannelTuning.str(id, "scope", "agent.default")

    private val AUDIENCE: String
        get() = ChannelTuning.str(id, "audience", "agent-backend")

    private val EP_CREDIT_DETAILS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/minimax-cloud/api/v1/credit/details")

    /** 续期请求的 UA。上游按它判客户端类型。 */
    private val REFRESH_UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "MiniMaxAgent")

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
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
        val url = BASE + EP_CREDIT_DETAILS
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
            // 业务码在 base_resp.status_code，0 = 成功
            if (o.optJSONObject("base_resp")?.optInt("status_code", -1) != 0) {
                return@withContext null
            }
            // 实测结构：details[] 每条是一个积分包，金额是**字符串**
            // {"total_count":24,"details":[{"credit_type":2,
            //   "granted_amount":"1000.00","remaining_amount":"1000.00",
            //   "consumed_amount":"0.00","granted_at_ms":...,"expire_at_ms":...}]}
            val details = o.optJSONArray("details") ?: return@withContext null
            val now = TimeSource.millis()

            var totalRemain = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until details.length()) {
                val item = details.optJSONObject(i) ?: continue
                val remain = item.optString("remaining_amount").toDoubleOrNull() ?: continue
                val granted = item.optString("granted_amount").toDoubleOrNull() ?: remain
                val consumed = item.optString("consumed_amount").toDoubleOrNull() ?: 0.0
                val expire = item.optLong("expire_at_ms", 0L)
                // 过期的不计入可用额度
                if (expire > 0 && now >= expire) continue
                totalRemain += remain
                packages.add(
                    CreditPackage(
                        name = if (expire > 0) "积分包 " + formatDate(expire) else "积分包",
                        remaining = remain,
                        total = granted,
                        used = consumed,
                        unit = "credit",
                    )
                )
            }
            if (packages.isEmpty()) return@withContext null
            Credits(
                total = Math.round(totalRemain * 100) / 100.0,
                unit = "credit",
                packages = packages,
            )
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
     * 响应关键字段：claim_result（1=领取成功 / 2=今日已领取）、points（本次获得）
     *
     * ⚠️ 方向别写反：pack.js 的 MINIMAX_CLAIM_RESULT = { Claimed: 1, AlreadyClaimed: 2 }，
     * 判定顺序是「先看 == AlreadyClaimed(2) → 已签到，再 != Claimed(1) → 失败」。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            // ① 查签到状态
            // 参数名是 timezone_id，写错会返回 status_code 1406010011
            // "invalid timezone_id"（HTTP 仍是 200，容易误判成签到不可用）
            val statusUrl = BASE + EP_SIGNIN_STATUS + "?timezone_id=" + timezoneId()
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

            // 实测响应（2026-11-27）：
            // {"data":{"scene":3,"days":[
            //   {"day_no":1,"points":400,"status":3,"is_today":false,"bonus_points":0},
            //   {"day_no":7,"points":1000,"status":3,"is_today":true,"bonus_points":0}]},
            //  "base_resp":{"status_code":0,"status_msg":"ok"}}
            //
            // **参数名是 timezone_id 不是 timezone** —— 写错会返回
            // {"status_code":1406010011,"status_msg":"invalid timezone_id"}
            // 而不是 400，容易误判成「签到不可用」。
            //
            // 已签到的判据：days[] 里 is_today=true 那格的 status。
            // status=3 表示已领取（与 MiniMax 的 CLAIM_RESULT.Claimed 同值）。
            // 响应里**没有**顶层 claimable 字段，读它会恒 false。
            if (isTodayClaimed(statusData)) {
                return@withContext CheckinResult.AlreadyClaimed
            }

            // ② 领取
            val claimUrl = BASE + EP_SIGNIN_CLAIM + "?timezone_id=" + timezoneId()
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

            // pack.js: Claimed=1, AlreadyClaimed=2
            when (claimData.optInt("claim_result", -1)) {
                2 -> CheckinResult.AlreadyClaimed
                1 -> CheckinResult.Claimed(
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

    /** 毫秒时间戳 → yyyy-MM-dd。 */
    private fun formatDate(ms: Long): String = runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date(ms))
    }.getOrDefault("")

    /**
     * 续期。
     *
     * 端点：`POST https://account.minimax.cn/oauth2/token`
     *
     * **注意域名是 account 不是 agent** —— 续期在账号服务上，
     * 额度/签到/对话在 agent 服务上。
     *
     * 请求是 form-urlencoded（不是 JSON）：
     * ```
     * grant_type=refresh_token&refresh_token=xxx
     * &client_id=mcode-public&scope=agent.default&audience=agent-backend
     * ```
     *
     * 响应：`{access_token, refresh_token, expires_in}`
     *
     * ## refresh_token 一次性
     * 提交即作废。但**不能在发请求前就标记已消耗** ——
     * 连接超时/网络抖动时票根本没发出去，也就没被消耗。
     * 只有拿到响应后才算提交成功。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            RLog.w("MiniMax", "无 refresh_token，跳过续期")
            return@withContext null
        }
        val form = listOf(
            "grant_type" to "refresh_token",
            "refresh_token" to rt,
            "client_id" to CLIENT_ID,
            "scope" to SCOPE,
            "audience" to AUDIENCE,
        ).joinToString("&") { (k, v) ->
            k + "=" + java.net.URLEncoder.encode(v, "UTF-8")
        }

        val req = Request.Builder()
            .url(ACCOUNT_BASE + EP_REFRESH)
            .headers(
                mapOf(
                    "Accept" to "application/json",
                    "Content-Type" to "application/x-www-form-urlencoded",
                    "User-Agent" to REFRESH_UA,
                ).toHeaders()
            )
            .post(form.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            // 网络失败：票没发出去，可重试
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("续期被拒 HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val newAccess = o.optString("access_token")
        if (newAccess.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        val expiresIn = o.optLong("expires_in", 0L)
        account.copy(
            accessToken = newAccess,
            refreshToken = o.optString("refresh_token").ifEmpty { rt },
            expiresAtMs = if (expiresIn > 0) {
                TimeSource.millis() + expiresIn * 1000
            } else {
                account.expiresAtMs
            },
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    /** 本地时区 ID（MiniMax 签到接口要带时区，否则按 UTC 算日期）。 */
    private fun timezoneId(): String = java.util.TimeZone.getDefault().id

    /**
     * 今日是否已签到。
     *
     * 判据来自 days[] 面板里 `is_today == true` 那一格的 `status`：
     * pack.js 的 MINIMAX_SIGNIN_STATUS = { Upcoming:1, Claimable:2, Claimed:3, Disabled:4 }。
     *
     * 响应**没有**顶层 `claimable` 布尔字段（那是按 days 统计出来的派生值），
     * 所以不能读 optBoolean("claimable") —— 那会恒返回默认值，判据形同虚设。
     */
    private fun isTodayClaimed(statusData: JSONObject): Boolean {
        val days = statusData.optJSONArray("days") ?: return false
        for (i in 0 until days.length()) {
            val day = days.optJSONObject(i) ?: continue
            if (day.optBoolean("is_today", false)) {
                return day.optInt("status", 0) == 3  // Claimed
            }
        }
        return false
    }
}
