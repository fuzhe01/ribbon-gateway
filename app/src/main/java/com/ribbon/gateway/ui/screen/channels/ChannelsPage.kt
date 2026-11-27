package com.ribbon.gateway.ui.screen.channels

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.screen.settings.StLoginDialog
import com.ribbon.gateway.data.RoutingGroups
import androidx.compose.material3.Icon
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.WbTheme

class ChannelsPage(
    // 瞬时注入信号的读取器：控制台「余额未获取」弹窗点某账号时，MainActivity 把 uid 写进
    // 一个可观察状态，这里用 lambda 每帧读最新值（页面实例被 remember 只建一次，
    // 传 String 快照会过期，故传 provider）。只在信号非空时生效一次，之后 openAccount 内部主导。
    // 不是持久状态、不落盘；消费后立即回调 onAccountConsumed 清空上游那份，避免下次切页又自动打开。
    private val pendingAccountProvider: () -> String? = { null },
    private val onAccountConsumed: () -> Unit = {},
) : WbPage {

    override val title: String get() = "渠道"

    private var revision by mutableIntStateOf(0)

    private var visible by mutableStateOf(false)

    override fun onShow() {
        visible = true
        revision++
    }

    override fun onHide() {
        visible = false
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember { AccountStore.get(context) }

        var openChannel by remember { mutableStateOf<String?>(null) }
        var openAccount by remember { mutableStateOf<String?>(null) }
        var openRouting by remember { mutableStateOf(false) }
        var openAutomation by remember { mutableStateOf(false) }
        var openRaccoonTasks by remember { mutableStateOf(false) }
        var openLoomyRedeem by remember { mutableStateOf(false) }
        var openXfyunTasks by remember { mutableStateOf(false) }
        var openAutoClawTasks by remember { mutableStateOf(false) }
        var openRenewalLog by remember { mutableStateOf<String?>(null) }
        var automationPage by remember { mutableStateOf<AutomationPage?>(null) }
        val routingPage = remember { RoutingGroupsPage() }
        val rev = revision

        // 消费外部一次性注入信号：把 uid 写进内部权威 openAccount，然后立刻清空上游 pending。
        // key=provider 读到的当前 uid：信号从 null→uid 时触发一次；消费后上游置 null，
        // 本 Effect 以 null 重跑走 if 外，不会重复打开。同一 uid 再次注入也会重新触发。
        val pendingUid = pendingAccountProvider()
        LaunchedEffect(pendingUid) {
            if (!pendingUid.isNullOrEmpty()) {
                openAccount = pendingUid
                onAccountConsumed()
            }
        }

        BackHandler(
            enabled = openAccount != null || openChannel != null || openRouting || openAutomation ||
                openRaccoonTasks || openLoomyRedeem || openXfyunTasks ||
                openAutoClawTasks || openRenewalLog != null,
        ) {
            when {
                openAccount != null -> openAccount = null
                openRaccoonTasks -> {
                    openRaccoonTasks = false
                    revision++
                }
                openLoomyRedeem -> {
                    openLoomyRedeem = false
                    revision++
                }
                openXfyunTasks -> {
                    openXfyunTasks = false
                    revision++
                }
                openAutoClawTasks -> {
                    openAutoClawTasks = false
                    revision++
                }
                openRenewalLog != null -> {
                    openRenewalLog = null
                    revision++
                }
                openAutomation -> {
                    openAutomation = false
                    revision++
                }
                openChannel != null -> openChannel = null
                else -> {
                    openRouting = false
                    revision++
                }
            }
        }

        val pageStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()

        val pageKey = when {
            openAccount != null -> "account"
            openAutomation -> "automation"
            openRaccoonTasks -> "raccoon"
            openLoomyRedeem -> "loomy"
            openXfyunTasks -> "xfyun"
            openAutoClawTasks -> "autoclaw"
            openRenewalLog != null -> "renewal"
            openChannel != null -> "detail:" + openChannel
            openRouting -> "routing"
            else -> "list"
        }

        pageStates.SaveableStateProvider(pageKey) {
        when {
            openAccount != null -> AccountDetailScreen(
                store = store,
                uid = openAccount!!,
                revision = rev,
                onBack = { openAccount = null },
                onChanged = { revision++ },
            )

            openAutomation && automationPage != null -> automationPage!!.Content()

            openRaccoonTasks -> RaccoonLoginTasksPage(
                store = store,
                onBack = { openRaccoonTasks = false; revision++ },
            )

            openLoomyRedeem -> LoomyRedeemPage(
                store = store,
                onBack = { openLoomyRedeem = false; revision++ },
            )

            openXfyunTasks -> XfyunTasksPage(
                store = store,
                onBack = { openXfyunTasks = false; revision++ },
            )

            openAutoClawTasks -> AutoClawTasksPage(
                store = store,
                onBack = { openAutoClawTasks = false; revision++ },
            )

            openRenewalLog != null -> RenewalLogPage(
                channelId = openRenewalLog!!,
                onBack = {
                    openRenewalLog = null
                    revision++
                },
            ).Content()

            openChannel != null -> ChannelDetailScreen(
                store = store,
                channelId = openChannel!!,
                revision = rev,
                active = visible,
                onBack = { openChannel = null },
                onOpenAccount = { openAccount = it },
                onOpenAutomation = { id ->
                    automationPage = AutomationPage(
                        channelId = id,
                        onBack = {
                            openAutomation = false
                            revision++
                        },
                    )
                    openAutomation = true
                },
                onOpenLoginTasks = { openRaccoonTasks = true },
                onOpenLoomyRedeem = { openLoomyRedeem = true },
                onOpenXfyunTasks = { openXfyunTasks = true },
                onOpenAutoClawTasks = { openAutoClawTasks = true },
                onOpenRenewalLog = { openRenewalLog = it },
            )

            openRouting -> routingPage.Content()

            else -> ChannelListScreen(
                store = store,
                revision = rev,
                active = visible,
                onOpenChannel = { openChannel = it },
                onOpenRouting = { openRouting = true },
                onOpenRenewalLog = { openRenewalLog = it },
            )
        }
        }
    }
}


