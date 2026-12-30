package com.github.mytv.box.tvbox.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsPlaylistTest {

    private fun parse(text: String, url: String = PlaylistBuilder.URL) = HlsPlaylistParser.parse(text, url)!!

    @Test
    fun segmentsCarryTheirTagsTimesAndHosts() {
        val p = parse(PlaylistBuilder.withHeadAd(content = 5))
        assertTrue(p.isMedia)
        assertTrue(p.isVod)
        assertFalse(p.isMaster)
        assertEquals(7, p.segments.size)
        assertEquals(listOf("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:10", "#EXT-X-MEDIA-SEQUENCE:0", "#EXT-X-PLAYLIST-TYPE:VOD"), p.header)
        assertEquals(listOf("#EXT-X-ENDLIST"), p.trailer)
        // 序号 0 是广告的第一片：开头直接是广告，前面没有不连续标记
        val ad = p.segments[0]
        assertFalse(ad.startsDiscontinuity)
        assertEquals(listOf("#EXTINF:6.433333,"), ad.leading)
        assertEquals("https://ad.lz-cdn.net/ad/seg00000.ts", ad.url)
        assertEquals(6.433333, ad.durationSec, 1e-9)
        assertEquals(0.0, ad.startSec, 1e-9)
        assertEquals("ad.lz-cdn.net", ad.host)
        // 序号 2 是正片的第一片：不连续标记和 EXTINF 都算它这一组的
        val content = p.segments[2]
        assertTrue(content.startsDiscontinuity)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXTINF:9.6,"), content.leading)
        assertEquals(2 * 6.433333, content.startSec, 1e-6)
        assertFalse(p.segments[3].startsDiscontinuity)
        assertEquals("v.cdnlz.com", p.mainHost)
        assertEquals(setOf("vip.lz-cdn2.com", "v.cdnlz.com", "ad.lz-cdn.net"), p.hosts)
        assertEquals(5 * 9.6, p.hostSeconds["v.cdnlz.com"]!!, 1e-9)
        assertEquals(2 * 6.433333 + 5 * 9.6, p.totalSec, 1e-9)
        // 一段文字里夹着哪些分片的地址行（配置正则靠它换算成分片）
        val span = Regex(PlaylistBuilder.LZ_AD).find(p.text)!!
        assertEquals(listOf(0, 1), p.segmentsIn(span.range.first, span.range.last + 1))
        val fifth = p.text.indexOf("https://v.cdnlz.com/video/seg00004.ts")
        assertEquals(listOf(0, 1, 2, 3, 4), p.segmentsIn(0, fifth + 1))
        assertTrue(p.segmentsIn(fifth + 1, p.text.length).none { it < 5 })
    }

    @Test
    fun crlfBomBlankLinesAndSpacesAreNormalized() {
        val text = "\uFEFF  #EXTM3U  \r\n\r\n#EXT-X-TARGETDURATION:10\r\n#EXTINF:9.6,  \r\n  seg0.ts  \r\n\r\n#EXTINF:9.6,\r\nseg1.ts\r\n#EXT-X-ENDLIST\r\n"
        val p = parse(text, "https://example.com/a/b/index.m3u8")
        assertEquals(listOf("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXTINF:9.6,", "seg0.ts", "#EXTINF:9.6,", "seg1.ts", "#EXT-X-ENDLIST"), p.lines)
        assertEquals(2, p.segments.size)
        assertEquals("https://example.com/a/b/seg0.ts", p.segments[0].url)
        assertEquals(9.6, p.segments[1].startSec, 1e-9)
        assertEquals("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.6,\nseg0.ts\n#EXTINF:9.6,\nseg1.ts\n#EXT-X-ENDLIST\n", p.text)
    }

    @Test
    fun relativeAndAbsoluteUrisAreResolved() {
        val p = parse("#EXTM3U\n#EXTINF:4,\n../h720/seg0.ts\n#EXTINF:4,\nhttps://other.cdn/x/seg1.ts\n#EXTINF:4,\n//cdn.example/y/seg2.ts\n#EXT-X-ENDLIST\n", "https://example.com/a/b/index.m3u8?token=1")
        assertEquals("https://example.com/a/h720/seg0.ts", p.segments[0].url)
        assertEquals("https://other.cdn/x/seg1.ts", p.segments[1].url)
        assertEquals("https://cdn.example/y/seg2.ts", p.segments[2].url)
        assertEquals("example.com", p.host)
        assertEquals("/a/h#/seg#.ts", p.segments[0].pathPattern)
        assertEquals("/x/seg#.ts", p.segments[1].pathPattern)
        assertEquals("/y/seg#.ts", p.segments[2].pathPattern)
        assertEquals("https://other.cdn/x", p.segments[1].directory)
    }

    @Test
    fun nonPlaylistsAndMasters() {
        assertNull(HlsPlaylistParser.parse("<html>#EXTM3U</html>"))
        assertNull(HlsPlaylistParser.parse(""))
        assertNull(HlsPlaylistParser.parse("GIF89a" + "x".repeat(300)))
        val master = parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080\nh1080/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nh720/index.m3u8\n")
        assertTrue(master.isMaster)
        assertFalse(master.isMedia)
        assertFalse(master.isVod)
        // 主列表里的地址是各个码率的子列表，不算分片
        assertEquals(2, master.header.size)
        assertTrue(master.segments.isEmpty())
        assertEquals(5, master.lines.size)
        // 开头有空行的也算
        assertNotNull(HlsPlaylistParser.parse("\n\n#EXTM3U\n#EXTINF:1,\na.ts\n"))
    }

    @Test
    fun liveAndLowLatencyListsAreNotVod() {
        val live = parse("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:5\n#EXTINF:9.6,\na.ts\n#EXTINF:9.6,\nb.ts\n")
        assertTrue(live.isMedia)
        assertFalse(live.isVod)
        assertNull(live.unsupported)
        for (tag in listOf("#EXT-X-BYTERANGE:100000@0", "#EXT-X-PART:DURATION=0.5,URI=\"p1.m4s\"", "#EXT-X-SKIP:SERVER-URI=\"x\"", "#EXT-X-GAP", "#EXT-X-I-FRAMES-ONLY")) {
            val p = parse("#EXTM3U\n$tag\n#EXTINF:9.6,\na.ts\n#EXT-X-ENDLIST\n")
            assertEquals(tag.substringBefore(':'), p.unsupported)
            assertFalse(p.isVod)
        }
        // 只声明、没有真分片的标签不影响改写
        val declared = parse("#EXTM3U\n#EXT-X-PART-INF:PART-TARGET=0.5\n#EXTINF:9.6,\na.ts\n#EXT-X-ENDLIST\n")
        assertNull(declared.unsupported)
        assertTrue(declared.isVod)
        // ENDLIST 可以带属性写法少见，但前缀一致就认
        assertTrue(parse("#EXTM3U\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST\n").hasEndList)
    }

    @Test
    fun headerEndsWhereTheFirstGroupStarts() {
        // 第一片前面就有不连续标记 / EXTINF：从它开始是第一组
        val a = parse("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXT-X-DISCONTINUITY\n#EXTINF:5,\nad.ts\n#EXTINF:5,\nb.ts\n#EXT-X-ENDLIST\n")
        assertEquals(listOf("#EXTM3U", "#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\""), a.header)
        assertEquals(listOf("#EXT-X-DISCONTINUITY", "#EXTINF:5,"), a.segments[0].leading)
        assertTrue(a.segments[0].declaresKey.not())
        // 密钥、初始化段跟在列表头里；后面每组自己声明的才算这一组的
        val b = parse(
            "#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n1.m4s\n#EXT-X-KEY:METHOD=AES-128,URI=\"k2.key\",IV=0x1\n#EXTINF:4,\n2.m4s\n" +
                "#EXT-X-MAP:URI=\"init2.mp4\"\n#EXTINF:4,\n3.m4s\n#EXT-X-ENDLIST\n",
        )
        assertEquals(listOf("#EXTM3U", "#EXT-X-VERSION:6", "#EXT-X-MAP:URI=\"init.mp4\""), b.header)
        assertTrue(b.segments[1].declaresKey)
        assertFalse(b.segments[1].declaresMap)
        assertTrue(b.segments[2].declaresMap)
        assertTrue(b.segments[0].declaresMap.not())
    }

    @Test
    fun lookupByTime() {
        val p = parse(PlaylistBuilder.withMidAd(adCount = 2, adDuration = 5.0))
        assertEquals(0, p.segmentAt(0.0)!!.index)
        assertEquals(0, p.segmentAt(9.5)!!.index)
        assertEquals(1, p.segmentAt(9.6)!!.index)
        assertEquals(19, p.segmentAt(19 * 9.6 + 1.0)!!.index)
        // 广告两片各 5 秒：192–202 秒
        assertEquals(20, p.segmentAt(192.0)!!.index)
        assertEquals(21, p.segmentAt(197.0)!!.index)
        assertEquals(22, p.segmentAt(202.0)!!.index)
        assertEquals(41, p.segmentAt(p.totalSec - 0.1)!!.index)
        assertNull(p.segmentAt(-1.0))
        // 结尾之后算最后一片（播放器报的总时长常常比列表长一点）
        assertEquals(41, p.segmentAt(p.totalSec + 5)!!.index)
        assertEquals(19..21, p.segmentRange(190.0, 198.0))
        assertEquals(19..21, p.segmentRange(198.0, 190.0))
        assertNull(p.segmentRange(-1.0, 10.0))
    }

    @Test
    fun tooManyLinesAreRefused() {
        val text = "#EXTM3U\n" + (1..9_999).joinToString("\n") { "#EXTINF:1,\ns$it.ts" } + "\n#EXTINF:1,\ns10000.ts\n#EXT-X-ENDLIST\n"
        assertNull(HlsPlaylistParser.parse(text))
        val fits = "#EXTM3U\n" + (1..9_999).joinToString("\n") { "#EXTINF:1,\ns$it.ts" } + "\n#EXT-X-ENDLIST\n"
        assertEquals(HlsPlaylistParser.MAX_LINES, HlsPlaylistParser.parse(fits)!!.lines.size)
    }

    @Test
    fun oddButLegalPlaylists() {
        // EXTINF 带标题、没有 EXTINF 的 I 帧列表、只认得一半的标签
        val a = parse("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:6.666667,\n/ad/1.ts\n#EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00Z\n#EXT-X-BITRATE:1200\n#EXTINF:6.666667,ad\n2.ts\n#EXTINF:1.0e1,\n3.ts\n#EXT-X-ENDLIST\n")
        assertEquals(6.666667, a.segments[0].durationSec, 1e-9)
        assertEquals(listOf("#EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00Z", "#EXT-X-BITRATE:1200", "#EXTINF:6.666667,ad"), a.segments[1].leading)
        assertEquals(10.0, a.segments[2].durationSec, 1e-9)
        assertEquals("/ad/#.ts", a.segments[0].pathPattern)
        val iframe = parse("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-I-FRAMES-ONLY\n#EXTINF:10,\n#EXT-X-BYTERANGE:1000@0\nseg.ts\n")
        assertEquals(1, iframe.segments.size)
        assertEquals(0.0, parse("#EXTM3U\n#EXTINF:abc,\nx.ts\n").segments[0].durationSec, 0.0)
    }

    @Test
    fun blocksSplitOnDiscontinuityHostAndDirectory() {
        val text = "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
            "#EXTINF:4,\nhttps://a.com/p1/s0.ts\n#EXTINF:4,\nhttps://a.com/p1/s1.ts\n" +
            "#EXTINF:4,\nhttps://a.com/p2/s0.ts\n" +
            "#EXTINF:4,\nhttps://b.com/p2/s0.ts\n" +
            "#EXT-X-DISCONTINUITY\n#EXTINF:4,\nhttps://b.com/p2/s1.ts\n#EXT-X-ENDLIST\n"
        val p = parse(text)
        val blocks = p.blocks()
        assertEquals(listOf(0..1, 2..2, 3..3, 4..4), blocks.map { it.first..it.last })
        assertEquals(listOf("head", "middle", "middle", "tail"), blocks.map { it.position(p) })
        // 换目录、换主机都没有标记；只有最后一段两侧的标记是齐全的
        assertEquals(listOf(false, false, true, true), blocks.map { it.endsDiscontinuity(p) })
        assertEquals(listOf(false, false, false, true), blocks.map { it.startsDiscontinuity })
        assertEquals(listOf("a.com", "a.com", "b.com", "b.com"), blocks.map { it.host })
        assertEquals(8.0, blocks[0].totalSec, 1e-9)
        assertEquals(HlsAdMatch.POSITION_ANY, HlsAdMatch.positionOf(0, 4, 5))
        assertTrue(parse("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\na.m3u8\n").blocks().isEmpty())
    }
}
