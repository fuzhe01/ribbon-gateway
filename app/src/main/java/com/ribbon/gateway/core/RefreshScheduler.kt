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
 * 0–59 秒抖动错开多账号；网络失败 60 秒快速重试、其他失败与未换出新凭据 600 秒慢速重试、
 * token 失效不重试。arm()/stop() 推进世代号，在途任务发现世代号变化即放弃重试。
 */
class RefreshScheduler(
    private val scope: CoroutineScope,
    /** 续期一次；返回是否换出新凭据。false（未换出）按慢速档重试，抛异常按失败类型定重试。 */
    private val onRefresh: suspend (accountUid: String) -> Boolean,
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

        /** 单世代内最大连续重试次数；到顶停手，等下一轮 arm。 */
        const val MAX_RETRY = 8

        /** 重试退避封顶：30 分钟。 */
        private const val RETRY_CAP_MS = 30 * 60_000L

        /** 每次重试额外加 0–30 秒抖动，避免同相位重试。 */
        private const val RETRY_JITTER_MS = 30_000L

        /**
         * 计算账号的续期触发时刻。与续期设置页展示同一套规则：
         * - FIXED：到期前按寿命一成提前（下限 30 分钟、上限 6 小时）；寿命未知按下限 30 分钟
         * - ROLLING：签发 + 寿命 × renewAtPercent；续期票 24h 内到期时取更早者
         * - ROLLING 且签发时间与声明寿命都未知：退回 expiresAtMs - [LEAD_MS]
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
            // FIXED：提前量只取决于寿命；寿命未知时按固定下限 30 分钟提前
            if (policy.mode == com.ribbon.gateway.channel.RefreshCapability.RefreshMode.FIXED) {
                val life = when {
                    issued != null -> expiresAtMs - issued
                    policy.lifespanMs > 0 -> policy.lifespanMs
                    else -> 0L
                }
                return expiresAtMs - com.ribbon.gateway.channel.Channel.fixedGraceMs(life)
            }
            val life = when {
                issued != null -> expiresAtMs - issued
                policy.lifespanMs > 0 -> policy.lifespanMs
                else -> return expiresAtMs - LEAD_MS
            }
            if (life <= 0) return expiresAtMs - LEAD_MS
            val base = issued ?: (expiresAtMs - life)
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

        /** 本世代内已连续重试次数；arm/stop 清零。 */
        var retryCount: Int = 0
    }

    private val slots = java.util.concurrent.ConcurrentHashMap<String, Slot>()

    /** 为账号安排续期；expiresAtMs<=0（永久/未知）只取消旧任务不排期。状态更新在 slot 锁内。 */
    fun arm(
        accountUid: String,
        expiresAtMs: Long,
        nowMs: Long = TimeSource.millis(),
        issuedAtMs: Long = 0L,
        refreshExpiresAtMs: Long = 0L,
        policy: com.ribbon.gateway.channel.RefreshCapability? = null,
    ) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        synchronized(slot) {
            slot.generation++
            slot.retryCount = 0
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
    }

    /** 取消账号的续期安排；在途任务因世代号变化放弃重试，slot 顺手移出。 */
    fun stop(accountUid: String) {
        val slot = slots[accountUid] ?: return
        synchronized(slot) {
            slot.generation++
            slot.job?.cancel()
            slot.job = null
        }
        slots.remove(accountUid, slot)
    }

    fun stopAll() {
        slots.keys.toList().forEach(::stop)
        slots.clear()
    }

    /** 立即续期一次（启动时处理已在到期窗口内的凭据）；成功后调用方用新到期时间再 [arm]。 */
    suspend fun refreshNow(accountUid: String) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        val gen = synchronized(slot) {
            slot.generation++
            slot.retryCount = 0
            slot.job?.cancel()
            slot.job = null
            slot.generation
        }
        runOnce(accountUid, slot, gen)
    }

    /** 首次续期延迟：加 0–59 秒抖动错开多账号；已到点的也加抖动，避免启动即齐发。 */
    private fun firstDelayMs(triggerAt: Long, nowMs: Long): Long {
        val jitterMs = Random.nextLong(0L, JITTER_MAX_MS)
        if (triggerAt <= nowMs) return jitterMs
        return (triggerAt - nowMs + jitterMs).coerceAtLeast(0L)
    }

    /** 重试退避：基础间隔按次数指数翻倍，30 分钟封顶，再加 0–30 秒抖动。 */
    private fun retryDelayMs(baseMs: Long, retryCount: Int): Long {
        val scaled = baseMs * (1L shl (retryCount - 1).coerceIn(0, 10))
        return minOf(scaled, RETRY_CAP_MS) + Random.nextLong(0L, RETRY_JITTER_MS)
    }

    private suspend fun runOnce(accountUid: String, slot: Slot, gen: Long) {
        // delay 结束后、发网络请求前再核世代；已 stop/arm 的旧任务不再打上游
        if (synchronized(slot) { gen != slot.generation }) return
        // 成功但没换出新凭据（onRefresh 返回 false）：按慢速档重试，不静默停链
        val renewed = try {
            onRefresh(accountUid)
        } catch (e: Throwable) {
            onError(accountUid, e)
            val retryMs = synchronized(slot) {
                // 世代号变了 = 期间被 stop/arm 过，不再重试
                if (gen != slot.generation) return
                // 彻底失效不重试，交给用户重新登录；网络类快速重试；其他慢速重试
                if (e is RefreshFailure.TokenExpired) return
                if (slot.retryCount >= MAX_RETRY) {
                    RLog.w("Refresh", "账号 $accountUid 已连续重试 $MAX_RETRY 次，停等下一轮调度")
                    return
                }
                slot.retryCount++
                val base = if (e is RefreshFailure.Network) RETRY_NETWORK_MS else RETRY_OTHER_MS
                retryDelayMs(base, slot.retryCount)
            }
            scheduleRetry(accountUid, slot, gen, retryMs)
            return
        }
        if (!renewed) {
            val retryMs = synchronized(slot) {
                if (gen != slot.generation) return
                if (slot.retryCount >= MAX_RETRY) return
                slot.retryCount++
                retryDelayMs(RETRY_OTHER_MS, slot.retryCount)
            }
            scheduleRetry(accountUid, slot, gen, retryMs)
        }
    }

    /** 排一次重试；scope 已取消时放弃。job 更新与世代状态同用 slot 锁。 */
    private fun scheduleRetry(accountUid: String, slot: Slot, gen: Long, retryMs: Long) {
        if (!scope.isActive) return
        synchronized(slot) {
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
