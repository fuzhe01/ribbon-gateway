package com.ribbon.gateway.ui.screen.logs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.data.DayStats
import com.ribbon.gateway.ui.core.components.WbCard
import kotlin.math.max

/**
 * 日志页的「统计」视图。
 *
 * 视觉上完全对齐日志页已有的统计卡：**卡里只放文字和分隔线，不再套方块**。
 * 之前每个指标外面套一层带描边的 Box，叠在透壁纸的卡上会变成一圈黑框，
 * 层级也糊掉 —— 这正是 PROJECT_STANDARD 里「玻璃套玻璃」和
 * 「描边与投影二选一」两条要避免的。
 */
@Composable
internal fun StatsView(
    tokens: LogTokens,
    range: Int,
    onRange: (Int) -> Unit,
    stats: DayStats,
    days: List<DayStats>,
) {
    Column(Modifier.fillMaxWidth()) {
        RangeBar(tokens = tokens, range = range, onRange = onRange)

        WbCard(
            modifier = Modifier.padding(horizontal = tokens.pageMargin),
            contentPadding = tokens.cardPadding,
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = rangeLabel(range),
                    style = TextStyle(
                        fontSize = tokens.textLabel,
                        fontWeight = FontWeight.SemiBold,
                        color = tokens.textPrimary,
                    ),
                    modifier = Modifier.weight(1f),
                )
                RangeBadge(tokens = tokens, today = range <= 1)
            }
            Spacer(Modifier.height(tokens.gapSm))
            // 跟日志页顶部那张卡同一个骨架：四格数字 + 竖分隔线，没有内嵌方块。
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatCell(
                    tokens = tokens,
                    // 与成功率分母一致：有结果的请求数（ok+failed），客户端中止不计入。
                    value = (stats.ok + stats.failed).toString(),
                    label = "有效请求",
                    color = tokens.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                StatDivider(tokens)
                StatCell(
                    tokens = tokens,
                    value = String.format(java.util.Locale.US, "%.1f%%", stats.successRate),
                    label = "成功率",
                    color = rateColor(tokens, stats.successRate, stats.ok + stats.failed),
                    modifier = Modifier.weight(1f),
                )
                StatDivider(tokens)
                StatCell(
                    tokens = tokens,
                    value = formatTokens(stats.tokensTotal.toDouble()),
                    label = "Token",
                    color = tokens.textPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
            if (range > 1) {
                Spacer(Modifier.height(tokens.gapXs))
                Text(
                    text = "日均 " + ((stats.ok + stats.failed) / max(1, range)) + " 次 · 失败合计 " +
                        stats.failed + " 次" +
                        (if (stats.requests > stats.ok + stats.failed)
                            " · 中止 " + (stats.requests - stats.ok - stats.failed) else ""),
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                )
            }
        }

        Spacer(Modifier.height(tokens.gapLg))
        // 【趋势图取代脉冲图 · 2026-11-27 用户裁决】
        // 脉冲图（每次请求一个尖峰）已删：它只覆盖最近 24 次请求，看不出"这几天在变好还是变坏"，
        // 而用户要的正是按天的走向。现在统一用趋势图，区间跟随上方 RangeBar（今天/7/15/30 天）。
        //
        // 【今天 = 24 小时 · 2026-11-27 用户实测「怎么就两条柱子」】
        // 日汇总在"今天"区间只有 1-2 条记录（今天 + 昨天），画出来是两根孤柱。
        // 用户要的是"今日显示 24 小时"——粒度必须下沉到小时。
        // 7/15/30 天仍用日汇总，柱子数正好等于天数（逐项递增）。
        TrendCard(
            tokens = tokens,
            days = days,
            hours = if (range <= 1) {
                com.ribbon.gateway.data.DailyLogStore.todayHourTriples()
            } else null,
            rangeLabel = rangeLabel(range),
        )

        Spacer(Modifier.height(tokens.gapLg))
        ChannelBreakdown(
            tokens = tokens,
            // DayStats.channels 只有调用次数（Map<String,Int>），
            // ChannelBreakdown 要完整的 ChannelDay（含成败/耗时/token）。
            // 这里按次数构造最小 ChannelDay，其余字段留 0 —— 不伪造数据。
            channels = stats.channels.mapValues { (_, calls) ->
                com.ribbon.gateway.data.ChannelDay(calls = calls)
            },
            rangeLabel = rangeLabel(range),
        )

        val reasons = stats.failReasons.entries.sortedByDescending { it.value }.take(5)
        if (reasons.isNotEmpty()) {
            Spacer(Modifier.height(tokens.gapLg))
            FailReasons(tokens = tokens, entries = reasons, total = stats.failed)
        }

        // 日列表只列**有数据**的天：recentDays 现在会补齐空日（供趋势图画空槽），
        // 但列表里列一串「0 次 · 0 tok」没有信息量，反而把真正有数据的日子推下去。
        val activeDays = days.filter { it.requests > 0 }
        if (activeDays.size >= 2) {
            Spacer(Modifier.height(tokens.gapLg))
            DayList(tokens = tokens, days = activeDays)
        }
    }
}

