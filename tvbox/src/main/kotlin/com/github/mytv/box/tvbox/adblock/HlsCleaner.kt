package com.github.mytv.box.tvbox.adblock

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
 * 删一个分片就是连它前面的标签一起拿掉，但有三样东西要替后面的正片想着：
 * - 不连续标记：正片前面那个 `#EXT-X-DISCONTINUITY` 可能长在广告上。删掉广告之后，接缝处如果后面没有标记，
 *   要补一个——否则时间戳突然跳一大截，播放器会当成损坏；
 * - 密钥和初始化段：`#EXT-X-KEY` / `#EXT-X-MAP` 管的是它后面直到下一个同类标签的所有分片。删掉的那组里如果有，
 *   下一段正片自己又没重新声明，就把当前生效的那一行补回去；
 * - 列表头（`#EXT-X-VERSION`、`#EXT-X-MEDIA-SEQUENCE`…）和结尾（`#EXT-X-ENDLIST`）原样保留。
 *
 * 拼完会重新解析一遍核对；对不上就返回 null，调用方用原列表。
 */
object HlsCleaner {
    class Result(val text: String, val removedCount: Int, val removedSec: Double)

    fun remove(playlist: HlsPlaylist, marked: Iterable<Int>): Result? {
        if (!playlist.isVod) return null
        val drop = marked.filter { it in playlist.segments.indices }.toHashSet()
        if (drop.isEmpty() || drop.size == playlist.segments.size) return null
        val kept = playlist.segments.filter { it.index !in drop }

        val out = ArrayList<String>(playlist.lines.size)
        out += playlist.header
        var keyLine = playlist.header.lastOrNull { it.startsWith("#EXT-X-KEY") }
        var mapLine = playlist.header.lastOrNull { it.startsWith("#EXT-X-MAP") }
        var droppedKey = false
        var droppedMap = false
        var removedSinceKept = false
        var keptAny = false
        for (s in playlist.segments) {
            val key = s.leading.firstOrNull { it.startsWith("#EXT-X-KEY") }
            val map = s.leading.firstOrNull { it.startsWith("#EXT-X-MAP") }
            if (s.index in drop) {
                key?.let { keyLine = it; droppedKey = true }
                map?.let { mapLine = it; droppedMap = true }
                removedSinceKept = true
                continue
            }
            // 接缝处：不连续标记排最前（这一片自己的，或者补的），然后是补回的密钥 / 初始化段，最后是它其余的标签
            val seam = removedSinceKept
            removedSinceKept = false
            // 最前面一片前面的标记没有可断的上下文：片头广告删掉之后，正片自己那个标记也不留
            if (keptAny) {
                val markers = s.leading.filter { it.startsWith("#EXT-X-DISCONTINUITY") }
                if (seam && markers.isEmpty()) out += "#EXT-X-DISCONTINUITY"
                out += markers
            }
            if (seam) {
                if (droppedKey && key == null) keyLine?.let(out::add)
                if (droppedMap && map == null) mapLine?.let(out::add)
            }
            droppedKey = false
            droppedMap = false
            key?.let { keyLine = it }
            map?.let { mapLine = it }
            out += s.leading.filterNot { it.startsWith("#EXT-X-DISCONTINUITY") }
            out += s.uri
            keptAny = true
        }
        out += playlist.trailer
        val text = out.joinToString("\n", postfix = "\n")
        val removedSec = playlist.segments.filter { it.index in drop }.sumOf { it.durationSec }
        return Result(text, drop.size, removedSec).takeIf { validates(playlist, text, kept) }
    }

    private fun validates(original: HlsPlaylist, text: String, kept: List<HlsSegment>): Boolean {
        val parsed = HlsPlaylistParser.parse(text, original.baseUrl) ?: return false
        return parsed.isMedia && !parsed.isMaster && parsed.unsupported == null &&
            parsed.hasEndList == original.hasEndList &&
            parsed.segments.size == kept.size &&
            abs(parsed.totalSec - kept.sumOf { it.durationSec }) < 0.01 &&
            parsed.segments.indices.all { parsed.segments[it].uri == kept[it].uri }
    }
}
