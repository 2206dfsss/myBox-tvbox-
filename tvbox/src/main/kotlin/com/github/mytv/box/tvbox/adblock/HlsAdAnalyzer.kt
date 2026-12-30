package com.github.mytv.box.tvbox.adblock

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

// ---------------------------------------------------------------------------------------------
// 去广告分析：把一份媒体列表和一组规则放在一起，得出「哪几段是广告」。
//
// 两种规则：
// - 结构化规则 [HlsAdRule]（一键学习、AI 归纳）：把列表按「不连续标记 / 主机 / 目录的变化」切成一段一段，
//   逐段核对条件；
// - 旧配置里的 m3u8 正则（TVBox 的 `rules[].regex`，见 [LegacyAdRegex]）：正则匹配到的文字里夹着的分片算广告。
//
// 无论哪种规则命中，最后都要过安全阈值（[Limits]）：删得太多就不删，原样播放。
// ---------------------------------------------------------------------------------------------

/** 参与分析的全部规则。 */
class AdRules(
    val structured: List<HlsAdRule> = emptyList(),
    /** 配置里针对这个列表地址的 m3u8 去广告正则。 */
    val legacy: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = structured.none { it.enabled } && legacy.isEmpty()

    companion object {
        val EMPTY = AdRules()
    }
}

/** 这次播放是谁：决定规则的作用范围。 */
data class AdTarget(
    val playlistUrl: String,
    val siteKey: String? = null,
    val siteName: String = "",
)

/** 没有去掉任何东西的原因。 */
enum class AdSkip {
    /** 开头不是 `#EXTM3U`。 */
    NotPlaylist,
    TooLarge,
    /** 主列表：要看它下面的媒体列表。 */
    Master,
    /** 没有结束标记（直播、低延迟），或者还没有分片。 */
    Live,
    /** 有字节范围、低延迟分片这类改了会出问题的结构。 */
    Unsupported,
    NoRules,
    /** 命中的太多（超过比例或总时长上限），宁可不去。 */
    OverLimit,
}

/** 安全阈值。 */
data class Limits(
    /** 去掉的分片按时长、按片数算都不能超过全列表的这个比例。 */
    val maxRemovedRatio: Double = 0.35,
    /** 一条结构化规则一集最多去掉多少秒（规则自己没写时）。 */
    val ruleMaxSec: Double = 90.0,
    /** 配置正则一集最多去掉多少秒。 */
    val legacyMaxSec: Double = 300.0,
    /** 配置正则的总耗时上限；超时的结果丢弃。 */
    val regexTimeoutMs: Long = 800,
)

/** 一段连续的广告分片（原列表时间轴）。 */
data class AdBlock(
    val startSec: Double,
    val endSec: Double,
    val firstIndex: Int,
    val lastIndex: Int,
    val ruleIds: Set<String>,
) {
    val segmentCount: Int get() = lastIndex - firstIndex + 1
    val durationSec: Double get() = endSec - startSec
    val rangeMs: LongRange get() = (startSec * 1000).roundToLong() until (endSec * 1000).roundToLong()
}

/** 分析结果。[skip] 不是 null 时 [blocks] 一定为空。 */
class AdReport(
    val url: String,
    /** 解析出来的列表；不是播放列表、或者太大时为 null。 */
    val playlist: HlsPlaylist?,
    val blocks: List<AdBlock>,
    val skip: AdSkip?,
) {
    val isEmpty: Boolean get() = blocks.isEmpty()
    val removedSec: Double = blocks.sumOf { it.durationSec }
    val removedCount: Int = blocks.sumOf { it.segmentCount }

    /** 原列表时间轴和去掉广告后的播放时间轴的换算。 */
    val timeline: AdTimeline = AdTimeline(blocks.map { it.rangeMs })

    val rangesMs: List<LongRange> get() = blocks.map { it.rangeMs }

    /** 有没有配置规则命中。 */
    val hasLegacy: Boolean get() = blocks.any { AdReport.LEGACY_RULE_ID in it.ruleIds }

    companion object {
        /** 配置正则的规则号（界面上显示成「配置规则」）。 */
        const val LEGACY_RULE_ID = "config"
    }
}

