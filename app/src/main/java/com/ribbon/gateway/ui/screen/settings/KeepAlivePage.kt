package com.ribbon.gateway.ui.screen.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.core.net.toUri
import com.ribbon.gateway.FloatingService
import com.ribbon.gateway.GatewayService
import com.ribbon.gateway.ReviveAlarm
import com.ribbon.gateway.data.AccountStore
import com.ribbon.gateway.data.KeepAlivePrefs
import com.ribbon.gateway.ui.core.WbPage
import com.ribbon.gateway.ui.core.WbShapes
import com.ribbon.gateway.ui.core.WbTheme
import com.ribbon.gateway.ui.core.components.WbBadge
import com.ribbon.gateway.ui.core.components.WbBadgeTone
import com.ribbon.gateway.ui.core.components.WbCard
import com.ribbon.gateway.ui.core.components.WbRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Stable
class KeepAlivePage(
    private val onBack: () -> Unit = {},
) : WbPage {

    override val title: String get() = "后台保活"

    @Composable
    override fun Content() {
        KeepAliveScreen(onBack = onBack)
    }
}

@Composable
internal fun KeepAliveScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    var notifRequestAttempted by rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    val refresh = version

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notifRequestAttempted = !granted
        version++
        stToast(
            context,
            if (granted) "已授予通知权限" else "未授予：前台服务的常驻通知不会显示",
        )
    }

    val snap = remember(refresh) { readSnapshot(context) }

    LaunchedEffect(Unit) {
        while (isActive) {
            delay(KA_POLL_MS)
            version++
        }
    }
    DisposableEffect(Unit) {
        val listener: () -> Unit = { runCatching { version++ } }
        GatewayService.stateListeners.add(listener)
        onDispose { GatewayService.stateListeners.remove(listener) }
    }

    StSubScaffold(
        title = "后台保活",
        desc = "锁屏、划掉任务后也让网关活着",
        onBack = onBack,
    ) {
        KaStatusCard(snap = snap)
        KaSwitchGroup(
            context = context,
            snap = snap,
            onVersionBump = { version++ },
        )
        KaPermissionGroup(
            context = context,
            snap = snap,
            onVersionBump = { version++ },
            onRequestNotifPermission = {
                val activity = context.stActivity()
                val permanentlyDenied = activity != null && notifRequestAttempted &&
                    !activity.shouldShowRequestPermissionRationale(
                        Manifest.permission.POST_NOTIFICATIONS)
                val canRequest = activity != null && !permanentlyDenied
                if (canRequest) {
                    notifRequestAttempted = true
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    kaOpenNotificationSettings(context)
                }
            },
        )
        StNote("悬浮窗与网关联动：开悬浮窗会先把网关拉起来；关网关时悬浮窗一起关，下次要用得重新打开。")
        StNote("悬浮窗权限、忽略电池优化、自启动三项都放行后，锁屏也能持续接收请求。")
        StNote("「当前保活状态」只算上面这 5 项基础检查；CPU 唤醒锁、熄屏 WiFi、" +
            "定时唤醒、自启动管理属于增强项，不影响那个分数。")
    }
}

