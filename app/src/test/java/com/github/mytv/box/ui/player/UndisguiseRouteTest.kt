package com.github.mytv.box.ui.player

import android.app.Application
import android.net.Uri
import com.github.mytv.box.data.AdBlockMode
import com.github.mytv.box.data.AdBlockPrefs
import com.github.mytv.box.tvbox.LocalRequest
import com.github.mytv.box.tvbox.LocalResponse
import com.github.mytv.box.tvbox.adblock.AdTarget
import com.github.mytv.box.tvbox.adblock.HlsAdMatch
import com.github.mytv.box.tvbox.adblock.HlsAdRule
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UndisguiseRouteTest {
    private val server = MockWebServer()
    private val referers = CopyOnWriteArrayList<String?>()
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(120) { (it * 7).toByte() }
    private val ts = ByteArray(188 * 20) { if (it % 188 == 0) 0x47 else (it % 40).toByte() }
    private val route = UndisguiseRoute { OkHttpClient() }

    /** 片头广告：在别的服务器上。 */
    private val headAd = HlsAdRule("head", match = HlsAdMatch(position = HlsAdMatch.POSITION_HEAD, crossHost = true))

    /** 一次去广告的会话（「彻底移除」，认片头广告）。 */
    private fun session(address: String): AdPlayback {
        val prefs = MutableStateFlow(AdBlockPrefs(mode = AdBlockMode.Remove, rules = listOf(headAd)))
        val engine = AdBlockEngine(AdStats.NONE, prefs, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        return AdPlayback(address, AdTarget(address, "site", "测试站"), engine, emptyList())
    }

    private val bodies: Map<String, ByteArray> = mapOf(
        "/master.png" to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/media\n".toByteArray(),
        "/v/media" to "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.key\"\n#EXTINF:4,\n1.png\n#EXT-X-ENDLIST\n".toByteArray(),
        "/v/1.png" to png + ts,
        // 片头 2 片广告（在别的服务器上），正片 10 片
        "/v/ads" to ("#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n" + (0 until 2).joinToString("") { "#EXTINF:15,\nhttps://ad.example.com/ad/$it.ts\n" } +
            "#EXT-X-DISCONTINUITY\n" + (0 until 10).joinToString("") { "#EXTINF:9.6,\n1.png\n" } + "#EXT-X-ENDLIST\n").toByteArray(),
        "/plain" to "#EXTM3U\n#EXTINF:4,\n1.ts\n".toByteArray(),
        "/1.ts" to ts,
        "/cover.mp3" to ByteArray(4000) { 3 },
    )

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                referers += request.headers["Referer"]
                val body = bodies[request.url.encodedPath] ?: return MockResponse(code = 404)
                val from = request.headers["Range"]?.substringAfter("bytes=")?.substringBefore('-')?.toInt()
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

    private fun url(path: String) = server.url(path).toString()

    /** 播放器请求本地服务的一个地址。 */
    private fun get(address: String, range: String? = null): LocalResponse {
        val uri = Uri.parse(address)
        val headers = if (range == null) emptyMap() else mapOf("range" to range)
        return requireNotNull(route.handle(LocalRequest("GET", uri.path!!, mapOf("u" to uri.getQueryParameter("u")!!), headers)))
    }

    private fun LocalResponse.lines() = body!!.readBytes().toString(Charsets.UTF_8).lines()

    @Test
    fun `主列表到切片一路走本地服务，切片里的图片被去掉`() {
        val opened = route.open(url("/master.png"), mapOf("Referer" to "https://site/"))
        assertNotNull(opened)
        val media = get(opened!!).lines().single { it.startsWith("http") }
        assertTrue(media, media.contains("/undisguise/") && media.contains("/list.m3u8?u="))

        val lines = get(media).lines()
        // 密钥由播放器直接取，相对地址补全
        assertTrue(lines.any { it == "#EXT-X-KEY:METHOD=AES-128,URI=\"${url("/v/k.key")}\"" })
        val segment = lines.single { it.startsWith("http") }
        // FFmpeg 拿整个地址最后一个点后面的字当扩展名，以 .png 收尾会又被当成图片
        assertTrue(listOf(opened, media, segment).none { it.substringAfterLast('.') == "png" })
        val whole = get(segment, "bytes=0-")
        assertEquals(206, whole.status)
        assertEquals("bytes 0-${ts.size - 1}/${ts.size}", whole.headers["Content-Range"])
        assertArrayEquals(ts, whole.body!!.readBytes())
        // 断线重连从中间接着读
        assertArrayEquals(ts.copyOfRange(1000, ts.size), get(segment, "bytes=1000-").body!!.readBytes())
        assertTrue(referers.all { it == "https://site/" })
    }

    @Test
    fun `普通列表、单个文件和打不开的地址不走本地服务`() {
        assertNull(route.open(url("/plain"), emptyMap()))
        assertNull(route.open(url("/cover.mp3"), emptyMap()))
        assertNull(route.open(url("/missing"), emptyMap()))
    }

    @Test
    fun `彻底移除时整份列表走本地服务，广告分片从列表里拿掉`() {
        val ad = session(url("/v/ads"))
        val local = route.openCleaned(url("/v/ads"), mapOf("Referer" to "https://site/"), ad)!!
        // 起播前那一次就删掉了：时间轴的换算在播放开始前就绪
        assertTrue(ad.state.value.removed)
        assertEquals(2, ad.state.value.report!!.removedCount)
        val lines = get(local).lines()
        assertTrue(lines.toString(), lines.none { "ad.example.com" in it })
        assertTrue(lines.toString(), lines.any { "#EXT-X-ENDLIST" in it })
        // 留下的 10 片正片改走本地服务（去掉图片伪装）
        val segments = lines.filter { it.startsWith("http") }
        assertEquals(10, segments.size)
        assertTrue(segments.toString(), segments.all { "/seg?u=" in it })
        // 没认出广告的列表不绕本地服务
        assertNull(route.openCleaned(url("/plain"), emptyMap(), session(url("/plain"))))
        // 不是列表的地址不接
        assertNull(route.openCleaned(url("/cover.mp3"), emptyMap(), ad))
    }

    @Test
    fun `令牌不对或上游出错时返回错误码`() {
        assertEquals(404, get("http://127.0.0.1/undisguise/none/seg?u=http%3A%2F%2Fa").status)
        val opened = route.open(url("/master.png"), emptyMap())!!
        assertEquals(404, get(opened.substringBefore("?u=").replace("list.m3u8", "seg") + "?u=" + Uri.encode(url("/gone.png"))).status)
    }
}
