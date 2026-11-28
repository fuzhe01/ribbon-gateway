package com.ribbon.gateway.ui.screen.console

import com.ribbon.gateway.ui.screen.channels.isCredentialDead

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.server.RequestRecord
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ApiKeyStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.NetworkPrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbButton
import com.ribbon.gateway.ui.core.components.WbButtonStyle
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbCardMaterial
import com.ribbon.gateway.ui.screen.logs.InFlightFlowView
import com.ribbon.gateway.ui.screen.logs.buildInFlightRows
import com.ribbon.gateway.ui.screen.logs.currentPortLabel
// 均耗时格式化与日志页共用同一个函数（LogTokens.kt），避免控制台再写一套格式。
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ConsolePage(
    private val onOpenChannels: () -> Unit = {},
    // 「余额未获取」弹窗点某账号 → 跳该账号详情。uid 由 MainActivity 写进跨页瞬时信号，
    // ChannelsPage 消费后打开 AccountDetailScreen。默认空实现保持旧调用点兼容。
    private val onOpenAccount: (String) -> Unit = {},
) : WbPage {

    override val title: String = "控制台"

    private var visible by mutableStateOf(false)

    override fun onShow() { visible = true }

    override fun onHide() { visible = false }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val tokens = consoleTokens()
        val store = remember { AccountStore.get(context) }
        val backdrop = rememberLayerBackdrop()
        val reduceMotion = WbTheme.reduceMotion
        val offsetPx = with(LocalDensity.current) { tokens.gapSm.toPx() }

        val now by produceState(initialValue = System.currentTimeMillis(), visible) {
            while (true) {
                if (visible) value = System.currentTimeMillis()
                delay(1_500L)
            }
        }

        val scope = rememberCoroutineScope()
        val creditsGeneration = remember { java.util.concurrent.atomic.AtomicLong(0L) }
        androidx.compose.runtime.DisposableEffect(scope) {
            onDispose { creditsGeneration.incrementAndGet() }
        }

        val accounts = remember(now) { store.snapshot() }
        // 进 Tab 自动刷额度带节流：60s 内不重刷。
        LaunchedEffect(accounts.size, visible) {
            if (visible && accounts.isNotEmpty() &&
                System.currentTimeMillis() - store.lastCreditsCheckedAtMs() >= CREDITS_AUTO_MIN_AGE_MS
            ) {
                store.fetchAllCredits(onDone = {})
            }
        }

        val running = GatewayService.isRunning
        val startError = GatewayService.lastError
        // 存储降级：写盘被跳过时改动只在内存，重启即丢。
        // 读 store 而不是读静态量，是因为状态位在 AccountStore 实例上（@Volatile 字段）。
        // 依赖 now：produceState 每 1.5s 更新一次，降级/恢复会在 1.5s 内自动反映到界面。
        val storageDegraded = remember(now) { store.isStorageDegraded() }
        val port = if (running && GatewayService.port > 0) GatewayService.port
        else NetworkPrefs.port(context)
        val localEndpoint = "127.0.0.1:" + port + "/v1"
        val lanIp = remember(context, now) { com.ribbon.gateway.data.LanAddress.realIp() }
        val lanEndpoint = if (lanIp.isEmpty()) "" else lanIp + ":" + port + "/v1"
        val apiKey = remember(context, now) { ApiKeyStore.get(context) }
        val noKey = remember(context, now) { ApiKeyStore.isNoKey(context) }

        // 积分进度条只统计「可用账号」：死账号（authInvalid）与停用账号移出后，
        // done / unqueried 的分母变小，进度条数字会跟着降 —— 这是口径修正，不是回归。
        // 与 AccountStore.totalCredits() / fetchAllCredits() 的 `enabled && !authInvalid`
        // 保持同一口径，三处不能各算各的（AGENTS.md 第十一节规则 5）。
        val pointAccounts = accounts.filter {
            it.enabled && !it.authInvalid &&
                ChannelRegistry.byId(it.provider)?.creditUnit == "积分"
        }
        val done = pointAccounts.count { it.credits >= 0.0 }
        val unqueried = pointAccounts.size - done
        val totalCredits = store.totalCredits()
        // 这个总数的「新鲜度」：totalCredits 只在点刷新时从上游拉，chat 调用不改它
        // （唯一本地扣减的 marvis 单位是 tokens，被 totalCredits 的 == "积分" 排除）。
        // 必须把这个时间显示给用户，否则他会拿它当实时余额判断。
        val creditsCheckedAt = remember(now) { store.lastCreditsCheckedAtMs() }
        // 与 GatewayServer /health、/status 及 ChannelCards 同一口径：
        // 可用 = isAvailable && isCredentialUsable && 渠道已注册。
        // 少算 isCredentialUsable 会把续期被隔离的号顶掉真实名额，显示的数字比实际能用的多。
        val usable = accounts.count {
            it.isAvailable &&
                store.isCredentialUsable(it) &&
                ChannelRegistry.byId(it.provider) != null
        }
        // 旧项目用 AccountStore.Status.UNKNOWN 表示「还没探测过」。
        // 新架构没有这个枚举：失败分类在 Account.lastErrorKind，
        // 「从没探测过」等价于「没有任何错误分类且从没查到过额度」。
        val allUnknown = accounts.isNotEmpty() &&
            accounts.all { it.lastErrorKind == null && it.creditsCheckedAtMs == 0L }

        // 今日维度唯一来源：DailyLogStore.rangeStats(1)。
        // 与 LogsPage（StatCard）和 MorePage 用同一个入口，不在这里另算一套
        // （AGENTS 第十一节规则 5：一个指标只能有一个判定入口）。
        // 旧 GatewayService.todayRequests 那套内存计数已于 2026-11-26 整链删除：
        // 双来源必然漂移，今日命中率/均耗时也只有 DayStats 有。
        val today = remember(now) { com.ribbon.gateway.data.DailyLogStore.rangeStats(1) }

        val hasAccounts = accounts.isNotEmpty()
        val hasRequested = GatewayService.totalRequests > 0

        var missingShown by remember { mutableStateOf(false) }

        var creditsProgress by remember { mutableStateOf<Pair<Int, Int>?>(null) }

        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
                CcAmbientBackdrop(tokens)
            }

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        start = tokens.pageMargin,
                        end = tokens.pageMargin,
                        top = tokens.pageTopSpace,
                        bottom = tokens.navSpace + tokens.gapLg,
                    ),
            ) {
                CcText(
                    text = title,
                    style = tokens.title,
                    color = tokens.textPrimary,
                    weight = FontWeight.Bold,
                    maxLines = 1,
                    modifier = introModifier(0, reduceMotion, offsetPx),
                )
                Spacer(Modifier.height(tokens.gapMd))

                HeroCard(
                    tokens = tokens,
                    backdrop = backdrop,
                    modifier = introModifier(1, reduceMotion, offsetPx),
                    running = running,
                    startError = startError,
                    storageDegraded = storageDegraded,
                    uptime = if (running) formatUptime(GatewayService.startedAt, now) else "",
                    creditsTotal = totalCredits,
                    creditsCheckedAt = creditsCheckedAt,
                    creditsDone = done,
                    unqueriedCount = unqueried,
                    localEndpoint = localEndpoint,
                    lanEndpoint = lanEndpoint,
                    apiKey = if (noKey) "" else apiKey,
                    noKey = noKey,
                    onToggle = { toggleGateway(context, store) },
                    onCopyEndpoint = { copyText(context, "端点", "http://" + it) },
                    onCopyKey = { copyText(context, "API Key", apiKey) },
                    onShowMissing = { if (unqueried > 0) missingShown = true },
                    onRefreshCredits = {
                        if (running && creditsProgress == null) {
                            creditsProgress = 0 to 0
                            refreshAllCredits(
                                context = context,
                                store = store,
                                scope = scope,
                                generation = creditsGeneration.incrementAndGet(),
                                isCurrent = { creditsGeneration.get() == it },
                                onProgress = { d, t -> creditsProgress = d to t },
                                onDone = { creditsProgress = null },
                            )
                        }
                    },
                    creditsRefreshing = creditsProgress,
                )

                Spacer(Modifier.height(tokens.cardGap))
                OverviewCard(
                    tokens = tokens,
                    modifier = introModifier(2, reduceMotion, offsetPx),
                    usable = usable,
                    allUnknown = allUnknown,
                    accountCount = accounts.size,
                    today = today,
                    riskCount = accounts.count { it.riskActive(now) },
                    authCount = accounts.count { isCredentialDead(it, now) },
                    cooldownCount = accounts.count { !it.riskActive(now) && now < it.rateLimitedUntilMs },
                    onOpenChannels = onOpenChannels,
                )

                if (!hasAccounts) {
                    Spacer(Modifier.height(tokens.cardGap))
                    GuideImportCard(
                        tokens = tokens,
                        modifier = introModifier(3, reduceMotion, offsetPx),
                        hasAccounts = false,
                        accountCount = 0,
                        onOpenChannels = onOpenChannels,
                    )
                } else if (!hasRequested) {
                    Spacer(Modifier.height(tokens.cardGap))
                    GuideClientCard(
                        tokens = tokens,
                        modifier = introModifier(4, reduceMotion, offsetPx),
                        running = running,
                        localEndpoint = localEndpoint,
                        lanEndpoint = lanEndpoint,
                        apiKey = if (noKey) "" else apiKey,
                        noKey = noKey,
                        now = now,
                        onCopyEndpoint = { copyText(context, "端点", "http://" + it) },
                        onCopyKey = { copyText(context, "API Key", apiKey) },
                    )
                }

                if (GatewayService.tokenSamples.isNotEmpty() && GatewayService.totalTokens > 0) {
                    Spacer(Modifier.height(tokens.cardGap))
                    TokenCard(
                        tokens = tokens,
                        modifier = introModifier(5, reduceMotion, offsetPx),
                        total = GatewayService.totalTokens,
                        inTokens = GatewayService.inTokens,
                        outTokens = GatewayService.outTokens,
                        cachedTokens = GatewayService.cachedTokens,
                        cachedSamples = GatewayService.cachedSamples.size.toLong(),
                        todayTokens = GatewayService.todayTokens,
                        samples = GatewayService.tokenSamples.size.toLong(),
                    )
                }

                val (flowRows, flowExtra) = remember(now) { buildInFlightRows(store) }
                if (flowRows.isNotEmpty()) {
                    Spacer(Modifier.height(tokens.cardGap))
                    WbCard(
                        modifier = introModifier(6, reduceMotion, offsetPx),
                        material = WbCardMaterial.Translucent,
                    ) {
                        InFlightFlowView(
                            rows = flowRows,
                            portLabel = currentPortLabel(context),
                            modifier = Modifier.fillMaxWidth(),
                            extra = flowExtra,
                        )
                    }
                }

                val recent = remember(now) { GatewayService.records.toList().take(5) }
                if (recent.isNotEmpty()) {
                    Spacer(Modifier.height(tokens.cardGap))
                    RecentCard(tokens, introModifier(7, reduceMotion, offsetPx), recent)
                }
            }
        }

        if (missingShown) {
            val missing = accounts.filter { it.credits < 0.0 }
            CcMissingAccountsDialog(
                tokens = tokens,
                accounts = missing,
                onOpenAccount = { uid ->
                    missingShown = false
                    onOpenAccount(uid)
                },
                onDismiss = { missingShown = false },
            )
        }
    }
}


