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

    /** 新手任务列表路径。旧项目 LoomyClient.kt:444。 */
    private val EP_TASKS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASKS, "/onboarding/tasks")
            .let { if (it.startsWith("/")) it else "/$it" }

    /** 新手任务完成上报路径。旧项目 LoomyClient.kt:448。 */
    private val EP_TASK_COMPLETE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_TASK_COMPLETE, "/onboarding/tasks/complete")
            .let { if (it.startsWith("/")) it else "/$it" }

    /** 兑换码充值路径。旧项目 LoomyClient.kt:613。 */
    private val EP_REDEEM: String
        get() = ChannelTuning.str(id, "epRedeem", "/points/redemption-codes/redeem")

    /** 邀请码绑定状态/绑定路径。旧项目 LoomyClient.kt:655/:669。 */
    private val EP_ACTIVATION: String
        get() = ChannelTuning.str(id, "epActivation", "/points/activation")

    /** 积分流水查询（含余额字段）。旧项目 LoomyClient.kt:713。 */
    private val EP_POINTS_RECORDS: String
        get() = ChannelTuning.str(id, "epPointsRecords",
            "/points/records?pageNo=1&pageSize=1&recordType=all")

    /** 我的邀请码列表路径。旧项目 LoomyClient.kt:787。 */
    private val EP_INVITATION_CODES: String
        get() = ChannelTuning.str(id, "epInvitationCodes", "/invitation-codes")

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

    /** 模型名拆可读名与倍率。旧项目 LoomyClient.kt:293 splitNameAndRate。 */
    private fun splitNameAndRate(rawName: String, fallbackId: String): Pair<String, String> {
        val src = rawName.trim()
        val tail = Regex("[（(]\\s*[xX]\\s*(\\d+(?:\\.\\d+)?)\\s*[)）]\\s*$")
        tail.find(src)?.let { m ->
            val rate = "x" + m.groupValues[1]
            val name = src.substring(0, m.range.first).trim()
            val clean = name.trimEnd('·', ' ', '-', '：', ':').trim()
            if (clean.isNotEmpty()) return clean to rate
        }
        val sep = src.substringAfter(" · ", "")
        if (sep.isNotEmpty()) {
            sep.trim().let { c ->
                if (Regex("[xX]\\d+(?:\\.\\d+)?").matches(c)) {
                    val name = src.substringBefore(" · ").trim()
                    if (name.isNotEmpty()) return name to c.replace(" ", "")
                }
            }
        }
        return (src.ifEmpty { fallbackId }) to ""
    }

    /** 模型列表：GET /models，只取 type == chat；元数据写 ModelCatalog。旧项目 LoomyClient.kt:231-291。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(bizHeaders(account).toHeaders())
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
            val out = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val type = m.optString("type")
                if (type.isNotEmpty() && type != "chat") continue
                val modelId = m.optString("id")
                if (modelId.isEmpty()) continue
                // 元数据映射照旧项目 LoomyClient.kt:259-285。
                val rawName = m.optString("name", modelId)
                val (name, credits) = splitNameAndRate(rawName, modelId)
                val caps = m.optJSONObject("capabilities")
                val o = JSONObject().put("id", modelId).put("name", name)
                if (credits.isNotEmpty()) o.put("credits", credits)
                m.opt("context_length")?.let {
                    if (it is Number && it.toInt() > 0) o.put("max_input_tokens", it.toInt())
                }
                m.opt("max_output_tokens")?.let {
                    if (it is Number && it.toInt() > 0) o.put("max_output_tokens", it.toInt())
                }
                caps?.let { c ->
                    c.opt("reasoning")?.let {
                        if (it is Boolean) o.put("supports_reasoning", it)
                    }
                    c.optJSONArray("input_modalities")?.let { a ->
                        o.put("supports_images",
                            (0 until a.length()).any { a.optString(it) == "image" })
                    }
                    c.opt("function_calling")?.let {
                        if (it is Boolean && it) o.put("supports_tools", true)
                    }
                }
                out.add(o)
            }
            com.ribbon.gateway.data.ModelCatalog.put(
                com.ribbon.gateway.data.ModelCatalog.beginFetch(id), out,
            )
            out.map { it.optString("id") }
        } catch (e: Exception) {
            RLog.e("Loomy", "模型列表异常", e)
            emptyList()
        }
    }

    // ── 积分与邀请（旧项目 LoomyClient.kt）────────────────────────────

    /** 业务接口请求头：Accept + token + UA。旧项目 LoomyClient.kt:87-91 bizHeadersWithToken。 */
    private fun bizHeaders(account: Account): Map<String, String> = mapOf(
        "Accept" to "application/json",
        "token" to account.accessToken,
        "User-Agent" to UA,
    )

    /** 业务接口写请求头：多一个 Content-Type。旧项目 LoomyClient.kt:614-619/:670-675。 */
    private fun bizPostHeaders(account: Account): Map<String, String> =
        bizHeaders(account) + mapOf("Content-Type" to "application/json")

    /** GET 业务接口，返回 data 对象；HTTP/业务码失败返回 null。旧项目 LoomyClient.kt:769 bizCall。 */
    private fun bizGet(account: Account, path: String): JSONObject? {
        return try {
            val req = Request.Builder()
                .url(BASE + path)
                .headers(bizHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                    ?: return null
                if (root.optString("code") != OK_CODE) return null
                root.optJSONObject("data")
            }
        } catch (e: Exception) {
            RLog.w("Loomy", "业务查询失败 $path: ${e.javaClass.simpleName}")
            null
        }
    }

    /** 数字或数字字符串转 Double，非数字返回 null。旧项目 LoomyClient.kt:850 numOrNull。 */
    private fun numOrNull(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() }
        is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    /** 新手任务 key → 中文名。旧项目 LoomyClient.kt:433 TASK_DEFS。 */
    private val TASK_DEFS = listOf(
        "first_message" to "首次对话",
        "pick_skill" to "选择技能",
        "generate_ppt" to "生成 PPT",
        "set_schedule" to "设置日程",
        "install_skill" to "安装技能",
        "configure_remote" to "配置远程",
        "create_soul" to "创建人格",
        "share_soul" to "分享人格",
    )

    /** 新手任务状态：key → (中文名, 是否完成)。旧项目 LoomyClient.kt:452 TaskState。 */
    data class TaskState(
        val done: LinkedHashMap<String, Pair<String, Boolean>>,
        val earned: Double,
        val total: Double,
    ) {
        val doneCount: Int get() = done.count { it.value.second }
        val allDone: Boolean get() = done.isNotEmpty() && done.all { it.value.second }
    }

    /** 拉取新手任务列表。旧项目 LoomyClient.kt:462 fetchTasks。 */
    suspend fun fetchTasks(account: Account): TaskState? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(BASE + EP_TASKS)
                .headers(bizHeaders(account).toHeaders())
                .get()
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    lastTaskError = "任务列表 HTTP ${resp.code}"
                    return@withContext null
                }
                val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                if (root == null) {
                    lastTaskError = "响应不是 JSON"
                    return@withContext null
                }
                if (root.optString("code") != OK_CODE) {
                    lastTaskError = root.optString("desc").ifEmpty { "code=${root.optString("code")}" }
                    return@withContext null
                }
                val d = root.optJSONObject("data") ?: return@withContext null
                val bag = d.optJSONObject("tasks") ?: return@withContext null
                val done = LinkedHashMap<String, Pair<String, Boolean>>()
                for ((key, label) in TASK_DEFS) {
                    done[key] = label to bag.optBoolean(key, false)
                }
                val keys = bag.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (TASK_DEFS.any { it.first == k }) continue
                    done[k] = k to bag.optBoolean(k, false)
                }
                lastTaskError = ""
                TaskState(
                    done = done,
                    earned = numOrNull(d.opt("earned")) ?: 0.0,
                    total = numOrNull(d.opt("total")) ?: 0.0,
                )
            }
        } catch (e: Exception) {
            lastTaskError = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            null
        }
    }

    /** 最近一次任务调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set

    /** 完成单个新手任务。旧项目 LoomyClient.kt:506 completeTask。 */
    suspend fun completeTask(account: Account, key: String): CheckinResult? =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject().put("key", key).toString()
                val req = Request.Builder()
                    .url(BASE + EP_TASK_COMPLETE)
                    .headers(bizPostHeaders(account).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext CheckinResult.Failed("HTTP ${resp.code}")
                    }
                    val root = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
                        ?: return@withContext CheckinResult.Failed("响应不是 JSON")
                    if (root.optString("code") != OK_CODE) {
                        return@withContext CheckinResult.Failed(
                            root.optString("desc").ifEmpty { "code=${root.optString("code")}" })
                    }
                    val d = root.optJSONObject("data") ?: return@withContext null
                    if (d.optBoolean("alreadyCompleted", false)) {
                        return@withContext CheckinResult.AlreadyClaimed
                    }
                    val points = numOrNull(d.opt("points")) ?: numOrNull(d.opt("reward")) ?: 0.0
                    CheckinResult.Claimed(points, "积分")
                }
            } catch (e: Exception) {
                CheckinResult.Failed("${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            }
        }

    /** 一键补齐未完成的新手任务，返回结果摘要。旧项目 LoomyClient.kt:535 completeAllTasks。 */
    suspend fun completeAllTasks(account: Account): String {
        val st = fetchTasks(account) ?: return "读不到任务列表：" + lastTaskError
        if (st.allDone) {
            return "新手任务已全部完成（${st.earned.toInt()}/${st.total.toInt()}）"
        }
        var claimed = 0
        var failed = 0
        for (key in TASK_DEFS.map { it.first }) {
            if (st.done[key]?.second == true) continue
            when (completeTask(account, key)) {
                is CheckinResult.Claimed -> claimed++
                is CheckinResult.AlreadyClaimed -> { }
                else -> failed++
            }
        }
        val after = fetchTasks(account)
        val doneCount = after?.doneCount ?: st.doneCount
        val totalCount = (after?.done ?: st.done).size.coerceAtLeast(TASK_DEFS.size)
        return "任务完成 $doneCount/$totalCount，本轮领取 $claimed，失败 $failed"
    }

    /** 兑换结果。旧项目 LoomyClient.kt:601 RedeemOutcome。 */
    data class RedeemOutcome(
        val ok: Boolean,
        val points: Int,
        val balance: Int,
        val sender: String,
        val message: String,
    )

    /** 兑换码充值。旧项目 LoomyClient.kt:609 redeemCode。 */
    suspend fun redeemCode(account: Account, code: String): RedeemOutcome =
        withContext(Dispatchers.IO) {
            val clean = code.trim().uppercase()
            if (clean.isEmpty()) return@withContext RedeemOutcome(false, 0, 0, "", "兑换码为空")
            try {
                val body = JSONObject().put("code", clean).toString()
                val req = Request.Builder()
                    .url(BASE + EP_REDEEM)
                    .headers(bizPostHeaders(account).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext RedeemOutcome(false, 0, 0, "", "HTTP ${resp.code}")
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                        ?: return@withContext RedeemOutcome(false, 0, 0, "", "响应不是 JSON")
                    if (root.optString("code") != OK_CODE) {
                        return@withContext RedeemOutcome(false, 0, 0, "",
                            root.optString("desc").ifEmpty { "code=${root.optString("code")}" })
                    }
                    val d = root.optJSONObject("data")
                        ?: return@withContext RedeemOutcome(false, 0, 0, "", "响应缺少 data 字段")
                    val hasRequiredFields =
                        d.has("points") || d.has("currentBalance") || d.has("senderName")
                    if (!hasRequiredFields) {
                        return@withContext RedeemOutcome(false, 0, 0, "", "响应 data 缺少必要字段")
                    }
                    RedeemOutcome(
                        ok = true,
                        points = numOrNull(d.opt("points"))?.toInt() ?: 0,
                        balance = numOrNull(d.opt("currentBalance"))?.toInt() ?: 0,
                        sender = d.optString("senderName"),
                        message = "兑换成功",
                    )
                }
            } catch (e: Exception) {
                RedeemOutcome(false, 0, 0, "", "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            }
        }

    /** 邀请码绑定状态（activated / appliedInvitationCode）。旧项目 LoomyClient.kt:655 activationStatus。 */
    suspend fun activationStatus(account: Account): JSONObject? = withContext(Dispatchers.IO) {
        bizGet(account, EP_ACTIVATION)
    }

    /** 绑定结果。旧项目 LoomyClient.kt:657 ActivationOutcome。 */
    data class ActivationOutcome(
        val ok: Boolean,
        val alreadyActivated: Boolean,
        val balance: Int,
        val appliedCode: String,
        val message: String,
    )

    /** 绑定邀请码。旧项目 LoomyClient.kt:665 activateWithCode。 */
    suspend fun activateWithCode(account: Account, code: String): ActivationOutcome =
        withContext(Dispatchers.IO) {
            val clean = code.trim().uppercase()
            if (clean.isEmpty()) return@withContext ActivationOutcome(false, false, 0, "", "邀请码为空")
            try {
                val body = JSONObject().put("inviteCode", clean).toString()
                val req = Request.Builder()
                    .url(BASE + EP_ACTIVATION)
                    .headers(bizPostHeaders(account).toHeaders())
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext ActivationOutcome(false, false, 0, "", "HTTP ${resp.code}")
                    }
                    val root = runCatching { JSONObject(text) }.getOrNull()
                        ?: return@withContext ActivationOutcome(false, false, 0, "", "响应不是 JSON")
                    if (root.optString("code") != OK_CODE) {
                        return@withContext ActivationOutcome(false, false, 0, "",
                            root.optString("desc").ifEmpty { "code=${root.optString("code")}" })
                    }
                    val d = root.optJSONObject("data")
                        ?: return@withContext ActivationOutcome(false, false, 0, "", "响应缺少 data 字段")
                    val hasRequiredFields =
                        d.has("alreadyActivated") || d.has("appliedInvitationCode")
                    if (!hasRequiredFields) {
                        return@withContext ActivationOutcome(false, false, 0, "", "响应 data 缺少必要字段")
                    }
                    val already = d.optBoolean("alreadyActivated", false)
                    ActivationOutcome(
                        ok = true,
                        alreadyActivated = already,
                        balance = numOrNull(d.opt("currentBalance"))?.toInt() ?: 0,
                        appliedCode = d.optString("appliedInvitationCode").orEmpty(),
                        message = if (already) "该账号已绑定过邀请码" else "邀请码已绑定",
                    )
                }
            } catch (e: Exception) {
                ActivationOutcome(false, false, 0, "", "${e.javaClass.simpleName}: ${e.message.orEmpty()}")
            }
        }

    /** 积分余额：可用 / 永久 / 今日，缺失为 -1。旧项目 LoomyClient.kt:712 pointsBalance。 */
    suspend fun pointsBalance(account: Account): Triple<Int, Int, Int>? =
        withContext(Dispatchers.IO) {
            val d = bizGet(account, EP_POINTS_RECORDS) ?: return@withContext null
            Triple(
                d.optInt("availableBalance", -1),
                d.optInt("balance", -1),
                d.optInt("dailyBalance", -1),
            )
        }

    /** 我的邀请码：code / 已用次数 / 上限。旧项目 LoomyClient.kt:786 invitationCodes。 */
    suspend fun invitationCodes(account: Account): List<Triple<String, Int, Int>> =
        withContext(Dispatchers.IO) {
            val d = bizGet(account, EP_INVITATION_CODES) ?: return@withContext emptyList()
            val arr = d.optJSONArray("list") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("inviteCode")
                if (code.isEmpty()) return@mapNotNull null
                Triple(code, o.optInt("usedCount", 0), o.optInt("maxUses", 0))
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
