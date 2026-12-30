package com.github.mytv.box.tvbox.sniff

/**
 * 按开头字节判断一个地址返回的到底是什么流，不看扩展名和 Content-Type（纯函数，播放内核调用）。
 *
 * 采集站常把 HLS 列表伪装成 `.png`、`.css` 或干脆没有扩展名，爬虫的本地代理地址（`/proxy?do=…`）更是什么都看不出来；
 * 播放器只按地址猜格式就会把它们当普通视频文件打开，报「格式不支持」。
 * 切片也有同样的伪装：真正的 TS 前面拼一张小图片，见 [payloadOffset]。
 */
object StreamSignature {

    enum class Kind {
        /** `#EXTM3U` 播放列表。 */
        Hls,

        /** DASH 清单（`<MPD`）。 */
        Dash,

        /** 认得出的媒体文件（MP4、MKV、FLV、TS、MP3……）。 */
        Container,

        /** 看不出来：网页、加密内容、不认识的格式。 */
        Unknown,
    }

    /** [detect] 建议读的开头字节数：够放下 DASH 清单前面的 XML 声明和注释。 */
    const val PEEK_BYTES = 4096

    /** [payloadOffset] 最多往后找这么远：用来伪装的图片一般只有几十字节到几 KB。 */
    const val MAX_DISGUISE_BYTES = 64 * 1024

    /** [looksLikeImage] 需要的字节数。 */
    const val IMAGE_MAGIC_BYTES = 12

    private const val TS_PACKET = 188
    private const val HLS_HEADER = "#EXTM3U"

    /** MP4 顶层 box：文件开头出现其中之一就是 MP4 / fMP4。 */
    private val MP4_BOXES = setOf("ftyp", "styp", "moov", "moof", "mdat", "sidx", "free", "skip", "wide", "emsg", "prft")

    /** 伪装图片后面跟着的 MP4 只认这几种，`free`、`mdat` 这类短词在图片数据里容易撞上。 */
    private val MP4_START_BOXES = setOf("ftyp", "styp", "moof")

    fun detect(bytes: ByteArray, length: Int = bytes.size): Kind {
        val end = length.coerceIn(0, bytes.size)
        val start = skipBlank(bytes, end)
        if (start >= end) return Kind.Unknown
        if (matches(bytes, end, start, HLS_HEADER)) return Kind.Hls
        if (bytes[start] == '<'.code.toByte()) {
            return if (String(bytes, start, end - start, Charsets.ISO_8859_1).contains("<MPD")) Kind.Dash else Kind.Unknown
        }
        return if (isContainer(bytes, end)) Kind.Container else Kind.Unknown
    }

    /** 开头是不是图片（PNG / JPEG / GIF / BMP / WebP）。 */
    fun looksLikeImage(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val end = length.coerceIn(0, bytes.size)
        return hex(bytes, end, 0, 0x89, 0x50, 0x4E, 0x47) ||
            hex(bytes, end, 0, 0xFF, 0xD8, 0xFF) ||
            matches(bytes, end, 0, "GIF8") ||
            matches(bytes, end, 0, "BM") ||
            matches(bytes, end, 0, "RIFF") && matches(bytes, end, 8, "WEBP")
    }

    /**
     * 开头是伪装用的图片时，真正内容（TS、fMP4 或 HLS 列表）从第几个字节开始；
     * 不是图片，或者图片后面找不到媒体内容（就是一张真图、或内容加了密）时返回 0，调用方原样使用。
     */
    fun payloadOffset(bytes: ByteArray, length: Int = bytes.size): Int {
        val end = length.coerceIn(0, bytes.size)
        if (!looksLikeImage(bytes, end)) return 0
        for (i in 2 until end) {
            when (bytes[i]) {
                0x47.toByte() -> if (isTsAt(bytes, end, i)) return i
                '#'.code.toByte() -> if (matches(bytes, end, i, HLS_HEADER)) return i
                // box 的前 4 字节是长度，合法的起始 box 都远小于 16 MB，所以最高字节一定是 0
                0.toByte() -> if (boxType(bytes, end, i) in MP4_START_BOXES) return i
            }
        }
        return 0
    }

    private fun isContainer(b: ByteArray, end: Int): Boolean =
        boxType(b, end, 0) in MP4_BOXES ||
            hex(b, end, 0, 0x1A, 0x45, 0xDF, 0xA3) || // Matroska / WebM
            matches(b, end, 0, "FLV") ||
            matches(b, end, 0, "ID3") ||
            matches(b, end, 0, "OggS") ||
            matches(b, end, 0, "fLaC") ||
            matches(b, end, 0, "RIFF") ||
            hex(b, end, 0, 0x00, 0x00, 0x01, 0xBA) || // MPEG-PS
            hex(b, end, 0, 0x0B, 0x77) || // AC-3
            end >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0 && b[1] != 0xFF.toByte() || // ADTS / MP3
            isTsAt(b, end, 0) || isTsAt(b, end, 4, 192)

    /** 从 [at] 起连续几个包头都是 0x47。至少要看到 3 个，看得到的（最多 5 个）必须全对。 */
    private fun isTsAt(b: ByteArray, end: Int, at: Int, packet: Int = TS_PACKET): Boolean {
        if (at + packet * 2 >= end) return false
        for (n in 0 until 5) {
            val i = at + packet * n
            if (i >= end) break
            if (b[i] != 0x47.toByte()) return false
        }
        return true
    }

    private fun boxType(b: ByteArray, end: Int, at: Int): String =
        if (at + 8 <= end) String(b, at + 4, 4, Charsets.ISO_8859_1) else ""

    private fun skipBlank(b: ByteArray, end: Int): Int {
        var i = if (hex(b, end, 0, 0xEF, 0xBB, 0xBF)) 3 else 0
        while (i < end && (b[i].toInt() == 0x20 || b[i].toInt() in 0x09..0x0D)) i++
        return i
    }

    private fun matches(b: ByteArray, end: Int, at: Int, text: String): Boolean {
        if (at + text.length > end) return false
        for (i in text.indices) if (b[at + i] != text[i].code.toByte()) return false
        return true
    }

    private fun hex(b: ByteArray, end: Int, at: Int, vararg values: Int): Boolean {
        if (at + values.size > end) return false
        for (i in values.indices) if (b[at + i] != values[i].toByte()) return false
        return true
    }
}
