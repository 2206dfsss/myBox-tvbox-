package com.github.mytv.box.tvbox.adblock

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// ---------------------------------------------------------------------------------------------
// HLS 媒体列表的结构化解析（去广告用）。只读出分片和每个分片前面的标签，不碰播放：
// 分析（[HlsAdAnalyzer]）、删分片（[HlsCleaner]）和归纳规则（[HlsRuleLearner]）都建立在它上面。
// ---------------------------------------------------------------------------------------------

/** 一个媒体分片：它自己那一行，加上它前面、属于它的标签行。 */
class HlsSegment(
    /** 序号，从 0 起。 */
    val index: Int,
    /** 分片地址那一行在 [HlsPlaylist.lines] 里的位置。 */
    val line: Int,
    /** 上一个分片地址之后、本地址之前的行（`#EXTINF`、`#EXT-X-DISCONTINUITY`、`#EXT-X-KEY`…），不含空行。 */
    val leading: List<String>,
    /** 分片地址那一行（去掉首尾空白）。 */
    val uri: String,
    /** 解析成绝对地址的分片地址；解析不了时等于 [uri]。 */
    val url: String,
    /** `#EXTINF` 的时长，秒；没有时为 0。 */
    val durationSec: Double,
    /** 在原列表时间轴上的起点，秒。 */
    val startSec: Double,
) {
    val endSec: Double get() = startSec + durationSec

    /** 前面有 `#EXT-X-DISCONTINUITY`：这里开始新的一段。 */
    val startsDiscontinuity: Boolean = leading.any { it.startsWith("#EXT-X-DISCONTINUITY") }

    /** 这一组里声明了新的密钥 / 初始化段；删掉它之后，后面还在沿用的要补回来。 */
    val declaresKey: Boolean = leading.any { it.startsWith("#EXT-X-KEY") }
    val declaresMap: Boolean = leading.any { it.startsWith("#EXT-X-MAP") }

    val host: String? = url.toHttpUrlOrNull()?.host

    /** 地址的目录部分（不含查询串）。同一主机下目录变了也当作另一段。 */
    val directory: String = url.substringBefore('#').substringBefore('?').substringBeforeLast('/', "")

    /** 地址的路径，数字换成 `#`（给模型和规则归纳看；不带主机、不带查询串）。 */
    val pathPattern: String = pathOf(url).replace(DIGITS, "#")

    private companion object {
        val DIGITS = Regex("\\d+")

        /** http(s) 地址取路径；别的协议（rtmp、rtsp…）解析不了，就取主机之后的部分。 */
        fun pathOf(url: String): String =
            url.toHttpUrlOrNull()?.encodedPath
                ?: url.substringBefore('#').substringBefore('?').substringAfter('/', "").ifEmpty { "/" }
    }
}

/** 解析出来的播放列表。[text] 是规范化后的全文（换行统一成 LF、去掉空行）。 */
class HlsPlaylist internal constructor(
    /** 规范化后的全部行。 */
    val lines: List<String>,
    /** 第一个分片之前的行：列表头、以及沿用到底的密钥和初始化段。 */
    val header: List<String>,
    val segments: List<HlsSegment>,
    /** 最后一个分片地址之后的行（`#EXT-X-ENDLIST` 等）。 */
    val trailer: List<String>,
    /** 列表自己的地址；相对地址按它解析。 */
    val baseUrl: String,
    val isMaster: Boolean,
    /** 不适合改写的结构（字节范围、低延迟分片…）的标签；null 表示可以改写。 */
    val unsupported: String?,
) {
    /** 每一行在 [text] 里的起始偏移。 */
    private val offsets: IntArray = IntArray(lines.size)

    /** 每个分片地址那一行在 [text] 里的起始偏移（按序号，递增）。 */
    private val uriOffsets: IntArray = IntArray(segments.size)

    /** 规范化后的全文：逐行拼接，LF 结尾。 */
    val text: String = lines.joinToString("\n", postfix = "\n")

    val hasEndList: Boolean = lines.any { it.startsWith("#EXT-X-ENDLIST") }

    /** 有分片的媒体列表（不是主列表；主列表里的地址是各个码率的子列表，不算分片）。 */
    val isMedia: Boolean get() = segments.isNotEmpty()

    /** 点播：有分片、有结束标记、没有不能改写的结构。直播和低延迟列表不算。 */
    val isVod: Boolean get() = isMedia && hasEndList && unsupported == null

    /** 全部分片的时长之和，秒。 */
    val totalSec: Double = segments.sumOf { it.durationSec }

    val host: String? get() = baseUrl.toHttpUrlOrNull()?.host

    /** 各主机上的分片时长，秒。 */
    val hostSeconds: Map<String, Double> =
        segments.filter { it.durationSec > 0 }.groupBy { it.host ?: "" }.mapValues { (_, list) -> list.sumOf { it.durationSec } }

    /** 时长最长的分片主机（正片多半在它上面）；没有分片时为 null。 */
    val mainHost: String? = hostSeconds.maxByOrNull { it.value }?.key?.takeIf { it.isNotEmpty() }

    /** 这一集里出现过的主机（列表自己的和分片的）。 */
    val hosts: Set<String> = buildSet {
        host?.let(::add)
        segments.forEach { it.host?.let(::add) }
    }

    /** [timeSec] 所在的分片；结尾之后算最后一片（播放器报的总时长常常比列表长一点），负数时为 null。 */
    fun segmentAt(timeSec: Double): HlsSegment? {
        if (segments.isEmpty() || timeSec < 0) return null
        var low = 0
        var high = segments.size - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (segments[mid].startSec <= timeSec) low = mid else high = mid - 1
        }
        val found = segments[low]
        return found.takeIf { timeSec < found.endSec || low == segments.lastIndex }
    }

    /** [from] 到 [to]（原列表时间轴，秒）覆盖的分片序号范围；有负数时返回 null。 */
    fun segmentRange(from: Double, to: Double): IntRange? {
        val first = segmentAt(from) ?: return null
        val last = segmentAt(to) ?: return null
        return minOf(first.index, last.index)..maxOf(first.index, last.index)
    }

    /** 地址那一行落在文字 [start], [end]) 里的分片序号。 */
    internal fun segmentsIn(start: Int, end: Int): List<Int> {
        var low = 0
        var high = uriOffsets.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (uriOffsets[mid] < start) low = mid + 1 else high = mid
        }
        val out = ArrayList<Int>()
        var i = low
        while (i < uriOffsets.size && uriOffsets[i] < end) {
            out += i
            i++
        }
        return out
    }

    init {
        var at = 0
        for (i in lines.indices) {
            offsets[i] = at
            at += lines[i].length + 1
        }
        segments.forEachIndexed { i, s -> uriOffsets[i] = offsets[s.line] }
    }
}