@Composable
private fun HeroCard(
    tokens: ConsoleTokens,
    backdrop: Backdrop,
    modifier: Modifier,
    running: Boolean,
    startError: String,
    storageDegraded: Boolean,
    uptime: String,
    creditsTotal: Double,
    creditsCheckedAt: Long,
    creditsDone: Int,
    unqueriedCount: Int,
    localEndpoint: String,
    lanEndpoint: String,
    apiKey: String,
    noKey: Boolean,
    onToggle: () -> Unit,
    onCopyEndpoint: (String) -> Unit,
    onCopyKey: () -> Unit,
    onShowMissing: () -> Unit,
    onRefreshCredits: () -> Unit,
    creditsRefreshing: Pair<Int, Int>?,
) {
    val shape = remember(tokens.radiusCard) { WbShapes.continuous(tokens.radiusCard) }
    val surface = HeroGlass.surface(tokens.wbColors)
    val edge = HeroGlass.edge(tokens.wbColors)
    val blurPx = with(LocalDensity.current) { HeroGlass.BlurRadius.toPx() }

    // 状态文案四态。storageDegraded 与 running **不互斥**：
    // 网关可以正常在跑，但写盘被跳过 —— 此时若只显示「运行中」，用户看不到存储在降级；
    // 若只显示「存储降级」，用户会以为网关挂了。所以降级 + 运行必须合并显示，
    // 这是第十节「同一屏文案不能互相矛盾」的直接应用。
    val statusText = when {
        storageDegraded && running -> "运行中 · 存储降级"
        storageDegraded -> "存储降级"
        running -> "运行中"
        startError.isNotEmpty() -> "启动失败"
        else -> "未启动"
    }
    val statusColor = when {
        storageDegraded -> tokens.warn
        running -> tokens.textSecondary
        startError.isNotEmpty() -> tokens.bad
        else -> tokens.textTertiary
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(blurPx)
                },
                highlight = { Highlight(alpha = if (tokens.isDark) 0.55f else 0.75f) },
                shadow = { Shadow(alpha = if (tokens.isDark) 0.45f else 0.42f) },
                onDrawSurface = { drawRect(surface) },
            )
            .border(HeroGlass.EdgeWidth, edge, shape)
            .padding(tokens.cardPadding),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(tokens.dotSm)
                        .clip(CircleShape)
                        .background(
                            when {
                                running -> tokens.accent
                                startError.isNotEmpty() -> tokens.bad
                                else -> tokens.textTertiary
                            }
                        )
                )
                CcText(
                    text = statusText,
                    style = tokens.caption,
                    color = statusColor,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = tokens.gapSm),
                )
                if (uptime.isNotEmpty()) {
                    CcText(
                        text = uptime,
                        style = tokens.caption,
                        color = tokens.textTertiary,
                        monospace = true,
                        maxLines = 1,
                    )
                }
            }

            if (creditsDone > 0) {
                // 2026-11-26 用户裁决：积分旁只留「积分」二字，时间词/（部分）全删。
                // 数字旁边挂「22 小时前（部分）」用户读不懂也不需要 —— 要刷新点下面的按钮。
                Row(
                    Modifier.padding(top = tokens.gapLg),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    CcText(
                        text = formatCredits(creditsTotal),
                        style = tokens.stat,
                        color = tokens.textPrimary,
                        maxLines = 1,
                    )
                    CcText(
                        text = "积分",
                        style = tokens.caption,
                        color = tokens.textTertiary,
                        maxLines = 1,
                        modifier = Modifier.padding(start = tokens.gapXs, bottom = tokens.gapXxs),
                    )
                }
                // 异常态副标题的文案来源。**正常态返回空串**：用户 2026-11-26 要求
                // 「怎么加一堆文字啊。全部删掉」，删的是正常态那行「已统计 N 个账号」，
                // 不是异常提示 —— 后者是用户要采取行动的（点 onShowMissing 看缺哪些号）。
                // 上一批把这段定义整段删了、留下面的 if 还在用，CI 报 subBase 未定义；
                // 这里是补回定义，不是新增行为。
                val subBase = when {
                    unqueriedCount > 0 -> unqueriedCount.toString() + " 个账号余额未获取"
                    creditsTotal <= 0.0 -> "额度均已用尽"
                    else -> ""
                }
                // 副标题只在**异常态**出现（余额未获取 / 已用尽），正常时整块不渲染 ——
                // 正常态的用户要看的就是「766,291.43 积分 · 刚刚」这一行，不该再多一行字。
                // 时间词已并进上面「积分」那个标签（见 :积分标签），这里不再重复。
                if (subBase.isNotEmpty()) {
                    CcText(
                        text = subBase,
                        style = tokens.caption,
                        color = if (unqueriedCount > 0) tokens.warn else tokens.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(top = tokens.gapXxs)
                            .then(
                                if (unqueriedCount > 0) {
                                    // 热区≥44dp：heightIn 在 clickable 之前（原 padding 在前不计入，实际仅 15dp）。
                                    Modifier
                                        .heightIn(min = tokens.touchMin)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                        ) { onShowMissing() }
                                } else Modifier
                            ),
                    )
                }
            }


            // tokens 余量行已删（用户 2026-11-26：「全部删掉」）：与「累计 token」卡片重复，
            // 且一个数字配四行说明是文档不是界面。Marvis 的估算性质在渠道卡片（ChannelCards
            // 的 creditOf「估算 · 上次实测 X」）里仍有标注，不丢信息。
            if (!running && startError.isNotEmpty()) {
                CcText(
                    text = gatewayErrorText(startError),
                    style = tokens.caption,
                    color = tokens.bad,
                    modifier = Modifier.padding(top = tokens.gapSm),
                )
            }

            // 存储降级的独立提示行。
            //
            // 为什么单独一行、不复用上面那条：那一条的条件是「未启动 + 有启动错误」，
            // 文案格式是启动失败专用（gatewayErrorText 把 startError 翻译成启动诊断）。
            // 存储降级可以在网关**正常运行**时发生，两者原因和处置都不同，混用会让用户看错方向。
            // 所以这里只新增，不动上面那条启动失败提示的条件。
            //
            // 文案必须同时给「后果」和「恢复出口」：只说后果，用户知道要坏事却不知道怎么办。
            //
            // 三个恢复点里，用户真正能主动做的只有两个（2026-11-25 现查）：
            //   · 重启 App —— 走 load 成功路径（AccountStore 里 storageDegraded 置 false 的一处）
            //   · 登录/导入账号 —— 走 addAllResult 成功路径（另一处置 false）
            // 第三处恢复点是续期成功但 recovery 未确认时才触发的内部 force 路径，
            // 用户无法主动触发（refreshExpiringNow 零 UI 调用），所以不写进文案。
            //
            // 两个动作都要给：只说重启，用户可能不想重启；只说导入，用户可能没新账号。
            //
            // 不加「强制落盘」按钮：saveNow(force=true) 现唯一调用点是内部续期专用语义，
            // 对外暴露后若底层 writeAtomically 仍失败，徽章会在 1.5s 内在「降级/正常」间来回跳，
            // 变成比现在更难查的新 bug。
            if (storageDegraded) {
                CcText(
                    text = "账号存储已降级：改动暂时只存在内存，重启会丢失。" +
                        "重启 App，或到渠道页登录/导入一个账号可尝试恢复；若仍降级请检查存储空间。",
                    style = tokens.caption,
                    color = tokens.warn,
                    modifier = Modifier.padding(top = tokens.gapSm),
                )
            }

            CcDivider(tokens, Modifier.padding(top = tokens.gapMd))

            CcKeyValueRow(
                tokens = tokens,
                label = "本机地址",
                value = localEndpoint,
                onClick = { onCopyEndpoint(localEndpoint) },
            )
            if (lanEndpoint.isNotEmpty()) {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "局域网地址",
                    value = lanEndpoint,
                    onClick = { onCopyEndpoint(lanEndpoint) },
                )
            }
            if (apiKey.isNotEmpty()) {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "API 密钥",
                    value = apiKey,
                    onClick = onCopyKey,
                )
            } else {
                CcKeyValueRow(
                    tokens = tokens,
                    label = "API 密钥",
                    value = if (noKey) "未启用 · 已开启无 Key 调用" else "未配置 API 密钥",
                )
            }

            val refreshing = creditsRefreshing
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = tokens.gapLg),
                horizontalArrangement = Arrangement.spacedBy(tokens.gapSm),
            ) {
                WbButton(
                    text = if (running) "暂停网关" else "启动网关",
                    onClick = onToggle,
                    modifier = Modifier.weight(1f),
                    style = if (running) WbButtonStyle.Secondary else WbButtonStyle.Primary,
                    fillWidth = true,
                )
                WbButton(
                    text = when {
                        refreshing != null -> {
                            val (d, t) = refreshing
                            "刷新中 " + d + "/" + t
                        }
                        !running -> "刷新积分 · 需启动"
                        else -> "刷新积分"
                    },
                    onClick = onRefreshCredits,
                    enabled = running && refreshing == null,
                    style = WbButtonStyle.Secondary,
                    modifier = Modifier.weight(1f),
                    fillWidth = true,
                )
            }
            if (!running) {
                Spacer(Modifier.height(tokens.gapXs))
                CcText(
                    text = "启动网关后可刷新各家账号的积分额度",
                    style = tokens.micro,
                    color = tokens.textTertiary,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun OverviewCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    usable: Int,
    allUnknown: Boolean,
    accountCount: Int,
    /** 今日汇总。唯一来源 = DailyLogStore.rangeStats(1)，与日志页同源。 */
    today: com.ribbon.gateway.data.DayStats,
    riskCount: Int,
    authCount: Int,
    cooldownCount: Int,
    onOpenChannels: () -> Unit,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            CcStatCell(
                tokens = tokens,
                value = usable.toString(),
                label = if (allUnknown) "可用·未探测" else "可用",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            CcStatCell(
                tokens = tokens,
                value = accountCount.toString(),
                label = "账号",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            // 第三格放「今日请求」，标签直接写明「今日」；累计数降为同行小字。
            // 原来这里放累计 3969 且标签只写「请求」，与下面「今日请求 1955」并排
            // 却是两个口径 —— 用户圈图反馈的就是这处（AGENTS 第十节：同屏数字口径不自洽）。
            // 今日数取 today.requests（DayStats）；旧 GatewayService 今日计数已删。
            CcStatCell(
                tokens = tokens,
                value = today.requests.toString(),
                label = "今日请求",
                modifier = Modifier.weight(1f),
            )
            CcStatDivider(tokens)
            // 第四格：缓存命中率，与第三格同为今日口径（today.tokensCached / today.tokensIn）。
            // label 不标「今日」—— 四格整体都是今日口径，只给一格标注反而暗示其余三格不是。
            //（2026-11-26 曾改成「今日命中」，用户要求改回；那次「四格不再混」的理由不成立，已撤回）
            //
            // 分母是 tokensIn（输入）不是 tokensTotal（输入+输出）：缓存只可能命中输入，
            // 与累计侧 lifetimeCacheHitPercent 用 inTokens 同源。别按 tokensTotal 去「修」DailyStats。
            // 无样本时返回 null → 显示「—」，不显示 0（0 会被读成「真的 0% 命中」）。
            val todayCacheRate: Int? = today.cacheHitPercent
            CcRingStatCell(
                tokens = tokens,
                percent = todayCacheRate,
                label = "缓存命中",
                modifier = Modifier.weight(1f),
                color = when {
                    todayCacheRate == null -> tokens.divider
                    todayCacheRate >= 50 -> tokens.ok
                    todayCacheRate >= 20 -> tokens.warn
                    else -> tokens.bad
                },
            )
        }

        if (accountCount > 0 && !allUnknown) {
            CcDivider(tokens, Modifier.padding(vertical = tokens.gapMd))
            CcText(
                text = "可用 " + usable + " · 风控 " + riskCount + " · 失效 " + authCount +
                    " · 冷却 " + cooldownCount,
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
            // 2026-11-26 用户裁决：删「今日 N 请求 · 失败 · 均耗时」与「累计 N 请求 · 命中」两行。
            // 四格已有今日请求/缓存命中，这两行是重复；要看明细去日志页统计视图。
            if (authCount > 0) {
                Row(
                    Modifier
                        .padding(top = tokens.gapXs)
                        .heightIn(min = tokens.touchMin)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onOpenChannels() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    WbBadge(
                        text = authCount.toString() + " 个需重新登录",
                        tone = WbBadgeTone.Accent,
                    )
                    CcText(
                        text = "去渠道页 ›",
                        style = tokens.caption,
                        color = tokens.accent,
                        weight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(start = tokens.gapSm),
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideImportCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    hasAccounts: Boolean,
    accountCount: Int,
    onOpenChannels: () -> Unit,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        if (!hasAccounts) {
            CcText(
                text = "导入账号",
                style = tokens.label,
                color = tokens.textPrimary,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            CcText(
                text = "在「渠道」页选择平台，登录或导入账号 ZIP。" +
                    "支持 Trae / Qoder / WorkBuddy / Loomy 等渠道，" +
                    "同一渠道可加多个账号，按「选号策略」调度" +
                    "默认稳定优先：同一会话固定一个号，只有它失效才换。",
                style = tokens.caption,
                color = tokens.textSecondary,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WbButton(
                    text = "去渠道页",
                    onClick = onOpenChannels,
                    style = WbButtonStyle.Secondary,
                )
                CcText(
                    text = "›",
                    style = tokens.label,
                    color = tokens.accent,
                    modifier = Modifier.padding(start = tokens.gapXs),
                )
            }
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = tokens.touchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = "已导入 " + accountCount + " 个账号",
                    style = tokens.caption,
                    color = tokens.textSecondary,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                CcText(
                    text = "去渠道页",
                    style = tokens.caption,
                    color = tokens.accent,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier
                        // 热区≥44dp：heightIn 在 clickable 之前（芯片自身原 31dp，父 Row 44dp 不让给子节点）。
                        .heightIn(min = tokens.touchMin)
                        .clip(WbShapes.continuous(tokens.radiusButton))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onOpenChannels() }
                        .padding(horizontal = tokens.gapSm, vertical = tokens.gapSm),
                )
            }
        }
    }
}

@Composable
private fun GuideClientCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    running: Boolean,
    localEndpoint: String,
    lanEndpoint: String,
    apiKey: String,
    noKey: Boolean,
    now: Long,
    onCopyEndpoint: (String) -> Unit,
    onCopyKey: () -> Unit,
) {
    val endpoint = if (lanEndpoint.isNotEmpty()) lanEndpoint else localEndpoint

    val modelKeys = remember(now) { ModelCatalog.allKeys() }
    var modelsExpanded by remember { mutableStateOf(false) }

    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcText(
            text = "接入客户端",
            style = tokens.label,
            color = tokens.textPrimary,
            weight = FontWeight.SemiBold,
            maxLines = 1,
        )
        CcText(
            text = "把下面的地址填进任意支持 OpenAI 协议的客户端，" +
                "Cherry Studio / Chatbox / NextChat / Dify / 自写脚本均可。",
            style = tokens.caption,
            color = tokens.textSecondary,
        )

        CcDivider(tokens, Modifier.padding(vertical = tokens.gapXs))

        Row(
            Modifier.fillMaxWidth().heightIn(min = tokens.touchMin),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CcText(
                text = "端点",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
            CcText(
                text = if (running) "http://" + endpoint else "启动网关后可用",
                style = tokens.caption,
                color = if (running) tokens.textSecondary else tokens.textTertiary,
                monospace = running,
                maxLines = 2,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = tokens.gapMd, top = tokens.gapSm, bottom = tokens.gapSm),
            )
            if (running) {
                GuideCopyChip(tokens, "复制") { onCopyEndpoint(endpoint) }
            }
        }

        if (apiKey.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = tokens.touchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = "密钥",
                    style = tokens.caption,
                    color = tokens.textTertiary,
                    maxLines = 1,
                )
                CcText(
                    text = apiKey,
                    style = tokens.caption,
                    color = tokens.textSecondary,
                    monospace = true,
                    maxLines = 2,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = tokens.gapMd, top = tokens.gapSm, bottom = tokens.gapSm),
                )
                GuideCopyChip(tokens, "复制", onCopyKey)
            }
        } else {
            CcText(
                text = if (noKey) "密钥：未启用 · 已开启无 Key 调用" else "密钥：未配置 API 密钥",
                style = tokens.caption,
                color = tokens.textTertiary,
            )
        }

        CcDivider(tokens, Modifier.padding(vertical = tokens.gapXs))

        if (modelKeys.isEmpty()) {
            CcText(
                text = "网关启动后会拉取可用模型",
                style = tokens.caption,
                color = tokens.textTertiary,
                maxLines = 1,
            )
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = tokens.touchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = if (modelsExpanded) "收起模型列表" else "查看模型列表",
                    style = tokens.caption,
                    color = tokens.accent,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier
                        // 热区≥44dp：heightIn 在 clickable 之前。
                        .heightIn(min = tokens.touchMin)
                        .clip(WbShapes.continuous(tokens.radiusButton))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { modelsExpanded = !modelsExpanded }
                        .padding(vertical = tokens.gapSm),
                )
                CcText(
                    text = "›",
                    style = tokens.caption,
                    color = tokens.accent,
                    modifier = Modifier.padding(start = tokens.gapXs),
                )
                CcText(
                    text = modelKeys.size.toString() + " 个",
                    style = tokens.caption,
                    color = tokens.textTertiary,
                    maxLines = 1,
                    modifier = Modifier.padding(start = tokens.gapSm),
                )
            }
            if (modelsExpanded) {
                modelKeys.sorted().forEachIndexed { index, key ->
                    if (index > 0) {
                        CcDivider(tokens, Modifier.padding(vertical = tokens.gapXxs))
                    }
                    GuideModelRow(tokens, key)
                }
            }
        }
    }
}

