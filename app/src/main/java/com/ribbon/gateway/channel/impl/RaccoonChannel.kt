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
 * Raccoon（小浣熊）。
 *
 * ## 端点
 * - 对话：`POST https://xiaohuanxiong.com/api/web/desktop/v1/chat/completions`
 *
 * ## 关键约束
 * 1. **Bearer 鉴权**
 * 2. **JWT 过期时间**：从 access_token 的 payload.exp 读
 * 3. **手机端密文**：AES-128-CFB（仅登录用，对话不需要）
 */
object RaccoonChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "raccoon"
    override val displayName = "Raccoon"
    override val vendor = "小浣熊"
    override val brandColor = 0xFF8B5CF6
    override val loginKind = Channel.LoginKind.BROWSER

    private const val BASE = "https://xiaohuanxiong.com"
    private const val EP_CHAT = "/api/web/desktop/v1/chat/completions"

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
                RLog.e("Raccoon", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 积分余额。
     *
     * 端点：GET /api/web/points/v1/balance
     * 响应：`{data:{available_points, reward_points, daily_points, topup_points, monthly_points}}`
     *
     * 四类积分分开计：奖励 / 每日 / 会员 / 充值。
     * 服务端只给 total 不给分项时，也要有一个「可用积分」包，否则 UI 空列表。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = "$BASE/api/web/points/v1/balance"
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
            // 业务码是数字 code:0 + 字符串 biz_code:"OK"，两个都要看 ——
            // 实测 HTTP 200 也可能是业务失败。
            if (o.optInt("code", -1) != 0) return@withContext null
            if (o.optString("biz_code") != "OK") return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null
            val available = data.optDouble("available_points", -1.0)
            if (available < 0) return@withContext null

            val packages = mutableListOf<CreditPackage>()
            listOf(
                "奖励积分" to data.optDouble("reward_points", -1.0),
                "每日积分" to data.optDouble("daily_points", -1.0),
                "会员积分" to data.optDouble("monthly_points", -1.0),
                "充值积分" to data.optDouble("topup_points", -1.0),
            ).forEach { (name, v) ->
                if (v >= 0 && !(name == "会员积分" && v == 0.0)) {
                    packages.add(CreditPackage(name, v, v, 0.0, "point"))
                }
            }
            if (packages.isEmpty()) {
                packages.add(CreditPackage("可用积分", available, available, 0.0, "point"))
            }
            Credits(total = available, unit = "point", packages = packages)
        } catch (e: Exception) {
            RLog.e("Raccoon", "查询积分失败", e)
            null
        }
    }

    /**
     * 桌面端登录奖励（每账号一次）。
     *
     * 端点：POST /api/web/desktop/v1/login/points/grant
     * 响应：`{data:{granted:true, popup:{points:N}}}`
     * granted != true → 已领取（每号一次，不是每日）
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        val url = "$BASE/api/web/desktop/v1/login/points/grant"
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers(account).toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                return@withContext CheckinResult.Failed("领取失败 HTTP $code")
            }
            val o = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (o.optInt("code", -1) != 0) {
                return@withContext CheckinResult.Failed("业务码 " + o.optInt("code"))
            }
            val data = o.optJSONObject("data")
            if (data?.optBoolean("granted", false) != true) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            val points = data.optJSONObject("popup")?.optDouble("points", 0.0) ?: 0.0
            CheckinResult.Claimed(credit = points, unit = "point")
        } catch (e: Exception) {
            RLog.e("Raccoon", "领取登录奖励失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }
}
