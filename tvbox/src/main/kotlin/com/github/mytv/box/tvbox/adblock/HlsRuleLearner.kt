package com.github.mytv.box.tvbox.adblock

import kotlin.math.ceil

/** 一键学习的结果。 */
sealed interface Learning {
    /** 归纳出的规则；[hits] 是它在这一集里会命中的区间（只有用户标的那一段）。 */
    class Learned(val rule: HlsAdRule, val hits: List<AdBlock>) : Learning

    data class Failed(val reason: Reason) : Learning

    enum class Reason {
        /** 拿不到这一集的列表（不是 HLS，或者取不回来），没有东西可以归纳。 */
        NoPlaylist,
        /** 标的位置不在列表的分片里（比如播的已经不是这份列表）。 */
        Outside,
        /** 标下的这一段占了全片的三分之一以上：正片是连着的一整段，从里面标一处等于把正片都标上了。 */
        TooLong,
        /** 能归纳出的规则都会误伤别的分片。 */
        TooBroad,
        /** 这一段和正片没有任何可以区分的特征。 */
        NoEvidence,
    }
}

/**
 * 一键学习：用户在播放时标出「这里是广告」，从这一集的列表结构里归纳出一条规则，以后同一类片子自动跳。
 *
 * 做法是把这一段和正片比一遍，找出能把它单独圈出来的特征，按「特征稳、证据多」的顺序一个个在本集上试：
 * 第一个只命中这一段（不多不少）的，就是要存的规则。都会误伤的就直说归纳不出来——宁可不去，
 * 也不存一条会跳掉正片的规则（「标记广告段」只对这一部剧生效，没有这个风险）。
 */
object HlsRuleLearner {
    /** 时长差不超过这个就算「每片一样长」。 */
    private const val UNIFORM_SEC = 0.05

    /** 时长范围窄到这个程度以内才值得写进规则。 */
    private const val TIGHT_SEC = 1.0

    /** 标到列表结尾之后这么远，算不在列表里。 */
    private const val EDGE_SEC = 5.0

    /** 手按总有点误差：两头只擦到这么一点的分片不算（广告开始后才按「开始」，播回正片了才按「结束」）。 */
    private const val SLIGHT_SEC = 1.5

    /**
     * 用户标的那一段落在哪几片上（两头只擦到一点点的分片不算），时间取这几片在列表里的起止。
     * 不在列表的分片里时（播的已经不是这份列表）返回 null。
     */
    fun markedRange(playlist: HlsPlaylist, startSec: Double, endSec: Double): AdBlock? {
        val r = marked(playlist, startSec, endSec) ?: return null
        return AdBlock(playlist.segments[r.first].startSec, playlist.segments[r.last].endSec, r.first, r.last, emptySet())
    }

    private fun marked(playlist: HlsPlaylist, startSec: Double, endSec: Double): IntRange? {
        if (maxOf(startSec, endSec) > playlist.totalSec + EDGE_SEC) return null
        val range = playlist.segmentRange(startSec, endSec) ?: return null
        val segments = playlist.segments
        var a = range.first
        var b = range.last
        // 只擦到一点点：不到 1.5 秒，也不到这一片的四分之一
        fun slight(fromSec: Double, untilSec: Double, i: Int) = (untilSec - fromSec) < minOf(SLIGHT_SEC, segments[i].durationSec / 4)
        if (b > a && slight(segments[b].startSec, endSec, b)) b--
        if (a < b && slight(startSec, segments[a].endSec, a)) a++
        return a..b
    }

