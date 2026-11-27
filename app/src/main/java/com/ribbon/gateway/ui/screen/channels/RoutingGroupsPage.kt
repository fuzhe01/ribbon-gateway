package com.ribbon.gateway.ui.screen.channels

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.store.GroupMember
import com.ribbon.gateway.data.ModelCatalog
import com.ribbon.gateway.store.RoutingGroup
import com.ribbon.gateway.data.RoutingGroups
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class RoutingGroupsPage : WbPage {

    override val title: String get() = "路由组"

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember { AccountStore.get(context) }
        var openGroupId by remember { mutableStateOf<String?>(null) }
        var revision by remember { mutableIntStateOf(0) }

        val groups = remember(revision) { RoutingGroups.all() }

        val current = openGroupId?.let { id -> groups.firstOrNull { it.id == id } }
        androidx.activity.compose.BackHandler(enabled = current != null) {
            openGroupId = null
        }
        if (current != null) {
            GroupDetailScreen(
                store = store,
                group = current,
                onBack = { openGroupId = null },
                onChanged = { revision++ },
            )
        } else {
            GroupListScreen(
                groups = groups,
                onOpen = { openGroupId = it },
                onChanged = { revision++ },
            )
        }
    }
}

@Composable
private fun GroupListScreen(
    groups: List<RoutingGroup>,
    onOpen: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    var creating by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }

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
                    text = "路由组",
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = "多个渠道的模型编成一组，自动切换",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.lg))
            }
        }

        item(key = "title") {
            ChText(
                text = "已有路由组（" + groups.size + "）",
                style = WbTheme.type.label,
                color = WbTheme.colors.textTertiary,
                weight = FontWeight.Medium,
                maxLines = 1,
            )
        }

        if (groups.isEmpty()) {
            item(key = "empty") {
                ChCard {
                    ChText(
                        text = "还没有路由组",
                        style = WbTheme.type.body,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "路由组让客户端只写一个模型名，组内多个渠道自动故障转移。" +
                                "点下方「新建路由组」开始。",
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 4,
                    )
                }
            }
        } else {
            items(count = groups.size, key = { groups[it].id }) { index ->
                GroupRow(
                    group = groups[index],
                    onOpen = { onOpen(groups[index].id) },
                    onToggle = { checked ->
                        val ok = RoutingGroups.setEnabled(context, groups[index].id, checked)
                        if (!ok) {
                            // 写盘失败：内存未改（RoutingGroups.save 已保证写成功才改 cached），
                            // 所以这里既不能记「已启用」也不能刷 UI，只报错。
                            chToast(context, "保存失败，本次" + (if (checked) "启用" else "停用") + "未生效")
                        } else {
                            com.ribbon.gateway.GatewayService.log(
                                "路由组「" + groups[index].displayName + "」已" +
                                        (if (checked) "启用" else "停用")
                            )
                            onChanged()
                        }
                    },
                )
            }
        }

        item(key = "create") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChPrimaryButton(text = "新建路由组", onClick = {
                    newName = ""
                    creating = true
                })
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChText(
                    text = "模型名填 group/组名；停用的组不出现在 /v1/models。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 3,
                )
            }
        }
    }

    if (creating) {
        ChDialog(
            title = "新建路由组",
            message = "组名就是客户端要填的模型名（会加上 group/ 前缀）。",
            confirmText = "创建",
            onConfirm = {
                val name = newName.trim()
                when {
                    name.isEmpty() -> chToast(context, "组名不能为空")
                    name.contains('/') -> chToast(context, "组名不能包含斜杠")
                    name.contains(' ') -> chToast(context, "组名不能包含空格")
                    RoutingGroups.findAny(name) != null -> chToast(context, "已经有同名组了")
                    else -> {
                        val ok = RoutingGroups.upsert(context, RoutingGroup(id = name, name = name))
                        if (!ok) {
                            // 没落盘就不许说「已创建」，也不关弹窗 —— 关掉会让用户以为建好了。
                            chToast(context, "创建失败：配置没能写入磁盘，请检查存储空间后重试")
                        } else {
                            chToast(context, "已创建路由组：group/" + name)
                            creating = false
                            onChanged()
                        }
                    }
                }
            },
            onDismiss = { creating = false },
        ) {
            ChTextField(
                value = newName,
                onValueChange = { newName = it },
                hint = "组名，客户端填 group/这里",
            )
        }
    }
}

