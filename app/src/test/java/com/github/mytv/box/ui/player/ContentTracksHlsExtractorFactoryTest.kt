package com.github.mytv.box.ui.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.ExtractorInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ContentTracksHlsExtractorFactoryTest {
    private class Recorder : HlsExtractorFactory {
        lateinit var format: Format

        override fun createExtractor(
            uri: Uri,
            format: Format,
            muxedCaptionFormats: List<Format>?,
            timestampAdjuster: TimestampAdjuster,
            responseHeaders: Map<String, List<String>>,
            sniffingExtractorInput: ExtractorInput,
            playerId: PlayerId,
        ): HlsMediaChunkExtractor {
            this.format = format
            return DefaultHlsExtractorFactory()
                .createExtractor(uri, format, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId)
        }
    }

    /** 列表写了 [codecs] 时，真正交给解析器的 CODECS。 */
    private fun passed(codecs: String?): String? {
        val recorder = Recorder()
        val empty = DefaultExtractorInput(DataReader { _, _, _ -> C.RESULT_END_OF_INPUT }, 0, 0)
        ContentTracksHlsExtractorFactory(recorder).createExtractor(
            Uri.parse("http://a/1.ts"), Format.Builder().setCodecs(codecs).setHeight(720).build(), null,
            TimestampAdjuster(0), emptyMap(), empty, PlayerId.UNSET,
        )
        assertEquals(720, recorder.format.height)
        return recorder.format.codecs
    }

    @Test
    fun `没写音频编码时不传 CODECS，切片里的声音不会被丢掉`() {
        assertNull(passed("avc1.640028,"))
        assertNull(passed("avc1.640028"))
        assertNull(passed(null))
    }

    @Test
    fun `写了音频编码的照原样传`() {
        assertEquals("avc1.640028,mp4a.40.2", passed("avc1.640028,mp4a.40.2"))
        assertEquals("mp4a.40.2", passed("mp4a.40.2"))
    }
}