    fun learn(playlist: HlsPlaylist, startSec: Double, endSec: Double, template: HlsAdRule): Learning {
        val range = marked(playlist, startSec, endSec) ?: return Learning.Failed(Learning.Reason.Outside)
        val blocks = playlist.blocks()
        val first = blocks.firstOrNull { range.first in it.first..it.last } ?: return Learning.Failed(Learning.Reason.Outside)
        val last = blocks.firstOrNull { range.last in it.first..it.last } ?: return Learning.Failed(Learning.Reason.Outside)
        val a = first.first
        val b = last.last
        val markedSec = playlist.segments.subList(a, b + 1).sumOf { it.durationSec }
        // 要学的是大半个列表（整份列表是它的特例）：这样的规则过了安全阈值也生效不了，存下来只会误伤
        if (markedSec > playlist.totalSec * Limits().maxRemovedRatio) return Learning.Failed(Learning.Reason.TooLong)
        val count = b - a + 1
        val candidates = candidates(playlist, a, b)
        if (candidates.isEmpty()) return Learning.Failed(Learning.Reason.NoEvidence)

        var sawHit = false
        for (pinCount in listOf(false, true)) {
            for (match in candidates) {
                // 第一轮都不行，第二轮把片数钉死再试：这一集的广告就是这么多片，别的分片数对不上
                val pinned = if (pinCount) match.copy(countMin = count, countMax = count) else match
                val hits = HlsAdAnalyzer.simulate(playlist, template.copy(match = pinned))
                if (hits.size == 1 && hits[0].firstIndex == a && hits[0].lastIndex == b) {
                    val name = template.name.ifBlank { autoName(playlist, a, b, pinned) }
                    return Learning.Learned(withCap(template.copy(match = pinned, name = name), markedSec), hits)
                }
                if (hits.isNotEmpty()) sawHit = true
            }
        }
        return Learning.Failed(if (sawHit) Learning.Reason.TooBroad else Learning.Reason.NoEvidence)
    }

    /** 标的这一段比规则默认的一集上限还长：上限放宽到它的 1.5 倍，不然这条规则一次都生效不了。 */
    private fun withCap(rule: HlsAdRule, markedSec: Double): HlsAdRule {
        val cap = rule.maxTotalSec ?: Limits().ruleMaxSec
        return if (markedSec * 1.5 > cap) rule.copy(maxTotalSec = ceil(markedSec * 1.5)) else rule
    }

    /** 规则的名字：「片头广告 15 秒（其它服务器）」。 */
    fun autoName(playlist: HlsPlaylist, firstIndex: Int, lastIndex: Int, match: HlsAdMatch): String {
        val position = when (HlsAdMatch.positionOf(firstIndex, lastIndex, playlist.segments.size)) {
            HlsAdMatch.POSITION_HEAD -> "片头"
            HlsAdMatch.POSITION_TAIL -> "片尾"
            else -> "片中"
        }
        val total = playlist.segments.subList(firstIndex, lastIndex + 1).sumOf { it.durationSec }
        val what = when {
            match.hosts.isNotEmpty() -> match.hosts.first()
            match.crossHost == true -> "其它服务器"
            match.hasUrl -> match.urlContains.first()
            match.duration != null -> "每片 ${seconds(match.duration!!)} 秒"
            else -> "不连续标记"
        }
        return "${position}广告 ${seconds(total)} 秒（$what）"
    }

    /** 一类特征的一个可选写法。[volatile] = 1 表示每一集都可能变（换一条广告片时长、文件名就不一样了）。 */
    private class Option(val match: HlsAdMatch, val signals: Int, val weight: Int, val volatile: Int = 0)

