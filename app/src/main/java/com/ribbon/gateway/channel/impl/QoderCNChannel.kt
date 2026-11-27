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
 * Qoder 国内版（阿里云）。
 *
 * ## 端点（对照 channel-roster.ts）
 * - 域名：国内端点（pack.js 里 qodercn 的端点）
 * - 登录：browser
 * - 额度：claim（每日 100 Credits）
 *
 * 与 Qoder 国际版同构，端点独立。
 */
object QoderCNChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(
            daily = true,
            repeatable = true,
            activityScoped = true,
        ),
        refresh = RefreshCapability(
            supported = true, oneShot = false,
            lifespanMs = 86400_000L, renewAtPercent = 50,
            mode = RefreshCapability.RefreshMode.TOKEN,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "qodercn"

    /** 复用 ic_ch_qoder：本渠道与共用图标的那个是同一产品的不同区服。 */
    override val iconName = "ic_ch_qoder"
    override val displayName = "Qoder 国内版"
    override val vendor = "阿里云"
    override val brandColor = 0xFF7A6CF0
    override val loginKind = Channel.LoginKind.BROWSER

    /**
     * 主域名。
     *
     * 与 [QoderChannel] 同域名但独立配置：国内版和国际版
     * 将来可能分家，各留一个键才能分别改。
     */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://gateway.qoder.com.cn")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/v1/chat/completions")

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "User-Agent" to "qoder",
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
                RLog.e("QoderCN", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 国内版与国际版端点相同（gateway.qoder.com.cn/sash/...），
     * 直接复用 [QoderChannel] 的逻辑，避免复制粘贴。
     */
    override suspend fun credits(account: Account): Credits? =
        QoderChannel.credits(account)

    /**
     * 每日签到（每日 100 Credits）。
     *
     * 活动端点与国际版一致，复用 [QoderChannel.checkin]。
     */
    override suspend fun checkin(account: Account): CheckinResult? =
        QoderChannel.checkin(account)

    /**
     * 续期。
     *
     * 国内版与国际版共用 openapi.qoder.com.cn 的续期端点，
     * 直接委托 [QoderChannel.refresh]。
     */
    override suspend fun refresh(account: Account): Account? =
        QoderChannel.refresh(account)
}
