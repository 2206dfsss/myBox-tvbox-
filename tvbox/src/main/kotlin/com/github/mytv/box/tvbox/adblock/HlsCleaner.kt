package com.github.mytv.box.tvbox.adblock

import java.util.Locale
import kotlin.math.abs

/** 「彻底移除」之后两边时间轴的换算（毫秒）。[cuts] 是原列表里被删掉的区间，按顺序、不重叠。 */
class AdTimeline(cuts: List<LongRange>) {
    private val cuts: List<LongRange> = cuts.filter { !it.isEmpty() }.sortedBy { it.first }

    /** 没删任何东西：两边一样。 */
    val identity: Boolean get() = this.cuts.isEmpty()

    /** 播放时间轴（删掉广告后）上的位置 → 原列表时间轴。 */
    fun toSourceMs(playMs: Long): Long {
        var shift = 0L
        for (cut in this.cuts) {
            if (playMs < cut.first - shift) break
            shift += cut.last + 1 - cut.first
        }
        return playMs + shift
    }

    /** 原列表时间轴上的位置 → 播放时间轴；落在被删掉的区间里时，算作紧接着的那一帧。 */
    fun toPlayMs(sourceMs: Long): Long {
        var shift = 0L
        for (cut in this.cuts) {
            if (sourceMs < cut.first) break
            shift += cut.last + 1 - cut.first
            if (sourceMs <= cut.last) return cut.last + 1 - shift
        }
        return sourceMs - shift
    }
}

/**
 * 从媒体列表里删掉分片（「彻底移除」模式）。
 *
 * 删一个分片就是连它前面的标签一起拿掉，但有四样东西要替后面的正片想着：
 * - 不连续标记：正片前面那个 `#EXT-X-DISCONTINUITY` 可能长在广告上。删掉广告之后，接缝处如果后面没有标记，
 *   要补一个——否则时间戳突然跳一大截，播放器会当成损坏；
 * - 密钥和初始化段：`#EXT-X-KEY` / `#EXT-X-MAP` 管的是它后面直到下一个同类标签的所有分片。删掉的那组里如果有，
 *   下一段正片自己又没重新声明，就把当前生效的那一行补回去；
 * - 加密向量的算法：`#EXT-X-KEY` 没写 `IV` 时，解密向量是按分片序号算的。片头的广告删掉之后把列表头的
 *   `#EXT-X-MEDIA-SEQUENCE` 加上同样的数，后面的序号就不变；片中删掉的没法这样补，后面的每一片都要把 IV 写成明码；
 * - 列表头（`#EXT-X-VERSION`…）和结尾（`#EXT-X-ENDLIST`）原样保留。
 *
 * 拼完会重新解析一遍核对（分片、时长、每一片生效的密钥）；对不上就返回 null，调用方用原列表。
 */
object HlsCleaner {
    class Result(val text: String, val removedCount: Int, val removedSec: Double)