/** 列表里连续的一段：同一个主机、同一个目录，中间没有不连续标记。 */
internal class Block(val first: Int, val last: Int, val segments: List<HlsSegment>) {
    val host: String? get() = segments.first().host
    val startsDiscontinuity: Boolean get() = segments.first().startsDiscontinuity
    val count: Int get() = segments.size
    val totalSec: Double = segments.sumOf { it.durationSec }
    val startSec: Double get() = segments.first().startSec
    val endSec: Double get() = segments.last().endSec
    val minDuration: Double = segments.minOf { it.durationSec }
    val maxDuration: Double = segments.maxOf { it.durationSec }

    fun endsDiscontinuity(playlist: HlsPlaylist): Boolean =
        last == playlist.segments.lastIndex || playlist.segments[last + 1].startsDiscontinuity

    fun position(playlist: HlsPlaylist): String = HlsAdMatch.positionOf(first, last, playlist.segments.size)

    fun toAdBlock(ruleIds: Set<String>) = AdBlock(startSec, endSec, first, last, ruleIds)
}

/** 切成连续的段：不连续标记、主机、目录任何一个变了就另起一段。 */
internal fun HlsPlaylist.blocks(): List<Block> {
    val out = ArrayList<Block>()
    var from = 0
    for (i in 1 until segments.size) {
        val s = segments[i]
        val prev = segments[i - 1]
        if (s.startsDiscontinuity || s.host != prev.host || s.directory != prev.directory) {
            out += Block(from, i - 1, segments.subList(from, i))
            from = i
        }
    }
    if (segments.isNotEmpty()) out += Block(from, segments.lastIndex, segments.subList(from, segments.size))
    return out
}

/** 这一段符合规则的全部条件，而且证据够 [HlsAdRule.minimumSignals] 类。 */
internal fun Block.satisfies(rule: HlsAdRule, playlist: HlsPlaylist): Boolean {
    val m = rule.match
    var signals = 0
    if (m.hasHost) {
        val other = host != null && host != playlist.mainHost
        if (m.crossHost != null && other != m.crossHost) return false
        if (m.hosts.isNotEmpty() && m.hosts.none { hostMatches(it, host) }) return false
        signals++
    }
    if (m.duration != null) {
        val tol = m.tolerance ?: HlsAdMatch.DEFAULT_TOLERANCE
        if (segments.any { abs(it.durationSec - m.duration) > tol }) return false
        signals++
    } else if (m.hasDuration) {
        val low = m.durationMin ?: 0.0
        val high = m.durationMax ?: Double.MAX_VALUE
        if (segments.any { it.durationSec < low || it.durationSec > high }) return false
        signals++
    }
    if (m.discontinuity != null) {
        val bounded = startsDiscontinuity && endsDiscontinuity(playlist)
        if (bounded != m.discontinuity) return false
        if (m.discontinuity) signals++
    }
    if (m.hasPosition) {
        if (position(playlist) != m.position) return false
        signals++
    }
    if (m.hasUrl) {
        if (m.urlContains.any { part -> segments.any { !it.url.contains(part, ignoreCase = true) } }) return false
        signals++
    }
    if (m.hasSize) {
        if (m.countMin != null && count < m.countMin) return false
        if (m.countMax != null && count > m.countMax) return false
        if (m.totalMin != null && totalSec < m.totalMin) return false
        if (m.totalMax != null && totalSec > m.totalMax) return false
        signals++
    }
    return signals >= rule.minimumSignals
}

/** 规则对这个播放生效：范围为空、命中站点、或者列表和分片的主机里有它写的主机。 */
internal fun HlsAdRule.inScope(playlist: HlsPlaylist, target: AdTarget): Boolean {
    if (scope.isAll) return true
    if (scope.sites.isNotEmpty() && target.siteKey != null && scope.sites.any { it == target.siteKey }) return true
    return scope.hosts.isNotEmpty() && playlist.hosts.any { h -> scope.hosts.any { hostMatches(it, h) } }
}

object HlsAdAnalyzer {
    /** 比这还短的广告段不值得跳。 */
    private const val MIN_BLOCK_SEC = 0.5

    /** 不管删什么，至少给正片留下这么多秒。 */
    private const val MIN_KEEP_SEC = 30.0

