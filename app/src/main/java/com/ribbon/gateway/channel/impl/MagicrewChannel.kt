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
 * Magicrew（超级麦吉），国内站。
 *
 * 登录方式：网页登录（BROWSER）。
 * 依据：pack.js 无 magicrew 模块（全文件 0 命中，其余渠道均有
 * `// vendor/channel-pack/src/<渠道>-auth.ts` 标记），无 OAuth loopback
 * 或 cookie 通道证据；唯一事实源是 channel-roster.ts:195 login:'browser'。
 *
 * 端点：`letsmagic.cn/v1/chat/completions`，OpenAI 兼容，流式。
 * 额度/签到：roster 标 credits { claim:true, unit:'积分' } 且「每日登录可领积分」，
 * 无端点，返回 null，不编造。
 */
object MagicrewChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "magicrew"
    override val displayName = "超级麦吉"
    override val vendor = "Magicrew · 国内"
    override val brandColor = 0xFF7C5CFF
    override val region = Channel.Region.CN
    override val loginKind = Channel.LoginKind.BROWSER

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://letsmagic.cn")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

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
                RLog.e("Magicrew", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * ⚠️ **参考实现缺失**：pack.js 里没有本渠道的模块（已全文件检索确认）。
     * roster 标注 credits: { claim: true, unit: '积分' }，说明业务上存在，但端点未知。
     *
     * 返回 null 而不是编造端点 —— 编造的端点会发出真实请求、拿到 404，
     * 比「不显示额度」更难排查。需要实测抓包后补实现。
     */
    override suspend fun credits(account: Account): Credits? = null

    /** 每日签到。同上，参考实现缺失，端点待实测。 */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
