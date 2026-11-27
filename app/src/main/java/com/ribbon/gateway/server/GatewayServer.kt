package com.ribbon.gateway.server

import kotlinx.coroutines.runBlocking
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.AccountPool
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * 本地 OpenAI 兼容网关。
 *
 * ## 职责边界
 * - **收**：HTTP 请求（ServerSocket）
 * - **鉴权**：API Key 校验
 * - **分发**：按路径交给对应的 handler
 * - **回**：写响应
 *
 * 不做的事：路由选号（那是 [Router] 的）、上游转发（那是 [Forwarder] 的）、
 * 模型表聚合（那是 [ModelCatalog] 的）。
 *
 * ## 与旧项目的区别
 * 旧项目（`GatewayServer` 3673 行）把 HTTP 服务、路由、转发、统计、模型表、限流
 * 全塞在一个类里。这里拆成四个：
 * - [GatewayServer]：只收请求、鉴权、分发
 * - [Router]：选账号、熔断、会话粘性
 * - [Forwarder]：转发到上游、SSE 拆帧、错误归一
 * - [ModelCatalog]：模型表聚合与缓存
 */
class GatewayServer(
    private val pool: AccountPool,
    private val router: Router,
    private val forwarder: Forwarder,
    private val runtime: GatewayRuntime = GatewayRuntime(),
    private val port: Int = 8790,
    private val bindAddress: String = "127.0.0.1",
    private val apiKey: () -> String = { "" },
) {
    companion object {
        /** 请求体上限 32MB。超出直接 413，不读进内存。 */
        const val MAX_BODY_BYTES = 32L * 1024 * 1024

        /** 最大失败重试次数上限。 */
        const val MAX_ATTEMPTS_LIMIT = 10

        /** 默认请求超时（毫秒）。 */
        const val DEFAULT_REQUEST_TIMEOUT_MS = 120_000L

        /**
         * 串行发车用的锁。
         *
         * 按 渠道+模型 分桶：只对声明 serializeUpstream 的渠道生效，
         * 同一渠道同一模型排队，避免撞上游并发限流。
         */
        private val serialLocks =
            java.util.concurrent.ConcurrentHashMap<
                String, java.util.concurrent.locks.ReentrantLock
            >()

        fun serializeLockOf(provider: String, model: String): java.util.concurrent.locks.ReentrantLock {
            val key = provider + "/" + model
            return serialLocks.computeIfAbsent(key) {
                java.util.concurrent.locks.ReentrantLock()
            }
        }

        /**
         * 最大重试次数。从偏好读取，未设时用默认值。
         *
         * 与旧项目 GatewayServer 一致：这是**故障转移**时的重试次数，
         * 不是单次请求的超时。
         */
        val maxAttempts: Int
            get() = com.ribbon.gateway.data.StrategyPrefs.maxAttempts

        /**
         * 请求超时（毫秒）。
         *
         * 控制单次上游请求的最长等待时间。流式响应不受此约束
         * （已在 OkHttp 的 readTimeout 里单独设了 60s）。
         */
        val requestTimeoutMs: Long
            get() = com.ribbon.gateway.data.StrategyPrefs.requestTimeoutMs

        /** 保存最大重试次数。 */
        fun saveMaxAttempts(ctx: android.content.Context, v: Int) {
            com.ribbon.gateway.data.StrategyPrefs.setMaxAttempts(
                ctx, v.coerceIn(1, MAX_ATTEMPTS_LIMIT))
        }

        /** 保存请求超时。 */
        fun saveRequestTimeout(ctx: android.content.Context, ms: Long) {
            com.ribbon.gateway.data.StrategyPrefs.setRequestTimeoutSec(
                ctx, (ms / 1000).coerceAtLeast(1))
        }

        /**
         * 模型名 → 渠道 id。
         *
         * 用于日志页显示请求实际走的渠道。裸名时返回空串（路由时才知道）。
         */
        fun providerOfModel(model: String): String {
            val idx = model.indexOf('/')
            if (idx > 0) return model.substring(0, idx)
            return ""
        }

        /** 清空模型缓存。路由组变更后调用。 */
        fun invalidateModelsCache() {
            // 当前 ModelCatalog 无持久缓存，无需清理
        }
    }

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        runtime.markStarting(port)
        Thread({
            try {
                val ss = ServerSocket(port, 50, java.net.InetAddress.getByName(bindAddress))
                serverSocket = ss
                runtime.markRunning(port)
                RLog.i("Gateway", "监听 $bindAddress:$port")
                while (running) {
                    val socket = ss.accept()
                    executor.execute { handle(socket) }
                }
            } catch (e: Exception) {
                if (running) RLog.e("Gateway", "服务异常", e)
            }
        }, "gateway-accept").start()
    }

    fun stop() {
        runtime.markStopping()
        running = false
        runCatching { serverSocket?.close() }
        executor.shutdownNow()
    }

    fun isRunning(): Boolean = running

    private fun handle(socket: Socket) {
        socket.soTimeout = 30_000
        socket.use { s ->
            val input = BufferedInputStream(s.getInputStream())
            val output = BufferedOutputStream(s.getOutputStream())
            try {
                // 读请求行
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val rawPath = parts[1]
                val path = rawPath.split("?")[0]
                val query = rawPath.substringAfter("?", "")

                // 读请求头
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx <= 0) continue
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[name] = value
                }

                // 鉴权（/v1/ 下的路由需要 API Key）
                val routePath = if (path.length > 1 && path.endsWith("/")) path.dropLast(1) else path
                if (routePath.startsWith("/v1/") && !authorized(headers)) {
                    writeJson(output, 401, errorJson("invalid_api_key", "缺少或错误的 API Key"))
                    return
                }

                // 读请求体。上限 32MB：恶意大 Content-Length 会直接 OOM。
                val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                if (contentLength > MAX_BODY_BYTES) {
                    writeJson(output, 413, errorJson("payload_too_large",
                        "请求体 $contentLength 字节超过上限 $MAX_BODY_BYTES"))
                    return
                }
                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength.toInt())
                    var read = 0
                    while (read < buf.size) {
                        val n = input.read(buf, read, buf.size - read)
                        if (n < 0) break
                        read += n
                    }
                    String(buf, Charsets.UTF_8)
                } else ""

                // 分发
                route(method, routePath, body, output, headers, query)
            } catch (e: Exception) {
                RLog.e("Gateway", "处理请求失败", e)
                runCatching { writeJson(output, 500, errorJson("internal", e.message ?: "error")) }
            }
        }
    }

    private fun route(
        method: String, path: String, body: String,
        out: BufferedOutputStream, headers: Map<String, String>, query: String,
    ) {
        when {
            path == "/v1/chat/completions" && method == "POST" -> {
                // 解析请求体
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json == null) {
                    writeJson(out, 400, errorJson("invalid_request", "请求体不是合法 JSON"))
                    return
                }
                // 取模型名
                val modelRaw = json.optString("model")
                if (modelRaw.isEmpty()) {
                    writeJson(out, 400, errorJson("invalid_request", "缺少 model 字段"))
                    return
                }
                // 会话标识（用于粘性路由）
                val sessionKey = headers["x-session-id"].orEmpty()
                // 路由选号
                val resolution = router.resolve(modelRaw, sessionKey)
                if (resolution.candidates.isEmpty()) {
                    // provider 为 null = 没有任何渠道能提供这个模型 → 404；
                    // provider 非空 = 渠道存在但账号全不可用 → 503，别报 404。
                    if (resolution.provider == null) {
                        writeJson(out, 404, errorJson("model_not_found", "没有渠道提供模型「$modelRaw」"))
                    } else {
                        writeJson(out, 503, errorJson("no_available_account",
                            "渠道「${resolution.provider}」没有可用账号"))
                    }
                    return
                }
                // 策略和计数器 key 都来自路由组：组内共用一个轮询计数器，
                // 不同组互不干扰。没有组时传 null，pick 内按 FAILOVER 处理。
                var account = router.pick(
                    candidates = resolution.candidates,
                    sessionKey = sessionKey,
                    strategy = resolution.group?.strategy,
                    groupKey = resolution.group?.id.orEmpty(),
                ) ?: run {
                    writeJson(out, 503, errorJson("no_available_account", "所有账号均不可用"))
                    return
                }

                // 并发限流：占槽位。
                //
                // 三条限制来自 StrategyPrefs（全局并发 / 单账号并发 / 最小间隔）。
                // 全为 0 时 tryAcquire 立即返回 true，开销只是一次 CAS。
                //
                // 占不到就换下一个候选账号 —— 硬等会让客户端超时，换号更快。
                val gate = com.ribbon.gateway.data.Gate.gate
                var gateKey = com.ribbon.gateway.data.Gate.key(account.provider, account.uid)
                var acquired = gate.tryAcquire(gateKey)
                if (!acquired) {
                    for (alt in resolution.candidates) {
                        if (alt.uid == account.uid && alt.provider == account.provider) continue
                        if (!alt.isUsable()) continue
                        val altKey = com.ribbon.gateway.data.Gate.key(alt.provider, alt.uid)
                        if (gate.tryAcquire(altKey)) {
                            account = alt
                            gateKey = altKey
                            acquired = true
                            break
                        }
                    }
                }
                if (!acquired) {
                    // 所有候选都占不到槽位 → 429。
                    // 不用 503：那会让客户端以为服务坏了；429 才表示「稍后重试」。
                    writeJson(out, 429, errorJson("rate_limited", "并发已满，请稍后重试"))
                    // 本机没排上队，属于 WARN 不是上游故障
                    runtime.recordRequest(
                        RequestRecord(
                            provider = resolution.provider.orEmpty(),
                            model = resolution.model,
                            ok = false,
                            promptTokens = 0L, completionTokens = 0L,
                            cachedTokens = 0L, totalTokens = 0L,
                            elapsedMs = 0L,
                            error = "并发已满",
                            accountKey = account.provider + "/" + account.uid,
                            groupName = resolution.group?.name.orEmpty(),
                            detail = "并发已满，请稍后重试",
                            localIncomplete = true,
                        )
                    )
                    runtime.addLog("并发已满 " + resolution.model + " uid=" + account.uid.take(8))
                    return
                }
                // 槽位必须释放，用 finally 保证上游异常/客户端断开都不漏 ——
                // 漏一次就永久占死一个槽位，跑久了并发上限会归零。
                // 串行锁的声明必须在 try 之外：Kotlin 的 try 是块作用域，
                // try 内声明的局部变量在 finally 里不可见。
                var serialLock: java.util.concurrent.locks.ReentrantLock? = null
                try {
                    // 找渠道实现
                    val channel = com.ribbon.gateway.channel.ChannelRegistry.byId(account.provider)
                        as? com.ribbon.gateway.channel.ChatChannel
                    if (channel == null) {
                        writeJson(out, 501, errorJson("not_implemented",
                            "渠道「${account.provider}」不支持对话"))
                        return
                    }
                    // 模型名写回：用户可能写 provider/model 或友好名，
                    // 上游只认真实模型 id —— Router 解析出的 resolution.model 必须覆盖。
                    json.put("model", resolution.model)
                    // 声明串行发车的渠道，同模型必须排队，否则撞上游并发限流
                    serialLock = if (channel.serializeUpstream) {
                        serializeLockOf(account.provider, resolution.model)
                    } else null
                    serialLock?.lock()
                    // 转发到上游（Forwarder 是 suspend，在线程里用 runBlocking 桥接）
                    val startedAt = com.ribbon.gateway.core.TimeSource.millis()
                    val flightId = runtime.beginInFlight(
                        providerId = account.provider,
                        model = resolution.model,
                        accountUid = account.uid,
                        streaming = json.optBoolean("stream", false),
                        requestedModel = modelRaw,
                        groupId = resolution.group?.id.orEmpty(),
                    )
                    val outcome = runBlocking {
                        forwarder.forward(channel, account, json, out)
                    }
                    runtime.endInFlight(
                        flightId,
                        if (outcome.ok) InFlightOutcome.SUCCEEDED else InFlightOutcome.FAILED,
                        outcome.reason,
                    )
                    val elapsed = com.ribbon.gateway.core.TimeSource.millis() - startedAt

                    // 记请求记录：内存列表 + 每日汇总持久化
                    val rec = RequestRecord(
                        provider = account.provider,
                        model = resolution.model,
                        ok = outcome.ok,
                        promptTokens = 0L,
                        completionTokens = 0L,
                        cachedTokens = 0L,
                        totalTokens = 0L,
                        elapsedMs = elapsed,
                        atMs = startedAt,
                        error = if (outcome.ok) "" else outcome.reason,
                        accountKey = account.provider + "/" + account.uid,
                        groupName = resolution.group?.name.orEmpty(),
                        detail = outcome.reason,
                        account = account.nickname.ifEmpty { account.uid },
                        localIncomplete = !outcome.ok && outcome.httpCode == 502 &&
                            outcome.reason.contains("读取上游"),
                    )
                    runtime.recordRequest(rec)
                    com.ribbon.gateway.data.DailyLogStore.record(
                        provider = account.provider,
                        model = resolution.model,
                        ok = outcome.ok,
                        elapsedMs = elapsed,
                    )
                    // 原始日志：请求走哪个渠道、哪个账号、耗时多少
                    runtime.addLog(
                        (if (outcome.ok) "OK" else "FAIL") + " " +
                            account.provider + "/" + resolution.model +
                            " uid=" + account.uid.take(8) +
                            " " + elapsed + "ms" +
                            if (outcome.reason.isEmpty()) "" else " " + outcome.reason
                    )
                    // 对话失败原因写进 ChannelErrors，账号卡据此显示
                    if (!outcome.ok && outcome.reason.isNotEmpty()) {
                        com.ribbon.gateway.channel.ChannelErrors.reportFor(
                            account.provider, account.uid,
                            com.ribbon.gateway.channel.ChannelErrors.CHAT,
                            outcome.reason,
                        )
                    }
                } finally {
                    gate.release(gateKey)
                    serialLock?.unlock()
                }
            }
            path == "/v1/models" && method == "GET" -> {
                // 从 ModelCatalog 汇总所有已知模型。
                // 这里给的是 OpenAI 兼容的 /v1/models 形状，
                // 客户端（如各种 IDE 插件）靠它列模型。
                val arr = org.json.JSONArray()
                for (key in com.ribbon.gateway.data.ModelCatalog.allKeys()) {
                    arr.put(JSONObject().put("id", key).put("object", "model"))
                }
                writeJson(out, 200, JSONObject().put("object", "list").put("data", arr))
            }
            path == "/healthz" || path == "/" || path == "/health" -> {
                writeJson(out, 200, JSONObject().put("status", if (running) "ok" else "degraded"))
            }
            else -> writeJson(out, 404, errorJson("not_found", "未知路径 $path"))
        }
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val expected = apiKey()
        if (expected.isEmpty()) return true
        val auth = headers["authorization"].orEmpty()
        val bearer = if (auth.startsWith("Bearer ", ignoreCase = true)) auth.substring(7).trim() else ""
        val direct = headers["x-api-key"].orEmpty().trim()
        val exp = expected.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), exp) ||
            MessageDigest.isEqual(direct.toByteArray(Charsets.UTF_8), exp)
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeJson(out: BufferedOutputStream, status: Int, json: JSONObject) {
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val head = ("HTTP/1.1 $status ${statusText(status)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.write(payload)
        out.flush()
    }

    private fun errorJson(type: String, message: String): JSONObject =
        JSONObject().put("error", JSONObject()
            .put("message", message)
            .put("type", type)
            .put("param", JSONObject.NULL)
            .put("code", type))

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 413 -> "Payload Too Large"
        500 -> "Internal Server Error"; 501 -> "Not Implemented"
        503 -> "Service Unavailable"
        else -> "Unknown"
    }
}