    fun remove(playlist: HlsPlaylist, marked: Iterable<Int>): Result? {
        if (!playlist.isVod) return null
        val drop = marked.filter { it in playlist.segments.indices }.toHashSet()
        if (drop.isEmpty() || drop.size == playlist.segments.size) return null
        val kept = playlist.segments.filter { it.index !in drop }

        val header = playlist.header.toMutableList()
        val mediaSequence = mediaSequenceOf(playlist.header)
        val body = ArrayList<String>(playlist.lines.size)
        // 现在生效的密钥 / 初始化段（列表头里的，或者前面留下的）
        var keyLine = playlist.header.lastOrNull { it.startsWith("#EXT-X-KEY") }
        var mapLine = playlist.header.lastOrNull { it.startsWith("#EXT-X-MAP") }
        var droppedKey = false
        var droppedMap = false
        var removedSinceKept = false
        var keptAny = false
        /** 到这一片为止删掉了几片。 */
        var droppedSoFar = 0
        /** 第一片留下的正片前面删掉了几片。 */
        var headDropped = -1
        for (s in playlist.segments) {
            val key = s.leading.firstOrNull { it.startsWith("#EXT-X-KEY") }
            val map = s.leading.firstOrNull { it.startsWith("#EXT-X-MAP") }
            if (s.index in drop) {
                key?.let { keyLine = it; droppedKey = true }
                map?.let { mapLine = it; droppedMap = true }
                removedSinceKept = true
                droppedSoFar++
                continue
            }
            val seam = removedSinceKept
            removedSinceKept = false
            if (headDropped < 0) headDropped = droppedSoFar
            // 这一片的序号比原来往前挪了几位（片头那一段已经用 MEDIA-SEQUENCE 补回来了）
            val shifted = droppedSoFar - headDropped
            // 1) 不连续标记。最前面一片前面的标记没有可断的上下文：片头广告删掉之后，正片自己那个标记也不留
            if (keptAny) {
                val markers = s.leading.filter { it.startsWith("#EXT-X-DISCONTINUITY") }
                if (seam && markers.isEmpty()) body += "#EXT-X-DISCONTINUITY"
                body += markers
            }
            // 2) 密钥：自己声明的用它自己的；被删的一组声明过、它自己没有的，把现在生效的那一行补回去。
            //    序号挪了位、密钥又没写 IV 的，把这一片的 IV 写成明码（见类说明）
            val effectiveKey = key ?: keyLine?.takeIf { (seam && droppedKey) || (shifted > 0 && implicitIv(it)) }
            if (effectiveKey != null) {
                body += if (shifted > 0 && implicitIv(effectiveKey)) explicitIv(effectiveKey, mediaSequence + s.index) else effectiveKey
            }
            // 3) 初始化段：同密钥
            (map ?: mapLine?.takeIf { seam && droppedMap })?.let(body::add)
            droppedKey = false
            droppedMap = false
            key?.let { keyLine = it }
            map?.let { mapLine = it }
            body += s.leading.filterNot { it.startsWith("#EXT-X-DISCONTINUITY") || it.startsWith("#EXT-X-KEY") || it.startsWith("#EXT-X-MAP") }
            body += s.uri
            keptAny = true
        }
        if (headDropped > 0) {
            val line = "$MEDIA_SEQUENCE_TAG:${mediaSequence + headDropped}"
            val at = header.indexOfFirst { it.startsWith(MEDIA_SEQUENCE_TAG) }
            if (at >= 0) header[at] = line else header.add(minOf(1, header.size), line)
        }
        val text = (header + body + playlist.trailer).joinToString("\n", postfix = "\n")
        val removedSec = playlist.segments.filter { it.index in drop }.sumOf { it.durationSec }
        return Result(text, drop.size, removedSec).takeIf { validates(playlist, text, kept) }
    }

    private const val MEDIA_SEQUENCE_TAG = "#EXT-X-MEDIA-SEQUENCE"

    /** 加密的密钥（`METHOD=AES-128`、`SAMPLE-AES`、`SAMPLE-AES-CTR`）。 */
    private val ENCRYPTED = Regex("METHOD=(?:AES-128|SAMPLE-AES(?:-CTR)?)")

    /** 列表头里的 `#EXT-X-MEDIA-SEQUENCE`；没写时为 0。 */
    private fun mediaSequenceOf(header: List<String>): Long =
        header.firstOrNull { it.startsWith(MEDIA_SEQUENCE_TAG) }?.substringAfter(':', "")?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

    /** 密钥没写 IV：解密向量按分片序号算，序号一变就对不上。 */
    private fun implicitIv(keyLine: String) = ENCRYPTED.containsMatchIn(keyLine) && !keyLine.contains("IV=")

    private fun explicitIv(keyLine: String, sequence: Long) = keyLine + ",IV=0x" + String.format(Locale.ROOT, "%032x", sequence)

    private fun validates(original: HlsPlaylist, text: String, kept: List<HlsSegment>): Boolean {
        val parsed = HlsPlaylistParser.parse(text, original.baseUrl) ?: return false
        if (!parsed.isMedia || parsed.isMaster || parsed.unsupported != null || parsed.hasEndList != original.hasEndList) return false
        if (parsed.segments.size != kept.size) return false
        if (abs(parsed.totalSec - kept.sumOf { it.durationSec }) >= 0.01) return false
        if (parsed.segments.indices.any { parsed.segments[it].uri != kept[it].uri }) return false
        // 每一片生效的密钥要和原来等价：原样，或者只是把按序号算的 IV 写了出来
        // 原来每一片生效的密钥要按整张列表算：被删的那几片里换过密钥的话，只看留下的几片会看漏
        val before = keyChain(original.header, original.segments)
        val after = keyChain(parsed.header, parsed.segments)
        val sequence = mediaSequenceOf(original.header)
        return kept.indices.all { i ->
            val old = before[kept[i].index]
            val new = after[i]
            when {
                old == new -> true
                old != null && new != null && implicitIv(old) -> new == explicitIv(old, sequence + kept[i].index)
                else -> false
            }
        }
    }

    /** 每一片生效的密钥行（自己声明的，否则沿用前面的）。 */
    private fun keyChain(header: List<String>, segments: List<HlsSegment>): List<String?> {
        var current = header.lastOrNull { it.startsWith("#EXT-X-KEY") }
        return segments.map { s ->
            s.leading.firstOrNull { it.startsWith("#EXT-X-KEY") }?.let { current = it }
            current
        }
    }
}
