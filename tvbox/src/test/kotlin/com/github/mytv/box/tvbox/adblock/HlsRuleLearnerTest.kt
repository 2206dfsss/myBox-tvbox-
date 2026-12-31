package com.github.mytv.box.tvbox.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsRuleLearnerTest {

    private val template = HlsAdRule("new", scope = HlsAdScope(hosts = listOf("lz-cdn2.com", "cdnlz.com")), siteName = "量子")

    private fun learn(text: String, startSec: Double, endSec: Double): Learning {
        val playlist = HlsPlaylistParser.parse(text, PlaylistBuilder.URL)!!
        return HlsRuleLearner.learn(playlist, startSec, endSec, template)
    }

    private fun learned(text: String, startSec: Double, endSec: Double): Learning.Learned = learn(text, startSec, endSec) as Learning.Learned

    @Test
    fun crossHostAdIsLearnedFromTheHostNotTheDurations() {
        // 片头广告在 0–12.87 秒
        val result = learned(PlaylistBuilder.withHeadAd(), 2.0, 5.0)
        val rule = result.rule
        assertEquals("new", rule.id)
        assertEquals(template.scope, rule.scope)
        assertEquals("量子", rule.siteName)
        assertTrue(rule.match.crossHost == true)
        assertNull(rule.match.discontinuity)
        assertEquals(HlsAdMatch.POSITION_HEAD, rule.match.position)
        // 时长、地址每一集都可能变：有主机这个特征就不用它们
        assertNull(rule.match.duration)
        assertTrue(rule.match.urlContains.isEmpty())
        assertTrue(rule.match.hosts.isEmpty())
        assertEquals(HlsAdRule.MIN_SIGNALS, rule.minimumSignals)
        assertEquals(listOf(0..1), result.hits.map { it.firstIndex..it.lastIndex })
        assertEquals("片头广告 12.87 秒（其它服务器）", rule.name)
        // 广告前面也带标记的写法：把「两侧有不连续标记」也带上，别的集少一个标记照样认
        val marked = learned(PlaylistBuilder.withHeadAd(marked = true), 2.0, 5.0)
        assertTrue(marked.rule.match.crossHost == true)
        assertTrue(marked.rule.match.discontinuity == true)
        assertEquals(HlsAdMatch.POSITION_HEAD, marked.rule.match.position)
        // 片尾
        val tail = learned(PlaylistBuilder.withTailAd(), 290.0, 317.0)
        assertEquals(HlsAdMatch.POSITION_TAIL, tail.rule.match.position)
        assertTrue(tail.rule.match.crossHost == true)
        assertTrue(tail.rule.match.discontinuity == true)
        assertEquals(listOf(30..31), tail.hits.map { it.firstIndex..it.lastIndex })
        assertEquals("片尾广告 30 秒（其它服务器）", tail.rule.name)
    }

    @Test
    fun sameHostAdFallsBackToDurationOrAddress() {
        // 和正片同一台服务器、同一个目录、每片 6.67 秒：只能靠时长 + 不连续标记
        val ff = learned(PlaylistBuilder.withMidAd(adCount = 3, adDuration = 6.666667, directory = PlaylistBuilder.CONTENT), 200.0, 205.0)
        assertNull(ff.rule.match.crossHost)
        assertTrue(ff.rule.match.hosts.isEmpty())
        assertEquals(6.666667, ff.rule.match.duration!!, 1e-9)
        assertTrue(ff.rule.match.discontinuity == true)
        assertEquals(HlsAdMatch.POSITION_MIDDLE, ff.rule.match.position)
        assertEquals(listOf(20..22), ff.hits.map { it.firstIndex..it.lastIndex })
        assertEquals("片中广告 20 秒（每片 6.67 秒）", ff.rule.name)
        // 同一台服务器、换了个目录：地址比时长稳
        val dir = learned(PlaylistBuilder.withMidAd(adCount = 3, directory = "https://v.cdnlz.com/ad/"), 200.0, 205.0)
        assertEquals(listOf("/ad/"), dir.rule.match.urlContains)
        assertNull(dir.rule.match.duration)
        assertTrue(dir.rule.match.crossHost == null)
        assertNull(dir.rule.maxTotalSec)
        assertEquals("片中广告 15 秒（/ad/）", dir.rule.name)
        // 同一个目录、换了文件名开头
        val named = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(20).group(3, 9.6, PlaylistBuilder.CONTENT, discontinuous = true) { "adv_$it.ts" }
            .group(20, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val byName = learned(named, 200.0, 205.0)
        assertEquals(listOf("adv_"), byName.rule.match.urlContains)
        assertTrue(byName.rule.match.discontinuity == true)
    }

    @Test
    fun aRuleThatWouldHitSomethingElseIsRefused() {
        // 两段一模一样的广告，用户只标了第一段：能归纳出的规则都会连第二段一起圈进去
        val twice = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(20).group(3, 5.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true).group(3, 5.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        assertEquals(Learning.Failed(Learning.Reason.TooBroad), learn(twice, 200.0, 205.0))
        // 位置不同就能分开：片头那段是 head（0–15 秒），另一段是 middle（111–126 秒）
        val headAndMid = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(3, 5.0, PlaylistBuilder.AD)
            .group(10, discontinuous = true).group(3, 5.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val first = learned(headAndMid, 5.0, 6.0)
        assertEquals(listOf(0..2), first.hits.map { it.firstIndex..it.lastIndex })
        assertTrue(first.rule.match.crossHost == true)
        assertNull(first.rule.match.discontinuity)
        val second = learned(headAndMid, 115.0, 120.0)
        assertEquals(listOf(13..15), second.hits.map { it.firstIndex..it.lastIndex })
        assertTrue(second.rule.match.discontinuity == true)
        assertEquals(HlsAdMatch.POSITION_MIDDLE, second.rule.match.position)
        // 两段广告主机、位置都一样，只有片数不同：把片数钉死能分开（第一段 96–106 秒，第二段 202–217 秒）
        val uneven = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(10).group(2, 5.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true).group(3, 5.0, PlaylistBuilder.AD, discontinuous = true)
            .group(10, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val pinned = learned(uneven, 98.0, 100.0)
        assertEquals(listOf(10..11), pinned.hits.map { it.firstIndex..it.lastIndex })
        assertEquals(2, pinned.rule.match.countMin)
        assertEquals(2, pinned.rule.match.countMax)
        val other = learned(uneven, 205.0, 206.0)
        assertEquals(listOf(22..24), other.hits.map { it.firstIndex..it.lastIndex })
        assertEquals(3, other.rule.match.countMin)
        assertEquals(3, other.rule.match.countMax)
    }

    @Test
    fun contentThatLooksLikeEveryOtherSegmentIsNotALearnableAd() {
        // 正片是连着的一整段：从里面标一处，等于把正片整段都标上了
        assertEquals(Learning.Failed(Learning.Reason.TooLong), learn(PlaylistBuilder.plain(), 30.0, 40.0))
        assertEquals(Learning.Failed(Learning.Reason.TooLong), learn(PlaylistBuilder.withHeadAd(), 25.0, 50.0))
        // 正片分两段压、中间有一处不连续标记，每片时长又参差不齐：光凭「片尾 + 有标记」不算证据
        val twoParts = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(12, 5.2).group(1, 9.9, discontinuous = true).group(1, 3.1).group(1, 7.4).group(1, 2.2)
            .raw("#EXT-X-ENDLIST").build()
        assertEquals(Learning.Failed(Learning.Reason.NoEvidence), learn(twoParts, 70.0, 80.0))
        assertEquals(Learning.Failed(Learning.Reason.TooLong), learn(twoParts, 10.0, 20.0))
    }

    @Test
    fun marksOutsideTheListAreRejected() {
        assertEquals(Learning.Failed(Learning.Reason.Outside), learn(PlaylistBuilder.withHeadAd(), 5000.0, 5010.0))
        assertEquals(Learning.Failed(Learning.Reason.Outside), learn(PlaylistBuilder.withHeadAd(), -5.0, 10.0))
        // 播放器报的总时长比列表长一点点：结尾之后几秒仍然算标在最后一片上
        assertEquals(listOf(30..31), learned(PlaylistBuilder.withTailAd(), 316.0, 320.0).hits.map { it.firstIndex..it.lastIndex })
        // 倒着标也一样学
        assertEquals(listOf(0..1), learned(PlaylistBuilder.withHeadAd(), 5.0, 2.0).hits.map { it.firstIndex..it.lastIndex })
        // 只标了一个点也算
        assertEquals(listOf(0..1), learned(PlaylistBuilder.withHeadAd(), 3.0, 3.0).hits.map { it.firstIndex..it.lastIndex })
        // 模板上写了名字就用模板的
        val playlist = HlsPlaylistParser.parse(PlaylistBuilder.withHeadAd(), PlaylistBuilder.URL)!!
        assertEquals("自定义", (HlsRuleLearner.learn(playlist, 2.0, 5.0, template.copy(name = "自定义")) as Learning.Learned).rule.name)
    }

    @Test
    fun edgesOnlyBrushedByAMarkAreTrimmed() {
        // 片中广告在 192–207 秒（序号 20–22）。手按总有点误差：两头只擦到一点点的分片不算
        val playlist = HlsPlaylistParser.parse(PlaylistBuilder.withMidAd(), PlaylistBuilder.URL)!!
        fun range(startSec: Double, endSec: Double) = HlsRuleLearner.markedRange(playlist, startSec, endSec)?.let { it.firstIndex..it.lastIndex }
        // 广告开始前 1 秒就按了「开始」
        assertEquals(20..22, range(191.0, 207.0))
        // 广告结束 1.4 秒后才按「结束」
        assertEquals(20..22, range(192.0, 208.4))
        // 整片都标进去了
        assertEquals(20..22, range(193.0, 206.0))
        // 擦到得多的（1.5 秒以上）算进去
        assertEquals(19..22, range(190.4, 207.0))
        assertEquals(20..23, range(192.0, 209.0))
        // 标的 5 秒跨过广告的开始：两头各擦掉一点，正好是第一片广告
        assertEquals(20..20, range(191.0, 196.0))
        // 时间取这几片在列表里的起止
        assertEquals(96_000L until 105_600L, HlsRuleLearner.markedRange(playlist, 100.0, 105.0)!!.rangeMs)
        assertNull(HlsRuleLearner.markedRange(playlist, 5000.0, 5010.0))
        // 按早了、按晚了，归纳出来的规则一样
        assertEquals(learned(PlaylistBuilder.withMidAd(), 193.0, 206.0).rule, learned(PlaylistBuilder.withMidAd(), 191.0, 208.4).rule)
    }

    @Test
    fun aLongMarkRaisesTheRulesOwnCap() {
        // 片尾 12 片 15 秒 = 180 秒的广告：默认一集最多去 90 秒，这条规则不上调上限就一次都生效不了
        val longTail = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(120).group(12, 15.0, PlaylistBuilder.AD, discontinuous = true).raw("#EXT-X-ENDLIST").build()
        val result = learned(longTail, 1160.0, 1170.0)
        assertEquals(270.0, result.rule.maxTotalSec!!, 0.0)
        assertEquals(listOf(120..131), result.hits.map { it.firstIndex..it.lastIndex })
        // 不超默认上限的不动
        assertNull(learned(PlaylistBuilder.withTailAd(), 290.0, 317.0).rule.maxTotalSec)
    }
}