@Composable
private fun GuideModelRow(tokens: ConsoleTokens, key: String) {
    val provider = key.substringBefore('/')
    val modelId = key.substringAfterLast('/')
    val channelName = ChannelRegistry.byId(provider)?.displayName.orEmpty()
    val modelName = ModelCatalog.entryOf(provider, modelId)?.name?.takeIf { it.isNotEmpty() }
        ?: modelId
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CcText(
            text = if (channelName.isEmpty()) provider else channelName,
            style = tokens.micro,
            color = tokens.textTertiary,
            maxLines = 1,
        )
        CcText(
            text = modelName,
            style = tokens.micro,
            color = tokens.textSecondary,
            monospace = true,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .padding(start = tokens.gapSm),
        )
    }
}

@Composable
private fun GuideCopyChip(
    tokens: ConsoleTokens,
    text: String,
    onClick: () -> Unit,
) {
    CcText(
        text = text,
        style = tokens.caption,
        color = tokens.accent,
        weight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            // 热区≥44dp：heightIn 在 clickable 之前。
            .heightIn(min = tokens.touchMin)
            .clip(WbShapes.continuous(tokens.radiusButton))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = tokens.gapSm, vertical = tokens.gapSm),
    )
}

@Composable
private fun TokenCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    total: Long,
    inTokens: Long,
    outTokens: Long,
    cachedTokens: Long,
    cachedSamples: Long,
    todayTokens: Long,
    samples: Long,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "累计 token")
        CcText(
            text = formatTokenCount(total.toDouble()),
            style = tokens.stat,
            color = tokens.textPrimary,
            maxLines = 1,
        )
        val cachedText = if (cachedSamples > 0) {
            " · 缓存命中 " + formatTokenCount(cachedTokens.toDouble())
        } else ""
        CcText(
            text = "输入 " + formatTokenCount(inTokens.toDouble()) + cachedText +
                " · 输出 " + formatTokenCount(outTokens.toDouble()),
            style = tokens.caption,
            color = tokens.textSecondary,
        )
        if (todayTokens > 0) {
            CcText(
                text = "今日 " + formatTokenCount(todayTokens.toDouble()),
                style = tokens.caption,
                color = tokens.textTertiary,
            )
        }
        CcText(
            text = "平均每次 " + formatTokenCount(total.toDouble() / samples) +
                " · " + samples + " 条有值",
            style = tokens.caption,
            color = tokens.textTertiary,
        )
    }
}

