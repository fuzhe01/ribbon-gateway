package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.DisposableEffect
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
import com.ribbon.gateway.channel.impl.InternInkStoneChannel
import com.ribbon.gateway.channel.impl.LoomyChannel
import com.ribbon.gateway.channel.impl.RaccoonChannel
import com.ribbon.gateway.channel.impl.WorkBuddyBase
import com.ribbon.gateway.channel.impl.WorkBuddyChannel
import com.ribbon.gateway.channel.impl.XfyunChannel
import com.ribbon.gateway.core.TaskOutcome
import com.ribbon.gateway.core.TaskProgress
import com.ribbon.gateway.core.TaskRunner
import com.ribbon.gateway.core.checkinTaskOutcome
import com.ribbon.gateway.data.TaskAccountResult
import com.ribbon.gateway.data.TaskStatus
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.CancellationException

/**
 * 活动任务页。按渠道渲染对应内容。
 */

/** 一类渠道任务的 UI 状态：订阅 runId，历史结果打底，进度覆盖。 */
private class AutomationTaskRun(
    val context: android.content.Context,
    val provider: String,
    val kind: String,
    val allAccounts: List<Account>,
    val allowSavedRetry: Boolean,
    var action: suspend (Account) -> TaskOutcome,
) {
    var runId by mutableStateOf<String?>(null)
    var progress by mutableStateOf<TaskProgress?>(null)
    var results by mutableStateOf<Map<String, TaskAccountResult>>(emptyMap())
    private var retryExhausted by mutableStateOf(false)
    val busy: Boolean get() = progress?.active == true

    fun restore() {
        val active = TaskRunner.activeRun(context, provider, kind)
        results = TaskRunner.savedResults(context, provider, kind) +
            active?.perAccount.orEmpty()
        if (active != null) {
            runId = active.runId
            progress = active
            retryExhausted = false
        }
    }

    private fun show(id: String) {
        runId = id
        results = TaskRunner.savedResults(context, provider, kind)
        progress = TaskRunner.progress(context, id)
        retryExhausted = false
    }

    fun start(accounts: List<Account>) {
        val active = TaskRunner.activeRun(context, provider, kind)
        if (active != null) {
            runId = active.runId
            progress = active
            results = TaskRunner.savedResults(context, provider, kind) + active.perAccount
            retryExhausted = false
            return
        }
        show(TaskRunner.start(context, provider, kind, accounts, action))
    }

    fun retry() {
        var id = runId?.let { TaskRunner.retry(it) }
        if (id == null && allowSavedRetry) {
            id = TaskRunner.retrySaved(context, provider, kind, allAccounts, action)
        }
        if (id != null) show(id) else retryExhausted = true
    }

    fun accept(p: TaskProgress) {
        if (p.runId != runId) return
        progress = p
        results = results + p.perAccount
    }

    val canRetry: Boolean
        get() {
            if (retryExhausted || (!allowSavedRetry && runId == null)) return false
            val candidates = if (allowSavedRetry) results.values else {
                results.values.filter { it.runId == runId }
            }
            return candidates.any {
                it.status == TaskStatus.failed || it.status == TaskStatus.rateLimited ||
                    it.status == TaskStatus.interrupted || it.status == TaskStatus.cancelled
            }
        }
}

@Composable
private fun rememberAutomationTaskRun(
    provider: String,
    kind: String,
    accounts: List<Account>,
    allowSavedRetry: Boolean = false,
    action: suspend (Account) -> TaskOutcome,
): AutomationTaskRun {
    val context = LocalContext.current
    val state = remember(context, provider, kind) {
        AutomationTaskRun(context, provider, kind, accounts, allowSavedRetry, action)
    }
    state.action = action
    LaunchedEffect(context, provider, kind) { state.restore() }
    val runId = state.runId
    DisposableEffect(runId) {
        if (runId == null) return@DisposableEffect onDispose {}
        val unsubscribe = TaskRunner.observe(context, runId) { state.accept(it) }
        onDispose(unsubscribe)
    }
    return state
}

