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
import com.ribbon.gateway.channel.auth.LoomyLogin
import com.ribbon.gateway.channel.auth.SmsProtocol
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
object LoomyChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, SmsProtocol {

    override val capabilities = ChannelCapabilities(
        // 无每日签到：checkin() 恒 null，623 条流水里没有周期性发放。
        checkin = null,
        refresh = null,
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "loomy"
    override val displayName = "Loomy"
    override val vendor = "讯飞 · 免费积分"
    override val brandColor = 0xFF2F6BFF
    override val loginKind = Channel.LoginKind.SMS

    /** 主域名（含 /api/v1 前缀）。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://loomyad.xunfei.cn/api/v1")

    /** 业务成功码。注意是**字符串**，不是数字 0。 */
    private const val OK_CODE = "000000"

    /** 凭据失效的业务码（HTTP 仍是 200）。 */
    private const val CODE_AUTH_FAIL = "100002"

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/chat/completions")

    private val EP_BALANCE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS, "/points/balance")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS, "/models")

    /** 客户端 UA。 */
    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "Loomy|Desktop|Electron|macOS")

    /** loomy-version 头的值。 */
    private val CLIENT_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_APP_VERSION, "0.9.38")

    /** chatid / msgid 头：按 uid 做 MD5，同一账号稳定。 */
    private fun sessionIdOf(acc: Account, prefix: String): String {
        val h = java.security.MessageDigest.getInstance("MD5")
            .digest(("$prefix|${acc.uid}").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$prefix-$h"
    }

    /** W3C traceparent 头。 */
    private fun traceParent(): String {
        val traceId = UUID.randomUUID().toString().replace("-", "")
        val spanId = UUID.randomUUID().toString().replace("-", "").take(16)
        return "00-$traceId-$spanId-01"
    }

    private fun headers(account: Account): Map<String, String> = mapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer ${account.accessToken}",
        "token" to account.accessToken,
        "User-Agent" to UA,
        "loomy-version" to CLIENT_VERSION,
        "invokeorigin" to "user",
        "traceparent" to traceParent(),
        "chatid" to sessionIdOf(account, "chat"),
        "msgid" to sessionIdOf(account, "msg"),
    )

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        // 上游只支持流式，非流式请求体强制打开 stream。
        val reqObj = if (body.optBoolean("stream", false)) body
        else JSONObject(body.toString()).apply { put("stream", true) }
        val raw = reqObj.toString().toByteArray(Charsets.UTF_8)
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
                    val code = resp.code
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = code,
                        kind = ErrorClassifier.classify(code, text),
                        message = "HTTP $code: ${text.take(200)}",
                        raw = text,
                    )
                }
                // 200 也可能是业务错误 JSON（如 code=100002 凭据失效），不是 SSE 流。
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.contains("event-stream", ignoreCase = true)) {
                    val text = resp.body?.string().orEmpty()
                    resp.close()
                    val bizCode = runCatching { JSONObject(text).optString("code") }
                        .getOrDefault("")
                    return@withContext ChatResult.Failed(
                        code = 200,
                        kind = if (bizCode == CODE_AUTH_FAIL) ErrorKind.AuthInvalid
                        else ErrorClassifier.classify(200, text),
                        message = "上游返回非 SSE 响应 code=$bizCode",
                        raw = text,
                    )
                }
                val streamBody = resp.body
                if (streamBody == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游返回空响应体")
                }
                ChatResult.Streaming(
                    stream = streamBody.byteStream(),
                    contentType = contentType,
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

    /** 无每日签到：623 条流水里没有周期性发放，dailyBalance 由服务端按天重置。 */
    override suspend fun checkin(account: Account): CheckinResult? = null

    /** 模型列表：GET /models，只取 type == chat 的条目。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(headers(account).toHeaders())
                .get()
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("Loomy", "模型列表失败 HTTP $code")
                return@withContext emptyList()
            }
            val arr = runCatching { JSONArray(text) }.getOrNull()
                ?: runCatching { JSONObject(text).optJSONArray("data") }.getOrNull()
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val type = m.optString("type")
                    if (type.isNotEmpty() && type != "chat") continue
                    val modelId = m.optString("id")
                    if (modelId.isNotEmpty()) add(modelId)
                }
            }
        } catch (e: Exception) {
            RLog.e("Loomy", "模型列表异常", e)
            emptyList()
        }
    }

    // ── 短信登录（account.xfinfr.com）──────────────────────────────────

    /** 发码返回的 msgid，按手机号暂存，提交时回传。 */
    private val pendingMsgIds = ConcurrentHashMap<String, String>()

    /** POST /login/phone/sendMsgCode，param = {ccode:"86", phone, expire:300}。 */
    override suspend fun sendCode(phone: String): Unit = withContext(Dispatchers.IO) {
        when (val r = LoomyLogin.sendCode(phone)) {
            is LoomyLogin.SendResult.Ok -> {
                pendingMsgIds[phone] = r.msgId
                Unit
            }
            is LoomyLogin.SendResult.Fail -> error(r.message)
        }
    }

    /** POST /login/phone/checkCode，param = {ccode:"86", phone, mcode, msgid, expire:1209600}。 */
    override suspend fun submit(phone: String, code: String): Account = withContext(Dispatchers.IO) {
        val msgId = pendingMsgIds.remove(phone) ?: error("请先获取短信验证码")
        when (val r = LoomyLogin.loginByCode(phone, code, msgId)) {
            is LoomyLogin.LoginResult.Ok -> r.account
            is LoomyLogin.LoginResult.Fail -> error(r.message)
        }
    }
}
