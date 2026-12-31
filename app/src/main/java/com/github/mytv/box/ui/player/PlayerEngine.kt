package com.github.mytv.box.ui.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.text.TextOutput
import com.github.mytv.box.data.DecoderMode
import com.github.mytv.box.data.PreparedSubtitle
import com.github.mytv.box.diag.AppLog
import com.github.mytv.box.tvbox.Drm
import com.github.mytv.box.tvbox.sniff.StreamSignature
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

// ---------------------------------------------------------------------------------------------
// 播放内核（规范 §5.8 / §5.8.1）：只有 Media3 ExoPlayer。这里负责创建播放器（解码偏好、音频直通、字幕延迟）
// 和把 [PlayableMedia] 变成 MediaItem（请求头、格式提示、外挂字幕、DRM、内联 DASH）。
// ---------------------------------------------------------------------------------------------

/** 交给播放器的一路媒体。[title] / [artwork] 进系统媒体会话（画中画、通知）。 */
data class PlayableMedia(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<PreparedSubtitle> = emptyList(),
    val startPositionMs: Long = 0,
    val format: String? = null,
    val drm: Drm? = null,
    val title: String = "",
    val artwork: String? = null,
    /** 直播（无进度、不记历史）。 */
    val live: Boolean = false,
    /**
     * 去广告会话（[AdBlockEngine.begin]）；没有规则、不是网络地址、去广告关着时为 null。
     * 有了它 [startPositionMs] 按「原视频时间」理解：「彻底移除」广告后播放时间轴变短，内核自己换算。
     */
    val ad: AdPlayback? = null,
)

/** 字幕时间偏移（微秒），播放线程读、界面线程写。正数 = 字幕推后。 */
class SubtitleDelay {
    private val value = AtomicLong(0)
    var delayMs: Long
        get() = value.get() / 1000
        set(ms) = value.set(ms * 1000)
    val delayUs: Long get() = value.get()
}

/** 最近一秒的下载速度（直播信息条的网速，设计稿 S12）。 */
@OptIn(UnstableApi::class)
class TrafficMeter : TransferListener {
    private val bytes = AtomicLong(0)
    private var lastBytes = 0L
    private var lastAt = 0L

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (isNetwork) bytes.addAndGet(bytesTransferred.toLong())
    }
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** 自上次调用以来的平均速度（字节 / 秒）。 */
    fun sample(nowMs: Long = System.currentTimeMillis()): Long {
        val total = bytes.get()
        val elapsed = nowMs - lastAt
        val speed = if (lastAt == 0L || elapsed <= 0) 0 else (total - lastBytes) * 1000 / elapsed
        lastBytes = total
        lastAt = nowMs
        return speed
    }
}

/** 文字字幕渲染器套一层：把播放位置减去字幕延迟再交给它（规范 §5.8.3：EXO 的字幕延迟拦截 render(positionUs)）。 */
@OptIn(UnstableApi::class)
private class DelayedTextRenderer(renderer: Renderer, private val delay: SubtitleDelay) : ForwardingRenderer(renderer) {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        super.render(positionUs - delay.delayUs, elapsedRealtimeUs)
    }
}

@OptIn(UnstableApi::class)
private class MyBoxRenderersFactory(
    context: Context,
    private val delay: SubtitleDelay,
    private val passthrough: Boolean,
) : DefaultRenderersFactory(context) {
    override fun buildTextRenderers(context: Context, output: TextOutput, outputLooper: Looper, extensionRendererMode: Int, out: ArrayList<Renderer>) {
        val start = out.size
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
        for (i in start until out.size) out[i] = DelayedTextRenderer(out[i], delay)
    }

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): AudioSink? {
        if (passthrough) return super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParameters)
        // 关掉直通：只报告 PCM 能力，杜比 / DTS 一律解码后输出
        return DefaultAudioSink.Builder(context)
            .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
            .build()
    }
}

