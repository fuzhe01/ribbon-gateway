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
 * 对照用户要求：
 * 1. **浏览器登录** —— 弹内置浏览器（WebLoginActivity），用户扫码或点授权
 * 2. **手机号短信登录** —— 用户输手机号 → 收验证码 → 提交
 * 3. **设备码登录** —— 显示一个码，用户在别处输入，轮询拿凭据
 *
 * 不提供「粘贴凭证」—— 粘贴的凭据来源不明、无法验证有效性，
 * 而且格式各渠道不同，界面上做一堆粘贴框比直接登录更乱。
 */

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
) {
    var status by remember { mutableStateOf("正在打开内置浏览器…") }
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("登录 ${channel.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                Button(
                    onClick = {
                        val activity = context as? Activity
                        if (activity == null) {
                            status = "无法获取 Activity 上下文"
                            return@Button
                        }
                        status = "正在跳转…"
                        if (useOAuthCallback) {
                            WebLoginActivity.start(
                                host = activity,
                                url = url,
                                title = channel.displayName,
                                callbackPrefix = callbackPrefix,
                                onResult = { result ->
                                    if (result != null) {
                                        status = "登录成功"
                                        onResult(result)
                                    } else {
                                        status = "未拿到凭据，请重试"
                                    }
                                },
                            )
                        } else {
                            WebLoginActivity.startCookieLogin(
                                host = activity,
                                url = url,
                                title = channel.displayName,
                                cookieDomain = com.ribbon.gateway.channel.auth.CookieCredential
                                    .cookieDomainOf(channel.id).ifEmpty { hostOf(url) },
                                onCaptured = { result ->
                                    if (result != null && result.isNotEmpty()) {
                                        status = "已获取登录凭据"
                                        onResult(result)
                                    } else {
                                        status = "未拿到凭据，请确认已登录后重试"
                                    }
                                },
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("打开浏览器") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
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
        title = { Text("手机号登录 ${channel.displayName}") },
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
                        label = { Text("图形验证码结果") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 发送验证码
                    Button(
                        onClick = {
                            if (sending) return@Button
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
                        enabled = phone.length >= 11 && !sending,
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
    var session by remember {
        mutableStateOf<com.ribbon.gateway.channel.auth.DeviceCodeSession?>(null)
    }
    // onStart 是 suspend 函数，onClick 是普通 lambda，必须在协程里调
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 轮询必须在 @Composable 上下文里启动，不能塞进按钮回调
    // （onStart 的 onSuccess 闭包不是 Composable 作用域）。
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        while (true) {
            val result = runCatching { s.poll() }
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
            kotlinx.coroutines.delay((s.intervalSec.coerceAtLeast(1)) * 1000L)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设备码登录 ${channel.displayName}") },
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
                // 授权页入口：用户必须进到 verifyUrl 才能确认设备码
                session?.let { s ->
                    if (s.verifyUrl.isNotEmpty()) {
                        ChTextButton(
                            text = "打开授权页",
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.content.Intent.ACTION_VIEW,
                                            android.net.Uri.parse(s.verifyUrl),
                                        )
                                    )
                                }.onFailure {
                                    status = "打开授权页失败：" + (it.message ?: "")
                                    statusBad = true
                                }
                            },
                        )
                    }
                }
                Button(
                    onClick = {
                        scope.launch {
                        onStart()
                            .onSuccess { s ->
                                code = s.userCode
                                session = s
                                status = "等待用户输入…"
                                statusBad = false
                            }
                            .onFailure { status = it.message ?: "启动失败"; statusBad = true }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("生成设备码") }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/**
 * 等待提示面板。授权地址还没拿到时显示。
 */
@Composable
fun BusyLoginPanel(title: String, status: String) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(title) },
        text = { Text(status, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {},
    )
}

/**
 * 账号密码登录面板。
 *
 * 只给支持密码换票的渠道用（monkeycode）。密码只进请求体，
 * 不写日志、不进错误消息。
 */
@Composable
fun PasswordLoginPanel(
    channel: Channel,
    onSubmit: suspend (email: String, password: String) -> Result<com.ribbon.gateway.store.Account>,
    onResult: (com.ribbon.gateway.store.Account) -> Unit,
    onDismiss: () -> Unit,
    /** 提供时显示「改用浏览器登录」，给不想输密码的用户一条退路。 */
    onUseBrowser: (() -> Unit)? = null,
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("请输入账号和密码") }
    var statusBad by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("账号登录 ${channel.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("邮箱") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation =
                        androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                onUseBrowser?.let {
                    ChTextButton(
                        text = "改用浏览器登录",
                        onClick = it,
                    )
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusBad) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = email.isNotBlank() && password.isNotEmpty() && !busy,
                onClick = {
                    busy = true
                    status = "正在登录…"
                    statusBad = false
                    scope.launch {
                        onSubmit(email, password)
                            .onSuccess { onResult(it) }
                            .onFailure { status = it.message ?: "登录失败"; statusBad = true }
                        busy = false
                    }
                },
            ) { Text(if (busy) "登录中…" else "登录") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") }
        },
    )
}
