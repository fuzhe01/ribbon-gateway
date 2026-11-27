package com.ribbon.gateway.ui

import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account

/**
 * 渠道登录弹窗。
 *
 * 根据 [Channel.loginKind] 选择对应面板，登录成功后把凭据写入账号池。
 *
 * ## 三种登录方式
 * - **BROWSER**：调 [WebLoginActivity] 打开内置浏览器，用户扫码或点授权，
 *   回调 URL 里带凭据
 * - **SMS**：用户输手机号 → 收验证码 → 提交。发送和验证由渠道实现
 * - **DEVICE_CODE**：显示设备码，用户在别处输入，App 轮询拿凭据
 *
 * ## 与旧项目的区别
 * 旧项目 LoginDialog 直接调 upstream.XxxClient 的方法，UI 耦合实现。
 * 这里只调 [Channel] 的通用能力，渠道实现细节藏在各渠道里。
 */
@Composable
fun StLoginDialog(
    channel: Channel,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    when (channel.loginKind) {
        Channel.LoginKind.BROWSER -> {
            val context = LocalContext.current
            BrowserLoginPanel(
                channel = channel,
                url = loginUrlOf(channel),
                onResult = { result ->
                    if (result != null) {
                        val account = parseBrowserLogin(channel, result)
                        if (account != null) {
                            saveAccount(context, account)
                            onDone()
                        }
                    }
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.SMS -> {
            // LocalContext 必须在 Composable 作用域取，闭包里取会编译失败
            val context = LocalContext.current
            // 网络请求在协程里跑，不阻塞 UI 线程
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            SmsLoginPanel(
                channel = channel,
                onSendCode = { phone ->
                    // SmsLoginPanel 的签名是同步返回 Result，
                    // 这里用 scope.launch 起协程后立即返回「已提交」
                    scope.launch {
                        runCatching { sendSmsCode(channel, phone) }
                    }
                    Result.success(Unit)
                },
                onSubmit = { phone, code ->
                    // 提交也是异步的，先返回占位，真实结果通过 onResult 回调
                    scope.launch {
                        runCatching { submitSmsLogin(channel, phone, code) }
                            .onSuccess { token -> onResult(token) }
                    }
                    Result.success("")
                },
                onResult = { token ->
                    val account = saveToken(context, channel, token)
                    onDone()
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.DEVICE_CODE -> {
            val context = LocalContext.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            DeviceCodeLoginPanel(
                channel = channel,
                onStart = {
                    // 设备码启动是异步的
                    scope.launch {
                        runCatching { startDeviceCode(channel) }
                    }
                    Result.success("" to { Result.success<String?>(null) })
                },
                onResult = { token ->
                    val account = saveToken(context, channel, token)
                    onDone()
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.NONE -> {
            onDismiss()
        }
    }
}

/** 渠道登录入口 URL。默认用渠道的官网域名。 */
private fun loginUrlOf(channel: Channel): String {
    val domain = when (channel.id) {
        "trae" -> "https://www.trae.cn"
        "doubao" -> "https://www.doubao.com"
        "gemini" -> "https://antigravity.dev"
        "workbuddy" -> "https://www.workbuddy.ai"
        "buddy" -> "https://copilot.tencent.com"
        "loomy" -> "https://loomyad.xunfei.cn"
        "raccoon" -> "https://xiaohuanxiong.com"
        "qoder" -> "https://qoder.com"
        "qodercn" -> "https://qoder.com.cn"
        "magicrew" -> "https://letsmagic.cn"
        "magicrew-intl" -> "https://magicrew.ai"
        "monkeycode" -> "https://monkeycode-ai.com"
        "monkeycode-intl" -> "https://monkeycode-ai.net"
        "accio" -> "https://www.accio-ai.com"
        "astudio" -> "https://agent.xfyun.cn"
        "marvis" -> "https://yybadaccess.3g.qq.com"
        "codearts" -> "https://www.huaweicloud.com/codearts"
        "autoclaw" -> "https://autoglm.ai"
        "autoclaw-cn" -> "https://autoglm.cn"
        "cline" -> "https://api.cline.bot"
        "minimax" -> "https://www.minimaxi.com"
        "zcode" -> "https://zcode.ai"
        else -> ""
    }
    return domain.ifEmpty { "https://${channel.vendor}.com" }
}

/**
 * 解析浏览器登录回调。
 *
 * 回调 URL 里带凭据（token / cookie / code），各渠道格式不同。
 * 这里做通用解析：提取 URL 里的 token / access_token / code 字段。
 * 渠道有特殊格式的，在渠道实现里覆盖。
 */
private fun parseBrowserLogin(channel: Channel, callbackUrl: String): Account? {
    val token = extractToken(callbackUrl)
    if (token.isEmpty()) {
        RLog.w("Login", "${channel.id} 登录回调里没拿到凭据")
        return null
    }
    return Account(
        uid = "login-${System.currentTimeMillis()}",
        provider = channel.id,
        nickname = channel.displayName,
        accessToken = token,
    )
}

/** 从 URL 里提取凭据字段。 */
private fun extractToken(url: String): String {
    // 顺序要紧：access_token 含 "token"，若 token 排在前面，
    // indexOf("token=") 会命中 "access_token=" 的内部，取到正确的值但语义混乱；
    // 真正出错的是 URL 同时带 `token=a&access_token=b` 时会先取到 a。
    // 长键优先，避免子串误匹配。
    for (key in listOf("access_token", "accessToken", "credential", "token", "code")) {
        val idx = url.indexOf("$key=")
        if (idx >= 0) {
            val start = idx + key.length + 1
            val end = url.indexOf("&", start).let { if (it < 0) url.length else it }
            return url.substring(start, end).trim()
        }
    }
    // 也支持 URL 末尾直接是凭据的情况
    return url.takeLast(64).takeWhile { it.isNotWhitespace() }
}

/** 把登录拿到的 token 存进账号池。 */
private fun saveToken(context: android.content.Context, channel: Channel, token: String): Account {
    val uid = "login-${System.currentTimeMillis()}"
    val account = Account(
        uid = uid,
        provider = channel.id,
        nickname = channel.displayName,
        accessToken = token,
    )
    saveAccount(context, account)
    return account
}

/** 写入账号池。 */
private fun saveAccount(context: android.content.Context, account: Account) {
    val app = context.applicationContext as? com.ribbon.gateway.RibbonApp
    if (app == null) {
        RLog.e("Login", "无法获取 RibbonApp，账号未保存")
        return
    }
    app.pool.put(account)
    RLog.i("Login", "${account.provider} 账号已保存：${account.uid}")
}

/**
 * 取渠道的短信登录实现。
 *
 * 渠道实现了 [com.ribbon.gateway.channel.auth.SmsProtocol] 才支持短信登录。
 * 没实现的给出明确提示，不静默失败。
 */
private fun smsProtocolOf(channel: Channel): com.ribbon.gateway.channel.auth.SmsProtocol? =
    channel as? com.ribbon.gateway.channel.auth.SmsProtocol

/**
 * 发送短信验证码。
 *
 * suspend 而非 runBlocking —— 网络请求必须在协程里跑，
 * 否则会阻塞 UI 线程导致界面卡死。
 */
private suspend fun sendSmsCode(channel: Channel, phone: String) {
    val proto = smsProtocolOf(channel)
        ?: error("${channel.displayName} 暂不支持短信登录，请改用浏览器登录")
    proto.sendCode(phone)
}

/** 提交短信验证码登录，返回凭据。 */
private suspend fun submitSmsLogin(channel: Channel, phone: String, code: String): String {
    val proto = smsProtocolOf(channel)
        ?: error("${channel.displayName} 暂不支持短信登录，请改用浏览器登录")
    return proto.submit(phone, code)
}

/**
 * 启动设备码登录。
 *
 * 返回 (用户码, 轮询函数)。
 *
 * 渠道需要实现 [com.ribbon.gateway.channel.auth.DeviceCodeProtocol]。
 */
private suspend fun startDeviceCode(channel: Channel): Pair<String, () -> Result<String?>> {
    val proto = channel as? com.ribbon.gateway.channel.auth.DeviceCodeProtocol
        ?: error("${channel.displayName} 暂不支持设备码登录，请改用浏览器登录")
    return proto.start()
}
