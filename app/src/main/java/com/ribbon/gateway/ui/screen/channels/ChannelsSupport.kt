package com.ribbon.gateway.ui.screen.channels

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountStore
import com.ribbon.gateway.ui.Ui
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object ChDim {
    val switchW = 44.dp
    val switchH = 26.dp
    val switchKnob = 22.dp
    val buttonMin = 48.dp
    val dialogMax = 520.dp
    val barH = 6.dp
    val barRadius = 3.dp
    val fieldLabel = 96.dp
    val dotOuter = 16.dp
    val dotInner = 6.dp
    val spinner = 12.dp
    val spinnerStroke = 1.5.dp
    val spinnerLg = 14.dp
}

internal object ChSpace {
    val topInset: Dp
        @Composable get() = 16.dp
}

internal enum class ChTone { OK, WARN, BAD, NEUTRAL, ACCENT }

@Composable
internal fun toneColor(tone: ChTone): Color = when (tone) {
    ChTone.OK -> WbTheme.colors.ok
    ChTone.WARN -> WbTheme.colors.warn
    ChTone.BAD -> WbTheme.colors.bad
    ChTone.ACCENT -> WbTheme.colors.accent
    ChTone.NEUTRAL -> WbTheme.colors.textSecondary
}

@Composable
internal fun softAccent(alpha: Float = 0.10f): Color =
    WbTheme.colors.accent.copy(alpha = alpha)

@Composable
internal fun ChText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = WbTheme.type.label,
    color: Color? = null,
    weight: FontWeight? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color ?: WbTheme.colors.textPrimary,
        style = if (weight != null) style.copy(fontWeight = weight) else style,
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
internal fun ChCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: Dp = WbTheme.dimens.cardPadding,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = WbShapes.continuous(WbTheme.radius.card)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(WbTheme.colors.cardTranslucent)
            .border(WbTheme.dimens.hairline, WbTheme.colors.cardBorder, shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { onClick() }
                } else Modifier
            )
            .padding(padding),
        content = content,
    )
}

@Composable
internal fun ChBadge(
    text: String,
    tone: ChTone,
    modifier: Modifier = Modifier,
) {
    WbBadge(
        text = text,
        tone = when (tone) {
            ChTone.OK -> WbBadgeTone.Ok
            ChTone.WARN -> WbBadgeTone.Warn
            ChTone.BAD -> WbBadgeTone.Bad
            ChTone.ACCENT -> WbBadgeTone.Accent
            ChTone.NEUTRAL -> WbBadgeTone.Neutral
        },
        modifier = modifier,
    )
}

@Composable
internal fun ChDivider(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(WbTheme.dimens.hairline)
            .background(WbTheme.colors.divider)
    )
}

@Composable
internal fun ChTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tone: ChTone = ChTone.NEUTRAL,
    enabled: Boolean = true,
    bold: Boolean = false,
) {
    val color = if (enabled) toneColor(tone) else WbTheme.colors.textTertiary
    Box(
        modifier = modifier
            .heightIn(min = WbTheme.dimens.touchMin)
            .clip(WbShapes.continuous(WbTheme.radius.button))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(horizontal = WbTheme.dimens.sm),
        contentAlignment = Alignment.Center,
    ) {
        ChText(
            text = text,
            style = WbTheme.type.label,
            color = color,
            weight = if (bold) FontWeight.SemiBold else null,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ChPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = WbShapes.continuous(WbTheme.radius.button)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ChDim.buttonMin)
            .clip(shape)
            .background(if (enabled) WbTheme.colors.accentSolid else WbTheme.colors.surfaceHighest)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        ChText(
            text = text,
            style = WbTheme.type.label,
            color = if (enabled) WbTheme.colors.onAccent else WbTheme.colors.textTertiary,
            weight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun ChSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: String? = null,
) {
    val track by animateColorAsState(
        targetValue = when {
            !enabled -> WbTheme.colors.surfaceHighest
            checked -> WbTheme.colors.accentSolid
            else -> WbTheme.colors.surfaceHighest
        },
        label = "chSwitchTrack",
    )
    val knobOffset by animateDpAsState(
        targetValue = if (checked) {
            ChDim.switchW - ChDim.switchKnob - WbTheme.dimens.xxs
        } else {
            WbTheme.dimens.xxs
        },
        animationSpec = spring(dampingRatio = 0.8f, stiffness = 900f),
        label = "chSwitchKnob",
    )
    Box(
        modifier = modifier
            .size(width = ChDim.switchW, height = ChDim.switchH)
            .clip(WbShapes.pill())
            .toggleable(
                value = checked,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Switch,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onValueChange = onCheckedChange,
            )
            .semantics {
                label?.let { if (it.isNotEmpty()) contentDescription = it }
            }
            .background(track)
            .border(WbTheme.dimens.hairline, WbTheme.colors.divider, WbShapes.pill()),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = knobOffset)
                .size(ChDim.switchKnob)
                .clip(CircleShape)
                .background(
                    if (enabled) WbTheme.colors.onAccent
                    else WbTheme.colors.onAccent.copy(alpha = 0.6f)
                )
        )
    }
}

