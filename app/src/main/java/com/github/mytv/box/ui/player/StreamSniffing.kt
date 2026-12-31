package com.github.mytv.box.ui.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.Loader
import com.github.mytv.box.tvbox.sniff.StreamSignature
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// ---------------------------------------------------------------------------------------------
// 按内容认格式。官方 Media3 只看 MIME 和扩展名决定用哪种 MediaSource：伪装成 .png、没有扩展名的 HLS 列表，
// 还有爬虫的本地代理地址（/proxy?do=…）都会被当成普通视频文件打开，报 UnrecognizedInputFormat。
//
// 1. SniffingMediaSource：先读开头几 KB 判断是 HLS、DASH 还是媒体文件，再建对应的 MediaSource；读到一半的连接
//    直接交给它接着用，不多发请求（一次性地址、要现场改写列表的代理都经不起请求两遍）。
// 2. DisguiseStrippingDataSource：切片（或整个文件）前面拼了一张图片时，跳过图片，从真正的内容开始读。
// ---------------------------------------------------------------------------------------------

/** 读 [url] 的开头认格式，前面拼了图片的也认；打不开、认不出都是 Unknown。会联网，在后台线程调用。 */
fun OkHttpClient.peekKind(url: String, headers: Map<String, String>): StreamSignature.Kind = runCatching {
    val request = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
    newCall(request).apply { timeout().timeout(PEEK_TIMEOUT_SEC, TimeUnit.SECONDS) }.execute().use { response ->
        if (!response.isSuccessful) return@use StreamSignature.Kind.Unknown
        val source = response.body.source()
        fun head(limit: Int): ByteArray {
            source.request(limit.toLong())
            return source.buffer.snapshot(minOf(source.buffer.size, limit.toLong()).toInt()).toByteArray()
        }
        val head = head(StreamSignature.PEEK_BYTES)
        if (!StreamSignature.looksLikeImage(head)) return@use StreamSignature.detect(head)
        val whole = head(StreamSignature.MAX_DISGUISE_BYTES)
        val offset = StreamSignature.payloadOffset(whole)
        if (offset == 0) StreamSignature.Kind.Unknown else StreamSignature.detect(whole.copyOfRange(offset, whole.size))
    }
}.getOrDefault(StreamSignature.Kind.Unknown)

private const val PEEK_TIMEOUT_SEC = 10L

/** 从 [out] 的 [from] 起尽量读满到 [until]；返回读到的总字节数（到结尾就提前返回）。 */
@OptIn(UnstableApi::class)
internal fun DataSource.fill(out: ByteArray, from: Int, until: Int): Int {
    var size = from
    while (size < until) {
        val read = read(out, size, until - size)
        if (read == C.RESULT_END_OF_INPUT) break
        size += read
    }
    return size
}

/** 已经从数据源里读出来、还没交给上层的一段字节。 */
internal class Pushback(private val bytes: ByteArray, private var position: Int, private val limit: Int) {
    val isEmpty: Boolean get() = position >= limit

    fun read(target: ByteArray, offset: Int, length: Int): Int {
        val count = minOf(length, limit - position)
        System.arraycopy(bytes, position, target, offset, count)
        position += count
        return count
    }
}

/**
 * 去掉媒体内容前面的伪装图片（判断见 [StreamSignature.payloadOffset]）。只处理从头读整个资源的请求；
 * 去掉多少记在 [offsets] 里，之后从中间接着读同一个地址（断点重试、拖进度）时把位置加回去。
 * 带长度的请求（`#EXT-X-BYTERANGE`）里的位置是文件里的真实位置，原样转发。
 */
@OptIn(UnstableApi::class)
class DisguiseStrippingDataSource private constructor(
    private val upstream: DataSource,
    private val offsets: MutableMap<String, Int>,
) : DataSource {

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        private val offsets = ConcurrentHashMap<String, Int>()
        override fun createDataSource(): DataSource = DisguiseStrippingDataSource(upstream.createDataSource(), offsets)
    }

    private var head: Pushback? = null

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        head = null
        val key = dataSpec.uri.toString()
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) return upstream.open(dataSpec)
        if (dataSpec.position != 0L) {
            val shift = offsets[key] ?: 0
            return upstream.open(if (shift == 0) dataSpec else dataSpec.buildUpon().setPosition(dataSpec.position + shift).build())
        }
        val length = upstream.open(dataSpec)
        val magic = ByteArray(StreamSignature.IMAGE_MAGIC_BYTES)
        val got = upstream.fill(magic, 0, magic.size)
        if (!StreamSignature.looksLikeImage(magic, got)) {
            head = Pushback(magic, 0, got)
            return length
        }
        val bytes = magic.copyOf(StreamSignature.MAX_DISGUISE_BYTES)
        val size = upstream.fill(bytes, got, bytes.size)
        val offset = StreamSignature.payloadOffset(bytes, size)
        head = Pushback(bytes, offset, size)
        if (offset == 0) return length
        offsets[key] = offset
        return if (length == C.LENGTH_UNSET.toLong()) length else length - offset
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        head?.let { h ->
            if (!h.isEmpty) return h.read(buffer, offset, length)
            head = null
        }
        return upstream.read(buffer, offset, length)
    }

    override fun close() {
        head = null
        upstream.close()
    }
}

/** 判断格式时打开的那条连接：[head] 是已经读出来的开头，后面的内容还在 [source] 里。 */
@OptIn(UnstableApi::class)
private class OpenedStream(val source: DataSource, val uri: Uri, val length: Long, val head: Pushback)

