package com.github.mytv.box.ui.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.text.SubtitleParser

/**
 * 列表的 CODECS 只写了视频编码时，照样解析切片里的声音。
 *
 * 官方解析器见 CODECS 里没有 AAC，就把 TS 切片里的 AAC 轨丢掉，结果有画面没声音。很多站点的列表都只写
 * `CODECS="avc1.640028,"`，所以没写音频编码时不把 CODECS 传下去，以切片实际内容为准。
 */
@OptIn(UnstableApi::class)
class ContentTracksHlsExtractorFactory(private val delegate: HlsExtractorFactory = DefaultHlsExtractorFactory()) : HlsExtractorFactory {
    override fun createExtractor(
        uri: Uri,
        format: Format,
        muxedCaptionFormats: List<Format>?,
        timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>,
        sniffingExtractorInput: ExtractorInput,
        playerId: PlayerId,
    ): HlsMediaChunkExtractor {
        val actual = if (MimeTypes.getAudioMediaMimeType(format.codecs) == null) format.buildUpon().setCodecs(null).build() else format
        return delegate.createExtractor(uri, actual, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId)
    }

    // 接口的默认实现什么都不做，要逐个转给真正的工厂
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory) =
        apply { delegate.setSubtitleParserFactory(subtitleParserFactory) }

    @Suppress("DEPRECATION")
    override fun experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction: Boolean) =
        apply { delegate.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction) }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int) =
        apply { delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies) }

    override fun getOutputTextFormat(sourceFormat: Format): Format = delegate.getOutputTextFormat(sourceFormat)
}
