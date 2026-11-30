package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.impl.AutoClawCNChannel
import com.ribbon.gateway.channel.impl.DumateChannel
import com.ribbon.gateway.channel.impl.LoomyChannel
import com.ribbon.gateway.channel.impl.RaccoonChannel
import com.ribbon.gateway.channel.impl.WorkBuddyBase
import com.ribbon.gateway.channel.impl.WorkBuddyChannel
import com.ribbon.gateway.channel.impl.XfyunChannel
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.launch

/**
 * 活动任务页。按渠道渲染对应内容。
 */

/** 任务写操作的作用域：进程级，离页不中断进行中的领取/批量完成。 */
private fun automationScope(context: android.content.Context): kotlinx.coroutines.CoroutineScope =
    (context.applicationContext as com.ribbon.gateway.RibbonApp).appScope
@Composable
fun AutomationPage(
    channelId: String,
    accounts: List<Account>,
    onBack: () -> Unit,
) {
    // 选中账号：多账号横滑选择，单账号直接显示昵称；各任务页只操作选中号。
    var selectedUid by remember(channelId) { mutableStateOf(accounts.firstOrNull()?.uid) }
    val acc = accounts.firstOrNull { it.uid == selectedUid } ?: accounts.firstOrNull()
    Column(Modifier.fillMaxSize()) {
        DetailHeader(
            title = when (channelId) {
                "buddy" -> "活动任务"
                "dumate" -> "成长计划"
                "loomy" -> "积分与邀请"
                "autoclaw-cn" -> "一次性任务"
                "raccoon" -> "登录任务"
                "xfyun" -> "一次性奖励"
                else -> "活动任务"
            },
            subtitle = when (channelId) {
                "buddy" -> "伙伴旅行与奖励领取"
                "dumate" -> "成长计划任务自动完成"
                "loomy" -> "兑换码充值、邀请码绑定、新手任务"
                "autoclaw-cn" -> "下载客户端、新手任务等，每个号只能领一次"
                "raccoon" -> "桌面端、移动端一次性登录奖励"
                "xfyun" -> "客户端下载奖励，每个号只能领一次"
                else -> "签到与一次性任务"
            },
            onBack = onBack,
            showImportExport = false,
        )
        if (accounts.size > 1) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = WbTheme.dimens.md, vertical = WbTheme.dimens.xs),
                horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                accounts.forEach { a ->
                    val selected = a.uid == acc?.uid
                    ChTextButton(
                        text = a.nickname.ifEmpty { a.uid },
                        tone = if (selected) ChTone.ACCENT else ChTone.NEUTRAL,
                        bold = selected,
                        onClick = { selectedUid = a.uid },
                    )
                }
            }
        } else if (acc != null) {
            ChText(
                text = acc.nickname.ifEmpty { acc.uid },
                modifier = Modifier.padding(
                    horizontal = WbTheme.dimens.md,
                    vertical = WbTheme.dimens.xs,
                ),
                style = WbTheme.type.caption,
                color = WbTheme.colors.textSecondary,
            )
        }
        // 切换账号时重建任务页状态，避免上一个号的数据残留。
        key(acc?.uid) {
            when (channelId) {
                "buddy" -> BuddyAutomation(acc)
                "dumate" -> DumateAutomation(acc)
                "raccoon" -> RaccoonAutomation(acc)
                "xfyun" -> XfyunAutomation(acc)
                "loomy" -> LoomyAutomation(acc)
                "autoclaw-cn" -> AutoClawAutomation(channelId, acc)
                else -> EmptyBlock("该渠道暂无活动任务")
            }
        }
    }
}

/**
 * WorkBuddy 活动：旅行状态与领取。
 */
