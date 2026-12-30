package com.github.mytv.box.spider

/**
 * 脚本和爬虫自己输出的日志：Python 的 `print` / `self.log`、JS 的 `console.log`、jar 的 `SpiderDebug.log`，
 * 以及调用脚本时抛出的异常。`:spider` 不依赖 app 的运行日志，由 app 在启动时接上 [sink]。
 */
object SpiderLog {
    /** `site` 是站点 key，查不到是哪个站点时为 null（脚本自己开的线程里输出的）。 */
    @Volatile
    var sink: ((level: Char, site: String?, message: String) -> Unit)? = null

    private val current = ThreadLocal<String?>()

    /** 在 [site] 名下执行：期间本线程输出的日志都算这个站点的。 */
    fun <T> within(site: String?, block: () -> T): T {
        val outer = current.get()
        current.set(site)
        try {
            return block()
        } finally {
            if (outer == null) current.remove() else current.set(outer)
        }
    }

    /** 本线程以后都归 [site]：JS 脚本各有自己的专属线程，不用每次调用都 [within]。 */
    internal fun bind(site: String) = current.set(site)

    @JvmStatic
    @JvmOverloads
    fun write(level: Char, message: String?, site: String? = null) {
        if (message.isNullOrBlank()) return
        runCatching { sink?.invoke(level, site ?: current.get(), message) }
    }

    /** 调用脚本出错：带上调用栈，Python 的栈里有脚本文件名和行号。 */
    @JvmStatic
    @JvmOverloads
    fun failure(what: String, error: Throwable, site: String? = null) {
        val stack = error.stackTraceToString().lineSequence().take(MAX_STACK_LINES).joinToString("\n")
        write('E', "$what：$stack", site)
    }

    private const val MAX_STACK_LINES = 16
}