@Composable
private fun GroupRow(
    group: RoutingGroup,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    ChCard(onClick = onOpen) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ChText(
                    text = group.displayName,
                    style = WbTheme.type.body,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = group.exposedId + " · " + group.members.size + " 个成员 · " +
                            RoutingGroups.strategyName(group.routeStrategy) +
                            if (group.enabled) "" else " · 已停用",
                    style = WbTheme.type.micro,
                    color = if (group.enabled) WbTheme.colors.textTertiary else WbTheme.colors.warn,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChSwitch(checked = group.enabled, label = group.displayName + " 启用", onCheckedChange = onToggle)
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChChevron()
        }
    }
}

@Composable
private fun GroupDetailScreen(
    store: AccountStore,
    group: RoutingGroup,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    var strategyExpanded by remember { mutableStateOf(false) }
    var expandedMember by remember { mutableStateOf<String?>(null) }
    var capPicker by remember { mutableStateOf<CapPicker?>(null) }
    var addingMembers by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    val orderKey = remember(group.id, group.routeStrategy, group.members) {
        group.members.joinToString("\u0001") {
            it.key + "\u0000" + it.priority + "\u0000" + it.weight
        }
    }
    val previewed = remember(group.id, group.routeStrategy, orderKey) {
        RoutingGroups.previewOrder(group)
    }
    val currentMembers = group.members.associateBy { it.key }
    val ordered = previewed.mapNotNull { currentMembers[it.key] }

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
                        text = "返回",
                        style = WbTheme.type.label,
                        color = WbTheme.colors.textSecondary,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.xs))
                ChText(
                    text = group.displayName,
                    style = WbTheme.type.title,
                    weight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                ChText(
                    text = "对外模型名：" + group.exposedId,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        item(key = "strategy") {
            ChCard {
                if (!strategyExpanded) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            // 热区≥44dp：heightIn 在 clickable 之前。
                            .heightIn(min = WbTheme.dimens.touchMin)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { strategyExpanded = true },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            ChText(
                                text = "路由策略：" + RoutingGroups.strategyName(group.routeStrategy),
                                style = WbTheme.type.body,
                                color = WbTheme.colors.accent,
                                maxLines = 1,
                            )
                            RoutingGroups.STRATEGIES
                                .firstOrNull { it.first == group.routeStrategy }
                                ?.let { s ->
                                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                                    ChText(
                                        text = s.third,
                                        style = WbTheme.type.micro,
                                        color = WbTheme.colors.textTertiary,
                                        maxLines = 3,
                                    )
                                }
                        }
                        ChChevron()
                    }
                } else {
                    ChText(
                        text = "路由策略（选一个）",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.textTertiary,
                        maxLines = 1,
                    )
                    RoutingGroups.STRATEGIES.forEach { item ->
                        val id = item.first
                        val name = item.second
                        val hint = item.third
                        val selected = id == group.routeStrategy
                        StrategyOption(
                            name = name,
                            hint = hint,
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    val ok = RoutingGroups.setStrategy(context, group.id, id)
                                    if (!ok) {
                                        // 未落盘就不能说「已切换」。原地刷新会让界面立刻显示新策略，
                                        // 但磁盘还是旧的 —— 重启后回退，用户会以为改成功了。
                                        chToast(context, "切换失败：配置没能写入磁盘，请检查存储空间后重试")
                                    } else {
                                        com.ribbon.gateway.GatewayService.log(
                                            "路由组「" + group.displayName + "」策略改为「" + name + "」"
                                        )
                                        chToast(context, "已切换到「" + name + "」")
                                        // onChanged 移进成功分支：原写法在 `if (!selected)` 块**之后**，
                                        // 于是「点了已选中的项」（没变更）与「切换失败」两种情况都会刷 UI，
                                        // 产生「弹回旧值」的无意义闪动。
                                        // 注：缓存失效开销可忽略，见 onMove 处现查说明。
                                        onChanged()
                                    }
                                }
                                // 关闭面板与是否保存成功无关：用户点了就该收起，
                                // 失败提示已由上面的 toast 给出。这一行保持无条件。
                                strategyExpanded = false
                            },
                        )
                    }
                }
            }
        }

        if (group.members.isEmpty()) {
            item(key = "members-empty") {
                ChCard {
                    ChText(
                        text = "还没有成员",
                        style = WbTheme.type.body,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(WbTheme.dimens.xxs))
                    ChText(
                        text = "点下方「添加成员」，从「有账号的渠道 × 它们真实拥有的模型」里挑。",
                        style = WbTheme.type.micro,
                        color = WbTheme.colors.warn,
                        maxLines = 3,
                    )
                }
            }
        } else {
            items(count = ordered.size, key = { index -> ordered[index].key }) { index ->
                val m = ordered[index]
                MemberCard(
                    group = group,
                    member = m,
                    index = index,
                    expanded = expandedMember == m.key,
                    onToggleExpand = {
                        expandedMember = if (expandedMember == m.key) null else m.key
                    },
                    onMove = { delta ->
                        val next = m.copy(priority = (m.priority + delta).coerceIn(0, 999))
                        val ok = saveMembers(
                            context, group,
                            group.members.map { if (it.key == m.key) next else it },
                        )
                        // 保存失败不能 onChanged：saveMembers 失败时磁盘与 cached 都还是旧值，
                        // 刷 UI 只会让界面「弹回旧值」——用户看到一次无意义的闪动。
                        // 只在成功分支刷。
                        //
                        // 现查补充（2026-11-26）：onChanged 里如果还连带失效模型缓存，
                        // 那份开销也是可忽略的——`GatewayServer.invalidateModelsCache()`（:650）
                        // 只做 4 个字段清空 + 一次 AtomicInteger 自增，**无 IO、无网络**；
                        // 且 `RoutingGroups.upsert/remove` 内部已无条件调 afterChange()，
                        // 保存失败时缓存早已失效，这里再调一次只是重复清空。
                        // 所以本改动的正当理由**不是**「省一次昂贵失效」，而是「不该刷就别刷」。
                        if (!ok) chToast(context, "保存失败：优先级改动未生效") else onChanged()
                    },
                    onRemove = {
                        val ok = saveMembers(context, group, group.members.filterNot { it.key == m.key })
                        // 同上：没删成就没变更，不刷 UI（理由与上面 onMove 一致：
                        // 缓存失效本身很廉价，问题在于「弹回旧值」的无意义闪动）。
                        if (!ok) chToast(context, "保存失败：成员未删除") else onChanged()
                    },
                    onPickContext = { capPicker = CapPicker(isContext = true, member = m) },
                    onPickOutput = { capPicker = CapPicker(isContext = false, member = m) },
                )
            }
        }

        item(key = "ops") {
            Column {
                Spacer(Modifier.height(WbTheme.dimens.sm))
                ChCard {
                    ChRow(
                        title = "添加成员",
                        subtitle = "从有账号的渠道里挑真实可用的模型",
                        value = "＋",
                        onClick = { addingMembers = true },
                    )
                    ChDivider()
                    ChRow(
                        title = "删除这个组",
                        subtitle = "客户端再请求 " + group.exposedId + " 会变成未知模型",
                        danger = true,
                        onClick = { deleting = true },
                    )
                }
                Spacer(Modifier.height(WbTheme.dimens.md))
                ChText(
                    text = "优先级大的先试；同优先级内按权重随机。",
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 2,
                )
            }
        }
    }

    capPicker?.let { picker ->
        val member = group.members.firstOrNull { it.key == picker.member.key }
        val options = if (picker.isContext) CAP_CONTEXT else CAP_OUTPUT
        val current = when {
            member == null -> 0
            picker.isContext -> member.contextTokens
            else -> member.maxOutputTokens
        }
        ChDialog(
            title = if (picker.isContext) "上下文" else "最大输出",
            confirmText = null,
            discardText = "取消",
            onDismiss = { capPicker = null },
        ) {
            options.forEach { opt ->
                val value = opt.first
                val text = opt.second
                val selected = value == current
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = WbTheme.dimens.xxs)
                        .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
                        .background(if (selected) softAccent(0.12f) else Color.Transparent)
                        // 热区≥44dp：heightIn 在 clickable 之前（原 padding 在前不计入）。
                        .heightIn(min = WbTheme.dimens.touchMin)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            val target = member
                            // 三条路径要分开，原写法把 onChanged 放在 if 之外，
                            // 导致 target == null（根本没保存）与保存失败都刷 UI：
                            //
                            //   target == null → 没调 saveMembers，什么都没变，不该刷
                            //   saveMembers 失败 → 磁盘与 cached 都是旧值，刷了会「弹回旧值」闪动
                            //   保存成功       → 该刷
                            //
                            // capPicker = null 保持在最外层：关弹窗与是否保存成功无关，
                            // 用户已确认输入，失败提示由 toast 给出。
                            if (target != null) {
                                val changed = group.members.map {
                                    if (it.key != target.key) {
                                        it
                                    } else if (picker.isContext) {
                                        it.copy(contextTokens = value)
                                    } else {
                                        it.copy(maxOutputTokens = value)
                                    }
                                }
                                if (saveMembers(context, group, changed)) {
                                    onChanged()
                                } else {
                                    chToast(context, "保存失败：本次上限改动未生效")
                                }
                            }
                            capPicker = null
                        }
                        .padding(
                            horizontal = WbTheme.dimens.md,
                            vertical = WbTheme.dimens.sm,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChText(
                        text = text,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.body,
                        color = if (selected) WbTheme.colors.accent else WbTheme.colors.textPrimary,
                        maxLines = 1,
                    )
                    if (selected) {
                        ChText(
                            text = "已选",
                            style = WbTheme.type.micro,
                            color = WbTheme.colors.accent,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    if (addingMembers) {
        AddMembersDialog(
            store = store,
            group = group,
            onDismiss = { addingMembers = false },
            onDone = {
                addingMembers = false
                onChanged()
            },
        )
    }

    if (deleting) {
        ChDialog(
            title = "删除路由组",
            message = "删掉「" + group.displayName + "」？客户端再请求 " +
                    group.exposedId + " 会变成未知模型。",
            confirmText = "删除",
            onConfirm = {
                val ok = RoutingGroups.remove(context, group.id)
                if (!ok) {
                    // 没删成就不能 onBack：返回上一页会让用户以为删掉了，
                    // 而列表里那条还在（cached 未变），下次进来会疑惑「怎么还在」。
                    chToast(context, "删除失败：配置没能写入磁盘，请检查存储空间后重试")
                } else {
                    deleting = false
                    onChanged()
                    onBack()
                }
            },
            onDismiss = { deleting = false },
        )
    }
}

private data class CapPicker(val isContext: Boolean, val member: GroupMember)

@Composable
private fun StrategyOption(
    name: String,
    hint: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xxs)
            .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
            .background(if (selected) softAccent(0.12f) else Color.Transparent)
            // 热区≥44dp：heightIn 在 clickable 之前。
            .heightIn(min = WbTheme.dimens.touchMin)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = WbTheme.dimens.sm, vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(ChDim.dotOuter)
                .clip(CircleShape)
                .background(if (selected) WbTheme.colors.accent else WbTheme.colors.divider),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    Modifier
                        .size(ChDim.dotInner)
                        .clip(CircleShape)
                        .background(Color.White)
                )
            }
        }
        Spacer(Modifier.width(WbTheme.dimens.md))
        Column(Modifier.weight(1f)) {
            ChText(
                text = name,
                style = WbTheme.type.body,
                color = if (selected) WbTheme.colors.accent else WbTheme.colors.textPrimary,
                maxLines = 1,
            )
            Spacer(Modifier.height(WbTheme.dimens.xxs))
            ChText(
                text = hint,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 3,
            )
        }
    }
}

