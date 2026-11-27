package com.ribbon.gateway.core

/**
 * 项目通用扩展函数。
 *
 * 只放**跨包复用**的小工具。单文件私有的扩展写在各自文件里，
 * 不要往这里堆 —— 这个文件一旦膨胀就变成第二个「工具类垃圾场」。
 */

/**
 * 值为 0 时换一个候选。
 *
 * 用于「上游字段名不确定，挨个试」的场景：
 * ```kotlin
 * val total = data.optDouble("credit", 0.0)
 *     .ifZero { data.optDouble("balance", 0.0) }
 *     .ifZero { data.optDouble("remaining", 0.0) }
 * ```
 *
 * 为什么不用 `takeIf { it != 0.0 } ?: fallback`：
 * 那样每个候选都要写一遍 lambda，链式写不出来。
 *
 * 注意：**只判 0**，不判负数或 NaN。上游用 -1 表示「无此字段」时
 * 这个函数不适用，得显式判 `>= 0`。
 */
inline fun Double.ifZero(fallback: () -> Double): Double =
    if (this == 0.0) fallback() else this

/** 不是空白字符。 */
fun Char.isNotWhitespace(): Boolean = !isWhitespace()
