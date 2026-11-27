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
 * ZCode（智谱）。
 *
 * ## 端点（对照 pack.js zcode.ts）
 * - 对话：本机端口 + `/chat/completions`
 *
 * ## 关键约束
 * 1. **凭据**：从本地 `~/.zcode/v2/credentials.json` 解密读取，含 zcode_jwt + device_mid
 * 2. **需要本机浏览器**：captcha 交互依赖 CDP
 * 3. **请求超时**：15 分钟（墙钟上限，兜静默和 captcha 卡死）
 * 4. **流式空闲超时**：10 分钟
 *
 * ## 当前实现
 * 简化版：凭据从 Account 传入，对话走本机端口。
 * 完整的凭据解密 + captcha 流程待补（需要 Android 上的浏览器环境）。
 */
object ZCodeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = false),
        refresh = null,  // 凭据从本地读取，无续期
        supportsCredits = true,
        supportsStreaming = true,
        supportsImages = true,
        supportsReasoningEffort = true,
        stickySession = false,
    )

    override val id = "zcode"
    override val displayName = "ZCode (智谱)"
    override val vendor = "智谱"
    override val brandColor = 0xFF0EA5E9
    override val loginKind = Channel.LoginKind.NONE
    override val defaultModel = "GLM-5.3-Flash"

    /**
     * 本机服务地址。
     *
     * 端口是 ZCode 客户端自己启的，可能变（默认 8848）。
     * 用户可在这里改成实际端口 —— 这是本渠道唯一必须可调的东西。
     */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "http://127.0.0.1:8848")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/chat/completions")

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "X-Device-Id" to account.extra.optString("device_mid"),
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
                RLog.e("ZCode", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * ⚠️ **参考实现缺失**：pack.js 里没有本渠道的模块（已全文件检索确认）。
     * roster 标注 defaultCredentialRef: ZCODE_CREDENTIAL（无 credits 标注），说明业务上存在，但端点未知。
     *
     * 返回 null 而不是编造端点 —— 编造的端点会发出真实请求、拿到 404，
     * 比「不显示额度」更难排查。需要实测抓包后补实现。
     */
    override suspend fun credits(account: Account): Credits? = null

    /** 每日签到。同上，参考实现缺失，端点待实测。 */
    override suspend fun checkin(account: Account): CheckinResult? = null
}
