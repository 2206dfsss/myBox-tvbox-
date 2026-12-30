package com.github.mytv.box.tvbox.adblock

/** 测试里拼 HLS 列表：一组一组地加，每组同一主机同一目录、每片一样长。 */
internal class PlaylistBuilder {
    val lines = ArrayList<String>()
    private var seq = 0

    fun header(vararg lines: String) = apply { this.lines += lines }

    fun raw(vararg lines: String) = apply { this.lines += lines }

    /** 一组分片。[discontinuous] = 前面加 `#EXT-X-DISCONTINUITY`。 */
    fun group(
        count: Int,
        duration: Double = 9.6,
        directory: String = CONTENT,
        discontinuous: Boolean = false,
        tags: List<String> = emptyList(),
        file: (Int) -> String = { "seg%05d.ts".format(it) },
    ) = apply {
        repeat(count) {
            if (it == 0 && discontinuous) this.lines += "#EXT-X-DISCONTINUITY"
            if (it == 0) this.lines += tags
            this.lines += "#EXTINF:$duration,"
            this.lines += directory + file(seq++)
        }
    }

    fun build() = lines.joinToString("\n", postfix = "\n")

    companion object {
        const val URL = "https://vip.lz-cdn2.com/20240101/12345/index.m3u8"
        const val CONTENT = "https://v.cdnlz.com/video/"
        const val AD = "https://ad.lz-cdn.net/ad/"

        /** 配置里常见的写法：不连续 → 6.433333 的片 → 下一个不连续。 */
        const val LZ_HEAD_AD = "#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6.433333,[\\s\\S]*?#EXT-X-DISCONTINUITY"

        /** 只认「6.433333 的片一直到下一个不连续」。 */
        const val LZ_AD = "#EXTINF:6\\.433333,[\\s\\S]*?#EXT-X-DISCONTINUITY"

        /** 一集正常的片子：正片 40 片，每片 9.6 秒。 */
        fun plain(count: Int = 40, duration: Double = 9.6) = PlaylistBuilder().header("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:10", "#EXT-X-MEDIA-SEQUENCE:0", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(count, duration).raw("#EXT-X-ENDLIST").build()

        /**
         * 片头一段跨域广告（量子那类资源站）：广告 2 片 → 不连续 → 正片 40 片。
         * 开头直接是广告，前面没有标记；[marked] = 广告前面也带一个不连续标记的写法。
         * 默认广告在 0–12.87 秒（序号 0–1），正片从序号 2 开始。
         */
        fun withHeadAd(content: Int = 40, adCount: Int = 2, adDuration: Double = 6.433333, marked: Boolean = false) = PlaylistBuilder()
            .header("#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:10", "#EXT-X-MEDIA-SEQUENCE:0", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(adCount, adDuration, AD, discontinuous = marked)
            .group(content, discontinuous = true)
            .raw("#EXT-X-ENDLIST").build()

        /** 片中一段广告：正片 20 片 → 不连续 → 广告 → 不连续 → 正片 20 片。默认广告在 192–207 秒（序号 20–22）。 */
        fun withMidAd(adCount: Int = 3, adDuration: Double = 5.0, directory: String = AD) = PlaylistBuilder()
            .header("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(20).group(adCount, adDuration, directory, discontinuous = true)
            .group(20, discontinuous = true).raw("#EXT-X-ENDLIST").build()

        /** 片尾一段广告：正片 30 片（0–288 秒）→ 不连续 → 广告 2 片 15 秒（序号 30–31）。 */
        fun withTailAd() = PlaylistBuilder()
            .header("#EXTM3U", "#EXT-X-TARGETDURATION:10", "#EXT-X-PLAYLIST-TYPE:VOD")
            .group(30).group(2, 15.0, AD, discontinuous = true).raw("#EXT-X-ENDLIST").build()
    }
}
