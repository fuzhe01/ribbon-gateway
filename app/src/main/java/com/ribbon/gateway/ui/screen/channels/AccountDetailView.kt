package com.ribbon.gateway.ui.screen.channels

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.StLoginDialog
import com.ribbon.gateway.channel.CreditPackage

@Composable
internal fun AccountDetailScreen(
    store: AccountStore,
    uid: String,
    revision: Int,
    onBack: () -> Unit,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current
    val now = rememberNow(intervalMs = 15_000L)

    var accounts by remember(revision) { mutableStateOf(store.snapshot()) }
    val acc = accounts.firstOrNull { it.uid == uid }
    var modelCount by remember(uid) { mutableStateOf<Int?>(null) }
    var dialog by remember { mutableStateOf<DetailAction?>(null) }

    LaunchedEffect(uid) {
        val target = store.snapshot().firstOrNull { it.uid == uid } ?: return@LaunchedEffect
        val ch = ChannelRegistry.of(target) ?: return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching { ch.fetchModels(target) }.getOrNull()
        }
        if (result != null && store.snapshot().any { it.uid == uid }) {
            modelCount = result.size
        }
    }

    if (acc == null) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(WbTheme.dimens.pageMargin),
        ) {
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
            Spacer(Modifier.height(WbTheme.dimens.xl))
            ChText(
                text = "该账号已不在账号池中",
                style = WbTheme.type.body,
                color = WbTheme.colors.textSecondary,
                maxLines = 2,
            )
        }
        return
    }

    val ch = ChannelRegistry.of(acc)
    val refresh: () -> Unit = {
        accounts = store.snapshot()
        onChanged()
    }
    var loginChannel by remember { mutableStateOf<Channel?>(null) }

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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChText(
                        text = acc.nickname,
                        modifier = Modifier.weight(1f),
                        style = WbTheme.type.heading,
                        weight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    ChBadge(
                        text = statusOf(acc, now).text,
                        tone = statusOf(acc, now).tone,
                    )
                }
                ChText(
                    text = ch?.displayName ?: acc.provider,
                    style = WbTheme.type.micro,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.md))
            }
        }

        val identity = identityRows(acc, ch)
        if (identity.isNotEmpty()) {
            item(key = "identity") {
                FieldCard(title = "身份", rows = identity)
            }
        }

        val creditRows = creditRows(acc)
        if (creditRows.isNotEmpty()) {
            item(key = "credits") {
                // 单位空串 = 未知（ZCode 的渠道级常量表达不了账号级的 MCP 次数包，。
                // 卡片标题用中性词「额度」：这里标的是**这张卡片装的是什么**，不是某个数值的单位，
                // 所以「余额」偏窄（还含次数包/积分）、「积分」则会把 ZCode 说成积分（比原 tokens 更错）。
                // 不用 `?: "积分"`：空串不是 null，`?:` 接不住它，会原样显示成空标题。
                FieldCard(title = (ch?.creditUnit).orEmpty().ifEmpty { "额度" }, rows = creditRows)
            }
        }

        val d = acc.creditDetail
        if (d != null) {
            val alive = d.packages.filterNot { isDeadPackage(it, now) }
            val hidden = d.packages.size - alive.size
            items(count = alive.size, key = { index -> "pkg-" + alive[index].name + index }) { index ->
                val p = alive[index]
                val rows = packageRows(p, now)
                if (rows.isNotEmpty()) {
                    FieldCard(
                        title = p.name.ifEmpty { "额度" },
                        rows = rows,
                        progress = packageProgress(p),
                    )
                }
            }
            if (alive.isEmpty()) {
                item(key = "pkg-none") {
                    FieldCard(
                        title = "额度",
                        rows = buildList {
                            add("可用额度" to "无")
                            if (hidden > 0) add("已隐藏" to (hidden.toString() + " 个已过期或用尽的包"))
                        },
                    )
                }
            } else if (hidden > 0) {
                item(key = "pkg-hidden") {
                    FieldCard(
                        title = "其它",
                        rows = listOf("已隐藏" to (hidden.toString() + " 个已过期或用尽的包")),
                    )
                }
            }
        }

        if (modelCount != null) {
            item(key = "models") {
                FieldCard(title = "模型", rows = listOf("可用模型数" to modelCount.toString()))
            }
        }

        item(key = "ops") {
            ChCard {
                ChText(
                    text = "操作",
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textTertiary,
                    weight = FontWeight.Medium,
                    maxLines = 1,
                )
                Spacer(Modifier.height(WbTheme.dimens.xs))
                if (acc.accessToken.isNotEmpty()) {
                    ChRow(
                        title = "复制 token",
                        subtitle = "当前值 " + chMaskToken(acc.accessToken),
                        onClick = {
                            copyToClipboard(context, acc.accessToken)
                            chToast(context, "已复制 token")
                        },
                    )
                    ChDivider()
                }
                if (ch != null && ch.loginKind != Channel.LoginKind.NONE) {
                    ChRow(
                        title = "重新登录",
                        onClick = { loginChannel = ch },
                    )
                    ChDivider()
                }
                ChRow(
                    title = "删除账号",
                    danger = true,
                    onClick = { dialog = DetailAction.Delete },
                )
            }
        }
    }

    dialog?.let { dlg ->
        when (dlg) {
            DetailAction.Delete -> ChDialog(
                title = "删除账号",
                message = "确定删除「" + acc.nickname + "」？",
                confirmText = "删除",
                onConfirm = {
                    store.remove(acc.uid)
                    dialog = null
                    onChanged()
                    onBack()
                },
                onDismiss = { dialog = null },
            )
        }
    }

    loginChannel?.let { c ->
        StLoginDialog(
            channel = c,
            onDismiss = { loginChannel = null },
            onDone = {
                loginChannel = null
                refresh()
            },
        )
    }
}

