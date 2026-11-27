package com.ribbon.gateway.ui.screen.logs

/**
 * 日志详情里「免费额度」那一行的判据（纯函数，无 Compose / Android 依赖，可纯 JVM 单测）。
 *
 * 抽出来的理由和 RecentFormat.kt 一样：这条规则是「有值才显示、无值不占位」的判据，
 * 写死在 Composable 里没法测，而它正好是最容易写出**假信息**的地方 ——
 * 把 false 显示成「否」、把「本次用到」说成「免费」。
 *
 * ⚠️ **本行文案不许出现「免费」二字**：
 * 这一笔走了免费额度，**不代表**积分不会被扣 —— 项目里没有任何渠道在 chat 成功后
 * 按「是否免费额度」决定扣不扣（唯一的本地扣减入口 deductTokensOnSuccess 只判渠道、
 * 从不判 freeQuota，而它随 Marvis 渠道一起在 2026-11-27 被删除）。
 * 写成「免费」就是替代码打包票（AGENTS.md 第十节「文案必须与代码行为一致」）。
 *
 * 它真正的因果链只有两条：
 * 1. 选号优先级：`AccountStore.creditsRank` 命中免费额度模型直接返回 0.0（优先选它）
 * 2. 模型列表徽标：`ModelsPage` 读 `ModelPrefs.isFreeQuota` 显示「免费额度」
 *
 * 「本次」不是「永久」：本字段是**每条请求**的上游 usage 快照，
 * 而「这个模型是否免费额度」是另一套 24 小时 TTL 的标记（`ModelPrefs.FREE_TTL_MS`）。
 * 两者不是一回事，不许混用说法。
 *
 * ## 为什么 label 是「额度」而不是「免费额度」
 *
 * `DetailLine` 是两列布局：label 是左列、`width(64.dp)` 固定、最显眼；value 是右列、补充说明。
 * label 写「免费额度」= **主位说「免费」、次位才说「仍按用量扣」**，等于把反证放在用户不看的位置，
 * 主位那句照样会被读成承诺。
 * 而且本文件其余 token 行的 label 全是 2 字（输入/输出/缓存/推理/总计），4 字会破坏视觉对齐。
 *
 * 所以：label 用中性的「额度」（2 字对齐），「免费」与「积分仍按用量扣」**同现**在 value 里 ——
 * 用户读到「免费」的同一个句子里就读到反证，无法只读走前一半。
 *
 * ## 判据是「两个事实必须同现」，不是「禁止出现某个词」
 *
 * 禁词表会误杀正确表达（比如将来要写「免费额度已用完」也会被挡）。
 * 本行只堵一种情况：说了「免费」却不说「仍扣」。见 FreeQuotaLineTest。
 *
 * @return false 时返回 null（整行不显示）；true 时返回「标签 to 值」。
 */
internal fun freeQuotaLine(freeQuota: Boolean): Pair<String, String>? =
    if (!freeQuota) null
    else "额度" to "本次免费额度 · 积分仍按用量扣"
