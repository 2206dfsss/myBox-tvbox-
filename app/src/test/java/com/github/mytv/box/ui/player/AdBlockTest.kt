package com.github.mytv.box.ui.player

import android.app.Application
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import com.github.mytv.box.data.AdBlockMode
import com.github.mytv.box.data.AdBlockPrefs
import com.github.mytv.box.tvbox.TvBoxConfig
import com.github.mytv.box.tvbox.SniffRule
import com.github.mytv.box.tvbox.adblock.AdReport
import com.github.mytv.box.tvbox.adblock.AdSkip
import com.github.mytv.box.tvbox.adblock.AdTarget
import com.github.mytv.box.tvbox.adblock.HlsAdMatch
import com.github.mytv.box.tvbox.adblock.HlsPlaylistParser
import com.github.mytv.box.tvbox.adblock.HlsAdRule
import com.github.mytv.box.tvbox.adblock.HlsAdScope
import com.github.mytv.box.tvbox.adblock.HlsRuleLearner
import com.github.mytv.box.tvbox.adblock.Learning
import com.github.mytv.box.tvbox.sniff.Sniffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * HLS 去广告在播放链路里的部分：一次播放的会话（不改列表 / 删分片 / 暂停 / 退回跳过）、包在数据源外面的过滤、
 * 「为什么还有广告」的说法、给模型的提示词和回答的核对。
 * 认广告、删分片本身的测试在 :tvbox 的 HlsAdAnalyzerTest / HlsCleanerTest。
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AdBlockTest {
    private val url = "https://cdn.example.com/video/index.m3u8"

    /** 片头广告：在别的服务器上。 */
    private val head = HlsAdRule("head", name = "片头广告", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, crossHost = true))

    /** 片头 2 片广告（每片 15 秒，在 ad.example.com 上），正片 40 片（每片 9.6 秒）。 */
    private fun playlist(ads: Int = 2, content: Int = 40, header: String? = null, contentUrl: String = "https://cdn.example.com/video/"): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        header?.let(::appendLine)
        repeat(ads) { appendLine("#EXTINF:15.0,"); appendLine("https://ad.example.com/ad/$it.ts") }
        if (ads > 0) appendLine("#EXT-X-DISCONTINUITY")
        repeat(content) { appendLine("#EXTINF:9.6,"); appendLine("$contentUrl$it.ts") }
        appendLine("#EXT-X-ENDLIST")
    }

    /** 片中广告：正片 10 片，广告 2 片（96–126 秒），正片 10 片。 */
    private fun midRoll(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        repeat(10) { appendLine("#EXTINF:9.6,"); appendLine("https://cdn.example.com/video/a$it.ts") }
        appendLine("#EXT-X-DISCONTINUITY")
        repeat(2) { appendLine("#EXTINF:15.0,"); appendLine("https://ad.example.com/ad/$it.ts") }
        appendLine("#EXT-X-DISCONTINUITY")
        repeat(10) { appendLine("#EXTINF:9.6,"); appendLine("https://cdn.example.com/video/b$it.ts") }
        appendLine("#EXT-X-ENDLIST")
    }

    private class Harness(rules: List<HlsAdRule> = emptyList(), mode: AdBlockMode = AdBlockMode.Skip, enabled: Boolean = true) {
        val prefs = MutableStateFlow(AdBlockPrefs(enabled = enabled, mode = mode, rules = rules))
        val engine = AdBlockEngine(AdStats.NONE, prefs, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        fun session(playlistUrl: String = "https://cdn.example.com/video/index.m3u8") =
            engine.begin(playlistUrl, Sniffer.DEFAULT, "site", "测试站")!!

        /** 给任意地址开会话：测试服务器在 127.0.0.1 上，引擎平时不管这种地址。 */
        fun local(address: String) = AdPlayback(address, AdTarget(address, "site", "测试站"), engine, emptyList())
    }

    // ---------------------------------------------------------------------------------------------
    // 会话
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `只有网络上的地址才去看列表`() {
        assertTrue(isRemoteUrl("http://a.com/v.m3u8"))
        assertTrue(isRemoteUrl("HTTPS://a.com/v.m3u8?x=1"))
        assertTrue(isRemoteUrl("http://a.com/带 空格.m3u8"))
        assertFalse(isRemoteUrl("file:///sdcard/a.m3u8"))
        assertFalse(isRemoteUrl("content://media/1"))
        assertFalse(isRemoteUrl("http://127.0.0.1:9978/download/x/index.m3u8"))
        assertFalse(isRemoteUrl("http://localhost:9978/a.m3u8"))
        assertFalse(isRemoteUrl("http://[::1]:9978/a.m3u8"))
        assertFalse(isRemoteUrl("magnet:?xt=1"))
        val h = Harness()
        assertNotNull(h.engine.session("https://a.com/v.m3u8", Sniffer.DEFAULT, null, ""))
        assertNull(h.engine.begin("http://127.0.0.1/a.m3u8", Sniffer.DEFAULT, null, ""))
        // 去广告关着：开会话也是 null
        assertNull(Harness(enabled = false).engine.begin("https://a.com/v.m3u8", Sniffer.DEFAULT, null, ""))
    }

    @Test
    fun `自动跳过不改列表，只记下认出了什么`() {
        val ad = Harness(listOf(head)).session()
        val text = playlist()
        assertSame(text, ad.process(text, url))
        val report = ad.state.value.report
        assertNotNull(report)
        assertEquals(listOf(0L until 30_000L), report!!.rangesMs)
        assertEquals(setOf("head"), report.blocks.single().ruleIds)
        assertFalse(ad.state.value.removed)
        assertTrue(ad.timeline.identity)
        assertEquals(30_000L, ad.toSourceMs(30_000L))
    }

    @Test
    fun `彻底移除删掉分片，两条时间轴会换算`() {
        val ad = Harness(listOf(head), mode = AdBlockMode.Remove).session()
        val text = playlist()
        val out = ad.process(text, url)
        assertNotSame(text, out)
        assertFalse(out.contains("ad.example.com"))
        assertEquals(40, Regex("#EXTINF:").findAll(out).count())
        // 片头的广告拿掉之后，正片自己前面那个不连续标记也不留；序号往前挪了两片，列表头补上
        assertFalse(out.contains("#EXT-X-DISCONTINUITY"))
        assertTrue(out.contains("#EXT-X-MEDIA-SEQUENCE:2"))
        assertTrue(out.contains("#EXT-X-ENDLIST"))
        assertTrue(ad.state.value.removed)
        assertFalse(ad.state.value.fellBack)
        // 广告 30 秒：播放时间轴比原视频短 30 秒，广告之后的位置都要挪；落在广告里的算广告后面那一帧
        assertEquals(0L, ad.toPlayMs(0L))
        assertEquals(0L, ad.toPlayMs(15_000L))
        assertEquals(0L, ad.toPlayMs(30_000L))
        assertEquals(9_600L, ad.toPlayMs(39_600L))
        assertEquals(30_000L, ad.toSourceMs(0L))
        assertEquals(39_600L, ad.toSourceMs(9_600L))
        // 里面什么都没有的区间不换算回来
        assertNull(ad.toPlayRange(5_000L..9_000L))
        assertEquals(0L..9_600L, ad.toPlayRange(20_000L..39_600L))
        // 同一份会话里第二遍（重开、重新取列表）结果一样
        assertEquals(out, ad.process(text, url))
    }

    @Test
    fun `列表改不了时原样交出去，这一集退回自动跳过`() {
        val ad = Harness(listOf(head), mode = AdBlockMode.Remove).session()
        val text = playlist(header = "#EXT-X-BYTERANGE:20000@0")
        assertSame(text, ad.process(text, url))
        assertTrue(ad.state.value.fellBack)
        assertFalse(ad.state.value.removed)
        assertTrue(ad.timeline.identity)
        assertEquals(AdSkip.Unsupported, ad.state.value.report!!.skip)
    }

    @Test
    fun `本次播放暂停时什么都不做，取消暂停就接着来`() {
        val ad = Harness(listOf(head), mode = AdBlockMode.Remove).session()
        ad.setPaused(true)
        val text = playlist()
        assertSame(text, ad.process(text, url))
        // 还认得出这一集有广告（面板上要显示），只是不去掉
        assertTrue(ad.state.value.report!!.blocks.isNotEmpty())
        assertFalse(ad.active)
        ad.setPaused(false)
        assertNotSame(text, ad.process(text, url))
    }

    @Test
    fun `播放中把总开关关掉，会话就什么都不做`() {
        val h = Harness(listOf(head), mode = AdBlockMode.Remove)
        val ad = h.session()
        val text = playlist()
        assertNotSame(text, ad.process(text, url))
        h.prefs.value = h.prefs.value.copy(enabled = false)
        assertFalse(ad.active)
        assertSame(text, ad.process(text, url))
    }

    @Test
    fun `没有规则时不分析，存下规则后把看过的列表重新分析`() {
        val h = Harness()
        val ad = h.session()
        assertFalse(ad.wanted)
        val text = playlist()
        assertFalse(ad.watch(text, url))
        assertNull(ad.state.value.report)
        // 播放中标记广告：列表没经过数据源时先取回来看一遍（只记下来，不分析）
        assertTrue(ad.take(text, url))
        assertNull(ad.state.value.report)

        h.prefs.value = h.prefs.value.copy(rules = listOf(head))
        assertTrue(ad.wanted)
        assertTrue(ad.reanalyze())
        assertEquals(listOf(0L until 30_000L), ad.state.value.report!!.rangesMs)
        // 刚学出来的规则关掉：这一集就不认了
        h.prefs.value = h.prefs.value.copy(rules = listOf(head.copy(enabled = false)))
        assertTrue(ad.reanalyze())
        assertTrue(ad.state.value.report!!.isEmpty)
        assertEquals(AdSkip.NoRules, ad.state.value.report!!.skip)
    }

    @Test
    fun `规则都关掉以后不再认广告；已经删掉分片的，认出的广告留到播完`() {
        val h = Harness(listOf(head))
        val ad = h.session()
        ad.process(playlist(), url)
        assertEquals(1, ad.state.value.report!!.blocks.size)
        h.prefs.value = h.prefs.value.copy(rules = listOf(head.copy(enabled = false)))
        // 列表再经过一次（起播后重新取列表）：之前认出的广告不再算数
        ad.process(playlist(), url)
        assertTrue(ad.state.value.report!!.isEmpty)
        assertEquals(AdDiagnosis.Kind.NoRules, AdDoctor.explain(ad.snapshot()).kind)

        val removed = Harness(listOf(head), mode = AdBlockMode.Remove)
        val cleaned = removed.session()
        val text = playlist()
        val out = cleaned.process(text, url)
        assertTrue(cleaned.state.value.removed)
        removed.prefs.value = removed.prefs.value.copy(rules = emptyList())
        assertFalse(cleaned.wanted)
        // 播放时间轴已经按删掉的分片变短了：这一集的换算要一直有效，重取的列表照样是删过的
        assertEquals(out, cleaned.process(text, url))
        assertEquals(30_000L, cleaned.toSourceMs(0L))
        assertTrue(cleaned.state.value.removed)
    }

    @Test
    fun `标记一段广告能归纳出规则，存回去再分析就认出来了`() {
        val h = Harness()
        val ad = h.session()
        assertTrue(ad.take(playlist(), url))
        val learned = ad.learn(1_000L, 29_000L) as Learning.Learned
        assertEquals(0..1, learned.hits.single().let { it.firstIndex..it.lastIndex })
        assertTrue(learned.rule.id.startsWith(AdRuleAi.USER_PREFIX))
        assertEquals(listOf("cdn.example.com"), learned.rule.scope.hosts)
        assertEquals("测试站", learned.rule.siteName)
        assertTrue(learned.rule.name.isNotBlank())
        h.prefs.value = h.prefs.value.copy(rules = listOf(learned.rule))
        assertTrue(ad.reanalyze())
        assertEquals(setOf(learned.rule.id), ad.state.value.report!!.blocks.single().ruleIds)
    }

    @Test
    fun `按下的位置早一点晚一点都不影响`() {
        val ad = Harness().session()
        assertTrue(ad.take(midRoll(), url))
        val playlist = ad.playlist!!
        // 广告开始前 0.8 秒就按了「开始」；广告结束 1 秒后才按「结束」：两头只擦到一点点的分片不算
        assertEquals(10..11, HlsRuleLearner.markedRange(playlist, 95.2, 127.0)!!.let { it.firstIndex..it.lastIndex })
        assertEquals(96_000L until 126_000L, HlsRuleLearner.markedRange(playlist, 95.2, 127.0)!!.rangeMs)
        assertTrue(ad.learn(95_200L, 127_000L) is Learning.Learned)
        // 整片都标进去了
        assertEquals(10..11, HlsRuleLearner.markedRange(playlist, 97.0, 124.0)!!.let { it.firstIndex..it.lastIndex })
        // 标在正片里：宁可不去，也不存一条会跳掉正片的规则
        assertTrue(ad.learn(20_000L, 50_000L) is Learning.Failed)
        // 标到列表外面
        assertEquals(Learning.Reason.Outside, (ad.learn(3_000_000L, 3_030_000L) as Learning.Failed).reason)
        // 没看过列表
        assertEquals(Learning.Reason.NoPlaylist, (Harness().session().learn(0L, 10_000L) as Learning.Failed).reason)
    }

    @Test
    fun `下载时不管播放设置选的是什么方式，都把广告分片删掉`() {
        val text = playlist()
        val ad = Harness(listOf(head), mode = AdBlockMode.Skip).session()
        val out = ad.clean(text, url)
        assertNotSame(text, out)
        assertFalse(out.contains("ad.example.com"))
        // 暂停着的会话、改不了结构的列表不删
        val paused = Harness(listOf(head)).session()
        paused.setPaused(true)
        assertSame(text, paused.clean(text, url))
        val lowLatency = playlist(header = "#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"p0.m4s\"")
        assertSame(lowLatency, Harness(listOf(head)).session().clean(lowLatency, url))
    }

    @Test
    fun `配置里的 m3u8 去广正则照常生效`() {
        val sniffer = Sniffer.from(TvBoxConfig(rules = listOf(SniffRule(hosts = listOf("cdn.example.com"), regex = listOf("#EXTINF:15\\.0,[\\s\\S]*?#EXT-X-DISCONTINUITY")))))
        val ad = Harness().engine.begin(url, sniffer, null, "")!!
        assertTrue(ad.wanted)
        val text = playlist()
        assertSame(text, ad.process(text, url))
        val report = ad.state.value.report!!
        assertEquals(listOf(0L until 30_000L), report.rangesMs)
        assertEquals(setOf(AdReport.LEGACY_RULE_ID), report.blocks.single().ruleIds)
        assertTrue(report.hasLegacy)
        // 主机对不上的配置规则不管这个地址
        assertFalse(Harness().engine.begin("https://other.example.com/index.m3u8", sniffer, null, "")!!.wanted)
    }

    // ---------------------------------------------------------------------------------------------
    // 删过广告的列表，交给 Media3 自己的列表解析器再读一遍（播放器看到的必须和原来一致）
    // ---------------------------------------------------------------------------------------------

    /** 片头、片中、片尾各 2 片广告的加密点播列表：序号从 100 起，密钥写在列表头、没写向量（按序号算）。 */
    private fun encryptedWithAds(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-TARGETDURATION:10")
        appendLine("#EXT-X-MEDIA-SEQUENCE:100")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"key.key\"")
        fun ads(from: Int) = repeat(2) { appendLine("#EXTINF:15.0,"); appendLine("https://ad.example.com/ad/${from + it}.ts") }
        fun content(from: Int, count: Int) = repeat(count) { appendLine("#EXTINF:9.6,"); appendLine("https://cdn.example.com/video/${from + it}.ts") }
        ads(0)
        appendLine("#EXT-X-DISCONTINUITY")
        content(0, 20)
        appendLine("#EXT-X-DISCONTINUITY")
        ads(2)
        appendLine("#EXT-X-DISCONTINUITY")
        content(20, 9)
        appendLine("#EXT-X-DISCONTINUITY")
        ads(4)
        appendLine("#EXT-X-ENDLIST")
    }

    /** Media3 的解析器读出来的媒体列表（和 :tvbox 里同名的 [HlsPlaylistParser] 不是一回事）。 */
    private fun media3(text: String): HlsMediaPlaylist =
        androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser().parse(Uri.parse(url), ByteArrayInputStream(text.toByteArray())) as HlsMediaPlaylist

    /** 向量在列表里有两种写法：Media3 按序号算出来的是不带前缀的十六进制，明码写的是 `0x` 加 32 位。 */
    private fun iv(segment: HlsMediaPlaylist.Segment): Long? = segment.encryptionIV?.removePrefix("0x")?.toLong(16)

    @Test
    fun `删过广告的列表 Media3 读得出来，留下的每一片和原来一模一样`() {
        val text = encryptedWithAds()
        val before = media3(text)
        assertEquals(35, before.segments.size)
        // 片头那两片在列表开头、序号 0 段：Media3 按序号算向量；片中片尾那两段广告前面有不连续标记
        assertEquals((100L until 135L).toList(), before.segments.map { iv(it) })

        // 在别的服务器上、每片 15 秒：三类广告（片头、片中、片尾）都是它
        val ad = Harness(listOf(HlsAdRule("anywhere", match = HlsAdMatch(crossHost = true, duration = 15.0))), mode = AdBlockMode.Remove).session()
        val after = media3(ad.process(text, url))
        assertTrue(ad.state.value.removed)
        assertEquals(29, after.segments.size)
        assertEquals(before.durationUs - 90_000_000L, after.durationUs)
        assertEquals(3, ad.state.value.report!!.blocks.size)
        // 片头的广告拿掉之后序号往后挪两位，后面的解密向量才对得上
        assertEquals(102L, after.mediaSequence)
        val kept = before.segments.filter { "cdn.example.com" in it.url }
        assertEquals(kept.map { it.url }, after.segments.map { it.url })
        assertEquals(kept.map { it.durationUs }, after.segments.map { it.durationUs })
        assertEquals(kept.map { it.fullSegmentEncryptionKeyUri }, after.segments.map { it.fullSegmentEncryptionKeyUri })
        // 片中、片尾的序号挪不回来：那两处之后每一片的向量都写成了明码
        assertEquals(kept.map { iv(it) }, after.segments.map { iv(it) })
        // 片中删掉之后接缝上留着不连续标记（序号 0 → 1）；片头片尾那两处不留
        assertEquals(List(20) { 0 } + List(9) { 1 }, after.segments.map { it.relativeDiscontinuitySequence })
        assertEquals(0L, after.segments.first().relativeStartTimeUs)
        // 片中的广告之前只少了片头那 30 秒，之后少了 60 秒
        assertEquals(before.segments[24].relativeStartTimeUs - 60_000_000L, after.segments[20].relativeStartTimeUs)
        assertEquals(before.segments[32].relativeStartTimeUs - 60_000_000L, after.segments.last().relativeStartTimeUs)
    }

    // ---------------------------------------------------------------------------------------------
    // 「为什么还有广告」
    // ---------------------------------------------------------------------------------------------

    private fun snapshot(
        enabled: Boolean = true, applicable: Boolean = true, wanted: Boolean = true,
        report: AdReport? = null, removed: Boolean = false, paused: Boolean = false,
        playlistHost: String? = null,
    ) = AdSnapshot(
        enabled = enabled, mode = AdBlockMode.Skip, paused = paused, wanted = wanted, applicable = applicable,
        playlistHost = playlistHost, report = report, removed = removed,
    )

    private fun report(rules: List<HlsAdRule>, text: String = playlist()): AdReport =
        Harness(rules).session().also { it.process(text, url) }.state.value.report!!

    @Test
    fun `去广告的状态翻成一句人话`() {
        assertEquals(AdDiagnosis.Kind.Off, AdDoctor.explain(snapshot(enabled = false)).kind)
        assertTrue(AdDoctor.explain(snapshot(enabled = false)).detail.contains("设置 › 去广告"))
        val local = AdDoctor.explain(snapshot(applicable = false))
        assertEquals(AdDiagnosis.Kind.NotList, local.kind)
        assertTrue(local.detail.contains("本地文件"))
        assertEquals(AdDiagnosis.Kind.NoRules, AdDoctor.explain(snapshot(wanted = false)).kind)
        assertTrue(AdDoctor.explain(snapshot(wanted = false)).detail.contains("标记广告"))
        assertEquals(AdDiagnosis.Kind.NotList, AdDoctor.explain(snapshot(wanted = true)).kind)

        val found = report(listOf(head))
        val hit = AdDoctor.explain(snapshot(report = found))
        assertEquals(AdDiagnosis.Kind.Found, hit.kind)
        assertTrue(hit.title, hit.title.contains("已认出 1 段广告，共 30 秒"))
        assertTrue(hit.detail, hit.detail.contains("自动跳过"))
        assertTrue(AdDoctor.explain(snapshot(report = found, removed = true)).detail.contains("已经从列表里删掉"))
        assertEquals(AdDiagnosis.Kind.Paused, AdDoctor.explain(snapshot(report = found, paused = true)).kind)
        // 这一集本来就干净
        assertEquals(AdDiagnosis.Kind.None, AdDoctor.explain(snapshot(report = report(listOf(head), playlist(ads = 0)))).kind)

        val scoped = HlsAdRule("other", match = head.match, scope = HlsAdScope(hosts = listOf("other.example.com")))
        val outOfScope = report(listOf(scoped))
        assertEquals(AdSkip.NoRules, outOfScope.skip)
        val scopeText = AdDoctor.explain(snapshot(report = outOfScope, playlistHost = outOfScope.playlist?.host))
        assertEquals(AdDiagnosis.Kind.OutOfScope, scopeText.kind)
        assertTrue(scopeText.detail, scopeText.detail.contains("cdn.example.com"))

        assertEquals(AdDiagnosis.Kind.Unsupported, AdDoctor.explain(snapshot(report = report(listOf(head), playlist(header = "#EXT-X-BYTERANGE:1@0")))).kind)
        val live = Harness(listOf(head)).session().also { it.watch(playlist().replace("#EXT-X-ENDLIST", ""), url) }.state.value.report!!
        assertEquals(AdDiagnosis.Kind.Live, AdDoctor.explain(snapshot(report = live)).kind)
    }

    @Test
    fun `命中的太多时明说是安全阈值放弃的`() {
        // 规则把整份列表都当成广告（每片 9.6 秒 + 总长不少于 1 秒，两类证据都够）：超过 35%，整份放弃
        val greedy = HlsAdRule("all", match = HlsAdMatch(duration = 9.6, totalMin = 1.0))
        val over = report(listOf(greedy), playlist(ads = 0, content = 8))
        assertEquals(AdSkip.OverLimit, over.skip)
        assertTrue(over.isEmpty)
        val text = AdDoctor.explain(snapshot(report = over))
        assertEquals(AdDiagnosis.Kind.OverLimit, text.kind)
        assertTrue(text.detail.contains("35%"))
    }

    // ---------------------------------------------------------------------------------------------
    // AI 找规律：提示词和回答的核对
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `给模型的只有结构，没有播放地址`() {
        val ad = Harness().session()
        ad.take(playlist(ads = 2, content = 6, contentUrl = "https://cdn.example.com/video/?token=secret&path="), url)
        val playlist = ad.playlist!!
        val message = AdRuleAi.userMessage(playlist, 600_000L, listOf(head))
        assertFalse(message, message.contains("secret"))
        assertFalse(message, message.contains("?token"))
        assertTrue(message.contains("\"playlistHost\":\"cdn.example.com\""))
        assertTrue(message.contains("600.0 秒"))
        assertTrue(message, message.contains("片头广告：片头，分片在别的服务器上"))
        assertTrue(message.contains("\"segmentCount\":8"))
        assertTrue(AdRuleAi.userMessage(playlist, null, emptyList()).endsWith("按要求的格式给出规则。"))
        assertFalse(AdRuleAi.userMessage(playlist, null, emptyList()).contains("已经生效的规则"))
    }

    @Test
    fun `模型的回答逐条核对，站不住的不要`() {
        val ad = Harness().session()
        ad.take(playlist(), url)
        val p = ad.playlist!!
        val reply = """
            好，我看了这一集的列表：
            ```json
            {"rules":[
              {"name":"片头广告","position":"head","crossHost":true,"hosts":["ad.example.com"],"duration":15},
              {"name":"证据太少","discontinuity":true},
              {"name":"编出来的主机","position":"head","hosts":["evil.example.com"],"duration":15},
              {"name":"片头广告","position":"head","crossHost":true,"hosts":["ad.example.com"],"duration":15}
            ]}
            ```
        """.trimIndent()
        val proposals = AdRuleAi.parse(reply, p, ad.target, emptyList())
        // 第 2 条证据太少；第 4 条和第 1 条条件一样，只留一条；第 3 条编出来的主机被丢掉，剩下的条件（片头、每片 15 秒）还站得住
        assertEquals(2, proposals.size)
        val first = proposals.first()
        assertEquals("片头广告", first.rule.name)
        assertTrue(first.rule.id.startsWith(AdRuleAi.AI_PREFIX))
        assertEquals(HlsAdRule.ORIGIN_AI, first.rule.origin)
        assertEquals(HlsAdRule.ORIGIN_AI, proposals.last().rule.origin)
        assertEquals(listOf("ad.example.com"), first.rule.match.hosts)
        assertEquals(listOf(0L until 30_000L), first.blocks.map { it.rangeMs })
        assertEquals("片头 0:00–0:30", AdRuleAi.blocksText(first.blocks, p.segments.size))
        val stripped = proposals.last()
        assertEquals("编出来的主机", stripped.rule.name)
        assertEquals(HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, duration = 15.0), stripped.rule.match)
        assertEquals(listOf(0L until 30_000L), stripped.blocks.map { it.rangeMs })
        assertEquals("这一集里什么都不命中", AdRuleAi.blocksText(emptyList(), 0))
        // 已经启用的规则不用再给；答非所问、空回答都不要
        assertTrue(AdRuleAi.parse(reply, p, ad.target, proposals.map { it.rule }).isEmpty())
        assertTrue(AdRuleAi.parse("我不知道", p, ad.target, emptyList()).isEmpty())
        assertTrue(AdRuleAi.parse("""{"rules":[]}""", p, ad.target, emptyList()).isEmpty())
    }

    @Test
    fun `新规则的作用范围跟着列表的主机走`() {
        val ad = Harness().session()
        assertTrue(ad.take(playlist(), url))
        val p = ad.playlist!!
        val byHost = AdRuleAi.template("learned_", AdTarget(url, "site", "站点甲"), p)
        assertEquals(listOf("cdn.example.com"), byHost.scope.hosts)
        assertEquals("站点甲", byHost.siteName)
        assertEquals(HlsAdRule.ORIGIN_USER, byHost.origin)
        assertEquals(10, byHost.id.removePrefix("learned_").length)
        // 列表没有主机（相对地址、没给基地址）：退到按站点；站点也没有就对所有播放生效
        val hostless = HlsPlaylistParser.parse(playlist(), "")!!
        assertEquals(listOf("site"), AdRuleAi.template("ai_", AdTarget(url, "site", ""), hostless).scope.sites)
        assertEquals(HlsAdRule.ORIGIN_AI, AdRuleAi.template("ai_", AdTarget(url, "site", ""), hostless).origin)
        assertTrue(AdRuleAi.template("learned_", AdTarget(url), hostless).scope.isAll)
    }

    // ---------------------------------------------------------------------------------------------
    // 数据源
    // ---------------------------------------------------------------------------------------------

    private val server = MockWebServer()
    private val requests = AtomicInteger()

    /** 一段二进制（切片）：开头不是 `#EXTM3U`，读过的几个字节要先吐回去再接着读上游。 */
    private val segment = ByteArray(1024 * 1024 + 4096) { (it * 31).toByte() }

    /** 比上限还大的一段：连开头都不看，不该读进内存。 */
    private val huge = ByteArray(AdFilterDataSource.MAX_BYTES + 4096) { (it * 7).toByte() }
    private val media = playlist().toByteArray()

    @Before
    fun serve() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                val body = when (request.url.encodedPath) {
                    "/video/index.m3u8" -> media
                    "/video/0.ts" -> segment
                    "/video/1.ts" -> huge
                    else -> return MockResponse(code = 404)
                }
                val range = request.headers["Range"]?.removePrefix("bytes=")
                val from = range?.substringBefore('-')?.toInt()
                val sent = if (from == null) body else body.copyOfRange(from, body.size)
                return MockResponse.Builder().code(if (from == null) 200 else 206).body(Buffer().write(sent)).apply {
                    if (from != null) setHeader("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
                }.build()
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun factory(ad: AdPlayback): DataSource.Factory =
        AdFilterDataSource.Factory(OkHttpDataSource.Factory(OkHttpClient()), ad)

    /** 和 Media3 的解析器一样：从头读、不带长度，读到结尾。 */
    private fun openRead(source: DataSource, uri: String, position: Long = 0, length: Long = androidx.media3.common.C.LENGTH_UNSET.toLong()): Pair<Long, ByteArray> {
        val spec = DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build()
        val total = source.open(spec)
        return total to DataSourceUtil.readToEnd(source)
    }

    @Test
    fun `数据源在自动跳过时原样交出列表，只发一次请求`() {
        val address = server.url("/video/index.m3u8").toString()
        requests.set(0)
        val ad = Harness(listOf(head)).local(address)
        val source = factory(ad).createDataSource()
        val (len, bytes) = try { openRead(source, address) } finally { DataSourceUtil.closeQuietly(source) }
        assertEquals(media.size.toLong(), len)
        assertEquals(playlist(), bytes.toString(Charsets.UTF_8))
        assertEquals(1, requests.get())
        assertEquals(listOf(0L until 30_000L), ad.state.value.report!!.rangesMs)
    }

    @Test
    fun `彻底移除时换掉内容，长度按新内容算`() {
        val address = server.url("/video/index.m3u8").toString()
        requests.set(0)
        val ad = Harness(listOf(head), mode = AdBlockMode.Remove).local(address)
        val source = factory(ad).createDataSource()
        val (len, bytes) = try { openRead(source, address) } finally { DataSourceUtil.closeQuietly(source) }
        assertEquals(1, requests.get())
        assertNotEquals(media.size.toLong(), len)
        assertEquals(len, bytes.size.toLong())
        assertFalse(bytes.toString(Charsets.UTF_8).contains("ad.example.com"))
        assertTrue(ad.state.value.removed)
    }

    @Test
    fun `切片和带位置的请求原样交回去`() {
        requests.set(0)
        val ad = Harness(listOf(head), mode = AdBlockMode.Remove).session()
        fun read(path: String, position: Long = 0, length: Long = androidx.media3.common.C.LENGTH_UNSET.toLong()): Pair<Long, ByteArray> =
            factory(ad).createDataSource().let { source ->
                try { openRead(source, server.url(path).toString(), position, length) } finally { DataSourceUtil.closeQuietly(source) }
            }
        assertRead(segment, read("/video/0.ts"))
        assertRead(huge, read("/video/1.ts"))
        assertRead(segment.copyOfRange(1_000_000, 1_000_000 + 4096), read("/video/0.ts", position = 1_000_000, length = 4096))
        assertEquals(3, requests.get())
        assertNull(ad.state.value.report)
    }

    /** [DataSourceUtil.readToEnd] 给的是「打开时报告的长度」和读到的全部字节。 */
    private fun assertRead(expected: ByteArray, actual: Pair<Long, ByteArray>) {
        assertEquals(expected.size.toLong(), actual.first)
        assertArrayEquals(expected, actual.second)
    }
}