private const val CREDITS_UI_TIMEOUT_MS = 90_000L

@Composable
private fun RoutingGroupsEntry(onOpen: () -> Unit, revision: Int = 0) {
    val groups = remember(revision) { RoutingGroups.all() }
    val enabled = groups.count { it.enabled }
    WbCard(
        onClick = onOpen,
        contentPadding = WbTheme.dimens.md,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                ChText(
                    text = "路由组",
                    style = WbTheme.type.body,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = when {
                        groups.isEmpty() -> "还没有路由组 · 点这里创建"
                        enabled == groups.size -> groups.size.toString() + " 个组 · 全部启用"
                        else -> groups.size.toString() + " 个组 · " + enabled + " 个启用"
                    },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = WbTheme.colors.textTertiary,
                modifier = Modifier.size(WbTheme.dimens.iconList),
            )
        }
    }
}

@Composable
private fun ChannelListScreen(
    store: AccountStore,
    revision: Int,
    active: Boolean,
    onOpenChannel: (String) -> Unit,
    onOpenRouting: () -> Unit,
    onOpenRenewalLog: (String) -> Unit,
) {
    val context = LocalContext.current
    val now = rememberNow(active = active)
    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    var importResult by remember { mutableStateOf<String?>(null) }
    var importTitle by remember { mutableStateOf("导入完成") }
    var loginChannel by remember { mutableStateOf<Channel?>(null) }
    var orphanConfirm by remember { mutableStateOf(false) }

    val importLauncher = rememberImportLauncher(store) { r ->
        accounts = store.snapshot()
        importTitle = if (r.error != null) "导入失败" else "导入完成"
        importResult = if (r.error != null) {
            r.error
        } else {
            val chText = r.channels.entries.joinToString("\n") { e ->
                "  " + (ChannelRegistry.byId(e.key)?.displayName ?: e.key) + "：" + e.value + " 个"
            }
            "解析 " + r.total + " 个\n新增 " + r.added + " 个" +
                    (if (r.updated > 0) "\n更新凭据 " + r.updated + " 个" else "") +
                    (if (r.failed > 0) "\n解析失败 " + r.failed + " 条" else "") +
                    "\n\n渠道分布：\n" + chText
        }
    }

    var regionFilter by rememberSaveable { mutableIntStateOf(0) }
    val allChannels = remember { ChannelRegistry.all() }
    val channels = remember(regionFilter, allChannels.size) {
        allChannels.filter { ch ->
            when (regionFilter) {
                1 -> ch.region == Channel.Region.CN
                2 -> ch.region == Channel.Region.INTL
                else -> true
            }
        }
    }
    val totalAccounts = accounts.size
    // pool 传入是为了让「可用 N」与网关真实可达性同口径（isAvailable && isCredentialUsable），
    // 见 ChannelCards.channelStats 的注释。注意 remember 的 key 里要带 store：
    // 账号池状态变化（如续期隔离）时要重算，否则渠道卡数字不更新。
    val channelStats = remember(accounts, now, regionFilter, store) { channelStats(channels, accounts, now, store) }

    var exportPickOpen by remember { mutableStateOf(false) }
    var exportScope by remember { mutableIntStateOf(ExportScope.ALL) }
    val exportAllLauncher = rememberExportLauncher(
        store = store,
        provider = null,
        scope = { exportScope },
    ) { n ->
        importTitle = if (n < 0) "导出失败" else "导出完成"
        importResult = if (n > 0) {
            "已导出 " + n + " 个账号。\n\n" +
                "这个压缩包里的登录凭据是明文的，" +
                "任何拿到文件的人都能直接使用这些账号。\n\n" +
                "请只保存在自己信任的位置，用完及时删除，不要发给别人或传到公开网盘。"
        } else if (n < 0) {
            "文件没能写入。请检查存储权限、目标位置和剩余空间后重试。"
        } else {
            "没有符合条件可导出的账号。"
        }
    }

    val brokenChannels = remember(accounts, now) {
        channels.count { ch ->
            accounts.any {
                it.provider == ch.id && (it.riskActive(now) || isCredentialDead(it, now))
            }
        }
    }

    val orphanAccounts = remember(accounts) {
        accounts.filter { ChannelRegistry.byId(it.provider) == null }
    }

    val listState = androidx.compose.foundation.lazy.rememberLazyListState()

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = WbTheme.dimens.pageMargin),
        contentPadding = PaddingValues(bottom = WbTheme.dimens.navFloatSpace),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = "渠道",
                        style = WbTheme.type.title,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    ChTextButton(
                        text = "导入",
                        tone = ChTone.ACCENT,
                        onClick = {
                            importLauncher.launch(
                                arrayOf(
                                    "application/zip",
                                    "application/octet-stream",
                                    "application/json",
                                    "*/*",
                                )
                            )
                        },
                    )
                    if (totalAccounts > 0) {
                        ChTextButton(
                            text = "导出",
                            tone = ChTone.NEUTRAL,
                            onClick = { exportPickOpen = true },
                        )
                    }
                }
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = "共 " + channels.size + " 个渠道 · " +
                            if (totalAccounts > 0) {
                                totalAccounts.toString() + " 个账号"
                            } else {
                                "还没有账号（点进去登录或导入）"
                            },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                if (brokenChannels > 0) {
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = brokenChannels.toString() + " 个渠道有失效账号，需重新登录",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.bad,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.md))
                RoutingGroupsEntry(onOpen = onOpenRouting, revision = revision)
                Spacer(Modifier.height(WbTheme.dimens.md))
                RegionBar(selected = regionFilter, onSelect = { regionFilter = it })
                Spacer(Modifier.height(WbTheme.dimens.sm))
            }
        }

        items(count = channels.size, key = { channels[it].id }) { index ->
            val ch = channels[index]
            val stats = channelStats.getValue(ch.id)
            val renewalLog: (() -> Unit)? = if (stats.total > 0) {
                { onOpenRenewalLog(ch.id) }
            } else {
                null
            }
            ChannelCard(
                channel = ch,
                stats = stats,
                onOpen = { onOpenChannel(ch.id) },
                onLogin = if (ch.loginKind != Channel.LoginKind.NONE) {
                    { loginChannel = ch }
                } else {
                    null
                },
                onRenewalLog = renewalLog,
            )
        }

        if (orphanAccounts.isNotEmpty()) {
            item(key = "orphans") {
                ChCard {
                    ChText(
                        text = "有 " + orphanAccounts.size + " 个账号所属渠道已下线",
                        style = WbTheme.type.label,
                        weight = FontWeight.SemiBold,
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "这些渠道在本版本里已移除，账号保留但不会再续期、" +
                                "刷新额度或参与请求。删掉后列表更干净。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 4,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xs))
                    ChTextButton(
                        text = "查看并清理",
                        tone = ChTone.WARN,
                        onClick = { orphanConfirm = true },
                    )
                }
            }
        }

        item(key = "footer") {
            ChText(
                text = "账号包按渠道自动归档；导入不会覆盖已有账号的开关与优先级。",
                modifier = Modifier.padding(top = WbTheme.dimens.md),
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 3,
            )
        }
    }

    importResult?.let { msg ->
        ChDialog(
            title = importTitle,
            message = msg,
            confirmText = "知道了",
            discardText = null,
            onConfirm = { importResult = null },
            onDismiss = { importResult = null },
        )
    }

    if (exportPickOpen) {
        val countEnabled = accounts.count { it.enabled }
        ChDialog(
            title = "导出账号",
            message = "共 " + totalAccounts + " 个账号。选一个范围，点「选择目录并导出」。\n\n" +
                "导出包没有加密，里面的登录凭据是明文的。",
            confirmText = "选择目录并导出",
            discardText = null,
            onConfirm = {
                exportPickOpen = false
                val label = when (exportScope) {
                    ExportScope.ENABLED_ONLY -> "仅已启用"
                    else -> "全部"
                }
                exportAllLauncher.launch("AP无限聚合-" + label + "-" + totalAccounts + "个账号.zip")
            },
            onDismiss = { exportPickOpen = false },
            content = {
                ChSelectRow(
                    label = "全部账号（含停用）",
                    count = totalAccounts,
                    selected = exportScope == ExportScope.ALL,
                    onSelect = { exportScope = ExportScope.ALL },
                )
                ChSelectRow(
                    label = "仅已启用",
                    count = countEnabled,
                    selected = exportScope == ExportScope.ENABLED_ONLY,
                    onSelect = { exportScope = ExportScope.ENABLED_ONLY },
                )
            },
        )
    }

    if (orphanConfirm) {
        val names = orphanAccounts.joinToString("、") { it.provider + "/" + it.nickname }
        ChDialog(
            title = "清理已下线渠道的账号",
            message = "将删除 " + orphanAccounts.size + " 个账号：" + names +
                "\n\n它们的渠道实现已移除，删掉不影响其它账号。",
            confirmText = "删除这些账号",
            onConfirm = {
                orphanAccounts.forEach { store.remove(it.uid) }
                orphanConfirm = false
                accounts = store.snapshot()
            },
            onDismiss = { orphanConfirm = false },
        )
    }

    loginChannel?.let { ch ->
        StLoginDialog(
            channel = ch,
            onDismiss = { loginChannel = null },
            onDone = {
                loginChannel = null
                accounts = store.snapshot()
            },
        )
    }

}