@Composable
private fun KaSwitchGroup(
    context: Context,
    snap: KaSnapshot,
    onVersionBump: () -> Unit,
) {
    StSection(title = "保活方式") {
        StSwitchRow(
            title = "悬浮窗保活",
            hint = if (snap.floatingIntent && !snap.floatingRunning) {
                "正在启动…"
            } else {
                "小窗显示网关状态，降低被清理概率"
            },
            checked = snap.floatingIntent,
            onCheckedChange = { on -> kaToggleFloating(context, on, onVersionBump) },
        )
        StRowGap()
        StSwitchRow(
            title = "隐藏悬浮窗",
            hint = if (snap.floatingIntent) {
                "保活但不可见，网关照常运行"
            } else {
                "需先开启「悬浮窗保活」后才会生效"
            },
            checked = snap.floatingStealth,
            onCheckedChange = { on -> kaToggleFloatingStealth(context, on, onVersionBump) },
        )
        StRowGap()
        WbRow(
            title = "前台服务通知",
            hint = "系统要求，网关运行时常驻，无法关闭",
            trailing = {
                WbBadge(
                    text = if (snap.gatewayRunning) "常驻中" else "未运行",
                    tone = if (snap.gatewayRunning) WbBadgeTone.Ok else WbBadgeTone.Neutral,
                )
            },
        )
        StRowGap()
        StSwitchRow(
            title = "CPU 唤醒锁",
            hint = "锁屏后保持 CPU 运行，更耗电",
            checked = snap.wakelock,
            onCheckedChange = { on ->
                KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_WAKELOCK, on)
                onVersionBump()
                val running = GatewayService.isRunning()
                if (on) {
                    stToast(
                        context,
                        if (running) "已开启；重启网关后生效（更耗电）"
                        else "已开启，锁屏后保持 CPU 运行（更耗电）",
                    )
                } else {
                    stToast(
                        context,
                        if (running) "已关闭；重启网关后释放唤醒锁" else "已关闭",
                    )
                }
            },
        )
        StRowGap()
        StSwitchRow(
            title = "熄屏保持 WiFi 活跃",
            hint = "锁屏后 WiFi 不休眠，更耗电",
            checked = snap.wifiLock,
            onCheckedChange = { on ->
                KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_WIFI_LOCK, on)
                GatewayService.applyWifiLockSetting(context, on)
                onVersionBump()
                stToast(
                    context,
                    when {
                        on && GatewayService.isRunning() -> "已开启，熄屏后 WiFi 不再休眠（更耗电）"
                        on -> "已开启；启动网关后生效（更耗电）"
                        GatewayService.isRunning() -> "已关闭，WiFi 锁已释放"
                        else -> "已关闭"
                    },
                )
            },
        )
        StRowGap()
        StSwitchRow(
            title = "定时唤醒活动任务",
            hint = "App 被划掉后仍按点执行活动任务",
            checked = snap.alarmTask,
            onCheckedChange = { on ->
                val prev = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_ALARM_TASK, false)
                KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_ALARM_TASK, on)
                val applied = runCatching { ReviveAlarm.applySetting(context, on) }
                    .onFailure {
                        android.util.Log.e("WBGATEWAY", "定时唤醒：应用开关失败", it)
                    }.getOrDefault(false)
                if (!applied) {
                    KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_ALARM_TASK, prev)
                }
                onVersionBump()
                stToast(
                    context,
                    when {
                        !applied ->
                            "定时唤醒没能排上，开关已恢复原状。请到系统设置里给本应用放行" +
                                "「闹钟和提醒」与后台运行后重试"
                        on -> "已开启，App 被划掉后仍会按点跑活动任务"
                        else -> "已关闭，App 被划掉后不再跑活动任务"
                    },
                )
            },
        )
        StRowGap()
        // 2026-11-26 用户报「修开机自启，卡片重叠」：原来是独立 WbCard 紧贴上一张卡（无间距→视觉重叠），
        // 且只有说明没有开关。改成组内 StSwitchRow，BootReceiver 读同一个键。
        StSwitchRow(
            title = "开机自启",
            hint = "重启手机后自动恢复网关",
            checked = snap.bootStart,
            onCheckedChange = { on ->
                KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_BOOT_START, on)
                onVersionBump()
                stToast(context, if (on) "已开启开机自启" else "已关闭开机自启")
            },
        )
    }
}

private fun kaToggleFloating(context: Context, on: Boolean, onVersionBump: () -> Unit) {
    if (!on) {
        KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_FLOATING, false)
        FloatingService.stop(context)
        onVersionBump()
        stToast(context, "已关闭悬浮窗保活")
        return
    }
    if (!kaHasOverlayPermission(context)) {
        stToast(context, "请先授予悬浮窗权限")
        kaOpenOverlaySettings(context)
        onVersionBump()
        return
    }
    val oldIntent = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_FLOATING, false)
    KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_FLOATING, true)
    try {
        val startedGateway = kaStartGatewayIfNeeded(context)
        if (!GatewayService.isRunning() && !startedGateway) {
            throw IllegalStateException("网关未能启动")
        }
        if (!FloatingService.isRunning) FloatingService.start(context)
        onVersionBump()
        if (startedGateway && AccountStore.get(context).size() == 0) {
            stToast(context, "悬浮窗已开；还没有账号，先到「渠道」页登录")
        } else {
            stToast(context, "已开启悬浮窗保活" + if (startedGateway) "（已同时启动网关）" else "")
        }
    } catch (t: Throwable) {
        KeepAlivePrefs.setBool(context, KeepAlivePrefs.KEY_FLOATING, oldIntent)
        if (!oldIntent) runCatching { FloatingService.stop(context) }
        onVersionBump()
        android.util.Log.e("WBGATEWAY", "保活页：开启悬浮窗失败", t)
        stToast(context, "开启悬浮窗失败：" + (t.message ?: t.javaClass.simpleName))
    }
}

private fun kaToggleFloatingStealth(context: Context, on: Boolean, onVersionBump: () -> Unit) {
    if (on && !kaHasOverlayPermission(context)) {
        stToast(context, "请先授予悬浮窗权限")
        kaOpenOverlaySettings(context)
        onVersionBump()
        return
    }
    FloatingService.setStealthToggle(context, on)
    onVersionBump()
    stToast(
        context,
        if (on) "已开启隐藏悬浮窗（保活但不可见）" else "已恢复显示悬浮窗",
    )
}

