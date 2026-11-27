package com.ribbon.gateway.ui

import java.util.Locale

/**
 * 界面数字格式化工具。
 *
 * 对照旧项目 `ap-aggregator-open` 的 `Ui` 对象，只保留 UI 用到的三个格式化函数。
 */
object Ui {
    fun formatNum(v: Double): String {
        val abs = Math.abs(v)
        if (abs >= 100_000_000) {
            return trimZero(v / 100_000_000) + "亿"
        }
        if (abs >= 10_000) {
            return trimZero(v / 10_000) + "万"
        }
        val rounded = Math.round(v * 100) / 100.0
        return if (rounded == Math.floor(rounded)) String.format(Locale.US, "%,.0f", rounded)
        else String.format(Locale.US, "%,.2f", rounded)
    }

    private fun trimZero(v: Double): String {
        val r = Math.round(v * 10) / 10.0
        return if (r == Math.floor(r)) String.format(Locale.US, "%,.0f", r)
        else String.format(Locale.US, "%,.1f", r)
    }

    fun formatNumExact(v: Double): String {
        val rounded = Math.round(v * 100) / 100.0
        return if (rounded == Math.floor(rounded)) String.format(Locale.US, "%,.0f", rounded)
        else String.format(Locale.US, "%,.2f", rounded)
    }

    fun formatCapacity(t: Int): String = when {
        t <= 0 -> "—"
        t % 1_000_000 == 0 -> "${t / 1_000_000}M"
        t % 1_048_576 == 0 -> "${t / 1_048_576}M"
        t % 1_000 == 0 -> {
            val k = t / 1_000
            if (k >= 1_000) {
                val hundredths = (t + 5_000) / 10_000
                if (hundredths % 100 == 0) "${hundredths / 100}M"
                else "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}M"
            } else "${k}K"
        }
        t % 1_024 == 0 -> "${t / 1_024}K"
        else -> {
            val tenths = (t + 50) / 100
            if (tenths % 10 == 0) "${tenths / 10}K"
            else "${tenths / 10}.${tenths % 10}K"
        }
    }
}