@Composable
private fun RecentCard(
    tokens: ConsoleTokens,
    modifier: Modifier,
    records: List<RequestRecord>,
) {
    WbCard(modifier = modifier, material = WbCardMaterial.Translucent) {
        CcGroupTitle(tokens, "最近请求")
        records.forEachIndexed { index, r ->
            if (index > 0) {
                CcDivider(tokens, Modifier.padding(vertical = tokens.gapXxs))
            }
            // 三档与日志页共用同一判定（requestLevelOf），不在这里再实现一套
            // （AGENTS 第十一节：一个状态只能有一个判定入口）。
            // 原先 `if (r.ok) textTertiary else bad`：成功用弱化灰、失败全红，
            // 客户端断开/排队超时这种非故障也显示成红色错误（与 LogsPage 同缺陷）。
            val level = com.ribbon.gateway.ui.screen.logs.requestLevelOf(
                com.ribbon.gateway.ui.screen.logs.RequestLevelInput(
                    ok = r.ok,
                    aborted = r.aborted,
                    localIncomplete = r.localIncomplete,
                    // 必须传：LogsPage 两处（:620/:950）都传了。漏传会让「路由组不存在」这类
                    // 客户端配置问题在控制台仍显红，同一次失败两个页面两个答案。
                    localConfigIssue = r.localConfigIssue,
                    detail = r.detail,
                    errorText = r.errorText,
                ),
            )
            // 一行式：左 label（渠道 · 模型）+ 右 meta（耗时 · token）。
            // 用户 2026-11-26 圈的旧版截图就是这个形态（「按照我圈出来的」）。
            //
            // 曾经改过「上下两行」「三行」「加组名」「加跳转」，用户逐条否掉，
            // 恢复成这一版：label 用 weight(1f) 吃掉剩余宽度，meta 自然宽靠右。
            // label 过长时按 Ellipsis 截**模型名尾部** —— 这是旧行为，用户接受
            // （渠道名比模型名后缀更重要）。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CcText(
                    text = recentLabel(r),
                    style = tokens.caption,
                    color = tokens.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CcText(
                    text = recentMeta(r),
                    style = tokens.caption,
                    color = when (level) {
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.OK -> tokens.textTertiary
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.WARN -> tokens.warn
                        com.ribbon.gateway.ui.screen.logs.RequestLevel.ERROR -> tokens.bad
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = tokens.gapSm),
                )
            }
        }
    }
}


