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
 * Loomy（科大讯飞星火）。
 *
 * ## 端点
 * - 对话：`POST https://loomyad.xunfei.cn/api/v1/chat/completions`
 * - 账号：`https://account.xfinfr.com`
 *
 * ## 关键约束
 * 1. **业务码**：`code == "000000"` 才是成功，`100002` 是鉴权失败
 * 2. **双 token 头**：`Authorization: Bearer <token>` + `token: <token>`
 * 3. **模型名带倍率**：如 `GLM-5.3-Flash (x0.5)`，要拆出真实 id
 */
object LoomyChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "loomy"
    override val displayName = "Loomy"
    override val vendor = "科大讯飞"
    override val brandColor = 0xFF2F6BFF
    override val loginKind = Channel.LoginKind.BROWSER

    private const val BASE = "https://loomyad.xunfei.cn/api/v1"
    private const val EP_CHAT = "/chat/completions"

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "token" to account.accessToken,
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
                RLog.e("Loomy", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * ⚠️ **pack.js 里没有 Loomy 的积分实现** —— loomy.ts 只有对话/模型/登录，
     * 没有 points/balance/credit 相关函数（已全模块检索确认：points 4 次命中全是
     * 路径前缀常量，balance/credit 0 次）。
     *
     * roster 标了 `credits: {'claim': true}`，说明**业务上存在**每日领取，
     * 但参考实现没给出端点。这里返回 null 而不是编一个端点：
     * 编造的端点会发出真实请求、拿到 404，比「不显示额度」更糟。
     *
     * 需要实测抓包补端点后再实现。
     */
    override suspend fun credits(account: Account): Credits? = null

    /**
     * 每日签到。
     *
     * 同上：roster 有 `claim: true` 但 pack.js 无实现，端点待实测。
     * 返回 null 表示「当前不知道怎么做」，不是「该渠道无签到」。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