/** 每账号执行结果与批量进度；只展示该渠道账号。 */
@Composable
private fun AutomationTaskResults(run: AutomationTaskRun, accounts: List<Account>) {
    val rows = accounts.mapNotNull { a -> run.results[a.uid]?.let { a to it } }
    val p = run.progress
    if (rows.isEmpty() && p == null) return
    val context = LocalContext.current
    // 长结果只在弹窗里展开，列表仍保持最多三行
    var detail by remember { mutableStateOf<Pair<Account, TaskAccountResult>?>(null) }
    ChCard {
        if (p != null) {
            ChText(
                text = if (p.active) "正在执行 " + p.done + "/" + p.total
                else "本批完成 " + p.done + "/" + p.total,
                weight = FontWeight.Medium,
            )
            if (p.active) {
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChTextButton(text = "取消本批", onClick = { TaskRunner.cancel(p.runId) })
            }
        }
        rows.forEach { (a, result) ->
            ChText(
                text = a.nickname.ifEmpty { a.uid } + "：" + result.message,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { detail = a to result },
                style = WbTheme.type.caption,
                color = when (result.status) {
                    TaskStatus.success -> WbTheme.colors.ok
                    TaskStatus.failed, TaskStatus.invalid -> WbTheme.colors.bad
                    TaskStatus.rateLimited, TaskStatus.interrupted, TaskStatus.cancelled ->
                        WbTheme.colors.warn
                    else -> WbTheme.colors.textSecondary
                },
                maxLines = 3,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (run.canRetry && p?.active != true) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChTextButton(
                text = "重试失败账号",
                tone = ChTone.ACCENT,
                onClick = { run.retry() },
            )
        }
    }
    detail?.let { (a, result) ->
        val fullText = "昵称：" + a.nickname.ifEmpty { "未设置" } +
            "\n渠道：" + a.provider +
            "\nuid：" + a.uid +
            "\n结果：" + result.message
        com.ribbon.gateway.ui.core.components.WbDialog(
            title = "账号执行结果",
            onDismiss = { detail = null },
            message = fullText,
            confirmText = "复制全部",
            onConfirm = {
                val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("任务执行结果", fullText))
                chToast(context, "已复制完整结果")
                detail = null
            },
        )
    }
}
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
                "intern" -> "新人免费额度"
                else -> "活动任务"
            },
            subtitle = when (channelId) {
                "buddy" -> "伙伴旅行与奖励领取"
                "dumate" -> "成长计划任务自动完成"
                "loomy" -> "兑换码充值、邀请码绑定、新手任务"
                "autoclaw-cn" -> "下载客户端、新手任务等，每个号只能领一次"
                "raccoon" -> "桌面端、移动端一次性登录奖励"
                "xfyun" -> "客户端下载奖励，每个号只能领一次"
                "intern" -> "新人墨点礼包，每个号只能领一次"
                else -> "签到与一次性任务"
            },
            onBack = onBack,
            showImportExport = false,
        )
        if (accounts.size > 1) {
            // 多号选择器用 LazyRow：账号多时只组合可见项
            androidx.compose.foundation.lazy.LazyRow(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = WbTheme.dimens.md, vertical = WbTheme.dimens.xs),
                horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(accounts.size, key = { i -> accounts[i].provider + "/" + accounts[i].uid }) { i ->
                    val a = accounts[i]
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
                "buddy" -> BuddyAutomation(acc, accounts)
                "dumate" -> DumateAutomation(acc, accounts)
                "raccoon" -> RaccoonAutomation(acc, accounts)
                "xfyun" -> XfyunAutomation(acc, accounts)
                "loomy" -> LoomyAutomation(acc, accounts)
                "autoclaw-cn" -> AutoClawAutomation(channelId, acc, accounts)
                "intern" -> InternAutomation(acc, accounts)
                else -> EmptyBlock("该渠道暂无活动任务")
            }
        }
    }
}

