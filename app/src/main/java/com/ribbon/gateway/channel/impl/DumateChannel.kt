package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.RefreshCapability
import com.ribbon.gateway.channel.auth.CookieLoginChannel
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

/**
 * 百度 Dumate（搭子）。
 *
 * ## 端点
 *
 * | 用途 | 域名 | 路径 |
 * |---|---|---|
 * | 额度 | `dumate.baidu.com` | `/api/dumate/points/quota_overview` |
 * | 签到状态 | `dumate.baidu.com` | `/api/dumate/points/loginBonusInfo` |
 * | 签到领取 | `dumate.baidu.com` | `/api/dumate/points/loginBonus` |
 * | 换 token | `dumate.baidu.com` | `/api/dumate/app/token/get` |
 * | 对话 | `dumate-svc.baidu.com` | `/gateway/apis/v1/chat/completions` |
 * | 模型列表 | `dumate-svc.baidu.com` | `/gateway/apis/v1/models` |
 *
 * ## 鉴权
 * 双份：`Authorization: Bearer <token>` + `Cookie: <cookie>`
 * 另加 `X-Dumate-Client-Type: web`。
 *
 * ## 签到双端
 * 上游文案「每日签到双端领 500 积分」——
 * 移动端领 200，PC 端再领 300。这里只能领移动端那份。
 */
object DumateChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities,
    CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(
            daily = true,
            repeatable = false,
            activityScoped = false,
        ),
        refresh = RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 7L * 24 * 60 * 60 * 1000,
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        supportsModelList = true,
        creditUnit = "积分",
    )

    override val id = "dumate"
    override val displayName = "Dumate 搭子"
    override val vendor = "百度 · 搭子"
    override val brandColor = 0xFF2932E1
    override val loginKind = Channel.LoginKind.BROWSER
    override val defaultModel = "ernie-4.5"

    /** 网页端域名：额度 / 签到 / 换 token 都在这。可调参。 */
    private val WEB: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://dumate.baidu.com")

    /**
     * 对话网关域名。
     *
     * **与 WEB 不同**：对话走 svc 域名，额度签到走网页域名。
     * 混用会 404，所以走 authHost 键各改各的。
     */
    private val GATEWAY: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://dumate-svc.baidu.com")

    private val EP_CREDITS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/api/dumate/points/quota_overview")

    private val EP_CHECKIN_INFO: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/api/dumate/points/loginBonusInfo")

    private val EP_CHECKIN_CLAIM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/api/dumate/points/loginBonus")

    /** 换 token 走 K_EP_REFRESH。 */
    private val EP_TOKEN: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH,
            "/api/dumate/app/token/get")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT,
            "/gateway/apis/v1/chat/completions")

    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS,
            "/gateway/apis/v1/models")

    /** 业务成功码在 code 字段，0 = 成功。 */
    private const val OK_CODE = 0

    private fun webHeaders(account: Account): Map<String, String> = buildMap {
        put("Authorization", "Bearer " + account.accessToken)
        put("X-Dumate-Client-Type", "web")
        put("Accept", "application/json")
        // 上游要求同时带 Cookie —— 只带 Bearer 会 401
        val cookie = account.refreshToken.ifEmpty { account.accessToken }
        if (cookie.isNotEmpty()) put("Cookie", cookie)
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(GATEWAY + EP_CHAT)
                .headers(
                    mapOf(
                        "Authorization" to "Bearer " + account.accessToken,
                        "Content-Type" to "application/json",
                        "Accept" to "text/event-stream",
                        "X-Dumate-Client-Type" to "web",
                    ).toHeaders()
                )
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                val resp = Http.client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code,
                        kind = ErrorClassifier.classify(resp.code, err),
                        message = "HTTP " + resp.code + ": " + err.take(200),
                        raw = err,
                    )
                }
                val stream = resp.body?.byteStream()
                if (stream == null) {
                    resp.close()
                    return@withContext ChatResult.Failed(
                        code = resp.code, kind = ErrorKind.Unknown, message = "上游没有响应体",
                    )
                }
                ChatResult.Streaming(
                    stream = stream,
                    contentType = resp.header("Content-Type"),
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("Dumate", "对话请求失败", e)
                ChatResult.Failed(-1, ErrorKind.Unknown, e.message ?: "网络错误")
            }
        }
    }

    /**
     * 额度查询。
     *
     * 实测响应：
     * ```json
     * {"code":0,"success":true,"result":{
     *   "isSubscribed":false,
     *   "usedPoints":"10840.00","totalPoints":"11340.00",
     *   "incremental":[{"packageId":"...","usedPoints":"0.00",
     *     "totalPoints":"500.00","startDate":...,"expireDate":...,
     *     "packageType":"grant_point","source":"login_bonus",
     *     "status":"active","product":"dumate"}, ...]}}
     * ```
     *
     * 注意：
     * - 金额是**字符串**，要转 Double
     * - `incremental[]` 是分项包，`status` 有 active / used
     * - 顶层 `usedPoints` / `totalPoints` 是汇总，剩余 = total - used
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(WEB + EP_CREDITS)
            .headers(webHeaders(account).toHeaders())
            .get()
            .build()
        try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            if (o.optInt("code", -1) != OK_CODE) return@withContext null
            val r = o.optJSONObject("result") ?: return@withContext null

            val total = r.optString("totalPoints").toDoubleOrNull() ?: 0.0
            val used = r.optString("usedPoints").toDoubleOrNull() ?: 0.0
            val remain = (total - used).coerceAtLeast(0.0)

            val packages = mutableListOf<CreditPackage>()
            r.optJSONArray("incremental")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val pTotal = p.optString("totalPoints").toDoubleOrNull() ?: 0.0
                    val pUsed = p.optString("usedPoints").toDoubleOrNull() ?: 0.0
                    val pRemain = (pTotal - pUsed).coerceAtLeast(0.0)
                    if (pRemain <= 0) continue
                    val src = p.optString("source")
                    packages.add(
                        CreditPackage(
                            name = when (src) {
                                "login_bonus" -> "签到积分"
                                "growth_plan_2026_bonus" -> "活动奖励"
                                else -> src.ifEmpty { "积分包" }
                            },
                            remaining = pRemain,
                            total = pTotal,
                            used = pUsed,
                            unit = "积分",
                        )
                    )
                }
            }
            if (packages.isEmpty() && remain > 0) {
                packages.add(CreditPackage("可用积分", remain, total, used, "积分"))
            }
            Credits(total = remain, unit = "积分", packages = packages)
        } catch (e: Exception) {
            RLog.e("Dumate", "查询额度失败", e)
            null
        }
    }

    /**
     * 签到。
     *
     * ## 实测状态响应
     * ```json
     * {"code":0,"result":{"totalTimes":13,"totalPoints":6500,
     *  "hasIssued":true,
     *  "entranceText":"每日签到双端领 500 积分",
     *  "signInDays":["2026-11-16",...]}}
     * ```
     *
     * `hasIssued` = 今天是否已领。
     *
     * **该账号的 issuedToast 说明双端机制**：
     * 「今日已领取 200 积分，前往 PC 端可再领取 300 积分」
     * —— 移动端 200、PC 端 300，这里只能领移动端那份。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        // ① 查状态
        val infoReq = Request.Builder()
            .url(WEB + EP_CHECKIN_INFO)
            .headers(webHeaders(account).toHeaders())
            .get()
            .build()
        val infoResp = try {
            Http.client.newCall(infoReq).execute()
        } catch (e: java.io.IOException) {
            return@withContext CheckinResult.Failed(e.message ?: "网络错误")
        }
        val infoText = infoResp.body?.string().orEmpty()
        val infoCode = infoResp.code
        infoResp.close()
        if (infoCode !in 200..299) {
            return@withContext CheckinResult.Failed("查签到状态失败 HTTP " + infoCode)
        }
        val infoO = runCatching { JSONObject(infoText) }.getOrNull()
            ?: return@withContext CheckinResult.Failed("响应非 JSON")
        if (infoO.optInt("code", -1) != OK_CODE) {
            return@withContext CheckinResult.Failed("业务码 " + infoO.optInt("code"))
        }
        val info = infoO.optJSONObject("result") ?: return@withContext CheckinResult.Failed("响应缺少 result")
        if (info.optBoolean("hasIssued", false)) {
            return@withContext CheckinResult.AlreadyClaimed
        }

        // ② 领取
        val claimReq = Request.Builder()
            .url(WEB + EP_CHECKIN_CLAIM)
            .headers(webHeaders(account).toHeaders())
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val claimResp = try {
            Http.client.newCall(claimReq).execute()
        } catch (e: java.io.IOException) {
            return@withContext CheckinResult.Failed(e.message ?: "网络错误")
        }
        val claimText = claimResp.body?.string().orEmpty()
        val claimCode = claimResp.code
        claimResp.close()
        if (claimCode !in 200..299) {
            return@withContext CheckinResult.Failed("领取失败 HTTP " + claimCode)
        }
        val claimO = runCatching { JSONObject(claimText) }.getOrNull()
            ?: return@withContext CheckinResult.Failed("响应非 JSON")
        if (claimO.optInt("code", -1) != OK_CODE) {
            return@withContext CheckinResult.Failed(
                "业务码 " + claimO.optInt("code") + ": " + claimO.optString("message")
            )
        }
        // 领取响应里 result 可能是点数或对象，两种都试
        val result = claimO.opt("result")
        val gained = when (result) {
            is Number -> result.toDouble()
            is String -> result.toDoubleOrNull() ?: 0.0
            is JSONObject -> result.optDouble("points", 0.0)
            else -> 0.0
        }
        CheckinResult.Claimed(credit = gained, unit = "积分")
    }

    /**
     * 网页登录拿到的 cookie → 可用账号。
     *
     * 用 cookie 请求 `/api/dumate/app/token/get` 换 Bearer；
     * 整串 cookie 存进 refreshToken，对话与续期都要它。
     */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) {
            val clean = raw.substringBefore("---STORAGE---").trim()
            if (clean.isEmpty()) return@withContext null
            val probe = Account(
                uid = "dumate-probe",
                provider = id,
                nickname = "",
                accessToken = "",
                refreshToken = clean,
            )
            val token = runCatching { refresh(probe)?.accessToken.orEmpty() }
                .getOrDefault("")
            if (token.isEmpty()) return@withContext null
            val seed = cookieValue(clean, "bce-login-accountid")
                .ifEmpty { cookieValue(clean, "bce-login-userid") }
                .ifEmpty { cookieValue(clean, "BDUSS") }
                .ifEmpty { cookieValue(clean, "STOKEN") }
                .ifEmpty { clean }
            Account(
                uid = "dumate-" + sha256Prefix(seed),
                provider = id,
                nickname = nickname.ifEmpty { "搭子 " + sha256Prefix(clean).take(6) },
                accessToken = token,
                refreshToken = clean,
            )
        }

    /** 取 cookie 里某个键的值。 */
    private fun cookieValue(cookie: String, key: String): String {
        for (kv in cookie.split(";")) {
            val t = kv.trim()
            val i = t.indexOf('=')
            if (i <= 0) continue
            if (!t.substring(0, i).trim().equals(key, ignoreCase = true)) continue
            val v = t.substring(i + 1).trim()
            if (v.isNotEmpty()) return v
        }
        return ""
    }

    private fun sha256Prefix(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6).joinToString("") { "%02x".format(it) }

    /**
     * 续期。
     *
     * 端点：`/api/dumate/app/token/get`
     *
     * 上游用 Cookie 换新 token —— 与对话的 Bearer 体系分开。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val cookie = account.refreshToken.ifEmpty { account.accessToken }
        if (cookie.isEmpty()) {
            RLog.w("Dumate", "无 cookie，跳过续期")
            return@withContext null
        }
        val req = Request.Builder()
            .url(WEB + EP_TOKEN)
            .headers(
                mapOf(
                    "Cookie" to cookie,
                    "Accept" to "application/json",
                    "X-Dumate-Client-Type" to "web",
                ).toHeaders()
            )
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()
        if (code == 401 || code == 403) {
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        if (o.optInt("code", -1) != OK_CODE) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other(
                "业务码 " + o.optInt("code") + ": " + o.optString("message")
            )
        }
        val r = o.optJSONObject("result") ?: o
        val newToken = r.optString("token").ifEmpty { r.optString("accessToken") }
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 token")
        }
        account.copy(
            accessToken = newToken,
            issuedAtMs = TimeSource.millis(),
            authInvalid = false,
        )
    }

    // ── 成长计划任务 ──────────────────────────────────────────────────

    /** 成长计划任务。 */
    /** 成长计划任务。 */
    data class ActivityTask(
        val taskId: Int,
        val title: String,
        val subTitle: String,
        val groupName: String,
        val taskType: String,
        val rewardPoints: Int,
        val rewardDraws: Int,
        val done: Int,
        val repeat: Int,
        /** 这个任务出现在哪些终端的列表里。 */
        val sources: Set<String> = emptySet(),
    ) {
        /** 是否可自动上报。 */
        val automatable: Boolean
            get() = done < repeat && taskType in AUTOMATABLE_TYPES

        /** 上报时用哪个终端。优先 web。 */
        val reportSource: String
            get() = if ("web" in sources) "web" else sources.firstOrNull().orEmpty()

        companion object {
            /** 可自动上报的任务类型白名单。 */
            val AUTOMATABLE_TYPES = setOf(
                "QUERY_INPUT", "USE_SKILL", "CREATE_SCHEDULED_TASK",
                "FIRST_CREATE_SCHEDULED_TASK", "CODE_MODE",
                "MEDIA_SUITE_CREATION", "SUITE",
                "PC_PUSH", "MOBILE_PUSH",
            )

            /** 查询任务时要遍历的终端。 */
            val DEVICES = listOf("web", "pc", "android", "ios")
        }
    }

    /** 上报结果。 */
    data class TaskCompletion(
        val taskId: Int,
        val accepted: Boolean,
        val verified: Boolean,
        val message: String = "",
    )

    /**
     * 拉取成长计划任务列表。
     */
    /**
     * 拉取成长计划任务列表。
     *
     * 遍历 web / pc / android / ios 四个终端，按 task_id 合并：
     * 同一任务在不同终端进度可能不同，取进度高的那个，
     * 并把所有出现过的终端记进 sources。
     */
    suspend fun fetchActivityTasks(account: Account): List<ActivityTask>? =
        withContext(Dispatchers.IO) {
            val merged = LinkedHashMap<Int, ActivityTask>()
            var anySuccess = false
            for (dev in ActivityTask.DEVICES) {
                val root = activityCall(account, "tasks?device=" + dev, "GET", null)
                    ?: continue
                anySuccess = true
                val groups = root.optJSONArray("groups") ?: continue
                for (i in 0 until groups.length()) {
                    val g = groups.optJSONObject(i) ?: continue
                    val gname = g.optString("group_name")
                    val gcode = g.optString("group_code")
                    val tasks = g.optJSONArray("tasks") ?: continue
                    for (j in 0 until tasks.length()) {
                        val t = tasks.optJSONObject(j) ?: continue
                        val tid = t.optInt("task_id", 0)
                        if (tid == 0) continue
                        val done = t.optInt("completed_count", 0)
                        val old = merged[tid]
                        if (old == null) {
                            merged[tid] = ActivityTask(
                                taskId = tid,
                                title = t.optString("title"),
                                subTitle = t.optString("sub_title"),
                                groupName = gname.ifEmpty { gcode },
                                taskType = t.optString("task_type"),
                                rewardPoints = t.optInt("reward_points", 0),
                                rewardDraws = t.optInt("reward_count", 0),
                                done = done,
                                repeat = t.optInt("repeat_count", 1),
                                sources = setOf(dev),
                            )
                        } else {
                            merged[tid] = if (done > old.done) {
                                old.copy(
                                    done = done,
                                    repeat = t.optInt("repeat_count", 1),
                                    sources = old.sources + dev,
                                )
                            } else {
                                old.copy(sources = old.sources + dev)
                            }
                        }
                    }
                }
            }
            if (!anySuccess) null else merged.values.toList()
        }

    /**
     * 上报完成一个任务。
     *
     * 上报后回查进度，确认 done 真的增加了。
     */
    suspend fun completeTask(account: Account, task: ActivityTask): TaskCompletion =
        withContext(Dispatchers.IO) {
            if (!task.automatable) {
                val why = if (task.done >= task.repeat) "任务已完成" else "该任务类型不在自动白名单"
                return@withContext TaskCompletion(task.taskId, false, false, why)
            }
            val body = JSONObject()
                .put("task_id", task.taskId)
                .put("source", task.reportSource)
            activityCall(account, "task/complete", "POST", body)
                ?: return@withContext TaskCompletion(
                    task.taskId, false, false,
                    lastTaskError.ifEmpty { "上报请求失败" },
                )
            // 回查进度
            val current = fetchActivityTasks(account)
                ?.firstOrNull { it.taskId == task.taskId }
                ?: return@withContext TaskCompletion(
                    task.taskId, true, false, "上报已接受，但回查未找到该任务"
                )
            if (current.done <= task.done) {
                return@withContext TaskCompletion(
                    task.taskId, true, false,
                    "上报已接受，但进度未从 " + task.done + " 增加",
                )
            }
            TaskCompletion(task.taskId, true, true)
        }

    /**
     * 成长计划接口调用。返回 result 对象。
     */
    private fun activityCall(
        account: Account,
        path: String,
        method: String,
        body: JSONObject?,
    ): JSONObject? {
        val url = WEB + "/api/dumate/activity/growth-plan/" + path
        val builder = Request.Builder()
            .url(url)
            .headers(webHeaders(account).toHeaders())
        val req = if (method == "POST") {
            builder.post(
                (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType())
            ).build()
        } else {
            builder.get().build()
        }
        return try {
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            val o = runCatching { JSONObject(text) }.getOrNull()
            if (code !in 200..299) {
                lastTaskError = o?.optString("message").orEmpty().ifEmpty { "HTTP " + code }
                RLog.w("Dumate", "成长计划 " + path + " " + lastTaskError)
                return null
            }
            if (o == null) {
                lastTaskError = "响应不是 JSON"
                return null
            }
            if (o.optInt("code", -1) != OK_CODE) {
                lastTaskError = o.optString("message").orEmpty().ifEmpty {
                    "code=" + o.optInt("code")
                }
                RLog.w("Dumate", "成长计划 " + path + " " + lastTaskError)
                return null
            }
            lastTaskError = ""
            o.optJSONObject("result") ?: o
        } catch (e: Exception) {
            lastTaskError = e.message.orEmpty()
            RLog.e("Dumate", "成长计划 " + path + " 失败", e)
            null
        }
    }

    /** 最近一次成长计划调用的失败原因。成功时为空串。 */
    @Volatile
    var lastTaskError: String = ""
        private set
}
