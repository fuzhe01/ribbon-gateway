package com.ribbon.gateway.data

/**
 * 最近一批续期的结果统计。
 *
 * ## 为什么需要「一批」而不是「一行」
 *
 * 续期日志（[AutoTaskPrefs.renewLog]）每行格式是 `MM-dd HH:mm  内容`，
 * 一批 N 个号一次写 N 行，**时间戳（分钟精度）相同**。所以「最近一次续期」
 * 是一批（同时间戳的那几行），不是一行。
 *
 * 只看首行会算错：一批 3 个号里第 1 个成功、后 2 个失败时，首行是「续期成功」，
 * 只判首行会显示正常态，而实际 2/3 失败。
 *
 * ## 批边界怎么定
 *
 * 取日志最前面那几行里，与首行**时间戳前缀相同**的行。日志新条目在最前
 * （[AutoTaskPrefs.appendLog] 的写入顺序），所以从前向后扫到时间戳变化即为批尾。
 *
 * 时间戳是 `MM-dd HH:mm`（11 个字符），同分钟内多批会被并成一批 —— 这个误差
 * 可以接受：连续两次自动续期不会落在同一分钟（续期间隔以小时计）。
 */
data class RenewBatch(
    /** 本批总行数。0 表示日志为空（从没跑过）。 */
    val total: Int = 0,

    /** 本批失败行数。 */
    val failed: Int = 0,

    /** 本批成功行数。 */
    val succeeded: Int = 0,
) {
    /** 本批是否有失败。空批次（没跑过）不算失败。 */
    val anyFailed: Boolean get() = failed > 0

    /** 本批是否全部失败。空批次不算。 */
    val allFailed: Boolean get() = total > 0 && failed == total

    /** 本批是否全部成功。空批次不算。 */
    val allSucceeded: Boolean get() = total > 0 && failed == 0
}

/**
 * 从续期日志行解析最近一批的结果。
 *
 * @param lines 续期日志按行拆分，新条目在最前。
 * @return 最近一批的统计。空输入返回 [RenewBatch] 默认值（total = 0）。
 */
fun renewBatchOf(lines: List<String>): RenewBatch {
    if (lines.isEmpty()) return RenewBatch()

    // 首行形如 "MM-dd HH:mm  内容"，取前 11 个字符作时间戳
    val head = lines.first()
    val stamp = if (head.length >= 11) head.substring(0, 11) else ""
    if (stamp.isEmpty()) return RenewBatch()

    // 从前往后收集同批的行（时间戳相同）
    var total = 0
    var failed = 0
    for (line in lines) {
        val lineStamp = if (line.length >= 11) line.substring(0, 11) else ""
        if (lineStamp != stamp) break
        total++
        if (isFailureLine(line)) failed++
    }
    return RenewBatch(total = total, failed = failed, succeeded = total - failed)
}

/**
 * 这一行是否代表续期失败。
 *
 * 判据是包里唯一的失败标记词「未成功」：
 * - 成功行写「续期成功」
 * - 失败行写「续期未成功（原因）」
 *
 * 不匹配「失败」二字，因为有些渠道的错误原因里带「失败」但不代表续期本身失败
 * （例如「上游返回失败」出现在成功行的补充说明里）。只认「续期未成功」这个前缀。
 */
private fun isFailureLine(line: String): Boolean {
    // 去掉时间戳前缀（11 字符）再判
    val body = if (line.length > 11) line.substring(11) else line
    return body.contains("续期未成功")
}
