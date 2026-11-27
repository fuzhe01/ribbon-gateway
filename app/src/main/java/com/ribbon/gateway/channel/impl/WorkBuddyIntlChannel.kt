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

/**
 * WorkBuddy 国际版（腾讯）。
 *
 * 与 [WorkBuddyChannel]（国内版）同构，端点和账号体系独立。
 * 国际版没有每日签到接口。
 */
object WorkBuddyIntlChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),  // 国际版无签到
        // 续期：**未实现**。
        // 这里原本有一段 supported = true 的占位声明（lifespanMs 与其他
        // 12 个渠道一模一样，是复制粘贴留下的），但渠道类里没有
        // override refresh。声明支持却不实现会让续期调度器为它排队、
        // 每轮到点就失败一次，白占定时器槽位且日志里看不出原因。
        // 真要做时：先拿到官方续期端点与实测响应，再一起改这两处。
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = true,
    )

    override val id = "workbuddy"

    /** 复用 ic_ch_buddy_intl：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_buddy_intl"
    override val displayName = "WorkBuddy 国际版"
    override val region = Channel.Region.INTL
    override val vendor = "腾讯"
    override val brandColor = 0xFF0B63CE
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://www.workbuddy.ai")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v2/plugin/chat/completions")

    /**
     * `X-Domain` 头的值。
     *
     * **从 [BASE] 派生**：这两处必须一致，分开写会出现
     * 「改了 BASE 忘了改 X-Domain」→ 上游 403。
     */
    private val DOMAIN: String
        get() = BASE.removePrefix("https://").removePrefix("http://").trimEnd('/')

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "X-Domain" to DOMAIN,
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
                RLog.e("WorkBuddyIntl", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 积分余额。
     *
     * 国际版与国内版端点路径相同（/v2/billing/meter/get-user-resource），
     * 只是 host 不同。复用 [WorkBuddyChannel] 的解析逻辑。
     */
    override suspend fun credits(account: Account): Credits? =
        WorkBuddyChannel.credits(account)

    /**
     * 国际版**没有**每日签到接口（roster: credits={'status':true}，无 claim）。
     *
     * 返回 null 表示「该渠道无签到」，不是未实现。
     */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