/**
 * 列表项右侧元信息：`5203ms · 198.5K tok`，失败时追加 `· 失败`。
 *
 * 用户 2026-11-26 圈的截图就是这个形态（耗时在前、token 在后，裸毫秒不缩写）。
 * 曾经改过 `formatDuration`（21.8s）、加过缓存命中率/首字节/耗时分段，
 * 用户逐条否掉（「怎么加一堆文字啊。全部删除」「要看详细肯定是去请求日志看」）——
 * 那些明细日志页详情已有（LogsPage:1212 usageLines / :996 耗时分段），列表不重复。
 *
 * totalTokens 为 null 时省略 token 部分（不写「0 tok」：null 是上游没报）。
 */
private fun recentMeta(r: RequestRecord): String =
    recentMetaLine(
        r.totalTokens.toInt(),
        r.durationMs,
        // 文案与颜色同源：非故障的两类不说「失败」，否则红色降成黄色但字还说失败，自相矛盾。
        status = when {
            r.aborted -> "中止"
            r.localIncomplete -> "排队超时"
            !r.ok -> "失败"
            else -> ""
        },
    )

private fun recentLabel(r: RequestRecord): String {
    val providerLabel = ChannelRegistry.byId(r.provider)?.displayName.orEmpty()
    val niceName = ModelCatalog.entryOf(r.provider, r.model)?.name?.takeIf { it.isNotEmpty() }
        ?: r.model
    // 只显示「渠道 · 模型」。
    //
    // 曾经在开头加过「[组名]」前缀，2026-11-26 用户明确要求去掉
    // （「还原最近请求，不加组名」「按照我圈出来的」）：
    // 组名不属于列表项「找到这条」需要的字段（dev-gate G19 问题零，用户裁决）。
    // 当初加它的理由是「跨组串台」——但用户真正要的是「能在日志里查」，不是在列表里看组名。
    return if (providerLabel.isEmpty()) niceName else providerLabel + " · " + niceName
}