@Composable
private fun ChannelDetailScreen(
    store: AccountStore,
    channelId: String,
    revision: Int,
    active: Boolean,
    onBack: () -> Unit,
    onOpenAccount: (String) -> Unit,
    onOpenAutomation: (String) -> Unit,
    onOpenLoginTasks: () -> Unit = {},
    onOpenLoomyRedeem: () -> Unit = {},
    onOpenXfyunTasks: () -> Unit = {},
    onOpenAutoClawTasks: () -> Unit = {},
    onOpenRenewalLog: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val now = rememberNow(active = active)
    val channel = remember(channelId) { ChannelRegistry.byId(channelId) }

    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    var sortMode by androidx.compose.runtime.saveable.rememberSaveable(channelId) { mutableStateOf(0) }
    var checkinLabel by remember(channelId) { mutableStateOf("签到") }
    var checkinBusy by remember(channelId) { mutableStateOf(false) }
    var creditsBusy by remember(channelId) { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<DetailDialog?>(null) }
    var loginChannel by remember { mutableStateOf<Channel?>(null) }

    val mine = accounts.filter { it.provider == channelId }
    val shown = remember(accounts, sortMode) { applySort(accounts, channelId, sortMode) }
    val callbackGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val checkinQueryGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val creditsQueryGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val manualCheckinGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val manualCreditsGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    androidx.compose.runtime.DisposableEffect(channelId) {
        onDispose { callbackGeneration.incrementAndGet() }
    }

    LaunchedEffect(channelId, revision) {
        val generation = checkinQueryGeneration.incrementAndGet()
        val pageGeneration = callbackGeneration.get()
        fun isCurrent() = callbackGeneration.get() == pageGeneration &&
            checkinQueryGeneration.get() == generation
        accounts = store.snapshot()
        store.fetchCheckinStatus(
            provider = channelId,
            onEach = { if (isCurrent()) accounts = store.snapshot() },
            onDone = {
                if (isCurrent()) {
                    accounts = store.snapshot()
                    checkinLabel = checkinButtonLabel(store, channelId)
                }
            },
        )
    }

    LaunchedEffect(channelId, revision, mine.size) {
        val generation = creditsQueryGeneration.incrementAndGet()
        val pageGeneration = callbackGeneration.get()
        fun isCurrent() = callbackGeneration.get() == pageGeneration &&
            creditsQueryGeneration.get() == generation
        val pending = store.snapshot().filter {
            it.provider == channelId && it.creditDetail == null &&
                    !it.creditFailed &&
                    ChannelRegistry.of(it)?.supportsCredits != false
        }
        pending.forEach { acc ->
            store.fetchCredits(acc, background = true) {
                if (isCurrent()) accounts = store.snapshot()
            }
        }
    }

    val exportLauncher = rememberExportLauncher(store, channelId) { n ->
        dialog = if (n > 0) {
            DetailDialog.Info(
                "导出完成",
                "已导出 " + n + " 个账号。\n\n" +
                    "这个压缩包里的登录凭据是明文的，" +
                    "任何拿到文件的人都能直接使用这些账号。\n\n" +
                    "请只保存在自己信任的位置，用完及时删除，不要发给别人或传到公开网盘。"
            )
        } else if (n < 0) {
            DetailDialog.Info("导出失败", "文件没能写入。请检查存储权限、目标位置和剩余空间后重试。")
        } else {
            DetailDialog.Info("导出完成", "没有可导出的账号")
        }
    }

    val importLauncher = rememberImportLauncher(store) { r ->
        accounts = store.snapshot()
        dialog = DetailDialog.Info(
            if (r.error != null) "导入失败" else "导入完成",
            r.error ?: (
                    "解析 " + r.total + " 个 · 新增 " + r.added + " 个" +
                            (if (r.updated > 0) " · 更新 " + r.updated + " 个" else "") +
                            (if (r.failed > 0) " · 失败 " + r.failed + " 条" else "")
                    ),
        )
    }

    val detailState = androidx.compose.foundation.lazy.rememberLazyListState()

    LazyColumn(
        state = detailState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Spacer(Modifier.height(ChSpace.topInset))
            DetailHeader(
                title = channel?.displayName ?: channelId,
                subtitle = (channel?.vendor ?: "") + " · " + mine.size + " 个账号",
                onBack = onBack,
                onImport = {
                    importLauncher.launch(
                        arrayOf(
                            "application/zip",
                            "application/octet-stream",
                            "application/json",
                            "*/*",
                        )
                    )
                },
                onExport = {
                    if (mine.isEmpty()) {
                        chToast(context, "该渠道没有账号可导出")
                    } else {
                        val chName = ChannelRegistry.byId(channelId)?.displayName ?: channelId
                        exportLauncher.launch(
                            "WorkBuddy-" + chName + "-" + mine.size + "个账号.zip"
                        )
                    }
                },
            )
            val brokenCount = remember(mine, now) {
                mine.count { isCredentialDead(it, now) }
            }
            if (brokenCount > 0) {
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChText(
                    text = if (brokenCount == mine.size) {
                        "全部 " + mine.size + " 个账号已失效，请重新登录"
                    } else {
                        brokenCount.toString() + " 个账号已失效，需重新登录"
                    },
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.bad,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        item(key = "actions") {
            DetailActionBar(
                showCheckin = checkinEntryVisible(channel, accounts),
                checkinLabel = checkinLabel,
                sortLabel = sortLabel(sortMode),
                sortActive = sortMode != 0,
                showLogin = channel != null && channel.loginKind != Channel.LoginKind.NONE,
                // 判据与列表页卡片一致（ChannelCards 的 ChannelCard：有账号 且 渠道支持续期）。
                // 只判 mine.isNotEmpty() 会让 7 个 supported=false 的渠道
                // （loomy/meoo/openai_compat/qianwenoffice/raccoon/zcode 等）也显示
                // 「续期设置」，点进去是一句「此渠道不支持续期」——入口通向死页面。
                showRenewalLog = mine.isNotEmpty() && channel?.supportsRefresh == true,
                allDisabled = mine.isNotEmpty() && mine.none { it.enabled },
                refreshBusy = creditsBusy,
                checkinBusy = checkinBusy,
                onRefresh = {
                    if (creditsBusy) return@DetailActionBar
                    val generation = manualCreditsGeneration.incrementAndGet()
                    val pageGeneration = callbackGeneration.get()
                    fun isCurrent() = callbackGeneration.get() == pageGeneration &&
                        manualCreditsGeneration.get() == generation
                    val started = runCatching {
                        refreshCredits(context, store, mine, onChanged = {
                            if (isCurrent()) accounts = store.snapshot()
                        }, onDone = {
                            if (isCurrent()) creditsBusy = false
                        })
                    }.getOrElse {
                        chToast(context, chErrorText(it, "刷新没开始"))
                        false
                    }
                    if (started) {
                        creditsBusy = true
                        val g = generation
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (callbackGeneration.get() == pageGeneration &&
                                manualCreditsGeneration.get() == g && creditsBusy) {
                                creditsBusy = false
                                chToast(context, "刷新超时，已解除等待；可再点一次重试")
                            }
                        }, CREDITS_UI_TIMEOUT_MS)
                    }
                },
                onCheckin = {
                    if (checkinBusy) return@DetailActionBar
                    val generation = manualCheckinGeneration.incrementAndGet()
                    val pageGeneration = callbackGeneration.get()
                    fun isCurrent() = callbackGeneration.get() == pageGeneration &&
                        manualCheckinGeneration.get() == generation
                    val result = runCatching {
                        startCheckin(
                        context = context,
                        store = store,
                        channelId = channelId,
                        mine = mine,
                        isCurrent = ::isCurrent,
                        onProgress = { done, total ->
                            if (isCurrent()) checkinLabel = done.toString() + "/" + total
                        },
                        onLabelChange = { label ->
                            if (isCurrent()) {
                                checkinLabel = label
                                checkinBusy = false
                            }
                        },
                        onAccountsChanged = { if (isCurrent()) accounts = store.snapshot() },
                        )
                    }.getOrElse {
                        chToast(context, chErrorText(it, "签到没开始"))
                        false
                    }
                    if (result) checkinBusy = true
                },
                onLogin = { channel?.let { loginChannel = it } },
                onSort = { sortMode = (sortMode + 1) % 5 },
                onRenewalLog = { onOpenRenewalLog(channelId) },
                onToggleAll = {
                    val allDisabled = mine.isNotEmpty() && mine.none { it.enabled }
                    val n = mine.size
                    if (n == 0) {
                        chToast(context, "该渠道没有账号")
                    } else {
                        dialog = DetailDialog.Confirm(
                            title = if (!allDisabled) {
                                "全部停用 " + n + " 个账号"
                            } else {
                                "全部启用 " + n + " 个账号"
                            },
                            message = if (!allDisabled) {
                                "停用后这些账号不再参与选号，该渠道将没有可用账号。可以随时再启用。"
                            } else {
                                "启用后这些账号会立刻参与选号。"
                            },
                            onConfirm = {
                                store.setProviderEnabled(channelId, allDisabled)
                                accounts = store.snapshot()
                            },
                        )
                    }
                },
            )
        }

        // 活动任务入口的准入。
        //
        // 主路径看能力标记 supportsActivityAutomation：buddy 在 CodeBuddyClient:31 声明为
        // region == CN、dumate 在 DumateClient:107 声明为 true，它们靠标记进来。
        //
        // 以下四条 id 字面量**必须保留**，删了它们的入口直接消失。
        // 它们的共同成因：supportsActivityAutomation 为 false，标记指不到它们。
        //   · raccoon —— RaccoonClient 没有 override，走 Channel.kt 默认值 false。
        //     注意「grep 不到」不等于「标记为 true」：默认值是 false，未声明就是 false。
        //   · autoclaw —— AutoClawClient:44 显式声明 false。
        //   · loomy / xfyun —— 2026-11-25 起这两个标记也从 true 改成 false 了
        //     （原先它们靠标记进来，后来发现 AutoTaskRunner.execute 只认 buddy/dumate，
        //     标记为真只会让 tick 静默 continue、不产日志，故改假）。
        //
        // **演变记录**：task-62 曾删掉 loomy / xfyun 这两条 —— 当时它们的标记是 true，
        // 字面量确实冗余。本轮标记改 false 后，字面量从「冗余」转为「必需」，
        // 与 raccoon / autoclaw 的成因完全一致，所以补回来。
        // 以后若要再删，先确认该渠道的 supportsActivityAutomation 真为 true。
        //
        // 这四条各有专用任务页，下面 when 里也有对应分支把它们导向专用页。
        if (channelId == "raccoon" || channel?.supportsActivityAutomation == true ||
            channelId == "autoclaw" || channelId == "loomy" || channelId == "xfyun") {
            item(key = "activity-tasks-entry") {
                ChCard(onClick = {
                    when (channelId) {
                        "raccoon" -> onOpenLoginTasks()
                        "loomy" -> onOpenLoomyRedeem()
                        "xfyun" -> onOpenXfyunTasks()
                        "autoclaw" -> onOpenAutoClawTasks()
                        else -> onOpenAutomation(channelId)
                    }
                }) {
                    ChRow(
                        title = when (channelId) {
                            "raccoon" -> "登录任务"
                            "loomy" -> "积分与邀请"
                            "xfyun" -> "一次性奖励"
                            "autoclaw" -> "一次性任务"
                            else -> "活动任务"
                        },
                        subtitle = when (channelId) {
                            "raccoon" -> "桌面端、移动端一次性登录奖励"
                            "loomy" -> "兑换码充值、邀请码绑定与新手任务"
                            "xfyun" -> "客户端下载奖励，每个号只能领一次"
                            "autoclaw" -> "下载客户端、新手任务等，每个号只能领一次"
                            // 只列 buddy：buddy_intl 的 supportsActivityAutomation 是 false
                            // （CodeBuddyClient.kt:31 为 region == CN，国际版是 INTL），
                            // 它进不到上面这个 if 块，写 "buddy_intl" 是永远走不到的死分支。
                            // 国际版目前只接通了每日签到（见 AutomationPage 里的同款说明），
                            // 所以这里也不该出现「成长任务、伙伴旅行与抽奖」。
                            "buddy" -> "签到、成长任务、伙伴旅行与抽奖"
                            else -> "签到、成长计划任务与抽奖"
                        },
                        trailing = { ChChevron() },
                    )
                }
            }
        }

        if (shown.isEmpty()) {
            item(key = "empty") {
                EmptyBlock(
                    text = when {
                        mine.isEmpty() ->
                            "这个渠道还没有账号\n\n点右上角「导入」添加，或点「登录」"
                        sortMode == 4 ->
                            "这个渠道的额度都确认为 0\n\n点「刷新」重新查询，或再点排序切回全部"
                        else -> "没有账号"
                    }
                )
            }
        } else {
            items(count = shown.size, key = { shown[it].uid }) { index ->
                val acc = shown[index]
                AccountCard(
                        acc = acc,
                        now = now,
                        onOpen = { onOpenAccount(acc.uid) },
                        onToggle = { checked ->
                            acc.enabled = checked
                            store.save()
                            accounts = store.snapshot()
                        },
                        onUnblock = {
                            if (isCredentialDead(acc, now) && acc.lastErrorMsg.contains("401", true) &&
                                acc.refreshToken.isEmpty()
                            ) {
                                dialog = DetailDialog.Info(
                                    "这个号需要重新登录一次",
                                    "上游已经不再接受这个号原来的登录状态，而且它没有" +
                                            "自动续期，在这里点解除标记也恢复不了。\n\n" +
                                            "建议：删掉这个号，再重新登录一次。",
                                )
                            } else {
                                store.unblockOne(acc)
                                accounts = store.snapshot()
                                dialog = DetailDialog.Info(
                                    "解除标记",
                                    "已解除「" + acc.nickname + "」的全部标记",
                                )
                            }
                        },
                        onDelete = {
                            dialog = DetailDialog.Confirm(
                                title = "删除账号",
                                message = "确定删除「" + acc.nickname + "」？",
                                onConfirm = {
                                    store.remove(acc.uid)
                                    accounts = store.snapshot()
                                },
                            )
                        },
                        onReasonClick = { reason ->
                            dialog = DetailDialog.Info("失败原因", reason)
                        },
                        pendingCredit = acc.creditDetail == null && !acc.creditFailed &&
                            ChannelRegistry.of(acc)?.supportsCredits != false,
                )
            }
        }
    }

    dialog?.let { d ->
        when (d) {
            is DetailDialog.Info -> ChDialog(
                title = d.title,
                message = d.message,
                confirmText = "知道了",
                discardText = null,
                onConfirm = { dialog = null },
                onDismiss = { dialog = null },
            )
            is DetailDialog.Confirm -> ChDialog(
                title = d.title,
                message = d.message,
                confirmText = "确定",
                onConfirm = {
                    d.onConfirm()
                    dialog = null
                },
                onDismiss = { dialog = null },
            )
        }
    }

    loginChannel?.let { ch ->
        StLoginDialog(
            channel = ch,
            onDismiss = { loginChannel = null },
            onDone = {
                loginChannel = null
                accounts = store.snapshot()
            },
        )
    }
}

