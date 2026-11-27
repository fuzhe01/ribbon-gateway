package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.AutoTaskPrefs
import com.ribbon.gateway.data.KeepAlivePrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.RefreshCapability

@Stable
class RenewalLogPage(
    val channelId: String,
    private val onBack: () -> Unit,
) : WbPage {

    override val title: String
        get() = "续期设置 · " + (ChannelRegistry.byId(channelId)?.displayName ?: channelId)

    @Composable
    override fun Content() = RenewalLogScreen(channelId, onBack)
}

private fun jwtIatMs(token: String): Long {
    if (token.isEmpty()) return 0L
    return try {
        val parts = token.split(".")
        if (parts.size < 2) return 0L
        val p = parts[1]
        val padded = p + "=".repeat((4 - p.length % 4) % 4)
        val json = String(android.util.Base64.decode(padded,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP))
        val sec = org.json.JSONObject(json).optLong("iat", 0L)
        if (sec > 0) sec * 1000 else 0L
    } catch (e: Exception) { 0L }
}

private fun lifespanSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
): String {
    val spans = list.mapNotNull { a ->
        val exp = a.expiresAtMs
        if (exp <= 0) return@mapNotNull null
        val issued = a.issuedAtMs.takeIf { it > 0 && it < exp }
            ?: jwtIatMs(a.accessToken).takeIf { it > 0 && it < exp }
        if (issued == null) null else (exp - issued).takeIf { it > 0L }
    }
    if (spans.isEmpty()) return "凭据寿命：" + list.size + " 个号 · 上游不告知"
    fun f(ms: Long): String {
        val min = ms / 60_000L
        return when {
            min < 60 -> "$min 分钟"
            min % 60L == 0L && min < 1440 -> "${min / 60} 小时"
            min < 1440 -> "${min / 60} 小时 ${min % 60} 分"
            min % 1440L == 0L -> "${min / 1440} 天"
            else -> "${min / 1440} 天 ${(min % 1440) / 60} 小时"
        }
    }
    val lo = spans.min()
    val hi = spans.max()
    val head = "凭据寿命：" + list.size + " 个号 · "
    return if (lo == hi) head + f(lo) else head + f(lo) + " 到 " + f(hi)
}

private fun earliestSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    fmtLeft: (Long?) -> String,
    fmtAbs: (Long?) -> String,
): String {
    val soon = list.mapNotNull { a -> a.expiresAtMs.takeIf { it > 0 } }.minOrNull()
        ?: return "最早到期：未记录"
    return "最早到期：" + fmtLeft(soon) + " · " + fmtAbs(soon)
}

/**
 * 续期票（refresh token）到期。与 access 到期是两回事：access 过期还能用 rt 换新票，
 * rt 过期就再也换不出来，只能重新登录——所以这条比 access 到期更要命，必须显式显示。
 * 取该渠道 refreshExpiresAtMs>0 的最早一个；全 0 如实说上游不告知，不拿 access 顶替。
 */
private fun refreshTicketSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    fmtLeft: (Long?) -> String,
    fmtAbs: (Long?) -> String,
): String {
    val soon = list.mapNotNull { a -> a.refreshExpiresAtMs.takeIf { it > 0 } }.minOrNull()
        ?: return "续期票到期：上游不告知"
    if (soon <= now) return "续期票到期：已过期，需重新登录 · " + fmtAbs(soon)
    return "续期票到期：" + fmtLeft(soon) + " · " + fmtAbs(soon)
}