private const val CREDITS_BATCH = 5

private const val CREDITS_BATCH_GAP_MS = 350L

private const val CREDITS_BATCH_TIMEOUT_MS = 30_000L

/** 进 Tab 自动刷额度的最小间隔。 */
private const val CREDITS_AUTO_MIN_AGE_MS = 60_000L

private fun refreshAllCredits(
    context: Context,
    store: AccountStore,
    scope: kotlinx.coroutines.CoroutineScope,
    generation: Long,
    isCurrent: (Long) -> Boolean,
    onProgress: (Int, Int) -> Unit,
    onDone: () -> Unit,
) {
    val targets = store.snapshot().filter { a ->
        a.enabled && com.ribbon.gateway.channel.ChannelRegistry.of(a)?.supportsCredits != false
    }
    if (targets.isEmpty()) {
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("没有可刷新积分的账号")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, "没有可刷新积分的账号", Toast.LENGTH_SHORT)
        onDone()
        return
    }

    val total = targets.size
    val before = store.totalCredits()
    val ok = intArrayOf(0)
    val fail = intArrayOf(0)
    val done = intArrayOf(0)
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)

    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        if (!isCurrent(generation)) {
            onDone()
            return
        }
        val after = store.totalCredits()
        val gained = after - before
        val msg = when {
            fail[0] > 0 && ok[0] == 0 -> "刷新失败：" + fail[0] + " 个账号都没查到额度"
            fail[0] > 0 -> "成功 " + ok[0] + " 个，失败 " + fail[0] + " 个"
            gained > 0.0001 -> "积分已刷新，新增 " + formatCredits(gained)
            else -> "积分已刷新，共 " + formatCredits(after)
        }
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(msg)) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, msg, Toast.LENGTH_SHORT)
        onProgress(total, total)
        onDone()
    }

    fun runBatch(from: Int) {
        if (!isCurrent(generation)) {
            finish()
            return
        }
        if (from >= total) {
            finish()
            return
        }

        val end = minOf(from + CREDITS_BATCH, total)
        val batch = targets.subList(from, end)
        val remain = java.util.concurrent.atomic.AtomicInteger(batch.size)
        val advanced = java.util.concurrent.atomic.AtomicBoolean(false)

        fun advance() {
            if (!advanced.compareAndSet(false, true)) return
            scope.launch {
                delay(CREDITS_BATCH_GAP_MS)
                runBatch(end)
            }
        }

        batch.forEach { a ->
            store.refreshCredits(a) { info ->
                if (info != null) ok[0]++ else fail[0]++
                done[0]++
                onProgress(minOf(done[0], total), total)
                if (remain.decrementAndGet() <= 0) advance()
            }
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            advance()
        }, CREDITS_BATCH_TIMEOUT_MS)
    }

    onProgress(0, total)
    try {
        runBatch(0)
    } catch (t: Throwable) {
        finish()
    }
}

