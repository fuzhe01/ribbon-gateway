package com.ribbon.gateway.data

/**
 * 合并日志行（纯函数）：新条目在前，保序去重，最多保留 [keep] 行。
 * @param oldLines 已存在的日志行（新的在前）。
 * @param fresh 本次要追加的行（新的在前）。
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

/**
 * 一批续期日志的结果统计。
 *
 * @param total 这一批写入了几个号的结果
 * @param failed 其中失败几个
 */
data class RenewBatch(val total: Int, val failed: Int) {
    /** 这一批有没有失败。批为空表示还没跑过，不算失败。 */
    val anyFailed: Boolean get() = failed > 0

    /** 这一批是不是一个都没成。 */
    val allFailed: Boolean get() = total > 0 && failed == total
}

/** 续期失败行的固定措辞。 */
const val RENEW_FAIL_MARK = "续期未成功"

/**
 * 取最近一批续期日志的结果统计。
 *
 * 同一批的每一行共享同一个 `MM-dd HH:mm` 前缀，不同批前缀不同，
 * 所以「连续若干行前缀相同」就是一批。
 *
 * @param lines 日志行，新的在前。
 */
fun renewBatchOf(lines: List<String>): RenewBatch {
    val first = lines.firstOrNull() ?: return RenewBatch(0, 0)
    val stamp = renewStampOf(first)
    if (stamp.isEmpty()) {
        return RenewBatch(1, if (first.contains(RENEW_FAIL_MARK)) 1 else 0)
    }
    var total = 0
    var failed = 0
    for (line in lines) {
        if (renewStampOf(line) != stamp) break
        total++
        if (line.contains(RENEW_FAIL_MARK)) failed++
    }
    return RenewBatch(total, failed)
}

/** 取日志行的 `MM-dd HH:mm` 前缀。没有双空格分隔时返回空串。 */
private fun renewStampOf(line: String): String {
    val i = line.indexOf("  ")
    return if (i > 0) line.substring(0, i) else ""
}