private fun nextRenewSummary(
    list: List<com.ribbon.gateway.store.Account>,
    now: Long,
    policy: com.ribbon.gateway.channel.RefreshCapability,
    lastBatch: com.ribbon.gateway.data.RenewBatch,
    wakeOn: Boolean,
): String {
    if (list.isEmpty()) return "下次续期：无账号"
    // 最近一次续期失败过时，不许再说「等下一轮」——那是替上游打包票，
    // 而事实是上一轮已经失败（AGENTS.md 第十节「状态文案必须区分正常与失败」）。
    // 失败态由调用方从续期日志**最近一批**算出，这里不自己猜。
    //
    // 为什么带计数而不是只说「未成功」：二元判定信息量不够。「3 个号 2 个失败」
    // 和「3 个号全失败」对用户的意义完全不同 —— 前者的另外 1 个还能用、等下一轮就行，
    // 后者整渠道没号能用、必须重新登录。二元只说得出「失败过」，用户分不出该做什么。
    //
    // 字数：最长那条「下次续期：上次 3 个号里 2 个未成功，到点会再试」= 24 全角字符，
    // 比原来的 31 字更短，不新增截断风险（该行 ChText 默认 maxLines=1 + Ellipsis）。
    if (lastBatch.anyFailed) {
        // 单号渠道不说「1 个号全部未成功」，那是把多号句式硬套到单个号上，读着别扭。
        if (lastBatch.total <= 1) return "下次续期：上次续期未成功，需重新登录"
        return if (lastBatch.allFailed) {
            "下次续期：上次 " + lastBatch.total + " 个号全部未成功，需重新登录"
        } else {
            "下次续期：上次 " + lastBatch.total + " 个号里 " + lastBatch.failed +
                " 个未成功，到点会再试"
        }
    }
    if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
        // FIXED 有两条路径，时机不同，摘要必须按 wake 开关的真实状态给时刻：
        // - wake 开（channelWakeRenewOn+isChannelReviveOn）：refreshWakeRenewChannels
        //   判据 exp-now <= fixedGraceMs(life)，即「到期前按寿命一成提前续」。
        // - wake 关：wake 路径被筛掉不跑，只剩 refreshExpiringSoon 的 now>=exp，
        //   即「到期那一刻才续」。此时若仍显示提前量，时刻是假的（AGENTS 第十节）。
        // life 求法与 ROLLING 分支同源：issuedAtMs → jwtIatMs → policy.lifespanMs。
        val at = list.mapNotNull { a ->
            val exp = a.expiresAtMs
            if (exp <= 0) return@mapNotNull null
            if (!wakeOn) return@mapNotNull exp
            val issued = a.issuedAtMs.takeIf { it > 0 && it < exp }
                ?: jwtIatMs(a.accessToken).takeIf { it > 0 && it < exp }
            val life = if (issued != null) exp - issued else policy.lifespanMs
            exp - com.ribbon.gateway.channel.Channel.fixedGraceMs(life)
        }.filter { it > now }.sorted()
        if (at.isEmpty()) return "下次续期：全部已到续期点，等下一轮定时续期"
        val inMin = (at.first() - now) / 60_000L
        val rest = at.size - 1
        // wake 开时提示两条路径都会续；wake 关时如实说到期才续，不提前提前量。
        val tail = if (wakeOn) " · 闹钟提前续，到点定时器还会再试" else " · 到期时定时器续"
        val head = if (rest <= 0) "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后"
        else "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后，另有 " + rest + " 个随后"
        return head + tail
    }
    val percent = policy.renewAtPercent.coerceIn(1, 99)
    val due = list.mapNotNull { a ->
        val exp = a.expiresAtMs
        if (exp <= 0) return@mapNotNull null
        val issued = a.issuedAtMs.takeIf { it > 0 && it < exp }
            ?: jwtIatMs(a.accessToken).takeIf { it > 0 && it < exp }
        val base: Long
        val life: Long
        if (issued != null) {
            base = issued
            life = exp - issued
        } else if (policy.lifespanMs > 0) {
            base = exp - policy.lifespanMs
            life = policy.lifespanMs
        } else {
            return@mapNotNull null
        }
        if (life <= 0) return@mapNotNull null
        val accessAt = base + life * percent / 100
        // rt 临期是第三条触发（AccountStore:1629，仅 ROLLING）：refreshExpiresAtMs 在
        // now+24h 内时 soon 路径立即续，实际时机早于 access 基准。取两者更早，
        // 否则摘要显示的时刻晚于真实续期（同屏数字算不通）。rtSoon=now+24h 与上游同源。
        val rtExp = a.refreshExpiresAtMs
        if (rtExp > 0 && rtExp <= now + 24 * 60 * 60_000L) {
            minOf(accessAt, rtExp)
        } else accessAt
    }.filter { it > now }.sorted()
    // 同上：读不到失败信号时只做中性描述，不替上游打包票。
    if (due.isEmpty()) return "下次续期：全部已到续期点，等下一轮定时续期"
    val inMin = (due.first() - now) / 60_000L
    val rest = due.size - 1
    return if (rest <= 0) "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后"
    else "下次续期：最近一个号约 " + fmtSpan(inMin) + " 后，另有 " + rest + " 个随后"
}