/**
 * WorkBuddy 活动：旅行状态与领取。
 */
@Composable
private fun BuddyAutomation(acc: Account?, accounts: List<Account>) {
    // 写操作由 TaskRunner 管理；查询状态仍按选中号读取
    val ch = remember { ChannelRegistry.byId("buddy") as? WorkBuddyChannel }
    var status by remember { mutableStateOf<WorkBuddyBase.TravelStatus?>(null) }
    var locations by remember {
        mutableStateOf<List<WorkBuddyBase.TravelLocation>>(emptyList())
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val claimRun = rememberAutomationTaskRun(
        "buddy", "travel.claim", accounts, allowSavedRetry = true,
    ) { a ->
        val r = ch?.travelClaim(a)
        if (r != null) TaskOutcome.Success("领取成功，获得 " + r.credit + " 积分")
        else TaskOutcome.Failed(ch?.lastTravelError.orEmpty().ifEmpty { "领取失败" })
    }
    var departLocationId by remember { mutableStateOf(0) }
    val departRun = rememberAutomationTaskRun("buddy", "travel.depart", accounts) { a ->
        val st = ch?.travelDepart(a, departLocationId)
        if (st != null) TaskOutcome.Success("已出发")
        else TaskOutcome.Failed(ch?.lastTravelError.orEmpty().ifEmpty { "出发失败" })
    }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中"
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
    // 领取/出发批次结束后重查状态
    LaunchedEffect(claimRun.progress?.active) {
        if (claimRun.progress?.active == false) reload()
    }
    LaunchedEffect(departRun.progress?.active) {
        if (departRun.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
                if (status?.arrived == true) {
                    Spacer(Modifier.height(WbTheme.dimens.sm))
                    ChTextButton(
                        text = if (accounts.size > 1) "全部账号领取旅行奖励" else "领取旅行奖励",
                        tone = ChTone.ACCENT,
                        enabled = !busy && !claimRun.busy,
                        bold = true,
                        onClick = { claimRun.start(accounts) },
                    )
                }
            }
        }
        item { AutomationTaskResults(claimRun, accounts) }
        item { AutomationTaskResults(departRun, accounts) }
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
                        enabled = !busy && !departRun.busy,
                        onClick = {
                            departLocationId = loc.id
                            departRun.start(listOf(acc))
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
private fun DumateAutomation(acc: Account?, accounts: List<Account>) {
    val ch = remember { ChannelRegistry.byId("dumate") as? DumateChannel }
    var tasks by remember { mutableStateOf<List<DumateChannel.ActivityTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val run = rememberAutomationTaskRun(
        "dumate", "activity.task", accounts, allowSavedRetry = true,
    ) { a ->
        val chImpl = ChannelRegistry.byId("dumate") as? DumateChannel
            ?: return@rememberAutomationTaskRun TaskOutcome.Failed("渠道不可用")
        val all = try { chImpl.fetchActivityTasks(a).orEmpty().filter { it.automatable } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            return@rememberAutomationTaskRun TaskOutcome.Failed(e.message ?: "读取任务失败")
        }
        if (all.isEmpty()) return@rememberAutomationTaskRun TaskOutcome.AlreadyDone("没有可自动完成的任务")
        var ok = 0
        var fail = 0
        var lastError = ""
        for (t in all) {
            try {
                val r = chImpl.completeTask(a, t)
                if (r?.verified == true) ok++ else {
                    fail++
                    lastError = r?.message.orEmpty()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail++
                lastError = e.message ?: "执行异常"
            }
        }
        if (fail == 0) TaskOutcome.Success("完成 " + ok + " 个任务")
        else TaskOutcome.Failed("完成 " + ok + " 个，失败 " + fail + " 个" +
            if (lastError.isNotEmpty()) " · " + lastError else "")
    }
    var selectedTask by remember { mutableStateOf<DumateChannel.ActivityTask?>(null) }
    val singleRun = rememberAutomationTaskRun("dumate", "activity.single", accounts) { a ->
        val task = selectedTask
            ?: return@rememberAutomationTaskRun TaskOutcome.Failed("没有选择任务")
        val r = try { ch?.completeTask(a, task) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { null }
        if (r?.verified == true) TaskOutcome.Success(r.message.ifEmpty { "已完成" })
        else TaskOutcome.Failed(r?.message.orEmpty().ifEmpty { "任务未确认完成" })
    }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中"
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
    LaunchedEffect(run.progress?.active) {
        if (run.progress?.active == false) reload()
    }
    LaunchedEffect(singleRun.progress?.active) {
        if (singleRun.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChTextButton(
                    text = if (accounts.size > 1) "全部账号自动完成" else "全部自动完成",
                    tone = ChTone.ACCENT,
                    enabled = !busy && !run.busy && tasks.any { it.automatable },
                    bold = true,
                    onClick = { run.start(accounts) },
                )
            }
        }
        item { AutomationTaskResults(run, accounts) }
        item { AutomationTaskResults(singleRun, accounts) }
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
                        enabled = !busy && !singleRun.busy,
                        onClick = {
                            selectedTask = t
                            singleRun.start(listOf(acc))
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
private fun RaccoonAutomation(acc: Account?, accounts: List<Account>) {
    val ch = remember { ChannelRegistry.byId("raccoon") as? RaccoonChannel }
    var tasks by remember { mutableStateOf<List<RaccoonChannel.LoginTask>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var claimPlatform by remember { mutableStateOf("desktop") }
    val run = rememberAutomationTaskRun("raccoon", "login.reward", accounts) { a ->
        checkinTaskOutcome(ch?.claimLoginReward(a, claimPlatform))
    }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中"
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
    LaunchedEffect(run.progress?.active) {
        if (run.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
            }
        }
        item { AutomationTaskResults(run, accounts) }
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
                            enabled = !busy && !run.busy,
                            bold = true,
                            onClick = {
                                claimPlatform = if (t.key.startsWith("mobile")) {
                                    "mobile"
                                } else {
                                    "desktop"
                                }
                                run.start(listOf(acc))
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
private fun XfyunAutomation(acc: Account?, accounts: List<Account>) {
    val ch = remember { ChannelRegistry.byId("xfyun") as? XfyunChannel }
    var tasks by remember { mutableStateOf<List<XfyunChannel.RewardTask>>(emptyList()) }
    var points by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var claimTaskKey by remember { mutableStateOf("") }
    val run = rememberAutomationTaskRun("xfyun", "reward.claim", accounts) { a ->
        checkinTaskOutcome(ch?.claimReward(a, claimTaskKey))
    }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中"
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
    LaunchedEffect(run.progress?.active) {
        if (run.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
            }
        }
        item { AutomationTaskResults(run, accounts) }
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
                            enabled = !busy && !run.busy,
                            bold = true,
                            onClick = {
                                claimTaskKey = t.key
                                run.start(listOf(acc))
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 书生·端砚新人额度：一次性领取，每个号只能领一次。
 */
@Composable
private fun InternAutomation(acc: Account?, accounts: List<Account>) {
    val ch = remember { ChannelRegistry.byId("intern") as? InternInkStoneChannel }
    var grant by remember { mutableStateOf<InternInkStoneChannel.FreeGrant?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val run = rememberAutomationTaskRun("intern", "free.grant", accounts) { a ->
        val (ok, text) = ch?.claimFreeGrant(a) ?: (false to "渠道未加载")
        if (ok) TaskOutcome.Success(text) else TaskOutcome.Failed(text)
    }

    suspend fun reload() {
        if (ch == null || acc == null) return
        busy = true
        message = "查询中"
        runCatching {
            val g = ch.freeGrantStatus(acc)
            grant = g
            message = when {
                // API Key 账号上游不给这两个接口，说清楚而不是报「失败」
                g == null && acc.extra.optString("cred_kind") == "api_key" ->
                    "API Key 账号查不到领取状态，换网页登录的号来看"
                g == null -> "上游没返回领取状态，稍后再试"
                g.received -> "已领取" + if (g.packageId.isNotEmpty()) "（${g.packageId}）" else ""
                else -> "有可领取的新人额度"
            }
        }.onFailure { message = "查询失败：" + (it.message ?: "网络异常") }
        busy = false
    }

    LaunchedEffect(acc) { reload() }
    LaunchedEffect(run.progress?.active) {
        if (run.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先网页登录")
        return
    }

    val apiKeyOnly = acc.extra.optString("cred_kind") == "api_key"

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium)
                if (apiKeyOnly) {
                    ChText(
                        text = "API Key 能对话，但平台只给网页登录的会话开余额与领取接口，" +
                            "同一个账号想知道剩多少墨点，加一个网页登录的号来看",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                }
            }
        }
        item { AutomationTaskResults(run, accounts) }
        if (!apiKeyOnly && grant?.claimable != false) {
            item {
                ChCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            ChText(text = "新人免费额度", weight = FontWeight.Medium)
                            ChText(
                                text = if (grant == null) "墨点礼包" else "一次性，每个号只能领一次",
                                style = WbTheme.type.caption,
                                color = WbTheme.colors.textSecondary,
                            )
                        }
                        ChTextButton(
                            text = "领取",
                            tone = ChTone.ACCENT,
                            enabled = !busy && !run.busy,
                            bold = true,
                            onClick = { run.start(listOf(acc)) },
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
private fun LoomyAutomation(acc: Account?, accounts: List<Account>) {
    val ch = remember { ChannelRegistry.byId("loomy") as? LoomyChannel }
    var redeemCode by remember { mutableStateOf("") }
    var inviteCode by remember { mutableStateOf("") }
    var taskKey by remember { mutableStateOf("") }
    val redeemRun = rememberAutomationTaskRun("loomy", "redeem", accounts) { a ->
        val r = ch?.redeemCode(a, redeemCode)
        when {
            r == null -> TaskOutcome.Failed("兑换失败")
            r.ok -> TaskOutcome.Success("兑换成功 +" + r.points +
                (if (r.balance > 0) "，余额 " + r.balance else ""))
            else -> TaskOutcome.Failed(r.message.ifEmpty { "兑换失败" })
        }
    }
    val bindRun = rememberAutomationTaskRun("loomy", "activation.bind", accounts) { a ->
        val r = ch?.activateWithCode(a, inviteCode)
        when {
            r == null -> TaskOutcome.Failed("绑定失败")
            r.ok -> TaskOutcome.Success(r.message.ifEmpty { "绑定成功" })
            else -> TaskOutcome.Failed(r.message.ifEmpty { "绑定失败" })
        }
    }
    val tasksRun = rememberAutomationTaskRun(
        "loomy", "tasks.complete", accounts, allowSavedRetry = true,
    ) { a ->
        val state = try { ch?.fetchTasks(a) } catch (e: Exception) { null }
            ?: return@rememberAutomationTaskRun TaskOutcome.Failed(
                ch?.lastTaskError.orEmpty().ifEmpty { "读取任务失败" })
        var ok = 0
        var fail = 0
        var already = 0
        var lastError = ""
        for ((key, entry) in state.done) {
            if (entry.second) continue
            val r = try { ch?.completeTask(a, key) } catch (e: Exception) { null }
            when (r) {
                is com.ribbon.gateway.channel.CheckinResult.Claimed -> ok++
                is com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> already++
                else -> {
                    fail++
                    lastError = when (r) {
                        is com.ribbon.gateway.channel.CheckinResult.Failed -> r.message
                        is com.ribbon.gateway.channel.CheckinResult.NotEligible -> r.reason
                        else -> "任务未完成"
                    }
                }
            }
        }
        when {
            fail > 0 -> TaskOutcome.Failed("完成 " + ok + " 个，失败 " + fail + " 个" +
                if (lastError.isNotEmpty()) " · " + lastError else "")
            ok > 0 -> TaskOutcome.Success("完成 " + ok + " 个任务")
            already > 0 -> TaskOutcome.AlreadyDone("这些任务此前已完成")
            else -> TaskOutcome.AlreadyDone("没有待完成的任务")
        }
    }
    val singleRun = rememberAutomationTaskRun("loomy", "task.single", accounts) { a ->
        checkinTaskOutcome(ch?.completeTask(a, taskKey))
    }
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
        message = "查询中"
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
    LaunchedEffect(redeemRun.progress?.active, bindRun.progress?.active,
        tasksRun.progress?.active, singleRun.progress?.active) {
        if (redeemRun.progress?.active == false || bindRun.progress?.active == false ||
            tasksRun.progress?.active == false || singleRun.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    val applied = activation?.optString("appliedInvitationCode").orEmpty()
    val activated = activation?.optBoolean("activated", false) == true

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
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
                    enabled = !busy && !redeemRun.busy,
                    bold = true,
                    onClick = {
                        val code = codeInput.trim().uppercase()
                        if (code.isEmpty()) {
                            message = "请先填写兑换码"
                        } else {
                            // code 只进执行闭包，不进结果消息
                            redeemCode = code
                            redeemRun.start(listOf(acc))
                        }
                    },
                )
            }
        }
        item { AutomationTaskResults(redeemRun, accounts) }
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
                        enabled = !busy && !bindRun.busy,
                        onClick = {
                            val code = inviteInput.trim().uppercase()
                            if (code.isEmpty()) {
                                message = "请先填写要绑定的邀请码"
                            } else {
                                // code 只进执行闭包，不进结果消息
                                inviteCode = code
                                bindRun.start(listOf(acc))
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
                        !loaded -> "正在读取新手任务"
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
                        enabled = !busy && !tasksRun.busy,
                        bold = true,
                        onClick = { tasksRun.start(accounts) },
                    )
                }
            }
        }
        items(tasks?.done?.entries?.toList().orEmpty()) { entry ->
            ChCard {                Row(verticalAlignment = Alignment.CenterVertically) {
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
                            enabled = !busy && !singleRun.busy,
                            onClick = {
                                taskKey = entry.key
                                singleRun.start(listOf(acc))
                            },
                        )
                    }
                }
            }
        }
        item { AutomationTaskResults(bindRun, accounts) }
        item { AutomationTaskResults(tasksRun, accounts) }
        item { AutomationTaskResults(singleRun, accounts) }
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
private fun AutoClawAutomation(channelId: String, acc: Account?, accounts: List<Account>) {
    val cn = remember { ChannelRegistry.byId("autoclaw-cn") as? AutoClawCNChannel }
    var tasks by remember {
        mutableStateOf<List<AutoClawCNChannel.TaskItem>>(emptyList())
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var claimTaskId by remember { mutableStateOf("") }
    val run = rememberAutomationTaskRun(channelId, "task.claim", accounts) { a ->
        checkinTaskOutcome(cn?.claimTask(a, claimTaskId))
    }

    suspend fun reload() {
        if (acc == null) return
        busy = true
        message = "查询中"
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
    LaunchedEffect(run.progress?.active) {
        if (run.progress?.active == false) reload()
    }

    if (acc == null) {
        EmptyBlock("该渠道没有账号，请先登录")
        return
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = WbTheme.dimens.md,
            top = WbTheme.dimens.md,
            end = WbTheme.dimens.md,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.sm),
    ) {
        item {
            ChCard {
                ChText(text = message, weight = FontWeight.Medium, maxLines = 2)
            }
        }
        item { AutomationTaskResults(run, accounts) }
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
                            enabled = !busy && !run.busy,
                            bold = true,
                            onClick = {
                                claimTaskId = t.id
                                run.start(listOf(acc))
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