@Composable
private fun MemberCard(
    group: RoutingGroup,
    member: GroupMember,
    index: Int,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onMove: (Int) -> Unit,
    onRemove: () -> Unit,
    onPickContext: () -> Unit,
    onPickOutput: () -> Unit,
) {
    val chName = ChannelRegistry.byId(member.provider)?.displayName ?: member.provider
    val entry = ModelCatalog.entryOf(member.provider, member.model)
    val displayName = entry?.name?.takeIf { it.isNotBlank() } ?: member.model
    val modelCtx = entry?.maxInputTokens ?: 0
    val modelOut = entry?.maxOutputTokens ?: 0

    ChCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChText(
                text = (index + 1).toString(),
                modifier = Modifier.width(WbTheme.dimens.lg),
                style = WbTheme.type.label,
                color = WbTheme.colors.accent,
                weight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Column(
                Modifier
                    .weight(1f)
                    // 热区≥44dp：heightIn 在 clickable 之前。
                    .heightIn(min = WbTheme.dimens.touchMin)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onToggleExpand() },
            ) {
                // 模型名是这张卡最需要看清的信息，**允许换行而不是截断**
                // （framework-gate 六章一：可换行的地方优先换行，不许单行挤掉）。
                //
                // 宽度量化（360dp 屏，实测 Roboto/Noto 字体）：
                //   中间 Column 可用 = 360 - 16x2(页面) - 16x2(卡padding) - 16(序号) - 44x3(三个按钮)
                //                    = 148.0 dp
                //   "DeepSeek-V4.1-Flash" @ body 15sp = 141.34 dp → 1 行放得下（余量 6.7dp）
                // 但 320dp 窄屏只剩 108.0 dp，141.34 dp 放不下。
                // 所以 maxLines = 2：放得下时仍只占 1 行，放不下时折行而不是切掉半个模型名。
                // overflow 显式给 Ellipsis：折到第 2 行仍超长时才省略（极端长模型名），
                // ChText 默认已是 Ellipsis（ChannelsSupport:129），显式写是为了不依赖它——
                // 若将来默认值被改成 Clip，这行仍然安全。
                // 注意：真正的默认硬切风险在裸 Text()，不是 ChText。
                ChText(
                    text = displayName,
                    style = WbTheme.type.body,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                // 副标题只放**用户要调的配置**：渠道 · 优先级 · 权重。
                // 原始 model id 与倍率移到展开区（技术细节，平时不需要看）。
                //
                // 改前一行塞 5 项，实测 339.53 dp，而可用只有 148.0 dp → 溢出 129%，
                // 其中原始 id（sn-deepseek-v4-1-flash-20250324）一项就占 135.0 dp = 可用宽的 91%，
                // 把「优先级 / 权重」这两个**用户要调的参数**直接挤没了。
                // 改后 3 项实测 134.61 dp → 放得下（余量 13.4 dp）。
                //
                // 「优先级」简写为 P 前缀：省 2 个汉字宽（44.42 → 20.86 dp），
                // 语义由下面的内容不变保证——这是同一个值，只是换个更短的写法。
                ChText(
                    text = buildString {
                        append(chName)
                        append(" · P")
                        append(member.priority)
                        append(" · 权重 ")
                        append(member.weight)
                    },
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ChIconButton(
                icon = Icons.Filled.KeyboardArrowUp,
                contentDescription = "提高优先级",
                onClick = { onMove(10) },
            )
            ChIconButton(
                icon = Icons.Filled.KeyboardArrowDown,
                contentDescription = "降低优先级",
                onClick = { onMove(-10) },
            )
            ChIconButton(
                icon = Icons.Filled.Close,
                contentDescription = "移除成员",
                onClick = onRemove,
                tint = WbTheme.colors.bad,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            ChDivider()
            ChRow(
                title = "上下文",
                subtitle = if (member.contextTokens == 0) {
                    if (modelCtx > 0) "跟随模型 · 上游值 " + chCapacity(modelCtx) else "跟随模型 · 上游未给"
                } else {
                    // 与下面「最大输出」不同：那个值经 GatewayServer 的 budget 计算写进请求体
                    // max_tokens，真的改变发出去的内容；本值只用于对外 /v1/models 的
                    // maxInputTokens 声明与缓存指纹，**不裁剪 messages**
                    // （normalizeMessageRoles 只改 role 不动长度）。
                    // 两个档位并排且外观一致，不写清楚用户会以为选 1M 就能发 1M 历史。
                    // 不做裁剪的理由：本机没有各模型 tokenizer，按字符估 token 会变成猜值兜底；
                    // 真超限时上游返回 context_length_exceeded，那是明确错误，好过静默丢历史。
                    "用户指定 · 仅对外声明，不裁剪实际发送内容"
                },
                value = if (member.contextTokens == 0) {
                    if (modelCtx > 0) chCapacity(modelCtx) else "—"
                } else {
                    chCapacity(member.contextTokens)
                },
                onClick = onPickContext,
            )
            ChRow(
                title = "最大输出",
                // 2026-11-26 用户裁决回滚：上游目录报的输出上限不准（GLM-5.4 报 32K，实际能出更多），
                // 拿它钳用户的 256K 再写「实发 32K」是替错误数据打包票。网关侧 minOf 钳制已同步删除，
                // 用户指定多少就发多少；真超限由上游报错，好过本地静默改小。
                subtitle = if (member.maxOutputTokens == 0) {
                    if (modelOut > 0) "跟随模型 · 上游值 " + chCapacity(modelOut) else "跟随模型 · 上游未给"
                } else {
                    "用户指定 · 按指定发送"
                },
                value = if (member.maxOutputTokens == 0) {
                    if (modelOut > 0) chCapacity(modelOut) else "—"
                } else {
                    chCapacity(member.maxOutputTokens)
                },
                onClick = onPickOutput,
            )
            // 2026-11-26 用户裁决删除：展开区不再显示「上游模型 id · 倍率」行。
            // 排障要看真实 id 去日志页的请求详情（那里有完整请求体），不在配置页堆技术细节。
        }
    }
}

@Composable
private fun AddMembersDialog(
    store: AccountStore,
    group: RoutingGroup,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var channels by remember {
        mutableStateOf<List<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>>>(emptyList())
    }
    var failures by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var pending by remember { mutableStateOf<List<GroupMember>>(emptyList()) }
    var expandedChannel by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(group.id) {
        val accounts = store.snapshot().filter { it.enabled }
        if (accounts.isEmpty()) {
            loadError = "先去「渠道」页登录至少一个账号，才能添加成员。"
            loading = false
            return@LaunchedEffect
        }
        val result = withContext(Dispatchers.IO) {
            val out = mutableListOf<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>>()
            val bad = mutableListOf<Pair<String, String>>()
            runCatching {
                // 【并发拉取 · 2026-11-27 用户实测「有时候很快，有时候慢的很」】
                // 原实现是 for 串行：17 个渠道一个接一个，每个渠道内部还要逐个账号试到成功。
                // 只要有一两个渠道响应慢（读超时最长 300s），整个弹窗就卡在那两个上，
                // 其余渠道几百毫秒就回来了也只能排队等 —— 这就是"忽快忽慢"的全部原因。
                //
                // 耗时全在网络等待、不在 CPU，所以并发是正解：总耗时从 Σ 变成 max。
                // 用 map + awaitAll 而不是边发边按序 await：后者虽然也是并发发出，
                // 但只要第一个慢，后面的结果就取不出来。
                //
                // 并发度 6：不是无限。同一上游的多台号同时打太多会触发风控，
                // 反而更慢甚至封号；6 足够让常见十余个渠道在一轮内完成。
                val groups = accounts.groupBy { it.provider }.entries.toList()
                val sem = Semaphore(6)
                val results = coroutineScope {
                    groups.map { entry ->
                        async(Dispatchers.IO) {
                            sem.withPermit { loadOneChannel(entry.key, entry.value, store) }
                        }
                    }.awaitAll()
                }
                for (r in results) {
                    if (r.first != null) {
                        // Quad.first 自带类型 Pair<String, LinkedHashMap<...>>?，
                        // 直接加进 out；再 `to` 一次会拼成嵌套 Pair 而类型不匹配。
                        out.add(r.first!!)
                    } else {
                        bad.add(r.third!! to r.fourth!!)
                    }
                }
            }.onFailure { e ->
                loadError = "读取模型表时发生未知错误（" +
                        (e.message ?: e.javaClass.simpleName) + "）"
            }
            out to bad
        }
        channels = result.first
        failures = result.second
        loading = false
    }

    ChDialog(
        title = "添加成员",
        message = "点渠道名展开模型列表，点模型行可多选，最后点「添加」。" +
                "行尾是上游倍率（免费显示「免费」，上游没给就不显示）。",
        confirmText = if (pending.isEmpty()) "添加" else "添加 " + pending.size + " 个",
        discardText = "关闭",
        onConfirm = {
            if (pending.isEmpty()) {
                chToast(context, "先选至少一个模型")
            } else {
                val cur = RoutingGroups.findAny(group.id)
                if (cur != null) {
                    val merged = cur.members + pending.filter { m ->
                        cur.members.none { it.key == m.key }
                    }
                    val ok = RoutingGroups.upsert(context, cur.copy(members = merged))
                    if (!ok) {
                        // 没落盘就不 onDone（不关弹窗）：关掉会让用户以为成员加上了。
                        chToast(context, "添加失败：配置没能写入磁盘，请检查存储空间后重试")
                    } else {
                        com.ribbon.gateway.GatewayService.log(
                            "路由组「" + cur.displayName + "」新增 " + pending.size + " 个成员：" +
                                    pending.joinToString("、") { it.provider + "/" + it.model }
                        )
                        onDone()
                    }
                } else {
                    onDone()
                }
            }
        },
        onDismiss = onDismiss,
    ) {
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.CircularProgressIndicator(
                    modifier = Modifier.size(ChDim.spinnerLg),
                    strokeWidth = ChDim.spinnerStroke,
                    color = WbTheme.colors.textSecondary,
                )
                Spacer(Modifier.width(WbTheme.dimens.sm))
                ChText(
                    text = "正在读取各渠道的模型表…",
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
            }
            return@ChDialog
        }
        val err = loadError
        if (err != null) {
            ChText(
                text = err,
                style = WbTheme.type.label,
                color = WbTheme.colors.warn,
                maxLines = 5,
            )
            return@ChDialog
        }
        if (channels.isEmpty()) {
            ChText(
                text = "没能读到任何渠道的模型表。\n\n" +
                        "· 去「渠道」页确认账号还在、没被全部停用；\n" +
                        "· 打开网关后重试 —— 模型表要真的连上上游才能拉到。",
                style = WbTheme.type.label,
                color = WbTheme.colors.warn,
                maxLines = 6,
            )
            return@ChDialog
        }

        channels.forEach { entryOfChannel ->
            val chName = entryOfChannel.first
            val models = entryOfChannel.second
            val provider = providerOf(chName)
            val isOpen = expandedChannel == chName
            Row(
                Modifier
                    .fillMaxWidth()
                    // 热区≥44dp：heightIn 在 clickable 之前。
                    .heightIn(min = WbTheme.dimens.touchMin)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { expandedChannel = if (isOpen) null else chName }
                    .padding(vertical = WbTheme.dimens.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChChevron(modifier = Modifier.width(WbTheme.dimens.lg), down = isOpen)
                ChText(
                    text = chName + " · " + models.size + " 个模型",
                    modifier = Modifier.weight(1f),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textSecondary,
                    maxLines = 1,
                )
            }
            if (isOpen) {
                models.forEach { (model, entry) ->
                    val already = group.members.any {
                        it.provider == provider && it.model == model
                    }
                    val chosen = pending.any { it.provider == provider && it.model == model }
                    ModelPickRow(
                        displayName = entry.name,
                        rawId = model,
                        rate = rateText(entry),
                        already = already,
                        chosen = chosen,
                        onClick = {
                            if (!already) {
                                val m = GroupMember(provider, model, priority = 100, weight = 1)
                                pending = if (chosen) {
                                    pending.filterNot { it.provider == provider && it.model == model }
                                } else {
                                    pending + m
                                }
                            }
                        },
                    )
                }
            }
        }

        if (failures.isNotEmpty()) {
            Spacer(Modifier.height(WbTheme.dimens.md))
            ChText(
                text = "以下渠道没读到模型：" +
                        failures.joinToString("；") { it.first + "（" + it.second + "）" } +
                        "\n\n可先在「渠道」页点「刷新」确认账号可用，再回来重试；" +
                        "凭据失效的号需要重新登录。",
                style = WbTheme.type.micro,
                color = WbTheme.colors.warn,
                maxLines = 8,
            )
        }
    }
}

private fun providerOf(displayName: String): String =
    ChannelRegistry.all().firstOrNull { it.displayName == displayName }?.id ?: displayName

@Composable
private fun ModelPickRow(
    displayName: String,
    rawId: String,
    rate: String?,
    already: Boolean,
    chosen: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = WbTheme.dimens.xxs)
            .clip(RoundedCornerShape(WbTheme.dimens.radiusCard))
            .background(if (chosen) softAccent(0.12f) else Color.Transparent)
            // 热区≥44dp：heightIn 在 clickable 之前（同类缺陷，lead 清单未列，穷举补修）。
            .heightIn(min = WbTheme.dimens.touchMin)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = WbTheme.dimens.xs, vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            ChText(
                text = displayName + if (already) "（已添加）" else "",
                style = WbTheme.type.label,
                color = if (already) WbTheme.colors.textTertiary else WbTheme.colors.textPrimary,
                maxLines = 1,
            )
            Spacer(Modifier.height(WbTheme.dimens.xxs))
            ChText(
                text = rawId,
                style = WbTheme.type.micro,
                color = WbTheme.colors.textTertiary,
                maxLines = 1,
            )
        }
        if (rate != null) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChText(
                text = rate,
                style = WbTheme.type.micro,
                color = if (rate.startsWith("免费")) {
                    WbTheme.colors.ok
                } else {
                    WbTheme.colors.textTertiary
                },
                maxLines = 1,
            )
        }
        if (chosen) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            ChText(
                text = "已选",
                style = WbTheme.type.micro,
                color = WbTheme.colors.accent,
                maxLines = 1,
            )
        }
    }
}

