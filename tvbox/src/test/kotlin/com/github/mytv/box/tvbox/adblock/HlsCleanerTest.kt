package com.github.mytv.box.tvbox.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsCleanerTest {

    private fun playlist(text: String) = HlsPlaylistParser.parse(text, PlaylistBuilder.URL)!!

    private fun cleaned(text: String, vararg marked: Int): HlsPlaylist? =
        HlsCleaner.remove(playlist(text), marked.toList())?.let { HlsPlaylistParser.parse(it.text, PlaylistBuilder.URL) }

    @Test
    fun midRollLeavesExactlyOneMarkerAtTheSeam() {
        val source = playlist(PlaylistBuilder.withMidAd())
        val result = HlsCleaner.remove(source, 20..22)!!
        val out = HlsPlaylistParser.parse(result.text, PlaylistBuilder.URL)!!
        assertEquals(3, result.removedCount)
        assertEquals(15.0, result.removedSec, 1e-9)
        assertTrue(out.isVod)
        assertEquals(40, out.segments.size)
        assertEquals(384.0, out.totalSec, 1e-9)
        // 广告两边各有一个不连续标记，都长在被删的分片上；接缝处补回一个
        assertEquals(1, out.lines.count { it == "#EXT-X-DISCONTINUITY" })
        assertEquals("https://v.cdnlz.com/video/seg00019.ts", out.segments[19].url)
        assertEquals("https://v.cdnlz.com/video/seg00023.ts", out.segments[20].url)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXTINF:9.6,"), out.segments[20].leading)
        assertFalse(out.segments[19].startsDiscontinuity)
        assertEquals(listOf("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXT-X-PLAYLIST-TYPE:VOD"), out.header)
        assertEquals(listOf("#EXT-X-ENDLIST"), out.trailer)
        // 片头的广告删掉之后开头干净：正片自己前面那个标记也不留（最前面一片之前没有可断的上下文）
        val headSource = playlist(PlaylistBuilder.withHeadAd())
        val headResult = HlsCleaner.remove(headSource, 0..1)!!
        assertEquals(2, headResult.removedCount)
        assertEquals(12.866666, headResult.removedSec, 1e-6)
        val head = HlsPlaylistParser.parse(headResult.text, PlaylistBuilder.URL)!!
        assertTrue(head.isVod)
        assertEquals(40, head.segments.size)
        assertFalse(head.lines.contains("#EXT-X-DISCONTINUITY"))
        assertEquals("https://v.cdnlz.com/video/seg00002.ts", head.segments[0].url)
        assertEquals(listOf("#EXTINF:9.6,"), head.segments[0].leading)
        assertEquals(0.0, head.segments[0].startSec, 1e-9)
        assertEquals(384.0, head.totalSec, 1e-9)
        // 广告前面也带标记的写法：那个标记跟广告一起走
        val marked = cleaned(PlaylistBuilder.withHeadAd(marked = true), 0, 1)!!
        assertFalse(marked.lines.contains("#EXT-X-DISCONTINUITY"))
        assertEquals(
            // 片头删掉两片：MEDIA-SEQUENCE 加上 2，后面分片的序号（按序号算的解密向量）不变
            listOf("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:10", "#EXT-X-MEDIA-SEQUENCE:2", "#EXT-X-PLAYLIST-TYPE:VOD", "#EXTINF:9.6,"),
            marked.lines.take(6),
        )
        val tail = cleaned(PlaylistBuilder.withTailAd(), 30, 31)!!
        assertEquals(30, tail.segments.size)
        assertFalse(tail.lines.contains("#EXT-X-DISCONTINUITY"))
        assertTrue(tail.text.endsWith("seg00029.ts\n#EXT-X-ENDLIST\n"))
    }

    @Test
    fun keysAndMapsAreNotLost() {
        val base = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXTINF:4,\nc0.ts\n#EXTINF:4,\nc1.ts\n" +
            "#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:5,\nad.ts\n"
        // 删掉的那组声明了新密钥，下一段自己没重新声明：补回当前生效的那一行
        val carried = cleaned(base + "#EXT-X-DISCONTINUITY\n#EXTINF:4,\nc2.ts\n#EXT-X-ENDLIST\n", 2)!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=NONE", "#EXTINF:4,"), carried.segments[2].leading)
        // 下一段自己声明了：用它自己的，不补；但序号挪了一位，没写的 IV 要写成明码
        val own = cleaned(base + "#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXTINF:4,\nc2.ts\n#EXT-X-ENDLIST\n", 2)!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\",IV=0x${"0".repeat(31)}3", "#EXTINF:4,"), own.segments[2].leading)
        // 被删的那组没声明密钥：不补别的密钥；但它前面删过片，序号挪了位，沿用的密钥没写 IV 时要把这一片的 IV 写成明码
        val untouched = cleaned("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXTINF:4,\nc0.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:5,\nad.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4,\nc2.ts\n#EXT-X-ENDLIST\n", 1)!!
        assertEquals(listOf("#EXTM3U", "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\""), untouched.header)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\",IV=0x00000000000000000000000000000002", "#EXTINF:4,"), untouched.segments[1].leading)
        // 初始化段同理
        val map = cleaned(
            "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n" +
                "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXTINF:4,\nad1.m4s\n#EXTINF:4,\nad2.m4s\n" +
                "#EXT-X-DISCONTINUITY\n#EXTINF:4,\n2.m4s\n#EXT-X-ENDLIST\n",
            1, 2,
        )!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-MAP:URI=\"ad-init.mp4\"", "#EXTINF:4,"), map.segments[1].leading)
        // 密钥、初始化段、不连续标记在同一次接缝上补回：先标记，再密钥，再初始化段
        val both = cleaned(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n" +
                "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:4,\nad.m4s\n" +
                "#EXTINF:4,\n2.m4s\n#EXT-X-ENDLIST\n",
            1,
        )!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=NONE", "#EXT-X-MAP:URI=\"ad-init.mp4\"", "#EXTINF:4,"), both.segments[1].leading)
        // 片头的广告换了密钥：删掉之后正片成了第一片，生效的那一行照样要补在它前面
        val headKey = cleaned(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXTINF:5,\nad1.ts\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:5,\nad2.ts\n" +
                "#EXT-X-DISCONTINUITY\n#EXTINF:4,\nc.ts\n#EXT-X-ENDLIST\n",
            0, 1,
        )!!
        // 补回来的那一行排在列表头末尾，对播放器是一回事；片头删了两片，MEDIA-SEQUENCE 跟着加 2
        assertEquals(listOf("#EXTM3U", "#EXT-X-MEDIA-SEQUENCE:2", "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"", "#EXT-X-KEY:METHOD=NONE"), headKey.header)
        assertEquals(listOf("#EXTINF:4,"), headKey.segments[0].leading)
        // 片头的广告换成别的初始化段和密钥、正片自己一个都没有：密钥和初始化段补在正片前面，但最前面不补标记
        val first = cleaned(
            "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:4,\nad.m4s\n" +
                "#EXTINF:4,\n2.m4s\n#EXT-X-ENDLIST\n",
            0,
        )!!
        assertEquals(listOf("#EXTM3U", "#EXT-X-MEDIA-SEQUENCE:1", "#EXT-X-MAP:URI=\"init.mp4\"", "#EXT-X-KEY:METHOD=NONE", "#EXT-X-MAP:URI=\"ad-init.mp4\""), first.header)
        assertEquals(listOf("#EXTINF:4,"), first.segments[0].leading)
    }

    @Test
    fun encryptedListsKeepTheirKeysWorking() {
        val base = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n"
        val key = "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\""
        val iv = { n: Int -> "IV=0x" + "0".repeat(32 - n.toString().length) + n }
        // 片头广告删掉：MEDIA-SEQUENCE 加上删掉的片数，后面分片的序号（也就是按序号算的 IV）不变
        val headText = "#EXTINF:5,\nad1.ts\n#EXTINF:5,\nad2.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:9.6,\nc1.ts\n#EXTINF:9.6,\nc2.ts\n#EXT-X-ENDLIST\n"
        val head = cleaned(base + headText, 0, 1)!!
        assertEquals(listOf("#EXTM3U", "#EXT-X-MEDIA-SEQUENCE:7", "#EXT-X-PLAYLIST-TYPE:VOD", key), head.header)
        assertEquals(listOf("#EXTINF:9.6,"), head.segments[0].leading)
        assertEquals(listOf("#EXTINF:9.6,"), head.segments[1].leading)
        // 没写 MEDIA-SEQUENCE 的从 0 起算，补一行
        val noSeq = cleaned(base.replace("#EXT-X-MEDIA-SEQUENCE:5\n", "") + headText, 0, 1)!!
        assertEquals(listOf("#EXTM3U", "#EXT-X-MEDIA-SEQUENCE:2"), noSeq.header.take(2))
        assertEquals(listOf("#EXTINF:9.6,"), noSeq.segments[0].leading)
        // 片中删掉：后面的片序号挪了位，没写 IV 的密钥要给后面的每一片写上明码；前面的片和列表头不动
        val midText = "#EXTINF:4,\nc0.ts\n#EXTINF:4,\nc1.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:5,\nad.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4,\nc2.ts\n#EXTINF:4,\nc3.ts\n#EXT-X-ENDLIST\n"
        val mid = cleaned(base + midText, 2)!!
        assertEquals(listOf("#EXTINF:4,"), mid.segments[0].leading)
        assertEquals(listOf("#EXTINF:4,"), mid.segments[1].leading)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "$key,${iv(8)}", "#EXTINF:4,"), mid.segments[2].leading)
        assertEquals(listOf("$key,${iv(9)}", "#EXTINF:4,"), mid.segments[3].leading)
        assertEquals(base.trim('\n'), mid.lines.take(4).joinToString("\n"))
        assertEquals(4, mid.segments.size)
        // 密钥自己写了 IV：和序号无关，原样
        val explicit = cleaned(base.replace("k.key\"", "k.key\",IV=0x1") + midText, 2)!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXTINF:4,"), explicit.segments[2].leading)
        assertEquals(listOf("#EXTINF:4,"), explicit.segments[3].leading)
        // 广告换了密钥（没写 IV）：正片沿用新密钥，每一片带自己的 IV；接缝处补回不连续标记
        val rotated = cleaned(
            base + "#EXTINF:4,\nc0.ts\n#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=AES-128,URI=\"k2.key\"\n#EXTINF:5,\nad.ts\n#EXTINF:4,\nc2.ts\n#EXTINF:4,\nc3.ts\n#EXT-X-ENDLIST\n",
            1,
        )!!
        assertEquals(listOf("#EXTINF:4,"), rotated.segments[0].leading)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXT-X-KEY:METHOD=AES-128,URI=\"k2.key\",${iv(7)}", "#EXTINF:4,"), rotated.segments[1].leading)
        assertEquals(listOf("#EXT-X-KEY:METHOD=AES-128,URI=\"k2.key\",${iv(8)}", "#EXTINF:4,"), rotated.segments[2].leading)
        // 不加密的列表不会凭空多出密钥行
        assertFalse(cleaned(PlaylistBuilder.withMidAd(), 20, 21, 22)!!.text.contains("#EXT-X-KEY"))
    }

    @Test
    fun aGapInsideOneContinuousRunGetsAMarker() {
        val text = "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n" + (0..4).joinToString("") { "#EXTINF:4,\nc$it.ts\n" } + "#EXT-X-ENDLIST\n"
        val out = cleaned(text, 2)!!
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXTINF:4,"), out.segments[2].leading)
        assertEquals(listOf("c0.ts", "c1.ts", "c3.ts", "c4.ts"), out.segments.map { it.uri })
        // 删的是开头：前面没有正片，不用补
        val head = cleaned(text, 0, 1)!!
        assertFalse(head.lines.contains("#EXT-X-DISCONTINUITY"))
        assertEquals("c2.ts", head.segments[0].uri)
        // 不相邻的两处各补各的
        val two = cleaned(text, 1, 3)!!
        assertEquals(2, two.lines.count { it == "#EXT-X-DISCONTINUITY" })
    }

    @Test
    fun refusesWhatItCannotGuarantee() {
        val source = playlist(PlaylistBuilder.withMidAd())
        assertNull(HlsCleaner.remove(source, emptyList()))
        assertNull(HlsCleaner.remove(source, listOf(999)))
        assertNull(HlsCleaner.remove(source, playlist(PlaylistBuilder.withMidAd()).segments.indices.toList()))
        // 直播、带字节范围的列表不动
        assertNull(HlsCleaner.remove(playlist("#EXTM3U\n#EXTINF:4,\na.ts\n"), listOf(0)))
        assertNull(HlsCleaner.remove(playlist("#EXTM3U\n#EXT-X-BYTERANGE:10@0\n#EXTINF:4,\na.ts\n#EXT-X-ENDLIST\n"), listOf(0)))
    }

    @Test
    fun timelineMapping() {
        val plain = AdTimeline(emptyList())
        assertTrue(plain.identity)
        assertEquals(12_345L, plain.toSourceMs(12_345L))
        assertEquals(12_345L, plain.toPlayMs(12_345L))
        // 原列表 0–100 秒，删掉 10–20 秒和 60–80 秒：播放时间轴上只剩 0–70 秒
        val timeline = AdTimeline(listOf(60_000L..79_999L, 10_000L..19_999L))
        assertEquals(5_000L, timeline.toPlayMs(5_000L))
        assertEquals(10_000L, timeline.toPlayMs(15_000L))
        assertEquals(10_000L, timeline.toPlayMs(20_000L))
        assertEquals(25_000L, timeline.toPlayMs(35_000L))
        assertEquals(50_000L, timeline.toPlayMs(70_000L))
        assertEquals(70_000L, timeline.toPlayMs(100_000L))
        assertEquals(5_000L, timeline.toSourceMs(5_000L))
        assertEquals(20_000L, timeline.toSourceMs(10_000L))
        assertEquals(35_000L, timeline.toSourceMs(25_000L))
        assertEquals(80_000L, timeline.toSourceMs(50_000L))
        assertEquals(100_000L, timeline.toSourceMs(70_000L))
        // 分析结果自带换算
        val report = HlsAdAnalyzer.analyze(PlaylistBuilder.withMidAd(), PlaylistBuilder.URL, AdRules(legacy = listOf("#EXTINF:5\\.0,[\\s\\S]*?#EXT-X-DISCONTINUITY")))
        val ad = report.blocks.single()
        assertEquals(192_000L, ad.rangeMs.first)
        assertEquals(207_000L, ad.rangeMs.last + 1)
        assertEquals(192_000L, report.timeline.toPlayMs(206_999L))
        assertEquals(207_000L, report.timeline.toSourceMs(192_000L))
    }
}
