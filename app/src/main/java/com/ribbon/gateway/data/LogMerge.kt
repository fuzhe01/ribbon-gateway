package com.ribbon.gateway.data

/**
 * 合并日志行：新条目在前，旧条目在后，去重并截断。
 *
 * ## 为什么要去重
 *
 * 日志每行都带 `MM-dd HH:mm  内容` 前缀（分钟精度）。同一分钟内重复写入
 * 相同内容会产生完全相同的行；重启后补写同一批也会。不去重的话，
 * 「1 分钟内刷新 3 次」就会看到 3 条一模一样的记录，用户以为出了 3 次问题。
 *
 * ## 为什么新条目在前
 *
 * UI 直接按行显示，最关心的「刚刚发生了什么」必须在最上面，不用滚动。
 * 这与 `AutoTaskPrefs.appendLog` 的写入顺序一致。
 *
 * ## 为什么保留上限而不是无限追加
 *
 * SharedPreferences 存的是单个字符串，无限追加会让每次读写都变慢
 * （`getString` 会把整个串读进内存）。[LOG_KEEP] = 60 条足够覆盖
 * 「最近几次自动任务」，再早的记录用户也不会看。
 *
 * ## 纯函数
 *
 * 不碰 Context、不读时间、不做 IO —— 可以在纯 JVM 单测里直接验证。
 *
 * @param oldLines 已存在的日志行（新的在前）。
 * @param fresh 本次要追加的行（新的在前）。
 * @param keep 最多保留多少行。
 * @return 合并后的行列表，长度不超过 [keep]。
 */
fun mergeLogLines(
    oldLines: List<String>,
    fresh: List<String>,
    keep: Int = 60,
): List<String> {
    if (keep <= 0) return emptyList()
    if (fresh.isEmpty()) return oldLines.take(keep)

    // 新条目在前；用 LinkedHashSet 保序去重
    val merged = LinkedHashSet<String>(fresh.size + oldLines.size)
    merged.addAll(fresh.filter { it.isNotBlank() })
    merged.addAll(oldLines.filter { it.isNotBlank() })

    return merged.take(keep)
}