private fun fmtSpan(minutes: Long): String = when {
    minutes < 60L -> minutes.toString() + " 分钟"
    minutes % 60L == 0L -> (minutes / 60).toString() + " 小时"
    else -> (minutes / 60).toString() + " 小时 " + (minutes % 60) + " 分"
}

/**
 * 最近一次续期是否失败。
 *
 * 数据来源是续期日志本身（AutoTaskPrefs.renewLog，新条目在最前，格式「MM-dd HH:mm  内容」），
 * 由 AccountStore 三条续期路径写入「续期成功」或「续期未成功（原因）」。
 *
 * **看整批，不看第一条**：一批 N 个号写 N 行，首行只是这批第一个号。
 * 旧注释写「只看第一条：它是最近一次的真实结果」是错的 ——「最近一次」是一批，不是一行。
 * 一批 3 个号里第 1 个成功、后 2 个失败时，首行是「续期成功」，只判首行会显示正常态，
 * 而实际 2/3 失败。批边界与统计口径见 [com.ribbon.gateway.data.renewBatchOf]（纯函数，有单测）。
 *
 * 日志为空（从没跑过）返回 false —— 那是「还没开始」，不是失败。
 */
private fun lastRenewBatch(lines: List<String>): com.ribbon.gateway.data.RenewBatch =
    com.ribbon.gateway.data.renewBatchOf(lines)

private fun renewStrategyText(
    policy: com.ribbon.gateway.channel.RefreshCapability,
): String {
    if (!policy.supported) return "上游不支持续期，到期只能重新登录"
    if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
        // 提前量按寿命一成自适应（fixedGraceMs，下限30min/上限6h）。本函数只有 policy
        // 没有账号，无法给具体分钟数，只能描述规则。两条入口时点不同都要说到。
        // 模式类型必须点明：固定到期点 = 续期只换票不续命（实测百度搭子续期前后 expires 差 0 秒），
        // 到点仍需重新登录。不许把「不延长」说得好像还能续命（AGENTS 第十节）。
        return "固定到期点 · 续期只换票、不延长有效期，到点仍需重新登录。" +
            "到期前按寿命一成提前续，最少 30 分钟、最多 6 小时；闹钟唤醒按此提前量，App 内定时器到点也续"
    }
    // 滚动续期 = 换发新票并带新到期时间，到期时间顺延。这是模式语义，
    // 不对具体渠道打包票（个别上游可能不延长），故说「顺延」而非保证无限续。
    return "滚动续期 · 续期后到期时间顺延。凭据用掉 " + policy.renewAtPercent + "% 寿命时自动续期"
}