/** 第一次从头打开 [OpenedStream.uri] 时接手已经打开的连接，其它请求照常走 [upstream]。 */
@OptIn(UnstableApi::class)
private class HandoffDataSource(
    private val upstream: DataSource,
    private val opened: AtomicReference<OpenedStream?>,
) : DataSource {
    private var current: OpenedStream? = null

    // 接手来的连接是在别处打开的，中途挂监听只会收到「结束」收不到「开始」，所以监听只给自己发起的请求
    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun getUri(): Uri? = (current?.source ?: upstream).uri
    override fun getResponseHeaders(): Map<String, List<String>> = (current?.source ?: upstream).responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        val stream = opened.get()
        if (stream != null && dataSpec.uri == stream.uri && dataSpec.position == 0L &&
            dataSpec.length == C.LENGTH_UNSET.toLong() && opened.compareAndSet(stream, null)
        ) {
            current = stream
            return stream.length
        }
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val stream = current ?: return upstream.read(buffer, offset, length)
        return if (stream.head.isEmpty) stream.source.read(buffer, offset, length) else stream.head.read(buffer, offset, length)
    }

    override fun close() {
        val stream = current ?: return upstream.close()
        current = null
        stream.source.close()
    }
}

/**
 * 打开地址、看过开头的内容之后才决定用哪种 MediaSource（[create]）。
 *
 * [hint] 是按地址猜的 MIME：内容认不出来（网页、加密的内容）时仍按它来，出什么错和以前一样；内容明明是媒体文件、
 * 地址却像播放列表时改按媒体文件播。打不开时的重试次数和间隔与 Media3 默认策略相同。
 */
@OptIn(UnstableApi::class)
class SniffingMediaSource(
    private val item: MediaItem,
    private val dataSourceFactory: DataSource.Factory,
    private val hint: String?,
    private val create: (MediaItem, DataSource.Factory) -> MediaSource,
) : CompositeMediaSource<Int>() {

    private val uri: Uri = requireNotNull(item.localConfiguration).uri
    private val opened = AtomicReference<OpenedStream?>()
    private var loader: Loader? = null
    private var child: MediaSource? = null

    /** 看内容得出的结论；null = 还没看到内容（没连上）。 */
    @Volatile var kind: StreamSignature.Kind? = null
        private set

    override fun getMediaItem(): MediaItem = item

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        // 出错后重新 prepare：格式已经认过了
        child?.let { return prepareChildSource(CHILD, it) }
        loader = Loader("StreamSniffer").also { it.startLoading(Peek(), PeekCallback(), RETRIES) }
    }

    override fun maybeThrowSourceInfoRefreshError() {
        loader?.maybeThrowError()
        super.maybeThrowSourceInfoRefreshError()
    }

    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        checkNotNull(child).releasePeriod(mediaPeriod)
    }

    override fun onChildSourceInfoRefreshed(childSourceId: Int, mediaSource: MediaSource, newTimeline: Timeline) =
        refreshSourceInfo(newTimeline)

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        loader?.release()
        loader = null
        closeOpened()
    }

    private fun closeOpened() {
        opened.getAndSet(null)?.let { DataSourceUtil.closeQuietly(it.source) }
    }

    private fun onKind(kind: StreamSignature.Kind) {
        this.kind = kind
        val mime = mimeFor(kind, uri, hint)
        val source = create(item.buildUpon().setMimeType(mime).build()) {
            HandoffDataSource(dataSourceFactory.createDataSource(), opened)
        }
        child = source
        prepareChildSource(CHILD, source)
    }

    private inner class Peek : Loader.Loadable {
        @Volatile private var canceled = false

        @Volatile var kind: StreamSignature.Kind = StreamSignature.Kind.Unknown
            private set

        override fun cancelLoad() {
            canceled = true
        }

        override fun load() {
            val source = dataSourceFactory.createDataSource()
            var handedOver = false
            try {
                val length = source.open(DataSpec(uri))
                val head = ByteArray(StreamSignature.PEEK_BYTES)
                val size = source.fill(head, 0, head.size)
                kind = StreamSignature.detect(head, size)
                if (canceled) return
                opened.set(OpenedStream(source, uri, length, Pushback(head, 0, size)))
                handedOver = true
                // 正好在交出去的时候被取消：releaseSourceInternal 可能已经清过了，这里再清一次
                if (canceled) closeOpened()
            } finally {
                if (!handedOver) DataSourceUtil.closeQuietly(source)
            }
        }
    }

    private inner class PeekCallback : Loader.Callback<Peek> {
        override fun onLoadCompleted(loadable: Peek, elapsedRealtimeMs: Long, loadDurationMs: Long) = onKind(loadable.kind)

        override fun onLoadCanceled(loadable: Peek, elapsedRealtimeMs: Long, loadDurationMs: Long, released: Boolean) = Unit

        override fun onLoadError(loadable: Peek, elapsedRealtimeMs: Long, loadDurationMs: Long, error: IOException, errorCount: Int): Loader.LoadErrorAction =
            if (errorCount > RETRIES) Loader.DONT_RETRY_FATAL
            else Loader.createRetryAction(false, minOf((errorCount - 1) * 1000L, 5000L))
    }

    companion object {
        private const val CHILD = 0
        private const val RETRIES = 3

        /** 内容 [kind] + 按地址猜的 [hint] → 交给 Media3 的 MIME；null = 让 Media3 自己按地址推断。 */
        fun mimeFor(kind: StreamSignature.Kind, uri: Uri, hint: String?): String? = when (kind) {
            StreamSignature.Kind.Hls -> MimeTypes.APPLICATION_M3U8
            StreamSignature.Kind.Dash -> MimeTypes.APPLICATION_MPD
            StreamSignature.Kind.Container ->
                if (Util.inferContentTypeForUriAndMimeType(uri, hint) == C.CONTENT_TYPE_OTHER) hint else MimeTypes.VIDEO_UNKNOWN
            StreamSignature.Kind.Unknown -> hint
        }
    }
}
