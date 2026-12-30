package com.github.mytv.box.tvbox.sniff

import com.github.mytv.box.tvbox.sniff.StreamSignature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSignatureTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** [packets] 个 TS 包：包头 0x47，其余填 [fill]。 */
    private fun ts(packets: Int = 8, fill: Int = 0x11) =
        ByteArray(188 * packets) { if (it % 188 == 0) 0x47 else fill.toByte() }

    private val png = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(200) { (it * 7).toByte() }
    private val mp4 = bytes(0, 0, 0, 0x18) + "ftypisom".toByteArray() + ByteArray(64)

    @Test
    fun playlistsByContent() {
        assertEquals(Kind.Hls, StreamSignature.detect("#EXTM3U\n#EXT-X-VERSION:3".toByteArray()))
        assertEquals(Kind.Hls, StreamSignature.detect("\uFEFF\r\n #EXTM3U\n".toByteArray()))
        assertEquals(Kind.Dash, StreamSignature.detect("<?xml version=\"1.0\"?>\n<!-- x --><MPD xmlns=\"\">".toByteArray()))
        assertEquals(Kind.Unknown, StreamSignature.detect("<!DOCTYPE html><html>#EXTM3U</html>".toByteArray()))
        assertEquals(Kind.Unknown, StreamSignature.detect("{\"code\":1}".toByteArray()))
        assertEquals(Kind.Unknown, StreamSignature.detect(ByteArray(0)))
    }

    @Test
    fun containersByContent() {
        assertEquals(Kind.Container, StreamSignature.detect(mp4))
        assertEquals(Kind.Container, StreamSignature.detect(ts()))
        assertEquals(Kind.Container, StreamSignature.detect(bytes(0x1A, 0x45, 0xDF, 0xA3) + ByteArray(20)))
        assertEquals(Kind.Container, StreamSignature.detect("FLV".toByteArray() + ByteArray(20)))
        assertEquals(Kind.Container, StreamSignature.detect("ID3".toByteArray() + ByteArray(20)))
        // 只看有效长度，后面的是上次留下的脏数据
        assertEquals(Kind.Unknown, StreamSignature.detect(mp4, 3))
    }

    @Test
    fun disguisePrefixIsLocated() {
        assertEquals(png.size, StreamSignature.payloadOffset(png + ts()))
        assertEquals(png.size, StreamSignature.payloadOffset(png + mp4))
        assertEquals(png.size, StreamSignature.payloadOffset(png + "#EXTM3U\n#EXTINF:1,".toByteArray()))
        val jpg = bytes(0xFF, 0xD8, 0xFF, 0xE0) + ByteArray(5000) { 0x22 }
        assertEquals(jpg.size, StreamSignature.payloadOffset(jpg + ts()))
        val gif = "GIF89a".toByteArray() + ByteArray(37)
        assertEquals(gif.size, StreamSignature.payloadOffset(gif + ts()))
    }

    @Test
    fun realImagesAndPlainMediaAreLeftAlone() {
        assertEquals(0, StreamSignature.payloadOffset(png + ByteArray(4000) { (it * 31).toByte() }))
        assertEquals(0, StreamSignature.payloadOffset(ts()))
        assertEquals(0, StreamSignature.payloadOffset(mp4))
        assertEquals(0, StreamSignature.payloadOffset(ByteArray(0)))
        // 孤零零一个 0x47 不算 TS
        assertEquals(0, StreamSignature.payloadOffset(png + bytes(0x47) + ByteArray(1000)))
        assertTrue(StreamSignature.looksLikeImage(png))
        assertFalse(StreamSignature.looksLikeImage("RIFF....AVI ".toByteArray()))
    }
}
