package com.ribbon.gateway.ui.screen.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.data.ModelPrefs
import com.ribbon.gateway.data.ModelProbe
import com.ribbon.gateway.data.ModelProbeRunner
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class ModelsPage : WbPage {

    override val title: String = "模型"

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val tokens = consoleTokens()
        val store = remember { AccountStore.get(context) }

        val channels = remember { ChannelRegistry.all() }
        var selectedId by remember(channels) { mutableStateOf(channels.firstOrNull()?.id ?: "") }
        val cache = remember { mutableStateMapOf<String, List<ModelItem>>() }
        var items by remember { mutableStateOf<List<ModelItem>?>(null) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var noAccount by remember { mutableStateOf(false) }
        var reloadKey by remember { mutableIntStateOf(0) }
        // 深度校验状态：probing 期间按钮转「校验中」，禁止重复触发。
        var probing by remember { mutableStateOf(false) }
        var showProbeConfirm by remember { mutableStateOf(false) }
        // 探测进度（已完成/总数），只在 probing 时有意义。
        var probeDone by remember { mutableIntStateOf(0) }
        var probeTotal by remember { mutableIntStateOf(0) }
        // 校验结果/原因，跑完或提前退出都写这里——用户必须看到发生了什么。
        var probeMsg by remember { mutableStateOf("") }
        // 逐模型明细（模型名 + 状态 + 原因），有结果时弹窗按列表展示。
        var probeResults by remember {
            mutableStateOf<List<ModelProbeRunner.ProbeRow>?>(null)
        }
        // 结果版本号：ModelProbe 是 SharedPreferences，不是 Compose 状态，
        // 改完必须靠这个 key 变化触发 remember 重算，否则徽章不会刷新。
        var probeTick by remember { mutableIntStateOf(0) }
        val appContext = context.applicationContext
        // 探测要跑在协程里（串行 + 请求间隔，可能几十秒），必须挂在重组之外的作用域，
        // 否则切 Tab 回来就断了、probing 永远卡在 true。
        val scope = rememberCoroutineScope()

        suspend fun load(force: Boolean) {
            val pid = selectedId
            if (pid.isEmpty()) {
                items = emptyList()
                return
            }
            val cached = cache[pid]
            if (!force && cached != null) {
                items = cached
                error = null
                noAccount = false
                return
            }
            loading = true
            error = null
            noAccount = false
            val result = withContext(Dispatchers.IO) { fetchModels(appContext, store, pid) }
            loading = false
            when (result) {
                is LoadResult.Ok -> {
                    cache[pid] = result.items
                    items = result.items
                }
                is LoadResult.NoAccount -> {
                    items = emptyList()
                    noAccount = true
                }
                is LoadResult.Failed -> {
                    cache.remove(pid)
                    items = emptyList()
                    error = result.detail
                }
            }
        }

        LaunchedEffect(selectedId, reloadKey) { load(force = reloadKey > 0) }

        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = tokens.pageMargin,
                        end = tokens.pageMargin,
                        top = tokens.pageTopSpace,
                        bottom = tokens.gapMd,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    CcText(
                        text = title,
                        style = tokens.title,
                        color = tokens.textPrimary,
                        weight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    CcText(
                        text = subtitle(selectedId, items, loading),
                        style = tokens.label,
                        color = tokens.textSecondary,
                        maxLines = 1,
                        modifier = Modifier.padding(top = tokens.gapXxs),
                    )
                }
                // 「同步」= 重新拉清单（只读，不消耗额度）。
                // 长按 = 深度校验：对每个模型发一次极小真实请求并读流首帧，
                // 把「未开通/欠费/限流」的结论写进 ModelProbe，列表据此标注。
                // 两者分开是因为探测会真的产生调用记录，不能混进普通刷新。
                SyncButton(
                    tokens = tokens,
                    loading = loading || probing,
                    probing = probing,
                    onClick = {
                        if (!loading && !probing) {
                            cache.clear()
                            reloadKey += 1
                        }
                    },
                    onLongClick = {
                        if (!loading && !probing) showProbeConfirm = true
                    },
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = tokens.pageMargin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                channels.forEachIndexed { index, ch ->
                    if (index > 0) Spacer(Modifier.width(tokens.gapSm))
                    ChannelTab(
                        tokens = tokens,
                        text = ch.displayName,
                        selected = ch.id == selectedId,
                        onClick = {
                            if (ch.id != selectedId) {
                                selectedId = ch.id
                                reloadKey = 0
                            }
                        },
                    )
                }
            }
            Spacer(Modifier.height(tokens.cardGap))

            val current = items
            Box(Modifier.fillMaxSize()) {
                when {
                    loading -> CenterHint(tokens, "加载中…")
                    noAccount -> CenterHint(
                        tokens,
                        "「" + channelName(selectedId) + "」还没有账号\n\n" +
                            "到「渠道」页登录或导入后，这里会列出它的模型",
                    )
                    error != null -> CenterHint(
                        tokens,
                        "拉取模型失败\n\n" + error + "\n\n" +
                            "点右上角「刷新」再试一次。如果还是不行，多半是这个号的登录过期了，去「渠道」页重新登录这个号",
                    )
                    current == null || current.isEmpty() -> CenterHint(
                        tokens,
                        "「" + channelName(selectedId) + "」没有返回模型\n\n" +
                            "可能是凭据失效或该渠道不支持",
                    )
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = tokens.pageMargin,
                            end = tokens.pageMargin,
                            bottom = tokens.navSpace + tokens.gapXl,
                        ),
                        verticalArrangement = Arrangement.spacedBy(tokens.cardGap),
                    ) {
                        items(current, key = { it.id }) { item ->
                            val probe = remember(selectedId, item.id, probeTick) {
                                ModelProbe.get(selectedId, item.id)
                            }
                            ModelCard(
                                tokens = tokens,
                                item = item,
                                providerId = selectedId,
                                context = appContext,
                                probe = probe,
                                onToggle = { visible ->
                                    ModelPrefs.setVisible(
                                        appContext,
                                        selectedId + "/" + item.id,
                                        visible,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        // 深度校验确认。**不显示预计消耗**：token 用量取决于上游计费口径，
        // 本地估一个数字既是编的、也会误导用户以为那是账单。只如实说会做什么。
        if (showProbeConfirm) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showProbeConfirm = false },
                title = { androidx.compose.material3.Text("校验模型可用性") },
                text = {
                    androidx.compose.material3.Text(
                        "将对「" + channelName(selectedId) + "」当前列表里的每个模型" +
                            "各发一次极小的真实请求（只问一个字，按实际产出计费），用于确认哪些模型" +
                            "这个号确实能调。\n\n" +
                            "结果会标注在列表里：未开通、欠费、限流的模型名字会压暗并挂徽章，" +
                            "开关仍由你自己决定。\n\n" +
                            "这些请求会真实计入上游的调用与用量。",
                    )
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            showProbeConfirm = false
                            val list = items?.map { it.id } ?: emptyList()
                            // 每一条提前返回都必须给出可见结果，不许静默退出
                            // （用户实测 2026-11-27：点「开始校验」后什么都没发生）。
                            if (list.isEmpty()) {
                                probeMsg = "这个渠道当前没有可校验的模型，先点「同步」拉一次清单"
                                return@TextButton
                            }
                            probing = true
                            probeDone = 0
                            probeTotal = list.size
                            probeMsg = "校验中，请勿离开此页"
                            probeResults = null
                            scope.launch {
                                val outcome = withContext(Dispatchers.IO) {
                                    ModelProbeRunner.run(appContext, selectedId, list) {
                                        probeDone += 1
                                    }
                                }
                                probing = false
                                when (outcome) {
                                    is ModelProbeRunner.Outcome.Done -> {
                                        probeMsg = ModelProbeRunner.summarize(outcome.results)
                                        // 名字取当前列表的可读名，缺省用 id。
                                        val nameOf = items?.associate { it.id to it.name }.orEmpty()
                                        probeResults = outcome.results.map { r ->
                                            ModelProbeRunner.ProbeRow(
                                                name = nameOf[r.model] ?: r.model,
                                                state = r.state,
                                                reason = r.message,
                                            )
                                        }
                                    }
                                    is ModelProbeRunner.Outcome.Stop -> {
                                        probeResults = null
                                        probeMsg = when (outcome.reason) {
                                            ModelProbeRunner.Blocked.NoChannel ->
                                                "找不到「" + channelName(selectedId) + "」这个渠道，请回到「渠道」页确认"
                                            ModelProbeRunner.Blocked.NoAccount ->
                                                "「" + channelName(selectedId) + "」没有可用账号 · 已停用或凭据失效，" +
                                                    "先在「渠道」页把号登好再校验"
                                            ModelProbeRunner.Blocked.EmptyList ->
                                                "这个渠道当前没有可校验的模型"
                                        }
                                    }
                                }
                                // 触发重组，让新结论出现在卡片上
                                probeTick += 1
                            }
                        },
                    ) { androidx.compose.material3.Text("开始校验") }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(
                        onClick = { showProbeConfirm = false },
                    ) { androidx.compose.material3.Text("取消") }
                },
            )
        }

        // 校验中显示进度；结束后由下方弹窗展示汇总与逐模型明细。
        if (probing && probeTotal > 0) {
            Box(
                Modifier.fillMaxWidth().padding(horizontal = tokens.pageMargin),
                contentAlignment = Alignment.Center,
            ) {
                CcText(
                    text = "校验中 " + probeDone + "/" + probeTotal,
                    style = tokens.label,
                    color = tokens.textSecondary,
                )
            }
        }

        // 校验结果弹窗：汇总一句 + 逐模型明细（名字 / 状态 / 原因）。
        if (!probing && probeMsg.isNotEmpty()) {
            val rows = probeResults
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { probeMsg = ""; probeResults = null },
                title = { androidx.compose.material3.Text("校验结果") },
                text = {
                    Column {
                        CcText(
                            text = probeMsg,
                            style = tokens.label,
                            color = tokens.textPrimary,
                        )
                        if (rows != null && rows.isNotEmpty()) {
                            Spacer(Modifier.height(tokens.gapSm))
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 320.dp),
                                verticalArrangement = Arrangement.spacedBy(tokens.gapXs),
                            ) {
                                items(rows) { row ->
                                    ProbeResultRow(tokens, row)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = { probeMsg = ""; probeResults = null },
                    ) {
                        androidx.compose.material3.Text("知道了")
                    }
                },
            )
        }
    }
}