private fun gatewayErrorText(raw: String): String {
    val low = raw.lowercase()
    return when {
        low.contains("startnotallowed") || low.contains("foregroundservice") ->
            "系统不允许 App 在后台启动网关 · 多半是省电或后台运行限制。" +
                "到「设置 → 后台保活」放行后，再点一次启动"
        low.contains("address already in use") || low.contains("eaddrinuse") ||
            low.contains("bind") ->
            "端口被别的应用占用了。到「设置 → 接入设置 → 端口与网络」换一个端口，再点一次启动"
        low.contains("permission") || low.contains("denied") || low.contains("security") ->
            "系统拒绝了这次启动。到「设置 → 后台保活」检查权限后，再点一次启动"
        else ->
            "网关没能启动。常见原因是端口被占用，或系统不允许后台运行；" +
                "到「设置 → 后台保活」检查后，再点一次启动"
    }
}

private fun toggleGateway(context: Context, store: AccountStore) {
    if (GatewayService.isStopping || GatewayService.isStarting) {
        val message = if (GatewayService.isStarting) "网关正在启动，稍后再试" else "网关正在关闭，稍后再试"
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(message)) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, message, Toast.LENGTH_SHORT)
        return
    }
    try {
        if (GatewayService.isRunning) {
            GatewayService.stop(context)
            return
        }
        if (store.size() == 0) {
            if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow("还没有账号，先到「渠道」页登录或导入")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, "还没有账号，先到「渠道」页登录或导入", Toast.LENGTH_SHORT)
            return
        }
        
        GatewayService.start(context)
    } catch (t: Throwable) {
        val reason = t.message ?: t.javaClass.simpleName
        
        com.ribbon.gateway.core.RLog.e("Gate", "控制台：网关启停失败", t)
        val shown = gatewayErrorText(reason)
        if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(shown)) {
            com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
                context, shown, Toast.LENGTH_LONG)
        }
    }
}

private fun copyText(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(label + " 已复制")) com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(context, label + " 已复制", Toast.LENGTH_SHORT)
}

@Composable
private fun introModifier(index: Int, reduceMotion: Boolean, offsetPx: Float): Modifier {
    val progress = remember { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduceMotion && progress.value < 1f) {
            delay(index * 60L)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
            )
        }
    }
    return Modifier.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * offsetPx
    }
}
