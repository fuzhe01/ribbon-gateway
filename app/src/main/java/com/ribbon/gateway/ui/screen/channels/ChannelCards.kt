package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.channel.ChannelErrors

internal data class ChannelStats(
    val total: Int,
    val usable: Int,
    val broken: Int,
    val creditSum: Double,
    val creditKnown: Int,
)

/**
 * 各渠道的计数汇总。
 *
 * **`usable` 的口径**：`isAvailable && pool.isCredentialUsable`，与网关真实可达性一致。
 * 只算 `isAvailable` 会把「续期被隔离 / AT 已过期 / 空 token」的号也算成可用，
 * 而网关 GatewayServer:1424 会把它们全部挡掉 —— 界面数字会比实际能用的多。
 *
 * 同一个口径的其它四处（2026-11-25 现查）：GatewayServer /health:436、/status:505、
 * FloatingService:594、ConsolePage:144。改这里时那四处要一起看。
 *
 * [pool] 收的是账号池接口而不是 AccountStore：本函数是 Compose 之外的纯函数，
 * 传接口便于测试替身，也避免 UI 层直接依赖具体实现。
 */
internal fun channelStats(
    channels: List<Channel>,
    accounts: List<Account>,
    now: Long,
    pool: AccountPool,
): Map<String, ChannelStats> {
    val grouped = accounts.groupBy { it.provider }
    return channels.associate { ch ->
        val mine = grouped[ch.id].orEmpty()
        ch.id to ChannelStats(
            total = mine.size,
            usable = mine.count { it.isAvailable && pool.isCredentialUsable(it) },
            broken = mine.count { isCredentialDead(it, now) },
            creditSum = mine.filter { it.credits >= 0 }.sumOf { it.credits },
            creditKnown = mine.count { it.credits >= 0 },
        )
    }
}

@Composable
internal fun ChannelAvatar(channel: Channel, size: Dp = WbTheme.dimens.iconBox) {
    val context = LocalContext.current
    val shape = WbShapes.continuous(WbTheme.radius.card * 0.75f)
    val tint = brandColorOf(channel.id)
    val resId = remember(channel.iconName) { channelIconRes(context, channel.iconName) }
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (resId != 0) Color.Transparent else tint),
        contentAlignment = Alignment.Center,
    ) {
        if (resId != 0) {
            // 原图铺满圆角容器：不加底色、不内缩
            Image(
                painter = painterResource(id = resId),
                contentDescription = channel.displayName,
                modifier = Modifier.size(size),
                contentScale = ContentScale.Fit,
            )
        } else {
            ChText(
                text = channel.displayName.take(1),
                style = WbTheme.type.heading,
                color = Color.White,
                weight = FontWeight.Bold,
            )
        }
    }
}

