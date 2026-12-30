package com.github.mytv.box.ui.player

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import com.github.mytv.box.tvbox.sniff.StreamSignature.Kind
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StreamSniffingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private var respond: (String) -> MockResponse = { MockResponse(code = 404) }

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(120) { (it * 7).toByte() }
    private val ts = ByteArray(188 * 20) { if (it % 188 == 0) 0x47 else 0x11 }
    private val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n/seg/1.png\n#EXTINF:4,\n/seg/2.png\n#EXT-X-ENDLIST\n"

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requests += path
                return respond(path)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun url(path: String) = server.url(path).toString()

    private fun DataSource.readAll(spec: DataSpec): ByteArray {
        val out = Buffer()
        val chunk = ByteArray(100)
        try {
            open(spec)
            while (true) {
                val read = read(chunk, 0, chunk.size)
                if (read == C.RESULT_END_OF_INPUT) break
                out.write(chunk, 0, read)
            }
        } finally {
            close()
        }
        return out.readByteArray()
    }

    @Test
    fun `切片前面拼的图片被跳过，接着读时位置也跟着挪`() {
        val factory = DisguiseStrippingDataSource.Factory { ByteArrayDataSource(png + ts) }
        val uri = Uri.parse("https://cdn/seg/1.png")

        val source = factory.createDataSource()
        assertEquals(ts.size.toLong(), source.open(DataSpec(uri)))
        source.close()
        assertArrayEquals(ts, factory.createDataSource().readAll(DataSpec(uri)))
        // 断点重试：从去掉图片之后的第 1000 字节接着读
        assertArrayEquals(ts.copyOfRange(1000, ts.size), factory.createDataSource().readAll(DataSpec(uri, 1000, C.LENGTH_UNSET.toLong())))
        // BYTERANGE 写的是文件里的真实位置，原样转发
        assertArrayEquals(png.copyOfRange(0, 50), factory.createDataSource().readAll(DataSpec(uri, 0, 50)))
    }

    @Test
    fun `普通内容和真图片原样通过`() {
        val uri = Uri.parse("https://cdn/a")
        for (bytes in listOf(ts, png, ByteArray(5), playlist.toByteArray())) {
            assertArrayEquals(bytes, DisguiseStrippingDataSource.Factory { ByteArrayDataSource(bytes) }.createDataSource().readAll(DataSpec(uri)))
        }
    }

    @Test
    fun `内容优先于地址，认不出内容时按地址来`() {
        val png = Uri.parse("https://cdn/list.png")
        val m3u8 = Uri.parse("https://cdn/a.m3u8")
        assertEquals(MimeTypes.APPLICATION_M3U8, SniffingMediaSource.mimeFor(Kind.Hls, png, null))
        assertEquals(MimeTypes.APPLICATION_MPD, SniffingMediaSource.mimeFor(Kind.Dash, png, null))
        assertNull(SniffingMediaSource.mimeFor(Kind.Container, png, null))
        // 地址写着 m3u8、内容其实是一个视频文件
        assertEquals(MimeTypes.VIDEO_UNKNOWN, SniffingMediaSource.mimeFor(Kind.Container, m3u8, null))
        assertEquals(MimeTypes.APPLICATION_M3U8, SniffingMediaSource.mimeFor(Kind.Unknown, png, MimeTypes.APPLICATION_M3U8))
    }

    /** 准备好 [source]，直到拿到时间线或报错；返回子源类型。 */
    private fun prepare(address: String): Prepared {
        val http = DisguiseStrippingDataSource.Factory(DefaultHttpDataSource.Factory())
        val prepared = Prepared()
        val source = SniffingMediaSource(MediaItem.fromUri(address), http, null) { item, data ->
            prepared.created++
            DefaultMediaSourceFactory(context)
                .setDataSourceFactory(data)
                .createMediaSource(item)
                .also { prepared.child = it }
        }
        val caller = MediaSource.MediaSourceCaller { _, timeline -> prepared.timeline = timeline }
        source.prepareSource(caller, PlayerId.UNSET, DefaultBandwidthMeter.getSingletonInstance(context))
        val deadline = System.currentTimeMillis() + 15_000
        while (prepared.timeline == null && prepared.error == null && System.currentTimeMillis() < deadline) {
            // 重试是延时消息，要让测试里的时钟往前走
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            try {
                source.maybeThrowSourceInfoRefreshError()
            } catch (e: IOException) {
                prepared.error = e
            }
            Thread.sleep(10)
        }
        source.releaseSource(caller)
        shadowOf(Looper.getMainLooper()).idle()
        return prepared
    }

    private class Prepared {
        var created = 0
        var child: MediaSource? = null
        var timeline: Timeline? = null
        var error: IOException? = null
    }

    @Test
    fun `伪装成图片和没有扩展名的列表按 HLS 播，而且列表只请求一次`() {
        respond = { MockResponse.Builder().code(200).setHeader("Content-Type", "image/png").body(playlist).build() }
        for (path in listOf("/list.png", "/proxy", "/play/abc.jpg")) {
            requests.clear()
            val result = prepare(url("$path?do=m3u8&id=1"))
            assertNull(result.error)
            assertTrue(result.child is HlsMediaSource)
            assertEquals(8_000_000L, result.timeline!!.getWindow(0, Timeline.Window()).durationUs)
            assertEquals(listOf(path), requests.toList())
        }
    }

    @Test
    fun `嗅探时打开的地址不是网页，看内容认出播放列表`() {
        val bodies = mapOf(
            "/list" to playlist.toByteArray(), "/wrapped.png" to png + playlist.toByteArray(), "/movie" to ts,
            "/cover.png" to png, "/page" to "<html>#EXTM3U</html>".toByteArray(),
        )
        respond = { path -> bodies[path]?.let { MockResponse.Builder().code(200).body(Buffer().write(it)).build() } ?: MockResponse(code = 404) }
        val kinds = (bodies.keys + "/missing").associateWith { OkHttpClient().peekKind(url(it), mapOf("Referer" to "https://site/")) }
        assertEquals(
            mapOf(
                "/list" to Kind.Hls, "/wrapped.png" to Kind.Hls, "/movie" to Kind.Container,
                "/cover.png" to Kind.Unknown, "/page" to Kind.Unknown, "/missing" to Kind.Unknown,
            ),
            kinds,
        )
    }

    @Test
    fun `普通视频文件不按 HLS 播`() {
        respond = { MockResponse.Builder().code(200).body(Buffer().write(ts)).build() }
        val result = prepare(url("/movie"))
        assertNull(result.error)
        assertEquals(1, result.created)
        assertTrue(result.child !is HlsMediaSource)
    }

    @Test
    fun `打不开的地址会重试，最后报出原来的错误`() {
        respond = { MockResponse(code = 403) }
        val result = prepare(url("/denied"))
        assertTrue(result.error.toString(), result.error is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
        assertEquals(0, result.created)
        assertEquals(4, requests.size)
    }
}