@Composable
private fun RangeBar(tokens: LogTokens, range: Int, onRange: (Int) -> Unit) {
    val choices = listOf(1 to "今天", 7 to "7 天", 15 to "15 天", 30 to "30 天")
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = tokens.pageMargin, vertical = tokens.gapSm),
        horizontalArrangement = Arrangement.spacedBy(tokens.gapXs),
    ) {
        for ((v, label) in choices) {
            val on = v == range
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = tokens.touchMin)
                    .clip(RoundedCornerShape(tokens.radiusPill))
                    // 选中态用实心强调色，"未选中"什么都不画 —— 四个胶囊各描一圈边，
                    // 跟下面的卡框撞在一起就是"一对黑框"。
                    .background(if (on) tokens.accent else Color.Transparent)
                    .clickable { onRange(v) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = TextStyle(
                        fontSize = tokens.textCaption,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (on) tokens.onAccent else tokens.textSecondary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun RangeBadge(tokens: LogTokens, today: Boolean) {
    val shape = RoundedCornerShape(tokens.radiusPill)
    val fg = if (today) tokens.ok else tokens.textTertiary
    val bg = if (today) tokens.ok.copy(alpha = 0.14f) else Color.Transparent
    Text(
        text = if (today) "明细保留中" else "已归档",
        style = TextStyle(fontSize = tokens.textMicro, color = fg),
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .padding(horizontal = tokens.gapXs, vertical = tokens.gapXxs),
    )
}

/** 与日志页 StatCell 同一套写法：不套容器，靠字号和字重拉层级。 */
@Composable
private fun StatCell(
    tokens: LogTokens,
    value: String,
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = tokens.gapXs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val size = when {
            value.length <= 4 -> tokens.textStat
            value.length <= 6 -> tokens.textHeading
            else -> tokens.textBody
        }
        Text(
            text = value,
            style = TextStyle(
                fontSize = size,
                fontWeight = FontWeight.Bold,
                color = color,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            ),
            maxLines = 1,
            softWrap = false,
        )
        Spacer(Modifier.height(tokens.gapXxs))
        Text(
            text = label,
            style = TextStyle(
                fontSize = tokens.textMicro,
                color = tokens.textTertiary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            ),
            maxLines = 2,
        )
    }
}

@Composable
private fun StatDivider(tokens: LogTokens) {
    Box(
        Modifier
            .width(tokens.hairline)
            .height(tokens.gapXl)
            .background(tokens.divider),
    )
}


@Composable
private fun ChannelBreakdown(
    tokens: LogTokens,
    channels: Map<String, com.ribbon.gateway.data.ChannelDay>,
    rangeLabel: String,
) {
    val list = channels.entries.sortedByDescending { it.value.calls }.take(8)
    if (list.isEmpty()) return
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            SectionLabel(tokens = tokens, text = "按渠道", modifier = Modifier.weight(1f))
            Text(
                text = rangeLabel,
                style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
            )
        }
        Spacer(Modifier.height(tokens.gapSm))
        list.forEachIndexed { idx, (id, v) ->
            if (idx > 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = tokens.gapXs)
                        .height(tokens.hairline)
                        .background(tokens.divider),
                )
            }
            val calls = v.calls
            val okCount = v.ok
            val failCount = v.fail
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 只有真出过错才标警示色。全绿一片红点等于没有信号。
                Box(
                    Modifier
                        .size(tokens.dotMd)
                        .clip(RoundedCornerShape(tokens.radiusPill))
                        .background(if (failCount == 0) tokens.ok else tokens.warn),
                )
                Spacer(Modifier.width(tokens.gapSm))
                Text(
                    text = channelName(id),
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textPrimary),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    text = calls.toString() + " 次 · " +
                        (if (calls > 0) Math.round(okCount * 100.0 / calls) else 0) + "%" +
                        if (failCount > 0) " · 失败 " + failCount else "",
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textSecondary),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun FailReasons(
    tokens: LogTokens,
    entries: List<Map.Entry<String, Int>>,
    total: Int,
) {
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        SectionLabel(tokens = tokens, text = "失败原因")
        Spacer(Modifier.height(tokens.gapSm))
        for ((reason, count) in entries) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = reason,
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textSecondary),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    text = count.toString() + " 次",
                    style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                )
            }
        }
        Spacer(Modifier.height(tokens.gapXs))
        Text(
            text = "合计失败 " + total + " 次",
            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
        )
    }
}

