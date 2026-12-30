package com.github.mytv.box.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class VideoTagImagesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val asked = CopyOnWriteArrayList<String>()
    private val image = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(40)
    private val site = "https://streambridge-studio-markers.vercel.app/badges/tint19n/"

    @After
    fun stop() = scope.cancel()

    /** 图片站连不上、第一条镜像回一个网页、第二条镜像正常。 */
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        asked += request.url.toString()
        val body = when (request.url.host) {
            "mirror-a.test" -> "<html>limit</html>".toByteArray()
            "mirror-b.test" -> image
            else -> throw IOException("connect timed out")
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(body.toResponseBody("application/octet-stream".toMediaType())).build()
    }.build()

    private fun images() = VideoTagImages(context, client, scope) { listOf("https://mirror-a.test/$it", "https://mirror-b.test/$it") }

    @Test
    fun `图片站连不上时走镜像，下载后存本地不再联网`() = runBlocking {
        val avc = site + "custom_avc_16.png"
        val images = images()
        images.request(listOf(avc))
        val file = withTimeout(10_000) { images.files.first { avc in it } }.getValue(avc)
        assertArrayEquals(image, file.readBytes())
        assertEquals(3, asked.size)

        // 第二张直接从刚才成功的线路开始
        asked.clear()
        val r1 = site + "r1.png"
        images.request(listOf(avc, r1))
        withTimeout(10_000) { images.files.first { r1 in it } }
        assertTrue(asked.single().startsWith("https://mirror-b.test/"))

        // 重启应用：本地已有
        asked.clear()
        val again = images()
        again.request(listOf(avc, r1))
        withTimeout(10_000) { again.files.first { it.size == 2 } }
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun `只有内置图片站的地址才换镜像`() {
        val mirrors = { url: String -> listOf("m1:$url") }
        assertEquals(
            listOf(site + "r1.png", "m1:https://raw.githubusercontent.com/zhiwan11/streambridge-studio-markers-v2/main/public/badges/tint3/r1.png"),
            VideoTagImages.routes(site + "r1.png", mirrors),
        )
        assertEquals(listOf("https://my.site/a.png"), VideoTagImages.routes("https://my.site/a.png", mirrors))
    }

    @Test
    fun `硬件解码标签没有图片，只画文字`() {
        val catalog = VideoTagCatalog()
        val tags = VideoTagEngine.tags(catalog, VideoTagMatcher(catalog), emptyList(), MediaFacts(height = 1080, width = 1920, hardwareDecode = true))
        assertNull(tags.first { it.id == "hw" }.imageUrl)
        assertEquals(site + "r1.png", tags.first { it.id == "r1" }.imageUrl)
    }
}
