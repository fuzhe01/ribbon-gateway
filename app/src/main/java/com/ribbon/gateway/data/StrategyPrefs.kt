package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences
import com.ribbon.gateway.core.TimeSource

/**
 * 路由与容错策略偏好。
 *
 * getter 是无参属性（内部读缓存的 SharedPreferences），setter 带 Context。
 * 这样 UI 的 `StrategyPrefs.maxGlobal` 不用每次传 ctx。
 */
object StrategyPrefs {
    private const val FILE = "strategy_prefs"
    private const val K_STRATEGY = "strategy_id"
    private const val K_STICKY = "sticky_enabled"
    private const val K_MODEL_COOLDOWN_S = "model_cooldown_s"
    private const val K_MODEL_COOLDOWN_CAP_S = "model_cooldown_cap_s"
    private const val K_ACCOUNT_COOLDOWN_CAP_S = "account_cooldown_cap_s"
    private const val K_RATE_LIMIT_COOLDOWN_S = "rate_limit_cooldown_s"
    private const val K_BREAKER_THRESHOLD = "breaker_threshold"
    private const val K_BREAKER_OPEN_S = "breaker_open_s"
    private const val K_BREAKER_HALF_OPEN = "breaker_half_open"
    private const val K_MAX_PER_ACCOUNT = "max_per_account"
    private const val K_MIN_INTERVAL_MS = "min_interval_ms"
    private const val K_MAX_GLOBAL = "max_global"
    private const val K_QUEUE_TIMEOUT_S = "queue_timeout_s"
    private const val K_QUEUE_RESERVE_S = "queue_reserve_s"
    private const val K_MAX_ATTEMPTS = "max_attempts"
    private const val K_REQUEST_TIMEOUT_S = "request_timeout_s"

    @Volatile private var cached: SharedPreferences? = null