private val CAP_CONTEXT = listOf(
    0 to "跟随模型（上游值）", 32000 to "32K", 64000 to "64K", 128000 to "128K",
    200000 to "200K", 256000 to "256K", 400000 to "400K", 1000000 to "1M",
)

private val CAP_OUTPUT = listOf(
    0 to "跟随模型（上游值）", 8000 to "8K", 16000 to "16K", 32000 to "32K",
    64000 to "64K", 128000 to "128K", 256000 to "256K",
)

private fun rateText(entry: ModelCatalog.Entry?): String? {
    if (entry == null) return null
    if (entry.isFree) return "免费"
    val c = entry.credits
    if (c.isEmpty()) return null
    return if (c == "x0" || c == "x0.0" || c == "x0.00") "免费" else c
}

/**
 * 成员级编辑（改优先级 / 删成员 / 改上下文与输出上限）的统一出口。
 *
 * **返回是否真的落盘成功**：它内部走 upsert → RoutingGroups.save，
 * 写盘失败时 upsert 返回 false 且 cached 未改，调用方必须据此提示，
 * 否则用户看到列表变了（其实没变）、重启后又回退，会以为软件有 bug。
 *
 * `findAny` 返回 null（组已不存在）时返回 false —— 那同样是「没做成」。
 */
