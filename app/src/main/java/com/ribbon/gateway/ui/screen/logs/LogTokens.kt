package com.ribbon.gateway.ui.screen.logs

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.ui.core.WbTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class LogTokens(
    val textTitle: TextUnit,
    val textStat: TextUnit,
    val textHeading: TextUnit,
    val textBody: TextUnit,
    val textLabel: TextUnit,
    val textCaption: TextUnit,
    val textMicro: TextUnit,
    val lineHeightBody: TextUnit,
    val gapXxs: Dp,
    val gapXs: Dp,
    val gapSm: Dp,
    val gapMd: Dp,
    val gapLg: Dp,
    val gapXl: Dp,
    val pageMargin: Dp,
    val pageTopSpace: Dp,
    val cardPadding: Dp,
    val cardGap: Dp,
    val touchMin: Dp,
    val dotMd: Dp,
    val radiusCard: Dp,
    val radiusInput: Dp,
    val radiusButton: Dp,
    val radiusPill: Dp,
    val hairline: Dp,
    val detailLabelWidth: Dp,
    val dialogMaxHeight: Dp,
    val navFloatSpace: Dp,
    val surface: Color,
    val surfaceHigh: Color,
    val card: Color,
    val cardBorder: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val highlight: Color,
)

private const val DIALOG_HEIGHT_RATIO = 0.72f

private val UnderlineHeight: Dp = 2.dp

@Composable
internal fun logTokens(): LogTokens {
    val c = WbTheme.colors
    val d = WbTheme.dimens
    val t = WbTheme.type
    return LogTokens(
        textTitle = t.title.fontSize,
        textStat = t.stat.fontSize,
        textHeading = t.heading.fontSize,
        textBody = t.body.fontSize,
        textLabel = t.label.fontSize,
        textCaption = t.caption.fontSize,
        textMicro = t.micro.fontSize,
        lineHeightBody = t.body.lineHeight,
        gapXxs = d.xxs,
        gapXs = d.xs,
        gapSm = d.sm,
        gapMd = d.md,
        gapLg = d.lg,
        gapXl = d.xl,
        pageMargin = 10.dp,
        pageTopSpace = d.pageTopSpace,
        cardPadding = d.cardPadding,
        cardGap = d.cardGap,
        touchMin = d.touchMin,
        dotMd = d.dotMd,
        radiusCard = d.radiusCard,
        radiusInput = d.radiusInput,
        radiusButton = d.radiusButton,
        radiusPill = d.radiusPill,
        hairline = d.hairline,
        detailLabelWidth = d.xl * 2 + d.lg,
        dialogMaxHeight = with(LocalDensity.current) {
            LocalWindowInfo.current.containerSize.height.toDp()
        } * DIALOG_HEIGHT_RATIO,
        navFloatSpace = d.navFloatSpace,
        surface = c.surface,
        surfaceHigh = c.surfaceHigh,
        card = c.card,
        cardBorder = c.cardBorder,
        divider = c.divider,
        textPrimary = c.textPrimary,
        textSecondary = c.textSecondary,
        textTertiary = c.textTertiary,
        accent = c.accent,
        onAccent = c.onAccent,
        ok = c.ok,
        warn = c.warn,
        bad = c.bad,
        highlight = c.cardSpecular,
    )
}

internal fun logUnderlineHeight(): Dp = UnderlineHeight

internal fun formatDuration(ms: Long): String = when {
    ms < 1_000L -> ms.toString() + "ms"
    ms < 60_000L -> String.format(Locale.US, "%.1fs", ms / 1_000.0)
    else -> String.format(Locale.US, "%.1fm", ms / 60_000.0)
}

internal fun formatTokens(v: Double): String {
    val abs = kotlin.math.abs(v)
    fun trim(x: Double): String {
        val r = Math.round(x * 10.0) / 10.0
        return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()
    }
    return when {
        abs >= 1_000_000_000 -> trim(v / 1_000_000_000) + "B"
        abs >= 1_000_000 -> trim(v / 1_000_000) + "M"
        abs >= 1_000 -> trim(v / 1_000) + "K"
        else -> Math.round(v).toString()
    }
}