@Composable
internal fun ChannelCard(
    channel: Channel,
    stats: ChannelStats,
    onOpen: () -> Unit,
    onLogin: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onRenewalLog: (() -> Unit)? = null,
) {
    ChCard(modifier = modifier, onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelAvatar(channel)
            Spacer(Modifier.width(WbTheme.dimens.md))
            Column(Modifier.weight(1f)) {
                ChText(
                    text = channel.displayName,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = channel.vendor,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
            if (stats.creditKnown > 0) {
                Column(horizontalAlignment = Alignment.End) {
                    ChText(
                        text = chNum(stats.creditSum) +
                                if (stats.creditKnown < stats.total) "+" else "",
                        style = WbTheme.type.stat,
                        color = if (stats.creditSum > 0) WbTheme.colors.ok else WbTheme.colors.warn,
                        weight = FontWeight.Normal,
                        maxLines = 1,
                    )
                    ChText(
                        // 单位空串 = 未知（ZCode 可能是 MCP 次数包而非 token，。
                        // 这里是**数值旁的单位标签**，用中性词「额度」；不能空着（用户不知这数是什么），
                        // 也不能退回「积分」（会把 ZCode 说成积分，比原来谎报 tokens 更错）。
                        text = channel.creditUnit.ifEmpty { "额度" },
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 1,
                    )
                }
            }
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChBadge(
                text = "账号 " + stats.total,
                tone = if (stats.total > 0) ChTone.NEUTRAL else ChTone.WARN,
            )
            if (stats.total > 0) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(
                    text = "可用 " + stats.usable,
                    tone = when {
                        stats.usable == stats.total -> ChTone.OK
                        stats.usable > 0 -> ChTone.WARN
                        else -> ChTone.BAD
                    },
                )
            }
            // 熔断标识：熔断器按「渠道」和「渠道/模型」两级计，不按账号计，
            // 所以账号卡片上不会有它——用户实测反馈「熔断了但卡片没任何标识」。
            // 这里在渠道卡片上把 OPEN/HALF_OPEN 显式标出来。
            val breakerOpen = remember(channel.id) {
                com.ribbon.gateway.data.Breakers.default.snapshot().any { (k, st, _) ->
                    st != com.ribbon.gateway.data.BreakerState.CLOSED &&
                        (k == "p:" + channel.id || k.startsWith("m:" + channel.id + "/"))
                }
            }
            if (breakerOpen) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(text = "熔断中", tone = ChTone.WARN)
            }
            Spacer(Modifier.weight(1f))
            if (stats.creditKnown > 0 && stats.creditKnown < stats.total) {
                ChText(
                    text = "已知 " + stats.creditKnown + "/" + stats.total,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
        }
        if (stats.broken > 0) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChText(
                text = if (stats.usable > 0) {
                    stats.broken.toString() + " 个账号已失效，需重新登录"
                } else {
                    "全部 " + stats.total + " 个账号已失效，请重新登录"
                },
                style = WbTheme.type.micro,
                color = WbTheme.colors.bad,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        ChDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onLogin != null) {
                ChTextButton(text = "登录", tone = ChTone.ACCENT, onClick = onLogin, bold = true)
            }
            if (onRenewalLog != null &&
                com.ribbon.gateway.channel.ChannelRegistry.byId(channel.id)
                    ?.supportsRefresh == true) {
                ChTextButton(text = "续期设置", onClick = onRenewalLog)
            }
            Spacer(Modifier.weight(1f))
            Row(
                Modifier
                    // 热区≥44dp：heightIn 在 clickable 之前（原 label18+padding16=34dp 不足）。
                    .heightIn(min = WbTheme.dimens.touchMin)
                    .clip(WbShapes.continuous(WbTheme.radius.button))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onOpen() }
                    .padding(
                        start = WbTheme.dimens.sm,
                        end = WbTheme.dimens.xs,
                        top = WbTheme.dimens.sm,
                        bottom = WbTheme.dimens.sm,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChText(
                    text = "管理",
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
                ChChevron()
            }
        }
    }
}

internal data class StatusView(val text: String, val tone: ChTone)

/**
 * 凭据是否已死（只能重新登录）。
 *
 * 判定只读结构化结果，不解析上游文案（AGENTS.md 第十一节规则 1）：
 * 1. [Account.authInvalid] 是网关已下的硬判定，权威，短路返回；
 * 2. 否则读 [Account.lastErrorKind]，只认 AuthInvalid；
 * 3. 都没有就是「没判定过」——返回 false，界面显示「正常」是**没判断过**，不是判断为正常。
 *
 * 这之前是用 6 个字符串子串匹配去猜上游文案（401 / invalid_token / token 过期 等），
 * 上游改一个字就恒返回 false，所有失效账号显示为正常。
 */
internal fun isCredentialDead(acc: Account, now: Long): Boolean {
    if (acc.authInvalid) return true
    return acc.lastErrorKind ==
            com.ribbon.gateway.channel.ChannelErrorText.KIND_AUTH_INVALID
}

internal fun isCredentialExpired(acc: Account, now: Long): Boolean {
    if (acc.expiresAtMs <= 0 || now < acc.expiresAtMs) return false
    val canRefresh = acc.refreshToken.isNotEmpty() &&
            (acc.refreshExpiresAtMs <= 0 || now < acc.refreshExpiresAtMs)
    return !canRefresh
}

internal fun statusOf(acc: Account, now: Long): StatusView = when {
    acc.riskActive(now) -> StatusView(
        "风控 " + chRemain(acc.riskClearAtMs() - now),
        ChTone.BAD,
    )
    isCredentialDead(acc, now) -> StatusView("凭据失效", ChTone.BAD)
    isCredentialExpired(acc, now) -> StatusView("凭据已过期", ChTone.WARN)
    now < acc.rateLimitedUntilMs -> StatusView(
        "冷却 " + chRemain(acc.rateLimitedUntilMs - now) + " · " + chClock(acc.rateLimitedUntilMs),
        ChTone.WARN,
    )
    !acc.enabled -> StatusView("停用", ChTone.NEUTRAL)
    acc.credits == 0.0 -> StatusView("无额度", ChTone.WARN)
    else -> StatusView("正常", ChTone.OK)
}

internal fun isFlagged(acc: Account, now: Long): Boolean =
    acc.riskActive(now) || isCredentialDead(acc, now) || now < acc.rateLimitedUntilMs

internal fun isUnhealthy(acc: Account, now: Long): Boolean =
    isFlagged(acc, now) || isCredentialExpired(acc, now)

internal fun failureReason(acc: Account, now: Long): String {
    if (!isUnhealthy(acc, now)) return ""
    val fromAccount = (acc.riskActive(now) || isCredentialDead(acc, now)) && acc.lastErrorMsg.isNotEmpty()
    val raw = when {
        fromAccount -> acc.lastErrorMsg
        else -> {
            // 依次读四类错误，哪个有就显示哪个
            val snap = listOf(
                com.ribbon.gateway.channel.ChannelErrors.CHAT,
                com.ribbon.gateway.channel.ChannelErrors.CREDITS,
                com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
            ).firstNotNullOfOrNull { cat ->
                com.ribbon.gateway.channel.ChannelErrors
                    .snapshotFor(acc.provider, acc.uid, cat)
                    ?.let { cat to it }
            } ?: return ""
            val age = now - snap.second.atMs
            val prefix = if (snap.first == com.ribbon.gateway.channel.ChannelErrors.CHAT) "" else snap.first + " "
            if (age in 0..86_400_000L) {
                prefix + snap.second.message + " · " + chAgo(age)
            } else {
                prefix + snap.second.message
            }
        }
    }
    val dead = isCredentialDead(acc, now)
    // 渠道能力读能力标记，不写死 id（AGENTS.md 第十一节规则 3）。
    val canRefresh = channelSupportsRefresh(acc.provider)
    val reason = if (dead) {
        if (canRefresh) "登录已过期，请回本渠道重新登录这个号"
        else "登录已过期，请回本渠道重新登录这个号。此渠道不支持自动续期"
    } else chBriefErr(raw)
    val hint = when {
        dead -> ""
        acc.riskActive(now) -> "上游风控拦下了，冷却到期会自动恢复"
        else -> ""
    }
    return if (hint.isEmpty()) reason else reason + " · " + hint
}

internal data class CreditView(val value: String, val note: String, val tone: ChTone)

// 【creditAgoText 已删除 · 2026-11-27】唯一读者是 creditOf 里的 Marvis 估算分支，
// 该分支随 Marvis 渠道一起移除，函数成了零调用死代码。

internal fun creditOf(acc: Account, now: Long): CreditView {
    val d = acc.creditDetail
    // 【Marvis 估算分支已删除 · 2026-11-27】
    // 原先这里对 marvis 特判：读 acc.credits（本地扣减后的估算值）而不是 creditDetail
    // （上游实测快照），并标注「估算 · 上次实测 X」。Marvis 渠道整体移除后该分支恒不命中，
    // 且本地扣减入口（deductTokensOnSuccess）也已一并删除 —— 现在所有渠道的 credits
    // 都只在上游实测时更新，直接展示 creditDetail 即可，不存在「估算值」这种状态。
    // total < 0 是「未知」哨兵（CreditSummary 默认 -1.0），不当余额显示。
    if (d != null && d.total >= 0) {
        val usable = d.packages.filter { it.remaining > 0 }
        val poolLeft = d.packages.sumOf { it.remaining }
        // 分项展示比只给合计信息量大：
        // Qoder 这类渠道套餐和资源包是两套额度，套餐用完（0/300）但资源包还有
        // 175 时，只显示「175」用户不知道自己下周套餐会恢复，
        // 显示「资源包 175/400 · 套餐 0/300」才说得清。
        val note = when {
            d.packages.size == 1 -> {
                val p0 = d.packages[0]
                p0.name + " " + chNum(p0.remaining) + "/" + chNum(p0.total)
            }
            usable.size == 1 -> {
                val p0 = usable[0]
                p0.name + " " + chNum(p0.remaining) + "/" + chNum(p0.total)
            }
            usable.isNotEmpty() -> usable.size.toString() + " 个可用套餐"
            d.packages.isEmpty() -> ""
            poolLeft > 0 -> "本期额度已用尽"
            else -> "额度已用尽"
        }
        // 2026-11-26 用户裁决：删「· 实测于 N 分钟前」尾巴 —— 每张卡都挂同一句，是噪音。
        // 套餐数/额度用尽这些状态词保留（那是用户要判断的），时间不标。
        return CreditView(
            value = chNum(d.total),
            note = note,
            tone = if (d.total > 0) ChTone.OK else ChTone.WARN,
        )
    }
    if (acc.creditFailed || d != null) {
        val why = com.ribbon.gateway.channel.ChannelErrors
            .lastFor(acc.provider, acc.uid, com.ribbon.gateway.channel.ChannelErrors.CREDITS)
        if (acc.credits >= 0.0) {
            return CreditView(
                value = chNum(acc.credits),
                note = "上次已保存 · " + (why ?: "本次暂未更新"),
                tone = ChTone.NEUTRAL,
            )
        }
        // 判定读 kind，原文 why 只用于展示（AGENTS.md 第十一节规则 1、2）。
        val kind = com.ribbon.gateway.channel.ChannelErrorText.kindOf(acc.lastErrorKind)
        val credentialDead = isCredentialDead(acc, now)
        val value = when {
            credentialDead -> "登录已过期"
            kind == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked -> "被上游拒绝"
            kind == com.ribbon.gateway.channel.ErrorKind.RateLimited -> "查询被限流"
            else -> "没查到"
        }
        // why == null 是真实情况：签到后复查走的是不带 uid 的 report（AccountStore:1868），
        // 而这里读的是带 uid 的 lastFor，两者 key 不同（ChannelErrors.key 用 '*' 兜空 uid），
        // 所以「查过且失败、但这个号名下没有条目」会出现。这种状态下
        // note 不能再编「上游无响应」，tone 也不能当「有明确错误」。
        val noEntryForThisAccount = why == null
        // 用 if 链而不是 when + !!：why != null 分支里 Kotlin 能智能转换，
        // 不需要非空断言，也不必为编译器补一个走不到的分支。
        val note = if (credentialDead) {
            "请回本渠道重新登录这个号"
        } else if (kind == com.ribbon.gateway.channel.ErrorKind.PolicyBlocked) {
            "上游拒绝了这次查询，换个网络或稍后再点刷新"
        } else if (why != null) {
            why
        } else {
            "本次没有记录到具体原因，稍后点刷新重试"
        }
        return CreditView(
            value = value,
            note = note,
            tone = when {
                credentialDead -> ChTone.BAD
                // 没取到具体原因 = 尚未判定，用中性色，不冒充「已知的坏」。
                noEntryForThisAccount -> ChTone.NEUTRAL
                else -> ChTone.WARN
            },
        )
    }
    // 查过但没拿到可用数值（失败快照 / total 未知）走上面的分支；这里只剩「从未查过」。
    return CreditView(value = "查询中…", note = "", tone = ChTone.NEUTRAL)
}

internal fun infoLineOf(acc: Account, now: Long): String {
    val parts = mutableListOf<String>()
    val hits = chHits(acc)
    if (hits > 0) parts.add("已用 " + hits + " 次")

    val ch = ChannelRegistry.of(acc)
    val ci = acc.checkinInfo
    if (ch?.supportsCheckin == true && (ci != null || ch.checkinActivityScoped)) {
        // 活动制渠道（如 Qoder）活动未下发到该账号时没有可签的东西，
        // 此时不该在卡片上留任何签到文案，否则会和顶部的签到按钮自相矛盾。
        // 状态文案统一由 CheckinStatus.displayText() 给，不在这里散着写 ——
        // 之前 4 个分支里有两处「已签」变体，改一处漏一处的风险太高。
        val streak = when {
            ci == null -> "签到状态获取失败"
            !ci.active && ch.checkinActivityScoped -> ""
            else -> ci.displayText()
        }
        if (streak.isNotEmpty()) {
            parts.add(
                if (ci?.hasWeekProgress == true) {
                    streak + " · " + ci.weekProgressTitle + " " + ci.weekCheckinDays + "/7"
                } else {
                    streak
                }
            )
        }
    }

    val exp = chExpiry(acc, now)
    if (exp.isNotEmpty()) {
        parts.add(
            when {
                isCredentialDead(acc, now) -> chExpiry(acc, now).ifEmpty { "首选凭据已失效" }
                isCredentialExpired(acc, now) -> chExpiry(acc, now)
                !channelSupportsRefresh(acc.provider) -> exp + " · 此渠道不支持续期，到期请重新登录"
                acc.refreshToken.isEmpty() -> exp + " · 本机未存续期票，重新登录可恢复自动续期"
                else -> exp
            }
        )
    }
    return parts.joinToString(" · ")
}

// internal 而非 private：同包的 ChannelsSupport.kt:681（chExpiry）也要用它判断
// 「到期前是否会自动续期」。Kotlin 顶层 private 是**文件级**可见，同包也跨不过去，
// 原样 private 会让 chExpiry 编译失败（Cannot access ... it is private in file）。
// 放宽到 internal 是本模块内最小可见性，函数体与返回值一字未动。
internal fun channelSupportsRefresh(provider: String): Boolean =
    com.ribbon.gateway.channel.ChannelRegistry.byId(provider)?.refreshPolicy()?.supported ?: false

@Composable
internal fun infoLineColor(acc: Account, now: Long): Color = when {
    isCredentialDead(acc, now) -> WbTheme.colors.bad
    isCredentialExpired(acc, now) -> WbTheme.colors.warn
    acc.expiresAtMs > 0 && acc.expiresAtMs - now < 86400_000L -> WbTheme.colors.warn
    else -> WbTheme.colors.textTertiary
}

@Composable
internal fun AccountCard(
    acc: Account,
    now: Long,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onUnblock: () -> Unit,
    onDelete: () -> Unit,
    onReasonClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    pendingCredit: Boolean = false,
) {
    val status = statusOf(acc, now)
    val reason = failureReason(acc, now)
    val info = infoLineOf(acc, now)
    val channel = ChannelRegistry.of(acc)
    val showCredits = channel?.supportsCredits != false
    val credit = creditOf(acc, now)
    val brand = brandColorOf(acc.provider)

    ChCard(modifier = modifier, onClick = onOpen, padding = WbTheme.dimens.md) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(WbTheme.dimens.iconAvatar)
                    .clip(CircleShape)
                    .background(brand),
                contentAlignment = Alignment.Center,
            ) {
                ChText(
                    text = acc.nickname.take(1).uppercase(),
                    style = WbTheme.type.heading,
                    color = Color.White,
                    weight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(WbTheme.dimens.md))
            Column(Modifier.weight(1f)) {
                ChText(
                    text = acc.nickname,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            ChSwitch(checked = acc.enabled, label = acc.nickname + " 启用", onCheckedChange = onToggle)
        }

        if (showCredits) {
            Spacer(Modifier.height(WbTheme.dimens.sm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ChText(
                    // 同上：空串是「单位未知」不是「没值」，`?:` 接不住空串会显示空标签。
                    // 中性词「额度」对应的是旁边 credit.value 那个数字。
                    text = (channel?.creditUnit).orEmpty().ifEmpty { "额度" },
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = credit.value,
                    style = WbTheme.type.stat,
                    color = when (credit.tone) {
                        ChTone.OK -> WbTheme.colors.ok
                        ChTone.WARN -> WbTheme.colors.warn
                        else -> WbTheme.colors.textPrimary
                    },
                    weight = FontWeight.Normal,
                    maxLines = 1,
                )
                if (credit.note.isNotEmpty()) {
                    Spacer(Modifier.width(WbTheme.dimens.sm))
                    ChText(
                        text = credit.note,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.micro,
                        color = if (credit.tone == ChTone.WARN) {
                            WbTheme.colors.warn
                        } else {
                            WbTheme.colors.textTertiary
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (pendingCredit) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .padding(start = WbTheme.dimens.sm)
                            .size(ChDim.spinner),
                        strokeWidth = ChDim.spinnerStroke,
                        color = WbTheme.colors.textTertiary,
                    )
                }
            }
        }

        if (info.isNotEmpty() || reason.isNotEmpty()) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            Column {
                if (info.isNotEmpty()) {
                    ChText(
                        text = info,
                        style = WbTheme.type.micro,
                        color = infoLineColor(acc, now),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (reason.isNotEmpty()) {
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = reason,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onReasonClick(reason) },
                        style = WbTheme.type.micro,
                        color = if (status.tone == ChTone.BAD) {
                            WbTheme.colors.bad
                        } else {
                            WbTheme.colors.textTertiary
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(WbTheme.dimens.sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChBadge(text = status.text, tone = status.tone)
            if (acc.priority != DEFAULT_PRIORITY) {
                Spacer(Modifier.width(WbTheme.dimens.xs))
                ChBadge(
                    text = "优先 " + acc.priority,
                    tone = if (acc.priority < DEFAULT_PRIORITY) ChTone.ACCENT else ChTone.NEUTRAL,
                )
            }
            val cooling = acc.modelCooldown.entries.filter { it.value > now }.sortedBy { it.value }
            if (cooling.isNotEmpty()) {
                val longest = cooling.maxOf { it.value }
                val names = cooling.map { it.key.substringAfterLast('/') }
                val nameText = if (names.size <= 2) {
                    names.joinToString("、")
                } else {
                    names.take(2).joinToString("、") + " 等" + names.size + "个"
                }
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = nameText + " 冷却 " + chRemain(longest - now),
                    modifier = Modifier.weight(1f),
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.warn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (isFlagged(acc, now)) {
                ChTextButton(text = "解除", onClick = onUnblock)
            }
            ChTextButton(text = "删除", tone = ChTone.BAD, onClick = onDelete)
        }
    }
}

/** 账号默认优先级。Account.priority 的初始值。 */
private const val DEFAULT_PRIORITY = 100