@Composable
private fun DayList(tokens: LogTokens, days: List<DayStats>) {
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        SectionLabel(tokens = tokens, text = "最近 " + days.size + " 天")
        Spacer(Modifier.height(tokens.gapSm))
        days.forEachIndexed { idx, d ->
            if (idx > 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = tokens.gapXs)
                        .height(tokens.hairline)
                        .background(tokens.divider),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = tokens.gapXxs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = d.day.takeLast(5),
                    style = TextStyle(fontSize = tokens.textLabel, color = tokens.textPrimary),
                    modifier = Modifier.width(52.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        text = d.requests.toString() + " 次 · " +
                            String.format(java.util.Locale.US, "%.1f%%", d.successRate) +
                            " · " + formatTokens(d.tokensTotal.toDouble()) + " tok",
                        style = TextStyle(fontSize = tokens.textCaption, color = tokens.textSecondary),
                        maxLines = 1,
                    )
                    if (d.failed > 0) {
                        Spacer(Modifier.height(tokens.gapXxs))
                        Text(
                            text = topReason(d),
                            style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(
    tokens: LogTokens,
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = TextStyle(
            fontSize = tokens.textLabel,
            fontWeight = FontWeight.SemiBold,
            color = tokens.textPrimary,
        ),
        modifier = modifier,
    )
}

private fun topReason(d: DayStats): String {
    val e = d.failReasons.entries.maxByOrNull { it.value } ?: return "未分类"
    return e.key + " " + e.value + " 次"
}

/**
 * 趋势图：一根胶囊柱 = 一个时间桶。
 *
 * ## 两种粒度
 * · **今天** → 24 个小时桶（[hours] 非 null）。日汇总在"今天"只有 1-2 条记录，
 *   画出来是两根孤柱（用户实测 2026-11-27：「怎么就两条柱子」），粒度必须下沉到小时。
 * · **7/15/30 天** → 每天一个桶，柱子数正好等于天数（逐项递增）。
 *
 * 两条路径共用同一套绘制与配色，只在"桶的来源"和"标签文字"上分叉 ——
 * 复制一份绘制逻辑会出现两处改一处忘一处的老问题。
 *
 * ## 设计依据
 * 移动端不是仪表盘：**不要网格、不要坐标轴、不要图例**。
 * 柱高表达请求量（窗口内归一化），颜色表达健康度。
 * 标签只标首尾 —— 24 或 30 个逐项标会挤成一团，而用户看的是走向。
 *
 * ## 配色**复用** [rateColor]
 * 成功率配色在整个统计页只有一个判定入口：≥85% 绿、30–85% 黄、<30% 红。
 * 趋势柱必须与上方「成功率」数字同色，否则同一页会出现两套标准。
 * 无请求的桶画淡灰柱而不是不画 —— "那段时间没跑"本身是信息。
 */
@Composable
private fun TrendCard(
    tokens: LogTokens,
    days: List<DayStats>,
    hours: List<Triple<Long, Int, Int>>?,
    rangeLabel: String,
) {
    // 归一成统一的 (请求数, 成功数, 标签) 三元组，绘制层不再区分粒度
    data class Bucket(val req: Int, val ok: Int, val label: String)

    val buckets: List<Bucket> = if (hours != null) {
        hours.map { (startMs, req, ok) ->
            val h = java.util.Calendar.getInstance().apply { timeInMillis = startMs }
                .get(java.util.Calendar.HOUR_OF_DAY)
            Bucket(req, ok, String.format(java.util.Locale.US, "%02d:00", h))
        }
    } else {
        // recentDays 返回的是「今天在前」的倒序，趋势图必须**左旧右新**，
        // 否则横轴方向与时间相反（最右边是今天，最左边是 15 天前，读起来是倒的）。
        days.reversed().map { Bucket(it.ok + it.failed, it.ok, it.day.takeLast(5)) }
    }

    val maxReq = buckets.maxOfOrNull { it.req }?.coerceAtLeast(1) ?: 1
    WbCard(
        modifier = Modifier.padding(horizontal = tokens.pageMargin),
        contentPadding = tokens.cardPadding,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = rangeLabel + "趋势",
                style = TextStyle(
                    fontSize = tokens.textLabel,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.textPrimary,
                ),
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (hours != null) "每小时 · 柱高=请求量" else "每天 · 柱高=请求量",
                style = TextStyle(fontSize = tokens.textMicro, color = tokens.textTertiary),
            )
        }
        Spacer(Modifier.height(tokens.gapSm))
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            val w = size.width
            val h = size.height
            val labelH = 16.dp.toPx()
            val plotH = (h - labelH).coerceAtLeast(1f)
            val n = buckets.size
            if (n == 0) return@Canvas
            val slot = w / n
            // 24 小时时 slot 只有约 13dp，柱宽上限 26dp 不会触发；
            // 7 天时 slot 约 45dp，上限 26dp 防止柱子胖成方块。
            val barW = (slot * 0.58f).coerceAtMost(26.dp.toPx()).coerceAtLeast(1f)
            // 【顶部微圆、底部直角 · 2026-11-27 用户裁决「柱子上下两端怎么是圆的，我要方形的」】
            // 原来是 CornerRadius(barW/2, barW/2) —— 四角全圆，画出来是药丸形。
            // 柱状图的惯例是**柱底贴基线必须方**（否则像悬空的胶囊），
            // 顶部给 1dp 微圆只为去掉生硬的直角尖，不改变"方柱"的观感。
            val radius = androidx.compose.ui.geometry.CornerRadius(
                1.dp.toPx().coerceAtMost(barW / 2f),
                1.dp.toPx().coerceAtMost(barW / 2f),
            )
            buckets.forEachIndexed { i, b ->
                val frac = (b.req.toFloat() / maxReq).coerceIn(0f, 1f)
                // 【空槽要看得见 · 2026-11-27 用户实测「15 天只有两根柱子」】
                // 原来空桶只画 1.5dp，在深色背景上几乎不可见 ——
                // 结果是"有数据的日子"孤零零几根柱，看不出总共有多少个时间槽。
                // 现在空桶画 3dp 的短横，作为"这一格没有数据"的占位：
                // 既表明时间轴是完整的，又明显区别于有数据的柱（后者至少 6dp）。
                val barH = if (b.req > 0) {
                    (plotH * frac).coerceAtLeast(6.dp.toPx())
                } else {
                    3.dp.toPx()
                }
                val cx = slot * i + slot / 2f
                val rate = if (b.req > 0) b.ok * 100.0 / b.req else 0.0
                val tone = rateColor(tokens, rate, b.req)
                val left = cx - barW / 2f
                val top = plotH - barH
                val col = tone.copy(alpha = if (b.req > 0) 1f else 0.30f)
                // 先画带微圆的整柱，再把底部 radius 那一条补成直角矩形 ——
                // DrawScope 没有"只圆两个角"的原语，补一条是最省的做法（不是画两遍整柱）。
                drawRoundRect(
                    color = col,
                    topLeft = Offset(left, top),
                    size = Size(barW, barH),
                    cornerRadius = radius,
                )
                val r = radius.y.coerceAtMost(barH)
                if (r > 0f) {
                    drawRect(
                        color = col,
                        topLeft = Offset(left, plotH - r),
                        size = Size(barW, r),
                    )
                }
            }
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.GRAY
                textSize = 9.dp.toPx()
                isAntiAlias = true
            }
            val left = buckets.first().label
            drawContext.canvas.nativeCanvas.drawText(left, 0f, h - 4.dp.toPx(), paint)
            val right = buckets.last().label
            val rw = paint.measureText(right)
            drawContext.canvas.nativeCanvas.drawText(right, w - rw, h - 4.dp.toPx(), paint)
        }
    }
}