@Composable
internal fun ChIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    enabled: Boolean = true,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        tint = if (!enabled) WbTheme.colors.textTertiary else (tint ?: WbTheme.colors.textSecondary),
        modifier = modifier
            .size(WbTheme.dimens.touchMin)
            .clip(WbShapes.continuous(WbTheme.radius.button))
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() }
            .padding(WbTheme.dimens.md),
    )
}

@Composable
internal fun ChChevron(
    modifier: Modifier = Modifier,
    tint: Color? = null,
    down: Boolean = false,
) {
    Icon(
        imageVector = if (down) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = tint ?: WbTheme.colors.textTertiary,
        modifier = modifier.size(WbTheme.dimens.iconNav),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ChRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    danger: Boolean = false,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = WbTheme.dimens.touchRow)
            .then(
                if (onClick != null || onLongClick != null) {
                    Modifier.combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onClick?.invoke() },
                        onLongClick = onLongClick,
                    )
                } else Modifier
            )
            .padding(vertical = WbTheme.dimens.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(WbTheme.dimens.md))
        }
        Column(Modifier.weight(1f)) {
            ChText(
                text = title,
                style = WbTheme.type.body,
                color = if (danger) WbTheme.colors.bad else WbTheme.colors.textPrimary,
                maxLines = 2,
            )
            if (!subtitle.isNullOrEmpty()) {
                Spacer(Modifier.height(WbTheme.dimens.xxs))
                ChText(
                    text = subtitle,
                    style = WbTheme.type.caption,
                    color = WbTheme.colors.textTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (value != null) {
            ChText(
                text = value,
                modifier = Modifier.padding(start = WbTheme.dimens.sm),
                style = WbTheme.type.label,
                color = WbTheme.colors.textSecondary,
                maxLines = 1,
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(WbTheme.dimens.sm))
            trailing()
        }
    }
}

@Composable
internal fun ChDialog(
    title: String,
    onDismiss: () -> Unit,
    message: String? = null,
    confirmText: String? = null,
    onConfirm: (() -> Unit)? = null,
    discardText: String? = "取消",
    onDiscard: (() -> Unit)? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val shape = WbShapes.continuous(WbTheme.radius.card)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = WbTheme.dimens.pageMargin * 2)
                .clip(shape)
                .background(WbTheme.colors.surface)
                .border(WbTheme.dimens.hairline, WbTheme.colors.cardBorder, shape)
                .padding(WbTheme.dimens.cardPadding),
        ) {
            ChText(
                text = title,
                style = WbTheme.type.heading,
                weight = FontWeight.SemiBold,
                maxLines = 2,
            )
            if (!message.isNullOrEmpty()) {
                Spacer(Modifier.height(WbTheme.dimens.sm))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = ChDim.dialogMax)
                        .verticalScroll(rememberScrollState()),
                ) {
                    ChText(
                        text = message,
                        style = WbTheme.type.caption,
                        color = WbTheme.colors.textSecondary,
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
            if (content != null) {
                Spacer(Modifier.height(WbTheme.dimens.md))
                Column(
                    Modifier
                        .heightIn(max = ChDim.dialogMax)
                        .verticalScroll(rememberScrollState()),
                ) { content() }
            }
            Spacer(Modifier.height(WbTheme.dimens.md))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (discardText != null) {
                    Box(
                        Modifier
                            .heightIn(min = WbTheme.dimens.touchMin)
                            .clip(WbShapes.continuous(WbTheme.radius.button))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                if (onDiscard != null) onDiscard() else onDismiss()
                            }
                            .padding(horizontal = WbTheme.dimens.md),
                        contentAlignment = Alignment.Center,
                    ) {
                        ChText(
                            text = discardText,
                            style = WbTheme.type.label,
                            color = WbTheme.colors.textSecondary,
                        )
                    }
                }
                if (confirmText != null) {
                    Box(
                        Modifier
                            .heightIn(min = WbTheme.dimens.touchMin)
                            .clip(WbShapes.continuous(WbTheme.radius.button))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onConfirm?.invoke() }
                            .padding(horizontal = WbTheme.dimens.lg),
                        contentAlignment = Alignment.Center,
                    ) {
                        ChText(
                            text = confirmText,
                            style = WbTheme.type.label,
                            color = WbTheme.colors.accent,
                            weight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "",
    singleLine: Boolean = true,
    numeric: Boolean = false,
    minHeight: Dp = WbTheme.dimens.touchMin,
) {
    val shape = WbShapes.continuous(WbTheme.radius.input)
    var fieldValue by remember {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(
            value, selection = androidx.compose.ui.text.TextRange(value.length)))
    }
    if (fieldValue.text != value) {
        fieldValue = fieldValue.copy(
            text = value, selection = androidx.compose.ui.text.TextRange(value.length))
    }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(shape)
            .background(WbTheme.colors.surfaceHigh)
            .border(WbTheme.dimens.hairline, WbTheme.colors.divider, shape)
            .padding(horizontal = WbTheme.dimens.md, vertical = WbTheme.dimens.sm),
    ) {
        if (value.isEmpty() && hint.isNotEmpty()) {
            ChText(
                text = hint,
                style = WbTheme.type.label,
                color = WbTheme.colors.textTertiary,
                maxLines = 1,
            )
        }
        BasicTextField(
            value = fieldValue,
            onValueChange = {
                fieldValue = it
                onValueChange(it.text)
            },
            singleLine = singleLine,
            textStyle = WbTheme.type.label.copy(color = WbTheme.colors.textPrimary),
            cursorBrush = SolidColor(WbTheme.colors.accent),
            keyboardOptions = KeyboardOptions(
                keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun rememberNow(intervalMs: Long = 1_000L, active: Boolean = true): Long {
    val now by produceState(
        initialValue = System.currentTimeMillis(),
        intervalMs,
        active,
    ) {
        if (active) value = System.currentTimeMillis()
        while (true) {
            delay(intervalMs)
            if (active) value = System.currentTimeMillis()
        }
    }
    return now
}

internal fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

internal fun chToast(context: Context, message: String) {
    if (com.ribbon.gateway.ui.core.WbToastBridge.tryShow(message)) return
    com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
        context, message, Toast.LENGTH_SHORT)
}

@Composable
internal fun brandColorOf(provider: String): Color {
    val raw = com.ribbon.gateway.channel.ChannelRegistry.byId(provider)?.brandColor ?: 0L
    return if (raw != 0L) Color(raw.toInt()) else WbTheme.colors.accent
}

internal fun channelIconRes(context: Context, iconName: String): Int {
    if (iconName.isEmpty()) return 0
    val res = context.resources
    val d = res.getIdentifier(iconName, "drawable", context.packageName)
    return if (d != 0) d else res.getIdentifier(iconName, "mipmap", context.packageName)
}

internal fun chNum(v: Double): String = Ui.formatNum(v)

internal fun chNumExact(v: Double): String = Ui.formatNumExact(v)

internal fun chCapacity(t: Int): String = Ui.formatCapacity(t)

internal fun chRemain(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        s < 86400 -> {
            val h = s / 3600
            val m = s % 3600 / 60
            if (m == 0L) "${h}h" else "${h}h${m}m"
        }
        else -> {
            val d = s / 86400
            val h = s % 86400 / 3600
            if (h == 0L) "${d}d" else "${d}d${h}h"
        }
    }
}

/**
 * 「多久以前」。
 *
 * 与 [chRemain] 的区别：那个答「还有多久」，这个答「已经过去多久」。
 * 文案也要区分（"3m 前" vs "3m"），否则用户看反了。
 */
internal fun chAgo(ms: Long): String {
    if (ms <= 0) return "刚刚"
    val s = ms / 1000
    return when {
        s < 60 -> "${s}s 前"
        s < 3600 -> "${s / 60}m 前"
        s < 86400 -> {
            val h = s / 3600
            val m = s % 3600 / 60
            if (m == 0L) "${h}h 前" else "${h}h${m}m 前"
        }
        else -> "${s / 86400}d 前"
    }
}

internal fun chClock(atMs: Long): String = runCatching {
    java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(atMs))
}.getOrDefault("")

internal fun chDate(ms: Long): String = runCatching {
    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("GMT+8")
    }.format(java.util.Date(ms))
}.getOrDefault("")

