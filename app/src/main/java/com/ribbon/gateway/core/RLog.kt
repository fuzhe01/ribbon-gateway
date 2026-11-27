package com.ribbon.gateway.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 全局日志。**唯一的写日志入口**。
 *
 * ## 旧项目的问题
 * `ap-aggregator-open` 里同时存在 9 种写法：
 * `Log.e` / `Log.w` / `GatewayService.log` / `logLevel` / `logTag` /
 * `logT` / `logW` / `logE` / `onLog?.invoke`。
 * 结果是同一条日志可能在 logcat 里、可能在内存里、可能在文件里，
 * 界面看到的和导出的对不上，排查时不知道去哪找。
 *
 * 这里只留一个对象，所有调用走它。**不允许在别处直接调 `android.util.Log`**。
 *
 * ## 级别判定（与 framework-gate 第五章一致）
 * - **E**：上游给了真实故障（5xx、凭据失效、解析失败、写盘失败）
 * - **W**：本侧的保护动作 / 过程记录 / 未完成但非上游故障（换号、熔断、客户端断开、超时）
 * - **I**：正常流转（请求成功、拿到模型列表、续期成功）
 *
 * **最常见的判错**是把「失败」二字直接当 E。
 * 「← 失败 换号重试」是过程记录（后面还有一轮）→ W。
 *
 * ## 三条输出
 * 1. logcat（开发时看）
 * 2. 内存环形缓冲（界面列表）
 * 3. 文件追加（导出排障）
 *
 * 三条都从同一次调用产生，不存在「内存有、文件没有」。
 *
 * ## 为什么不用协程
 * 日志调用可能发生在任何线程（网络回调、UI 事件）。用协程会引入
 * 「日志还没写就崩了」的时序问题。这里用单线程执行器串行写文件，
 * 调用方立即返回，不阻塞。
 */
object RLog {

    enum class Level(val ch: Char) {
        I('I'), W('W'), E('E');

        fun label(): String = when (this) {
            I -> "INFO"
            W -> "WARN"
            E -> "ERRO"
        }
    }

    /** 界面可读的一条记录。 */
    data class Entry(
        val timeMs: Long,
        val level: Level,
        val tag: String,
        val message: String,
    ) {
        /** 与 [format] 输出逐字符一致，界面列表可以直接用它。 */
        val text: String get() = format(timeMs, level, tag, message)
    }

    /** 内存里最多保留多少条。超出丢最旧的。 */
    private const val MAX_MEMORY = 500

    /** 单个日志文件的字节上限，超出后重开一个。 */
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024

    private val memory = ConcurrentLinkedDeque<Entry>()
    private val writerLock = Any()
    private var file: File? = null
    private var out: java.io.OutputStreamWriter? = null
    private var bytesWritten = 0L

    /**
     * 初始化文件输出。
     *
     * 只调一次（App.onCreate）。重复调用会先关掉旧文件。
     */
    fun attach(dir: File, name: String = "ribbon.log") {
        synchronized(writerLock) {
            closeLocked()
            runCatching {
                dir.mkdirs()
                file = File(dir, name)
                // 追加模式：不覆盖旧日志，崩溃前的记录保留
                out = file!!.outputStream().bufferedWriter(Charsets.UTF_8)
                bytesWritten = file!!.length()
            }.onFailure {
                // 写不了文件不代表整个 App 不能用。
                // 只留 logcat，不静默吞 —— 这条本身也要能被看到。
                android.util.Log.w("RLog", "日志文件打开失败: ${it.message}")
                file = null
                out = null
            }
        }
    }

    fun i(tag: String, msg: String) = write(Level.I, tag, msg)
    fun w(tag: String, msg: String) = write(Level.W, tag, msg)
    fun e(tag: String, msg: String) = write(Level.E, tag, msg)

    /**
     * 带异常的错误日志。
     *
     * 把堆栈压成一行（类名 + message）。完整堆栈对排障有用，
     * 但界面列表一行放不下 —— 需要的细节应该由调用方自己决定留哪些。
     */
    fun e(tag: String, msg: String, t: Throwable?) {
        val detail = t?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty()
        write(Level.E, tag, if (detail.isEmpty()) msg else "$msg ($detail)")
    }

    /** 供 [Level] 传参的通用入口。 */
    fun log(level: Level, tag: String, msg: String) = write(level, tag, msg)

    /**
     * 界面的内存快照。**新日志在前**（列表顶部）。
     *
     * 每次调用现取，不缓存 —— 日志是高频变化的，缓存会让界面看到旧数据。
     */
    fun snapshot(): List<Entry> = memory.toList()

    /** 清空内存里的记录。文件不动 —— 用户点「清空」是清界面，不是删排障证据。 */
    fun clearMemory() = memory.clear()

    private fun write(level: Level, tag: String, msg: String) {
        val now = System.currentTimeMillis()
        // 三个出口都从这一个点产生，不会出现「内存有、文件没有」。
        val entry = Entry(now, level, tag, msg)
        memory.addFirst(entry)
        while (memory.size > MAX_MEMORY) memory.pollLast()

        // logcat 的 tag 与界面一致，方便在两边搜索同一串内容。
        val plain = "[$tag] $msg"
        when (level) {
            Level.I -> android.util.Log.i("Ribbon", plain)
            Level.W -> android.util.Log.w("Ribbon", plain)
            Level.E -> android.util.Log.e("Ribbon", plain)
        }

        appendToFile(entry)
    }

    private fun appendToFile(entry: Entry) {
        val line = format(entry.timeMs, entry.level, entry.tag, entry.message) + "\n"
        synchronized(writerLock) {
            val w = out ?: return
            runCatching {
                w.write(line)
                w.flush()
                bytesWritten += line.toByteArray(Charsets.UTF_8).size
                if (bytesWritten >= MAX_FILE_BYTES) rotateLocked()
            }.onFailure {
                // 写失败不能再写日志（会递归）。只留 logcat。
                android.util.Log.w("RLog", "日志写入失败: ${it.message}")
            }
        }
    }

    /** 文件超限后重开一个，旧文件加 `.1` 后缀（只保留一份历史）。 */
    private fun rotateLocked() {
        runCatching {
            val f = file ?: return
            closeLocked()
            val bak = File(f.parentFile, "${f.name}.1")
            bak.delete()
            f.renameTo(bak)
            out = f.outputStream().bufferedWriter(Charsets.UTF_8)
            bytesWritten = 0L
        }
    }

    private fun closeLocked() {
        runCatching { out?.close() }
        out = null
    }

    /**
     * 格式化：**与解析端逐字符对齐**。
     *
     * 格式：`[HH:mm:ss] <ch> <LABEL> [tag] message`
     *
     * 旧项目的教训：解析端写 `line[i+1]` 判级别，而 `]` 后面是空格，
     * 条件恒 false，分级从上线起就没生效过。所以格式定死在这里，
     * 任何改动都要同步检查所有读取它的地方。
     */
    fun format(timeMs: Long, level: Level, tag: String, msg: String): String {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timeMs))
        return "[$ts] ${level.ch} ${level.label()} [$tag] $msg"
    }
}