/** 「软解」：同一格式里软件解码器排在前面（硬件解码器仍作兜底）。 */
@OptIn(UnstableApi::class)
private val SoftwareFirstSelector = MediaCodecSelector { mimeType, secure, tunneling ->
    MediaCodecUtil.getDecoderInfos(mimeType, secure, tunneling).sortedBy { if (it.softwareOnly) 0 else 1 }
}

/** 播放器的创建参数（变了就要重建播放器）。[platformOnly] = 「系统」内核：只用平台解码，不加载 FFmpeg 扩展渲染器。 */
data class EngineOptions(
    val decoder: DecoderMode = DecoderMode.Hardware,
    val audioPassthrough: Boolean = false,
    val platformOnly: Boolean = false,
)

@OptIn(UnstableApi::class)
class PlayerEngine(
    private val context: Context,
    private val client: OkHttpClient,
    options: EngineOptions,
) {
    val subtitleDelay = SubtitleDelay()
    val traffic = TrafficMeter()

    /** 给界面用的内核视图（切换 FSPlayer 时换掉的就是它）。 */
    val kernel: KernelPlayer by lazy { Media3KernelPlayer(this, player) }

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(
            MyBoxRenderersFactory(context, subtitleDelay, options.audioPassthrough)
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(
                    when {
                        // 「系统」内核：只用平台解码器，不加载 FFmpeg 扩展
                        options.platformOnly -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        // 软解时让 FFmpeg 音频渲染器优先（设备硬解器能打开却解不出声时也能兜住）；
                        // 直通时不能抢在直通前面，否则杜比 / DTS 又会被解成 PCM 输出
                        options.decoder == DecoderMode.Software && !options.audioPassthrough ->
                            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                        else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    },
                )
                .setMediaCodecSelector(if (options.decoder == DecoderMode.Software) SoftwareFirstSelector else MediaCodecSelector.DEFAULT),
        )
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        // 规范 §5.8.1 第 6 条：释放要设超时，停滞的电视硬解不至于拖住界面线程
        .setReleaseTimeoutMs(500)
        .setDetachSurfaceTimeoutMs(500)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build()
        .apply {
            // 字幕、音轨按中文优先自动选（设计稿 S10：内嵌轨优先国语）
            trackSelectionParameters = TrackSelectionParameters.Builder()
                .setPreferredAudioLanguages("zh", "cmn", "chi", "zho")
                .setPreferredTextLanguages("zh", "chi", "zho", "chs", "cht")
                .build()
            playWhenReady = true
        }

    /** 按什么定格式：站点给的 → 看内容 → 当成普通媒体文件。 */
    private enum class FormatGuess { Site, Content, File }

    /** 正在打开、还没播起来的内容；播起来之后就不再换格式。 */
    private var opening: PlayableMedia? = null
    private var guess = FormatGuess.Site
    private var sniffing: SniffingMediaSource? = null

    /** 刚才引发换格式重试的那个错误：已经在重新打开了，不往界面报。 */
    var retried: PlaybackException? = null
        private set

    /** 这次播放的去广告会话（见 [PlayableMedia.ad]）。 */
    private var ad: AdPlayback? = null

    /** 要定位到的原视频时间：列表还没看到、还不知道播放时间轴长什么样，等时间线出来再定位。 */
    @Volatile
    private var pendingSourceMs: Long? = null

    /** 播放时间轴上的位置 → 原视频时间轴（「彻底移除」广告后两边不同）。 */
    fun toSourcePosition(playMs: Long): Long = ad?.toSourceMs(playMs) ?: playMs

    /**
     * 现在看到的是原视频的哪一秒。还等着列表、没定位过去的那一小会儿，播放器自己报的是 0，
     * 这时就是要定位到的那一秒：紧接着又要重开（换去广告的方式）时才不会把这当成从头开始看。
     */
    fun sourcePosition(): Long = pendingSourceMs ?: toSourcePosition(player.currentPosition)

    /** 原视频时间轴上的位置 → 播放时间轴。 */
    fun toPlayPosition(sourceMs: Long): Long = ad?.toPlayMs(sourceMs) ?: sourceMs

    init {
        // 在界面的监听之前注册，先判断要不要重试
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                // 已经播起来了还等着定位：这份内容不是列表（没有删分片），直接按现在的时间轴定位
                if (playbackState == Player.STATE_READY) {
                    opening = null
                    seekPending()
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                // 起播时等着列表的那次定位：时间线有可能是列表还没取到时的占位，等列表看过了（「彻底移除」删了多少知道了）再定位
                if (ad?.report != null) seekPending()
            }

            override fun onPlayerError(error: PlaybackException) {
                val media = opening ?: return
                guess = nextGuess(media, error) ?: return
                retried = error
                AppLog.w("Player", "格式不对（${error.errorCodeName}），${if (guess == FormatGuess.Content) "按内容重新判断" else "当成普通媒体文件重试"}：${media.url}")
                start(media, pendingSourceMs ?: toSourcePosition(player.currentPosition))
            }
        })
    }

    /** 等着列表的那次定位（[pendingSourceMs]）：按这次会话的时间轴换算后定位。 */
    private fun seekPending() {
        val source = pendingSourceMs ?: return
        pendingSourceMs = null
        player.seekTo(toPlayPosition(source))
    }

    /** 认错格式时下一步怎么试；没有别的可试了返回 null。内容已经认出来的不再换。 */
    private fun nextGuess(media: PlayableMedia, error: PlaybackException): FormatGuess? = when {
        error.errorCode !in FORMAT_ERRORS || !isHttp(media.url) -> null
        guess == FormatGuess.Site -> FormatGuess.Content
        guess == FormatGuess.Content && sniffing?.kind == StreamSignature.Kind.Unknown && mimeOf(null, media.url) != null -> FormatGuess.File
        else -> null
    }

    /**
     * 打开 [media]；[keepPosition] 时从当前位置继续（换画质、加字幕）。
     *
     * 这是唯一把已经解析好的播放地址交给内置播放器的地方（点播、直播、回看都走这里，MediaItem 在 [mediaItem] 里拼）；
     * 播放前要再处理一次地址（例如磁力 / BT 先起本地流）就加在这里之前。外部播放器走 `ExternalPlayers.open`。
     */
    fun open(media: PlayableMedia, keepPosition: Boolean = false) {
        // 续播的位置按原视频时间算：换的可能是另一个会话（换集、换方式），两边的时间轴不一样长
        val position = if (keepPosition) toSourcePosition(player.currentPosition) else media.startPositionMs
        ad = media.ad?.takeIf { it.url == media.url }
        opening = media
        retried = null
        // 站点明确给了格式、或不是 http(s) 的，按给的来；其它先看内容再定
        guess = if (isHttp(media.url) && mimeOf(media.format, "") == null) FormatGuess.Content else FormatGuess.Site
        start(media, position)
    }

    /** [position] 是原视频时间轴上的位置。 */
    private fun start(media: PlayableMedia, position: Long) {
        player.setMediaSource(mediaSource(media), false)
        pendingSourceMs = null
        when {
            position <= 0 -> player.seekToDefaultPosition()
            // 列表还没经过数据源，「彻底移除」之后的时间轴还不知道：先从头开着，等时间线出来再定位
            ad != null && ad?.report == null && maybePlaylist(media) -> {
                pendingSourceMs = position
                player.seekToDefaultPosition()
            }
            else -> player.seekTo(toPlayPosition(position))
        }
        player.prepare()
        player.playWhenReady = true
    }

    /** 地址是不是可能是播放列表：是才值得等列表看过再定位（.mp4、.mkv 这些列表规则管不着，直接定位，免得先闪一下片头）。 */
    private fun maybePlaylist(media: PlayableMedia): Boolean {
        val mime = mimeOf(media.format, media.url)
        if (mime != null) return mime == MimeTypes.APPLICATION_M3U8
        val ext = media.url.substringBefore('#').substringBefore('?').substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext !in NOT_PLAYLIST
    }

    fun release() {
        player.release()
    }

    private fun mediaSource(media: PlayableMedia): MediaSource {
        val item = mediaItem(media)
        val dataSource = dataSourceFactory(media)
        sniffing = null
        return when (guess) {
            FormatGuess.Site -> mediaSource(media, item, dataSource)
            FormatGuess.File -> mediaSource(media, item.buildUpon().setMimeType(MimeTypes.VIDEO_UNKNOWN).build(), dataSource)
            FormatGuess.Content -> SniffingMediaSource(item, dataSource, hint = mimeOf(null, media.url)) { resolved, source ->
                mediaSource(media, resolved, source)
            }.also { sniffing = it }
        }
    }

    /** 格式已定（[item] 的 MIME 和地址），建对应的 MediaSource。 */
    private fun mediaSource(media: PlayableMedia, item: MediaItem, dataSource: DataSource.Factory): MediaSource {
        val local = requireNotNull(item.localConfiguration)
        if (Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType) != C.CONTENT_TYPE_HLS) {
            return mediaSourceFactory(media, dataSource).createMediaSource(item)
        }
        // 默认工厂造的 HLS 源会照列表里的 CODECS 直接定音视频轨；很多列表只写了视频编码（CODECS="avc1.640028,"），
        // 结果有画面没声音。关掉这个捷径，解析时也不按 CODECS 丢声音，轨道以切片里的实际内容为准
        val hls = HlsMediaSource.Factory(dataSource)
            .setExtractorFactory(ContentTracksHlsExtractorFactory())
            .setAllowChunklessPreparation(false)
            .setDrmSessionManagerProvider(drmProvider(media))
            .createMediaSource(item)
        return withSubtitles(hls, local.subtitleConfigurations, dataSource, media.ad)
    }

    /** 并入外挂字幕。默认工厂自己会做，但改不了它造的 HLS 源，所以 HLS 在这里照它的做法并。 */
    private fun withSubtitles(video: MediaSource, subtitles: List<MediaItem.SubtitleConfiguration>, dataSource: DataSource.Factory, ad: AdPlayback?): MediaSource {
        val parsers = DefaultSubtitleParserFactory()
        val sources = subtitles.mapNotNull { s ->
            val format = Format.Builder()
                .setSampleMimeType(s.mimeType)
                .setLanguage(s.language)
                .setSelectionFlags(s.selectionFlags)
                .setRoleFlags(s.roleFlags)
                .setLabel(s.label)
                .setId(s.id)
                .build()
            if (!parsers.supportsFormat(format)) return@mapNotNull null
            val parser = parsers.create(format)
            val used = if (ad == null) parser else RemappedSubtitleParser(parser, ad)
            ProgressiveMediaSource.Factory(dataSource, ExtractorsFactory { arrayOf(SubtitleExtractor(used, format)) })
                .createMediaSource(MediaItem.fromUri(s.uri))
        }
        return if (sources.isEmpty()) video else MergingMediaSource(video, *sources.toTypedArray())
    }

    private fun httpFactory(media: PlayableMedia): OkHttpDataSource.Factory {
        val headers = LinkedHashMap(media.headers)
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.also { headers.remove(it.key) }?.value
        return OkHttpDataSource.Factory(client)
            .setDefaultRequestProperties(headers)
            .setTransferListener(traffic)
            .apply { if (ua != null) setUserAgent(ua) }
    }

    private fun dataSourceFactory(media: PlayableMedia): DataSource.Factory {
        val base = DisguiseStrippingDataSource.Factory(httpFactory(media))
        // 有规则管这个地址才让列表经过去广告的数据源；别的源（Emby、WebDAV、本地文件）一点开销都没有
        val session = media.ad?.takeIf { it.url == media.url && it.wanted }
        val chain = if (session == null) base else AdFilterDataSource.Factory(base, session)
        return DefaultDataSource.Factory(context, chain)
    }

    private fun mediaSourceFactory(media: PlayableMedia, dataSource: DataSource.Factory): DefaultMediaSourceFactory {
        // TS 没有容器级时长，media3 靠读文件头尾的 PCR 算，默认只在结尾 112800 字节里找；
        // 4K 码率下几十毫秒的 PCR 间隔就超过这个窗口，找不到就没有总时长、也拖不了进度
        val extractors = DefaultExtractorsFactory().setTsExtractorTimestampSearchBytes(TS_DURATION_SEARCH_BYTES)
        return DefaultMediaSourceFactory(dataSource, extractors).apply { setDrmSessionManagerProvider(drmProvider(media)) }
    }

    private fun drmProvider(media: PlayableMedia): DrmSessionManagerProvider {
        val license = localClearKey(media.drm)
            ?: return DefaultDrmSessionManagerProvider().apply { setDrmHttpDataSourceFactory(httpFactory(media)) }
        return DrmSessionManagerProvider {
            DefaultDrmSessionManager.Builder()
                .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                .build(LocalMediaDrmCallback(license))
        }
    }

    private fun mediaItem(media: PlayableMedia): MediaItem {
        var uri = media.url
        var mime = mimeOf(media.format, media.url)
        // 规范 §5.10.1：内联 DASH（data:application/dash+xml;base64,…）写成临时文件再播
        if (uri.startsWith(INLINE_DASH, ignoreCase = true)) {
            val file = File(context.cacheDir, "inline.mpd")
            runCatching { file.writeBytes(Base64.decode(uri.substring(INLINE_DASH.length), Base64.DEFAULT)) }
            uri = Uri.fromFile(file).toString()
            mime = MimeTypes.APPLICATION_MPD
        }
        return MediaItem.Builder()
            .setUri(uri)
            .apply { if (mime != null) setMimeType(mime) }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(media.title)
                    .apply { media.artwork?.let { setArtworkUri(Uri.parse(it)) } }
                    .build(),
            )
            .setSubtitleConfigurations(
                media.subtitles.map { s ->
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.uri))
                        .setMimeType(s.mimeType)
                        .setLanguage(s.lang)
                        .setLabel(s.name)
                        .setSelectionFlags(
                            when (s.flag) {
                                1 -> C.SELECTION_FLAG_DEFAULT
                                2 -> C.SELECTION_FLAG_FORCED or C.SELECTION_FLAG_DEFAULT
                                else -> 0
                            },
                        )
                        .build()
                },
            )
            .apply { drmConfiguration(media.drm)?.let(::setDrmConfiguration) }
            .apply { if (media.live) setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(C.TIME_UNSET).build()) }
            .build()
    }

    private fun drmConfiguration(drm: Drm?): MediaItem.DrmConfiguration? {
        if (drm == null || drm.key.isBlank()) return null
        val uuid = when (drm.type.trim().lowercase()) {
            "widevine" -> C.WIDEVINE_UUID
            "playready" -> C.PLAYREADY_UUID
            "clearkey" -> C.CLEARKEY_UUID
            else -> return null
        }
        val builder = MediaItem.DrmConfiguration.Builder(uuid)
        if (localClearKey(drm) == null) {
            builder.setLicenseUri(drm.key.trim())
                .setForceDefaultLicenseUri(drm.forceKey)
                .setLicenseRequestHeaders(drm.headers)
        }
        return builder.build()
    }

    companion object {
        private const val INLINE_DASH = "data:application/dash+xml;base64,"

        /** 找 TS 首尾 PCR 的窗口（4 MiB）：按 100 ms 一个 PCR 算，够到约 335 Mbps 的片子。 */
        private const val TS_DURATION_SEARCH_BYTES = 4 shl 20

        /** 打开方式不对（而不是网络、解码的问题）时 Media3 报的错。 */
        private val FORMAT_ERRORS = setOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        )

        private fun isHttp(url: String) = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

        /** 一看就不是播放列表的后缀（地址里没有别的线索时按它算）。 */
        private val NOT_PLAYLIST = setOf(
            "mp4", "m4v", "mkv", "webm", "flv", "avi", "mov", "ts", "m2ts", "mpg", "mpeg", "wmv", "rmvb", "rm", "3gp",
            "mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "mpd", "iso",
        )

        /** 格式提示（`format` 或地址特征）→ Media3 MIME；认不出返回 null 交给 Media3 自己推断。 */
        fun mimeOf(format: String?, url: String): String? {
            val f = format?.trim()?.lowercase().orEmpty()
            val u = url.lowercase().substringBefore('#')
            return when {
                f.contains("mpegurl") || f.contains("m3u8") || f == "hls" -> MimeTypes.APPLICATION_M3U8
                f.contains("dash") || f.contains("mpd") -> MimeTypes.APPLICATION_MPD
                f.contains("rtsp") || u.startsWith("rtsp://") -> MimeTypes.APPLICATION_RTSP
                u.contains(".m3u8") || u.contains("m3u8?") || u.contains("type=m3u8") -> MimeTypes.APPLICATION_M3U8
                u.substringBefore('?').endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
                else -> null
            }
        }

        /**
         * 本地 ClearKey 密钥（不是许可证地址时）：`kid:key` 十六进制（多对用逗号分隔），或已经是 ClearKey JSON。
         * 返回 ClearKey 许可证 JSON（`{"keys":[{"kty":"oct","k","kid"}],"type":"temporary"}`）。
         */
        fun localClearKey(drm: Drm?): ByteArray? {
            if (drm == null || !drm.type.equals("clearkey", ignoreCase = true)) return null
            val key = drm.key.trim()
            if (key.startsWith("http://", true) || key.startsWith("https://", true)) return null
            if (key.startsWith("{")) return key.toByteArray()
            val pairs = key.split(',', ';', ' ').map(String::trim).filter { it.contains(':') }
            if (pairs.isEmpty()) return null
            val keys = pairs.joinToString(",") { pair ->
                val (kid, k) = pair.split(':', limit = 2)
                """{"kty":"oct","k":"${b64(hex(k))}","kid":"${b64(hex(kid))}"}"""
            }
            return """{"keys":[$keys],"type":"temporary"}""".toByteArray()
        }

        private fun hex(text: String): ByteArray {
            val clean = text.trim().removePrefix("0x")
            return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }

        private fun b64(bytes: ByteArray): String =
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}

/**
 * 外挂字幕的时间换到播放时间轴上（[AdPlayback.timeline]）。「彻底移除」广告后视频变短了，可字幕文件还是原视频的时间，
 * 不挪的话广告之后每一句都提前；整句落在被删掉的广告里的不输出。没删分片时原样交出去。
 */
@OptIn(UnstableApi::class)
private class RemappedSubtitleParser(private val inner: SubtitleParser, private val ad: AdPlayback) : SubtitleParser {
    override fun getCueReplacementBehavior(): Int = inner.cueReplacementBehavior

    override fun parse(data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
        inner.parse(data, offset, length, outputOptions, Consumer { cues -> remap(cues)?.let(output::accept) })
    }

    private fun remap(cues: CuesWithTiming): CuesWithTiming? {
        val timeline = ad.timeline
        if (timeline.identity) return cues
        val startMs = cues.startTimeUs / 1000
        val from = timeline.toPlayMs(startMs)
        val to = timeline.toPlayMs(startMs + cues.durationUs / 1000)
        if (to <= from) return null
        return CuesWithTiming(cues.cues, from * 1000, (to - from) * 1000)
    }
}

/** 在主线程上延迟执行（播放器回调里用）。 */
internal val mainHandler = Handler(Looper.getMainLooper())