/** 校验结果弹窗里的单行：模型名 + 状态徽章 + 原因。 */
@Composable
private fun ProbeResultRow(tokens: ConsoleTokens, row: ModelProbeRunner.ProbeRow) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CcText(
                text = row.name,
                style = tokens.label,
                color = tokens.textPrimary,
                weight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            WbBadge(
                text = ModelProbeRunner.stateLabel(row.state),
                tone = when (row.state) {
                    ModelProbe.State.OK -> WbBadgeTone.Ok
                    ModelProbe.State.NO_ACCESS, ModelProbe.State.QUOTA -> WbBadgeTone.Bad
                    ModelProbe.State.RATE_LIMITED -> WbBadgeTone.Warn
                    ModelProbe.State.UNCLASSIFIED -> WbBadgeTone.Neutral
                },
                modifier = Modifier.padding(start = tokens.gapXs),
            )
        }
        if (row.reason.isNotEmpty()) {
            CcText(
                text = row.reason,
                style = tokens.label,
                color = tokens.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class ModelItem(
    val id: String,
    val name: String,
    val rateText: String,
    val free: Boolean,
)

private sealed class LoadResult {
    class Ok(val items: List<ModelItem>) : LoadResult()
    object NoAccount : LoadResult()
    class Failed(val detail: String) : LoadResult()
}

private suspend fun fetchModels(ctx: android.content.Context, store: AccountStore, pid: String): LoadResult {
    val snap = store.snapshot()
    val candidates = snap.filter { it.provider == pid && it.enabled }
        .ifEmpty { snap.filter { it.provider == pid } }
        .sortedWith(compareByDescending<com.ribbon.gateway.store.Account> {
            !it.authInvalid && !it.riskActive(System.currentTimeMillis()) && it.credits > 0
        }.thenByDescending { it.credits })
    if (candidates.isEmpty()) return LoadResult.NoAccount
    val catalogTicket = ModelCatalog.beginFetch(pid)
    var lastError: String? = null
    var accountError: String? = null
    for (acc in candidates) {
        try {
            val got = com.ribbon.gateway.store.AccountStore.get(ctx)
                .fetchAndCacheModels(acc)
            if (got.isNotEmpty()) {
                ModelCatalog.putIds(catalogTicket, got)
                return LoadResult.Ok(buildItems(ctx, pid, got))
            }
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
        }
        if (accountError == null) {
            accountError = ChannelErrors.lastFor(pid, acc.uid, ChannelErrors.MODELS)
        }
    }
    val detail = accountError
        ?: ChannelErrors.last(pid, ChannelErrors.MODELS)
        ?: lastError
        ?: "上游返回空列表"
    return LoadResult.Failed(detail)
}

private fun buildItems(
    ctx: android.content.Context,
    pid: String,
    models: List<String>,
): List<ModelItem> {
    // 新接口 fetchModels 只给模型 id（元数据由 ModelCatalog 维护）。
    // 名字与费率此时未知：名字先用 id，费率交给 ModelPrefs 的本地标记。
    val alive = models.filter { id ->
        id.isNotEmpty() && !ModelPrefs.isModelGone(ctx, pid + "/" + id)
    }
    return alive.map { id ->
        val quotaFree = ModelPrefs.isFreeQuota(ctx, "$pid/$id")
        val entry = ModelCatalog.entryOf(pid, id)
        val name = entry?.name?.ifEmpty { id } ?: id
        // 元数据可能缺失（渠道列表接口只给 id）：未知费率不标免费，rateText 留空。
        val creditsText = entry?.credits.orEmpty()
        val free = quotaFree || entry?.isFree == true
        ModelItem(
            id = id,
            name = name,
            rateText = if (creditsText.isNotBlank()) creditsText else if (free) "免费" else "",
            free = free,
        )
    }
}

private fun parseRate(m: JSONObject, quotaFree: Boolean = false): ModelRate {
    val raw = m.optString("credits").trim()
    val hasCjk = raw.any { it.code in 0x4E00..0x9FFF }
    val tagStyle = raw.isNotEmpty() && (hasCjk || raw.endsWith("x", true))

    fun num(s: String): Double? {
        val effective = if (s.contains("→")) s.substringAfterLast("→") else s
        val numeric = effective.removePrefix("x").removePrefix("X")
            .removeSuffix("x").removeSuffix("X").trim()
        return numeric.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    }

    val value = num(raw)
    val zeroRate = value != null && value == 0.0
    val paidRate = value != null && value > 0.0
    val isFree = !paidRate && (quotaFree || m.optBoolean("isFree", false) ||
        m.optBoolean("isFreeCredit", false))
    val free = isFree || zeroRate

    if (raw.isEmpty()) return ModelRate(text = if (isFree) "免费" else "", free = isFree)
    if (tagStyle) return ModelRate(text = raw, free = free)

    val text = when {
        zeroRate -> "免费"
        isFree -> "免费"
        value != null -> "x" + trimNum(value)
        else -> ""
    }
    return ModelRate(text = text, free = free)
}

private class ModelRate(val text: String, val free: Boolean)

private fun trimNum(v: Double): String =
    if (!v.isFinite()) ""
    else if (v == Math.floor(v)) v.toLong().toString()
    else v.toString()

private fun modelComparator(
    hasOrder: Boolean,
    orderOf: Map<String, Int>,
): Comparator<ModelItem> {
    return Comparator { a, b ->
        if (hasOrder) {
            val oa = orderOf[a.id] ?: Int.MAX_VALUE
            val ob = orderOf[b.id] ?: Int.MAX_VALUE
            if (oa != ob) return@Comparator oa.compareTo(ob)
            return@Comparator a.name.compareTo(b.name, ignoreCase = true)
        }
        if (a.free != b.free) return@Comparator if (a.free) -1 else 1
        val ra = rateValue(a.rateText)
        val rb = rateValue(b.rateText)
        if (ra < rb) return@Comparator -1
        if (ra > rb) return@Comparator 1
        val byName = a.name.compareTo(b.name, ignoreCase = true)
        if (byName != 0) return@Comparator byName
        a.id.compareTo(b.id)
    }
}

private fun rateValue(text: String): Double {
    if (text.isEmpty()) return Double.MAX_VALUE
    if (text.contains("免费")) return 0.0
    val normalized = text.substringAfterLast("→").trim()
    val numeric = normalized.removePrefix("x").removePrefix("X")
        .removeSuffix("x").removeSuffix("X").trim()
    val parsed = numeric.toDoubleOrNull()
    return if (parsed != null && parsed.isFinite() && parsed >= 0.0) parsed
    else Double.MAX_VALUE
}

private fun channelName(id: String): String =
    ChannelRegistry.byId(id)?.displayName ?: id

private fun subtitle(id: String, items: List<ModelItem>?, loading: Boolean): String {
    val ch = ChannelRegistry.byId(id)
    val name = ch?.displayName ?: "—"
    if (loading) return "渠道：" + name + " · 加载中…"
    if (items == null) return "渠道：" + name
    // 2026-11-26 用户裁决：副标题统一「渠道：X · N 个模型」。
    // 「由「模型设置」决定（N 个在使用）」与 buddy 的缓存说明长句全删 —— 解释性文字不占展示位。
    return "渠道：" + name + " · " + items.size + " 个模型 · 长按同步可校验"
}

@Composable
private fun ChannelTab(
    tokens: ConsoleTokens,
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .heightIn(min = tokens.touchMin)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Bottom,
    ) {
        CcText(
            text = text,
            style = tokens.label,
            color = if (selected) tokens.textPrimary else tokens.textSecondary,
            weight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(
                start = tokens.gapXs,
                end = tokens.gapXs,
                top = tokens.gapMd,
                bottom = tokens.gapSm,
            ),
        )
        Box(
            Modifier
                .padding(horizontal = tokens.gapXs)
                .width(tokens.touchMin)
                .height(tokens.gapXxs)
                .background(if (selected) tokens.accent else Color.Transparent)
        )
    }
}

/**
 * 同步按钮。
 * - **点击**：重新拉模型清单（只读，不产生调用）
 * - **长按**：深度校验（会真的发请求，所以先弹确认）
 *
 * 两个动作分开，是因为「刷新列表」和「消耗额度探测」是性质不同的操作，
 * 不能合在一个手势里让用户误触。
 */
@Composable
private fun SyncButton(
    tokens: ConsoleTokens,
    loading: Boolean,
    probing: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = WbShapes.continuous(tokens.radiusButton)
    Box(
        Modifier
            .heightIn(min = tokens.touchMin)
            .clip(shape)
            .border(tokens.hairline, tokens.accent.copy(alpha = if (loading) 0.3f else 0.55f), shape)
            .combinedClickable(
                enabled = !loading,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = tokens.gapMd),
        contentAlignment = Alignment.Center,
    ) {
        CcText(
            text = when {
                probing -> "校验中…"
                loading -> "同步中…"
                else -> "同步"
            },
            style = tokens.label,
            color = if (loading) tokens.textTertiary else tokens.accent,
            weight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun ModelCard(
    tokens: ConsoleTokens,
    item: ModelItem,
    providerId: String,
    context: android.content.Context,
    probe: ModelProbe.Result?,
    onToggle: (Boolean) -> Unit,
) {
    val modelKey = providerId + "/" + item.id
    // 已证实不可用（未开通/欠费）的模型强制关并禁用：
    // 不这样做的话用户仍会选中它，然后每次请求白撞一次 401，
    // 而界面只报「失败」不说是权限问题。
    // 【探测结论只做提示，不锁开关 · 2026-11-27 用户实测「关掉怎么就打不开了」】
    //
    // 上一版：判定 NO_ACCESS/QUOTA 时把开关 enabled=false 并强制 checked=false，
    // 用户手动关掉一个模型后，只要探测结果还是"未开通"，就再也点不开 —— 看起来像 bug。
    // 更糟的是探测本身出过错（stream=false 让 CodeArts 全判未开通），
    // 一个可能错的结论却锁死了用户的设置，这是设计错误。
    //
    // 现在：**开关永远可操作，状态完全由用户决定。**
    // 探测结论只用两件事表达：
    //   ① 卡片上的徽章（未开通/欠费/限流）
    //   ② 名字压暗
    // 用户看到徽章后可以自己决定关不关；关了就一直是关的，不会被探测结果覆盖。
    // probe 可空：从没探测过的模型是 null（ModelProbe.get 返回 Result?）。
    val flagged = probe?.state == ModelProbe.State.NO_ACCESS ||
        probe?.state == ModelProbe.State.QUOTA
    // remember 的 key 不再包含 flagged：否则探测结论一变就重置用户的开关状态。
    var checked by remember(modelKey) {
        mutableStateOf(ModelPrefs.isVisible(context, modelKey))
    }

    WbCard() {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                CcText(
                    text = item.name,
                    style = tokens.body,
                    // 已证实不可用的模型：文字压到最弱一级，与「用户主动关闭」区分开
                    color = when {
                        flagged -> tokens.textTertiary
                        checked -> tokens.textPrimary
                        else -> tokens.textTertiary
                    },
                    weight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.rateText.isNotEmpty()) {
                        WbBadge(
                            text = item.rateText,
                            tone = if (item.free) WbBadgeTone.Ok else WbBadgeTone.Neutral,
                            modifier = Modifier.padding(top = tokens.gapXs),
                        )
                    }
                    // 探测结论徽章：只在有明确结论时显示，UNKNOWN/UNCLASSIFIED 不占位
                    val badge = when (probe?.state) {
                        ModelProbe.State.NO_ACCESS -> "未开通" to WbBadgeTone.Bad
                        ModelProbe.State.QUOTA -> "欠费" to WbBadgeTone.Bad
                        ModelProbe.State.RATE_LIMITED -> "限流" to WbBadgeTone.Warn
                        ModelProbe.State.OK -> null
                        else -> null
                    }
                    if (badge != null) {
                        WbBadge(
                            text = badge.first,
                            tone = badge.second,
                            modifier = Modifier.padding(start = tokens.gapXs, top = tokens.gapXs),
                        )
                    }
                }
            }
            Switch(
                checked = checked,
                // 永远可操作：探测结论可能错，不能让它锁死用户的设置
                onCheckedChange = { v ->
                    checked = v
                    onToggle(v)
                },
                modifier = Modifier.padding(start = tokens.gapMd),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = tokens.onAccent,
                    checkedTrackColor = tokens.accent,
                    checkedBorderColor = tokens.accent,
                    uncheckedThumbColor = tokens.textTertiary,
                    uncheckedTrackColor = Color.Transparent,
                    uncheckedBorderColor = tokens.divider,
                ),
            )
        }
    }
}

@Composable
private fun CenterHint(tokens: ConsoleTokens, text: String) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(horizontal = tokens.pageMargin)
            .padding(bottom = tokens.navSpace),
        contentAlignment = Alignment.Center,
    ) {
        CcText(
            text = text,
            style = tokens.label,
            color = tokens.textSecondary,
            align = TextAlign.Center,
        )
    }
}