@Composable
private fun KaPermissionGroup(
    context: Context,
    snap: KaSnapshot,
    onVersionBump: () -> Unit,
    onRequestNotifPermission: () -> Unit,
) {
    StSection(title = "系统权限") {
        KaPermRow(
            title = "悬浮窗权限",
            hint = "悬浮窗保活的前提；未授予时开关会被拦下",
            badge = if (snap.overlay) "已授权" else "未授权",
            tone = if (snap.overlay) WbBadgeTone.Ok else WbBadgeTone.Warn,
            onClick = {
                if (kaHasOverlayPermission(context)) {
                    stToast(context, "已授予悬浮窗权限")
                } else {
                    kaOpenOverlaySettings(context)
                }
            },
        )
        StRowGap()
        KaPermRow(
            title = "忽略电池优化",
            hint = "不放行时系统会在息屏后掐掉后台",
            badge = if (snap.battery) "已忽略" else "未设置",
            tone = if (snap.battery) WbBadgeTone.Ok else WbBadgeTone.Warn,
            onClick = {
                if (kaIgnoringBattery(context)) {
                    stToast(context, "已忽略电池优化")
                } else {
                    kaOpenBatterySettings(context)
                }
                onVersionBump()
            },
        )
        StRowGap()
        KaPermRow(
            title = "通知权限",
            hint = "前台服务的常驻通知需要它才显示得出来",
            badge = if (snap.notif) "已授权" else "未授权",
            tone = if (snap.notif) WbBadgeTone.Ok else WbBadgeTone.Warn,
            onClick = {
                if (kaHasNotificationPermission(context)) {
                    stToast(context, "已授权通知权限")
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    onRequestNotifPermission()
                } else {
                    kaOpenNotificationSettings(context)
                }
            },
        )
        StRowGap()
        KaPermRow(
            title = "自启动管理",
            hint = "各家 ROM 的自启动白名单；系统不提供查询，只能手动确认",
            badge = "手动设置",
            tone = WbBadgeTone.Neutral,
            onClick = { kaOpenAutoStartSettings(context) },
        )
    }
}

@Composable
private fun KaPermRow(
    title: String,
    hint: String,
    badge: String,
    tone: WbBadgeTone,
    onClick: () -> Unit,
) {
    WbRow(
        title = title,
        hint = hint,
        onClick = onClick,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(WbTheme.dimens.xs),
            ) {
                WbBadge(text = badge, tone = tone)
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = WbTheme.colors.textTertiary,
                    modifier = Modifier.size(WbTheme.dimens.iconList),
                )
            }
        },
    )
}

private class KaSnapshot(
    val overlay: Boolean,
    val battery: Boolean,
    val notif: Boolean,
    val floatingRunning: Boolean,
    val floatingIntent: Boolean,
    val floatingStealth: Boolean,
    val gatewayRunning: Boolean,
    val wakelock: Boolean,
    val wifiLock: Boolean,
    val alarmTask: Boolean,
    val bootStart: Boolean,
) {
    val score: Int
        get() = listOf(overlay, battery, notif, floatingRunning, gatewayRunning).count { it }
}

private class KaCheck(
    val label: String,
    val state: String,
    val ok: Boolean,
)

@Composable
private fun KaStatusCard(snap: KaSnapshot) {
    val colors = WbTheme.colors
    val score = snap.score
    // 口径说明：score 只统计下面 5 项基础检查（网关/悬浮窗/悬浮窗权限/电池/通知），
    // 页面上另有 CPU 唤醒锁、熄屏 WiFi、定时唤醒、自启动管理 4 个开关项，它们是
    // 可选的增强手段，不进这个分数——全关掉也不代表基础保活没配好，
    // 所以文案只说「基础保活」，不把分数说成整页保活的完成度。
    val title = when {
        score >= 5 -> "基础保活已配置（5/5）"
        score >= 3 -> "基础保活部分配置（" + score + "/5）"
        else -> "基础保活未配置（" + score + "/5）"
    }
    val titleColor = when {
        score >= 5 -> colors.ok
        score >= 3 -> colors.warn
        else -> colors.bad
    }

    val checks = listOf(
        KaCheck(
            label = "网关运行中",
            state = if (snap.gatewayRunning) "运行中" else "未启动",
            ok = snap.gatewayRunning,
        ),
        KaCheck(
            label = "悬浮窗已开",
            state = when {
                snap.floatingRunning -> "已开"
                snap.floatingIntent -> "启动中"
                else -> "未开"
            },
            ok = snap.floatingRunning,
        ),
        KaCheck(
            label = "悬浮窗权限",
            state = if (snap.overlay) "已授权" else "未授权",
            ok = snap.overlay,
        ),
        KaCheck(
            label = "忽略电池优化",
            state = if (snap.battery) "已忽略" else "未设置",
            ok = snap.battery,
        ),
        KaCheck(
            label = "通知权限",
            state = if (snap.notif) "已授权" else "未授权",
            ok = snap.notif,
        ),
    )

    WbCard {
        Text(
            text = "当前保活状态",
            style = WbTheme.type.caption,
            color = colors.textSecondary,
        )
        Spacer(Modifier.height(StSpace.xxs))
        Text(
            text = title,
            style = WbTheme.type.heading,
            color = titleColor,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(StSpace.md))
        checks.forEach { check -> KaCheckRow(check) }
    }
    Spacer(Modifier.height(StSpace.sm))
}

