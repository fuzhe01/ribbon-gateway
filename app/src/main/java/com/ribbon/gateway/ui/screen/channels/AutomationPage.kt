package com.ribbon.gateway.ui.screen.channels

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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.channel.impl.DumateChannel
import com.ribbon.gateway.channel.impl.RaccoonChannel
import com.ribbon.gateway.channel.impl.WorkBuddyChannel
import com.ribbon.gateway.channel.impl.XfyunChannel
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.launch

/**
 * 活动任务页。按渠道渲染对应内容。
 */
@Composable
fun AutomationPage(
    channelId: String,
    accounts: List<Account>,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        DetailHeader(
            title = when (channelId) {
                "buddy" -> "活动任务"
                "dumate" -> "成长计划"
                else -> "活动任务"
            },
            subtitle = when (channelId) {
                "buddy" -> "签到、成长任务、伙伴旅行与抽奖"
                "dumate" -> "成长计划任务与抽奖"
                else -> "签到与一次性任务"
            },
            onBack = onBack,
            onImport = {},
            onExport = {},
        )
        when (channelId) {
            "buddy" -> BuddyAutomation(accounts)
            "dumate" -> DumateAutomation(accounts)
            "raccoon" -> RaccoonAutomation(accounts)
            "xfyun" -> XfyunAutomation(accounts)
            else -> EmptyBlock("该渠道暂无活动任务")
        }
    }
}

/**
 * WorkBuddy 活动：旅行状态与领取。
 */
@Composable
private fun BuddyAutomation(accounts: List<Account>) {
    val scope = rememberCoroutineScope()
    val ch = remember { ChannelRegistry.byId("buddy") as? WorkBuddyChannel }
    var status by remember { mutableStateOf<WorkBuddyChannel.TravelStatus?>(null) }
    var locations by remember {
        mutableStateOf<List<WorkBuddyChannel.TravelLocation>>(emptyList())
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val acc = accounts.firstOrNull()

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        locations = ch.travelLocations(acc).orEmpty()
        status = ch.travelStatus(acc)
        message = when {
            status == null -> "状态获取失败"
            status!!.arrived -> "已到达 " + status!!.locationName + "，可领取奖励"
            status!!.state == "traveling" -> "旅行中 " + status!!.locationName
            else -> "空闲，共 " + locations.size + " 个地点"
        }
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
private fun DumateAutomation(accounts: List<Account>) {
    val scope = rememberCoroutineScope()
    val ch = remember { ChannelRegistry.byId("dumate") as? DumateChannel }
    var tasks by remember { mutableStateOf<List<DumateChannel.ActivityTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val acc = accounts.firstOrNull()

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        val all = ch.fetchActivityTasks(acc)
        // 只留可自动完成的，其余在 UI 里是死行
        tasks = all.orEmpty().filter { it.automatable }
        message = when {
            all == null -> "查询失败：" + ch.lastTaskError
            tasks.isEmpty() -> "没有可自动完成的任务"
            else -> tasks.size.toString() + " 个任务可自动完成"
        }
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
private fun RaccoonAutomation(accounts: List<Account>) {
    val scope = rememberCoroutineScope()
    val ch = remember { ChannelRegistry.byId("raccoon") as? RaccoonChannel }
    var tasks by remember { mutableStateOf<List<RaccoonChannel.LoginTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val acc = accounts.firstOrNull()

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        val list = ch.fetchLoginTasks(acc)
        tasks = list.orEmpty()
        message = when {
            list == null -> "查询失败：" + ch.lastTaskError
            tasks.all { it.claimed } -> "全部已领取"
            else -> tasks.count { !it.claimed }.toString() + " 个可领取"
        }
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
private fun XfyunAutomation(accounts: List<Account>) {
    val scope = rememberCoroutineScope()
    val ch = remember { ChannelRegistry.byId("xfyun") as? XfyunChannel }
    var tasks by remember { mutableStateOf<List<XfyunChannel.RewardTask>>(emptyList()) }
    var points by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val acc = accounts.firstOrNull()

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中…"
        val list = ch.rewardTasks(acc)
        tasks = list.orEmpty()
        points = runCatching { ch.dailyPoints(acc) }.getOrDefault(0)
        message = when {
            list == null -> "查询失败"
            tasks.isEmpty() -> "没有可领取的奖励"
            else -> "共 " + tasks.size + " 个奖励 · 当前 " + points + " 积分"
        }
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
