package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.core.ifZero
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.TraeLogin
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * TRAE（字节跳动）。
 *
 * ## 端点
 * - 对话：`POST https://trae-api-cn.mchost.guru/api/agent/v3/llm_utils_chat`
 *
 * ## 关键约束（对照 pack.js 实测）
 * 1. **鉴权头**：`Authorization: Cloud-IDE-JWT <token>`（不是 Bearer！）
 *    + X-Cloudide-Token + X-Ide-Token + X-Uid + X-App-Id + X-Ide-Version 等一整套 SOLO 头
 * 2. **请求体 SOLO 变换**：stream:true + function:"solo_work_lite" + config_name
 *    + content 转 [{type:"text",text:...}] 数组 + tool_calls 的 function→function_call
 * 3. **响应是私有 SSE**：event:output / event:token_usage / event:done / event:error
 *    需要渠道内转换成 OpenAI chunk 再交出
 */
object TraeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol,
    com.ribbon.gateway.channel.auth.CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true, autoDailyGrant = true),
        // 实测续期成功：TokenExpireDuration = 1209600000ms = 14 天。
        // refresh_token 一次性，用掉即废。
        refresh = com.ribbon.gateway.channel.RefreshCapability(
            supported = true,
            oneShot = true,
            lifespanMs = 14L * 24 * 60 * 60 * 1000,
            renewAtPercent = 50,
        ),
        supportsCredits = true,
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "trae"
    override val displayName = "TRAE"
    override val vendor = "字节 · trae.cn"
    override val brandColor = 0xFF00BFA6
    /** 登录走 OAuth loopback：浏览器授权后回调 127.0.0.1 换票。 */
    override val loginKind = Channel.LoginKind.OAUTH
    override val defaultModel = "DeepSeek-V4-Flash-Official"

    /**
     * 对话网关。
     *
     * 可调参：上游换域名时用户改 `host` 即可，不必等 App 更新。
     * 默认值来自实测。
     */
    private val BASE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_HOST, "https://trae-api-cn.mchost.guru")

    private val EP_CHAT: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHAT, "/api/agent/v3/llm_utils_chat")

    /**
     * 用户成长接口域名。
     *
     * **与对话网关不同**：签到和额度都在 `api.trae.cn` 上，
     * 拿对话域名去请求会 404（实测三个端点全 404）。
     *
     * 这个走 `authHost` 而不是 `host` —— 同一个渠道两个域名，
     * 只有分开的键才能各改各的。
     */
    private val UG_HOST: String
        get() = ChannelTuning.str(id, ChannelTuning.K_AUTH_HOST, "https://api.trae.cn")

    /**
     * OAuth 域名。续期在 api.trae.com.cn，与 UG_HOST 也不同。
     *
     * 走 `stsHost`：命名沿用的是「凭证域名」语义，与 CodeArts 的 STS 同键。
     */
    private val OAUTH_HOST: String
        get() = ChannelTuning.str(id, ChannelTuning.K_STS, "https://api.trae.com.cn")

    /** 续期用的固定 client_id。上游换注册应用时改这里。 */
    private val CLIENT_ID: String
        get() = ChannelTuning.str(id, "clientId", "en1oxy7wnw8j9n")

    /** X-App-Id 用的上游应用 id（UUID 形态，不是渠道 id）。 */
    private val APP_ID: String
        get() = ChannelTuning.str(id, "appId", "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8")

    /** 续期请求的 UA，与对话不同。 */
    private val OAUTH_UA: String
        get() = ChannelTuning.str(id, ChannelTuning.K_UA, "Trae/0.1.52")

    /**
     * 对话请求的 UA。
     *
     * 用独立键 `ua.solo` 而不是共用 [ChannelTuning.K_UA]：
     * 对话认 SOLO 客户端、续期认 IDE 客户端，两个 UA 改一个不该影响另一个。
     */
    private val SOLO_UA: String
        get() = ChannelTuning.str(id, "ua.solo", "TRAE-SOLO/1.0")

    /** 市场端 UA（签到/额度那套头用它）。 */
    private val MARKET_UA: String
        get() = ChannelTuning.str(id, "ua.market", "VSCode 1.107.1 (TRAE SOLO CN)")

    /**
     * IDE 版本号。上游在三处校验它：X-Ide-Version / X-Market-Client-Id / App-Version。
     *
     * 三处必须是同一个值，所以共用一个键 —— 分开设会出现
     * 「X-Ide-Version 改了但 App-Version 没改」导致上游判定客户端伪造。
     */
    private val IDE_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_IDE_VERSION, "1.107.1")

    /** IDE 版本构建号。与 [IDE_VERSION] 配套，上游按它判新旧。 */
    private val IDE_VERSION_CODE: String
        get() = ChannelTuning.str(id, ChannelTuning.K_IDE_VERSION_CODE, "110701")

    /** 客户端平台版本，进 X-OS-Version。 */
    private val OS_VERSION: String
        get() = ChannelTuning.str(id, ChannelTuning.K_CLIENT_PLATFORM, "macOS 15.7.4")

    /** 设备 CPU 标识，进 X-Device-Cpu。 */
    private val DEVICE_CPU: String
        get() = ChannelTuning.str(id, "deviceCpu", "Apple M1")

    /** 系统类型，进 X-System-Type。 */
    private val SYSTEM_TYPE: String
        get() = ChannelTuning.str(id, "systemType", "macOS")

    private const val FUNCTION = "solo_work_lite"

    // ── 各端点路径（可调参，上游改版时用户不必等 App 更新）──────────

    private val EP_OAUTH: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_REFRESH,
            "/cloudide/api/v3/trae/oauth/ExchangeToken")

    private val EP_CREDITS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CREDITS,
            "/trae/api/v2/pay/ide_user_ent_usage")

    private val EP_CHECKIN_INFO: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_INFO,
            "/trae/api/v2/ug/checkin_credits/status")

    private val EP_CHECKIN_CLAIM: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_CHECKIN_CLAIM,
            "/trae/api/v2/ug/checkin_credits/claim")

    /** 模型列表路径（对话网关上，与额度/签到不同域）。 */
    private val EP_MODELS: String
        get() = ChannelTuning.str(id, ChannelTuning.K_EP_MODELS,
            "/api/ide/v1/batch_get_detail_param")

    /** 拉模型列表时上报的 function 分组名。 */
    private val TRAE_FUNCTIONS = arrayOf(
        "ui_builder_v2", "solo_coder", "chat_v3", "solo_builder", "builder_v3",
        "builder", "chat", "inline_chat", "git_ai", "custom_agent_generation",
        "utils", "code_reviewer", "code_review_summary", "solo_agent",
        "solo_agent_remote", "solo_work_remote", "solo_agent_lite",
        "solo_work_lite", "solo_design_lite", "solo_design_remote",
        "multimodal", "system_diagnosis",
    )

    /** 拉上游模型 id 列表：按 config_name 去重，跳过隐藏/关闭/非对话配置。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("functions", JSONArray(TRAE_FUNCTIONS))
            .put("agent_type", "")
            .put("current_config_info", JSONObject()
                .put("config_name", "").put("is_custom_model", false))
            .put("mode_type", 0)
            .put("access_type", 0)
            .put("ab_force_vids", "")
            .put("ab_autotest_advanced_mode", 0)
            .put("show_custom_model", true)
        try {
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(soloHeaders(account, "application/json").toHeaders())
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            val groups = root.optJSONArray("function_configs")
                ?: root.optJSONArray("FunctionConfigs")
                ?: return@withContext emptyList()
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<String>()
            for (i in 0 until groups.length()) {
                val g = groups.optJSONObject(i) ?: continue
                val list = g.optJSONArray("config_info_list")
                    ?: g.optJSONArray("ConfigInfoList") ?: continue
                for (j in 0 until list.length()) {
                    val c = list.optJSONObject(j) ?: continue
                    val usage = c.optString("usage")
                    if (usage.isNotEmpty() && usage != "chat_completion") continue
                    if (!c.optBoolean("config_switch", true)) continue
                    if (c.optBoolean("is_invisible_to_user", false)) continue
                    val name = c.optString("config_name")
                    if (name.isEmpty() || !seen.add(name)) continue
                    out.add(name)
                }
            }
            out
        } catch (e: Exception) {
            RLog.e("TRAE", "拉取模型列表失败", e)
            emptyList()
        }
    }

    /** SOLO 头：Cloud-IDE-JWT 而非 Bearer，加一整套设备指纹。 */
    private fun soloHeaders(account: Account, accept: String = "text/event-stream"): Map<String, String> {
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }
        val machineId = account.extra.optString("machine_id")
        val deviceId = account.extra.optString("device_id")
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", accept)
            put("User-Agent", SOLO_UA)
            put("Authorization", "Cloud-IDE-JWT ${account.accessToken}")
            put("X-Cloudide-Token", account.accessToken)
            put("X-Ide-Token", account.accessToken)
            put("X-Uid", uid)
            put("X-App-Id", APP_ID)
            put("X-App-Version", "default")
            put("X-Ide-Version", IDE_VERSION)
            put("X-Ide-Version-Code", IDE_VERSION_CODE)
            put("X-App-Version-Code", IDE_VERSION_CODE)
            put("X-Ide-Version-Type", "stable")
            put("X-Device-Type", "macos")
            put("X-OS-Version", OS_VERSION)
            put("X-Device-Brand", "Apple")
            put("X-Device-Cpu", DEVICE_CPU)
            put("X-System-Type", SYSTEM_TYPE)
            put("X-Request-Id", uuidV4())
            put("Request-Traffic-Type", "prod")
            if (machineId.isNotEmpty()) put("X-Machine-Id", machineId)
            if (deviceId.isNotEmpty()) put("X-Device-Id", deviceId)
            if (account.enterpriseId.isNotEmpty()) put("X-Tenant-Id", account.enterpriseId)
        }
    }

    /** 请求体 SOLO 变换：content 转数组、tool_calls 改 function_call、加 function/config_name。 */
    private fun transformBody(body: JSONObject): JSONObject {
        val out = JSONObject(body.toString())
        out.put("stream", true)
        out.put("function", FUNCTION)
        val model = out.optString("model")
        val baseModel = if (model.contains("__")) model.split("__")[0] else model
        out.put("config_name", baseModel.ifEmpty { defaultModel })
        out.put("model", baseModel.ifEmpty { defaultModel })

        // content 转 [{type:"text",text:...}] 数组
        val msgs = out.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until msgs.length()) {
            val msg = msgs.getJSONObject(i)
            val content = msg.opt("content")
            if (content is String) {
                msg.put("content", JSONArray().put(JSONObject().put("type", "text").put("text", content)))
            }
            // assistant 的 tool_calls：function → function_call
            if (msg.optString("role") == "assistant") {
                val tcs = msg.optJSONArray("tool_calls")
                if (tcs != null) {
                    for (j in 0 until tcs.length()) {
                        val tc = tcs.getJSONObject(j)
                        val fn = tc.optJSONObject("function")
                        if (fn != null) {
                            tc.put("function_call", fn)
                            tc.remove("function")
                        }
                    }
                }
            }
        }
        return out
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val url = "$BASE$EP_CHAT"
        val soloBody = transformBody(body)
        val raw = soloBody.toString().toByteArray(Charsets.UTF_8)
        val req = Request.Builder()
            .url(url)
            .headers(soloHeaders(account).toHeaders())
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
                // TRAE 返回私有 SSE，需要转成 OpenAI 格式再交出
                val openAiStream = convertSoloToOpenAi(respBody.byteStream(), soloBody.optString("model"))
                ChatResult.Streaming(
                    stream = openAiStream,
                    contentType = "text/event-stream",
                    headers = resp.headers.toMap(),
                )
            } catch (e: Exception) {
                RLog.e("TRAE", "请求失败", e)
                ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
            }
        }
    }

    /**
     * 把 TRAE 的私有 SSE 转成 OpenAI chunk 格式。
     *
     * SOLO 事件：
     * - event:output data:{"response":"增量","reasoning_content":"思考增量"}
     * - event:token_usage data:{"prompt_tokens":N,"completion_tokens":M}
     * - event:done data:{"finish_reason":"stop"}
     * - event:error data:{"code":4008,"message":"..."}
     */
    private fun convertSoloToOpenAi(stream: InputStream, model: String): InputStream {
        val parser = SseParser()
        val chunks = mutableListOf<String>()
        val id = "chatcmpl-trae-${System.currentTimeMillis()}"
        val created = System.currentTimeMillis() / 1000

        for (event in parser.parse(stream)) {
            when (event.type) {
                "output" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
                    val delta = JSONObject()
                    data.optString("response").takeIf { it.isNotEmpty() }?.let { delta.put("content", it) }
                    data.optString("reasoning_content").takeIf { it.isNotEmpty() }?.let { delta.put("reasoning_content", it) }
                    if (delta.length() > 0) {
                        val chunk = JSONObject()
                            .put("id", id).put("object", "chat.completion.chunk")
                            .put("created", created).put("model", model)
                            .put("choices", JSONArray().put(JSONObject()
                                .put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)))
                        chunks.add("data: $chunk\n\n")
                    }
                }
                "done" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull()
                    val reason = data?.optString("finish_reason", "stop") ?: "stop"
                    val chunk = JSONObject()
                        .put("id", id).put("object", "chat.completion.chunk")
                        .put("created", created).put("model", model)
                        .put("choices", JSONArray().put(JSONObject()
                            .put("index", 0).put("delta", JSONObject()).put("finish_reason", reason)))
                    chunks.add("data: $chunk\n\n")
                    chunks.add("data: [DONE]\n\n")
                }
                "error" -> {
                    val data = runCatching { JSONObject(event.data) }.getOrNull()
                    val msg = data?.optString("message", "上游错误") ?: "上游错误"
                    val err = JSONObject().put("error", JSONObject()
                        .put("message", msg).put("type", "upstream_error"))
                    chunks.add("data: $err\n\n")
                    chunks.add("data: [DONE]\n\n")
                }
            }
        }
        return ByteArrayInputStream(chunks.joinToString("").toByteArray(Charsets.UTF_8))
    }

    /**
     * 续期。
     *
     * 端点：`POST https://api.trae.com.cn/cloudide/api/v3/trae/oauth/ExchangeToken`
     *
     * **域名是 api.trae.com.cn** —— 与额度/签到的 api.trae.cn、
     * 对话的 trae-api-cn.mchost.guru 都不同。三个域名三套用途，拿错就 404。
     *
     * 请求：
     * ```json
     * {"ClientID":"en1oxy7wnw8j9n","RefreshToken":"xxx",
     *  "ClientSecret":"-","UserID":""}
     * ```
     *
     * 实测响应（2026-11-27）：
     * ```json
     * {"Result":{"ClientID":"...","RefreshExpireAt":...,
     *   "RefreshToken":"VphZblT4...","Token":"eyJhbGciOiJSUzI1...",
     *   "TokenExpireAt":1797005024172,
     *   "TokenExpireDuration":1209600000,"UserJwt":"..."}}
     * ```
     * [TokenExpireDuration] = 1209600000 毫秒 = 14 天。
     *
     * ## 时间字段三种形态
     * - `TokenExpireAt` > 1e12 → 已经是毫秒
     * - `TokenExpireAt` > 0 → 秒，要乘 1000
     * - `TokenExpireDuration` → 剩余毫秒数，加到当前时间
     *
     * 三种都要处理，否则算出的过期时间可能差 1000 倍。
     *
     * ## refresh_token 一次性
     * 提交即作废。但**不能在发请求前标记已消耗** ——
     * 连接都没建立就抛异常时票没发出去，此时标记会让用户被误报要求重登。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            RLog.w("TRAE", "无 refresh_token，跳过续期")
            return@withContext null
        }
        val body = JSONObject()
            .put("ClientID", CLIENT_ID)
            .put("RefreshToken", rt)
            .put("ClientSecret", "-")
            .put("UserID", "")
            .toString()

        val req = Request.Builder()
            .url(OAUTH_HOST + EP_OAUTH)
            .headers(
                mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to OAUTH_UA,
                ).toHeaders()
            )
            .post(body.toRequestBody("application/json".toMediaType()))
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
            throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("续期被拒 HTTP " + code)
        }
        if (code !in 200..299) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP " + code)
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val r = o.optJSONObject("Result") ?: o.optJSONObject("result")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 Result")
        val newToken = r.optString("Token")
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 Token")
        }
        val now = TimeSource.millis()
        val expireAt = r.optLong("TokenExpireAt", 0L)
        val expireDur = r.optLong("TokenExpireDuration", 0L)
        val expMs = when {
            expireAt > 1_000_000_000_000L -> expireAt
            expireAt > 0 -> expireAt * 1000
            expireDur > 0 -> now + expireDur
            else -> account.expiresAtMs
        }
        account.copy(
            accessToken = newToken,
            refreshToken = r.optString("RefreshToken").ifEmpty { rt },
            expiresAtMs = expMs,
            issuedAtMs = now,
            authInvalid = false,
        )
    }

    /**
     * OAuth 登录协议。
     *
     * [TraeLogin] 内部持有本次登录的 state / traceId / 回调端口，
     * 所以整个渠道共用一个实例，不能每次调用新建。
     */
    private val oauth: OAuthProtocol by lazy { TraeLogin.oauthProtocol() }

    /** 打开授权页，返回授权地址与本机回调前缀。 */
    override suspend fun start(): OAuthStart = oauth.start()

    /** 用回调 URL（或网页登录态）换账号。 */
    override suspend fun complete(payload: String?): Account? = oauth.complete(payload)

    /** cookie 兜底入口：网页登录态 → GetRefreshToken → ExchangeToken。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) { TraeLogin.loginFromWebPayload(raw) }

    /**
     * 积分余额。
     *
     * 端点：GET /trae/api/v2/pay/ide_user_ent_usage
     * 用 SOLO 头（Cloud-IDE-JWT）认证。
     */
    override suspend fun credits(account: Account): Credits? = withContext(Dispatchers.IO) {
        val url = UG_HOST + EP_CREDITS
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }
        val headers = checkinHeaders(uid, account.accessToken)
        // **POST 且必须带 body**：GET 会 404。实测确认。
        val body = JSONObject()
            .put("require_usage", true)
            .put("req_source", 2)
            .toString()
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers.toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext null
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            // 业务码在顶层 code，0 = 成功
            if (o.optInt("code", -1) != 0) return@withContext null

            // 实测结构：
            // {"total_balance":837.69,
            //  "balance_summary":[{"source":1,"total_balance":837.69}],
            //  "usage_summary":{"consumed_amount":262.31,"total_amount":1100,
            //                   "consumption_ratio":0.238},
            //  "user_entitlement_pack_list":[{"display_desc":"免费",...}]}
            val total = o.optDouble("total_balance", -1.0)
            if (total < 0) return@withContext null

            val used = o.optJSONObject("usage_summary")?.optDouble("consumed_amount", 0.0) ?: 0.0
            val cap = o.optJSONObject("usage_summary")?.optDouble("total_amount", 0.0) ?: 0.0

            val packages = mutableListOf<CreditPackage>()
            packages.add(
                CreditPackage(
                    name = "账户余额",
                    remaining = total,
                    total = if (cap > 0) cap else total + used,
                    used = used,
                    unit = "credit",
                )
            )
            // 权益包：额度在 entitlement_base_info.quota.credits_limit，已用在本项 usage.credits_amount
            o.optJSONArray("user_entitlement_pack_list")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val base = item.optJSONObject("entitlement_base_info") ?: continue
                    val limit = base.optJSONObject("quota")?.optDouble("credits_limit", 0.0) ?: 0.0
                    if (limit <= 0) continue
                    val pkgUsed = item.optJSONObject("usage")?.optDouble("credits_amount", 0.0) ?: 0.0
                    val name = base.optString("display_desc")
                        .ifEmpty { item.optString("display_desc") }
                        .ifEmpty { "资源包" }
                    packages.add(
                        CreditPackage(
                            name = name,
                            remaining = (limit - pkgUsed).coerceAtLeast(0.0),
                            total = limit,
                            used = pkgUsed,
                            unit = "credit",
                        )
                    )
                }
            }
            Credits(total = total, unit = "credit", packages = packages)
        } catch (e: Exception) {
            RLog.e("TRAE", "查询积分失败", e)
            null
        }
    }

    /**
     * 每日签到。
     *
     * 端点（都在 api.trae.cn 上，**全部 POST**）：
     * - POST /trae/api/v2/ug/checkin_credits/status 查状态
     * - POST /trae/api/v2/ug/checkin_credits/claim 领取
     *
     * 实测响应：{"checked_in":true,"code":0,"credits":100,
     *           "did_checked_in":true,"enable":true,"extra_credits":100}
     * 字段是**顶层**的，不在 data 里。
     *
     * 签到需要一套市场端头（traeCheckinHeaders），从 userId 派生
     * deviceId / marketUserId / sessionId / traceId / requestId。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val uid = account.uid.ifEmpty { account.extra.optString("uid") }
            if (uid.isEmpty()) return@withContext CheckinResult.NotEligible("缺少 uid，无法派生设备标识")

            val headers = checkinHeaders(uid, account.accessToken)

            // ① 查签到状态。**POST** 不是 GET（GET 会 404）。
            // 实测响应：
            // {"checked_in":true,"code":0,"credits":100,"did_checked_in":true,
            //  "enable":true,"extra_credits":100,"message":"success"}
            val statusUrl = UG_HOST + EP_CHECKIN_INFO
            val statusReq = Request.Builder()
                .url(statusUrl)
                .headers(headers.toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val statusResp = Http.client.newCall(statusReq).execute()
            val statusText = statusResp.body?.string().orEmpty()
            val statusCode = statusResp.code
            statusResp.close()
            if (statusCode !in 200..299) {
                return@withContext CheckinResult.Failed("查状态失败 HTTP " + statusCode)
            }
            val statusO = runCatching { JSONObject(statusText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (statusO.optInt("code", -1) != 0) {
                return@withContext CheckinResult.Failed("业务码 " + statusO.optInt("code"))
            }

            // 字段是**顶层**的，不在 data 里
            val enable = statusO.optBoolean("enable", false)
            val checkedIn = statusO.optBoolean("checked_in", false)
            val streak = statusO.optInt("streak_days", 0)

            if (!enable) {
                return@withContext CheckinResult.NotEligible("该账号未开通签到")
            }
            if (checkedIn) {
                return@withContext CheckinResult.AlreadyClaimed
            }

            // ② 领取
            val claimUrl = UG_HOST + EP_CHECKIN_CLAIM
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(headers.toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed(
                    "领取失败 HTTP " + claimCode + ": " + claimText.take(150)
                )
            }
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val bizCode = claimO.optInt("code", -1)
            if (bizCode == 9074) {
                return@withContext CheckinResult.NotEligible(
                    claimO.optString("message").ifEmpty { "签到人数过多，请稍后再试" }
                )
            }
            if (bizCode != 0) {
                return@withContext CheckinResult.Failed(
                    "业务码 " + bizCode + ": " + claimO.optString("message")
                )
            }
            // did_checked_in = 本次是否真的签上了（false 表示之前已签）
            if (!claimO.optBoolean("did_checked_in", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            // credits 是本次获得的基础额度，extra_credits 是额外奖励
            val gained = claimO.optDouble("credits", 0.0) +
                claimO.optDouble("extra_credits", 0.0)
            CheckinResult.Claimed(credit = gained, unit = "credit")
        } catch (e: Exception) {
            RLog.e("TRAE", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /**
     * TRAE 市场端签到头。
     *
     * 对照 pack.js 的 traeCheckinHeaders。从 userId 派生
     * deviceId / marketUserId / sessionId，生成 traceId 和 requestId。
     */
    private fun checkinHeaders(uid: String, token: String): Map<String, String> {
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", "*/*")
            put("Accept-Encoding", "gzip, deflate")
            put("Accept-Language", "zh-CN")
            put("User-Agent", MARKET_UA)
            put("Authorization", "Cloud-IDE-JWT $token")
            put("X-Market-Client-Id", "VSCode $IDE_VERSION")
            put("X-Market-User-Id", deriveMarketUserId(uid))
            put("X-User-Region", "CN")
            put("X-Device-Id", deriveDeviceId15(uid))
            put("X-Lgw-Req-Sdk-Type", "3")
            put("Package-Type", "stable_cn")
            put("X-Lscbd-Aid", "787976")
            put("X-Lscbd-Platform", "windows")
            put("App-Version", IDE_VERSION)
            put("X-Tt-Trace-Id", "00-${randomHex(16)}-01")
            put("Vscode-Sessionid", deriveSessionId(uid))
            put("X-Request-Id", uuidV4())
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "no-cors")
            put("Sec-Fetch-Site", "none")
        }
    }

    /**
     * 确定性字节流：SHA-256("${salt}:${seed} + counter")，每 32 字节一轮。
     *
     * 对照 pack.js 的 seededStream。用于从 uid 派生设备标识，
     * 同 uid 每次派生出的值一致。
     */
    private fun seededStream(seed: String, salt: String, nbytes: Int): ByteArray {
        val prefix = "$salt:$seed"
        val result = ByteArray(nbytes)
        var filled = 0
        var counter = 0
        while (filled < nbytes) {
            val counterBuf = intArrayOf(
                (counter shr 24) and 0xFF,
                (counter shr 16) and 0xFF,
                (counter shr 8) and 0xFF,
                counter and 0xFF,
            )
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(prefix.toByteArray(Charsets.UTF_8) + ByteArray(counterBuf.size) { counterBuf[it].toByte() })
            for (b in digest) {
                if (filled >= nbytes) break
                result[filled++] = b
            }
            counter++
        }
        return result
    }

    /** 派生 15 位数字设备 ID。 */
    private fun deriveDeviceId15(uid: String): String {
        val bs = seededStream(uid, "devid", 15)
        return bs.joinToString("") { (it % 10).toString() }
    }

    /** 派生市场用户 ID（UUID 格式）。 */
    private fun deriveMarketUserId(uid: String): String {
        val bs = seededStream(uid, "market", 16).copyOf(16)
        bs[6] = (bs[6].toInt() and 15 or 64).toByte()
        bs[8] = (bs[8].toInt() and 63 or 128).toByte()
        val hex = bs.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    /** 派生会话 ID（64 位 hex）。 */
    private fun deriveSessionId(uid: String): String {
        val bs = seededStream(uid, "sess", 32)
        return bs.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** 随机 hex 字符串。 */
    private fun randomHex(n: Int): String {
        val buf = ByteArray((n + 1) / 2)
        java.security.SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(n)
    }

    /** UUID v4。 */
    private fun uuidV4(): String {
        val buf = ByteArray(16)
        java.security.SecureRandom().nextBytes(buf)
        buf[6] = (buf[6].toInt() and 0x0F or 0x40).toByte()
        buf[8] = (buf[8].toInt() and 0x3F or 0x80).toByte()
        return "${hex(buf, 0, 4)}-${hex(buf, 4, 2)}-${hex(buf, 6, 2)}-${hex(buf, 8, 2)}-${hex(buf, 10, 6)}"
    }

    private fun hex(buf: ByteArray, start: Int, len: Int): String {
        return (0 until len).joinToString("") { "%02x".format(buf[start + it].toInt() and 0xFF) }
    }
}