private sealed class DetailAction {
    data object Delete : DetailAction()
}

@Composable
private fun FieldCard(
    title: String,
    rows: List<Pair<String, String>>,
    progress: Pair<Float, String>? = null,
) {
    ChCard {
        ChText(
            text = title,
            style = WbTheme.type.label,
            color = WbTheme.colors.textTertiary,
            weight = FontWeight.Medium,
            maxLines = 1,
        )
        Spacer(Modifier.height(WbTheme.dimens.xs))
        rows.forEach { (k, v) ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = WbTheme.dimens.xxs),
            ) {
                ChText(
                    text = k,
                    modifier = Modifier.width(ChDim.fieldLabel),
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 1,
                )
                ChText(
                    text = v,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = WbTheme.dimens.sm),
                    style = WbTheme.type.label,
                    color = WbTheme.colors.textPrimary,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        if (progress != null) {
            Spacer(Modifier.height(WbTheme.dimens.xs))
            UsageBar(ratio = progress.first, label = progress.second)
        }
    }
}

@Composable
private fun UsageBar(ratio: Float, label: String) {
    val safe = ratio.coerceIn(0f, 1f)
    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .height(ChDim.barH)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(ChDim.barRadius))
                .background(WbTheme.colors.divider),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(safe)
                    .height(ChDim.barH)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(ChDim.barRadius))
                    .background(WbTheme.colors.accent),
            )
        }
        Spacer(Modifier.height(WbTheme.dimens.xxs))
        ChText(
            text = label,
            style = WbTheme.type.micro,
            color = WbTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}

internal fun identityRows(acc: Account, ch: Channel?): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    if (acc.nickname.isNotEmpty()) rows.add("昵称" to acc.nickname)
    if (acc.uid.isNotEmpty()) rows.add("uid" to acc.uid)
    if (ch != null) rows.add("渠道" to ch.displayName)
    if (acc.enterpriseId.isNotEmpty()) rows.add("企业/组织" to acc.enterpriseId)
    if (acc.expiresAtMs > 0) rows.add("有效期" to chDate(acc.expiresAtMs))
    if (acc.refreshExpiresAtMs > 0) rows.add("refresh 有效期" to chDate(acc.refreshExpiresAtMs))
    return rows
}

internal fun creditRows(acc: Account): List<Pair<String, String>> {
    val d = acc.creditDetail ?: return emptyList()
    val rows = mutableListOf<Pair<String, String>>()
    if (d.cycleTotal != 0.0) rows.add("本周期" to chNumExact(d.cycleTotal))
    if (d.permanentTotal != 0.0) rows.add("永久" to chNumExact(d.permanentTotal))
    if (d.total != 0.0) rows.add("合计" to chNumExact(d.total))
    return rows
}

internal fun packageRows(
    p: Channel.CreditPackage,
    nowMs: Long,
): List<Pair<String, String>> {
    val rows = mutableListOf<Pair<String, String>>()
    val unit = p.unitType?.takeIf { it.isNotEmpty() }?.let { " " + it } ?: ""
    fun num(v: Double) = chNumExact(v) + unit

    val remain = when {
        p.totalRemain != 0.0 -> p.totalRemain
        p.cycleRemain != 0.0 -> p.cycleRemain
        else -> null
    }
    if (remain != null) rows.add("剩余" to num(remain))

    val used = p.usedAmount
    val total = p.totalAmount
    if (used != null && total != null) {
        rows.add("已用" to (num(used) + " / " + num(total)))
    }

    val exp = p.expiredTimeMs
    if (exp != null) {
        rows.add("到期" to chDate(exp))
        val remainMs = exp - nowMs
        val days = remainMs / 86_400_000L
        rows.add(
            "剩余天数" to when {
                remainMs <= 0 -> "已过期"
                days >= 1 -> days.toString() + " 天"
                else -> (remainMs / 3_600_000L).coerceAtLeast(0).toString() + " 小时"
            }
        )
    }
    p.cycleStartMs?.let { rows.add("周期开始" to chDate(it)) }
    p.cycleEndMs?.let { rows.add("周期结束" to chDate(it)) }
    p.packageStatus?.takeIf { it.isNotEmpty() }?.let { rows.add("状态" to it) }
    if (p.poolRemain != 0.0) rows.add("额度池剩余" to num(p.poolRemain))
    if (p.permanent) rows.add("类型" to "永久额度")
    if (!p.active) rows.add("提示" to "该额度未生效")
    return rows
}

internal fun packageProgress(p: Channel.CreditPackage): Pair<Float, String>? {
    val used = p.usedAmount ?: return null
    val total = p.totalAmount ?: return null
    if (total <= 0) return null
    val ratio = (used / total).toFloat()
    val pct = (ratio * 100).toInt().coerceIn(0, 100)
    return ratio to ("已用 " + pct + "%")
}

internal fun isDeadPackage(p: Channel.CreditPackage, nowMs: Long): Boolean {
    val exp = p.expiredTimeMs
    if (exp != null && exp > 0 && nowMs >= exp) return true
    val noRemain = p.totalRemain <= 0.0 && p.cycleRemain <= 0.0
    val ce = p.cycleEndMs
    if (ce != null && ce > 0 && nowMs >= ce && noRemain) return true
    if (noRemain && (p.totalAmount ?: 0.0) > 0.0) return true
    if (!p.active && noRemain) return true
    return false
}

private fun copyToClipboard(context: Context, text: String) {
    runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("workbuddy", text))
    }
}
