package com.ribbon.gateway.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import com.ribbon.gateway.core.TimeSource

/**
 * 并发限流器。
 *
 * ## 概念照搬，实现重写
 * 旧项目的 `ConcurrencyGate` 带一套复杂的等待队列（Waiter / lock.withLock /
 * 饱和加法），但它是**静态全局单例**，测试无法隔离。
 *
 * 这里保留核心能力（全局/单账号并发上限、在途计数），去掉等待队列的复杂度 ——
 * 等待队列由上层协程调度负责，限流器只做「能不能放行」的判断。
 */
class ConcurrencyGate(
    /** 全局并发上限。0 = 不限制。 */
    private val maxGlobal: Int = 0,
    /** 单账号并发上限。0 = 不限制。 */
    private val maxPerAccount: Int = 0,
    /** 单账号最小请求间隔（毫秒）。0 = 不限制。 */
    private val minIntervalMs: Long = 0L,
) {
    private val globalInFlight = AtomicInteger(0)
    private val accountInFlight = ConcurrentHashMap<String, AtomicInteger>()
    private val lastRequestAt = ConcurrentHashMap<String, Long>()

    fun isUnlimited(): Boolean = maxGlobal <= 0 && maxPerAccount <= 0

    fun inFlightGlobal(): Int = globalInFlight.get()

    fun inFlightOf(accountKey: String): Int =
        accountInFlight[accountKey]?.get() ?: 0

    /**
     * 尝试占一个并发槽位。
     *
     * 不阻塞。占不到返回 null，由调用方决定等还是换账号。
     */
    fun tryAcquire(accountKey: String): Boolean {
        // 单账号间隔
        if (minIntervalMs > 0) {
            val last = lastRequestAt[accountKey]
            if (last != null && com.ribbon.gateway.core.TimeSource.millis() - last < minIntervalMs) {
                return false
            }
        }
        // 全局
        if (maxGlobal > 0) {
            while (true) {
                val cur = globalInFlight.get()
                if (cur >= maxGlobal) return false
                if (globalInFlight.compareAndSet(cur, cur + 1)) break
            }
        }
        // 单账号
        if (maxPerAccount > 0) {
            val counter = accountInFlight.computeIfAbsent(accountKey) { AtomicInteger(0) }
            if (counter.get() >= maxPerAccount) {
                // 全局已占，需要回退
                if (maxGlobal > 0) globalInFlight.decrementAndGet()
                return false
            }
            counter.incrementAndGet()
        }
        if (minIntervalMs > 0) {
            lastRequestAt[accountKey] = com.ribbon.gateway.core.TimeSource.millis()
        }
        return true
    }

    /** 释放一个并发槽位。 */
    fun release(accountKey: String) {
        if (maxPerAccount > 0) {
            accountInFlight[accountKey]?.decrementAndGet()
        }
        if (maxGlobal > 0) {
            globalInFlight.decrementAndGet()
        }
    }

    fun clear() {
        globalInFlight.set(0)
        accountInFlight.clear()
        lastRequestAt.clear()
    }
}

/**
 * 网关实例。
 *
 * 对照旧项目 `Gate`。旧项目用静态可变字段做单例，这里改为延迟创建但不可变引用。
 */
object Gate {
    @Volatile private var inst: ConcurrencyGate? = null

    /** 单例。配置在 App 启动时注入。 */
    val gate: ConcurrencyGate
        get() = inst ?: synchronized(this) {
            inst ?: ConcurrencyGate(
                maxGlobal = StrategyPrefs.maxGlobal,
                maxPerAccount = StrategyPrefs.maxPerAccount,
                minIntervalMs = StrategyPrefs.minRequestIntervalMs,
            ).also { inst = it }
        }

    fun key(provider: String, uid: String) = "$provider/$uid"
}
