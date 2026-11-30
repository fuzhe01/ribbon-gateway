package com.ribbon.gateway.data

import com.ribbon.gateway.core.TimeSource
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 熔断器状态。每个账号独立持有一个实例。
 */
enum class BreakerState { CLOSED, OPEN, HALF_OPEN }

/**
 * 单个账号的熔断器。
 *
 * 状态机：
 * - CLOSED → 连续失败 N 次 → OPEN
 * - OPEN → 冷却时间到期 → HALF_OPEN（放一个请求试探）
 * - HALF_OPEN → 试探成功 → CLOSED
 * - HALF_OPEN → 试探失败 → OPEN（重新冷却）
 *
 * 线程安全：状态用 [AtomicReference]，失败计数用 [AtomicLong]。
 */
class CircuitBreaker(
    /** 触发 OPEN 的连续失败次数。 */
    private val failureThreshold: Int = 3,
    /** OPEN 状态的冷却时长（毫秒）。 */
    private val openCooldownMs: Long = 360_000L,
    /** 半开期需要连续成功几次才闭合。 */
    private val halfOpenSuccesses: Int = 1,
) {
    private val state = AtomicReference(BreakerState.CLOSED)
    private val consecutiveFailures = AtomicLong(0)
    private val openedAt = AtomicLong(0)

    /** 半开状态下已放行的试探请求数。 */
    private val halfOpenInflight = AtomicInteger(0)

    /** 半开期已连续成功次数。 */
    private val halfOpenSuccessCount = AtomicInteger(0)

    /** 当前状态。 */
    val current: BreakerState get() = state.get()

    /** OPEN 状态剩余冷却毫秒；非 OPEN 或已到期返回 0。 */
    fun remainMs(nowMs: Long = TimeSource.millis()): Long {
        if (state.get() != BreakerState.OPEN) return 0L
        return (openedAt.get() + openCooldownMs - nowMs).coerceAtLeast(0L)
    }

    /** 是否允许放行。半开状态只放一个试探请求，槽位由结果回调释放。 */
    fun allowRequest(): Boolean {
        while (true) {
            when (state.get()) {
                BreakerState.CLOSED -> return true
                BreakerState.OPEN -> {
                    // 冷却未到期不放行
                    if (TimeSource.millis() - openedAt.get() < openCooldownMs) return false
                    // 冷却到期：CAS 进半开，只有胜出者重置试探计数；随后按半开分支抢槽
                    if (state.compareAndSet(BreakerState.OPEN, BreakerState.HALF_OPEN)) {
                        halfOpenInflight.set(0)
                        halfOpenSuccessCount.set(0)
                    }
                }
                BreakerState.HALF_OPEN -> {
                    // 只放一个试探请求，放行后由调用方调 onSuccess/onFailure 释放
                    return halfOpenInflight.compareAndSet(0, 1)
                }
            }
        }
    }

    /** 记录一次成功。半开期累计到目标次数才闭合，否则继续试探。 */
    fun onSuccess() {
        halfOpenInflight.updateAndGet { if (it > 0) it - 1 else 0 }
        consecutiveFailures.set(0)
        if (state.get() == BreakerState.HALF_OPEN) {
            val n = halfOpenSuccessCount.incrementAndGet()
            if (n >= halfOpenSuccesses.coerceAtLeast(1)) {
                state.set(BreakerState.CLOSED)
                halfOpenSuccessCount.set(0)
            }
        } else {
            state.set(BreakerState.CLOSED)
        }
    }

    /** 记录一次失败。释放试探槽位；半开或达到阈值时重新打开。 */
    fun onFailure() {
        halfOpenInflight.updateAndGet { if (it > 0) it - 1 else 0 }
        halfOpenSuccessCount.set(0)
        val failures = consecutiveFailures.incrementAndGet()
        val s = state.get()
        if (s == BreakerState.HALF_OPEN || failures >= failureThreshold) {
            state.set(BreakerState.OPEN)
            openedAt.set(TimeSource.millis())
        }
    }

    /** 释放未发起上游请求的半开试探槽；已离开 HALF_OPEN 时不动，不计失败。 */
    fun releaseProbe() {
        if (state.get() == BreakerState.HALF_OPEN) {
            halfOpenInflight.updateAndGet { if (it > 0) it - 1 else 0 }
        }
    }

    /** 当前连续失败次数。 */
    fun consecutiveFails(): Long = consecutiveFailures.get()
}

/**
 * 熔断器注册表。
 *
 * 按 "provider/uid" 管理熔断器。**不是静态全局对象**，
 * 由调用方持有实例（App 层或网关层）。
 */
class Breakers {
    private val breakers = java.util.concurrent.ConcurrentHashMap<String, CircuitBreaker>()

    fun breakerFor(provider: String, uid: String): CircuitBreaker =
        breakers.getOrPut("$provider/$uid") {
            CircuitBreaker(
                failureThreshold = StrategyPrefs.breakerFailureThreshold,
                openCooldownMs = StrategyPrefs.breakerOpenMs,
                halfOpenSuccesses = StrategyPrefs.breakerHalfOpenSuccess,
            )
        }

    /** 快照：key（provider/uid）、状态、剩余冷却毫秒。 */
    fun snapshot(): List<Triple<String, BreakerState, Long>> =
        breakers.map { (k, b) -> Triple(k, b.current, b.remainMs()) }
            .sortedByDescending { it.second.ordinal }

    /** 清除某账号的熔断器（重新登录后调用）。 */
    fun clear(provider: String, uid: String) {
        breakers.remove("$provider/$uid")
    }

    /**
     * 清除全部熔断器。
     *
     * 给界面「全部重置熔断」用。注意：清空只是让它们重新从 CLOSED 开始，
     * 上游若仍未恢复，请求会很快再次把它们熔断 —— 这是预期行为。
     */
    fun resetAll() {
        breakers.clear()
    }

    companion object {
        /** 进程级默认实例：网关路由与 UI 熔断快照共用这一份状态。 */
        val default: Breakers by lazy { Breakers() }
    }
}
