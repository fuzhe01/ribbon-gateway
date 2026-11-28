package com.ribbon.gateway.ui

import com.ribbon.gateway.core.isNotWhitespace
import org.json.JSONObject
import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account

/**
 * 渠道登录弹窗。按 [Channel.loginKind] 选面板，成功后写入账号池。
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
            // 渠道换票要发网络，回调必须在协程里处理
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val browserUrl = loginUrlOf(channel)
            if (browserUrl.isEmpty()) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        channel.displayName + " 还没有配置网页登录地址",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else BrowserLoginPanel(
                channel = channel,
                url = browserUrl,
                useOAuthCallback = false,
                cookieValidator = oauthCookieValidator(channel),
                onResult = { result ->
                    if (result != null) {
                        scope.launch {
                            val account = resolveBrowserLogin(channel, result, channel.displayName)
                            if (account != null) {
                                saveAccount(context, account)
                                onDone()
                            } else {
                                android.widget.Toast.makeText(
                                    context,
                                    channel.displayName + " 登录失败：网页登录态换不到凭据，请确认已登录后重试",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.SMS -> {
            // LocalContext 必须在 Composable 作用域取，闭包里取会编译失败
            val context = LocalContext.current
            val smsProto = channel as? com.ribbon.gateway.channel.auth.SmsProtocol
            SmsLoginPanel(
                channel = channel,
                // 面板内部用协程执行，这里只传 suspend lambda
                onSendCode = { phone -> runCatching { sendSmsCode(channel, phone) } },
                onSubmit = { phone, code ->
                    runCatching { submitSmsLogin(channel, phone, code) }
                },
                onResult = { account ->
                    saveAccount(context, account)
                    onDone()
                },
                requiresCaptcha = smsProto?.requiresCaptcha == true,
                onCaptcha = { param -> smsProto?.setCaptchaParam(param) },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.DEVICE_CODE -> {
            val context = LocalContext.current
            DeviceCodeLoginPanel(
                channel = channel,
                onStart = {
                    runCatching {
                        val proto = channel as? com.ribbon.gateway.channel.auth.DeviceCodeProtocol
                            ?: error("${channel.displayName} 暂不支持设备码登录")
                        proto.start()
                    }
                },
                onResult = { account ->
                    saveAccount(context, account)
                    onDone()
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.NONE -> {
            onDismiss()
        }

        Channel.LoginKind.COOKIE -> {
            val context = LocalContext.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val url = loginUrlOf(channel)
            // 网页登录：弹内置浏览器，用户在页面里完成登录
            if (url.isEmpty()) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        channel.displayName + " 还没有配置网页登录地址",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else BrowserLoginPanel(
                channel = channel,
                url = url,
                useOAuthCallback = false,
                cookieValidator = oauthCookieValidator(channel),
                onResult = { result ->
                    if (result != null) {
                        scope.launch {
                            val account = resolveBrowserLogin(channel, result, channel.displayName)
                            if (account != null) {
                                saveAccount(context, account)
                                onDone()
                            } else {
                                android.widget.Toast.makeText(
                                    context,
                                    channel.displayName + " 登录失败：网页登录态换不到凭据，请确认已登录后重试",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            }
                        }
                    }
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.OAUTH -> {
            val context = LocalContext.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val proto = channel as? com.ribbon.gateway.channel.auth.OAuthProtocol
            var start by remember(channel.id) {
                androidx.compose.runtime.mutableStateOf<
                    com.ribbon.gateway.channel.auth.OAuthStart?>(null)
            }
            var startError by remember(channel.id) { mutableStateOf("") }
            var finishError by remember(channel.id) { mutableStateOf("") }
            var busy by remember(channel.id) { mutableStateOf(false) }
            // 换票失败过一次后，关窗直接关闭，不再触发第二次换票
            var finishTried by remember(channel.id) { mutableStateOf(false) }

            /** 换票。payload 为空表示 poll 型，由渠道自己轮询。失败原因显示在面板里。 */
            fun finish(payload: String?) {
                val p = proto ?: return
                if (busy) return
                busy = true
                finishTried = true
                finishError = ""
                scope.launch {
                    val result = runCatching { p.complete(payload) }
                    busy = false
                    val account = result.getOrNull()
                    if (account != null) {
                        saveAccount(context, account)
                        onDone()
                    } else {
                        val err = result.exceptionOrNull()
                        finishError = err?.message?.takeIf { it.isNotBlank() }
                            ?: "没有拿到登录凭据，请确认已在网页完成登录后重试"
                    }
                }
            }

            LaunchedEffect(channel.id) {
                if (proto == null) {
                    startError = channel.displayName + " 未实现授权登录协议"
                    return@LaunchedEffect
                }
                val result = runCatching { proto.start() }
                start = result.getOrNull()
                if (start == null) {
                    startError = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: "启动授权失败，请重试"
                }
            }

            val s = start
            when {
                startError.isNotEmpty() -> {
                    // 启动失败：Toast 具体原因后关窗，用户可重新点登录
                    LaunchedEffect(startError) {
                        android.widget.Toast.makeText(
                            context,
                            channel.displayName + " 登录失败：" + startError,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        onDismiss()
                    }
                }
                s == null -> BusyLoginPanel(
                    title = "登录 " + loginTitleOf(channel),
                    status = "正在准备授权…",
                    onDismiss = onDismiss,
                )
                else -> BrowserLoginPanel(
                    channel = channel,
                    url = s.authUrl,
                    useOAuthCallback = s.waitForCallback,
                    callbackPrefix = s.callbackPrefix,
                    // cookie 捕获先经渠道真实换票校验，访客态不交付
                    cookieValidator = oauthCookieValidator(channel),
                    busy = busy,
                    errorText = finishError,
                    onResult = { result -> finish(result) },
                    onDismiss = {
                        // poll 型渠道没有回调 URL，关页时必须换票；换票中不许关。
                        // cookie 捕获型（实现了 CookieLoginChannel）交付走 onResult，
                        // 关页只关窗，complete(null) 对它们只会失败。
                        if (busy) return@BrowserLoginPanel
                        val cookieCapture = com.ribbon.gateway.channel.auth
                            .CookieLoginChannel.of(channel) != null
                        if (!s.waitForCallback && !cookieCapture && !finishTried) {
                            finish(null)
                        } else {
                            onDismiss()
                        }
                    },
                )
            }
        }
    }
}

