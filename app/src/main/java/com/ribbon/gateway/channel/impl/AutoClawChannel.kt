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
import java.security.MessageDigest
import com.ribbon.gateway.channel.CreditPackage

/**
 * AutoClaw（智谱 OpenClaw）。
 *
 * ## 端点
 * - 对话：`POST /autoclaw-proxy/proxy/autoclaw/v1/chat/completions`
 * - 模型表：`GET /autoclaw-proxy/proxy/autoclaw-model-config`
 * - 钱包：`GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw`
 * - 签到：`POST /autoclaw-proxy/proxy/autoclaw-task-complete`
 * - 续期：`POST /userapi/v1/refresh`
 *
 * ## 关键约束（实测）
 * 1. **两套签名**：chat 路径用 SHA-256 + 秒时间戳；/userapi/v1 用 MD5 + 毫秒时间戳
 * 2. **身份前缀**：首条 system 必须以 IDENTITY_PREFIX 开头，否则 406
 * 3. **max_tokens ≥ 10000**：低于此值上游回 406 空 body
 * 4. **UA 固定**：`autoglm_app/1.0`
 */
object AutoClawChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities {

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

    override val id = "autoclaw"
    override val displayName = "AutoClaw 国际"
    override val vendor = "智谱 · OpenClaw"
    override val brandColor = 0xFFFC5D1E
    // 实际是网页登录（roster 标 paste，粘贴被禁用）。
    // 标 SMS 但无实现会让点登录直接报错。
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "zai_auto"

