package com.ribbon.gateway.data

import com.ribbon.gateway.core.TimeSource
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 熔断器状态。
 *
 * 照搬旧项目概念，但**不挂静态全局状态**。
 * 旧项目把熔断器塞进 GatewayService 的静态字段里，这里每个账号独立持有一个。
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
    private val failureThreshold: Int = 5,
    /** OPEN 状态的冷却时长（毫秒）。 */
    private val openCooldownMs: Long = 60_000L,
) {
    private val state = AtomicReference(BreakerState.CLOSED)
    private val consecutiveFailures = AtomicLong(0)
    private val openedAt = AtomicLong(0)

    /** 半开状态下已放行的试探请求数。 */
    private val halfOpenInflight = AtomicInteger(0)

    /** 当前状态。 */
    val current: BreakerState get() = state.get()

    /** 是否允许放行。 */
    fun allowRequest(): Boolean {
        val s = state.get()
        return when (s) {
            BreakerState.CLOSED -> true
            BreakerState.OPEN -> {
                // 冷却到期 → 进入半开
                if (TimeSource.millis() - openedAt.get() >= openCooldownMs) {
                    state.set(BreakerState.HALF_OPEN)
                    true
                } else false
            }
            BreakerState.HALF_OPEN -> {
                // 半开只放一个试探请求，放行后由调用方调 onSuccess/onFailure
                halfOpenInflight.get() == 0 && halfOpenInflight.compareAndSet(0, 1)
            }
        }
    }

    /** 记录一次成功。半开时释放试探槽位。 */
    fun onSuccess() {
        halfOpenInflight.set(0)
        consecutiveFailures.set(0)
        state.set(BreakerState.CLOSED)
    }

    /** 记录一次失败。半开时释放试探槽位并重新打开。 */
    fun onFailure() {
        halfOpenInflight.set(0)
        val failures = consecutiveFailures.incrementAndGet()
        val s = state.get()
        if (s == BreakerState.HALF_OPEN || failures >= failureThreshold) {
            state.set(BreakerState.OPEN)
            openedAt.set(TimeSource.millis())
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
        breakers.getOrPut("$provider/$uid") { CircuitBreaker() }

    /** 快照：key、状态、打开时间。 */
    fun snapshot(): List<Triple<String, BreakerState, Long>> =
        breakers.map { (k, b) -> Triple(k, b.current, 0L) }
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
        /**
         * 进程级默认实例。
         *
         * 网关层按需自建实例（[Breakers] 本身不带状态，实例化很轻）；
         * 这个默认实例只给**界面只读快照**用 —— 账号卡片要显示「熔断中」标记，
         * 而 UI 拿不到网关层的实例。
         *
         * ⚠️ 只有网关层真正调用了 [breakerFor] 的实例才有状态。
         * 如果网关用的是自建实例，这个默认实例是空的，UI 不会显示熔断标记。
         * 将来若要严格一致，应把网关层的实例注入到这里（或反过来，让网关用这个）。
         */
        val default: Breakers by lazy { Breakers() }
    }
}