internal fun chExpiry(acc: Account, now: Long): String {
    if (acc.expiresAtMs <= 0) {
        // 原先「支持续期的渠道」这一支返回空串 → 账号卡片上关于到期什么都不显示，
        // 用户无从判断号还能用多久（实测反馈 2026-11-27）。
        // 两种情况分开说清：token 不是 JWT（拿不到 exp）vs 是 JWT 但没解出来。
        val raw = acc.accessToken.trim().removePrefix("Bearer ").removePrefix("bearer ")
        val looksJwt = raw.startsWith("eyJ") && raw.count { it == '.' } == 2
        return when {
            looksJwt -> "凭据到期时间待解析，重启后按 token 校正"
            else -> "凭据寿命上游不告知"
        }
    }
    val remain = acc.expiresAtMs - now
    val min = remain / 60_000
    // 自动续期是否会在过期前把凭据换掉。显示成「X 后过期（将自动续期）」
    // 而不是只报时间：用户看到「5 分钟后过期」会以为要手动处理，
    // 但这条路径本来就会自动换新，不说明反而造成误判。
    // 只按「渠道支持续期 + 本机存了续期票」判断，不额外读保活开关：
    // chExpiry 是纯函数，拿不到 Context 去读偏好设置，硬塞一个隐式依赖会让
    // 这个函数在测试里无法调用。开关状态由调用方在文案后自己补。
    val willAutoRenew = channelSupportsRefresh(acc.provider) && acc.refreshToken.isNotEmpty()
    val tail = if (willAutoRenew) " · 到期前自动续期" else ""
    return when {
        remain <= 0 -> if (willAutoRenew) "凭据已过期，等待自动续期" else "凭据已过期"
        min < 60 -> "凭据 ${min} 分钟后过期" + tail
        min < 1440 -> "凭据 ${min / 60} 小时 ${min % 60} 分后过期" + tail
        else -> "凭据 ${min / 1440} 天 ${(min % 1440) / 60} 小时后过期" + tail
    }
}

