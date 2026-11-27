package com.ribbon.gateway.ui.core

import android.provider.Settings
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
class WbColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val surfaceHighest: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val accentSolid: Color,
    val accentBorder: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val badSolid: Color,
    val okBg: Color,
    val neutralBg: Color,
    val okBadgeFg: Color,
    val warnBadgeFg: Color,
    val accentBadgeFg: Color,
    val cardTranslucent: Color,
    val card: Color,
    val cardAlt: Color,
    val cardAltBottom: Color,
    val cardBorder: Color,
    val cardGloss: Color,
    val cardSpecular: Color,
    val ripple: Color,
    val textShadow: Color,
    val iconTint2: Color,
    val iconTint3: Color,
    val iconTint4: Color,
    val iconTint5: Color,
    val navGlassFill: Color,
    val navGlassBorder: Color,
    val navGlassSpecular: Color,
    val dialogSpecular: Color,
)

val WbColorsLight: WbColors = WbColors(
    isDark = false,
    bg = Color(0xFFF2F5F7),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFF7FAFC),
    surfaceHighest = Color(0xFFE9EFF3),
    divider = Color(0xFFDCE4EA),
    textPrimary = Color(0xFF131A20),
    textSecondary = Color(0xFF4A5863),
    textTertiary = Color(0xFF5A6873),
    accent = Color(0xFF1E6FD9),
    accentSolid = Color(0xFF1A63C4),
    accentBorder = Color(0x401E6FD9),
    accentSoft = Color(0xFF1E6FD9).copy(alpha = 0.10f),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF0F7B4F),
    warn = Color(0xFFA96200),
    bad = Color(0xFFBE3B2B),
    badSolid = Color(0xFFA32E20),
    okBg = Color(0x1F0F7B4F),
    neutralBg = Color(0x1F56646F),
    okBadgeFg = Color(0xFF0B5C3B),
    warnBadgeFg = Color(0xFF82500A),
    accentBadgeFg = Color(0xFF1655A8),
    cardTranslucent = Color(0xA8EAF0FA),
    card = Color(0xF7FBFCFF),
    cardAlt = Color(0xFCFFFFFF),
    cardAltBottom = Color(0xF7FBFCFF),
    cardBorder = Color(0x8CFFFFFF),
    cardGloss = Color(0x26FFFFFF),
    cardSpecular = Color(0xB8FFFFFF),
    ripple = Color(0x1F131A20),
    textShadow = Color(0x8C000000),
    iconTint2 = Color(0xFFE2EEF9),
    iconTint3 = Color(0xFFE8F1FA),
    iconTint4 = Color(0xFFEDF4FB),
    iconTint5 = Color(0xFFF2F7FC),
    navGlassFill = Color(0xA6FFFFFF),
    navGlassBorder = Color(0x73FFFFFF),
    navGlassSpecular = Color(0xE6FFFFFF),
    dialogSpecular = Color(0x66FFFFFF),
)

val WbColorsDark: WbColors = WbColors(
    isDark = true,
    bg = Color(0xFF0E1216),
    surface = Color(0xFF161C22),
    surfaceHigh = Color(0xFF1D252D),
    surfaceHighest = Color(0xFF28323C),
    divider = Color(0xFF333F4A),
    textPrimary = Color(0xFFF0F4F8),
    textSecondary = Color(0xFFC8D4DF),
    textTertiary = Color(0xFFAFBDCA),
    accent = Color(0xFF6BA6F0),
    accentSolid = Color(0xFF2C7BE0),
    accentBorder = Color(0x406BA6F0),
    accentSoft = Color(0xFF6BA6F0).copy(alpha = 0.15f),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF4ECB98),
    warn = Color(0xFFE0A84E),
    bad = Color(0xFFF08279),
    badSolid = Color(0xFFD14A38),
    okBg = Color(0x264ECB98),
    neutralBg = Color(0x26A5B4C1),
    okBadgeFg = Color(0xFF6FD9AE),
    warnBadgeFg = Color(0xFFEBBE72),
    accentBadgeFg = Color(0xFF8FBDF5),
    cardTranslucent = Color(0x9E151B24),
    card = Color(0xF2161C26),
    cardAlt = Color(0xFA1E2836),
    cardAltBottom = Color(0xF51A222C),
    cardBorder = Color(0x1FFFFFFF),
    cardGloss = Color(0x12FFFFFF),
    cardSpecular = Color(0x73FFFFFF),
    ripple = Color(0x33FFFFFF),
    textShadow = Color(0x66FFFFFF),
    iconTint2 = Color(0xFF192835),
    iconTint3 = Color(0xFF17242F),
    iconTint4 = Color(0xFF152029),
    iconTint5 = Color(0xFF131C24),
    navGlassFill = Color(0x2EFFFFFF),
    navGlassBorder = Color(0x1FFFFFFF),
    navGlassSpecular = Color(0xA6FFFFFF),
    dialogSpecular = Color(0x14FFFFFF),
)