    /**
     * 分析一份列表文字。不是播放列表、是主列表、直播、没有规则、命中太多……都不会去掉任何东西，
     * 原因写在 [AdReport.skip] 里，调用方拿 [AdReport.isEmpty] 判断就好。
     * 纯计算；唯一的后台动作是配置正则的超时保护。
     */
    fun analyze(text: String, url: String, rules: AdRules, target: AdTarget = AdTarget(url), limits: Limits = Limits()): AdReport {
        val lines = HlsPlaylistParser.lines(text)
            ?: return AdReport(
                url, null, emptyList(),
                if (HlsPlaylistParser.looksLikePlaylist(text.substring(0, minOf(text.length, 64)))) AdSkip.TooLarge else AdSkip.NotPlaylist,
            )
        val playlist = HlsPlaylistParser.parse(lines, url)
        fun skip(reason: AdSkip) = AdReport(url, playlist, emptyList(), reason)
        if (playlist.isMaster) return skip(AdSkip.Master)
        if (!playlist.isMedia || !playlist.hasEndList) return skip(AdSkip.Live)
        playlist.unsupported?.let { return skip(AdSkip.Unsupported) }
        if (rules.isEmpty) return skip(AdSkip.NoRules)

        val scoped = rules.structured.filter { it.enabled && it.inScope(playlist, target) }
        if (scoped.isEmpty() && rules.legacy.isEmpty()) return skip(AdSkip.NoRules)
        val marked = HashMap<Int, MutableSet<String>>()
        fun mark(range: IntRange, id: String) {
            for (i in range) marked.getOrPut(i) { HashSet() } += id
        }
        // 结构化规则：逐段核对
        val blocks = playlist.blocks()
        val ruleCap = if (scoped.isEmpty()) 0.0 else scoped.maxOf { it.maxTotalSec ?: limits.ruleMaxSec }
        for (rule in scoped) {
            val hits = blocks.filter { it.satisfies(rule, playlist) }
            // 这一条自己就删得太多：整条不生效，也不拖累别的规则
            if (hits.sumOf { it.totalSec } > (rule.maxTotalSec ?: limits.ruleMaxSec)) continue
            hits.forEach { mark(it.first..it.last, rule.id) }
        }
        // 配置里的 m3u8 正则
        if (rules.legacy.isNotEmpty()) {
            LegacyAdRegex.mark(LegacyAdRegex.compile(rules.legacy), playlist, limits.regexTimeoutMs)
                .forEach { mark(it, AdReport.LEGACY_RULE_ID) }
        }
        val ranges = merge(marked, playlist).filter { it.durationSec >= MIN_BLOCK_SEC }
        if (ranges.isEmpty()) return AdReport(url, playlist, emptyList(), null)

        val removedSec = ranges.sumOf { it.durationSec }
        val removedCount = ranges.sumOf { it.segmentCount }
        val total = playlist.totalSec
        val legacyCap = if (rules.legacy.isEmpty()) 0.0 else limits.legacyMaxSec
        val tooMuch = removedSec > max(ruleCap, legacyCap) ||
            (total > 0 && removedSec / total > limits.maxRemovedRatio) ||
            removedCount.toDouble() / playlist.segments.size > limits.maxRemovedRatio ||
            total - removedSec < MIN_KEEP_SEC
        return if (tooMuch) skip(AdSkip.OverLimit) else AdReport(url, playlist, ranges, null)
    }

    /** 一条规则在这份列表里会命中哪些段（学习时的仿真、AI 候选的核对；不看作用范围）。 */
    fun simulate(playlist: HlsPlaylist, rule: HlsAdRule): List<AdBlock> {
        val marked = HashMap<Int, MutableSet<String>>()
        playlist.blocks().filter { it.satisfies(rule, playlist) }.forEach { b ->
            for (i in b.first..b.last) marked.getOrPut(i) { HashSet() } += rule.id
        }
        return merge(marked, playlist)
    }

    /** 被标记的分片并成连续的几段，按时间排好；每段记下是哪些规则标的。 */
    private fun merge(marked: Map<Int, MutableSet<String>>, playlist: HlsPlaylist): List<AdBlock> {
        if (marked.isEmpty()) return emptyList()
        val sorted = marked.keys.filter { it in playlist.segments.indices }.sorted()
        val out = ArrayList<AdBlock>()
        var first = sorted[0]
        var last = first
        val ids = HashSet<String>()
        marked[first]?.let(ids::addAll)
        for (i in sorted.listIterator(1)) {
            if (i != last + 1) {
                out += AdBlock(playlist.segments[first].startSec, playlist.segments[last].endSec, first, last, ids.toSet())
                first = i
                ids.clear()
            }
            last = i
            marked[i]?.let(ids::addAll)
        }
        out += AdBlock(playlist.segments[first].startSec, playlist.segments[last].endSec, first, last, ids.toSet())
        return out
    }
}
