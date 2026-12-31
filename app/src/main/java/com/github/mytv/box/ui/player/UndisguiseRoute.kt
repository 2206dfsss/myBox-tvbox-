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
import com.github.mytv.box.tvbox.adblock.HlsPlaylistParser
import com.github.mytv.box.tvbox.sniff.StreamSignature
import com.github.mytv.box.vod.download.M3u8
import okhttp3.OkHttpClient
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * 给 FSPlayer 用：代读 HLS 列表和切片，去掉切片前面拼的图片；「彻底移除」广告时广告分片也在这里删。
 *
 * Media3 在数据源里就能跳过图片（[DisguiseStrippingDataSource]）；FSPlayer 自己联网，FFmpeg 看到图片头会把整个切片
 * 当成一张图，只出黑屏。所以这种列表改成从本地服务读：
 * `/undisguise/<令牌>/list.m3u8?u=<地址>` 是改写过的列表，`/undisguise/<令牌>/seg?u=<地址>` 是去掉图片的切片。
 *
 * 去广告的「自动跳过」不用改列表，FSPlayer 照常联网；「彻底移除」要把广告分片从列表里拿掉，整个 HLS 走这里（[openCleaned]）。
 */
@OptIn(UnstableApi::class)
class UndisguiseRoute(private val client: () -> OkHttpClient) : LocalRoute {
    override val prefix: String = "/undisguise"

    /** 一个播放会话：带着原请求头的数据源，和这个会话的去广告状态（只有「彻底移除」时有）。 */
    private class Session(val source: DataSource.Factory, val ad: AdPlayback?)

    /** 令牌 → 会话；只留最近几个。 */
    private val sessions = object : LinkedHashMap<String, Session>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Session>) = size > MAX_SESSIONS
    }

    /**
     * [url] 是 HLS 而且切片前面拼了图片时，返回改走本地服务的地址；其它情况返回 null。会联网，在后台线程调用。
     * 带着去广告会话 [ad] 时，经过这里的每份列表都会给它看一遍（「彻底移除」就在这里删分片）。
     */
    fun open(url: String, headers: Map<String, String>, ad: AdPlayback? = null): String? {
        val http = client()
        if (http.peekKind(url, headers) != StreamSignature.Kind.Hls) return null
        val raw = OkHttpDataSource.Factory(http).setDefaultRequestProperties(headers)
        val source = DisguiseStrippingDataSource.Factory(raw)
        val segment = firstSegment(source, url) ?: return null
        if (raw.head(segment).let { StreamSignature.payloadOffset(it) } == 0) return null
        return register(source, ad, url)
    }

    /**
     * 「彻底移除」广告：不管切片前有没有拼图片，HLS 一律改走本地服务，每份列表经过 [ad] 把广告分片删掉。
     * 起播前先把列表看一遍：取不到、不是列表、没删掉分片（没认出广告、列表改不了）都返回 null，照常播放、不绕本地服务。
     * 删掉了的话时间轴的换算在起播前就绪（[AdPlayback.process] 里记着删了多少分片）。
     * 会联网，在后台线程调用。
     */
    fun openCleaned(url: String, headers: Map<String, String>, ad: AdPlayback): String? {
        val http = client()
        val source = DisguiseStrippingDataSource.Factory(OkHttpDataSource.Factory(http).setDefaultRequestProperties(headers))
        val first = runCatching { source.list(url) }.getOrNull() ?: return null
        var target = first.second
        var body = first.first
        if (M3u8.isMaster(body)) {
            val variant = M3u8.best(M3u8.variants(body, target)) ?: return null
            target = variant.url
            body = runCatching { source.list(target) }.getOrNull()?.first ?: return null
        }
        ad.process(body, target)
        if (!ad.state.value.removed) return null
        return register(source, ad, url)
    }

    private fun register(source: DataSource.Factory, ad: AdPlayback?, url: String): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        synchronized(sessions) { sessions[token] = Session(source, ad) }
        return address(token, LIST, url)
    }

    override fun handle(request: LocalRequest): LocalResponse? {
        val parts = request.path.removePrefix("$prefix/").split('/')
        val session = parts.firstOrNull()?.let { synchronized(sessions) { sessions[it] } } ?: return LocalResponse.text(404, "链接已失效")
        val url = request.params["u"]?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return LocalResponse.text(400, "bad url")
        return try {
            if (parts.getOrNull(1) == LIST) {
                val (text, base) = session.source.text(url)
                // 去广告会话在时列表先过它一遍（「彻底移除」把广告分片删掉；删不了就原样）
                val cleaned = session.ad?.process(text, base) ?: text
                LocalResponse.text(200, rewrite(cleaned, base) { name, target -> address(parts[0], name, target) }, "application/vnd.apple.mpegurl")
            } else {
                segment(session.source, url, request.headers.entries.firstOrNull { it.key.equals("Range", true) }?.value)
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

/** 列表内容和它的最终地址（跟过重定向，相对地址按它解析）。地址一定要是列表时用它。 */
internal fun DataSource.Factory.text(url: String): Pair<String, String> {
    val source = createDataSource()
    try {
        source.open(DataSpec(Uri.parse(url)))
        return DataSourceUtil.readToEnd(source).toString(Charsets.UTF_8) to (source.uri ?: url).toString()
    } finally {
        DataSourceUtil.closeQuietly(source)
    }
}

/** 一份列表最多读这么多；再长的（或者压根不是列表的普通影片）不读进内存。 */
private const val MAX_LIST_BYTES = AdFilterDataSource.MAX_BYTES

/**
 * 只在内容真的是播放列表时取它：开头不是 `#EXTM3U`、或者超过 [MAX_LIST_BYTES] 都返回 null。
 * 地址是不是列表事先不知道时用它（去广告起播前的预取），不会把整部影片读进内存。
 */
internal fun DataSource.Factory.list(url: String): Pair<String, String>? {
    val source = createDataSource()
    try {
        source.open(DataSpec(Uri.parse(url)))
        val base = (source.uri ?: url).toString()
        var bytes = ByteArray(8_192)
        var size = source.fill(bytes, 0, 64)
        if (!HlsPlaylistParser.looksLikePlaylist(String(bytes, 0, size, Charsets.UTF_8))) return null
        while (true) {
            if (size == bytes.size) bytes = bytes.copyOf(minOf(bytes.size * 2, MAX_LIST_BYTES + 1))
            val read = source.read(bytes, size, bytes.size - size)
            if (read <= 0) break
            size += read
            if (size > MAX_LIST_BYTES) return null
        }
        return String(bytes, 0, size, Charsets.UTF_8) to base
    } finally {
        DataSourceUtil.closeQuietly(source)
    }
}