@Immutable
class WbTypography(
    val display: TextStyle,
    val title: TextStyle,
    val stat: TextStyle,
    val heading: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val caption: TextStyle,
    val micro: TextStyle,
    val mono: TextStyle,
)

private val WbBaseText = TextStyle(fontFamily = FontFamily.Default)

val WbTypographyDefault: WbTypography = WbTypography(
    display = WbBaseText.copy(
        fontSize = 52.sp,
        lineHeight = 58.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-1.4).sp,
    ),
    title = WbBaseText.copy(
        fontSize = 28.sp,
        lineHeight = 35.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.4).sp,
    ),
    stat = WbBaseText.copy(
        fontSize = 24.sp,
        lineHeight = 29.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-0.2).sp,
    ),
    heading = WbBaseText.copy(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp,
    ),
    body = WbBaseText.copy(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    label = WbBaseText.copy(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    ),
    caption = WbBaseText.copy(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Normal,
    ),
    micro = WbBaseText.copy(
        fontSize = 9.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Medium,
    ),
    mono = WbBaseText.copy(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
    ),
)

@Immutable
class WbDimens(
    val none: Dp,
    val xxs: Dp,
    val xs: Dp,
    val sm: Dp,
    val md: Dp,
    val lg: Dp,
    val xl: Dp,
    val pageMargin: Dp,
    val cardPadding: Dp,
    val cardGap: Dp,
    val pageTopSpace: Dp,
    val iconBox: Dp,
    val iconNav: Dp,
    val iconList: Dp,
    val iconAvatar: Dp,
    val dotSm: Dp,
    val dotMd: Dp,
    val navFloatInset: Dp,
    val navFloatSpace: Dp,
    val touchMin: Dp,
    val touchButton: Dp,
    val touchRow: Dp,
    val listItemGap: Dp,
    val logWindowMaxHeight: Dp,
    val radiusCard: Dp,
    val radiusInput: Dp,
    val radiusButton: Dp,
    val radiusPill: Dp,
    val hairline: Dp,
) {
    val gapXxs: Dp get() = xxs
    val gapXs: Dp get() = xs
    val gapSm: Dp get() = sm
    val gapMd: Dp get() = md
    val gapLg: Dp get() = lg
    val gapXl: Dp get() = xl
}

val WbDimensDefault: WbDimens = WbDimens(
    none = 0.dp,
    xxs = 2.dp,
    xs = 6.dp,
    sm = 8.dp,
    md = 12.dp,
    lg = 16.dp,
    xl = 24.dp,
    pageMargin = 16.dp,
    cardPadding = 16.dp,
    cardGap = 10.dp,
    pageTopSpace = 16.dp,
    iconBox = 44.dp,
    iconNav = 25.dp,
    iconList = 20.dp,
    iconAvatar = 40.dp,
    dotSm = 6.dp,
    dotMd = 8.dp,
    navFloatInset = 20.dp,
    navFloatSpace = 82.dp,
    touchMin = 44.dp,
    touchButton = 48.dp,
    touchRow = 52.dp,
    listItemGap = 12.dp,
    logWindowMaxHeight = 320.dp,
    radiusCard = 16.dp,
    radiusInput = 8.dp,
    radiusButton = 12.dp,
    radiusPill = 999.dp,
    hairline = 1.dp,
)

// WbSpace 已于 2026-11-25 删除，间距统一走 WbTheme.dimens.xxx
// （WbSpace/WbSpaceDefault/LocalWbSpace/WbTheme.space 四个符号全删；
//  十字段 none/xxs/xs/sm/md/lg/xl/pageMargin/cardPadding/cardGap 在 WbDimens 里全有等价物，
//  实测全项目外部读者 0，留着只会让人以为间距有两套来源。）

// WbRadius 委托 WbDimens，圆角只有一个权威来源（WbDimens.radiusCard/radiusInput/radiusButton）。
// 2026-11-25 收敛：原先两处各自定义 16/8/12/999，逐字节相同但无引用关系，改一处另一处不跟。
// 13 处读者（WbTheme.radius.card/.input/.button）一行未改，语义不变。
// radius.pill 已删：实测 0 读者，且 WbShapes.pill() 是无参函数、与它无关（别混）。
@Immutable
class WbRadius(private val d: WbDimens) {
    val card: Dp get() = d.radiusCard
    val input: Dp get() = d.radiusInput
    val button: Dp get() = d.radiusButton
}

val WbRadiusDefault = WbRadius(WbDimensDefault)

