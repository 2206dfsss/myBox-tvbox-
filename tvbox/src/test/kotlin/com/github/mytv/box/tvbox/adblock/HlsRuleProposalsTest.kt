package com.github.mytv.box.tvbox.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsRuleProposalsTest {

    private val playlist = HlsPlaylistParser.parse(PlaylistBuilder.withHeadAd(), PlaylistBuilder.URL)!!
    private val scope = HlsAdScope(hosts = listOf("lz-cdn2.com"))

    private fun parse(reply: String) = HlsRuleProposals.parse(reply, playlist) { index, name ->
        HlsAdRule("ai-$index", name = name.ifBlank { "AI 规则 ${index + 1}" }, origin = HlsAdRule.ORIGIN_AI, scope = scope, siteName = "量子")
    }

    @Test
    fun repliesInFencesOrWithChatterAreUnderstood() {
        val reply = """
            看了两遍列表，片头有一段在别的服务器上：
            ```json
            {"rules":[
              {"name":"片头跨服务器广告","position":"head","crossHost":true,"note":"主机和正片不同"},
              {"name":"写了不成立的条件","position":"head","crossHost":true,"discontinuity":true},
              {"name":"只写了位置","position":"head"}
            ]}
            ```
            后两条证据太少或者圈不到东西，建议不要用。
        """.trimIndent()
        val proposals = parse(reply)
        assertEquals(1, proposals.size)
        val rule = proposals[0].rule
        assertEquals("ai-0", rule.id)
        assertEquals("片头跨服务器广告", rule.name)
        assertEquals(HlsAdRule.ORIGIN_AI, rule.origin)
        assertEquals(scope, rule.scope)
        assertTrue(rule.match.crossHost == true)
        assertNull(rule.match.discontinuity)
        assertEquals(HlsAdMatch.POSITION_HEAD, rule.match.position)
        assertEquals(HlsAdRule.MIN_SIGNALS, rule.minimumSignals)
        assertEquals(listOf(0..1), proposals[0].blocks.map { it.firstIndex..it.lastIndex })
        // 名字没写时由调用方兜底；布尔值带引号也认
        val bare = parse("```json\n{\"rules\":[{\"position\":\"head\",\"crossHost\":\"true\"}]}\n```")
        assertEquals("AI 规则 1", bare.single().rule.name)
        assertTrue(HlsRuleProposals.looksValid(reply))
        assertFalse(HlsRuleProposals.looksValid("我看不懂这份列表"))
        assertFalse(HlsRuleProposals.looksValid("{\"candidates\":[]}"))
        assertTrue(parse("模型拒绝了").isEmpty())
    }

    @Test
    fun weakOrOverreachingRulesAreDropped() {
        val reply = """
            {"rules":[
              {"name":"没写任何特征"},
              {"name":"主机是编的","hosts":["evil.example.com"],"discontinuity":true},
              {"name":"整份列表","durationMin":0,"durationMax":100,"countMin":1},
              {"name":"证据刚好够","crossHost":true,"duration":6.43,"tolerance":0.02}
            ]}
        """.trimIndent()
        assertEquals(listOf("证据刚好够"), parse(reply).map { it.rule.name })
        // 什么都没圈到的规则也丢掉
        assertTrue(parse("""{"rules":[{"name":"圈不到","crossHost":true,"position":"tail"}]}""").isEmpty())
    }

    @Test
    fun fieldsAreCleanedUpBeforeUse() {
        // 主机只认这一集里真出现过的；地址收掉首尾空白；容差超出范围的丢掉；下限比上限大的丢掉上限
        val raw = RawRule(
            position = "HEAD", hosts = listOf("AD.LZ-CDN.NET", "good.example"), urlContains = listOf(" /AD/ ", "ad.lz-cdn.net/a"),
            duration = 6.433333, tolerance = 99.0, durationMin = 50.0, durationMax = 1.0, countMin = -5, countMax = 1_000_000, totalMin = 12.5,
        )
        val match = HlsRuleProposals.sanitize(raw, playlist)!!
        assertEquals(HlsAdMatch.POSITION_HEAD, match.position)
        assertEquals(listOf("ad.lz-cdn.net"), match.hosts)
        assertEquals(listOf("/AD/", "ad.lz-cdn.net/a"), match.urlContains)
        assertEquals(6.433333, match.duration!!, 1e-9)
        assertNull(match.tolerance)
        assertEquals(50.0, match.durationMin!!, 0.0)
        assertNull(match.durationMax)
        assertNull(match.countMin)
        assertEquals(10_000, match.countMax)
        assertEquals(12.5, match.totalMin!!, 0.0)
        // 乱写的数值：认不出的丢掉，不让一条规则因为它们什么都圈不到
        val junk = HlsRuleProposals.sanitize(
            RawRule(
                position = "side", duration = Double.NaN, durationMin = 0.0, durationMax = 6000.0, totalMin = -3.0, countMin = 0,
                urlContains = listOf("", "a b", "x".repeat(100), "/ad/", "/AD/"), hosts = listOf("evil.example.com", "a b"),
            ),
            playlist,
        )!!
        assertEquals(HlsAdMatch.POSITION_ANY, junk.position)
        assertNull(junk.duration)
        assertNull(junk.durationMin)
        assertNull(junk.durationMax)
        assertNull(junk.totalMin)
        assertNull(junk.countMin)
        // 去重区分大小写：模型把同一个目录写了两种大小写，就都留着
        assertEquals(listOf("/ad/", "/AD/"), junk.urlContains)
        assertTrue(junk.hosts.isEmpty())
        // 一类证据都没写的：不要
        assertNull(HlsRuleProposals.sanitize(RawRule(name = "没写任何特征"), playlist))
        assertNull(HlsRuleProposals.sanitize(RawRule(hosts = listOf("evil.example.com")), playlist))
        // 走一遍完整的回答：大小写、带引号的数字都不影响，照样圈出片头广告
        val reply = """
            {"rules":[{"name":"  量子片头  ","position":"HEAD","hosts":["AD.LZ-CDN.NET"],"duration":6.433333,"tolerance":99,"totalMin":"12.5"}]}
        """.trimIndent()
        val proposal = parse(reply).single()
        assertEquals("量子片头", proposal.rule.name)
        assertEquals(listOf(0..1), proposal.blocks.map { it.firstIndex..it.lastIndex })
        // 每集最多去掉多久由调用方的模板给；超了就不要这条
        val capped = HlsRuleProposals.parse("""{"rules":[{"crossHost":true,"position":"head"}]}""", playlist) { index, _ ->
            HlsAdRule("ai-$index", origin = HlsAdRule.ORIGIN_AI, maxTotalSec = 10.0)
        }
        assertTrue(capped.isEmpty())
    }

    @Test
    fun evidenceIsASummaryWithoutAddressesOrTokens() {
        val withTokens = PlaylistBuilder.withHeadAd().replace(".ts\n", ".ts?token=SECRET&sign=abc\n")
        val json = HlsEvidence.json(HlsPlaylistParser.parse(withTokens, PlaylistBuilder.URL + "?token=ME")!!)
        for (secret in listOf("SECRET", "sign=abc", "token=ME", "seg00002", "?")) assertFalse(secret, json.contains(secret))
        assertTrue(json.contains("\"playlistHost\":\"vip.lz-cdn2.com\""))
        assertTrue(json.contains("\"host\":\"ad.lz-cdn.net\""))
        assertTrue(json.contains("\"segmentCount\":42"))
        assertTrue(json.contains("\"durationSec\":396.9"))
        assertTrue(json.contains("\"discontinuityBefore\":true"))
        assertTrue(json.contains("\"path\":\"/ad/seg#.ts\""))
        assertTrue(json.contains("\"blockCount\":2"))
        assertFalse(json.contains("\"truncated\":true"))
        // 段数太多时只列前几段，并说明截断了
        val many = PlaylistBuilder().header("#EXTM3U", "#EXT-X-PLAYLIST-TYPE:VOD")
        repeat(10) { many.group(1, directory = "https://v.cdnlz.com/p$it/") }
        val truncated = HlsEvidence.json(HlsPlaylistParser.parse(many.raw("#EXT-X-ENDLIST").build(), PlaylistBuilder.URL)!!, maxBlocks = 3)
        assertTrue(truncated.contains("\"truncated\":true"))
        assertTrue(truncated.contains("\"blockCount\":10"))
        assertEquals(3, Regex("\"first\":").findAll(truncated).count())
    }

    @Test
    fun rulesRoundTripThroughJson() {
        val rules = listOf(
            HlsAdRule("r1", "片头广告", origin = HlsAdRule.ORIGIN_AI, createdAt = 1700000000000, siteName = "量子", scope = scope,
                match = HlsAdMatch(position = "head", crossHost = true, discontinuity = true), maxTotalSec = 120.0),
            HlsAdRule("r2", "片中", enabled = false, match = HlsAdMatch(duration = 6.433333, hosts = listOf("a.b.com"), urlContains = listOf("/ad/"))),
            HlsAdRule("r3", match = HlsAdMatch(durationMin = 1.5, durationMax = 3.0, countMin = 2, totalMax = 9.0)),
        )
        val text = HlsAdRules.encode(rules)
        assertFalse(text.contains("null"))
        assertEquals(rules, HlsAdRules.decode(text))
        assertEquals(rules, HlsAdRules.decode("{\"rules\":$text}"))
        // 没有 id 的那一条跳过；多出来的字段不影响
        val mixed = "[" + text.substring(1, text.length - 1) + ",{\"id\":\"\"},{\"id\":\"x9\",\"name\":\"ok\",\"future\":1}]"
        assertEquals(rules + HlsAdRule("x9", "ok"), HlsAdRules.decode(mixed))
        assertTrue(HlsAdRules.decode("not json").isEmpty())
        assertTrue(HlsAdRules.decode("[{\"name\":\"没有号\"}]").isEmpty())
        assertTrue(HlsAdRules.decode("{\"rules\":5}").isEmpty())
        assertTrue(HlsAdRules.decode("[]").isEmpty())
    }

    @Test
    fun matchDescriptionAndScopeHelpers() {
        assertEquals("片头，分片在别的服务器上，两侧有不连续标记", HlsAdMatch(position = "head", crossHost = true, discontinuity = true).describe())
        assertEquals("片尾，每片 15 秒", HlsAdMatch(position = "tail", duration = 15.0).describe())
        assertEquals("每片约 6.43 秒", HlsAdMatch(duration = 6.433333).describe())
        assertEquals("每片 5–6.5 秒，地址含 /ad/ 1o", HlsAdMatch(durationMin = 5.0, durationMax = 6.5, urlContains = listOf("/ad/", "1o")).describe())
        assertEquals("2 片，共 30 秒", HlsAdMatch(countMin = 2, countMax = 2, totalMin = 30.0, totalMax = 30.0).describe())
        assertEquals("片中，分片在 a.b.com / c.d，至少 3 片", HlsAdMatch(position = "middle", hosts = listOf("a.b.com", "c.d"), countMin = 3).describe())
        assertEquals("不限", HlsAdMatch().describe())
        assertEquals(4, HlsAdMatch(position = "head", crossHost = true, duration = 15.0, urlContains = listOf("a")).signalCount)
        assertEquals(1, HlsAdMatch(discontinuity = false, crossHost = false, position = "any").signalCount)
        assertEquals(0, HlsAdMatch(countMin = 0, countMax = 0, position = "any").signalCount)
        assertEquals("片尾，每片 0.5–6.5 秒，总长至少 12.5 秒", HlsAdMatch(position = "tail", durationMin = 0.5, durationMax = 6.5, totalMin = 12.5).describe())
        assertEquals("lz-cdn2.com", registrable("vip.lz-cdn2.com"))
        assertEquals("b.co.jp", registrable("a.b.co.jp"))
        assertEquals("example.com", registrable("example.com"))
        assertEquals("192.168.1.5", registrable("192.168.1.5"))
        assertEquals("localhost", registrable("localhost"))
        assertNull(registrable(null))
        assertTrue(hostMatches("lz-cdn.net", "ad.lz-cdn.net"))
        assertTrue(hostMatches("AD.lz-cdn.net.", "ad.lz-cdn.net"))
        assertFalse(hostMatches("lz-cdn.net", "xlz-cdn.net"))
        assertFalse(hostMatches("", "a.b"))
        assertFalse(hostMatches("b", null))
        assertTrue(HlsAdScope().isAll)
        assertFalse(HlsAdScope(sites = listOf("x")).isAll)
        val block = AdBlock(1.5, 4.5, 2, 3, setOf("a"))
        assertEquals(2, block.segmentCount)
        assertEquals(3.0, block.durationSec, 0.0)
        assertEquals(1500L until 4500L, block.rangeMs)
    }
}
