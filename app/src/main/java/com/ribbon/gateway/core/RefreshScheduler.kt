package com.ribbon.gateway.core

import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.channel.RefreshFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * 凭据续期调度器：按渠道续期策略算触发时点（滚动=寿命百分比，固定到期点=寿命一成提前量），
 * 0–59 秒抖动错开多账号；网络失败 60 秒快速重试、其他失败 600 秒慢速重试、token 失效不重试。
 * arm()/stop() 推进世代号，在途任务发现世代号变化即放弃重试。
 */
class RefreshScheduler(
    private val scope: CoroutineScope,
    private val onRefresh: suspend (accountUid: String) -> Unit,
    private val onError: (accountUid: String, error: Throwable) -> Unit = { _, _ -> },
) {

    companion object {
        /** 签发时间未知时的兜底提前量：1 小时。 */
        const val LEAD_MS = 3_600_000L

        /** 网络类失败的快速重试间隔。 */
        const val RETRY_NETWORK_MS = 60_000L

        /** 其他失败的慢速重试间隔。 */
        const val RETRY_OTHER_MS = 600_000L

        /** 抖动上限：0–59 秒随机，错开多账号同时续期。 */
        const val JITTER_MAX_MS = 60_000L

        /**
         * 计算账号的续期触发时刻。与续期设置页展示同一套规则：
         * - FIXED：到期前按寿命一成提前（下限 30 分钟、上限 6 小时）
         * - ROLLING：签发 + 寿命 × renewAtPercent；续期票 24h 内到期时取更早者
         * - 签发时间未知：退回 expiresAtMs - [LEAD_MS]
         * expiresAtMs<=0（永久/未知）返回 0 表示不排期。
         */
        fun triggerAt(
            policy: com.ribbon.gateway.channel.RefreshCapability,
            expiresAtMs: Long,
            issuedAtMs: Long,
            refreshExpiresAtMs: Long = 0L,
            nowMs: Long = TimeSource.millis(),
        ): Long {
            if (expiresAtMs <= 0L) return 0L
            val issued = issuedAtMs.takeIf { it > 0 && it < expiresAtMs }
            val life = when {
                issued != null -> expiresAtMs - issued
                policy.lifespanMs > 0 -> policy.lifespanMs
                else -> return expiresAtMs - LEAD_MS
            }
            if (life <= 0) return expiresAtMs - LEAD_MS
            val base = issued ?: (expiresAtMs - life)
            if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
                return expiresAtMs - com.ribbon.gateway.channel.Channel.fixedGraceMs(life)
            }
            val percent = policy.renewAtPercent.coerceIn(1, 99)
            val accessAt = base + life * percent / 100
            return if (refreshExpiresAtMs > 0 && refreshExpiresAtMs <= nowMs + 24 * 3600_000L) {
                minOf(accessAt, refreshExpiresAtMs)
            } else accessAt
        }
    }

    /** 每个账号一个调度状态。 */
    private class Slot {
        var job: Job? = null

        /** 世代号，每次 [arm] / [stop] 递增；在途任务发现变化即放弃后续动作。 */
        var generation: Long = 0L
    }

    private val slots = java.util.concurrent.ConcurrentHashMap<String, Slot>()

    /** 为账号安排续期；expiresAtMs<=0（永久/未知）只取消旧任务不排期。 */
    fun arm(
        accountUid: String,
        expiresAtMs: Long,
        nowMs: Long = TimeSource.millis(),
        issuedAtMs: Long = 0L,
        refreshExpiresAtMs: Long = 0L,
        policy: com.ribbon.gateway.channel.RefreshCapability? = null,
    ) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        slot.generation++
        slot.job?.cancel()

        if (expiresAtMs <= 0L) {
            // 永久凭据不排期，取消旧任务
            slot.job = null
            return
        }

        val triggerAt = if (policy != null && policy.supported) {
            triggerAt(policy, expiresAtMs, issuedAtMs, refreshExpiresAtMs, nowMs)
        } else expiresAtMs - LEAD_MS
        val delayMs = firstDelayMs(triggerAt, nowMs)
        val gen = slot.generation
        slot.job = scope.launch {
            delay(delayMs)
            runOnce(accountUid, slot, gen)
        }
    }

    /** 取消账号的续期安排；在途任务因世代号变化放弃重试。 */
    fun stop(accountUid: String) {
        val slot = slots[accountUid] ?: return
        slot.generation++
        slot.job?.cancel()
        slot.job = null
    }

    fun stopAll() {
        slots.keys.toList().forEach(::stop)
        slots.clear()
    }

    /** 立即续期一次（启动时处理已在到期窗口内的凭据）；成功后调用方用新到期时间再 [arm]。 */
    suspend fun refreshNow(accountUid: String) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        slot.generation++
        slot.job?.cancel()
        runOnce(accountUid, slot, slot.generation)
    }

    /** 首次续期延迟：触发时刻已到就立即执行，否则加 0–59 秒抖动错开多账号。 */
    private fun firstDelayMs(triggerAt: Long, nowMs: Long): Long {
        if (triggerAt <= nowMs) return 0L
        // 抖动只影响秒级：把触发时刻的秒数随机化，不动分钟以上
        val jitterMs = Random.nextLong(0L, JITTER_MAX_MS)
        return (triggerAt - nowMs + jitterMs).coerceAtLeast(0L)
    }

    private suspend fun runOnce(accountUid: String, slot: Slot, gen: Long) {
        try {
            onRefresh(accountUid)
        } catch (e: Throwable) {
            onError(accountUid, e)
            // 世代号变了 = 期间被 stop/arm 过，不再重试
            if (gen != slot.generation) return

            val retryMs = when (e) {
                // 彻底失效：重试无意义，交给用户重新登录
                is RefreshFailure.TokenExpired -> return
                // 网络抖动：快速重试
                is RefreshFailure.Network -> RETRY_NETWORK_MS
                // 其他（上游 5xx、解析失败）：慢速重试
                else -> RETRY_OTHER_MS
            }

            if (!scope.isActive) return
            slot.job = scope.launch {
                delay(retryMs)
                runOnce(accountUid, slot, gen)
            }
        }
    }
}

/** 账号是否该现在续期（启动批量扫描 / 闹钟唤醒用），与 arm 共用 [RefreshScheduler.triggerAt] 判据。 */
fun shouldRefreshNow(
    expiresAtMs: Long,
    nowMs: Long = TimeSource.millis(),
    issuedAtMs: Long = 0L,
    refreshExpiresAtMs: Long = 0L,
    policy: com.ribbon.gateway.channel.RefreshCapability? = null,
): Boolean {
    if (expiresAtMs <= 0L) return false
    val at = if (policy != null && policy.supported) {
        RefreshScheduler.triggerAt(policy, expiresAtMs, issuedAtMs, refreshExpiresAtMs, nowMs)
    } else expiresAtMs - RefreshScheduler.LEAD_MS
    return at <= nowMs
}