val LocalWbColors = staticCompositionLocalOf<WbColors> { WbColorsLight }
val LocalWbDimens = staticCompositionLocalOf<WbDimens> { WbDimensDefault }
val LocalWbType = staticCompositionLocalOf<WbTypography> { WbTypographyDefault }
val LocalWbRadius = staticCompositionLocalOf<WbRadius> { WbRadiusDefault }
val LocalWbReduceMotion = compositionLocalOf<Boolean> { false }

object WbTheme {

    val colors: WbColors
        @Composable @ReadOnlyComposable get() = LocalWbColors.current

    val type: WbTypography
        @Composable @ReadOnlyComposable get() = LocalWbType.current

    val dimens: WbDimens
        @Composable @ReadOnlyComposable get() = LocalWbDimens.current

    val radius: WbRadius
        @Composable @ReadOnlyComposable get() = LocalWbRadius.current

    val reduceMotion: Boolean
        @Composable @ReadOnlyComposable get() = LocalWbReduceMotion.current

    @Composable
    operator fun invoke(
        darkTheme: Boolean = isSystemInDarkTheme(),
        content: @Composable () -> Unit,
    ) {
        val colors = if (darkTheme) WbColorsDark else WbColorsLight
        val reduce = rememberReduceMotion()

        val view = LocalView.current
        DisposableEffect(view, darkTheme) {
            val window = (view.context as? android.app.Activity)?.window
            if (window != null) {
                runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        val c = window.insetsController
                        c?.setSystemBarsAppearance(
                            0,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
                    } else {
                        @Suppress("DEPRECATION")
                        window.decorView.systemUiVisibility =
                            window.decorView.systemUiVisibility and
                                    android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
                                    android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    }
                }
            }
            onDispose { }
        }
        CompositionLocalProvider(
            LocalWbColors provides colors,
            LocalWbDimens provides WbDimensDefault,
            LocalWbType provides WbTypographyDefault,
            LocalWbRadius provides WbRadiusDefault,
            LocalWbReduceMotion provides reduce,
        ) {
            MaterialTheme(
                colorScheme = if (darkTheme) WbDarkScheme else WbLightScheme,
                typography = WbMaterialTypography,
                content = content,
            )
        }
    }
}

private val WbLightScheme = lightColorScheme(
    primary = WbColorsLight.accent,
    onPrimary = WbColorsLight.onAccent,
    primaryContainer = WbColorsLight.accentSoft,
    onPrimaryContainer = WbColorsLight.accentBadgeFg,
    background = WbColorsLight.bg,
    onBackground = WbColorsLight.textPrimary,
    surface = WbColorsLight.surface,
    onSurface = WbColorsLight.textPrimary,
    surfaceVariant = WbColorsLight.surfaceHighest,
    onSurfaceVariant = WbColorsLight.textSecondary,
    outline = WbColorsLight.divider,
    error = WbColorsLight.bad,
    onError = WbColorsLight.onAccent,
)

private val WbDarkScheme = darkColorScheme(
    primary = WbColorsDark.accent,
    onPrimary = WbColorsDark.onAccent,
    primaryContainer = WbColorsDark.accentSoft,
    onPrimaryContainer = WbColorsDark.accentBadgeFg,
    background = WbColorsDark.bg,
    onBackground = WbColorsDark.textPrimary,
    surface = WbColorsDark.surface,
    onSurface = WbColorsDark.textPrimary,
    surfaceVariant = WbColorsDark.surfaceHighest,
    onSurfaceVariant = WbColorsDark.textSecondary,
    outline = WbColorsDark.divider,
    error = WbColorsDark.bad,
    onError = WbColorsDark.onAccent,
)

private val WbMaterialTypography = Typography(
    displayLarge = WbTypographyDefault.display,
    headlineMedium = WbTypographyDefault.title,
    titleMedium = WbTypographyDefault.heading,
    bodyLarge = WbTypographyDefault.body,
    bodyMedium = WbTypographyDefault.body,
    labelLarge = WbTypographyDefault.label,
    labelMedium = WbTypographyDefault.label,
    labelSmall = WbTypographyDefault.caption,
)

@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    var reduce by remember {
        mutableStateOf(readAnimatorScale(context) < 0.01f)
    }
    DisposableEffect(context) {
        var observer: android.database.ContentObserver? = null
        try {
            observer = object : android.database.ContentObserver(android.os.Handler()) {
                override fun onChange(selfChange: Boolean) {
                    reduce = readAnimatorScale(context) < 0.01f
                }
            }
            context.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                false,
                observer,
            )
        } catch (_: Throwable) {
        }
        onDispose {
            try {
                observer?.let { context.contentResolver.unregisterContentObserver(it) }
            } catch (_: Throwable) {
            }
        }
    }
    return reduce
}

private fun readAnimatorScale(context: android.content.Context): Float = try {
    Settings.Global.getFloat(
        context.contentResolver,
        Settings.Global.ANIMATOR_DURATION_SCALE,
        1f,
    )
} catch (_: Throwable) {
    1f
}