@Composable
private fun BuddyAutomation(acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val ch = remember { ChannelRegistry.byId("buddy") as? WorkBuddyChannel }
    var status by remember { mutableStateOf<WorkBuddyBase.TravelStatus?>(null) }
    var locations by remember {
        mutableStateOf<List<WorkBuddyBase.TravelLocation>>(emptyList())
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            locations = ch.travelLocations(acc).orEmpty()
            status = ch.travelStatus(acc)
            message = when {
                status == null -> "状态获取失败"
                status!!.arrived -> "已到达 " + status!!.locationName + "，可领取奖励"
                status!!.state == "traveling" -> "旅行中 " + status!!.locationName
                else -> "空闲，共 " + locations.size + " 个地点"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
                if (status?.arrived == true) {
                    Spacer(Modifier.height(WbTheme.dimens.sm))
                    ChTextButton(
                        text = "领取旅行奖励",
                        tone = ChTone.ACCENT,
                        enabled = !busy,
                        bold = true,
                        onClick = {
                            scope.launch {
                                busy = true
                                val r = ch?.travelClaim(acc)
                                message = if (r == null) {
                                    "领取失败：" + ch?.lastTravelError.orEmpty()
                                } else {
                                    "领取成功，获得 " + r.credit + " 积分"
                                }
                                busy = false
                                reload()
                            }
                        },
                    )
                }
            }
        }
        items(locations) { loc ->
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = loc.name, weight = FontWeight.Medium)
                        ChText(
                            text = loc.hoursMax.toString() + " 小时 · 最高 " +
                                loc.rewardMax + " 积分",
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    ChTextButton(
                        text = "出发",
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                val st = ch?.travelDepart(acc, loc.id)
                                message = if (st == null) {
                                    "出发失败：" + ch?.lastTravelError.orEmpty()
                                } else "已出发前往 " + loc.name
                                busy = false
                                reload()
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * Dumate 活动：成长计划任务。
 */
@Composable
private fun DumateAutomation(acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val ch = remember { ChannelRegistry.byId("dumate") as? DumateChannel }
    var tasks by remember { mutableStateOf<List<DumateChannel.ActivityTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            val all = ch.fetchActivityTasks(acc)
            // 只留可自动完成的，其余在 UI 里是死行
            tasks = all.orEmpty().filter { it.automatable }
            message = when {
                all == null -> "查询失败：" + ch.lastTaskError
                tasks.isEmpty() -> "没有可自动完成的任务"
                else -> tasks.size.toString() + " 个任务可自动完成"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChTextButton(
                    text = "全部自动完成",
                    tone = ChTone.ACCENT,
                    enabled = !busy && tasks.any { it.automatable },
                    bold = true,
                    onClick = {
                        scope.launch {
                            busy = true
                            var ok = 0
                            var fail = 0
                            for (t in tasks.filter { it.automatable }) {
                                val r = ch?.completeTask(acc, t)
                                if (r?.verified == true) ok++ else fail++
                            }
                            message = "完成 " + ok + " 个，失败 " + fail + " 个"
                            busy = false
                            reload()
                        }
                    },
                )
            }
        }
        items(tasks) { t ->
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = t.title, weight = FontWeight.Medium)
                        ChText(
                            text = t.done.toString() + "/" + t.repeat + " · " +
                                t.taskType + " · " + t.rewardPoints + " 积分",
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    ChTextButton(
                        text = "完成",
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                val r = ch?.completeTask(acc, t)
                                message = r?.message.orEmpty().ifEmpty {
                                    if (r?.verified == true) "已完成" else "未确认"
                                }
                                busy = false
                                reload()
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * Raccoon 新用户任务：桌面端与移动端登录奖励。
 */
@Composable
private fun RaccoonAutomation(acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val ch = remember { ChannelRegistry.byId("raccoon") as? RaccoonChannel }
    var tasks by remember { mutableStateOf<List<RaccoonChannel.LoginTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            val list = ch.fetchLoginTasks(acc)
            tasks = list.orEmpty()
            message = when {
                list == null -> "查询失败：" + ch.lastTaskError
                tasks.all { it.claimed } -> "全部已领取"
                else -> tasks.count { !it.claimed }.toString() + " 个可领取"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
            }
        }
        items(tasks) { t ->
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = taskTitle(t.key), weight = FontWeight.Medium)
                        ChText(
                            text = if (t.claimed) {
                                "已领取"
                            } else {
                                "+" + t.points + " 积分"
                            },
                            style = WbTheme.type.caption,
                            color = if (t.claimed) {
                                WbTheme.colors.textSecondary
                            } else {
                                WbTheme.colors.textPrimary
                            },
                        )
                    }
                    if (!t.claimed) {
                        ChTextButton(
                            text = "领取",
                            tone = ChTone.ACCENT,
                            enabled = !busy,
                            bold = true,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val platform = if (t.key.startsWith("mobile")) {
                                        "mobile"
                                    } else {
                                        "desktop"
                                    }
                                    val r = ch?.claimLoginReward(acc, platform)
                                    message = when (r) {
                                        is com.ribbon.gateway.channel.CheckinResult.Claimed ->
                                            "领取成功，获得 " + r.credit.toInt() + " 积分"
                                        is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                                            "已经领过了"
                                        is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                                            "该任务还不满足条件"
                                        is com.ribbon.gateway.channel.CheckinResult.Failed ->
                                            "领取失败：" + r.message
                                        null -> "领取失败"
                                    }
                                    busy = false
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 任务 key 转中文名。 */
private fun taskTitle(key: String): String = when (key) {
    "register_pack" -> "注册奖励"
    "desktop_login" -> "桌面端登录"
    "mobile_login" -> "移动端登录"
    "active_7d" -> "连续活跃 7 天"
    "first_payment" -> "首次付费"
    else -> key
}

/**
 * 讯飞星辰活动：一次性下载奖励。
 */
@Composable
private fun XfyunAutomation(acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val ch = remember { ChannelRegistry.byId("xfyun") as? XfyunChannel }
    var tasks by remember { mutableStateOf<List<XfyunChannel.RewardTask>>(emptyList()) }
    var points by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            val list = ch.rewardTasks(acc)
            tasks = list.orEmpty()
            points = runCatching { ch.dailyPoints(acc) }.getOrDefault(0)
            message = when {
                list == null -> "查询失败"
                tasks.isEmpty() -> "没有可领取的奖励"
                else -> "共 " + tasks.size + " 个奖励 · 当前 " + points + " 积分"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
            }
        }
        items(tasks) { t ->
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = t.title, weight = FontWeight.Medium)
                        ChText(
                            text = if (t.claimed == true) "已领取" else "+" + t.points + " 积分",
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    if (t.claimed != true) {
                        ChTextButton(
                            text = "领取",
                            tone = ChTone.ACCENT,
                            enabled = !busy,
                            bold = true,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val r = ch?.claimReward(acc, t.key)
                                    message = when (r) {
                                        is com.ribbon.gateway.channel.CheckinResult.Claimed ->
                                            "领取成功，获得 " + r.credit.toInt() + " 积分"
                                        is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                                            "已经领过了"
                                        is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                                            "还不满足条件"
                                        is com.ribbon.gateway.channel.CheckinResult.Failed ->
                                            "领取失败：" + r.message
                                        null -> "领取失败"
                                    }
                                    busy = false
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Loomy 积分与邀请：兑换码充值、邀请码绑定、新手任务。
 */
@Composable
private fun LoomyAutomation(acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val ch = remember { ChannelRegistry.byId("loomy") as? LoomyChannel }
    var codeInput by remember { mutableStateOf("") }
    var inviteInput by remember { mutableStateOf("") }
    var balance by remember { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    var activation by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var invites by remember {
        mutableStateOf<List<Triple<String, Int, Int>>>(emptyList())
    }
    var tasks by remember { mutableStateOf<LoomyChannel.TaskState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            balance = ch.pointsBalance(acc)
            activation = ch.activationStatus(acc)
            invites = ch.invitationCodes(acc)
            tasks = ch.fetchTasks(acc)
            loaded = true
            message = if (balance == null && activation == null && tasks == null) {
                "读取失败：网络不通或登录已失效，请重新登录后再试"
            } else ""
        }.onFailure {
            loaded = true
            message = "读取失败：" + (it.message ?: "网络异常")
        }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    val applied = activation?.optString("appliedInvitationCode").orEmpty()
    val activated = activation?.optBoolean("activated", false) == true

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = "兑换码", weight = FontWeight.SemiBold)
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it.uppercase() },
                    hint = "LMY-XXXX-XXXX-XXXX-XXXX",
                )
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChTextButton(
                    text = "兑换到此账号",
                    tone = ChTone.ACCENT,
                    enabled = !busy,
                    bold = true,
                    onClick = {
                        val code = codeInput.trim().uppercase()
                        if (code.isEmpty()) {
                            message = "请先填写兑换码"
                        } else {
                            scope.launch {
                                busy = true
                                message = "正在兑换…"
                                val r = ch?.redeemCode(acc, code)
                                message = when {
                                    r == null -> "兑换失败"
                                    r.ok -> "兑换成功 +" + r.points +
                                        (if (r.balance > 0) "，余额 " + r.balance else "") +
                                        (if (r.sender.isNotEmpty()) " · " + r.sender else "")
                                    else -> r.message
                                }
                                busy = false
                                if (r?.ok == true) reload()
                            }
                        }
                    },
                )
            }
        }
        item {
            ChCard {
                ChText(text = "绑定邀请码", weight = FontWeight.SemiBold)
                ChText(
                    text = when {
                        applied.isNotEmpty() -> "已绑 $applied"
                        activation != null -> "未绑邀请码"
                        else -> "绑定状态未知"
                    },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                if (!activated && applied.isEmpty()) {
                    Spacer(Modifier.height(WbTheme.dimens.xs))
                    ChTextField(
                        value = inviteInput,
                        onValueChange = { inviteInput = it.uppercase() },
                        hint = "6 位邀请码，如 C6FFXV",
                    )
                    Spacer(Modifier.height(WbTheme.dimens.sm))
                    ChTextButton(
                        text = "绑定邀请码",
                        enabled = !busy,
                        onClick = {
                            val code = inviteInput.trim().uppercase()
                            if (code.isEmpty()) {
                                message = "请先填写要绑定的邀请码"
                            } else {
                                scope.launch {
                                    busy = true
                                    message = "正在绑定…"
                                    val r = ch?.activateWithCode(acc, code)
                                    message = when {
                                        r == null -> "绑定失败"
                                        r.ok -> buildString {
                                            append(r.message)
                                            if (r.appliedCode.isNotEmpty()) append("：${r.appliedCode}")
                                            if (r.balance > 0) append("，余额 ${r.balance}")
                                        }
                                        else -> r.message
                                    }
                                    busy = false
                                    if (r?.ok == true) reload()
                                }
                            }
                        },
                    )
                }
            }
        }
        item {
            ChCard {
                ChText(text = "积分余额", weight = FontWeight.SemiBold)
                ChText(
                    text = if (balance != null && balance!!.first >= 0) {
                        buildString {
                            append("可用 ${balance!!.first}")
                            if (balance!!.second >= 0) append(" · 永久 ${balance!!.second}")
                            if (balance!!.third >= 0) append(" · 今日 ${balance!!.third}")
                        }
                    } else {
                        "没查到积分余额"
                    },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 2,
                )
                invites.forEach { invite ->
                    val exhausted = invite.second >= invite.third && invite.third > 0
                    ChText(
                        text = "邀请码 ${invite.first} · ${invite.second}/${invite.third}" +
                            if (exhausted) " · 已用完" else " · 可用",
                        style = WbTheme.type.micro,
                        color = if (exhausted) WbTheme.colors.warn
                        else WbTheme.colors.textSecondary,
                    )
                }
            }
        }
        item {
            ChCard {
                val st = tasks
                ChText(
                    text = when {
                        !loaded -> "正在读取新手任务…"
                        st == null -> "新手任务读取失败：" + ch?.lastTaskError.orEmpty()
                        else -> "新手任务 " + st.doneCount + "/" + st.done.size +
                            " · 已得 " + st.earned.toInt() + "/" + st.total.toInt()
                    },
                    weight = FontWeight.Medium,
                    maxLines = 2,
                )
                if (st != null && !st.allDone) {
                    Spacer(Modifier.height(WbTheme.dimens.sm))
                    ChTextButton(
                        text = "一键完成",
                        tone = ChTone.ACCENT,
                        enabled = !busy,
                        bold = true,
                        onClick = {
                            scope.launch {
                                busy = true
                                message = "正在补齐新手任务…"
                                message = ch?.completeAllTasks(acc).orEmpty()
                                busy = false
                                reload()
                            }
                        },
                    )
                }
            }
        }
        items(tasks?.done?.entries?.toList().orEmpty()) { entry ->
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(text = entry.value.first, weight = FontWeight.Medium)
                        ChText(
                            text = if (entry.value.second) "已完成" else "未完成",
                            style = WbTheme.type.caption,
                            color = if (entry.value.second) WbTheme.colors.ok
                            else WbTheme.colors.textSecondary,
                        )
                    }
                    if (!entry.value.second) {
                        ChTextButton(
                            text = "完成",
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val r = ch?.completeTask(acc, entry.key)
                                    message = when (r) {
                                        is com.ribbon.gateway.channel.CheckinResult.Claimed ->
                                            "任务奖励已到账 +" + r.credit.toInt()
                                        is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                                            "任务已完成过"
                                        is com.ribbon.gateway.channel.CheckinResult.Failed ->
                                            "完成失败：" + r.message
                                        else -> "完成失败"
                                    }
                                    busy = false
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
        if (message.isNotEmpty()) {
            item {
                ChCard {
                    ChText(
                        text = message,
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.accent,
                        maxLines = 3,
                    )
                }
            }
        }
    }
}

/**
 * AutoClaw 一次性任务：下载客户端、新手任务奖励。
 */
@Composable
private fun AutoClawAutomation(channelId: String, acc: Account?) {
    // 写操作挂进程级作用域：离页不中断
    val scope = automationScope(LocalContext.current)
    val cn = remember { ChannelRegistry.byId("autoclaw-cn") as? AutoClawCNChannel }
    var tasks by remember {
        mutableStateOf<List<AutoClawCNChannel.TaskItem>>(emptyList())
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    suspend fun reload() {
        if (acc == null) return
        busy = true
        message = "查询中…"
        runCatching {
            val all = cn?.fetchTasks(acc)
            // 只留非每日任务
            tasks = all.orEmpty().filter { it.type != "daily" }
            message = when {
                all == null -> "查询失败：" + cn?.lastTaskError.orEmpty()
                tasks.isEmpty() -> "这个号没有可显示的一次性任务"
                else -> tasks.count { it.status != "completed" }.toString() + " 个未完成"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(WbTheme.dimens.md),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium, maxLines = 2)
            }
        }
        items(tasks) { t ->
            val done = t.status == "completed"
            val claimable = !done && t.clientTriggered
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(
                            text = autoClawTaskTitle(t),
                            weight = FontWeight.Medium,
                        )
                        ChText(
                            text = autoClawTaskLine(t),
                            style = WbTheme.type.caption,
                            color = if (done) WbTheme.colors.ok
                            else WbTheme.colors.textSecondary,
                            maxLines = 2,
                        )
                    }
                    if (claimable) {
                        ChTextButton(
                            text = t.btnText.ifEmpty { "领取" },
                            tone = ChTone.ACCENT,
                            enabled = !busy,
                            bold = true,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    val r = cn?.claimTask(acc, t.id)
                                    message = when (r) {
                                        is com.ribbon.gateway.channel.CheckinResult.Claimed ->
                                            if (r.credit > 0) "已领取 " + r.credit.toInt() + " 积分"
                                            else "已完成"
                                        is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed ->
                                            "这个任务之前已经完成了"
                                        is com.ribbon.gateway.channel.CheckinResult.NotEligible ->
                                            r.reason
                                        is com.ribbon.gateway.channel.CheckinResult.Failed ->
                                            r.message.ifEmpty { "没领到，稍后再试一次" }
                                        null -> "领取失败"
                                    }
                                    busy = false
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 计数型任务标题带进度。 */
private fun autoClawTaskTitle(task: AutoClawCNChannel.TaskItem): String =
    if (task.type == "count" && task.targetCount > 0) {
        task.title + "（" + task.currentCount + "/" + task.targetCount + "）"
    } else task.title

/** 任务副标题：积分 + 状态。 */
private fun autoClawTaskLine(task: AutoClawCNChannel.TaskItem): String {
    val pts = if (task.points > 0) task.points.toString() + " 积分 · " else ""
    val state = when {
        task.status == "completed" -> "已领取"
        !task.clientTriggered -> "需在客户端完成"
        task.statusDesc.isNotEmpty() -> task.statusDesc
        task.desc.isNotEmpty() -> task.desc
        else -> "可领取"
    }
    return pts + state
}
