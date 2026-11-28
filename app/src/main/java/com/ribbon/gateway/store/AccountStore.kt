package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.Credits

/** 账号存储的 UI 门面：查询、额度、签到、续期入口；真正存储在 [AccountPool]。 */
class AccountStore(
    /** 账号池，只读用途；改账号走 AccountStore 的方法以更新索引/通知。 */
    val pool: AccountPool,
) {

    /** 签到汇总。 */
    data class CheckinSummary(
        val total: Int,
        val claimed: Int,
        val already: Int,
        val inactive: Int,
        val failed: Int,
        val gainedCredits: Double,
    )

    fun snapshot(): List<Account> = pool.all()

    fun byProvider(provider: String): List<Account> = pool.byProvider(provider)

    /** 额度总和：只累加启用且 6 小时内查过的额度，过期或未知按 0 计。 */
    fun totalCredits(): Double {
        var total = 0.0
        for (acc in pool.all()) {
            if (!acc.enabled || acc.authInvalid) continue
            // 只累加新鲜额度（6 小时内查过的），过期的按 0 计
            if (acc.creditsCheckedAtMs > 0 &&
                TimeSource.millis() - acc.creditsCheckedAtMs < 6 * 3600_000L) {
                total += acc.credits.coerceAtLeast(0.0)
            }
        }
        return total
    }

    /** 额度排名权重（越大越优先）：免费 0 > 实际额度 > 过期 -0.5 > 用尽 -1。 */
    fun creditsRank(a: Account): Double = com.ribbon.gateway.server.Router.creditsRankOf(a)

    /** 账号总数。 */
    fun size(): Int = pool.size()

    /** 删除账号。 */
    fun remove(uid: String) {
        val acc = pool.all().firstOrNull { it.uid == uid } ?: return
        pool.remove(acc.provider, uid)
    }

    /** 设置账号优先级。数字越小越优先选号。 */
    fun setPriority(uid: String, value: Int) {
        val acc = pool.all().firstOrNull { it.uid == uid } ?: return
        pool.put(acc.copy(priority = value.coerceIn(0, 999)))
    }

    /** 持久化空操作：AccountPool 每次写入即落盘。 */
    fun save() {
    }

    /** 凭据是否可发请求：启用 + 未失效 + 有 token + 未过期。 */
    fun isCredentialUsable(acc: Account): Boolean = acc.isUsable()

    /** 存储是否降级；当前恒 false，待 AccountPool 暴露状态位。 */
    fun isStorageDegraded(): Boolean = false

    /** 最近一次额度查询的时间（取所有账号里最新的）。 */
    fun lastCreditsCheckedAtMs(): Long =
        pool.all().maxOfOrNull { it.creditsCheckedAtMs } ?: 0L

    /** 刷新单个账号额度：内部起线程，结果经 [onDone] 回调（null = 失败）。 */
    fun refreshCredits(acc: Account, onDone: (Credits?) -> Unit) {
        Thread {
            val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                as? com.ribbon.gateway.channel.CredentialChannel
            if (ch == null) {
                // 渠道没有额度接口：落一条失败快照，界面不停在「查询中…」。
                pool.put(
                    acc.copy(creditDetail = CreditSummary(failed = true, atMs = TimeSource.millis()))
                )
                onDone(null)
                return@Thread
            }
            val info = runCatching {
                kotlinx.coroutines.runBlocking { ch.credits(acc) }
            }.getOrNull()
            writeCreditResult(acc, info)
            onDone(info)
        }.start()
    }

    /** 额度查询结果写回账号：成功写标量 + 快照并清错误，失败落 failed 快照。 */
    private fun writeCreditResult(acc: Account, info: Credits?) {
        val now = TimeSource.millis()
        // 以池内最新记录为基底，避免覆盖查询期间的其他写入
        val latest = pool.get(acc.provider, acc.uid) ?: acc
        if (info == null) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                acc.provider, acc.uid,
                com.ribbon.gateway.channel.ChannelErrors.CREDITS,
                "额度查询未返回数据",
            )
            pool.put(latest.copy(creditDetail = CreditSummary(failed = true, atMs = now)))
            return
        }
        com.ribbon.gateway.channel.ChannelErrors.clearFor(
            acc.provider, acc.uid,
            com.ribbon.gateway.channel.ChannelErrors.CREDITS,
        )
        pool.put(
            latest.copy(
                credits = info.total,
                creditsCheckedAtMs = now,
                creditDetail = CreditSummary(
                    total = info.total,
                    unit = info.unit,
                    packages = info.packages.map { pk ->
                        CreditSummary.Package(
                            name = pk.name,
                            remaining = pk.remaining,
                            total = pk.total,
                            used = pk.used,
                            unit = pk.unit,
                        )
                    },
                    failed = false,
                    atMs = now,
                ),
            )
        )
    }

    /** 刷新所有账号额度：内部起线程，onProgress(已完成, 总数)，onDone(完成数)。 */
    fun fetchAllCredits(
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (Int) -> Unit = {},
    ) {
        Thread {
            val accounts = pool.all().filter { it.enabled && !it.authInvalid }
            var done = 0
            for (acc in accounts) {
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                    as? com.ribbon.gateway.channel.CredentialChannel
                val info = ch?.let {
                    runCatching { kotlinx.coroutines.runBlocking { it.credits(acc) } }.getOrNull()
                }
                // 与 refreshCredits 同一写回口径
                writeCreditResult(acc, info)
                done++
                onProgress(done, accounts.size)
            }
            onDone(done)
        }.start()
    }

    /**
     * 批量查询签到状态（不领取）：单线程顺序跑，每账号完成回调 [onEach]。
     * provider null = 所有渠道；minAgeMs 内刚查过的跳过（0 = 全部重查）。
     */
    fun fetchCheckinStatus(
        provider: String? = null,
        minAgeMs: Long = 0L,
        onEach: () -> Unit = {},
        onDone: () -> Unit = {},
    ) {
        Thread {
            val now = TimeSource.millis()
            val targets = pool.all().filter { acc ->
                if (provider != null && acc.provider != provider) return@filter false
                if (!acc.enabled || acc.authInvalid) return@filter false
                // 刚查过就跳过（minAgeMs = 0 时不过滤）
                if (minAgeMs > 0) {
                    val last = acc.checkinInfo?.atMs ?: 0L
                    if (last > 0 && now - last < minAgeMs) return@filter false
                }
                true
            }
            for (acc in targets) {
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                    as? com.ribbon.gateway.channel.CredentialChannel
                val r = ch?.let {
                    runCatching { kotlinx.coroutines.runBlocking { it.checkin(acc) } }.getOrNull()
                }
                if (r is CheckinResult.Failed) {
                    com.ribbon.gateway.channel.ChannelErrors.reportFor(
                        acc.provider, acc.uid,
                        com.ribbon.gateway.channel.ChannelErrors.CHECKIN,
                        r.message,
                    )
                }
                if (r != null) {
                    // 结果写回账号供界面 snapshot
                    val status = when (r) {
                        is CheckinResult.Claimed -> CheckinStatus(
                            active = true, todayCheckedIn = true,
                            atMs = TimeSource.millis(),
                        )
                        is CheckinResult.AlreadyClaimed -> CheckinStatus(
                            active = true, todayCheckedIn = true,
                            atMs = TimeSource.millis(),
                        )
                        is CheckinResult.NotEligible -> CheckinStatus(
                            active = false, todayCheckedIn = false,
                            atMs = TimeSource.millis(),
                        )
                        else -> null
                    }
                    if (status != null) {
                        pool.put(acc.copy(checkinInfo = status))
                    }
                }
                onEach()
            }
            onDone()
        }.start()
    }

    /** 查询单个账号的签到状态（不领取），内部起线程。 */
    fun fetchCheckinStatus(
        acc: Account,
        onDone: (CheckinResult?) -> Unit = {},
    ) {
        Thread {
            val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                as? com.ribbon.gateway.channel.CredentialChannel
            val r = ch?.let {
                runCatching { kotlinx.coroutines.runBlocking { it.checkin(acc) } }.getOrNull()
            }
            onDone(r)
        }.start()
    }

    /** 拉取单个账号的额度；background = true 时静默不弹提示。 */
    fun fetchCredits(
        acc: Account,
        background: Boolean = false,
        onDone: (Credits?) -> Unit = {},
    ) {
        refreshCredits(acc, onDone)
    }

    /** 启用/停用某渠道的所有账号。 */
    fun setProviderEnabled(provider: String, enabled: Boolean) {
        pool.byProvider(provider).forEach { acc ->
            pool.put(acc.copy(enabled = enabled))
        }
    }

    /** 解除单个账号的封禁/风控标记。 */
    fun unblockOne(acc: Account) {
        pool.put(
            acc.copy(
                authInvalid = false,
                riskFlagged = false,
                riskClearAt = 0L,
                rateLimitedUntilMs = 0L,
                lastErrorMsg = "",
                lastErrorKind = "",
            )
        )
    }

    /**
     * 手动续期一个渠道的所有账号，与自动续期共用 [renewOne]。
     * 立即返回尝试数，成功数经 [onDone] 回调；同步取结果用 [renewChannelNowBlocking]。
     */
    fun renewChannelNow(provider: String, onDone: (Int) -> Unit = {}): Int {
        val accounts = renewTargets(provider)
        if (accounts.isEmpty()) {
            onDone(0)
            return 0
        }
        Thread {
            // 独立线程里 runBlocking 收口 suspend 的 renewOne
            var ok = 0
            kotlinx.coroutines.runBlocking {
                for (acc in accounts) {
                    if (renewOne(acc) != null) ok++
                }
            }
            onDone(ok)
        }.start()
        return accounts.size
    }

    /** 同步续期整渠道，阻塞到全部续完返回成功数；调用方须不在主线程。 */
    fun renewChannelNowBlocking(provider: String): Int {
        val accounts = renewTargets(provider)
        if (accounts.isEmpty()) return 0
        var ok = 0
        for (acc in accounts) {
            val r = runCatching {
                kotlinx.coroutines.runBlocking { renewOne(acc) }
            }.getOrNull()
            if (r != null) ok++
        }
        return ok
    }

    /** 该渠道下可续期的账号。手动与自动共用这个筛选口径。 */
    private fun renewTargets(provider: String): List<Account> =
        pool.byProvider(provider).filter { canRenew(it) }

    /**
     * 单账号续期（手动与自动的唯一实现）：成功写回池子并返回；
     * 失败抛 [com.ribbon.gateway.channel.RefreshFailure] 供调用方定重试策略。
     */
    suspend fun renewOne(acc: Account): Account? {
        if (!canRenew(acc)) return null
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
            as? com.ribbon.gateway.channel.CredentialChannel ?: return null
        val renewed = try {
            ch.refresh(acc)
        } catch (e: Exception) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                acc.provider, acc.uid,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
                e.message ?: e.javaClass.simpleName,
            )
            throw e
        }
        if (renewed == null) {
            com.ribbon.gateway.channel.ChannelErrors.reportFor(
                acc.provider, acc.uid,
                com.ribbon.gateway.channel.ChannelErrors.REFRESH,
                "续期未成功",
            )
            return null
        }
        com.ribbon.gateway.channel.ChannelErrors.clearFor(
            acc.provider, acc.uid,
            com.ribbon.gateway.channel.ChannelErrors.REFRESH,
        )
        pool.put(renewed)
        return renewed
    }

    /** 拉取账号可用模型并写回 knownModels，供 Router 解析裸模型名。 */
    suspend fun fetchAndCacheModels(acc: Account): List<String> {
        val ch = com.ribbon.gateway.channel.ChannelRegistry.of(acc) ?: return emptyList()
        val models = runCatching { ch.fetchModels(acc) }.getOrDefault(emptyList())
        if (models.isEmpty()) return emptyList()
        val latest = pool.get(acc.provider, acc.uid) ?: acc
        if (latest.knownModels == models) return models
        pool.put(latest.copy(knownModels = models))
        return models
    }

    /** 账号是否可续期：启用未失效 + 有 token/refresh_token + 渠道支持续期。 */
    fun canRenew(acc: Account): Boolean {
        if (!acc.enabled || acc.authInvalid) return false
        if (acc.refreshToken.isEmpty() && acc.accessToken.isEmpty()) return false
        return supportsRefresh(acc)
    }

    // ── 自动续期 ──────────────────────────────────────────────────────

    /** 续期调度器，进程级懒加载；未调 [startAutoRenew] 时为 null。 */
    @Volatile
    private var scheduler: com.ribbon.gateway.core.RefreshScheduler? = null

    /** 启动自动续期：挂载所有可续期账号，到期前提前续；幂等，重挂先 [stopAutoRenew]。 */
    fun startAutoRenew(scope: kotlinx.coroutines.CoroutineScope) {
        if (scheduler != null) return
        // lateinit：onRefresh 回调里要用 s.arm 重新武装
        lateinit var s: com.ribbon.gateway.core.RefreshScheduler
        s = com.ribbon.gateway.core.RefreshScheduler(
            scope = scope,
            onRefresh = { uid ->
                // 与手动续期同一个 renewOne
                val acc = pool.all().firstOrNull { it.uid == uid } ?: return@RefreshScheduler
                val renewed = renewOne(acc)
                if (renewed != null) {
                    // 用新凭据的到期时间武装下一次
                    s.arm(uid, renewed.expiresAtMs)
                }
            },
            onError = { uid, err ->
                RLog.w("AutoRenew", "账号 " + uid + " 续期失败：" + (err.message ?: ""))
            },
        )
        scheduler = s
        // 挂载所有可续期账号
        var armed = 0
        for (acc in pool.all()) {
            if (!canRenew(acc)) continue
            val exp = acc.expiresAtMs
            if (exp <= 0) continue
            s.arm(acc.uid, exp)
            armed++
        }
        RLog.i("AutoRenew", "自动续期已启动，挂载 " + armed + " 个账号")
    }

    /** 停掉自动续期。 */
    fun stopAutoRenew() {
        scheduler?.stopAll()
        scheduler = null
        RLog.i("AutoRenew", "自动续期已停止")
    }

    /** 自动续期是否在跑。 */
    val autoRenewRunning: Boolean get() = scheduler != null

    /** 账号新增/凭据变化后挂到调度器，并发起一次额度查询。 */
    fun armAutoRenew(acc: Account) {
        // 新账号入池即查一次额度，结果落快照
        if (acc.enabled && !acc.authInvalid &&
            com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)?.supportsCredits == true
        ) {
            refreshCredits(acc) {}
        }
        val s = scheduler ?: return
        if (!acc.enabled || acc.authInvalid) return
        if (acc.expiresAtMs <= 0) return
        s.arm(acc.uid, acc.expiresAtMs)
    }

    /** 渠道是否支持续期。 */
    private fun supportsRefresh(acc: Account): Boolean {
        val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider) ?: return false
        return com.ribbon.gateway.channel.capabilitiesOf(ch).supportsRefresh
    }

    /** 上次签到各账号的结果说明。provider → (uid → 说明)。 */
    val lastCheckinReasons: Map<String, Map<String, String>> = emptyMap()

    /**
     * 批量签到：逐账号调渠道 checkin，分类计数并写回 [Account.checkinInfo]。
     * 内部起线程；[shouldContinue] 返回 false 时提前中止。
     */
    fun checkinAll(
        provider: String? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        onDone: (CheckinSummary) -> Unit,
        shouldContinue: () -> Boolean = { true },
    ) {
        Thread {
            val accounts = (if (provider != null) pool.byProvider(provider) else pool.all())
                .filter { it.enabled && !it.authInvalid }
            var claimed = 0
            var already = 0
            var inactive = 0
            var failed = 0
            var gained = 0.0
            var done = 0

            for (acc in accounts) {
                if (!shouldContinue()) break
                val ch = com.ribbon.gateway.channel.ChannelRegistry.byId(acc.provider)
                    as? com.ribbon.gateway.channel.CredentialChannel
                if (ch == null) {
                    inactive++
                    done++
                    onProgress(done, accounts.size)
                    continue
                }
                val now = TimeSource.millis()
                val result = runCatching {
                    kotlinx.coroutines.runBlocking { ch.checkin(acc) }
                }.getOrNull()

                val newStatus: CheckinStatus = when (result) {
                    is com.ribbon.gateway.channel.CheckinResult.Claimed -> {
                        claimed++
                        gained += result.credit
                        CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                    }
                    com.ribbon.gateway.channel.CheckinResult.AlreadyClaimed -> {
                        already++
                        CheckinStatus(active = true, todayCheckedIn = true, atMs = now)
                    }
                    is com.ribbon.gateway.channel.CheckinResult.NotEligible -> {
                        inactive++
                        CheckinStatus(active = false, todayCheckedIn = false, atMs = now)
                    }
                    is com.ribbon.gateway.channel.CheckinResult.Failed -> {
                        failed++
                        // 失败保留上次签到状态，只标 stale（界面显示「已签 · 待确认」）
                        CheckinStatus(
                            active = acc.checkinInfo?.active ?: true,
                            todayCheckedIn = acc.checkinInfo?.todayCheckedIn ?: false,
                            streakDays = acc.checkinInfo?.streakDays ?: 0,
                            weekCheckinDays = acc.checkinInfo?.weekCheckinDays ?: -1,
                            weekProgressTitle = acc.checkinInfo?.weekProgressTitle ?: "",
                            atMs = now,
                            stale = true,
                        )
                    }
                    null -> {
                        failed++
                        CheckinStatus(
                            active = acc.checkinInfo?.active ?: true,
                            todayCheckedIn = acc.checkinInfo?.todayCheckedIn ?: false,
                            atMs = now,
                            stale = true,
                        )
                    }
                }
                pool.put(acc.copy(checkinInfo = newStatus))
                done++
                onProgress(done, accounts.size)
            }

            onDone(
                CheckinSummary(
                    total = accounts.size,
                    claimed = claimed,
                    already = already,
                    inactive = inactive,
                    failed = failed,
                    gainedCredits = gained,
                )
            )
        }.start()
    }

    companion object {
        private const val KEY = "account_store"

        // ── 选号策略 ────────────────────────────────────────────────
        const val STRATEGY_STICKY_UNTIL_UNAVAILABLE = "sticky_until_unavailable"
        const val STRATEGY_USAGE = "usage"
        const val STRATEGY_ROTATE = "rotate"

        /** 遗留策略名，行为等同 [STRATEGY_USAGE]，界面选不到。 */
        const val STRATEGY_SMART = "smart"
        const val STRATEGY_ORDER = "order"
        const val STRATEGY_PACE = "pace"

        val STRATEGIES = listOf(
            STRATEGY_STICKY_UNTIL_UNAVAILABLE,
            STRATEGY_USAGE,
            STRATEGY_ROTATE,
        )

        /** 归一化策略名；遗留值 smart/order/pace 映射到额度优先。 */
        fun normalizeStrategyId(id: String): String = when (id) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
            STRATEGY_ROTATE -> STRATEGY_ROTATE
            STRATEGY_USAGE -> STRATEGY_USAGE
            STRATEGY_SMART, STRATEGY_ORDER, STRATEGY_PACE -> STRATEGY_USAGE
            else -> STRATEGY_STICKY_UNTIL_UNAVAILABLE
        }

        fun strategyLabel(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "稳定优先"
            STRATEGY_USAGE -> "额度优先"
            STRATEGY_ROTATE -> "轮询"
            else -> id
        }

        fun strategyHint(id: String): String = when (normalizeStrategyId(id)) {
            STRATEGY_STICKY_UNTIL_UNAVAILABLE -> "同一会话固定一个号，只有它失效才换"
            STRATEGY_USAGE -> "余额最多的先用"
            STRATEGY_ROTATE -> "每个请求换一个号，把负载摊平"
            else -> ""
        }

        @Volatile private var instance: AccountStore? = null

        fun get(ctx: Context): AccountStore {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
                    ?: run {
                        RLog.e("AccountStore", "无法获取 RibbonApp 实例")
                        throw IllegalStateException("RibbonApp 未初始化")
                    }
                val store = AccountStore(app.pool)
                instance = store
                return store
            }
        }

        /** 测试或手动重置时清除实例。 */
        fun reset() {
            instance = null
        }
    }
}