@Composable
internal fun RenewalLogScreen(channelId: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val channel = remember(channelId) { ChannelRegistry.byId(channelId) }
    val policy = remember(channelId) {
        channel?.refreshPolicy()
            ?: com.ribbon.gateway.channel.RefreshCapability(supported = false)
    }
    val supportsRefresh = policy.supported
    val store = remember(appContext) { AccountStore.get(appContext) }
    val scope = rememberCoroutineScope()

    var logState by remember(channelId) { mutableStateOf("" to 0L) }
    var refreshTick by remember(channelId) { mutableIntStateOf(0) }
    LaunchedEffect(channelId, refreshTick) {
        logState = withContext(Dispatchers.IO) {
            AutoTaskPrefs.renewLog(appContext, channelId) to
                AutoTaskPrefs.lastRenewAt(appContext, channelId)
        }
    }
    val logText = logState.first
    val logLines = remember(logText) { logText.split('\n').filter { it.isNotBlank() } }

    val channelAccounts = remember(channelId, refreshTick) {
        store.snapshot().filter { it.provider == channelId }
    }
    val accountCount = channelAccounts.size
    val nowMs = remember(refreshTick) { System.currentTimeMillis() }
    val renewPercent = if (policy.supported) policy.renewAtPercent else 0
    fun fmtLeft(ts: Long?): String {
        if (ts == null || ts <= 0) return "未记录"
        val d = ts - nowMs
        if (d <= 0) return "已过期"
        val m = d / 60_000
        return when {
            m < 60 -> "${m} 分钟后"
            m < 60 * 24 -> "${m / 60} 小时 ${m % 60} 分后"
            else -> "${m / (60 * 24)} 天 ${(m % (60 * 24)) / 60} 小时 ${m % 60} 分后"
        }
    }
    fun fmtAbs(ts: Long?): String {
        if (ts == null || ts <= 0) return "—"
        return java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date(ts))
    }

    var alarmOn by remember(channelId) {
        mutableStateOf(KeepAlivePrefs.isChannelReviveOn(appContext, channelId))
    }
    var wakeRenewOn by remember(channelId) {
        mutableStateOf(KeepAlivePrefs.channelWakeRenewOn(appContext, channelId))
    }
    var clearLogConfirm by remember { mutableStateOf(false) }
    // 立刻续期进行中态：防连点，按钮文案与 enabled 都读它。
    var renewing by remember(channelId) { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = WbTheme.dimens.pageMargin,
            end = WbTheme.dimens.pageMargin,
            bottom = WbTheme.dimens.navFloatSpace,
        ),
        verticalArrangement = Arrangement.spacedBy(WbTheme.dimens.listItemGap),
    ) {
        item(key = "header") {
            Column {
                Spacer(Modifier.height(ChSpace.topInset))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", onBack)
                    ChText(
                        text = "返回",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                    )
                }
                ChText(
                    text = "续期设置",
                    style = WbTheme.type.heading,
                    weight = FontWeight.SemiBold,
                )
                ChText(
                    text = (channel?.displayName ?: channelId) + " · " + accountCount + " 个账号",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        item(key = "renewal_settings") {
            ChCard {
                if (!supportsRefresh) {
                    val chName = channel?.displayName ?: channelId
                    ChRow(
                        title = "此渠道不支持续期",
                        subtitle = chName + " 的凭据到期后只能重新登录",
                    )
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    ChText(
                        text = lifespanSummary(channelAccounts, nowMs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChText(
                        text = earliestSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChText(
                        text = refreshTicketSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                    )
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    ChText(
                        // 不说「上游不下发票」——那只描述票的形态，用户看到的是"按钮没了"。
                        // 直接给结论与下一步：这个渠道续不了，到期重登。
                        text = "该渠道上游已不再支持续期，凭据到期后重新登录即可。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 3,
                    )
                } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = (channel?.displayName ?: channelId),
                        style = WbTheme.type.body,
                        weight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    ChSwitch(
                        checked = alarmOn,
                        label = "自动续期",
                        onCheckedChange = { on ->
                            alarmOn = on
                            KeepAlivePrefs.setChannelRevive(appContext, channelId, on)
                            refreshTick++
                            chToast(
                                appContext,
                                if (on) "已开启本渠道自动续期"
                                else "已关闭本渠道自动续期",
                            )
                        },
                    )
                }
                ChText(
                    text = renewStrategyText(policy),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    // 文案含模式类型+规则两句，较长，放宽到 3 行避免截断关键后果说明。
                    maxLines = 3,
                )
                Spacer(Modifier.height(WbTheme.dimens.sm))
                // 控制台观感：三项摘要用横分隔线分成整齐三格（照 LogsPage StatCard
                // 「只文字+分隔线、不套内嵌方块」的做法，PROJECT_STANDARD 玻璃套玻璃禁忌）。
                // 三行文字较长，横向三格会挤，故纵向分格 + 行间细线 + 上下间隔。
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = lifespanSummary(channelAccounts, nowMs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = earliestSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = refreshTicketSummary(channelAccounts, nowMs, ::fmtLeft, ::fmtAbs),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = nextRenewSummary(
                        channelAccounts, nowMs, policy, lastRenewBatch(logLines), wakeRenewOn
                    ),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                )
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                Spacer(Modifier.height(WbTheme.dimens.sm))
                // 立刻续期：仅可续期渠道显示。进行中态防连点，完成后 toast 报真实结果。
                ChPrimaryButton(
                    text = if (renewing) "续期中…" else "立刻续期",
                    enabled = !renewing && accountCount > 0,
                    onClick = {
                        renewing = true
                        scope.launch {
                            // 用 Blocking 版：外面已经在 IO 协程里，
                            // 且这里必须拿到准确成功数才好报 toast
                            val ok = withContext(Dispatchers.IO) {
                                runCatching { store.renewChannelNowBlocking(channelId) }
                                    .getOrDefault(0)
                            }
                            renewing = false
                            refreshTick++
                            chToast(
                                appContext,
                                if (ok > 0) "已续期 " + ok + " 个号" else "续期未成功，详见下方记录",
                            )
                        }
                    },
                )
                // 与 KeepAlivePrefs.anyChannelWakeRenewOn 共用同一个判定：两处各写一份，
                // 就会出现「开关能打开但闹钟不排」或「闹钟在排但用户看不到开关」。
                // anyExpiringSoon：本渠道有账号即将到期（沿用 nextRenewSummary 的判定口径）
                val anyExpiringSoon = channelAccounts.any { acc ->
                    val exp = acc.expiresAtMs
                    exp > 0 && exp - nowMs <= 60L * 60 * 1000
                }
                if (com.ribbon.gateway.data.KeepAlivePrefs.needsWakeRenew(
                        appContext, channelId, anyExpiringSoon
                    )
                ) {
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        ChText(
                            text = "后台唤醒续期",
                            style = WbTheme.type.label,
                            weight = FontWeight.Medium,
                        )
                        ChText(
                            text = if (wakeRenewOn)
                                "App 被划掉后，系统闹钟到点唤醒续期"
                            else "已关闭，App 不运行时凭据到期不会自动续",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.textTertiary,
                            maxLines = 2,
                        )
                    }
                    ChSwitch(
                        checked = wakeRenewOn,
                        label = "后台唤醒续期",
                        onCheckedChange = { on ->
                            wakeRenewOn = on
                            KeepAlivePrefs.setChannelWakeRenew(appContext, channelId, on)
                            if (on) {
                                runCatching {
                                    com.ribbon.gateway.ReviveAlarm.ensureScheduled(appContext)
                                }.onFailure {
                                    android.util.Log.e(
                                        "WBGATEWAY", "续期日志：排唤醒失败", it)
                                }
                            }
                            chToast(
                                appContext,
                                if (on) "已开启后台唤醒续期"
                                else "已关闭后台唤醒续期",
                            )
                        },
                    )
                }
                }
                ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                ChText(
                    text = "本页是续期唯一的开关。关掉后这个渠道不再自动续期，到期只能重新登录。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 3,
                )
                }
            }
        }


        item(key = "account_log") {
            ChCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        ChText(
                            text = "账号日志",
                            style = WbTheme.type.label,
                            weight = FontWeight.SemiBold,
                        )
                        ChText(
                            text = when {
                                logState.second > 0L -> "上次续期：" + java.text.SimpleDateFormat(
                                    "MM-dd HH:mm", java.util.Locale.US)
                                    .format(java.util.Date(logState.second))
                                else -> "还没有执行记录"
                            },
                            style = WbTheme.type.caption,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                    if (logText.isNotBlank()) {
                        ChTextButton("清空", tone = ChTone.NEUTRAL,
                            onClick = { clearLogConfirm = true })
                    }
                    ChTextButton("刷新", tone = ChTone.NEUTRAL, onClick = { refreshTick++ })
                }
                if (logText.isBlank()) {
                    ChText(
                        text = if (accountCount == 0) {
                            "这个渠道还没有账号。先登录或导入一个号，续期与自动任务才有对象。"
                        } else {
                            "还没有自动化记录。开启上面的自动续期，或到活动任务页点一次执行后，" +
                                "每轮的结果会按时间倒序显示在这里。"
                        },
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 4,
                    )
                } else {
                    ChDivider(Modifier.padding(vertical = WbTheme.dimens.xs))
                    val displayLines = logLines.take(LOG_SHOWN)
                    Column(
                        Modifier
                            .heightIn(max = WbTheme.dimens.logWindowMaxHeight)
                            .verticalScroll(rememberScrollState())
                    ) {
                        for (line in displayLines) {
                            ChText(
                                text = line,
                                style = WbTheme.type.micro,
                                color = WbTheme.colors.textSecondary,
                                maxLines = 2,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = WbTheme.dimens.xxs),
                            )
                        }
                    }
                    if (logLines.size > LOG_SHOWN) {
                        ChText(
                            text = "只显示最近 " + LOG_SHOWN + " 条，共 " + logLines.size +
                                " 条 · 窗口内可上下滑动",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.textTertiary,
                        )
                    }
                }
            }
        }

        item(key = "footer") {
            ChText(
                text = "日志最多保留 " + AutoTaskPrefs.LOG_KEEP + " 条，超出时最旧的自动丢弃。",
                modifier = Modifier.padding(top = WbTheme.dimens.sm),
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 2,
            )
        }
    }

    if (clearLogConfirm) {
        ChDialog(
            title = "清空本渠道续期日志",
            onDismiss = { clearLogConfirm = false },
            message = "将删除本渠道的全部续期与自动执行记录，当前 " + logLines.size + " 条，" +
                "包括各账号混在一起的历史），清空后无法恢复。\n\n" +
                "账号本身和续期、间隔设置都不受影响，之后的记录会重新开始记。",
            confirmText = "清空",
            onConfirm = {
                clearLogConfirm = false
                scope.launch {
                    withContext(Dispatchers.IO) {
                        AutoTaskPrefs.clearRenewLog(appContext, channelId)
                    }
                    logState = "" to 0L
                    chToast(appContext, "已清空本渠道续期日志")
                    refreshTick++
                }
            },
            discardText = "取消",
            onDiscard = { clearLogConfirm = false },
        )
    }

}


