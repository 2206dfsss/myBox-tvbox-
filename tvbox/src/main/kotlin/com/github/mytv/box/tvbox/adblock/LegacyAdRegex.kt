package com.github.mytv.box.tvbox.adblock

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToLong

/**
 * 旧配置里的 m3u8 去广告正则：TVBox `rules[].regex` 里含 `#EXTINF`、`#EXT-X-DISCONTINUITY` 等标签的条目
 * （M3、FongMi 的 `M3u8` 都按它删分片）。这里不做文本替换，而是找出每条正则匹配到的文字里夹着哪些分片，
 * 交给 [HlsAdAnalyzer] 和别的规则一起过安全阈值。
 *
 * 纯数字的条目（`18.0`、`-15`）是另一套意思（M3 `M3u8.scanAd`）：一个 `#EXT-X-DISCONTINUITY` 开始的段，
 * 第一片的时长（带 `-` 时看最后一片；另外也看整段加起来）以这个数字开头，这一段整个是广告。
 *
 * 正则来自别人的配置，写坏了会卡死：统一放到后台线程里跑，超过时限就不要它的结果。
 */
internal object LegacyAdRegex {
    /** 更长的条目直接不认。 */
    const val MAX_PATTERN = 512

    /** 同时最多跑几个；之前的卡住了，后来的直接放弃（宁可不去广告，也不堆积线程）。 */
    private const val MAX_CONCURRENT = 2

    /** 一条正则最多认这么多处匹配。 */
    private const val MAX_MATCHES = 5000

    private val NUMBER = Regex("-?\\d+(?:\\.\\d+)?")

    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "HlsAdRegex").apply { isDaemon = true } }
    private val running = AtomicInteger()

    class Entry(val source: String, val regex: Regex?, val number: String?)

    /** 编译；写坏了的、太长的不认。 */
    fun compile(patterns: List<String>): List<Entry> = patterns.distinct().mapNotNull { raw ->
        val p = raw.trim()
        if (p.isEmpty() || p.length > MAX_PATTERN) return@mapNotNull null
        val negative = p.substringAfter("-", p)
        if (NUMBER.matches(p) && negative.toDoubleOrNull() != null) return@mapNotNull Entry(p, null, p)
        val regex = runCatching { Regex(p) }.getOrNull() ?: return@mapNotNull null
        Entry(p, regex, null)
    }

    /** 被这些条目标成广告的分片序号，并成连续的几段。超时的话正则那一半不算。 */
    fun mark(entries: List<Entry>, playlist: HlsPlaylist, timeoutMs: Long): List<IntRange> {
        if (entries.isEmpty() || playlist.segments.isEmpty()) return emptyList()
        val indices = HashSet<Int>()
        numeric(entries.filter { it.number != null }, playlist).forEach { indices += it }
        val regexes = entries.filter { it.regex != null }
        if (regexes.isNotEmpty()) indices += timed(regexes, playlist, timeoutMs)
        // 全标上了也不在这里拦：交给分析器按阈值报「删得太多」
        return if (indices.isEmpty()) emptyList() else ranges(indices)
    }

    private fun numeric(entries: List<Entry>, playlist: HlsPlaylist): List<IntRange> {
        if (entries.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>()
        val segments = playlist.segments
        var i = 0
        while (i < segments.size) {
            var j = i
            while (j + 1 < segments.size && !segments[j + 1].startsDiscontinuity) j++
            val first = segments[i].durationSec.toString()
            val last = segments[j].durationSec.toString()
            val total = (segments.subList(i, j + 1).sumOf { it.durationSec }.coerceAtLeast(0.0) * 10_000).roundToLong() / 10_000.0
            val totalText = total.toString()
            val hit = entries.any { e ->
                val n = e.number ?: return@any false
                if (n.startsWith("-")) last.startsWith(n.substring(1)) else first.startsWith(n) || totalText.startsWith(n)
            }
            if (hit) out += i..j
            i = j + 1
        }
        return out
    }

    private fun timed(entries: List<Entry>, playlist: HlsPlaylist, timeoutMs: Long): List<Int> {
        // 数的是还在跑的线程（不是在等结果的调用）：卡住的那一个会一直占着名额，后来的直接放弃
        if (running.get() >= MAX_CONCURRENT) return emptyList()
        val future = pool.submit<List<Int>> {
            running.incrementAndGet()
            try {
                val out = ArrayList<Int>()
                for (e in entries) {
                    var count = 0
                    // findAll 是惰性的：认够 [MAX_MATCHES] 处就不再往下匹配
                    for (m in e.regex!!.findAll(playlist.text)) {
                        if (count++ >= MAX_MATCHES) break
                        if (m.value.isNotEmpty()) out += playlist.segmentsIn(m.range.first, m.range.last + 1)
                    }
                }
                out
            } finally {
                running.decrementAndGet()
            }
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS).distinct()
        } catch (e: TimeoutException) {
            emptyList()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun ranges(indices: Collection<Int>): List<IntRange> {
        val sorted = indices.sorted()
        val out = ArrayList<IntRange>()
        var first = sorted.first()
        var last = first
        for (i in sorted.listIterator(1)) {
            if (i != last + 1) {
                out += first..last
                first = i
            }
            last = i
        }
        out += first..last
        return out
    }
}
