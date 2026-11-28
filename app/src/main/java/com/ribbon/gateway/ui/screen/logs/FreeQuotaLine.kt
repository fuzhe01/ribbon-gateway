package com.ribbon.gateway.ui.screen.logs

/**
 * 日志详情「额度」行的判据（纯函数，可 JVM 单测）。
 * freeQuota=false 返回 null 整行不显示；true 时「免费」与「积分仍按用量扣」同现在 value 里
 * （免费额度只影响选号优先级与模型徽标，不代表不扣积分）。见 FreeQuotaLineTest。
 */
internal fun freeQuotaLine(freeQuota: Boolean): Pair<String, String>? =
    if (!freeQuota) null
    else "额度" to "本次免费额度 · 积分仍按用量扣"
