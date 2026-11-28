package com.ribbon.gateway.store

import android.content.Context
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.Credits

/**
 * 账号存储（UI 兼容层）。
 *
 * 对照旧项目 AccountStore，只保留 UI 用到的成员：
 * - [get]：从 Application 拿实例
 * - [snapshot]：全部账号
 * - [byProvider]：按渠道列账号
 * - [totalCredits]：额度总和
 * - [CheckinSummary]：签到汇总
 *
 * 真正的存储在 [AccountPool]，这里做一层包装，让 UI 代码无需改接口。
 */
class AccountStore(
    /**
     * 账号池。公开是为了让 UI 的纯函数（如 channelStats）能按
     * 「网关真实可达性」口径判断，而不必把整个 AccountStore 传进去。
     *
     * 只读用途：调用方可以查，但改账号请走 AccountStore 的方法，
     * 否则会漏掉索引/通知更新。
     */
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

    /**
     * 额度总和。
     *
     * 从 [Account.credits] 累加。额度查询是异步的（走各渠道的 credits()），
     * 结果写回账号本身。只算新鲜的（6 小时内查过），过期按 0 计。
     * 没查过或查不到的按 0 计 —— **不许编造**，查不到就是没有。
     */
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

    /**
     * 额度排名权重。越大越优先。
     *
     * - 免费额度模型 → 0（最高优先，不消耗额度）
     * - 额度新鲜且 > 0 → 实际额度
     * - 额度为 0 → -1.0（最低）
     * - 额度过期或未知 → -0.5
     */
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

    /** 持久化（AccountPool 已经每次写完即落盘，这里是兼容旧 UI 的空调用）。 */
    fun save() {
        // AccountPool.put/remove 内部已经 save()，无需额外动作
    }

    /**
     * 凭据是否可用于发起请求。
     *
     * 判据：启用 + 未失效 + 有 token + 未过期。
     */
    fun isCredentialUsable(acc: Account): Boolean = acc.isUsable()

    /**
     * 存储是否降级（读写失败）。
     *
     * AccountPool 写失败时只记日志不抛异常，这里通过检查文件是否可写判断。
     * 当前实现恒 false —— 真正的降级检测需要 AccountPool 暴露状态位。
     */
    fun isStorageDegraded(): Boolean = false

    /** 最近一次额度查询的时间（取所有账号里最新的）。 */
    fun lastCreditsCheckedAtMs(): Long =
        pool.all().maxOfOrNull { it.creditsCheckedAtMs } ?: 0L

    /**
     * 刷新单个账号的额度。
     *
     * **同步签名 + 内部起线程**：UI 在 forEach 里同步调用（不等待结果），
     * 结果通过 [onDone] 回调。改成 suspend 会让所有调用点都要包协程，
     * 而那些调用点本身就在批量循环里，改起来会把循环搞乱。
     *
     * @param onDone 回调（info 为 null 表示失败）。
     */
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

    /**
     * 把一次额度查询结果写回账号：成功写标量 + 结构化快照并清错误；
     * 失败记错误并落 failed 快照。[refreshCredits] 与 [fetchAllCredits] 共用。
     */
    private fun writeCreditResult(acc: Account, info: Credits?) {
        val now = TimeSource.millis()
        // 以池内最新记录为基底，避免覆盖查询期间其他写入（如续期换票）。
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

    /**
     * 刷新所有账号的额度。
     *
     * @param onProgress (已完成, 总数)
     * @param onDone 全部完成
     */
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
                // 与 refreshCredits 同一写回口径：成功写快照，失败落 failed。
                writeCreditResult(acc, info)
                done++
                onProgress(done, accounts.size)
            }
            onDone(done)
        }.start()
    }

    /**
     * 批量查询某渠道下所有账号的签到状态（不领取）。
     *
     * 界面在「渠道详情」页要一次看到整个渠道的签到情况，
     * 逐个调 [fetchCheckinStatus] 会起 N 个线程并各自回写，
     * 界面会抖 N 次。这里合成一个线程顺序跑，只在每个账号完成后
     * 回调一次 [onEach]（用于局部刷新），全部结束再回调 [onDone]。
     *
     * @param provider 渠道 id。null = 所有渠道
     * @param minAgeMs 跳过这个毫秒数内刚查过的账号。
     *        0 = 全部重查。默认 0 是因为用户点「刷新」就是要最新值。
     * @param onEach 每个账号查完后回调，界面可在这里重新 snapshot
     * @param onDone 全部完成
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
                    // 把结果写回账号，界面下次 snapshot 就能看到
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

    /**
     * 查询单个账号的签到状态（不领取）。
     *
     * 用于界面显示「今日已签到 / 可签到」。
     */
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

    /**
     * 拉取单个账号的额度（带后台标记）。
     *
     * @param background true = 静默拉取（不弹提示）
     */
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
     * 立即续期某渠道的所有账号。
     *
     * @return 成功续期的账号数
     *
     * **同步 + 内部起线程**，与 [refreshCredits] 同口径：
     * UI 在按钮回调里直接调，不想等结果。
     */
    /**
     * 手动续期一个渠道的所有账号。
     *
     * 内部起线程（UI 在按钮回调里直接调），与 [refreshCredits] 同口径。
     * 实际续期走 [renewOne] —— 与自动续期**共用同一份逻辑**，
     * 避免「手动能续、自动不能续」或两处行为不一致。
     *
     * @return 立即返回本次尝试的账号数；成功数通过 [onDone] 回调。
     *         需要同步拿结果时用 [renewChannelNowBlocking]。
     */
    fun renewChannelNow(provider: String, onDone: (Int) -> Unit = {}): Int {
        val accounts = renewTargets(provider)
        if (accounts.isEmpty()) {
            onDone(0)
            return 0
        }
        Thread {
            // renewOne 是 suspend（内部发网络请求）。这里在独立线程里用
            // runBlocking 收口 —— 不在主线程，不会卡 UI。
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

    /**
     * 同步版：阻塞直到全部续完，返回成功数。
     *
     * 给「必须在拿到结果后再继续」的场景用（如 UI 弹 toast 报准确数字）。
     * 内部用 runBlocking 包 suspend，调用方请确保不在主线程。
     */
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
     * 单账号续期 —— **手动与自动的唯一实现**。
     *
     * 成功时把新凭据写回池子并返回；失败时抛出 [com.ribbon.gateway.channel.RefreshFailure]
     * 让调用方按类型决定重试策略（自动续期要用）。
     *
     * 手动续期不想让异常冒到 UI，用 [renewChannelNowBlocking] 包一层 runCatching。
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

    /**
     * 拉取账号可用模型并写回。
     *
     * Router 解析裸模型名时读 account.knownModels，
     * 这个字段只有写回后才有值。
     */
    suspend fun fetchAndCacheModels(acc: Account): List<String> {
        val ch = com.ribbon.gateway.channel.ChannelRegistry.of(acc) ?: return emptyList()
        val models = runCatching { ch.fetchModels(acc) }.getOrDefault(emptyList())
        if (models.isEmpty()) return emptyList()
        val latest = pool.get(acc.provider, acc.uid) ?: acc
        if (latest.knownModels == models) return models
        pool.put(latest.copy(knownModels = models))
        return models
    }

    /**
     * 账号是否可续期。
     *
     * 三条都要满足：
     * 1. 启用且凭据未标失效
     * 2. 有 refresh_token（部分渠道靠 cookie，也算）
     * 3. 渠道声明支持续期
     */
    fun canRenew(acc: Account): Boolean {
        if (!acc.enabled || acc.authInvalid) return false
        if (acc.refreshToken.isEmpty() && acc.accessToken.isEmpty()) return false
        return supportsRefresh(acc)
    }

    // ── 自动续期 ──────────────────────────────────────────────────────

    /**
     * 续期调度器。懒加载 —— 没调用过 [startAutoRenew] 时为 null。
     *
     * 生命周期跟 AccountStore 走（进程级），不跟 Activity 走：
     * 用户切到别的页面、甚至退到后台，续期也要继续跑。
     */
    @Volatile
    private var scheduler: com.ribbon.gateway.core.RefreshScheduler? = null

    /**
     * 启动自动续期。
     *
     * 把所有**支持续期且凭据可用**的账号挂到调度器上：
     * 每个账号按自己的 `expiresAtMs` 算出首次触发时刻，
     * 到期前 [com.ribbon.gateway.core.RefreshScheduler.LEAD_MS] 开始续。
     *
     * ## 幂等
     * 重复调用不会重复挂载 —— 已有调度器时直接返回。
     * 需要在账号变化后重新挂载时先 [stopAutoRenew]。
     *
     * ## 为什么不在这里起线程
     * 调度器内部用协程 `delay`，本身就是非阻塞的。
     * 再套一层 Thread 只是多一个闲置线程。
     */
    fun startAutoRenew(scope: kotlinx.coroutines.CoroutineScope) {
        if (scheduler != null) return
        // 先声明再赋值：onRefresh 里要用 s.arm 重新武装，
        // 而 lambda 捕获的是变量本身，所以不能用 val s = RefreshScheduler(..., onRefresh = { s.arm() })
        // —— 那样 s 在 lambda 里还没初始化。
        lateinit var s: com.ribbon.gateway.core.RefreshScheduler
        s = com.ribbon.gateway.core.RefreshScheduler(
            scope = scope,
            onRefresh = { uid ->
                // 按 uid 找到账号，走与手动续期同一个 renewOne
                val acc = pool.all().firstOrNull { it.uid == uid } ?: return@RefreshScheduler
                val renewed = renewOne(acc)
                if (renewed != null) {
                    // 续期成功后重新武装下一次 —— 新凭据有新到期时间。
                    // 不重新 arm 就只续一次，之后凭据还是会过期。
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

    /**
     * 账号新增/凭据变化后，把它挂到调度器上。
     *
     * 登录成功、手动导入、续期成功都要调 —— 否则新账号不会被自动续期。
     */
    fun armAutoRenew(acc: Account) {
        // 新账号入池（登录成功 / 导入）即发起一次额度查询，结果落快照。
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

    /** 签到全部。占位实现：返回全 0 汇总。 */
    /**
     * 批量签到。
     *
     * 逐账号调渠道的 [com.ribbon.gateway.channel.CredentialChannel.checkin]，
     * 把结果分类计数，并把状态写回 [Account.checkinInfo]。
     *
     * **同步 + 内部起线程**，与 [refreshCredits] 同口径：
     * UI 在按钮回调里直接调，结果通过回调走。
     *
     * @param provider 限定渠道，null = 全部
     * @param onProgress 已完成数 / 总数
     * @param onDone 汇总
     * @param shouldContinue 返回 false 时提前中止，让用户能取消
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
                        // 失败时保留上次的 active/todayCheckedIn，只标 stale ——
                        // 一次网络抖动不该让界面从「已签」跳回「未签」，
                        // 用户会以为签到丢了、跑去重签，可能被上游拒或重复消耗。
                        // 但也不能撒谎：stale=true 让界面显示「已签 · 待确认」。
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

        /** 旧版遗留策略名，行为等同 [STRATEGY_USAGE]。**不是新策略**，界面选不到。 */
        const val STRATEGY_SMART = "smart"
        const val STRATEGY_ORDER = "order"
        const val STRATEGY_PACE = "pace"

        val STRATEGIES = listOf(
            STRATEGY_STICKY_UNTIL_UNAVAILABLE,
            STRATEGY_USAGE,
            STRATEGY_ROTATE,
        )

        /**
         * 归一化策略名。
         *
         * **旧值映射必须保留**：smart/order/pace 是旧版遗留名，
         * 存储里可能有这些值，读出来要认。落到 else 会静默变成「稳定优先」，
         * 而用户从没改过设置。
         */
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
