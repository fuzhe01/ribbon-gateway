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
import com.ribbon.gateway.channel.RefreshCapability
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
 * LobsterAI（龙虾 AI）。
 *
 * ## 端点（对照 pack.js lobsterai.ts）
 * - 对话：`POST /api/proxy/v1/chat/completions`
 * - 模型列表：`GET /api/models/available`
 * - 续期：`POST /api/auth/refresh`
 * - 兑换：`POST /api/auth/exchange`
 *
 * ## 关键约束（对照 pack.js）
 * 1. **Bearer 鉴权** + UA（product.userAgent）
 * 2. **客户端版本头**：X-LobsterAI-Client-Version + X-LobsterAI-Client-Capabilities
 * 3. **chat 的 Accept**：`text/event-stream, application/json`（models 是 application/json）
 * 4. **业务码**：code==0 成功，msg/message 字段
 * 5. **续期**：refresh_token 换 access_token
 */
object LobsteraiChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "lobsterai"
    override val displayName = "Lobsterai"
    override val vendor = "龙虾 AI"
    override val brandColor = 0xFFFF5722
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://lobsterai.com")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/api/proxy/v1/chat/completions")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/api/auth/refresh")

    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "LobsterAI/1.0.0")

    private val EP_PROFILE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/user/profile-summary")

    private val EP_ACTIVITY_SLOT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/api/client-activities/slot")

    /** 活动详情。{code} 由 activityCode 替换。 */
    private val EP_ACTIVITY: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASKS,
            "/api/client-activities/{code}")

    /** 签到动作。{code} 由 activityCode 替换。 */
    private val EP_ACTIVITY_CHECKIN: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/api/client-activities/{code}/actions/check_in")
    private const val CLIENT_VERSION = "1.0.0"
    private const val CLIENT_CAPABILITIES = "chat,stream"

    /** chat 头：Accept 用 text/event-stream，带客户端版本。 */
    private fun chatHeaders(account: Account): Map<String, String> = mapOf(
        "Authorization" to "Bearer ${account.accessToken}",
        "Accept" to "text/event-stream, application/json",
        "Content-Type" to "application/json",
        "User-Agent" to UA,
        "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
        "X-LobsterAI-Client-Version" to CLIENT_VERSION,
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val raw = body.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(chatHeaders(account).toHeaders())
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
                RLog.e("Lobsterai", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /** 续期：对照 pack.js lobsteraiRefresh，refresh_token 换新 access_token。 */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = "$BASE$EP_REFRESH"
        val headers = mapOf(
            "Authorization" to "Bearer ${account.accessToken}",
            "Content-Type" to "application/json",
            "User-Agent" to UA,
            "X-LobsterAI-Client-Capabilities" to CLIENT_CAPABILITIES,
            "X-LobsterAI-Client-Version" to CLIENT_VERSION,
        )
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}: ${o.optString("msg")}")
        }
        val data = o.optJSONObject("data")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 data")
        val newToken = data.optString("access_token")
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 access_token")
        }
        account.copy(
            accessToken = newToken,
            refreshToken = data.optString("refresh_token", account.refreshToken),
            expiresAtMs = data.optLong("expires_at", account.expiresAtMs),
        )
    }

    /**
     * 积分余额。
     *
     * 端点：GET /api/user/profile-summary
     * 响应：`{"code":0,"data":{"creditItems":[{creditsRemaining,type,label,expiresAt}]}}`
     *
     * 包名用 `label`（如「每日登录奖励」）而不是 `type`（"campaign"）——
     * type 是机器分类码，label 才是人看的名字。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_PROFILE
        try {
            val req = Request.Builder()
                .url(url)
                .headers(chatHeaders(account).toHeaders())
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
            val items = data.optJSONArray("creditItems") ?: return@withContext null

            var total = 0.0
            val packages = mutableListOf<CreditPackage>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val remaining = item.optDouble("creditsRemaining", 0.0)
                val type = item.optString("type")
                val label = item.optString("label")
                val expiresAt = item.optString("expiresAt")
                val expired = expiresAt.isNotEmpty() && runCatching {
                    java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").parse(
                        expiresAt.replace(" ", "T")
                    ).time <= TimeSource.millis()
                }.getOrDefault(false)
                if (!expired) total += remaining
                packages.add(
                    CreditPackage(
                        name = label.ifEmpty { type }.ifEmpty { "积分" },
                        remaining = remaining,
                        total = remaining,
                        used = 0.0,
                        unit = "credit",
                    )
                )
            }
            Credits(total = Math.round(total * 100) / 100.0, unit = "credit", packages = packages)
        } catch (e: Exception) {
            RLog.e("Lobsterai", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 三步流程（对照 pack.js claimLobsteraiDailyCheckin）：
     * 1. GET /api/client-activities/slot → 拿活动点位（slotState / activityCode / configRevision）
     * 2. GET /api/client-activities/{code} → 拿上下文（claimedToday / actions）
     * 3. POST /api/client-activities/{code}/actions/check_in → 领取
     *
     * 第三步要带 configRevision 和 idempotencyKey（服务端据此去重）。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            // ① 查活动点位
            val slotUrl = BASE + EP_ACTIVITY_SLOT
            val slotReq = Request.Builder()
                .url(slotUrl)
                .headers(chatHeaders(account).toHeaders())
                .get()
                .build()
            val slotResp = Http.client.newCall(slotReq).execute()
            val slotText = slotResp.body?.string().orEmpty()
            val slotCode = slotResp.code
            slotResp.close()
            if (slotCode !in 200..299) {
                return@withContext CheckinResult.Failed("活动点位查询失败 HTTP $slotCode")
            }
            val slotO = runCatching { JSONObject(slotText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (slotO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("业务码 ${slotO.optInt("code")}")
            }
            val slot = slotO.optJSONObject("data") ?: return@withContext CheckinResult.NotEligible("无活动点位")
            val slotState = slot.optString("slotState")
            val activityCode = slot.optString("activityCode")
            val configRevision = slot.optLong("configRevision", 0L)
            if (slotState != "available" || activityCode.isEmpty()) {
                return@withContext CheckinResult.NotEligible("无可用活动 slotState=$slotState")
            }

            // ② 查上下文
            val ctxUrl = BASE + EP_ACTIVITY.replace("{code}", activityCode)
            val ctxReq = Request.Builder()
                .url(ctxUrl)
                .headers(chatHeaders(account).toHeaders())
                .get()
                .build()
            val ctxResp = Http.client.newCall(ctxReq).execute()
            val ctxText = ctxResp.body?.string().orEmpty()
            val ctxCode = ctxResp.code
            ctxResp.close()
            if (ctxCode !in 200..299) {
                return@withContext CheckinResult.Failed("活动上下文查询失败 HTTP $ctxCode")
            }
            val ctxO = runCatching { JSONObject(ctxText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val ctxData = ctxO.optJSONObject("data") ?: return@withContext CheckinResult.NotEligible("无上下文")
            if (ctxData.optBoolean("claimedToday", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            val actions = ctxData.optJSONArray("actions")
            val hasCheckIn = actions != null && (0 until actions.length()).any {
                actions.optString(it) == "check_in"
            }
            if (!hasCheckIn) return@withContext CheckinResult.NotEligible("当前不可签到")

            // ③ 领取
            val claimUrl = BASE + EP_ACTIVITY_CHECKIN.replace("{code}", activityCode)
            val claimBody = JSONObject()
                .put("configRevision", configRevision)
                .put("idempotencyKey", java.util.UUID.randomUUID().toString())
                .put("payload", JSONObject())
                .toString()
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(chatHeaders(account).toHeaders())
                .post(claimBody.toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $claimCode: ${claimText.take(150)}")
            }
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (claimO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("业务码 ${claimO.optInt("code")}")
            }
            val result = claimO.optJSONObject("data")?.optJSONObject("result")
            val gained = listOf("creditsGranted", "rewardCredits", "credits")
                .firstNotNullOfOrNull { key ->
                    result?.optDouble(key, Double.NaN)?.takeIf { !it.isNaN() }
                } ?: 0.0
            CheckinResult.Claimed(credit = gained, unit = "credit")
        } catch (e: Exception) {
            RLog.e("Lobsterai", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }
}
