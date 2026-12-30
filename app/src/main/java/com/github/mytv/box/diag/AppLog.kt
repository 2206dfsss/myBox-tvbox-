package com.github.mytv.box.diag

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 运行日志（设计稿 S23「运行日志」，规范 §5.8.0 `internal_log_enabled`）：内存里的环形缓冲区，应用自己的和脚本输出的
 * 各留最近 [MAX_ENTRIES] 条（脚本刷得再多也不会把应用的挤掉），不落盘；崩溃时一起写进报告，诊断包里也带上。
 * 写入时就脱敏（[Redactor.forLog]：凭据换成 `<redacted>`，网址参数换成 `…`）。[enabled] 关掉后不再记录，已有的条目也清空。
 *
 * 「浏览器实时日志」（[LogPageRoute]）打开期间 [live] 为 true，脚本输出另留一份原文给网页看，方便调试；
 * 复制、分享、崩溃报告、诊断包始终用脱敏过的。
 *
 * 纯 Kotlin（不碰 android.util.Log），单元测试可以直接用。
 */
object AppLog {
    const val MAX_ENTRIES = 500
    private const val MAX_MESSAGE = 1_500

    /** 脚本输出的原文最多留这么长。 */
    private const val MAX_RAW = 4_000

    /** [seq] 从 1 递增，不会因为清空而重来；[raw] 是脚本输出的原文，只在 [live] 时有。 */
    data class Entry(
        val at: Long,
        val level: Char,
        val tag: String,
        val message: String,
        val seq: Long = 0,
        val script: Boolean = false,
        val raw: String? = null,
    ) {
        fun format(): String = "${timeFormat.get()!!.format(Date(at))} $level/$tag: $message"
    }

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)
    }
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)
    private val scripts = ArrayDeque<Entry>()
    private var lastSeq = 0L

    /** 本次运行的编号：网页据此发现应用重启过，[Entry.seq] 又从头开始了。 */
    val session: Long = System.currentTimeMillis()

    @Volatile
    var enabled: Boolean = true
        set(value) {
            field = value
            if (!value) clear()
        }

    /** 「浏览器实时日志」开着。 */
    @Volatile
    var live: Boolean = false
        set(value) {
            field = value
            lock.withLock {
                if (!value) scripts.indices.forEach { scripts[it] = scripts[it].copy(raw = null) }
                changed.signalAll()
            }
        }

    /** 同时转给 logcat（Android 上由 [com.github.mytv.box.MyBoxApplication] 接上）。 */
    @Volatile
    var sink: ((level: Char, tag: String, message: String) -> Unit)? = null

    fun d(tag: String, message: String) = add('D', tag, message)
    fun i(tag: String, message: String) = add('I', tag, message)
    fun w(tag: String, message: String, error: Throwable? = null) = add('W', tag, withError(message, error))
    fun e(tag: String, message: String, error: Throwable? = null) = add('E', tag, withError(message, error))

    private fun withError(message: String, error: Throwable?) =
        if (error == null) message else "$message — ${error.javaClass.simpleName}: ${error.message}"

    fun add(level: Char, tag: String, raw: String, at: Long = System.currentTimeMillis()) {
        if (!enabled) return
        val message = Redactor.forLog(raw.take(MAX_MESSAGE))
        runCatching { sink?.invoke(level, tag, message) }
        append(entries) { Entry(at, level, tag, message, it) }
    }

    /** 脚本自己输出的一条（Python 的 print、JS 的 console.log、jar 的 SpiderDebug.log），[site] 是站点 key。 */
    fun script(level: Char, site: String?, text: String, at: Long = System.currentTimeMillis()) {
        if (!enabled) return
        val message = Redactor.forLog(text.take(MAX_MESSAGE))
        val raw = if (!live) null else if (text.length <= MAX_RAW) text else "${text.take(MAX_RAW)} …（共 ${text.length} 字）"
        // 不转 logcat：脚本的输出在各自的入口已经写过了
        append(scripts) { Entry(at, level, if (site == null) "脚本" else "脚本[$site]", message, it, script = true, raw = raw) }
    }

    private fun append(queue: ArrayDeque<Entry>, entry: (seq: Long) -> Entry) = lock.withLock {
        while (queue.size >= MAX_ENTRIES) queue.removeFirst()
        queue.addLast(entry(++lastSeq))
        changed.signalAll()
    }

    /** 按写入顺序。 */
    fun snapshot(): List<Entry> = after(0)

    private fun after(seq: Long): List<Entry> = lock.withLock {
        (entries.filter { it.seq > seq } + scripts.filter { it.seq > seq }).sortedBy { it.seq }
    }

    /** [seq] 之后的条目；还没有就等，最多等 [timeoutMs]，[live] 关掉时立即返回。 */
    fun await(seq: Long, timeoutMs: Long): List<Entry> = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (live && lastSeq <= seq && left > 0) left = changed.awaitNanos(left)
        after(seq)
    }

    val size: Int get() = lock.withLock { entries.size + scripts.size }

    fun clear() = lock.withLock {
        entries.clear()
        scripts.clear()
    }

    /** 纯文本，一行一条。 */
    fun exportText(): String = snapshot().joinToString("\n") { it.format() }
}
