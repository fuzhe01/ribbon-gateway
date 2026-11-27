package com.ribbon.gateway.ui.screen.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.data.DailyLogPrefs
import com.ribbon.gateway.data.DailyLogStore
import com.ribbon.gateway.data.DayKey
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.screen.logs.formatTokens

/**
 * 设置 → 每日日志。
 *
 * 数字全部来自真实文件：今天读内存累加，历史读 daily/<day>.json，占用是目录实测。
 *
 * 布局刻意只用 StSection + StRow：
 * 之前把 StMetricRow（自带卡片）塞进 StSection（本身也是卡片），
 * 屏幕上就是卡套卡的一圈黑框；清空按钮用 Danger 实心红又占满整行，
 * 一个低频操作抢走了整页的视觉重心。现在数字走行内并排，按钮走 Secondary。
 */
@Composable
internal fun DailyLogPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var confirmClean by remember { mutableStateOf(false) }
    var hourDialog by remember { mutableStateOf(false) }
    val refresh = version

    val autoClean = remember(refresh) { DailyLogPrefs.autoCleanOn(ctx) }
    val hour = remember(refresh) { DailyLogPrefs.cleanHour(ctx) }
    val today = remember(refresh) { DailyLogStore.rangeStats(1) }
    val last7 = remember(refresh) { DailyLogStore.recentDays(7) }
    val statsBytes = remember(refresh) { DailyLogStore.statsBytes() }
    val lastClean = remember(refresh) { DailyLogPrefs.lastCleanDay() }

    StSubScaffold(
        title = "每日日志",
        desc = "每天落盘汇总，统计永久保留",
        onBack = onBack,
    ) {
        StSection(title = "今天") {
            // 2x2 而不是一行四格：253.2M 这种五六个字符的值在一行四格里
            // 会被挤出屏幕右缘（实测 390dp 屏直接截断）。
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = StSpace.lg, vertical = StSpace.md),
                horizontalArrangement = Arrangement.spacedBy(StSpace.lg),
            ) {
                InlineStat(
                    // 与成功率分母一致：显示有结果的请求数（ok+failed），中止不计入，同屏算得通。
                    label = "有效请求",
                    value = (today.ok + today.failed).toString(),
                    modifier = Modifier.weight(1f),
                )
                InlineStat(
                    label = "成功率",
                    value = if (today.ok + today.failed > 0)
                        String.format(java.util.Locale.US, "%.1f%%", today.successRate)
                    else "—",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = StSpace.lg, vertical = StSpace.md),
                horizontalArrangement = Arrangement.spacedBy(StSpace.lg),
            ) {
                InlineStat(
                    label = "失败",
                    value = today.failed.toString(),
                    modifier = Modifier.weight(1f),
                )
                InlineStat(
                    label = "Token",
                    value = formatTokens(today.tokensTotal.toDouble()),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        StSection(title = "自动落盘") {
            StSwitchRow(
                title = "每天自动落盘",
                hint = "到点把当天汇总写进 daily/，写失败不标记完成，下次再试",
                checked = autoClean,
                onCheckedChange = { on ->
                    DailyLogPrefs.setAutoClean(ctx, on)
                    version++
                },
            )
            StRowGap()
            StRow(
                title = "落盘时刻",
                hint = "避开正在跑的请求",
                value = DailyLogPrefs.cleanHourLabel(ctx),
                onClick = { hourDialog = true },
            )
            StRowGap()
            StRow(
                title = "汇总保留",
                hint = "每日数字永久留存，不含任何正文",
                value = "永久",
            )
        }

        StSection(title = "存储占用") {
            StRow(
                title = "统计",
                hint = "每天的汇总，永久保留",
                value = DailyLogStore.formatSize(statsBytes),
            )
            StRowGap()
            StRow(
                title = "上次落盘",
                value = lastClean.ifEmpty { "尚未落盘" },
            )
        }

        // 操作按钮放卡片外面。
        // 放进 StSection 里就是「卡片一圈描边 + 按钮一圈描边」，两层框套在一起。
        StButton(
            text = "立即落盘汇总",
            onClick = { confirmClean = true },
        )

        if (last7.isNotEmpty()) {
            StSection(title = "每天") {
                last7.forEachIndexed { i, d ->
                    if (i > 0) StRowGap()
                    StRow(
                        title = d.day.takeLast(5),
                        // 成功率分母是 ok+failed，故「次数」也显示有结果的请求数，同屏算得通；
                        // 客户端中止数 = requests-ok-failed，单独标注，不混进成败。
                        hint = (d.ok + d.failed).toString() + " 次 · 失败 " + d.failed +
                            (if (d.requests > d.ok + d.failed) " · 中止 " + (d.requests - d.ok - d.failed) else "") +
                            " · " + formatTokens(d.tokensTotal.toDouble()) + " tok",
                        value = if (d.ok + d.failed > 0)
                            String.format(java.util.Locale.US, "%.1f%%", d.successRate)
                        else "—",
                    )
                }
            }
        }

        StNote("落盘把今天的汇总写进 daily/，已有数字只会取更大值，不会被改小。日志页与请求记录不受影响。")
        Spacer(Modifier.height(StSpace.bottomInset))
    }

    if (hourDialog) {
        StDialogHost(
            spec = StDialogSpec.number(
                title = "落盘时刻",
                desc = "建议放在凌晨，避开正在跑的请求。填小时，24 小时制。",
                current = hour,
                min = 0,
                max = 23,
                onSave = { h ->
                    DailyLogPrefs.setCleanHour(ctx, h)
                    hourDialog = false
                    version++
                },
            ),
            onDismiss = { hourDialog = false },
        )
    }

    if (confirmClean) {
        StDialogHost(
            spec = StDialogSpec.confirm(
                title = "落盘并清空日志",
                message = "会清空日志窗口、请求记录和失败记录；当天的汇总先落盘，不受影响。",
                confirmText = "执行",
                danger = true,
            ) {
                confirmClean = false
                // 落盘失败时 cleanDetail 返回 false 且不标记完成 —— 刻意的：
                // 宁可今天汇总没写进去，也不能把日志清了却漏掉统计。
                val ok = DailyLogStore.cleanDetail()
                if (ok) {
                    GatewayService.clearDetailViews()
                    DailyLogPrefs.setLastCleanDay(ctx, DayKey.today())
                    stToast(ctx, "汇总已落盘，日志已清空")
                } else {
                    stToast(ctx, "汇总落盘失败，本次未执行")
                }
                version++
            },
            onDismiss = { confirmClean = false },
        )
    }
}

/** 行内指标：没有容器、没有描边，只靠字重和字号拉层级。 */
@Composable
private fun InlineStat(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        androidx.compose.material3.Text(
            text = value,
            style = TextStyle(
                fontSize = WbTheme.type.heading.fontSize,
                fontWeight = FontWeight.SemiBold,
                color = WbTheme.colors.textPrimary,
                fontFamily = FontFamily.Monospace,
            ),
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.height(StSpace.xxs))
        androidx.compose.material3.Text(
            text = label,
            style = WbTheme.type.micro,
            color = WbTheme.colors.textTertiary,
            maxLines = 1,
        )
    }
}
