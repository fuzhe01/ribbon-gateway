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
 * 凭据续期调度器。
 *
 * ## 设计来源
 * 对齐 XD Pool 的 `refresh.ts` / `expiry-sync.ts`（MIT，见 `reference/xdpool/pack.js`）。
 * 那套实现已在真实上游上跑过，几个参数是实测出来的，不是拍脑袋：
 *
 * | 参数 | 值 | 依据 |
 * |---|---|---|
 * | 提前量 | 1 小时 | 留出重试窗口，太晚则凭据已过期 |
 * | 抖动 | 0–59 秒 | 多账号同时续期会对上游形成突发流量 |
 * | 网络失败重试 | 60 秒 | 抖动通常几秒内恢复，快速重试命中率高 |
 * | 其他失败重试 | 600 秒 | 上游 5xx 恢复慢，重试太密只是徒增请求 |
 * | token 失效 | 不重试 | 已彻底失效，重试一万次也没用 |
 *
 * ## 世代号（generation）
 * `arm()` / `stop()` 都推进世代号，在途的 [run] 在失败后发现世代号变了就放弃重试。
 * 没有这一条会出现「用户已经停止续期，但旧任务又武装了一个定时器」——
 * 定时器在协程里没法从外部可靠取消，只能靠世代号让旧任务自己退出。
 *
 * ## 为什么不复用 [Account.lifeFraction]
 * 那个算的是「还剩百分之几」，用于界面进度条。这里要的是「还有几毫秒到期」，
 * 用于定时。两者单位不同，混用会产生「剩 5% 但还有 3 小时」这种正常情况被误判。
 */
class RefreshScheduler(
    private val scope: CoroutineScope,
    private val onRefresh: suspend (accountUid: String) -> Unit,
    private val onError: (accountUid: String, error: Throwable) -> Unit = { _, _ -> },
) {

    companion object {
        /** 提前 1 小时开始续期。 */
        const val LEAD_MS = 3_600_000L

        /** 网络类失败的快速重试间隔。 */
        const val RETRY_NETWORK_MS = 60_000L

        /** 其他失败的慢速重试间隔。 */
        const val RETRY_OTHER_MS = 600_000L

        /** 抖动上限：0–59 秒随机，错开多账号同时续期。 */
        const val JITTER_MAX_MS = 60_000L
    }

    /** 每个账号一个调度状态。 */
    private class Slot {
        var job: Job? = null

        /**
         * 世代号。每次 [arm] / [stop] 递增，
         * 在途任务发现它变了就放弃后续动作。
         */
        var generation: Long = 0L
    }

    private val slots = java.util.concurrent.ConcurrentHashMap<String, Slot>()

    /**
     * 为某个账号安排续期。
     *
     * @param expiresAtMs 凭据到期时间。0 表示永久或未知 —— 不安排。
     * @param nowMs 当前时间，供测试注入。
     */
    fun arm(accountUid: String, expiresAtMs: Long, nowMs: Long = TimeSource.millis()) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        slot.generation++
        slot.job?.cancel()

        if (expiresAtMs <= 0L) {
            // 永久凭据不排期。取消旧任务即可 —— 之前排的可能来自旧凭据。
            slot.job = null
            return
        }

        val delayMs = firstDelayMs(expiresAtMs, nowMs)
        val gen = slot.generation
        slot.job = scope.launch {
            delay(delayMs)
            runOnce(accountUid, slot, gen)
        }
    }

    /**
     * 取消某个账号的续期安排。
     *
     * 在途的 [runOnce] 会因世代号变化而放弃重试 —— 协程取消是协作式的，
     * 光 cancel 不足以让已经在 await 网络的任务立刻停下。
     */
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

    /**
     * 立即续期一次（启动时用于「已经在到期窗口内」的凭据）。
     *
     * 与 [arm] 的区别：不等定时器，直接跑。跑完不自动重排 ——
     * 调用方应当在续期成功后拿新的到期时间再 [arm]。
     */
    suspend fun refreshNow(accountUid: String) {
        val slot = slots.getOrPut(accountUid) { Slot() }
        slot.generation++
        slot.job?.cancel()
        runOnce(accountUid, slot, slot.generation)
    }

    /**
     * 计算第一次续期的延迟。
     *
     * 提前 [LEAD_MS]，并在秒级加 0–59 的抖动。抖动的用途是错开多个账号 ——
     * 一百个号同时到期、同时续期，上游会看到一百个并发请求。
     */
    private fun firstDelayMs(expiresAtMs: Long, nowMs: Long): Long {
        val triggerAt = expiresAtMs - LEAD_MS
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
            // 世代号变了 = 期间被 stop/arm 过，不再重试。
            // 这一条防的是「已停止续期却还在重试」。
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

/**
 * 判断一个账号是否该现在续期。
 *
 * 与 [RefreshScheduler.arm] 分开的理由：启动时批量扫描用的是这个（同步、不排期），
 * 排期用的是 `arm`。两者判据必须一致，所以共用 [RefreshScheduler.LEAD_MS]。
 */
fun shouldRefreshNow(expiresAtMs: Long, nowMs: Long = TimeSource.millis()): Boolean =
    expiresAtMs > 0L && expiresAtMs - nowMs <= RefreshScheduler.LEAD_MS
