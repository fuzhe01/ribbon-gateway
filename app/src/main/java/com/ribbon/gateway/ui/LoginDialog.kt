package com.ribbon.gateway.ui

import com.ribbon.gateway.core.isNotWhitespace
import org.json.JSONObject
import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
            val qoderLogin = if (channel.id == "qoder" || channel.id == "qodercn") {
                remember(channel.id) { com.ribbon.gateway.channel.impl.QoderChannel.startLogin() }
            } else {
                null
            }
            // 渠道换票要发网络，回调必须在协程里处理
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            // init 失败时不渲染登录面板，直接提示后关闭。
            // 不用 early return —— 那会让 Composable 提前退出，
            // 以后这里加别的 UI 就会踩坑。
            val browserUrl = qoderLogin?.second ?: loginUrlOf(channel)
            if (qoderLogin == null && (channel.id == "qoder" || channel.id == "qodercn")) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        "登录初始化失败，请检查网络后重试",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else if (browserUrl.isEmpty()) {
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
                useOAuthCallback = qoderLogin != null,
                onResult = { result ->
                    if (result != null) {
                        scope.launch {
                            val account = if (qoderLogin != null) {
                                // Qoder: 从回调 URL 取 code + state，再换 token
                                val cbCode = queryParam(result, "code")
                                val cbState = queryParam(result, "state").ifEmpty { qoderLogin.first }
                                if (cbCode.isEmpty()) {
                                    RLog.w("Login", "Qoder 回调缺少 code")
                                    null
                                } else {
                                    com.ribbon.gateway.channel.impl.QoderChannel.exchangeLoginCode(
                                        code = cbCode,
                                        state = cbState,
                                        nickname = channel.displayName,
                                    )
                                }
                            } else {
                                resolveBrowserLogin(channel, result, channel.displayName)
                            }
                            if (account != null) {
                                saveAccount(context, account)
                                onDone()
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
            // 支持密码换票的渠道（monkeycode）默认走账号密码，不弹浏览器
            val pwdProto = channel as? com.ribbon.gateway.channel.impl.MonkeyCodeChannel
            var useBrowser by remember(channel.id) { mutableStateOf(pwdProto != null) }
            if (url.isEmpty() && !useBrowser) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        channel.displayName + " 还没有配置网页登录地址",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            }
            if (pwdProto != null && !useBrowser) {
                PasswordLoginPanel(
                    channel = channel,
                    onSubmit = { email, password ->
                        runCatching { pwdProto.loginWithPassword(email, password) }
                            .map { it ?: error("账号或密码不对，或验证题没过") }
                    },
                    onResult = { account ->
                        saveAccount(context, account)
                        onDone()
                    },
                    onDismiss = onDismiss,
                    onUseBrowser = { useBrowser = true },
                )
            } else {
                BrowserLoginPanel(
                    channel = channel,
                    url = url,
                    useOAuthCallback = false,
                    onResult = { result ->
                        if (result != null) {
                            scope.launch {
                                val account = resolveBrowserLogin(channel, result, channel.displayName)
                                if (account != null) {
                                    saveAccount(context, account)
                                    onDone()
                                }
                            }
                        }
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        Channel.LoginKind.OAUTH -> {
            val context = LocalContext.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val proto = channel as? com.ribbon.gateway.channel.auth.OAuthProtocol
            var start by remember(channel.id) {
                androidx.compose.runtime.mutableStateOf<
                    com.ribbon.gateway.channel.auth.OAuthStart?>(null)
            }
            var failed by remember(channel.id) { androidx.compose.runtime.mutableStateOf(false) }
            var busy by remember(channel.id) { androidx.compose.runtime.mutableStateOf(false) }

            /** 换票。payload 为空表示 poll 型，由渠道自己轮询。 */
            fun finish(payload: String?) {
                val p = proto ?: return
                if (busy) return
                busy = true
                scope.launch {
                    val account = runCatching { p.complete(payload) }.getOrNull()
                    busy = false
                    if (account != null) {
                        saveAccount(context, account)
                        onDone()
                    }
                }
            }

            LaunchedEffect(channel.id) {
                if (proto == null) {
                    failed = true
                    return@LaunchedEffect
                }
                start = runCatching { proto.start() }.getOrNull()
                if (start == null) failed = true
            }

            if (failed) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        channel.displayName + " 的授权流程还没接上",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else {
                val s = start
                if (s == null) {
                    BusyLoginPanel(channel.displayName, "正在准备授权…")
                } else BrowserLoginPanel(
                    channel = channel,
                    url = s.authUrl,
                    useOAuthCallback = s.waitForCallback,
                    callbackPrefix = s.callbackPrefix,
                    onResult = { result -> finish(result) },
                    onDismiss = {
                        // poll 型渠道没有回调 URL，关页时必须换票
                        if (!s.waitForCallback) finish(null)
                    },
                )
            }
        }
    }
}

/** 渠道登录入口 URL。默认用渠道的官网域名。 */
private fun loginUrlOf(channel: Channel): String {
    val domain = when (channel.id) {
        "trae" -> "https://www.trae.cn"
        "doubao" -> "https://www.doubao.com/chat/"
        "gemini" -> "https://antigravity.dev"
        "workbuddy" -> "https://www.workbuddy.ai"
        "buddy" -> "https://copilot.tencent.com"
        "loomy" -> "https://loomyad.xunfei.cn"
        "raccoon" -> "https://xiaohuanxiong.com"
        "qoder" -> "https://qoder.com"
        "qodercn" -> "https://qoder.com.cn"
        "magicrew" -> "https://letsmagic.cn"
        "magicrew-intl" -> "https://magicrew.ai"
        "monkeycode" -> "https://monkeycode-ai.com/login"
        "monkeycode-intl" -> "https://monkeycode-ai.net/login"
        "accio" -> "https://www.accio-ai.com"
        "astudio" -> "https://agent.xfyun.cn"
        "marvis" -> "https://yybadaccess.3g.qq.com"
        "codearts" -> "https://www.huaweicloud.com/codearts"
        "autoclaw" -> "https://autoglm.ai"
        "autoclaw-cn" -> "https://autoglm.cn"
        "cline" -> "https://api.cline.bot"
        "minimax" -> "https://www.minimaxi.com"
        "zcode" -> "https://zcode.z.ai"
        "dumate" -> "https://dumate.baidu.com"
        "xfyun" -> "https://agent.xfyun.cn/xingchen-studio"
        "meoo" -> "https://meoo.com"
        "qwen_office" -> "https://qwenwork.cn"
        "lobsterai" -> "https://lobsterai.youdao.com/portal"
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

/** 从 URL 或 URI 里取查询参数。取不到返回空串。 */
private fun queryParam(url: String, key: String): String {
    val q = url.indexOf("?")
    if (q < 0) return ""
    val query = url.substring(q + 1).substringBefore("#")
    for (pair in query.split("&")) {
        val eq = pair.indexOf("=")
        if (eq < 0) continue
        if (pair.substring(0, eq) == key) {
            return runCatching {
                java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrDefault(pair.substring(eq + 1))
        }
    }
    return ""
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


