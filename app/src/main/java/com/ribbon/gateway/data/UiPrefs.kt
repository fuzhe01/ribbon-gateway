package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences

/**
 * UI 偏好。
 *
 * 对照旧项目 UiPrefs，只保留 UI 用到的键。
 */
object UiPrefs {
    private const val FILE = "ui"

    const val KEY_LOG_RAW_TAB = "log_raw_tab"
    const val KEY_LOG_FILTER = "log_filter"
    const val KEY_LOG_STATS_RANGE = "log_stats_range"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun logRawTab(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LOG_RAW_TAB, false)

    fun setLogRawTab(ctx: Context, raw: Boolean) {
        sp(ctx).edit().putBoolean(KEY_LOG_RAW_TAB, raw).apply()
    }

    fun logFilter(ctx: Context): String = sp(ctx).getString(KEY_LOG_FILTER, "") ?: ""

    fun setLogFilter(ctx: Context, filter: String) {
        sp(ctx).edit().putString(KEY_LOG_FILTER, filter).apply()
    }

    fun logStatsRange(ctx: Context): Int = sp(ctx).getInt(KEY_LOG_STATS_RANGE, 1)

    fun setLogStatsRange(ctx: Context, range: Int) {
        sp(ctx).edit().putInt(KEY_LOG_STATS_RANGE, range).apply()
    }
}

/**
 * 模型偏好（可见性、免费额度标记）。
 *
 * 对照旧项目 ModelPrefs，只保留 UI 用到的成员。
 */
object ModelPrefs {
    private const val FILE = "model_prefs"
    private const val K_VISIBLE = "visible"
    private const val K_GONE = "gone"
    private const val K_FREE_QUOTA = "free_quota"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isVisible(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_VISIBLE/$modelKey", true)

    fun setVisible(ctx: Context, modelKey: String, visible: Boolean) {
        sp(ctx).edit().putBoolean("$K_VISIBLE/$modelKey", visible).apply()
    }

    fun isModelGone(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_GONE/$modelKey", false)

    fun isFreeQuota(ctx: Context, modelKey: String): Boolean =
        sp(ctx).getBoolean("$K_FREE_QUOTA/$modelKey", false)

    fun unmarkFreeQuota(ctx: Context, modelKey: String) {
        sp(ctx).edit().remove("$K_FREE_QUOTA/$modelKey").apply()
    }
}