@Composable
private fun KaCheckRow(check: KaCheck) {
    val colors = WbTheme.colors
    val mark = if (check.ok) colors.ok else colors.warn
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(StSpace.sm),
    ) {
        Box(
            Modifier
                .size(WbTheme.dimens.dotMd)
                .clip(WbShapes.pill())
                .background(mark),
        )
        Text(
            text = check.label,
            modifier = Modifier.weight(1f),
            style = WbTheme.type.body,
            color = colors.textPrimary,
        )
        Text(
            text = check.state,
            style = WbTheme.type.caption,
            color = mark,
        )
    }
}

private const val KA_POLL_MS = 1200L

private fun readSnapshot(context: Context): KaSnapshot = KaSnapshot(
    overlay = kaHasOverlayPermission(context),
    battery = kaIgnoringBattery(context),
    notif = kaHasNotificationPermission(context),
    floatingRunning = FloatingService.isRunning,
    floatingIntent = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_FLOATING, false),
    floatingStealth = FloatingService.stealthEnabled(context),
    gatewayRunning = GatewayService.isRunning(),
    wakelock = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_WAKELOCK, true),
    wifiLock = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_WIFI_LOCK, true),
    alarmTask = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_ALARM_TASK, false),
    bootStart = KeepAlivePrefs.getBool(context, KeepAlivePrefs.KEY_BOOT_START, true),
)

private fun kaHasOverlayPermission(context: Context): Boolean =
    Settings.canDrawOverlays(context)

private fun kaIgnoringBattery(context: Context): Boolean = try {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    pm.isIgnoringBatteryOptimizations(context.packageName)
} catch (e: Exception) {
    false
}

private fun kaHasNotificationPermission(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

private fun kaOpenOverlaySettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                .setData(("package:" + context.packageName).toUri()),
        )
    } catch (e: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        } catch (e2: Exception) {
            stToast(context, "打不开悬浮窗设置，请到 系统设置 - 应用 - 特殊权限 里授予")
        }
    }
}

private fun kaOpenBatterySettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(("package:" + context.packageName).toUri()),
        )
    } catch (e: Exception) {
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (e2: Exception) {
            stToast(context, "打不开电池优化设置，请到 系统设置 - 电池 里手动放行")
        }
    }
}

private fun kaOpenNotificationSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    } catch (e: Exception) {
        stToast(context, "打不开通知设置，请到 系统设置 - 通知 里允许")
    }
}

private fun kaOpenAutoStartSettings(context: Context) {
    val candidates = listOf(
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        "com.huawei.systemmanager" to
            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.coloros.safecenter" to
            "com.coloros.safecenter.startupapp.StartupAppListActivity",
        "com.oppo.safe" to "com.oppo.safe.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to
            "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
        "com.letv.android.letvsafe" to "com.letv.android.letvsafe.AutobootManageActivity",
        "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
        "com.meizu.safe" to "com.meizu.safe.security.SHOW_APPSEC",
    )
    for ((pkg, cls) in candidates) {
        try {
            context.startActivity(Intent().setClassName(pkg, cls))
            return
        } catch (e: Exception) {
        }
    }
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(("package:" + context.packageName).toUri()),
        )
        stToast(context, "请在本页的「权限 / 自启动」里允许本应用自启动")
    } catch (e: Exception) {
        stToast(context, "打不开自启动管理，请到 系统设置 - 应用 里手动允许自启动")
    }
}

private fun kaStartGatewayIfNeeded(context: Context): Boolean {
    if (GatewayService.isRunning()) return false
    GatewayService.lastError = ""
    return try {
        GatewayService.start(context)
        true
    } catch (t: Throwable) {
        android.util.Log.e("WBGATEWAY", "保活页：拉起网关失败", t)
        stToast(context, "拉起网关失败：" + (t.message ?: t.javaClass.simpleName))
        false
    }
}
