package com.github.mytv.box.tvbox.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsAdAnalyzerTest {

    /** 片头、在别的服务器上（开头直接是广告的那种写法）。 */
    private val head = HlsAdRule("head", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, crossHost = true))

    /** 片头、在别的服务器上、两侧都有不连续标记。 */
    private val markedHead = HlsAdRule("marked", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, crossHost = true, discontinuity = true))

    /** 片头 2 片 15 秒（序号 0–1）、正片 40 片、片尾 2 片 30 秒（序号 42–43），广告都在别的服务器上。 */
    private val headAndTail = PlaylistBuilder()
        .header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
        .group(2, 15.0, PlaylistBuilder.AD)
        .group(40, discontinuous = true)
        .group(2, 30.0, PlaylistBuilder.AD, discontinuous = true)
        .raw("#EXT-X-ENDLIST").build()

    private fun analyze(
        text: String,
        vararg rules: HlsAdRule,
        legacy: List<String> = emptyList(),
        target: AdTarget = AdTarget(PlaylistBuilder.URL),
        limits: Limits = Limits(),
    ) = HlsAdAnalyzer.analyze(text, PlaylistBuilder.URL, AdRules(rules.toList(), legacy), target, limits)

    private fun AdReport.spans() = blocks.map { it.firstIndex..it.lastIndex }

    private fun List<AdBlock>.spans() = map { it.firstIndex..it.lastIndex }

    @Test
    fun crossHostHeadAdIsFound() {
        val report = analyze(PlaylistBuilder.withHeadAd(), head)
        assertNull(report.skip)
        assertEquals(1, report.blocks.size)
        val ad = report.blocks[0]
        assertEquals(0, ad.firstIndex)
        assertEquals(1, ad.lastIndex)
        assertEquals(2 * 6.433333, ad.durationSec, 1e-9)
        assertEquals(setOf("head"), ad.ruleIds)
        assertEquals(0L until 12_867L, ad.rangeMs)
        assertEquals(2, report.removedCount)
        assertEquals(12.866666, report.removedSec, 1e-6)
        assertFalse(report.hasLegacy)
        // 广告前面也带一个不连续标记的写法：要两侧都有标记的规则只认它
        assertEquals(listOf(0..1), analyze(PlaylistBuilder.withHeadAd(marked = true), markedHead).spans())
        assertEquals(listOf(0..1), analyze(PlaylistBuilder.withHeadAd(marked = true), head).spans())
        assertTrue(analyze(PlaylistBuilder.withHeadAd(), markedHead).isEmpty)
        // 三处广告各成一段
        val three = PlaylistBuilder()
            .header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(2, 15.0, PlaylistBuilder.AD)
            .group(10, discontinuous = true)
            .group(1, 30.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true)
            .group(1, 15.0, PlaylistBuilder.AD, discontinuous = true)
            .raw("#EXT-X-ENDLIST").build()
        val r = analyze(three, HlsAdRule("all", match = HlsAdMatch(crossHost = true), minimumSignals = 1))
        assertEquals(listOf(0..1, 12..12, 23..23), r.spans())
        assertEquals(75.0, r.removedSec, 1e-9)
        assertEquals(listOf(0L until 30_000L, 126_000L until 156_000L, 252_000L until 267_000L), r.rangesMs)
        // 不同规则标到相邻的分片：并成一段，两个规则号都记着
        val adjacent = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(2, 6.0, PlaylistBuilder.AD)
            .group(3, discontinuous = true)
            .group(30, directory = "https://b.cdnlz.com/video/", discontinuous = true)
            .raw("#EXT-X-ENDLIST").build()
        val neighbour = HlsAdRule("n", match = HlsAdMatch(position = HlsAdMatch.POSITION_MIDDLE, duration = 9.6, discontinuity = true))
        val merged = analyze(adjacent, head, neighbour)
        assertNull(merged.skip)
        assertEquals(listOf(0..4), merged.spans())
        assertEquals(setOf("head", "n"), merged.blocks[0].ruleIds)
    }

    @Test
    fun everyConditionMustHoldAndEvidenceMustBeIndependent() {
        val text = PlaylistBuilder.withHeadAd()
        // 只有一类证据：不生效（时长一样的正片有的是）
        assertTrue(analyze(text, HlsAdRule("dur", match = HlsAdMatch(duration = 6.433333))).isEmpty)
        assertTrue(analyze(text, HlsAdRule("pos", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD))).isEmpty)
        assertTrue(analyze(text, HlsAdRule("disc", match = HlsAdMatch(discontinuity = true))).isEmpty)
        assertTrue(analyze(text, HlsAdRule("url", match = HlsAdMatch(urlContains = listOf("/ad/")))).isEmpty)
        // 条件里有一条不成立：不生效
        assertTrue(analyze(text, head.copy(match = head.match.copy(position = HlsAdMatch.POSITION_MIDDLE))).isEmpty)
        assertTrue(analyze(text, head.copy(match = head.match.copy(duration = 5.0))).isEmpty)
        assertTrue(analyze(text, head.copy(match = head.match.copy(urlContains = listOf("/video/")))).isEmpty)
        assertTrue(analyze(text, head.copy(enabled = false)).isEmpty)
        // 证据够两类就生效，写法可以各种组合
        assertEquals(listOf(0..1), analyze(text, HlsAdRule("hosts", match = HlsAdMatch(hosts = listOf("lz-cdn.net"), position = HlsAdMatch.POSITION_HEAD))).spans())
        assertTrue(analyze(text, HlsAdRule("wrongHost", match = HlsAdMatch(hosts = listOf("cdnlz.com", "vip.lz-cdn2.com"), position = HlsAdMatch.POSITION_HEAD))).isEmpty)
        assertEquals(listOf(0..1), analyze(text, HlsAdRule("url", match = HlsAdMatch(urlContains = listOf("/ad/"), position = HlsAdMatch.POSITION_HEAD))).spans())
        assertEquals(listOf(0..1), analyze(text, HlsAdRule("size", match = HlsAdMatch(duration = 6.43, tolerance = 0.01, countMin = 2, countMax = 2))).spans())
        assertEquals(listOf(0..1), analyze(text, HlsAdRule("range", match = HlsAdMatch(durationMin = 6.4, durationMax = 6.5, totalMax = 13.0, crossHost = true))).spans())
        assertEquals(listOf(0..1), analyze(text, HlsAdRule("open", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, crossHost = true, discontinuity = false))).spans())
        assertTrue(analyze(text, HlsAdRule("tooNarrow", match = HlsAdMatch(duration = 6.43, tolerance = 0.01, countMin = 3))).isEmpty)
        // 自己要求三类证据、却只写了两类的规则不生效
        assertTrue(analyze(text, HlsAdRule("strict", match = HlsAdMatch(crossHost = true, position = HlsAdMatch.POSITION_HEAD), minimumSignals = 3)).isEmpty)
        // 同一台服务器上的广告：靠时长 + 不连续标记（非凡那类资源站）
        val same = PlaylistBuilder.withMidAd(adCount = 3, adDuration = 5.0, directory = PlaylistBuilder.CONTENT)
        assertEquals(listOf(20..22), analyze(same, HlsAdRule("ff", match = HlsAdMatch(duration = 5.0, discontinuity = true))).spans())
        // 同一台服务器、另一个目录：靠地址 + 位置
        val other = PlaylistBuilder.withMidAd(adCount = 3, directory = "https://v.cdnlz.com/ad/")
        assertEquals(listOf(20..22), analyze(other, HlsAdRule("dir", match = HlsAdMatch(urlContains = listOf("/AD/"), position = HlsAdMatch.POSITION_MIDDLE))).spans())
        // 片尾
        assertEquals(listOf(30..31), analyze(PlaylistBuilder.withTailAd(), HlsAdRule("t", match = HlsAdMatch(crossHost = true, position = HlsAdMatch.POSITION_TAIL))).spans())
        // 没有广告的片子：规则不生效，也不是「没有规则」
        val clean = analyze(PlaylistBuilder.plain(), head)
        assertNull(clean.skip)
        assertTrue(clean.isEmpty)
    }

    @Test
    fun scopeLimitsWhereARuleApplies() {
        val text = PlaylistBuilder.withHeadAd()
        // 列表自己的主机、正片的主机、广告的主机，哪个写进范围都算
        for (host in listOf("lz-cdn2.com", "vip.lz-cdn2.com", "cdnlz.com", "ad.lz-cdn.net")) {
            assertNull(analyze(text, head.copy(scope = HlsAdScope(hosts = listOf(host)))).skip)
        }
        assertEquals(AdSkip.NoRules, analyze(text, head.copy(scope = HlsAdScope(hosts = listOf("unrelated.com")))).skip)
        assertEquals(AdSkip.NoRules, analyze(text, head.copy(scope = HlsAdScope(sites = listOf("other"))), target = AdTarget(PlaylistBuilder.URL, siteKey = "x")).skip)
        assertEquals(AdSkip.NoRules, analyze(text, head.copy(scope = HlsAdScope(sites = listOf("x")))).skip)
        assertNull(analyze(text, head.copy(scope = HlsAdScope(sites = listOf("x"))), target = AdTarget(PlaylistBuilder.URL, siteKey = "x")).skip)
        assertNull(analyze(text, head).skip)
        // 站点对不上、主机对得上：也生效
        assertNull(
            analyze(text, head.copy(scope = HlsAdScope(hosts = listOf("cdnlz.com"), sites = listOf("y"))), target = AdTarget(PlaylistBuilder.URL, siteKey = "x")).skip,
        )
    }

    @Test
    fun tooMuchIsBetterThanWrong() {
        // 正片自己在两台服务器上：规则把另一半也当成广告，占到 50% → 宁可不删
        val twoHosts = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(20, 2.0).group(20, 2.0, directory = "https://b.cdnlz.com/video/").raw("#EXT-X-ENDLIST").build()
        val r = analyze(twoHosts, HlsAdRule("mid", match = HlsAdMatch(crossHost = true), minimumSignals = 1))
        assertEquals(AdSkip.OverLimit, r.skip)
        assertTrue(r.blocks.isEmpty())
        // 按片数算超了也一样：20 片里删 8 片
        val many = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(6).group(8, 9.6, PlaylistBuilder.AD).group(6, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertEquals(AdSkip.OverLimit, analyze(many, HlsAdRule("a", match = HlsAdMatch(crossHost = true), minimumSignals = 1)).skip)
        // 比例不高、但加起来超过了总时长上限：两条规则各自没超，合起来超了
        val longAds = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(60).group(5, 30.0, PlaylistBuilder.AD, discontinuous = true)
            .group(60, discontinuous = true).group(7, 20.0, PlaylistBuilder.AD, discontinuous = true)
            .group(60, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val first = HlsAdRule("a", match = HlsAdMatch(crossHost = true, discontinuity = true, duration = 30.0), maxTotalSec = 200.0)
        val second = HlsAdRule("b", match = HlsAdMatch(crossHost = true, discontinuity = true, duration = 20.0), maxTotalSec = 200.0)
        assertEquals(AdSkip.OverLimit, analyze(longAds, first, second).skip)
        assertNull(analyze(longAds, first).skip)
        assertNull(analyze(longAds, second).skip)
        // 一条规则自己默认最多 90 秒：去掉 100 秒的规则不生效，放宽上限之后生效
        val hundred = HlsAdRule("long", match = HlsAdMatch(crossHost = true, discontinuity = true, duration = 10.0))
        val text = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(100).group(10, 10.0, PlaylistBuilder.AD, discontinuous = true)
            .group(100, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertTrue(analyze(text, hundred).isEmpty)
        assertEquals(listOf(100..109), analyze(text, hundred.copy(maxTotalSec = 150.0)).spans())
    }

    @Test
    fun oneGreedyRuleDoesNotDragTheOthers() {
        val everything = HlsAdRule("all", match = HlsAdMatch(crossHost = true), minimumSignals = 1, maxTotalSec = 40.0)
        val onlyHead = HlsAdRule("head", match = HlsAdMatch(crossHost = true, position = HlsAdMatch.POSITION_HEAD), maxTotalSec = 40.0)
        val r = analyze(headAndTail, everything, onlyHead)
        assertNull(r.skip)
        // 「全都删」那条一共 90 秒，超了它自己的 40 秒上限，整条不生效；片头那条照常
        assertEquals(listOf(0..1), r.spans())
        assertEquals(setOf("head"), r.blocks[0].ruleIds)
        // 上限放宽之后两条都生效
        val both = analyze(headAndTail, everything.copy(maxTotalSec = 100.0), onlyHead.copy(maxTotalSec = 100.0))
        assertEquals(listOf(0..1, 42..43), both.spans())
        assertEquals(setOf("all", "head"), both.blocks[0].ruleIds)
        assertEquals(setOf("all"), both.blocks[1].ruleIds)
    }

    @Test
    fun legacyRegexesFromPublicConfigs() {
        // 量子：不连续 → 6.433333 的片 → 下一个不连续
        val lz = analyze(PlaylistBuilder.withHeadAd(marked = true), legacy = listOf(PlaylistBuilder.LZ_HEAD_AD))
        assertEquals(listOf(0..1), lz.spans())
        assertTrue(lz.hasLegacy)
        assertEquals(setOf(AdReport.LEGACY_RULE_ID), lz.blocks[0].ruleIds)
        assertNull(lz.skip)
        // 片中同一种写法
        assertEquals(listOf(20..22), analyze(PlaylistBuilder.withMidAd(adDuration = 6.433333), legacy = listOf(PlaylistBuilder.LZ_HEAD_AD)).spans())
        // 开头直接是广告的那种：只认时长到下一个不连续
        assertEquals(listOf(0..1), analyze(PlaylistBuilder.withHeadAd(), legacy = listOf(PlaylistBuilder.LZ_AD)).spans())
        // 地址里有特征字样的片（`1o…ts`、`adjump…ts`）
        val named = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(4)
            .group(2, 5.0, PlaylistBuilder.CONTENT, discontinuous = true) { "1oad${it}.ts" }
            .group(4, discontinuous = true)
            .group(1, 6.0, PlaylistBuilder.CONTENT, discontinuous = true) { "adjump.ts" }
            .group(4, discontinuous = true)
            .raw("#EXT-X-ENDLIST").build()
        val byName = analyze(named, legacy = listOf("#EXTINF.*?\\s+.*?1o.*?\\.ts\\s+", "#EXTINF.*?\\s+.*?adjump.*?\\.ts"))
        assertEquals(listOf(4..5, 10..10), byName.spans())
        // 配置正则和自己的规则一起过同一道阈值：配置正则删得太多，规则也跟着不删
        val both = analyze(headAndTail, onlyHeadRule(), legacy = listOf("#EXTINF[\\s\\S]*?#EXT-X-ENDLIST"))
        assertEquals(AdSkip.OverLimit, both.skip)
        // 各自都没超：合在一起
        val mixed = analyze(headAndTail, onlyHeadRule(), legacy = listOf("#EXTINF:30\\.0,[\\s\\S]*?#EXT-X-ENDLIST"))
        assertEquals(listOf(0..1, 42..43), mixed.spans())
        assertEquals(setOf("head"), mixed.blocks[0].ruleIds)
        assertEquals(setOf(AdReport.LEGACY_RULE_ID), mixed.blocks[1].ruleIds)
        // 没有广告的片子什么都不动
        assertTrue(analyze(PlaylistBuilder.plain(), legacy = listOf(PlaylistBuilder.LZ_HEAD_AD)).isEmpty)
        // CRLF 写法在规范化后的文本上照样能匹配（`\r*` 匹配零个）
        assertTrue(analyze(PlaylistBuilder.withHeadAd(marked = true).replace("\n", "\r\n"), legacy = listOf(PlaylistBuilder.LZ_HEAD_AD)).hasLegacy)
    }

    private fun onlyHeadRule() = HlsAdRule("head", match = HlsAdMatch(crossHost = true, position = HlsAdMatch.POSITION_HEAD), minimumSignals = 1)

    @Test
    fun legacyNumbersFollowM3() {
        val text = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(12).group(2, 18.0, PlaylistBuilder.CONTENT, discontinuous = true)
            .group(12, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertEquals(listOf(12..13), analyze(text, legacy = listOf("18.0")).spans())
        assertEquals(listOf(12..13), analyze(text, legacy = listOf("18")).spans())
        assertEquals(listOf(12..13), analyze(text, legacy = listOf("-18.0")).spans())
        // 两片加起来 36 秒也算
        assertEquals(listOf(12..13), analyze(text, legacy = listOf("36.0")).spans())
        assertTrue(analyze(text, legacy = listOf("36.1")).isEmpty)
        // 带减号是看最后一片：两片时长不一样时只认后面那片
        val uneven = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(12).group(1, 18.0, PlaylistBuilder.CONTENT, discontinuous = true).group(1, 12.0, PlaylistBuilder.CONTENT)
            .group(12, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertEquals(listOf(12..13), analyze(uneven, legacy = listOf("-12.0")).spans())
        assertTrue(analyze(uneven, legacy = listOf("-18.0")).isEmpty)
        // 整份列表只有一段、偏偏对得上：全删等于没删
        assertTrue(analyze(PlaylistBuilder.plain(12), legacy = listOf("9.6")).isEmpty)
        assertEquals(AdSkip.OverLimit, analyze(PlaylistBuilder.plain(12), legacy = listOf("9.6")).skip)
        // 坏掉的正则、太长的正则都不认，也不抛异常
        assertTrue(analyze(text, legacy = listOf("([", "a".repeat(600), "")).isEmpty)
    }

    @Test
    fun legacyRegexCannotHangThePlayer() {
        // 灾难性回溯：超过时限就放弃它的结果，不等它跑完
        val slow = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(3)
            .group(1, 5.0, "https://v.cdnlz.com/" + "a".repeat(28) + "c/", discontinuous = true) { "x.ts" }
            .group(3, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val began = System.nanoTime()
        val r = analyze(slow, legacy = listOf("(a+)+b"), limits = Limits(regexTimeoutMs = 60))
        val elapsedMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("花了 $elapsedMs ms", elapsedMs < 2_000)
        assertTrue(r.isEmpty)
        // 超时的是配置正则，结构化规则照常生效
        assertEquals(listOf(0..1), analyze(PlaylistBuilder.withHeadAd(), head, legacy = listOf("(a+)+b"), limits = Limits(regexTimeoutMs = 60)).spans())
    }

    @Test
    fun whatIsLeftAlone() {
        assertEquals(AdSkip.NotPlaylist, analyze("<html>", head).skip)
        assertEquals(AdSkip.Master, analyze("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8\n", head).skip)
        assertEquals(AdSkip.Live, analyze("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.6,\na.ts\n", head).skip)
        assertEquals(AdSkip.Unsupported, analyze(PlaylistBuilder.withHeadAd().replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXT-X-BYTERANGE:100@0\n"), head).skip)
        assertEquals(AdSkip.NoRules, analyze(PlaylistBuilder.withHeadAd()).skip)
        assertEquals(AdSkip.TooLarge, analyze(PlaylistBuilder.withHeadAd() + "#COMMENT\n".repeat(HlsPlaylistParser.MAX_LINES), head).skip)
        // 太短的广告段不值得跳
        val tiny = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(10).group(1, 0.2, PlaylistBuilder.AD, discontinuous = true).group(10, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertTrue(analyze(tiny, HlsAdRule("t", match = HlsAdMatch(crossHost = true, discontinuity = true))).isEmpty)
    }

    @Test
    fun simulationShowsWhatARuleWouldHit() {
        val playlist = HlsPlaylistParser.parse(PlaylistBuilder.withHeadAd(), PlaylistBuilder.URL)!!
        assertEquals(listOf(0..1), HlsAdAnalyzer.simulate(playlist, head).spans())
        // 仿真不看作用范围、不看开关；条件和证据门槛照样要过
        assertEquals(listOf(0..1), HlsAdAnalyzer.simulate(playlist, head.copy(scope = HlsAdScope(sites = listOf("elsewhere")), enabled = false)).spans())
        assertTrue(HlsAdAnalyzer.simulate(playlist, HlsAdRule("x", match = HlsAdMatch(duration = 9.6))).isEmpty())
        assertEquals(listOf(2..41), HlsAdAnalyzer.simulate(playlist, HlsAdRule("x", match = HlsAdMatch(crossHost = false, duration = 9.6))).spans())
        // 仿真不看上限和比例：原样报出来，由调用方决定
        assertEquals(listOf(2..41), HlsAdAnalyzer.simulate(playlist, HlsAdRule("x", match = HlsAdMatch(crossHost = false, duration = 9.6), maxTotalSec = 10.0)).spans())
    }
}