/** 弹窗标题：产品名 + 厂商/区服，同产品两区服靠它区分。 */
private fun loginTitleOf(channel: Channel): String =
    if (channel.vendor.isBlank()) channel.displayName
    else channel.displayName + " · " + channel.vendor

/**
 * OAUTH cookie 捕获的换票校验器。
 *
 * 实现了 CookieLoginChannel 的渠道用 loginFromCookie 真换票，换不到账号不交付；
 * 其余 poll 型渠道（complete 内部轮询）不做 cookie 校验，返回 null。
 */
private fun oauthCookieValidator(channel: Channel): ((String) -> Boolean)? {
    val impl = com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel) ?: return null
    return { raw ->
        kotlinx.coroutines.runBlocking {
            runCatching { impl.loginFromCookie(raw, channel.displayName) }.getOrNull() != null
        }
    }
}

/** 渠道登录入口 URL。默认用渠道的官网域名。 */
private fun loginUrlOf(channel: Channel): String {
    val domain = when (channel.id) {
        "trae" -> "https://www.trae.cn"
        "doubao" -> "https://www.doubao.com/chat/"
        "buddy" -> "https://copilot.tencent.com"
        "loomy" -> "https://loomyad.xunfei.cn"
        "raccoon" -> "https://xiaohuanxiong.com"
        "qoder" -> "https://qoder.com"
        "qodercn" -> "https://qoder.com.cn"
        "magicrew" -> "https://letsmagic.cn"
        "monkeycode" -> "https://monkeycode-ai.com/login"
        "astudio" -> "https://agent.xfyun.cn"
        "marvis" -> "https://yybadaccess.3g.qq.com"
        "codearts" -> "https://www.huaweicloud.com/codearts"
        "autoclaw" -> "https://autoglm.ai"
        "autoclaw-cn" -> "https://autoglm.cn"
        "minimax" -> "https://www.minimaxi.com"
        "zcode" -> "https://zcode.z.ai"
        "dumate" -> "https://dumate.baidu.com"
        "xfyun" -> "https://agent.xfyun.cn/xingchen-studio"
        "meoo" -> "https://meoo.com"
        "qwen_office" -> "https://qwenwork.cn"
        else -> ""
    }
    // vendor 是中文，不能拼域名
    return domain
}

/**
 * 浏览器登录回调的分发器。
 *
 * cookie 形态交给渠道自己换票，渠道没实现的走通用 cookie 解析；
 * 其余按 URL token 解析。
 */
private suspend fun resolveBrowserLogin(
    channel: Channel,
    payload: String,
    nickname: String,
): Account? {
    val cookieMode = com.ribbon.gateway.channel.auth.CookieCredential
        .looksLikeCookiePayload(payload) ||
        payload.contains("---STORAGE---") ||
        payload.contains("---REQUESTS---")
    if (!cookieMode) return parseBrowserLogin(channel, payload)

    val impl = com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel)
    if (impl != null) {
        // 渠道已经自己实现换票，拿不到凭据就是换票失败。
        // 不再回落到 accountFrom：那会把整串 cookie 塞进 accessToken，
        // 存出一个「能登录但对话必失败」的号。
        return impl.loginFromCookie(payload, nickname)
    }
    return com.ribbon.gateway.channel.auth.CookieCredential
        .accountFrom(channel, payload)
        ?: parseBrowserLogin(channel, payload)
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
    val extra = JSONObject()

    // CodeArts 续期需要 DPoP 三件套：refresh_token + code_verifier + 私钥 JWK。
    // 登录时就要生成并持久化，否则 refresh() 拿不到材料会跳过续期，
    // 凭据 2 小时后静默过期。
    if (channel.id == "codearts") {
        runCatching {
            val dpop = com.ribbon.gateway.channel.auth.DPop.generateKeyPair()
            val pkce = com.ribbon.gateway.channel.auth.DeviceCodeFlow.createPkce()
            extra.put("dpop_private_key_jwk", dpop.privateKeyJwk)
            extra.put("code_verifier", pkce.verifier)
            RLog.i("Login", "CodeArts DPoP 密钥对已生成")
        }.onFailure {
            RLog.e("Login", "CodeArts DPoP 生成失败，续期将不可用", it)
        }
    }

    return Account(
        uid = "login-${System.currentTimeMillis()}",
        provider = channel.id,
        nickname = channel.displayName,
        accessToken = token,
        extra = extra,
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
    // 新登录的号也要进自动续期队列，否则它永远不会被自动续期。
    runCatching {
        com.ribbon.gateway.store.AccountStore.get(context).armAutoRenew(account)
    }.onFailure { RLog.w("Login", "挂载自动续期失败：" + (it.message ?: "")) }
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
private suspend fun submitSmsLogin(
    channel: Channel,
    phone: String,
    code: String,
): com.ribbon.gateway.store.Account {
    val proto = smsProtocolOf(channel)
        ?: error("${channel.displayName} 暂不支持短信登录")
    return proto.submit(phone, code)
}