    fun attach(ctx: Context) {
        cached = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun sp(ctx: Context?): SharedPreferences? =
        cached ?: ctx?.applicationContext?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ── 读（无参属性） ──────────────────────────────────────────────

    val strategyId: String get() = sp(null)?.getString(K_STRATEGY, "failover") ?: "failover"
    val stickyEnabled: Boolean get() = sp(null)?.getBoolean(K_STICKY, true) ?: true
    val modelCooldownMs: Long get() = (sp(null)?.getLong(K_MODEL_COOLDOWN_S, 300L) ?: 300L) * 1000
    val modelCooldownCapMs: Long get() = (sp(null)?.getLong(K_MODEL_COOLDOWN_CAP_S, 3600L) ?: 3600L) * 1000
    val accountCooldownCapMs: Long get() = (sp(null)?.getLong(K_ACCOUNT_COOLDOWN_CAP_S, 3600L) ?: 3600L) * 1000
    val rateLimitCooldownMs: Long get() = (sp(null)?.getLong(K_RATE_LIMIT_COOLDOWN_S, 60L) ?: 60L) * 1000
    val breakerFailureThreshold: Int get() = sp(null)?.getInt(K_BREAKER_THRESHOLD, 5) ?: 5
    val breakerOpenMs: Long get() = (sp(null)?.getLong(K_BREAKER_OPEN_S, 60L) ?: 60L) * 1000
    val breakerHalfOpenSuccess: Int get() = sp(null)?.getInt(K_BREAKER_HALF_OPEN, 2) ?: 2
    val maxPerAccount: Int get() = sp(null)?.getInt(K_MAX_PER_ACCOUNT, 0) ?: 0
    val minRequestIntervalMs: Long get() = sp(null)?.getLong(K_MIN_INTERVAL_MS, 0L) ?: 0L
    val maxGlobal: Int get() = sp(null)?.getInt(K_MAX_GLOBAL, 0) ?: 0
    val queueTimeoutMs: Long get() = (sp(null)?.getLong(K_QUEUE_TIMEOUT_S, 60L) ?: 60L) * 1000
    val queueReserveMs: Long get() = (sp(null)?.getLong(K_QUEUE_RESERVE_S, 5L) ?: 5L) * 1000

    /**
     * 单请求最多换几个号（故障转移重试次数）。
     *
     * **与 [breakerFailureThreshold] 是两回事**：
     * - 这个管「一次请求内换几个号重试」
     * - breakerFailureThreshold 管「连续失败几次触发熔断」
     * 旧实现把两者混成一个，导致改一个另一个跟着变。
     */
    val maxAttempts: Int get() = sp(null)?.getInt(K_MAX_ATTEMPTS, 3) ?: 3

    /** 单次上游请求的超时（毫秒）。与 [queueTimeoutMs]（排队超时）独立。 */
    val requestTimeoutMs: Long get() = (sp(null)?.getLong(K_REQUEST_TIMEOUT_S, 120L) ?: 120L) * 1000

    // ── 写（带 ctx） ────────────────────────────────────────────────

    fun setStrategy(ctx: Context, id: String) {
        sp(ctx)?.edit()?.putString(K_STRATEGY, id)?.apply()
    }

    fun setStickyEnabled(ctx: Context, on: Boolean) {
        sp(ctx)?.edit()?.putBoolean(K_STICKY, on)?.apply()
    }

    fun setModelCooldownSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_MODEL_COOLDOWN_S, seconds)?.apply()
    }

    fun setModelCooldownCapSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_MODEL_COOLDOWN_CAP_S, seconds)?.apply()
    }

    fun setAccountCooldownCapSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_ACCOUNT_COOLDOWN_CAP_S, seconds)?.apply()
    }

    fun setRateLimitCooldownSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_RATE_LIMIT_COOLDOWN_S, seconds)?.apply()
    }

    fun setBreakerThreshold(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_BREAKER_THRESHOLD, v)?.apply()
    }

    fun setBreakerOpenSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_BREAKER_OPEN_S, seconds)?.apply()
    }

    fun setBreakerHalfOpen(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_BREAKER_HALF_OPEN, v)?.apply()
    }

    fun setMaxPerAccount(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_PER_ACCOUNT, v)?.apply()
    }

    fun setMinRequestIntervalMs(ctx: Context, v: Long) {
        sp(ctx)?.edit()?.putLong(K_MIN_INTERVAL_MS, v)?.apply()
    }

    fun setMaxGlobal(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_GLOBAL, v)?.apply()
    }

    fun setQueueTimeoutSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_QUEUE_TIMEOUT_S, seconds)?.apply()
    }

    fun setQueueReserveSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_QUEUE_RESERVE_S, seconds)?.apply()
    }

    fun setMaxAttempts(ctx: Context, v: Int) {
        sp(ctx)?.edit()?.putInt(K_MAX_ATTEMPTS, v)?.apply()
    }

    fun setRequestTimeoutSec(ctx: Context, seconds: Long) {
        sp(ctx)?.edit()?.putLong(K_REQUEST_TIMEOUT_S, seconds)?.apply()
    }
}

/**
 * 每日日志清理偏好。
 */
object DailyLogPrefs {
    private const val FILE = "daily_log"
    private const val KEY_AUTO_CLEAN = "auto_clean"
    private const val KEY_CLEAN_HOUR = "clean_hour"
    private const val KEY_LAST_CLEAN_DAY = "last_clean_day"
    const val HOUR_DEFAULT = 0

    @Volatile private var cached: SharedPreferences? = null

