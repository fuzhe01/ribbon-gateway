package com.ribbon.gateway.ui.screen.channels

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.ChannelTuning
import com.ribbon.gateway.channel.ProtocolRules
import com.ribbon.gateway.data.ChannelTuningStore
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme

class ChannelTuningPage : WbPage {

    override val title: String get() = "渠道调参"

    @Composable
    override fun Content() {
        var selected by remember { mutableStateOf<String?>(null) }
        var revision by remember { mutableIntStateOf(0) }
        val provider = selected
        if (provider == null) {
            TuningChannelList(onPick = { selected = it })
        } else {
            TuningParamList(
                provider = provider,
                revision = revision,
                onBack = { selected = null },
                onChanged = { revision++ },
            )
        }
    }
}

@Composable
private fun TuningChannelList(onPick: (String) -> Unit) {
    val channels = remember { ChannelRegistry.all() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "head") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                ChText(
                    text = "渠道调参",
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = "上游改版后在这里改，立刻生效",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.lg))
            }
        }

        items(count = channels.size, key = { channels[it].id }) { index ->
            val ch = channels[index]
            val overridden = remember(ch.id) { ChannelTuning.overriddenKeys(ch.id) }
            val hint = if (overridden.isEmpty()) {
                "全部使用默认值"
            } else {
                "已改 " + overridden.size + " 项：" +
                        overridden.take(3).joinToString("、") { ChannelTuning.label(it) } +
                        if (overridden.size > 3) "…" else ""
            }
            ChCard(onClick = { onPick(ch.id) }) {
                ChRow(
                    title = ch.displayName,
                    subtitle = hint,
                    trailing = {
                        if (overridden.isNotEmpty()) {
                            ChBadge(text = "已调", tone = ChTone.WARN)
                        }
                        ChChevron()
                    },
                )
            }
        }

        item(key = "note") {
            ChText(
                text = "只在上游改版、渠道报错时才需要动。改完立刻生效，不用重新出包。",
                modifier = Modifier.padding(top = WbTheme.dimens.md),
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun TuningParamList(
    provider: String,
    revision: Int,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val ch = remember(provider) { ChannelRegistry.byId(provider) }
    var editing by remember { mutableStateOf<ParamEdit?>(null) }
    var resetAllConfirm by remember { mutableStateOf(false) }

    val params = remember(provider, revision) {
        ChannelTuning.K_ALL.mapNotNull { key ->
            val def = defaultOf(provider, key) ?: return@mapNotNull null
            val current = ChannelTuningStore.get(context, provider, key)
            val rule = ProtocolRules.str(provider, key)?.takeIf { it.isNotBlank() }
            ParamRow(key = key, def = def, current = current, rule = rule)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.lg,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "head") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChIconButton(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        onClick = onBack,
                    )
                    ChText(
                        text = "返回渠道列表",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChText(
                    text = ch?.displayName ?: provider,
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                ChText(
                    text = "共 " + params.size + " 项可调",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        items(count = params.size, key = { params[it].key }) { index ->
            val p = params[index]
            val isOverride = !p.current.isNullOrBlank()
            val effective = when {
                isOverride -> p.current
                p.rule != null -> p.rule
                else -> p.def
            }
            val note = when {
                isOverride -> "出厂默认：" + p.def
                p.rule != null -> "来自协议规则；出厂默认：" + p.def
                else -> "当前为默认值"
            }
            ChCard {
                ChRow(
                    title = ChannelTuning.label(p.key),
                    subtitle = note,
                    value = effective,
                    onClick = { editing = ParamEdit(p) },
                )
            }
        }

        item(key = "rules") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.sm))
                RulesCard(revision = revision, onChanged = onChanged)
            }
        }

        item(key = "ops") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChCard {
                    val changedCount = params.count { !it.current.isNullOrBlank() }
                    // changedCount 只数 K_ALL（params 来自 K_ALL），动态键数不到。
                    // 但 SP 里可能有 K_ALL 之外的键（某些渠道动态拼出的键、
                    // TraeClient 的 K_UA+".market"），clear 的前缀扫描能清掉它们。
                    // 所以「能不能清」要两个条件取或，否则这类渠道会被判成「没改过」而拒绝清理。
                    // 注意：数字仍只用 changedCount，不把动态键算进去——
                    // 否则 N 会大于本页能看到的行数（本页只渲染 K_ALL，见上方 params）。
                    val hasDynamic = remember(provider, revision) {
                        ChannelTuningStore.hasAnyKey(context, provider)
                    }
                    ChRow(
                        title = "恢复本渠道全部默认",
                        subtitle = when {
                            changedCount > 0 -> "清掉这个渠道改过的 " + changedCount + " 项"
                            hasDynamic -> "有 K_ALL 之外的自定义参数，可一并清除"
                            else -> "这个渠道还没改过任何项"
                        },
                        danger = true,
                        onClick = {
                            if (changedCount == 0 && !hasDynamic) {
                                chToast(context, "这个渠道还没有改过的项")
                            } else {
                                resetAllConfirm = true
                            }
                        },
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChText(
                    text = "改完立刻生效；留空表示恢复默认。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 2,
                )
            }
        }
    }

    if (resetAllConfirm) {
        val changed = params.filter { !it.current.isNullOrBlank() }
        // 弹窗正文与按钮同口径：changed 只含 K_ALL 里的项。
        // 若 SP 里还有 K_ALL 之外的动态键，必须单独说一句——
        // 否则 changed 为空时会拼出「将把这个渠道改过的 0 项参数全部清掉：」。
        val changedPart = if (changed.isEmpty()) "将清掉这个渠道在 K_ALL 之外的自定义参数，本页不显示这些键"
        else "将把这个渠道改过的 " + changed.size + " 项参数全部清掉，恢复出厂默认：" +
            changed.joinToString("、") { ChannelTuning.label(it.key) }
        ChDialog(
            title = "恢复本渠道全部默认",
            onDismiss = { resetAllConfirm = false },
            message = changedPart +
                "。\n\n清空后无法还原，除非你记得原来的值。只想改一项的话，点「取消」，" +
                "然后单独点那一项修改。",
            confirmText = "全部恢复",
            onConfirm = {
                ChannelTuningStore.clear(context, provider)
                resetAllConfirm = false
                chToast(context, "已恢复默认")
                onChanged()
            },
            discardText = "取消",
            onDiscard = { resetAllConfirm = false },
        )
    }

    editing?.let { e ->
        var text by remember(e) { mutableStateOf(e.current ?: e.def) }
        ChDialog(
            title = ChannelTuning.label(e.key),
            message = "出厂默认：" + e.def + "\n留空表示恢复默认。保存后立刻生效。",
            confirmText = "保存",
            discardText = if (!e.current.isNullOrBlank()) "恢复默认" else "取消",
            onConfirm = {
                val v = text.trim()
                if (v.isEmpty()) {
                    ChannelTuningStore.set(context, provider, e.key, "")
                    chToast(context, "已恢复默认")
                    editing = null
                    onChanged()
                } else if (e.key == ChannelTuning.K_READ_TIMEOUT && v.toIntOrNull() == null) {
                    chToast(context, "请填数字，单位秒")
                } else {
                    ChannelTuningStore.set(context, provider, e.key, v)
                    chToast(context, "已保存，立刻生效")
                    editing = null
                    onChanged()
                }
            },
            onDiscard = if (!e.current.isNullOrBlank()) {
                {
                    ChannelTuningStore.set(context, provider, e.key, "")
                    chToast(context, "已恢复默认")
                    editing = null
                    onChanged()
                }
            } else {
                null
            },
            onDismiss = { editing = null },
        ) {
            ChTextField(
                value = text,
                onValueChange = { text = it },
                hint = e.def,
                singleLine = e.key != ChannelTuning.K_UA,
                numeric = e.key == ChannelTuning.K_READ_TIMEOUT,
            )
        }
    }
}

@Composable
private fun RulesCard(revision: Int, onChanged: () -> Unit) {
    val context = LocalContext.current
    val main = remember { Handler(Looper.getMainLooper()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember(revision) { mutableStateOf(ProtocolRules.status()) }
    ChCard {
        ChRow(
            title = "协议规则",
            subtitle = remember(revision) {
                "版本 " + ProtocolRules.ruleVersion() + " · 来源 " + ProtocolRules.origin()
            },
            trailing = {
                if (busy) {
                    ChText(
                        text = "更新中",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 1,
                    )
                } else {
                    ChTextButton(
                        text = "立即更新",
                        tone = ChTone.ACCENT,
                        onClick = {
                            busy = true
                            note = "正在拉取"
                            ProtocolRules.refreshAsync(context) { msg ->
                                main.post {
                                    busy = false
                                    note = msg
                                    onChanged()
                                }
                            }
                        },
                    )
                }
            },
        )
        Spacer(Modifier.height(WbTheme.dimens.xxs))
        ChText(
            text = note,
            style = WbTheme.type.caption,
            color = WbTheme.colors.textTertiary,
            maxLines = 2,
        )
        Spacer(Modifier.height(WbTheme.dimens.xxs))
        ChText(
            text = "远端拉不到时用上次缓存，再不行用内置默认值；规则只含公开的客户端指纹。",
            style = WbTheme.type.micro,
            color = WbTheme.colors.textTertiary,
            maxLines = 3,
        )
    }
}

private data class ParamRow(
    val key: String,
    val def: String,
    val current: String?,
    val rule: String? = null,
)

private data class ParamEdit(val row: ParamRow) {
    val key: String get() = row.key
    val def: String get() = row.def
    val current: String? get() = row.current
}

private fun defaultOf(provider: String, key: String): String? = when (provider) {
    "buddy" -> when (key) {
        ChannelTuning.K_HOST -> "https://copilot.tencent.com"
        ChannelTuning.K_UA -> "CodeBuddyIDE/1.106.1"
        ChannelTuning.K_IDE_VERSION -> "1.106.1"
        else -> null
    }
    "workbuddy" -> when (key) {
        ChannelTuning.K_HOST -> "https://www.workbuddy.ai"
        ChannelTuning.K_UA -> "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2"
        ChannelTuning.K_IDE_VERSION -> "5.5.2"
        else -> null
    }
    "monkeycode" -> when (key) {
        ChannelTuning.K_HOST -> "https://proxy.monkeycode-ai.com/v1"
        ChannelTuning.K_AUTH_HOST -> "https://monkeycode-ai.com"
        ChannelTuning.K_EP_CHAT -> "/messages"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/users/wallet"
        ChannelTuning.K_EP_CHECKIN -> "/api/v1/users/wallet/checkin"
        ChannelTuning.K_UA ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        ChannelTuning.K_ANTHROPIC_VERSION -> "2023-06-01"
        else -> null
    }
    "monkeycode-intl" -> when (key) {
        ChannelTuning.K_HOST -> "https://monkeycode-ai.net"
        ChannelTuning.K_EP_CHAT -> "/v1/messages"
        ChannelTuning.K_GATEWAY_HOST -> "https://proxy.monkeycode-ai.net"
        ChannelTuning.K_EP_API_KEYS -> "/api/v1/users/ohmyagent/api-keys"
        ChannelTuning.K_EP_STATUS -> "/api/v1/users/status"
        ChannelTuning.K_EP_WALLET -> "/api/v1/users/wallet"
        ChannelTuning.K_ANTHROPIC_VERSION -> "2023-06-01"
        else -> null
    }
    "magicrew" -> when (key) {
        // 业务 host 用 openapi：i-magic-service 曾被火山 WAF 整域名拉黑，
        // 两者是同一个 Go 服务，接口逐字符同构。
        ChannelTuning.K_HOST -> "https://openapi.letsmagic.cn"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/api/v1/flows/models"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/quota/points/total"
        ChannelTuning.K_EP_CHECKIN -> "/api/v1/login-gift"
        else -> null
    }
    "magicrew-intl" -> when (key) {
        // 国际站业务 host 是 magic-service.magicrew.ai；
        // api.magicrew.ai 是 teamshare 网关，对这套接口回 "not match rule path"。
        ChannelTuning.K_HOST -> "https://magic-service.magicrew.ai"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/api/v1/flows/models"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/quota/points/total"
        ChannelTuning.K_EP_CHECKIN -> "/api/v1/login-gift"
        else -> null
    }
    "trae" -> when (key) {
        ChannelTuning.K_HOST -> "https://trae-api-cn.mchost.guru"
        ChannelTuning.K_AUTH_HOST -> "https://api.trae.com.cn"
        ChannelTuning.K_IDE_VERSION -> "0.1.52"
        ChannelTuning.K_IDE_VERSION_CODE -> "20260811"
        // K_PLUGIN_VERSION 是活参数：TraeClient.kt 全文零命中，但 **TraeLogin.kt:24 在读**
        // （登录链路的 plugin_version），:116 把它拼进授权 URL 查询串。
        // 改它会改变发给上游的参数，所以必须保留。
        ChannelTuning.K_PLUGIN_VERSION -> "2.3.62834"
        ChannelTuning.K_UA -> "Trae/0.1.52"
        ChannelTuning.K_CLIENT_PLATFORM -> "macOS 15.7.4"
        // 签到 / 领奖 / 积分三条路径。值取自 TraeClient:659/681/728 的 fallback 字面量。
        ChannelTuning.K_EP_CHECKIN -> "/trae/api/v2/ug/checkin_credits/status"
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/trae/api/v2/ug/checkin_credits/claim"
        ChannelTuning.K_EP_CREDITS -> "/trae/api/v2/pay/ide_user_ent_usage"
        else -> null
    }
    "loomy" -> when (key) {
        ChannelTuning.K_HOST -> "https://loomyad.xunfei.cn/api/v1"
        // 签到/首登路径。语义是「签到」，不是积分（LoomyClient:396-398 的注释已写明）。
        // 积分走 LoomyClient:786 的 points/records，那里直接用字面量 URL、不经 ChannelTuning，
        // 所以这里不能填 /points/records——填了就变成了「改签到路径会影响积分」的假关联。
        ChannelTuning.K_EP_CHECKIN -> "/points/first-login"
        ChannelTuning.K_EP_TASKS -> "/onboarding/tasks"
        ChannelTuning.K_EP_TASK_COMPLETE -> "/onboarding/tasks/complete"
        else -> null
    }
    "raccoon" -> when (key) {
        ChannelTuning.K_HOST -> "https://xiaohuanxiong.com"
        ChannelTuning.K_UA -> "Raccoon Work/1.0.35 (Windows)"
        ChannelTuning.K_CLIENT_PLATFORM -> "desktop-windows"
        // 注意带 v 前缀：RaccoonClient:40 的 fallback 就是 "v1.0.35"，不是 "1.0.35"。
        ChannelTuning.K_APP_VERSION -> "v1.0.35"
        // 值取自 RaccoonClient:45/49 的 fallback 字面量。
        ChannelTuning.K_EP_CHAT -> "/api/web/llm/v2/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/api/web/llm/v2/model_catalog"
        else -> null
    }
    "minimax" -> when (key) {
        ChannelTuning.K_HOST -> "https://agent.minimax.cn"
        ChannelTuning.K_AUTH_HOST -> "https://account.minimax.cn"
        ChannelTuning.K_EP_CHAT -> "/mavis/api/v1/llm/v1/messages"
        ChannelTuning.K_EP_MODELS -> "/mavis/api/v1/models"
        ChannelTuning.K_EP_REFRESH -> "/oauth2/token"
        ChannelTuning.K_EP_CREDITS -> "/minimax-cloud/api/v1/credit/details"
        ChannelTuning.K_EP_CHECKIN_INFO -> "/minimax-cloud/api/v1/signin/status"
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/minimax-cloud/api/v1/signin/claim"
        ChannelTuning.K_READ_TIMEOUT -> "180"
        // 刻意不列 K_UA：MiniMaxClient:93 的 fallback 是空串，语义是「不覆盖，
        // 用各调用点自己传的 defaultUa」（见 applyUa:97 `configuredUa.ifEmpty { defaultUa }`）。
        // 把空串列成「出厂默认值」会让用户看到空输入框，误以为留空是把 UA 清空，
        // 实际却是回退到调用方默认。列了反而误导，故跳过。
        else -> null
    }
    "qoder" -> when (key) {
        ChannelTuning.K_HOST -> "https://gateway.qoder.com.cn"
        ChannelTuning.K_AUTH_HOST -> "https://openapi.qoder.com.cn"
        ChannelTuning.K_EP_MODELS -> "/algo/api/v2/model/list?Encode=1"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/userinfo"
        // 对话路径。值取自 QoderClient:37-39 的 fallback（源码是两行拼接，这里是拼后完整值）。
        // query 里三个参数顺序不可变，缺任一个会导致 EnvelopeSseAdapter 找不到
        // llm_model_result 而解析失败（QoderClient:33-35 注释）。
        // 签名不受 query 影响：QoderCosy.signPath 只取 URI.path。
        ChannelTuning.K_EP_CHAT -> "/algo/api/v2/service/pro/sse/agent_chat_generation" +
            "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"
        // 活动列表路径（签到走 campaign 形式，checkinActivityScoped = true）。
        // 值取自 QoderClient:41 的 fallback。注意本键**没有** %s 占位符——
        // 占位符只属于下面 CLAIM 那条，两者别写混。
        ChannelTuning.K_EP_CHECKIN -> "/sash/api/v1/me/campaigns"
        // %s 是 campaignId 占位符（QoderClient:42-44 用 String.format 填入）。
        // 改动时不要删掉或改写成别的占位符，否则 claim URL 拼不出来。
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/sash/api/v1/me/campaigns/%s/claim"
        ChannelTuning.K_WEB_HOST -> "https://qoder.com.cn"
        ChannelTuning.K_REDIRECT_URI -> "qoder-mobile://sso/callback"
        ChannelTuning.K_LOGIN_CLIENT_ID -> "e883ade2-e6e3-4d6d-adf7-f92ceff5fdcb"
        ChannelTuning.K_SSO_LOGIN_PAGE -> "https://account.aliyun.com/login/login_aliyun.htm"
        ChannelTuning.K_EP_LOGIN_INIT -> "/app/auth/aliyun/init"
        ChannelTuning.K_EP_LOGIN_CALLBACK -> "/app/auth/aliyun/callback"
        ChannelTuning.K_EP_USERINFO -> "/api/v1/userinfo"
        else -> null
    }
    "qodercn" -> when (key) {
        ChannelTuning.K_HOST -> "https://gateway.qoder.com.cn"
        ChannelTuning.K_AUTH_HOST -> "https://openapi.qoder.com.cn"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_WEB_HOST -> "https://qoder.com.cn"
        ChannelTuning.K_REDIRECT_URI -> "qoder-mobile://sso/callback"
        ChannelTuning.K_LOGIN_CLIENT_ID -> "732aef47-9cf2-46a2-95fe-4cebb5d0d1fa"
        ChannelTuning.K_SSO_LOGIN_PAGE -> "https://account.aliyun.com/login/login_aliyun.htm"
        ChannelTuning.K_EP_LOGIN_INIT -> "/app/auth/aliyun/init"
        ChannelTuning.K_EP_LOGIN_CALLBACK -> "/app/auth/aliyun/callback"
        ChannelTuning.K_EP_USERINFO -> "/api/v1/userinfo"
        else -> null
    }
    "dumate" -> when (key) {
        ChannelTuning.K_HOST -> "https://dumate-svc.baidu.com"
        ChannelTuning.K_AUTH_HOST -> "https://dumate.baidu.com"
        ChannelTuning.K_EP_CHAT -> "/gateway/apis/v1/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/gateway/apis/v1/models"
        ChannelTuning.K_EP_CREDITS -> "/api/dumate/points/quota_overview"
        ChannelTuning.K_EP_REFRESH -> "/api/dumate/app/token/get"
        // 签到与活动（成长计划任务/抽奖）端点。supportsActivityAutomation = true，
        // 是活功能；这 6 条不列出来，用户在上游改版后没有任何入口去修。
        ChannelTuning.K_EP_CHECKIN_INFO -> "/api/dumate/points/loginBonusInfo"
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/api/dumate/points/loginBonus"
        ChannelTuning.K_EP_TASKS -> "/api/dumate/activity/growth-plan/tasks"
        ChannelTuning.K_EP_TASK_COMPLETE -> "/api/dumate/activity/growth-plan/task/complete"
        ChannelTuning.K_EP_DRAW_STATUS -> "/api/dumate/activity/growth-plan/draw/status"
        ChannelTuning.K_EP_DRAW -> "/api/dumate/activity/growth-plan/draw"
        ChannelTuning.K_EP_ACTIVITY_STATUS -> "/api/dumate/activity/status"
        ChannelTuning.K_UA -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        ChannelTuning.K_READ_TIMEOUT -> "600"
        else -> null
    }
    "xfyun" -> when (key) {
        ChannelTuning.K_HOST -> "https://agent.xfyun.cn/xingchen-studio"
        ChannelTuning.K_AUTH_HOST -> "https://maas-api.cn-huabei-1.xf-yun.com"
        ChannelTuning.K_EP_MODELS -> "/bot/models/configs"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_CREDITS -> "/points/balance"
        // 刻意不列 K_EP_CHECKIN：XfyunClient.kt 全文零命中。它的签到走
        // EP_POPUPS(:62 "/client-popups/pending") 与 EP_POPUP_COMPLETE(:64 "/client-popups/complete")
        // 两个字面量常量，不经过 ChannelTuning。列了就是摆设项。
        ChannelTuning.K_IDE_VERSION -> "3.4.4"
        ChannelTuning.K_CLIENT_PLATFORM -> "21" // XfyunClient:100 CLIENT_TYPE_DEFAULT
        ChannelTuning.K_UA -> "AStudio/3.4.4"
        else -> null
    }
    "autoclaw" -> when (key) {
        ChannelTuning.K_APP_VERSION -> "1.18.5" // AutoClawClient:50 CLIENT_VERSION_DEFAULT
        ChannelTuning.K_HOST -> "https://autoglm-acceleration-api.zhipuai.cn" // AutoClawClient:60
        // 刻意不列 authSignSecret / authAppId：AutoClawClient:63/66 读的是字面量键，
        // 且属签名密钥，放进调参页默认值等于把密钥明文摆在界面上。
        else -> null
    }
    "codearts" -> when (key) {
        ChannelTuning.K_HOST -> "https://snap-access.cn-north-4.myhuaweicloud.com" // :38 SNAP
        ChannelTuning.K_STS -> "https://sts.cn-north-4.myhuaweicloud.com" // :39 STS
        ChannelTuning.K_PLUGIN_VERSION -> "1.0.0" // :45
        ChannelTuning.K_PLUGIN_VERSION_ALT -> "26.3.3" // :49 票据插件版本
        ChannelTuning.K_EP_CHAT -> "/api/v2/chat/completions" // :63
        ChannelTuning.K_EP_MODELS -> "/v1/model/builtin" // :64
        ChannelTuning.K_EP_CREDITS -> "/snap-manager/v1/statistics/plugin" // :65
        ChannelTuning.K_EP_REFRESH -> "/v1/oauth2/tokens" // :67 EP_TOKENS
        ChannelTuning.K_EP_CHECKIN -> "/v1/ops/delivery" // :70 EP_DELIVERY
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/v1/ops/claim" // :72 EP_CLAIM
        ChannelTuning.K_READ_TIMEOUT -> "300" // :100-101，coerceIn(1, 600)
        // 签名 CanonicalURI 是否补尾斜杠（1=补，0=不补）。CodeArtsClient:255 用 int 读，
        // 这里填字符串 "1" 即可（ChannelTuning.int 走 str().toIntOrNull()，"1"→1 等价）。
        // 【实测已锁定 · 2026-11-25，真实 codearts 账号，GET EP_CREDITS，4 组对照】
        // 补尾斜杠 → 200；不补 → 401 verify ak sk signature fail。
        // 尾斜杠是第二个必要条件；第一个是 X-Sdk-Content-Sha256 必须进签名（CodeArtsClient:302）。
        ChannelTuning.K_SIGN_URI_TRAILING_SLASH -> "1"
        else -> null
    }
    "meoo" -> when (key) {
        ChannelTuning.K_HOST -> "https://meoo.com" // :49 BASE_DEFAULT
        ChannelTuning.K_EP_MODELS -> "/api/v1/agent/models" // :51
        ChannelTuning.K_EP_CHAT -> "/api/v1/agent/chat" // :53
        ChannelTuning.K_EP_CHECKIN -> "/api/mc/entitlement/init" // :527，签到现在用的是 entitlement/init
        ChannelTuning.K_UA -> "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.6099.291 Safari/537.36" // :68 UA_DEFAULT
        else -> null
    }
    "qwen_office" -> when (key) {
        // QwenOfficeClient 用两个不同默认值读同一个 K_HOST（:49 GATEWAY_DEFAULT 与 :112 字面量），
        // 这里取 :49 的 GATEWAY_DEFAULT，与主链路（:36）一致。
        ChannelTuning.K_HOST -> "https://gateway.qwenwork.cn"
        // 值取自 QianwenOfficeClient:44-45 与 :47-49 的 fallback 字面量。
        // CHAT 的 fallback 在源码里是两行拼接（基础路径 + 查询串），这里是拼接后的完整值；
        // 查询串里的 FetchKeys / AgentId / Encode 三个参数缺一不可，改动时别只改前半段。
        ChannelTuning.K_EP_MODELS -> "/algo/api/v2/model/list?Encode=1"
        ChannelTuning.K_EP_CHAT -> "/algo/api/v2/service/pro/sse/agent_chat_generation" +
            "?FetchKeys=llm_model_result&AgentId=agent_common&Encode=1"
        else -> null
    }
    "accio" -> when (key) {
        ChannelTuning.K_HOST -> "https://phoenix-gw.alibaba.com"
        "webHost" -> "https://www.accio-ai.com"
        "epTokenExchange" -> "/api/oauth/token"
        ChannelTuning.K_EP_REFRESH -> "/api/auth/refresh_token"
        ChannelTuning.K_EP_CHAT -> "/api/adk/llm/generateContent"
        ChannelTuning.K_EP_MODELS -> "/api/llm/config/v2"
        ChannelTuning.K_EP_CREDITS -> "/api/entitlement/currentSubscription"
        "epUserinfo" -> "/api/auth/userinfo"
        "callbackPath" -> "/auth/callback"
        "clientId" -> "accio-work"
        "appKey" -> "OneChat"
        ChannelTuning.K_APP_VERSION -> "0.34.4"
        else -> null
    }
    "astudio" -> when (key) {
        ChannelTuning.K_HOST -> "https://agent.xfyun.cn/xingchen-studio"
        ChannelTuning.K_AUTH_HOST -> "https://maas-api.cn-huabei-1.xf-yun.com"
        ChannelTuning.K_EP_CREDITS -> "/points/balance"
        "epMembership" -> "/membership/me"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/bot/models/configs"
        "epUserInfo" -> "/userInfo"
        "epPopups" -> "/client-popups/pending"
        "epPopupComplete" -> "/client-popups/complete"
        ChannelTuning.K_IDE_VERSION -> "3.4.4"
        ChannelTuning.K_CLIENT_PLATFORM -> "21"
        ChannelTuning.K_UA -> "AStudio/3.4.4"
        else -> null
    }
    "cline" -> when (key) {
        ChannelTuning.K_HOST -> "https://api.cline.bot"
        ChannelTuning.K_AUTH_HOST -> "https://api.workos.com"
        ChannelTuning.K_EP_CHAT -> "/api/v1/chat/completions"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/users/{accountId}/balance"
        ChannelTuning.K_EP_MODELS -> "/api/v1/models"
        "epRecommendedModels" -> "/api/v1/ai/cline/recommended-models"
        ChannelTuning.K_EP_REFRESH -> "/api/v1/auth/refresh"
        "epRegister" -> "/api/v1/auth/register"
        "epDeviceAuth" -> "/user_management/authorize/device"
        "epDeviceToken" -> "/user_management/authenticate"
        "workosClientId" -> "client_01K3A541FN8TA3EPPHTD2325AR"
        "tokenPrefix" -> "workos:"
        "referer" -> "https://cline.bot"
        "clientTitle" -> "Cline"
        "clientType" -> "cline-sdk"
        else -> null
    }
    "doubao" -> when (key) {
        ChannelTuning.K_HOST -> "https://www.doubao.com"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_CREDITS -> ""
        ChannelTuning.K_APP_VERSION -> "2.31.4"
        ChannelTuning.K_UA ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36 SamanthaDoubao/2.31.4"
        else -> null
    }
    "gemini" -> when (key) {
        ChannelTuning.K_HOST -> "https://daily-cloudcode-pa.googleapis.com"
        ChannelTuning.K_AUTH_HOST -> "https://daily-cloudcode-pa.sandbox.googleapis.com"
        ChannelTuning.K_EP_CHAT -> "/v1internal:streamGenerateContent?alt=sse"
        "epQuota" -> "/v1internal:retrieveUserQuotaSummary"
        "epLoadCodeAssist" -> "/v1internal:loadCodeAssist"
        "googleAuthEndpoint" -> "https://accounts.google.com/o/oauth2/v2/auth"
        "googleTokenEndpoint" -> "https://oauth2.googleapis.com/token"
        "googleUserinfoEndpoint" -> "https://www.googleapis.com/oauth2/v2/userinfo"
        "googleClientId" -> "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com"
        "googleClientSecret" -> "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"
        ChannelTuning.K_UA -> "antigravity/4.3.0 (cmdc-pak)"
        "clientName" -> "antigravity"
        ChannelTuning.K_APP_VERSION -> "4.3.0"
        "machineId" -> "cmdc-pak"
        "vscodeSessionId" -> "proxy"
        else -> null
    }
    "lobsterai" -> when (key) {
        ChannelTuning.K_HOST -> "https://lobsterai-server.youdao.com"
        ChannelTuning.K_AUTH_HOST -> "https://lobsterai.youdao.com"
        ChannelTuning.K_UA -> "LobsterAI/0.1.0"
        "clientCapabilities" -> "kimi-k3-agentic-v1,thinking-level-control-v1"
        ChannelTuning.K_APP_VERSION -> "2026.9.4"
        "clientVersionApi" -> "https://api-overmind.youdao.com/openapi/get/luna/hardware/lobsterai/prod/update"
        ChannelTuning.K_EP_CHAT -> "/api/proxy/v1/chat/completions"
        ChannelTuning.K_EP_MODELS -> "/api/models/available"
        ChannelTuning.K_EP_REFRESH -> "/api/auth/refresh"
        "epAuthExchange" -> "/api/auth/exchange"
        ChannelTuning.K_EP_CREDITS -> "/api/user/profile-summary"
        ChannelTuning.K_EP_CHECKIN_INFO -> "/api/client-activities/slot"
        ChannelTuning.K_EP_TASKS -> "/api/client-activities"
        ChannelTuning.K_EP_CHECKIN_CLAIM -> "/actions/check_in"
        "callbackPath" -> "/auth/callback"
        else -> null
    }
    "marvis" -> when (key) {
        ChannelTuning.K_HOST -> "https://yybadaccess.3g.qq.com"
        ChannelTuning.K_AUTH_HOST -> "https://yybadaccess.3g.qq.com"
        ChannelTuning.K_EP_CHAT -> "/v1/chat/completions"
        ChannelTuning.K_EP_CREDITS -> "/v3/marvis_get_wallet"
        ChannelTuning.K_EP_REFRESH -> "/marvis_client_login/marvis_refresh_token"
        "oauthRedirectPath" -> "/marvis_client_login/marvis_oauth"
        ChannelTuning.K_UA -> "AsyncOpenAI/Python 2.32.0"
        "browserUa" ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Marvis/1.60.3300.408 Chrome/152.0.7977.130 Electron/44.7.0 Safari/537.36"
        ChannelTuning.K_IDE_VERSION -> "1.60.3300.765"
        "osVersion" -> "Windows-10-10.0.26200"
        "loginType" -> "QC"
        "qqAppId" -> "1903794758"
        "wxAppId" -> "wxb650708317d56f88"
        "accessKey" -> "fpzkeTlcGLVP37qiOWd29MyaOqaJYxMi"
        "businessId" -> "marvis_client"
        else -> null
    }
    "zcode" -> when (key) {
        ChannelTuning.K_HOST -> "https://zcode.z.ai"
        ChannelTuning.K_EP_CHAT -> "/api/v1/zcode-plan/anthropic/v1/messages"
        "hostCodingPlan" -> "https://api.z.ai"
        "epChatCodingPlan" -> "/api/anthropic/v1/messages"
        ChannelTuning.K_EP_CREDITS -> "/api/v1/zcode-plan/billing/balance"
        ChannelTuning.K_EP_MODELS -> "/api/v1/client/configs"
        "epLoginInit" -> "/api/v1/oauth/cli/init"
        "epLoginPoll" -> "/api/v1/oauth/cli/poll"
        ChannelTuning.K_APP_VERSION -> "3.14.3"
        ChannelTuning.K_UA -> "ZCode/3.14.3"
        ChannelTuning.K_CLIENT_PLATFORM -> "win32"
        "osCategory" -> "windows"
        "clientLanguage" -> "zh-CN"
        "clientTimezone" -> "Asia/Shanghai"
        "loginProvider" -> "bigmodel"
        "reasoningLevels" -> "low,high,max"
        else -> null
    }
    "autoclaw-cn" -> when (key) {
        ChannelTuning.K_HOST -> "https://autoglm-acceleration-api.zhipuai.cn"
        ChannelTuning.K_EP_CHAT -> "/autoclaw-proxy/proxy/autoclaw/v1/chat/completions"
        ChannelTuning.K_EP_REFRESH -> "/userapi/v1/refresh"
        ChannelTuning.K_EP_TASKS -> "/autoclaw-proxy/proxy/autoclaw-task-list"
        ChannelTuning.K_EP_TASK_COMPLETE -> "/autoclaw-proxy/proxy/autoclaw-task-complete"
        ChannelTuning.K_EP_CREDITS -> "/agent-assetmgr/api/v2/wallets"
        "epSmsSend" -> "/userapi/v1/agent-send-code"
        "epSmsLogin" -> "/userapi/v1/agent-login"
        ChannelTuning.K_UA -> "autoglm_app/1.0"
        "sourceId" -> "autoclaw"
        "clientVersion" -> "1.18.5"
        "appId" -> "100001"
        "dailySigninId" -> "daily_signin"
        "signSecret" -> "f327a8dd69decacbd47a7e388731f788"
        else -> null
    }
    // 外层 when 的 else 不能省：defaultOf 对「未列出的 provider + 未列出的 key」返回 null（取代码内 fallback）。
    // 2026-11-25 教训：task-50 重写此函数时删掉了外层 else，Kotlin 强制穷尽检查直接编译失败，阻塞 CI。
    else -> null
}