private sealed class DetailDialog {
    data class Info(val title: String, val message: String) : DetailDialog()
    data class Confirm(
        val title: String,
        val message: String,
        val onConfirm: () -> Unit,
    ) : DetailDialog()
}

@Composable
private fun DetailHeader(
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = WbTheme.dimens.md, bottom = WbTheme.dimens.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChIconButton(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = "返回",
            onClick = onBack,
        )
        Column(Modifier.weight(1f)) {
            ChText(
                text = title,
                style = WbTheme.type.heading,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            if (subtitle.isNotEmpty()) {
                ChText(
                    text = subtitle,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
            }
        }
        ChTextButton(text = "导出", onClick = onExport)
        ChTextButton(text = "导入", tone = ChTone.ACCENT, onClick = onImport, bold = true)
    }
}

@Composable
private fun DetailActionBar(
    showCheckin: Boolean,
    checkinLabel: String,
    sortLabel: String,
    sortActive: Boolean,
    showLogin: Boolean,
    showRenewalLog: Boolean,
    allDisabled: Boolean,
    refreshBusy: Boolean,
    checkinBusy: Boolean,
    onRefresh: () -> Unit,
    onCheckin: () -> Unit,
    onLogin: () -> Unit,
    onSort: () -> Unit,
    onRenewalLog: () -> Unit,
    onToggleAll: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChTextButton(
            text = if (refreshBusy) "刷新中…" else "刷新",
            tone = ChTone.ACCENT,
            enabled = !refreshBusy,
            onClick = onRefresh,
            bold = true,
        )
        if (showCheckin) {
            ChTextButton(text = checkinLabel, enabled = !checkinBusy, onClick = onCheckin)
        }
        if (showLogin) {
            ChTextButton(text = "登录", onClick = onLogin)
        }
        ChTextButton(
            text = sortLabel,
            onClick = onSort,
            tone = if (sortActive) ChTone.ACCENT else ChTone.NEUTRAL,
        )
        // 这两个参数自 task-15 删 showAutomation 起就没被读过，是摆设参数：
        // 调用点一直在传，函数体一次没读。补渲染而不是删参数——
        // 调用点传的「有账号才显示续期入口」表达的是真实设计意图，
        // 且列表页卡片上的同名按钮是活的（ChannelCards 的 ChannelCard）。
        if (showRenewalLog) {
            ChTextButton(text = "续期设置", onClick = onRenewalLog)
        }
        ChTextButton(
            text = if (allDisabled) "全部启用" else "全部停用",
            onClick = onToggleAll,
            tone = if (allDisabled) ChTone.ACCENT else ChTone.NEUTRAL,
        )
    }
}