    /** 主域名。可调参。 */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST,
            "https://autoglm-acceleration-api.zhipuai.cn")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions")

    private val EP_REFRESH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH, "/userapi/v1/refresh")

    private val EP_TASKS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASKS,
            "/autoclaw-proxy/proxy/autoclaw-task-list")

    private val EP_TASK_COMPLETE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASK_COMPLETE,
            "/autoclaw-proxy/proxy/autoclaw-task-complete")

    private val EP_WALLETS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/agent-assetmgr/api/v2/wallets")

    // dex 逆向实测：官方硬编码。这两个参与签名，改错会 400002。
    private val SOURCE_ID: String
        get() = ChannelTuning.str(id, "sourceId", "autoclaw")

    private val CLIENT_VERSION: String
        get() = ChannelTuning.str(id, "clientVersion", "1.0.0")

    private val APP_ID: String
        get() = ChannelTuning.str(id, "appId", "100001")

    /**
     * 每日签到任务的固定 task_id。
     *
     * 上游任务列表里还有 daily_inspiration_center 等其他 daily 任务，
     * 不能「遍历取第一个 daily」，必须认准这个 id。
     */
    private val DAILY_SIGNIN_ID: String
        get() = ChannelTuning.str(id, "dailySigninId", "daily_signin")

    /** 续期签名密钥。参与 MD5(appId&ms&secret) 计算，改错会 400002。 */
    private val SIGN_SECRET: String
        get() = ChannelTuning.str(id, "signSecret", "f327a8dd69decacbd47a7e388731f788")

    private val UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "autoglm_app/1.0")

    // 官方 system 身份前缀（逐字照抄，缺它 → 406）
    private const val IDENTITY_PREFIX =
        "You are a personal assistant running inside OpenClaw.\n\n" +
        "## Tooling\n" +
        "Available tools are policy-filtered. Names are case-sensitive; call exactly as listed.\n"

    /** chat 路径签名：SHA-256 + 秒时间戳。 */
    private fun chatSign(ts: String): String =
        sha256Hex("$APP_ID&$ts&$SIGN_SECRET")

    /** /userapi/v1 签名：MD5 + 毫秒时间戳。 */
    private fun userApiSign(ts: String): String =
        md5Hex("$APP_ID&$ts&$SIGN_SECRET")

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun md5Hex(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun chatHeaders(): Map<String, String> {
        val ts = (TimeSource.millis() / 1000L).toString()
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "text/event-stream, application/json",
            "User-Agent" to UA,
            "X-Version" to "1.18.5",
            "X-Tm" to "mac",
            "X-Product" to "autoclaw",
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to chatSign(ts),
        )
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = BASE + EP_CHAT
        val payload = JSONObject(body.toString())

        // 身份前缀：上游要求首条 system 以 IDENTITY_PREFIX 开头，否则 406。
        // 但 content 可能是数组（OpenAI 多模态格式），直接 put 会覆盖整个数组丢内容。
        // 策略：只在「完全没有 system」时插入一条；已有 system 时不动它的内容。
        val msgs = payload.optJSONArray("messages") ?: org.json.JSONArray()
        val hasSystem = (0 until msgs.length()).any {
            msgs.optJSONObject(it)?.optString("role") == "system"
        }
        if (!hasSystem) {
            // 注意：org.json 的 JSONArray.put(0, x) 是【覆盖第 0 条】不是插入！
            // 必须重建数组把 system 放最前，否则首条 user 消息会被吞掉。
            val withSystem = org.json.JSONArray()
            withSystem.put(JSONObject().put("role", "system").put("content", IDENTITY_PREFIX))
            for (i in 0 until msgs.length()) withSystem.put(msgs.get(i))
            payload.put("messages", withSystem)
        } else {
            payload.put("messages", msgs)
        }

        // max_tokens 下限兜底：< 10000 上游回 406。
        // 归一化：Number / 字符串数字都处理；0 和负数也抬（上游同样拒）。
        val mtRaw = payload.opt("max_tokens")
        val mtVal = when (mtRaw) {
            is Number -> mtRaw.toLong()
            is String -> mtRaw.toLongOrNull()
            else -> null
        }
        if (mtVal != null && mtVal < 10_000L) {
            payload.put("max_tokens", 10_000)
        }

        val raw = payload.toString().toByteArray(Charsets.UTF_8)
        val headers = chatHeaders() + mapOf(
            "Authorization" to account.accessToken,
            "X-Authorization" to account.accessToken,
            "X-Request-Model" to payload.optString("model"),
        )

        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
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
                RLog.e("AutoClaw", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val url = BASE + EP_REFRESH
        val ts = TimeSource.millis().toString()  // 毫秒
        // 实测（2026-11-27）：这套头缺一个就 400001 Request data error。
        // 特别是 X-Product / X-Client-Type / X-Channel / X-Lang 这四个
        // 看起来像装饰，实际参与服务端校验。
        val deviceId = account.extra.optString("device_id")
            .ifEmpty { com.ribbon.gateway.net.Crypto.randomHex(32) }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to UA,
            "X-Version" to CLIENT_VERSION,
            "X-Tm" to "mac",
            "X-Product" to SOURCE_ID,
            "X-Client-Type" to "pc",
            "X-Channel" to "official",
            "X-Lang" to "zh-CN",
            "X-Auth-Appid" to APP_ID,
            "X-Auth-TimeStamp" to ts,
            "X-Auth-Sign" to userApiSign(ts),  // MD5 + 毫秒
            "Authorization" to account.accessToken,
        )
        // 实测 body 必须有这三个字段，只有 refresh_token 会 400001
        val body = JSONObject()
            .put("refresh_token", account.refreshToken.replace("Bearer ", "").trim())
            .put("source_id", SOURCE_ID)
            .put("device_id", deviceId)
            .toString()
        val req = Request.Builder()
            .url(url)
            .headers(headers.toHeaders())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            // 网络层失败 → 快速重试（60s）
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        // 凭据彻底失效 → 不重试，需用户重新登录
        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP $code")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code") != 0) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("业务码 ${o.optInt("code")}: ${o.optString("message")}")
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
            issuedAtMs = TimeSource.millis(),
        )
    }

    /**
     * 积分余额。
     *
     * 端点：GET /agent-assetmgr/api/v2/wallets?biz_app_id=autoclaw
     * 响应：`{code:0, data:{total_balance}}`
     *
     * AutoClaw 有四类钱包（奖励/每日/签约/加油包），但上游只给 total_balance。
     * 这里只报总额 —— **不许编造分项**。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = BASE + EP_WALLETS + "?biz_app_id=" + SOURCE_ID
        try {
            val req = Request.Builder()
                .url(url)
                .headers(authHeaders(account).toHeaders())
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
            val balance = data.optDouble("total_balance", -1.0)
            if (balance < 0) return@withContext null

            // 实测结构（schema_version = "wallets.v2"）：
            // {"total_balance":4792,"wallets":[
            //   {"public_wallet_type":"reward","display_name":"奖励积分",
            //    "balance":4792,"balance_view":"4792","display":true,"priority":10}, ...]}
            // 五类钱包：reward / daily / subscription / fuel_pack / other
            val packages = mutableListOf<CreditPackage>()
            data.optJSONArray("wallets")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i) ?: continue
                    // display=false 的零余额钱包不展示，避免列一堆 0
                    if (!w.optBoolean("display", true)) continue
                    val name = w.optString("display_name").ifEmpty {
                        w.optString("public_wallet_type")
                    }
                    val b = w.optDouble("balance", 0.0)
                    packages.add(CreditPackage(name, b, b, 0.0, "积分"))
                }
            }
            if (packages.isEmpty()) {
                packages.add(CreditPackage("AutoClaw 积分", balance, balance, 0.0, "积分"))
            }
            Credits(total = balance, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("AutoClaw", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 端点：
     * - GET /autoclaw-proxy/proxy/autoclaw-task-list 查任务
     * - POST /autoclaw-proxy/proxy/autoclaw-task-complete 完成任务
     *
     * 签到是「完成任务」形态：列表里找 type=="daily" 且未完成的。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val listUrl = BASE + EP_TASKS
            val listReq = Request.Builder()
                .url(listUrl)
                .headers(authHeaders(account).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listText = listResp.body?.string().orEmpty()
            val listCode = listResp.code
            listResp.close()
            if (listCode !in 200..299) {
                return@withContext CheckinResult.Failed("任务列表查询失败 HTTP $listCode")
            }
            val listO = runCatching { JSONObject(listText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val tasks = listO.optJSONArray("data") ?: listO.optJSONArray("tasks")
                ?: return@withContext CheckinResult.NotEligible("无任务列表")

            // 实测（2026-11-27）任务结构：
            // {"data":[{"task_id":"daily_signin","title":"每日签到",
            //   "task_type":"daily","status":"incomplete","reward_points":200,
            //   "display":true,"client_triggered":true}, ...]}
            //
            // 字段名是 task_id / task_type，不是 id / type。
            // 签到任务固定 id = "daily_signin"，直接认准它，
            // 不要「遍历选第一个 daily」—— 实测有多个 daily 任务
            // （daily_inspiration_center 也是 daily），选错会去领别的。
            var dailyTaskId: String? = null
            var alreadyDone = false
            var rewardPoints = 0.0
            for (i in 0 until tasks.length()) {
                val task = tasks.optJSONObject(i) ?: continue
                if (task.optString("task_id") != DAILY_SIGNIN_ID) continue
                rewardPoints = task.optDouble("reward_points", 0.0)
                val status = task.optString("status")
                if (status == "completed" || status == "claimed") {
                    alreadyDone = true
                } else {
                    dailyTaskId = DAILY_SIGNIN_ID
                }
                break
            }
            if (dailyTaskId == null) {
                return@withContext if (alreadyDone) CheckinResult.AlreadyClaimed
                else CheckinResult.NotEligible("上游没有下发每日签到任务")
            }

            val completeUrl = BASE + EP_TASK_COMPLETE
            val body = JSONObject().put("task_id", dailyTaskId).toString()
            val completeReq = Request.Builder()
                .url(completeUrl)
                .headers(authHeaders(account).toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val completeResp = Http.client.newCall(completeReq).execute()
            val completeText = completeResp.body?.string().orEmpty()
            val completeCode = completeResp.code
            completeResp.close()
            if (completeCode !in 200..299) {
                return@withContext CheckinResult.Failed("完成任务失败 HTTP $completeCode")
            }
            val completeO = runCatching { JSONObject(completeText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (completeO.optInt("code") != 0) {
                return@withContext CheckinResult.Failed("业务码 ${completeO.optInt("code")}")
            }
            // 实测领取响应：
            // {"data":{"already_completed":false,"reward_points":200,
            //           "success":true,"task_id":"daily_signin"}}
            val cdata = completeO.optJSONObject("data") ?: completeO
            if (cdata.optBoolean("already_completed", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            if (!cdata.optBoolean("success", false)) {
                val msg = cdata.optString("msg").ifEmpty { cdata.optString("message") }
                return@withContext CheckinResult.Failed(msg.ifEmpty { "领取未成功" })
            }
            // 字段是 reward_points 不是 credit
            val gained = cdata.optDouble("reward_points", rewardPoints)
            CheckinResult.Claimed(credit = gained, unit = "积分")
        } catch (e: Exception) {
            RLog.e("AutoClaw", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * 带鉴权的请求头。
     *
     * 复用 [chatHeaders] 的签名头，额外加 Authorization。
     * 钱包和任务端点走 /userapi 和 /autoclaw-proxy 两个前缀，
     * 前者要 MD5 签名、后者要 SHA256 —— 这两个端点都在 /autoclaw-proxy 下，
     * 所以用 chatHeaders 的 SHA256 签名即可。
     */
    private fun authHeaders(account: Account): Map<String, String> =
        chatHeaders() + mapOf("Authorization" to account.accessToken)
}
