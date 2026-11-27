package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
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
        // 续期：**未实现**。
        // 这里原本有一段 supported = true 的占位声明（lifespanMs 与其他
        // 12 个渠道一模一样，是复制粘贴留下的），但渠道类里没有
        // override refresh。声明支持却不实现会让续期调度器为它排队、
        // 每轮到点就失败一次，白占定时器槽位且日志里看不出原因。
        // 真要做时：先拿到官方续期端点与实测响应，再一起改这两处。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "loomy"
    override val displayName = "Loomy"
    override val vendor = "讯飞 · 免费积分"
    override val brandColor = 0xFF2F6BFF
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名（含 /api/v1 前缀）。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://loomyad.xunfei.cn/api/v1")

    /** 业务成功码。注意是**字符串**，不是数字 0。 */
    private const val OK_CODE = "000000"
    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/chat/completions")

    private val EP_BALANCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/points/balance")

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
     * 端点：`GET https://loomyad.xunfei.cn/api/v1/points/balance`
     *
     * ## 实测确认（2026-11-27，用真实账号）
     *
     * 响应：
     * ```json
     * {"code":"000000","desc":"成功",
     *  "data":{"balance":11288,"dailyBalance":4543,"availableBalance":15831}}
     * ```
     *
     * 三个字段的含义：
     * - `balance`：永久积分（充值/邀请/新手任务获得，不过期）
     * - `dailyBalance`：每日积分（当天额度，隔天重置）
     * - `availableBalance`：可用总额 = balance + dailyBalance
     *
     * 业务码是**字符串** `"000000"`，不是数字 0 —— 这点与多数渠道不同。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_BALANCE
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
            // 业务码是字符串 "000000"，不是数字
            if (o.optString("code") != OK_CODE) return@withContext null
            val data = o.optJSONObject("data") ?: return@withContext null

            val permanent = data.optDouble("balance", 0.0)
            val daily = data.optDouble("dailyBalance", 0.0)
            val available = data.optDouble("availableBalance", permanent + daily)

            Credits(
                total = available,
                unit = "积分",
                packages = buildList {
                    if (permanent > 0) add(CreditPackage("永久积分", permanent, permanent, 0.0, "积分"))
                    if (daily > 0) add(CreditPackage("每日积分", daily, daily, 0.0, "积分"))
                },
            )
        } catch (e: Exception) {
            RLog.e("Loomy", "查询积分失败", e)
            null
        }
    }

    /**
     * 签到：**该渠道没有每日签到**。
     *
     * ## 实测依据（2026-11-27）
     *
     * 翻了 623 条积分流水，credit 方向的记录全部是一次性奖励：
     * - 注册奖励 5000
     * - 填写邀请码奖励 5000
     * - 邀请好友奖励 5000
     * - 新手任务 9 项，各 500~2000
     *
     * **没有任何一条是每日/周期性发放**。所以 roster 里的
     * `credits: {'claim': true}` 指的是「新手任务可领」，
     * 不是每日签到。
     *
     * 每日额度是 `dailyBalance` 字段，由服务端按天自动重置，
     * 不需要手动领取 —— 这与 Gemini 的窗口配额同理。
     *
     * 返回 null 表示「该渠道无签到」。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
