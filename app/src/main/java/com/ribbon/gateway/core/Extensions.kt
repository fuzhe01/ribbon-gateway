package com.ribbon.gateway.core

/** 跨包复用的小工具扩展；单文件私有的扩展写在各自文件里。 */

/**
 * 值为 0 时取候选值，可链式挨个试上游字段名。
 * 只判 0，不判负数或 NaN；上游用 -1 表示缺失时需显式判 >= 0。
 */
inline fun Double.ifZero(fallback: () -> Double): Double =
    if (this == 0.0) fallback() else this

/** 不是空白字符。 */
fun Char.isNotWhitespace(): Boolean = !isWhitespace()