object HlsPlaylistParser {
    /** 超过这么多行就不分析（耗时和内存都不可控）。 */
    const val MAX_LINES = 20_000

    /** 改了会出问题的结构；有这些标签的列表只能原样播放。 */
    private val UNSUPPORTED = listOf(
        "#EXT-X-BYTERANGE", "#EXT-X-PART", "#EXT-X-SKIP", "#EXT-X-PRELOAD-HINT", "#EXT-X-GAP", "#EXT-X-I-FRAMES-ONLY",
        "#EXT-X-CONTENT-STEERING", "#EXT-X-SERVER-CONTROL", "#EXT-X-RENDITION-REPORT",
    )

    /** 开头这些字是不是播放列表（前面允许 BOM 和空白）。 */
    fun looksLikePlaylist(head: String): Boolean = head.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")

    /**
     * 规范化成逐行的列表：CRLF → LF，去掉 BOM、行首尾空白和空行。
     * 开头不是 `#EXTM3U`、或者行数超过 [MAX_LINES] 时返回 null。
     */
    fun lines(text: String): List<String>? {
        if (!looksLikePlaylist(text.substring(0, minOf(text.length, 64)))) return null
        val body = text.removePrefix("\uFEFF")
        val out = ArrayList<String>(minOf(body.length / 40 + 8, MAX_LINES + 1))
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (out.size == MAX_LINES) return null
            out += line
        }
        return out
    }

    /** 解析列表。不是播放列表、或行数超限时返回 null。 */
    fun parse(text: String, baseUrl: String = ""): HlsPlaylist? = lines(text)?.let { parse(it, baseUrl) }

    fun parse(lines: List<String>, baseUrl: String): HlsPlaylist {
        val base = baseUrl.toHttpUrlOrNull()
        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF") }
        // 按标签名整个比：`#EXT-X-PART-INF` 只是声明，不影响改写，不能被 `#EXT-X-PART` 捎带上
        fun isTag(line: String, tag: String) = line.startsWith(tag) && (line.length == tag.length || line[tag.length] == ':')
        val unsupported = UNSUPPORTED.firstOrNull { tag -> lines.any { isTag(it, tag) } }
        // 第一个分片的标签组从第一个 `#EXT-X-DISCONTINUITY` / `#EXTINF` / 地址行开始，之前的都算列表头
        val boundary = lines.indexOfFirst { !it.startsWith("#") || it.startsWith("#EXTINF") || it.startsWith("#EXT-X-DISCONTINUITY") }
        val start = if (boundary < 0) lines.size else boundary
        val header = lines.subList(0, start).toList()
        val segments = ArrayList<HlsSegment>()
        var pending = ArrayList<String>()
        var at = 0.0
        for (i in start until lines.size) {
            val line = lines[i]
            if (line.startsWith("#")) {
                pending += line
                continue
            }
            // 主列表里的地址是各个码率的子列表，不是分片
            if (isMaster) {
                pending = ArrayList()
                continue
            }
            val duration = pending.lastOrNull { it.startsWith("#EXTINF") }?.let(::durationOf) ?: 0.0
            val url = base?.resolve(line)?.toString() ?: line
            segments += HlsSegment(segments.size, i, pending, line, url, duration, at)
            at += duration
            pending = ArrayList()
        }
        return HlsPlaylist(lines, header, segments, pending, baseUrl, isMaster, unsupported)
    }

    /** `#EXTINF:6.433333,标题` 里的时长；认不出按 0。 */
    internal fun durationOf(line: String): Double =
        line.substringAfter(':', "").substringBefore(',').trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: 0.0
}
