package com.ribbon.gateway.ui

import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.ui.screen.channels.ChTextButton

/**
 * 从 URL 取 host。
 */
private fun hostOf(url: String): String = runCatching {
    java.net.URI(url).host.orEmpty()
}.getOrDefault("")

/**
 * 三种登录面板。
 *
 * 1. **浏览器登录** —— 弹内置浏览器（WebLoginActivity），用户扫码或点授权
 * 2. **手机号短信登录** —— 用户输手机号 → 收验证码 → 提交
 * 3. **设备码登录** —— 显示一个码，用户在别处输入，轮询拿凭据
 *
 * 不提供「粘贴凭证」—— 粘贴的凭据来源不明、无法验证有效性，
 * 而且格式各渠道不同，界面上做一堆粘贴框比直接登录更乱。
 */

/** 弹窗标题：产品名 + 厂商/区服，同产品两区服靠它区分。 */
private fun loginTitleOf(channel: Channel): String =
    if (channel.vendor.isBlank()) channel.displayName
    else channel.displayName + " · " + channel.vendor

/**
 * 浏览器登录面板。
 *
 * 调 [WebLoginActivity.start] 打开内置浏览器，用户完成授权后回调。
 */
@Composable
fun BrowserLoginPanel(
    channel: Channel,
    url: String,
    onResult: (String?) -> Unit,
    onDismiss: () -> Unit,
    /** true 从回调 URL 取 code，false 从 WebView 取 cookie。 */
    useOAuthCallback: Boolean = false,
    /** 回调前缀。OAuth loopback 用渠道自己的地址，其余用 ribbon://login。 */
    callbackPrefix: String = "ribbon://login",
    /** cookie 捕获的换票校验；返回 false 表示还没登录成功，页面保持打开。 */
    cookieValidator: ((String) -> Boolean)? = null,
    /** 换票进行中（complete 轮询期间为 true），期间「关闭」变为「取消」，点击放弃登录。 */
    busy: Boolean = false,
    /** 换票失败原因，显示在面板里供重试。 */
    errorText: String = "",
    /** 授权 URL 的 state，WebView 回调归属校验用。 */
    expectState: String = "",
    /** 上游会重写 state：校验放宽为包含/后缀匹配。 */
    stateOverwrittenByUpstream: Boolean = false,
    /** true = poll 型：只开网页，禁止 hook/自动点击/头捕获，关页由渠道自己轮询换票。 */
    pollOnly: Boolean = false,
) {
    var status by remember { mutableStateOf("正在打开内置浏览器…") }
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("登录 ${loginTitleOf(channel)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (errorText.isNotEmpty()) {
                    Text(
                        errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    onClick = {
                        val activity = context as? Activity
                        if (activity == null) {
                            status = "无法获取 Activity 上下文"
                            return@Button
                        }
                        status = "正在跳转…"
                        // 有真实回调前缀走 loopback 拦截；poll 型（前缀空）只开网页，
                        // 换票由弹窗「关闭」触发 complete(null) 轮询，不做 cookie 探测
                        if (useOAuthCallback && callbackPrefix.isNotEmpty()) {
                            WebLoginActivity.start(
                                host = activity,
                                url = url,
                                title = channel.displayName,
                                callbackPrefix = callbackPrefix,
                                expectState = expectState,
                                stateOverwrittenByUpstream = stateOverwrittenByUpstream,
                                onResult = { result ->
                                    if (result != null) {
                                        status = "正在完成登录…"
                                        onResult(result)
                                    } else {
                                        status = "未拿到凭据，请重试"
                                    }
                                },
                            )
                        } else if (useOAuthCallback) {
                            // poll 型：交系统浏览器完成授权（内置 WebView 会被上游风控拦成白屏），
                            // App 内只等用户回来后点「完成登录」触发 complete(null) 轮询。
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(url),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                                status = "已在系统浏览器打开授权页，完成后回到这里点「完成登录」"
                            }.onFailure {
                                status = "没有可用的浏览器：" + (it.message ?: "")
                            }
                        } else {
                            WebLoginActivity.startCookieLogin(
                                host = activity,
                                url = url,
                                title = channel.displayName,
                                cookieDomain = com.ribbon.gateway.channel.auth.CookieCredential
                                    .cookieDomainOf(channel.id).ifEmpty { hostOf(url) },
                                validator = cookieValidator,
                                onCaptured = { result ->
                                    if (result != null && result.isNotEmpty()) {
                                        status = "正在确认登录状态…"
                                        onResult(result)
                                    } else {
                                        status = "未拿到凭据，请确认已登录后重试"
                                    }
                                },
                            )
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (busy) "正在完成登录…" else "打开浏览器") }
                // poll 型：授权在系统浏览器完成，回来点这个按钮换票
                if (pollOnly) {
                    ChTextButton(
                        text = "复制授权链接",
                        onClick = {
                            runCatching {
                                val cm = context.getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                cm.setPrimaryClip(
                                    android.content.ClipData.newPlainText("授权链接", url))
                                status = "链接已复制，可粘到任意浏览器打开"
                            }
                        },
                    )
                }
            }
        },
        confirmButton = {
            if (pollOnly && !busy) {
                TextButton(onClick = { onResult(null) }) { Text("完成登录") }
            } else {
                TextButton(onClick = onDismiss) { Text(if (busy) "取消" else "关闭") }
            }
        },
        dismissButton = {
            // 清除内置浏览器全部登录态（cookie + WebStorage），换账号重登用
            TextButton(onClick = {
                runCatching {
                    val cm = android.webkit.CookieManager.getInstance()
                    cm.removeAllCookies(null)
                    cm.flush()
                }
                runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
                status = "已清除内置浏览器的登录态，可以重新登录"
            }) { Text("清除登录态") }
        },
    )
}