    /** 这一段能用的特征，按「主机证据、特征稳、证据多」排好。 */
    private fun candidates(playlist: HlsPlaylist, a: Int, b: Int): List<HlsAdMatch> {
        val segments = playlist.segments.subList(a, b + 1)
        val host = segments.first().host
        val cross = host != null && host != playlist.mainHost
        val bounded = segments.first().startsDiscontinuity && (b == playlist.segments.lastIndex || playlist.segments[b + 1].startsDiscontinuity)
        val position = HlsAdMatch.positionOf(a, b, playlist.segments.size)
        val min = segments.minOf { it.durationSec }
        val max = segments.maxOf { it.durationSec }
        val uniform = min > 0 && max - min <= UNIFORM_SEC
        val tight = min > 0 && max - min <= TIGHT_SEC
        val url = urlEvidence(segments, playlist.segments.filter { it.index < a || it.index > b })

        val hostOptions = ArrayList<Option>()
        if (cross) {
            // 「分片在别的服务器上」是这类广告里最稳的特征：正片换服务器、广告换时长都不影响。写死主机排在它后面。
            // 和正片同一个主机算不上证据：正片中间也可能有不连续标记，那样会把正片也当成广告。
            hostOptions += Option(HlsAdMatch(crossHost = true), 1, 4)
            hostOptions += Option(HlsAdMatch(hosts = listOf(host)), 1, 3)
        }
        hostOptions += Option(HlsAdMatch(), 0, 0)
        val durationOptions = ArrayList<Option>()
        if (uniform) durationOptions += Option(HlsAdMatch(duration = segments.first().durationSec), 1, 3, volatile = 1)
        if (tight) durationOptions += Option(HlsAdMatch(durationMin = min, durationMax = max), 1, 2, volatile = 1)
        durationOptions += Option(HlsAdMatch(), 0, 0)
        val urlOptions = ArrayList<Option>()
        url?.let { urlOptions += Option(HlsAdMatch(urlContains = listOf(it)), 1, 4, volatile = 1) }
        urlOptions += Option(HlsAdMatch(), 0, 0)
        val discOptions = ArrayList<Option>()
        if (bounded) discOptions += Option(HlsAdMatch(discontinuity = true), 1, 2)
        discOptions += Option(HlsAdMatch(), 0, 0)
        val positionOptions = ArrayList<Option>()
        if (position != HlsAdMatch.POSITION_ANY) positionOptions += Option(HlsAdMatch(position = position), 1, 1)
        positionOptions += Option(HlsAdMatch(), 0, 0)

        val out = ArrayList<Option>()
        for (h in hostOptions) for (d in durationOptions) for (u in urlOptions) for (c in discOptions) for (p in positionOptions) {
            // 光有「不连续标记 + 位置」不算证据：正片开头也是「片头 + 后面有不连续标记」
            if (h.signals + d.signals + u.signals == 0) continue
            val signals = h.signals + d.signals + u.signals + c.signals + p.signals
            if (signals < HlsAdRule.MIN_SIGNALS) continue
            out += Option(
                HlsAdMatch(
                    position = p.match.position, crossHost = h.match.crossHost, hosts = h.match.hosts,
                    urlContains = u.match.urlContains, duration = d.match.duration, durationMin = d.match.durationMin, durationMax = d.match.durationMax,
                    discontinuity = c.match.discontinuity,
                ),
                signals, h.weight + d.weight + u.weight + c.weight + p.weight, h.volatile + d.volatile + u.volatile,
            )
        }
        return out.sortedWith(
            compareByDescending<Option> { it.match.hasHost }
                .thenBy { it.volatile }
                .thenByDescending { it.signals }
                .thenByDescending { it.weight },
        ).map { it.match }
    }

    /**
     * 广告地址里有、正片地址里没有的字样：先看目录（`/ad/`），再看文件名开头的几个字母。
     * 找不到就返回 null——地址和正片长得一样，这条路走不通。
     */
    private fun urlEvidence(ad: List<HlsSegment>, content: List<HlsSegment>): String? {
        fun String.hit(part: String) = contains(part, ignoreCase = true)
        // 目录的最后一段最能说明问题（`/video/ad/` 取 `ad`）；正片的地址里只要出现过就不算特征
        val path = ad.first().directory.substringAfter("://", "").substringAfter('/', "")
        val components = path.split('/').filter { it.length >= 2 }
        for (i in components.indices.reversed()) {
            val tag = "/${components[i]}/"
            if (tag.length >= 4 && content.none { it.url.hit(tag) }) return tag
        }
        // 同一个目录下换了文件名开头（`ad_001.ts` 对 `seg_001.ts`）；只有一片时文件名本身不算特征
        if (ad.size < 2) return null
        val prefix = commonPrefix(ad.map { it.uri.substringBefore('?').substringAfterLast('/') }).trimEnd { it.isDigit() }
        if (prefix.length >= 3 && content.none { it.url.hit(prefix) }) return prefix
        return null
    }

    private fun commonPrefix(items: List<String>): String {
        val first = items.first()
        var limit = first.length
        for (i in 1 until items.size) {
            val s = items[i]
            limit = minOf(limit, s.length)
            var j = 0
            while (j < limit && s[j] == first[j]) j++
            limit = j
        }
        return first.substring(0, limit)
    }
}