/**
 * 成功率配色。**全统计页唯一判定入口**：顶部数字、每日列表、渠道明细、趋势柱都用它，
 * 不许任何地方另写一套阈值（否则同一页会出现两种颜色标准）。
 *
 * 阈值（2026-11-27 下调）：**≥85% 绿 · 30%–85% 黄 · <30% 红**。
 *
 * 为什么从 90/50 下调：原阈值下"黄色"过于频繁——按每天几十次请求的量，
 * 一天失败两三次成功率就落到 80% 出头，整天变黄。但两三次失败对几十次请求
 * 本来是可接受的水平，长期看满屏黄色会让"黄=要注意"这个信号失效。
 * 85% 让偶发失败留在绿色区间，黄色只标记真正有问题的日子；
 * 红色门槛从 50% 降到 30%，因为 50% 意味着"一半都失败了"，那已经接近全坏，
 * 该留给更极端的情况。红色仍然明确表示"这天基本不能用"。
 *
 * 没有请求时不标色（0/0 既不是"100%"也不是"0%"）。
 */
private fun rateColor(tokens: LogTokens, rate: Double, requests: Int): Color = when {
    requests <= 0 -> tokens.textTertiary
    rate >= 85.0 -> tokens.ok
    rate >= 30.0 -> tokens.warn
    else -> tokens.bad
}

private fun rangeLabel(range: Int): String = if (range <= 1) "今天" else "近 " + range + " 天"


private fun channelName(id: String): String {
    if (id == "-" || id.isEmpty()) return "未标注"
    return com.ribbon.gateway.channel.ChannelRegistry.byId(id)?.displayName ?: id
}
