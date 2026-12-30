package com.github.mytv.box.ui.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.github.mytv.box.tvbox.LocalEndpoint
import com.github.mytv.box.tvbox.LocalRequest
import com.github.mytv.box.tvbox.LocalResponse
import com.github.mytv.box.tvbox.LocalRoute
import com.github.mytv.box.tvbox.sniff.StreamSignature
import com.github.mytv.box.vod.download.M3u8
import okhttp3.OkHttpClient
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * 给 FSPlayer 用：代读 HLS 列表和切片，去掉切片前面拼的图片。
 *
 * Media3 在数据源里就能跳过图片（[DisguiseStrippingDataSource]）；FSPlayer 自己联网，FFmpeg 看到图片头会把整个切片
 * 当成一张图，只出黑屏。所以这种列表改成从本地服务读：
 * `/undisguise/<令牌>/list.m3u8?u=<地址>` 是改写过的列表，`/undisguise/<令牌>/seg?u=<地址>` 是去掉图片的切片。
 */
@OptIn(UnstableApi::class)
class UndisguiseRoute(private val client: () -> OkHttpClient) : LocalRoute {
    override val prefix: String = "/undisguise"

    /** 令牌 → 带着原请求头的数据源；只留最近几个。 */
    private val sessions = object : LinkedHashMap<String, DataSource.Factory>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DataSource.Factory>) = size > MAX_SESSIONS
    }

    /** [url] 是 HLS 而且切片前面拼了图片时，返回改走本地服务的地址；其它情况返回 null。会联网，在后台线程调用。 */
    fun open(url: String, headers: Map<String, String>): String? {
        val http = client()
        if (http.peekKind(url, headers) != StreamSignature.Kind.Hls) return null
        val raw = OkHttpDataSource.Factory(http).setDefaultRequestProperties(headers)
        val source = DisguiseStrippingDataSource.Factory(raw)
        val segment = firstSegment(source, url) ?: return null
        if (raw.head(segment).let { StreamSignature.payloadOffset(it) } == 0) return null
        val token = UUID.randomUUID().toString().replace("-", "")
        synchronized(sessions) { sessions[token] = source }
        return address(token, LIST, url)
    }

    override fun handle(request: LocalRequest): LocalResponse? {
        val parts = request.path.removePrefix("$prefix/").split('/')
        val source = parts.firstOrNull()?.let { synchronized(sessions) { sessions[it] } } ?: return LocalResponse.text(404, "链接已失效")
        val url = request.params["u"]?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return LocalResponse.text(400, "bad url")
        return try {
            if (parts.getOrNull(1) == LIST) {
                val (text, base) = source.text(url)
                LocalResponse.text(200, rewrite(text, base) { name, target -> address(parts[0], name, target) }, "application/vnd.apple.mpegurl")
            } else {
                segment(source, url, request.headers.entries.firstOrNull { it.key.equals("Range", true) }?.value)
            }
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            LocalResponse.text(e.responseCode, "upstream ${e.responseCode}")
        } catch (e: IOException) {
            LocalResponse.text(502, e.message ?: "上游连接失败")
        }
    }

    private fun segment(factory: DataSource.Factory, url: String, range: String?): LocalResponse {
        val (start, end) = RANGE.matchEntire(range.orEmpty().trim())?.destructured
            ?.let { (s, e) -> s.toLong() to e.toLongOrNull() } ?: (0L to null)
        val source = factory.createDataSource()
        val length = try {
            source.open(DataSpec(Uri.parse(url), start, if (end == null) C.LENGTH_UNSET.toLong() else end - start + 1))
        } catch (e: IOException) {
            DataSourceUtil.closeQuietly(source)
            throw e
        }
        // 总长度只有从头读到尾时才知道；播放器只认起点和长度，写 * 就行
        val partial = range != null && length != C.LENGTH_UNSET.toLong()
        val headers = if (partial) mapOf("Content-Range" to "bytes $start-${start + length - 1}/${if (end == null) start + length else "*"}") else emptyMap()
        return LocalResponse(if (partial) 206 else 200, "application/octet-stream", SourceStream(source), length, headers)
    }

    private class SourceStream(private val source: DataSource) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            source.read(b, off, len).let { if (it == C.RESULT_END_OF_INPUT) -1 else it }

        override fun close() = DataSourceUtil.closeQuietly(source)
    }

    companion object {
        private const val LIST = "list.m3u8"
        private const val SEGMENT = "seg"
        private const val MAX_SESSIONS = 8
        private val RANGE = Regex("bytes=(\\d+)-(\\d*)")
        private val URI_ATTRIBUTE = Regex("URI=\"([^\"]*)\"")

        /** 末尾要有别的参数垫着：FFmpeg 拿整个地址最后一个点后面的字当扩展名，以 `.png` 收尾就又被当成图片。 */
        private fun address(token: String, name: String, url: String) =
            "${LocalEndpoint.baseUrl()}/undisguise/$token/$name?u=${Uri.encode(url)}&strip=1"

        /** 列表里的切片、初始化段、子列表改走本地服务；密钥换成绝对地址，由播放器直接取。 */
        fun rewrite(text: String, base: String, local: (name: String, url: String) -> String): String {
            val master = M3u8.isMaster(text)
            fun String.withUri(name: String?) = URI_ATTRIBUTE.replace(this) { m ->
                val url = M3u8.resolve(base, m.groupValues[1])
                "URI=\"${if (name == null || !url.startsWith("http", true)) url else local(name, url)}\""
            }
            return text.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString("\n", postfix = "\n") { line ->
                when {
                    line.startsWith("#EXT-X-MAP") -> line.withUri(SEGMENT)
                    line.startsWith("#EXT-X-MEDIA:") -> line.withUri(LIST)
                    line.startsWith("#") -> line.withUri(null)
                    else -> local(if (master) LIST else SEGMENT, M3u8.resolve(base, line))
                }
            }
        }

        /** 第一个切片的地址；主列表就看它的第一条线路。 */
        private fun firstSegment(source: DataSource.Factory, url: String, depth: Int = 0): String? {
            val (text, base) = source.text(url)
            val first = text.lineSequence().map(String::trim).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
            val target = M3u8.resolve(base, first)
            return if (M3u8.isMaster(text) && depth == 0) firstSegment(source, target, 1) else target
        }

        /** 列表内容和它的最终地址（跟过重定向，相对地址按它解析）。 */
        private fun DataSource.Factory.text(url: String): Pair<String, String> {
            val source = createDataSource()
            try {
                source.open(DataSpec(Uri.parse(url)))
                return DataSourceUtil.readToEnd(source).toString(Charsets.UTF_8) to (source.uri ?: url).toString()
            } finally {
                DataSourceUtil.closeQuietly(source)
            }
        }

        private fun DataSource.Factory.head(url: String): ByteArray {
            val source = createDataSource()
            try {
                source.open(DataSpec(Uri.parse(url)))
                val bytes = ByteArray(StreamSignature.MAX_DISGUISE_BYTES)
                return bytes.copyOf(source.fill(bytes, 0, bytes.size))
            } finally {
                DataSourceUtil.closeQuietly(source)
            }
        }
    }
}