/**
 * 手机号短信登录面板。
 *
 * 流程：输入手机号 → 点发送 → 输入验证码 → 点登录。
 *
 * 实际的短信发送和验证逻辑由各渠道的 `SmsLogin` 实现提供，
 * 这里只做 UI 编排。渠道没有短信登录能力时不显示这个面板。
 */
@Composable
fun SmsLoginPanel(
    channel: Channel,
    onSendCode: suspend (phone: String) -> Result<Unit>,
    onSubmit: suspend (phone: String, code: String) -> Result<com.ribbon.gateway.store.Account>,
    onResult: (com.ribbon.gateway.store.Account) -> Unit,
    onDismiss: () -> Unit,
    /** 渠道是否需要图形验证码。 */
    requiresCaptcha: Boolean = false,
    /** 滑块验证结果写回渠道。 */
    onCaptcha: (String) -> Unit = {},
) {
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var captcha by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("请输入手机号") }
    var statusBad by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手机号登录 ${loginTitleOf(channel)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 手机号输入
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    label = { Text("手机号") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 验证码输入
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it },
                    label = { Text("验证码") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                // 状态
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusBad) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                )
                // 网络请求在协程里跑，不阻塞 UI 线程
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                var sending by remember { mutableStateOf(false) }
                var submitting by remember { mutableStateOf(false) }
                // 需要图形验证码的渠道，发码前必须先有滑块结果
                if (requiresCaptcha) {
                    OutlinedTextField(
                        value = captcha,
                        onValueChange = { captcha = it; onCaptcha(it) },
                        label = { Text("滑块验证结果（captcha_param）") },
                        supportingText = {
                            Text("在官网登录页完成滑块验证后，把验证结果参数粘贴到这里")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 发送验证码
                    Button(
                        onClick = {
                            if (sending) return@Button
                            if (requiresCaptcha && captcha.isBlank()) {
                                status = "请先完成滑块验证并填入结果"
                                statusBad = true
                                return@Button
                            }
                            sending = true
                            status = "正在发送…"
                            statusBad = false
                            scope.launch {
                                onSendCode(phone)
                                    .onSuccess { status = "验证码已发送"; statusBad = false }
                                    .onFailure { status = it.message ?: "发送失败"; statusBad = true }
                                sending = false
                            }
                        },
                        enabled = phone.length >= 11 && !sending &&
                            (!requiresCaptcha || captcha.isNotBlank()),
                    ) { Text(if (sending) "发送中…" else "发送验证码") }
                    // 提交
                    Button(
                        onClick = {
                            if (submitting) return@Button
                            submitting = true
                            status = "正在登录…"
                            statusBad = false
                            scope.launch {
                                onSubmit(phone, code)
                                    .onSuccess { onResult(it) }
                                    .onFailure { status = it.message ?: "登录失败"; statusBad = true }
                                submitting = false
                            }
                        },
                        enabled = code.length > 0 && !submitting,
                    ) { Text(if (submitting) "登录中…" else "登录") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 设备码轮询总时长上限。 */
private const val DEVICE_POLL_TIMEOUT_MS = 10 * 60_000L

/** 设备码轮询连续返回 null 的轮数上限。 */
private const val DEVICE_POLL_MAX_NULL_ROUNDS = 120

/**
 * 设备码登录面板。
 *
 * 显示一个用户码，用户在别处（网页或客户端）输入这个码，
 * App 轮询拿凭据。
 *
 * 轮询逻辑由渠道的 `DeviceCodeLogin` 实现提供，这里只做 UI。
 */
@Composable
fun DeviceCodeLoginPanel(
    channel: Channel,
    onStart: suspend () -> Result<com.ribbon.gateway.channel.auth.DeviceCodeSession>,
    onResult: (com.ribbon.gateway.store.Account) -> Unit,
    onDismiss: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("正在生成设备码…") }
    var statusBad by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var session by remember {
        mutableStateOf<com.ribbon.gateway.channel.auth.DeviceCodeSession?>(null)
    }
    // onStart 是 suspend 函数，onClick 是普通 lambda，必须在协程里调
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 同一 session 同时只有一个 poll 在跑：轮询循环与「完成登录」按钮共用它互斥
    val pollMutex = remember { kotlinx.coroutines.sync.Mutex() }

    // 进面板自动生成设备码，不用用户再点一次
    LaunchedEffect(Unit) {
        starting = true
        onStart()
            .onSuccess { s ->
                code = s.userCode
                session = s
                status = "等待授权…"
                statusBad = false
            }
            .onFailure { status = it.message ?: "启动失败"; statusBad = true }
        starting = false
    }

    // 轮询必须在 @Composable 上下文里启动，不能塞进按钮回调
    // （onStart 的 onSuccess 闭包不是 Composable 作用域）。
    // 轮询终止条件：连续 N 轮返回 null 或总时长超限即停，提示重新生成。
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        val deadline = System.currentTimeMillis() + DEVICE_POLL_TIMEOUT_MS
        var nullRounds = 0
        while (true) {
            if (System.currentTimeMillis() >= deadline ||
                nullRounds >= DEVICE_POLL_MAX_NULL_ROUNDS
            ) {
                status = "等待超时，请重新生成设备码"
                statusBad = true
                return@LaunchedEffect
            }
            val result = if (pollMutex.tryLock()) {
                try { runCatching { s.poll() } } finally { pollMutex.unlock() }
            } else {
                // 「完成登录」按钮正在查：本轮跳过，不并发打同一 session
                kotlinx.coroutines.delay(500)
                continue
            }
            val account = result.getOrNull()
            if (account != null) {
                status = "登录成功"
                onResult(account)
                return@LaunchedEffect
            }
            // 终止型错误必须显示出来，否则界面一直停在等待
            val err = result.exceptionOrNull()
            if (err != null) {
                status = err.message ?: "轮询失败"
                statusBad = true
                return@LaunchedEffect
            }
            nullRounds++
            kotlinx.coroutines.delay((s.intervalSec.coerceAtLeast(1)) * 1000L)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设备码登录 ${loginTitleOf(channel)}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 设备码显示
                Card(
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            code,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            "请在其它设备上输入此码",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                // 状态
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusBad) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                )
                // 授权页入口：内置浏览器打开，登录态留在本 App 可被捕获
                session?.let { s ->
                    if (s.verifyUrl.isNotEmpty()) {
                        ChTextButton(
                            text = "打开授权页",
                            onClick = {
                                val activity = context as? Activity
                                if (activity == null) {
                                    status = "无法获取 Activity 上下文"
                                    statusBad = true
                                    return@ChTextButton
                                }
                                WebLoginActivity.start(
                                    host = activity,
                                    url = s.verifyUrl,
                                    title = channel.displayName,
                                    callbackPrefix = "",
                                    pollOnly = true,
                                    onResult = { },
                                )
                            },
                        )
                    }
                }
                Button(
                    onClick = {
                        if (starting) return@Button
                        starting = true
                        scope.launch {
                            onStart()
                                .onSuccess { s ->
                                    code = s.userCode
                                    session = s
                                    status = "等待用户输入…"
                                    statusBad = false
                                }
                                .onFailure { status = it.message ?: "启动失败"; statusBad = true }
                            starting = false
                        }
                    },
                    enabled = !starting,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (starting) "生成中…" else "重新生成设备码") }
            }
        },
        confirmButton = {
            // 有会话：按钮是「完成登录」，用户在授权页完成后点它立即换票；没有会话是「取消」
            val s = session
            if (s != null) {
                Button(onClick = {
                    scope.launch {
                        if (!pollMutex.tryLock()) {
                            // 轮询循环正在查，等它出结果即可
                            status = "正在查询授权结果…"
                            statusBad = false
                            return@launch
                        }
                        val r = try { runCatching { s.poll() } } finally { pollMutex.unlock() }
                        val a = r.getOrNull()
                        if (a != null) {
                            status = "登录成功"
                            statusBad = false
                            onResult(a)
                        } else {
                            // 终态错误（拒绝/过期）与「还没好」分开显示
                            val err = r.exceptionOrNull()
                            status = err?.message?.takeIf { it.isNotBlank() }
                                ?: "还没拿到授权结果，请在授权页完成登录后再点"
                            statusBad = true
                        }
                    }
                }) { Text("完成登录") }
            } else {
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/**
 * 等待提示面板。授权地址还没拿到时显示，可关闭。
 */
@Composable
fun BusyLoginPanel(title: String, status: String, onDismiss: () -> Unit = {}) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(status, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