private const val LOG_SHOWN = 20

internal fun intervalLabel(minutes: Int): String = when {
    minutes < 60 -> minutes.toString() + " 分钟"
    minutes % 60 == 0 -> (minutes / 60).toString() + " 小时"
    else -> (minutes / 60).toString() + " 小时 " + (minutes % 60) + " 分"
}

@Composable
internal fun ChIntervalDialog(
    current: Int,
    autoOn: Boolean,
    onPick: (Int) -> Unit,
    onTurnOff: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "定时执行间隔",
    message: String = "自动任务最多隔多久醒一次。间隔越短越及时，也越费电。\n\n" +
        "有明确时间的会按时间走，不会傻等：伙伴旅行按到达时间、签到和旅行上限按\n" +
        "次日零点。同一种无事可做的状态不会重复记日志。\n\n" +
        "再点一次当前选中的间隔 = 关闭自动任务。",
    offText: String = "关闭后台自动任务",
) {
    ChDialog(
        title = title,
        onDismiss = onDismiss,
        message = message,
        confirmText = if (autoOn) offText else null,
        onConfirm = if (autoOn) onTurnOff else null,
        discardText = "取消",
        onDiscard = onDismiss,
    ) {
        for (min in AutoTaskPrefs.INTERVAL_CHOICES) {
            val selected = min == current
            ChRow(
                title = intervalLabel(min),
                value = if (selected) "当前" else null,
                onClick = {
                    if (selected) onTurnOff() else onPick(min)
                },
            )
        }
    }
}