internal fun chBriefErr(raw: String): String {
    val start = raw.indexOf('{')
    if (start < 0 || !raw.contains("\"message\"")) return raw
    return runCatching {
        val o = org.json.JSONObject(raw.substring(start))
        val msg = o.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: o.optString("message").takeIf { it.isNotBlank() }
        msg ?: raw
    }.getOrDefault(raw)
}

internal fun chErrorText(t: Throwable, action: String): String {
    val name = t.javaClass.simpleName
    val msg = t.message.orEmpty().lowercase()
    val why = when {
        name.contains("Timeout") || msg.contains("timeout") || msg.contains("timed out") ->
            "网络超时"
        name.contains("UnknownHost") || name.contains("Connect") || name.contains("SSL") ||
            msg.contains("unable to resolve host") || msg.contains("connection refused") ||
            msg.contains("failed to connect") -> "连不上服务器"
        name.contains("JSON") || name.contains("Json") -> "服务器返回的内容看不懂"
        name.contains("Http") || name.contains("IOException") ||
            msg.contains("http") || msg.contains("code ") -> "服务器返回了错误"
        else -> "临时出了点问题"
    }
    return action + "：" + why + "，请检查网络后重试"
}

internal fun chMaskToken(t: String): String =    if (t.length <= 8) t.take(2) + "…" else t.take(4) + "…" + t.takeLast(4)

internal fun chHits(acc: Account): Int =
    runCatching { com.ribbon.gateway.GatewayService.accountHits[acc.uid] ?: 0 }.getOrDefault(0)

internal class CreateZipDocumentContract : ActivityResultContract<String, Uri?>() {
    override fun createIntent(context: Context, input: String): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, input)
        }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}

@Composable
internal fun rememberImportLauncher(
    store: AccountStore,
    onResult: (com.ribbon.gateway.data.AccountTransfer.ImportResult) -> Unit,
): ManagedActivityResultLauncher<Array<String>, Uri?> {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        chToast(context, "正在解析…")
        scope.launch(Dispatchers.IO) {
            val r = runCatching {
                com.ribbon.gateway.data.AccountTransfer.import(context, store, uri)
            }.getOrElse { e ->
                com.ribbon.gateway.data.AccountTransfer.ImportResult(
                    total = 0, added = 0, updated = 0, failed = 0, channels = emptyMap(),
                    error = e.message ?: e.javaClass.simpleName,
                )
            }
            withContext(Dispatchers.Main) { onResult(r) }
        }
    }
}

@Composable
internal fun rememberExportLauncher(
    store: AccountStore,
    provider: String?,
    scope: () -> Int = { ExportScope.ALL },
    onDone: (Int) -> Unit,
): ManagedActivityResultLauncher<String, Uri?> {
    val context = LocalContext.current
    val scopeCtx = rememberCoroutineScope()
    val latestProvider by rememberUpdatedState(provider)
    val latestScope by rememberUpdatedState(scope)
    val latestStore by rememberUpdatedState(store)
    return rememberLauncherForActivityResult(CreateZipDocumentContract()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        chToast(context, "正在导出…")
        scopeCtx.launch(Dispatchers.IO) {
            val n = runCatching {
                val chosen = latestScope()
                val includeDisabled = chosen == ExportScope.ALL
                com.ribbon.gateway.data.AccountTransfer.export(
                    context, latestStore, uri,
                    provider = latestProvider,
                    includeDisabled = includeDisabled,
                )
            }.getOrElse {
                com.ribbon.gateway.core.RLog.e("Gate", "账号导出失败", it)
                -1
            }
            withContext(Dispatchers.Main) { onDone(n) }
        }
    }
}

internal object ExportScope {
    const val ALL = 0
    const val ENABLED_ONLY = 1
}