private fun saveMembers(
    context: android.content.Context,
    group: RoutingGroup,
    members: List<GroupMember>,
): Boolean {
    val cur = RoutingGroups.findAny(group.id) ?: return false
    return RoutingGroups.upsert(context, cur.copy(members = members))
}

/**
 * 读取单个渠道的模型表。
 *
 * 从「添加成员」弹窗的加载循环里抽出来的：原先那段是串在 for 里的，
 * 要并发就必须先成为独立可调用单元。抽出后行为逐行保持原样（缓存判断、
 * 跳过不可用凭据、逐账号试到成功），只把「写 out/bad 两个外部列表」改成返回值。
 *
 * @return (成功: (渠道名, 模型表)?, 失败: (渠道名, 原因)?) —— 二者必有一个非 null
 */
private suspend fun loadOneChannel(
    provider: String,
    list: List<com.ribbon.gateway.data.Account>,
    store: com.ribbon.gateway.data.AccountStore,
): Quad<Pair<String, LinkedHashMap<String, ModelCatalog.Entry>>?, LinkedHashMap<String, ModelCatalog.Entry>?, String?, String?> {
    var okName: String? = null
    var okModels: LinkedHashMap<String, ModelCatalog.Entry>? = null
    var badName: String? = null
    var badReason: String? = null
    run {
            val chName = ChannelRegistry.byId(provider)?.displayName ?: provider
            val ch = ChannelRegistry.byId(provider)
            val models = LinkedHashMap<String, ModelCatalog.Entry>()
            var fail: String? = null
            if (ch == null) {
                fail = "未注册该渠道"
            } else {
                val fresh = ModelCatalog.isFresh(provider)
                val cached = if (fresh) ModelCatalog.entriesOf(provider) else emptyMap()
                if (cached.isNotEmpty()) {
                    models.putAll(cached)
                    list.forEach { it.knownModels = models.keys.toMutableSet() }
                } else {
                    var fetched: List<org.json.JSONObject> = emptyList()
                    var lastErr: String? = null
                    var anySucceeded = false
                    val catalogTicket = ModelCatalog.beginFetch(provider)
                    for (a in list) {
                        // 凭据不可用的号不要拿去发请求 —— 隔离中 / AT 已过期 / 空 token 的号
                        // 发出去必然失败，白烧一次上游调用，还可能把失败原因记到这个号头上。
                        // 这里必须在 runCatching **之前**跳过：放进去只是多一条失败记录，
                        // 而且会污染 lastErr（真正的原因被无关失败盖掉）。
                        if (!store.isCredentialUsable(a)) continue
                        val r = runCatching {
                            ch.fetchModels(a)
                        }
                        if (r.isSuccess) {
                            anySucceeded = true
                            val got = r.getOrNull().orEmpty()
                            if (got.isNotEmpty()) {
                                fetched = got
                                break
                            }
                        } else {
                            lastErr = r.exceptionOrNull()?.let {
                                it.message ?: it.javaClass.simpleName
                            }
                        }
                    }
                    if (fetched.isNotEmpty()) {
                        ModelCatalog.put(catalogTicket, fetched)
                        fetched.forEach { m ->
                            val id = m.optString("id")
                            if (id.isNotEmpty()) {
                                models[id] = ModelCatalog.Entry(
                                    name = m.optString("name").ifEmpty { id },
                                    credits = m.optString("credits"),
                                    isFree = m.optBoolean("isFree", false),
                                    maxInputTokens = m.optInt("maxInputTokens", 0),
                                    maxOutputTokens = m.optInt("maxOutputTokens", 0),
                                )
                            }
                        }
                        if (models.isNotEmpty()) {
                            list.forEach { it.knownModels = models.keys.toMutableSet() }
                        }
                    } else {
                        val stale = ModelCatalog.entriesOf(provider)
                        if (stale.isNotEmpty()) {
                            models.putAll(stale)
                        } else {
                            list.forEach { a ->
                                a.knownModels?.forEach { mid ->
                                    models.putIfAbsent(
                                        mid,
                                        ModelCatalog.Entry(mid, "", false),
                                    )
                                }
                            }
                        }
                        if (models.isEmpty()) {
                            fail = when {
                                lastErr != null -> lastErr
                                anySucceeded -> "上游没有返回任何模型"
                                else -> "所有账号都没拉到模型"
                            }
                        }
                    }
                }
            }
            if (models.isNotEmpty()) { okName = chName; okModels = models }
            else { badName = chName; badReason = fail ?: "无可用模型" }
    }
    return Quad(
        if (okName != null && okModels != null) okName!! to okModels!! else null,
        okModels,
        badName,
        badReason,
    )
}

/** 四元组，避免为一个内部返回值新建 data class 污染公共命名空间。 */
private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