private val clockFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
private val stampFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

internal fun formatClock(time: Long): String = clockFmt.format(Date(time))
internal fun formatStamp(time: Long): String = stampFmt.format(Date(time))

internal fun logLevelOf(line: String): Char {
    // 真实格式见 GatewayService.formatLog："[" + HH:mm:ss + "] " + level + " " + tag + " " + body
    // 即 ] 与级别字母之间**有一个空格**：`[08:00:00] E ERRO  ...`
    // 原先检查 line[i+1] 是级别字母——它实际是那个空格，条件恒 false，
    // 于是**显式标记从未生效过**，所有行一律落到下面的兜底启发式（2026-11-26 探针实测）。
    // 正确位置是 i+2（级别）且 i+3 为空格。
    val i = line.indexOf(']')
    if (i >= 0 && i + 3 < line.length) {
        val c = line[i + 2]
        if ((c == 'E' || c == 'W' || c == 'I') && line[i + 3] == ' ') return c
    }
    // 无显式标记行的兜底判据。不许只凭「失败」二字判 E——任务汇总/熔断保护都含「失败」
    // 但不是上游故障。按文案形态区分（现查 logTag/log 调用点全集）：
    val trimmed = line.trimStart()
    return when {
        // 熔断器状态转换是保护机制动作，不是故障 → W
        trimmed.startsWith("熔断器[") -> 'W'
        // 自动任务汇总：含「失败N项」且 N>0 → W（部分失败），否则 I（正常汇总）
        trimmed.startsWith("自动任务：") -> {
            val m = Regex("失败(\\d+)项").find(line)
            if (m != null && (m.groupValues[1].toIntOrNull() ?: 0) > 0) 'W' else 'I'
        }
        // 换号/全部失败的过程记录 → W（一轮最终错误另有 ✗ 总结）
        trimmed.startsWith("← 失败") || trimmed.startsWith("← 502") ||
            trimmed.startsWith("← 429") -> 'W'
        // 真正的上游错误标记 → E
        line.contains("✗") || line.contains("⛔") || line.contains("ERRO") -> 'E'
        // 下面这条原是 `contains("异常") || contains("错误") -> 'E'`，**太宽**：
        // 按字样判会把过程记录/统计/上游业务文案都算成我们的故障。现查实证：
        //   · 「← 流首帧错误，换号重试」  过程记录，一轮结束另有 ✗ 总结 → 应为 W
        //   · 「⏹ 流内已判定为错误，立即停止读取」 保护动作，不是故障 → 应为 W
        //   · 「Marvis q36诊断[3] getQimei()异常」 诊断探针失败，主流程继续 → 应为 W
        //   · 上游 429 原文「系统检测到当前账号存在异常调用」 是上游限流说明,不是我们的错
        // 按 AGENTS 第十节「文案不是判据」+ 本函数已有做法（熔断器[ / 自动任务：按句式）：
        // 只认**明确的故障句式**，不认单独两个字。
        // ✗ / ⛔ 已由上一行 line.contains 覆盖，这里不再重复（避免死分支）。
        // 以下三条是现查调用点得到的**真实故障句式**（logTag('E',"ERRO",...) 之外
        // 走 plain log() 的几条），逐条对得上 GatewayServer/AccountStore/AutoTaskRunner：
        trimmed.startsWith("请求异常：") || trimmed.startsWith("上游读取异常") -> 'E'
        trimmed.startsWith("同步账号落盘") && trimmed.contains("异常") -> 'E'
        trimmed.startsWith("批量签到异常终止") -> 'E'
        trimmed.startsWith("自动任务执行异常") -> 'E'
        // 过程记录/保护动作/诊断探针：含「错误」「异常」但不是我们的故障 → W
        trimmed.startsWith("← ") && (line.contains("错误") || line.contains("异常")) -> 'W'
        trimmed.startsWith("⏹") -> 'W'
        trimmed.contains("诊断[") && line.contains("异常") -> 'W'
        line.contains("⚠") || line.contains("偏慢") || line.contains("冷却") -> 'W'
        else -> 'I'
    }
}