    fun attach(ctx: Context) {
        cached = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun sp(ctx: Context?): SharedPreferences? =
        cached ?: ctx?.applicationContext?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun autoCleanOn(ctx: Context? = null): Boolean =
        sp(ctx)?.getBoolean(KEY_AUTO_CLEAN, true) ?: true

    fun cleanHour(ctx: Context? = null): Int =
        sp(ctx)?.getInt(KEY_CLEAN_HOUR, HOUR_DEFAULT) ?: HOUR_DEFAULT

    fun cleanHourLabel(ctx: Context? = null): String =
        String.format(java.util.Locale.US, "%02d:00", cleanHour(ctx))

    fun lastCleanDay(ctx: Context? = null): String =
        sp(ctx)?.getString(KEY_LAST_CLEAN_DAY, "") ?: ""

    fun setAutoClean(ctx: Context, on: Boolean) {
        sp(ctx)?.edit()?.putBoolean(KEY_AUTO_CLEAN, on)?.apply()
    }

    fun setCleanHour(ctx: Context, hour: Int) {
        sp(ctx)?.edit()?.putInt(KEY_CLEAN_HOUR, hour.coerceIn(0, 23))?.apply()
    }

    fun setLastCleanDay(ctx: Context, day: String) {
        sp(ctx)?.edit()?.putString(KEY_LAST_CLEAN_DAY, day)?.apply()
    }
}

/**
 * 保活偏好。
 */
object KeepAlivePrefs {
    private const val FILE = "keepalive"
    const val KEY_FLOATING = "floating_enabled"
    const val KEY_WAKELOCK = "wakelock_enabled"
    const val KEY_WIFI_LOCK = "wifi_lock_enabled"
    const val KEY_ALARM_TASK = "alarm_task_enabled"
    const val KEY_BOOT_START = "boot_start_enabled"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getBool(ctx: Context, key: String, def: Boolean = false): Boolean =
        sp(ctx).getBoolean(key, def)

    fun setBool(ctx: Context, key: String, value: Boolean) {
        sp(ctx).edit().putBoolean(key, value).apply()
    }

    // ── 按渠道的保活开关 ────────────────────────────────────────────
    //
    // 为什么按渠道而不是全局：不同渠道的续期成本差很多 ——
    // 有的要跑 OAuth 全流程，有的只读本地有效期。
    // 用户可能想保 A 渠道但让 B 渠道自然过期。

    private fun channelKey(channelId: String, kind: String) = "ch/$channelId/$kind"

    /** 该渠道是否开启了「续期保活」。 */
    fun isChannelReviveOn(ctx: Context, channelId: String): Boolean =
        getBool(ctx, channelKey(channelId, "revive"), false)

    fun setChannelRevive(ctx: Context, channelId: String, on: Boolean) {
        setBool(ctx, channelKey(channelId, "revive"), on)
    }

    /**
     * 该渠道是否开启了「唤醒时续期」。
     *
     * 与 [isChannelReviveOn] 的区别：
     * - revive：后台定时续期（闹钟触发）
     * - wakeRenew：只在用户打开 App / 屏幕亮起时补一次
     */
    fun channelWakeRenewOn(ctx: Context, channelId: String): Boolean =
        getBool(ctx, channelKey(channelId, "wake_renew"), false)

    fun setChannelWakeRenew(ctx: Context, channelId: String, on: Boolean) {
        setBool(ctx, channelKey(channelId, "wake_renew"), on)
    }

    /** 是否有任何渠道开着唤醒续期（避免每次唤醒都遍历全部 prefs）。 */
    fun anyChannelWakeRenewOn(ctx: Context): Boolean =
        sp(ctx).all.any { (k, v) -> k.startsWith("ch/") && k.endsWith("/wake_renew") && v == true }

    /**
     * 该渠道是否需要现在续期。
     *
     * 判据：开了续期保活 且 账号快过期了。
     */
    fun needsWakeRenew(ctx: Context, channelId: String, anyExpiringSoon: Boolean): Boolean =
        isChannelReviveOn(ctx, channelId) && anyExpiringSoon
}

/**
 * 日期键。用本地时区，跟 UI 上显示的"今天"一致。
 */
object DayKey {
    private val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)

    fun of(timeMs: Long): String = synchronized(fmt) { fmt.format(java.util.Date(timeMs)) }

    fun today(): String = of(com.ribbon.gateway.core.TimeSource.millis())
}