@Composable
private fun EmptyBlock(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xl),
        contentAlignment = Alignment.Center,
    ) {
        ChText(
            text = text,
            style = WbTheme.type.label,
            color = WbTheme.colors.textSecondary,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun refreshCredits(
    context: android.content.Context,
    store: AccountStore,
    mine: List<Account>,
    onChanged: () -> Unit,
    onDone: () -> Unit,
): Boolean {
    val targets = mine.filter { ChannelRegistry.of(it)?.supportsCredits != false }
    if (mine.isEmpty()) {
        chToast(context, "该渠道没有账号")
        onDone()
        return false
    }
    if (targets.isEmpty()) {
        chToast(context, "该渠道不提供积分信息")
        onDone()
        return false
    }
    chToast(context, "正在刷新 " + targets.size + " 个账号积分…")
    var anyStarted = false
    val remain = java.util.concurrent.atomic.AtomicInteger(targets.size)
    val ok = java.util.concurrent.atomic.AtomicInteger(0)
    val bad = java.util.concurrent.atomic.AtomicInteger(0)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        val msg = when {
            bad.get() == 0 -> "积分已刷新（" + ok.get() + " 个）"
            ok.get() == 0 -> "积分刷新失败：" + bad.get() + " 个账号都没查到，原因见卡片"
            else -> "积分已刷新 " + ok.get() + " 个，失败 " + bad.get() + " 个"
        }
        chToast(context, msg)
        onDone()
    }
    targets.forEach { a ->
        val started = runCatching {
            store.refreshCredits(a) { info ->
                onChanged()
                if (info != null) ok.incrementAndGet() else bad.incrementAndGet()
                if (remain.decrementAndGet() <= 0) finish()
            }
        }.isSuccess
        if (started) anyStarted = true
        if (!started && remain.decrementAndGet() <= 0) finish()
    }
    return anyStarted
}

private fun startCheckin(
    context: android.content.Context,
    store: AccountStore,
    channelId: String,
    mine: List<Account>,
    isCurrent: () -> Boolean,
    onProgress: (Int, Int) -> Unit,
    onLabelChange: (String) -> Unit,
    onAccountsChanged: () -> Unit,
): Boolean {
    val enabledOnes = mine.filter { it.enabled }
    if (enabledOnes.isEmpty()) {
        chToast(context, "该渠道没有可用账号")
        return false
    }
    val known = enabledOnes.mapNotNull { it.checkinInfo }
    val pending = known.count { !it.todayCheckedIn && it.active }
    if (known.isNotEmpty() && pending == 0) {
        chToast(
            context,
            "今天都已经签过了（" + known.count { it.todayCheckedIn } + " 个账号），明天再来",
        )
        return false
    }
    onLabelChange("签到中…")
    store.checkinAll(
        provider = channelId,
        onProgress = { done, total -> onProgress(done, total) },
        onDone = { s ->
            if (!isCurrent()) return@checkinAll
            onAccountsChanged()
            store.fetchCheckinStatus(
                provider = channelId,
                minAgeMs = 0L,
                onEach = { if (isCurrent()) onAccountsChanged() },
                onDone = {
                    if (isCurrent()) {
                        onAccountsChanged()
                        onLabelChange(checkinButtonLabel(store, channelId))
                    }
                },
            )
            if (s.claimed > 0) {
                store.fetchAllCredits(onProgress = { _, _ -> }) {
                    if (isCurrent()) onAccountsChanged()
                }
            }
            chToast(context, checkinSummaryText(s, store.lastCheckinReasons, channelId))
        },
    )
    return true
}

internal fun sortLabel(mode: Int): String = when (mode) {
    1 -> "积分↓"
    2 -> "积分↑"
    3 -> "状态"
    4 -> "只看有额度"
    else -> "排序"
}

internal fun applySort(accounts: List<Account>, provider: String, mode: Int): List<Account> {
    var mine = accounts.filter { it.provider == provider }
    if (mode == 4) mine = mine.filter { it.credits != 0.0 }
    return when (mode) {
        1 -> mine.sortedByDescending { creditsSortKey(it) }
        2 -> {
            val (hasQuota, noQuota) = mine.partition { it.credits > 0 }
            hasQuota.sortedBy { it.credits } + noQuota.sortedByDescending { it.priority }
        }
        3 -> mine.sortedBy {
            when {
                it.riskActive(System.currentTimeMillis()) ||
                    isCredentialDead(it, System.currentTimeMillis()) -> 0
                System.currentTimeMillis() < it.rateLimitedUntilMs -> 1
                it.enabled -> 2
                else -> 3
            }
        }
        else -> mine
    }
}

internal fun creditsSortKey(a: Account): Double = when {
    a.credits > 0 -> a.credits
    a.credits == 0.0 -> -1.0
    else -> -0.5
}

internal fun checkinButtonLabel(store: AccountStore, provider: String): String {
    val now = System.currentTimeMillis()
    val mine = store.snapshot().filter {
        it.provider == provider && it.enabled && !isCredentialDead(it, now)
    }
    val known = mine.mapNotNull { it.checkinInfo }
    if (known.isEmpty()) return "签到"
    val pending = known.count { !it.todayCheckedIn && it.active }
    val done = known.count { it.todayCheckedIn }
    return when {
        pending > 0 -> "签到"
        done > 0 -> "已签"
        else -> "签到"
    }
}

/**
 * 顶部签到入口是否出现。
 *
 * 活动制渠道（[Channel.checkinActivityScoped]）的签到由上游以「活动」形式
 * 按账号灰度下发：没有下发到活动的账号本身就无可签之物。当该渠道当前
 * 没有任何账号拿到进行中的活动时，整个入口都该隐藏，而不是留一个按下
 * 只会提示「没有可参与的活动」的空按钮，也不该在卡片上写「无签到活动」。
 */
internal fun checkinEntryVisible(channel: Channel?, accounts: List<Account>): Boolean {
    if (channel?.supportsCheckin != true) return false
    if (channel.autoDailyGrant) return false
    if (!channel.checkinActivityScoped) return true
    val now = System.currentTimeMillis()
    return accounts.any {
        it.provider == channel.id && it.enabled && !isCredentialDead(it, now) &&
            (it.checkinInfo?.active == true || it.checkinInfo?.todayCheckedIn == true)
    }
}

internal fun checkinSummaryText(
    s: AccountStore.CheckinSummary,
    reasons: List<String>,
    provider: String = "",
): String {
    if (provider == "raccoon") {
        return when {
            s.claimed > 0 -> "每日网页登录成功 " + s.claimed + " 个，共得 " +
                chNumExact(s.gainedCredits) + " 积分"
            s.already > 0 && s.failed == 0 -> "今日每日积分均已发放，无需重复领取"
            s.failed > 0 -> "每日网页登录失败 " + s.failed + " 个"
            else -> "今日没有新发放的每日积分"
        }
    }
    val suffix = if (reasons.isEmpty()) "" else "（" + reasons.take(2).joinToString("；") + "）"
    return when {
        s.claimed == 0 && s.failed == 0 && s.already > 0 ->
            "今天都已经签过了（" + s.already + " 个账号），明天再来"
        s.claimed == 0 && s.failed == 0 && s.inactive > 0 ->
            "该渠道当前没有可参与的签到活动（" + s.inactive + " 个账号）"
        s.claimed > 0 && s.failed == 0 ->
            "签到成功 " + s.claimed + " 个" +
                    if (s.gainedCredits > 0) {
                        "，共得 " + chNumExact(s.gainedCredits) + " 积分"
                    } else {
                        ""
                    }
        s.claimed == 0 && s.already == 0 && s.failed > 0 ->
            "签到失败 " + s.failed + " 个" + suffix
        else -> "签到：成功 " + s.claimed +
                (if (s.already > 0) " · 已签 " + s.already else "") +
                (if (s.failed > 0) " · 失败 " + s.failed else "") +
                suffix
    }
}

@Composable
internal fun ChSelectRow(
    label: String,
    count: Int,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = WbTheme.dimens.touchMin)
            .clip(RoundedCornerShape(WbTheme.radius.input))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onSelect,
            )
            .padding(vertical = WbTheme.dimens.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChText(
            text = label,
            style = WbTheme.type.body,
            color = if (selected) WbTheme.colors.accent else WbTheme.colors.textPrimary,
            maxLines = 1,
            modifier = Modifier.weight(1f),
        )
        ChText(
            text = count.toString(),
            style = WbTheme.type.caption,
            color = if (selected) WbTheme.colors.accent else WbTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}

@Composable
private fun RegionBar(selected: Int, onSelect: (Int) -> Unit) {
    // 只有三档：API Key 渠道已整体移除（2026-11-27 用户要求），
    // 它的专属筛选档一并删掉，否则会留下一个永远空白的分类。
    val items = listOf("全部" to 0, "国内" to 1, "国际" to 2)
    com.ribbon.gateway.ui.compose.LiquidSegmentedBar(
        labels = items.map { it.first },
        selectedIndex = items.indexOfFirst { it.second == selected }.coerceAtLeast(0),
        onSelect = { idx -> items.getOrNull(idx)?.let { onSelect(it.second) } },
    )
}
