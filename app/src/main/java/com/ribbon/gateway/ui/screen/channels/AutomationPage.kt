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
import com.ribbon.gateway.channel.impl.WorkBuddyChannel
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.ui.core.ChText
import com.ribbon.gateway.ui.core.ChTextButton
import com.ribbon.gateway.ui.core.ChTone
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
                                    "领取失败：" + ch.lastTravelError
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
                                    "出发失败：" + ch.lastTravelError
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
        val list = ch.fetchActivityTasks(acc)
        tasks = list.orEmpty()
        message = if (list == null) "查询失败"
        else "共 " + tasks.size + " 个任务，" + tasks.count { it.automatable } + " 个可自动完成"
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
                            text = t.done.toString() + "/" + t.repeat + " · " + t.taskType +
                                (if (t.automatable) "" else " · 不自动"),
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    if (t.automatable) {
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
}
