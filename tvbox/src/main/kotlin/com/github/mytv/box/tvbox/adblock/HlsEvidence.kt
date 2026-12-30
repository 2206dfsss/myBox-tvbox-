package com.github.mytv.box.tvbox.adblock

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale
import kotlin.math.roundToLong

// ---------------------------------------------------------------------------------------------
// 让模型归纳规则时要给它看的东西，以及怎么核对模型给回来的规则。
//
// 发出去的是这一集列表的结构摘要：主机、每一段的位置和时长。不带播放地址、不带查询串（那里常有 token），
// 路径里的数字换成 `#`。模型给的规则逐条在本集上仿真：条件太少、认不出、或者什么都命中的直接丢掉。
// ---------------------------------------------------------------------------------------------

object HlsEvidence {
    /** 一段列表最多列这么多段；超出的只留总览。 */
    const val MAX_BLOCKS = 120

    private fun r1(v: Double) = (v * 10).roundToLong() / 10.0
    private fun r3(v: Double) = (v * 1000).roundToLong() / 1000.0

    /** 结构摘要（JSON 文本）。 */
    fun json(playlist: HlsPlaylist, maxBlocks: Int = MAX_BLOCKS): String {
        val total = playlist.totalSec
        val blocks = playlist.blocks()
        val root = buildJsonObject {
            put("segmentCount", playlist.segments.size)
            put("durationSec", r1(total))
            put("playlistHost", playlist.host ?: "")
            put("discontinuities", playlist.segments.count { it.startsDiscontinuity })
            putJsonArray("hosts") {
                playlist.segments.groupBy { it.host ?: "" }.entries.sortedByDescending { e -> e.value.sumOf { it.durationSec } }.take(12)
                    .forEach { (host, list) ->
                        addJsonObject {
                            put("host", host)
                            put("segments", list.size)
                            put("durationSec", r1(list.sumOf { it.durationSec }))
                            put("share", if (total > 0) r3(list.sumOf { it.durationSec } / total) else 0.0)
                            put("segmentDurationMin", r3(list.minOf { it.durationSec }))
                            put("segmentDurationMax", r3(list.maxOf { it.durationSec }))
                            put("path", list.first().pathPattern.take(100))
                        }
                    }
            }
            put("blockCount", blocks.size)
            putJsonArray("blocks") {
                blocks.take(maxBlocks).forEach { b ->
                    addJsonObject {
                        put("first", b.first)
                        put("last", b.last)
                        put("segments", b.count)
                        put("startSec", r1(b.startSec))
                        put("endSec", r1(b.endSec))
                        put("segmentDurationMin", r3(b.minDuration))
                        put("segmentDurationMax", r3(b.maxDuration))
                        put("host", b.host ?: "")
                        put("discontinuityBefore", b.startsDiscontinuity)
                        put("discontinuityAfter", b.endsDiscontinuity(playlist))
                        put("path", b.segments.first().pathPattern.take(100))
                    }
                }
            }
            put("truncated", blocks.size > maxBlocks)
        }
        return Json.encodeToString(JsonObject.serializer(), root)
    }
}

/** 核对通过的一条候选规则，以及它在这一集里会去掉的区间。 */
class RuleProposal(val rule: HlsAdRule, val blocks: List<AdBlock>)

/** 模型给的候选（字段和 [HlsAdMatch] 平铺；认不出的、多余的字段忽略）。 */
@Serializable
internal data class RawRule(
    val name: String = "",
    val note: String = "",
    val position: String = HlsAdMatch.POSITION_ANY,
    val crossHost: Boolean? = null,
    val hosts: List<String> = emptyList(),
    val urlContains: List<String> = emptyList(),
    val duration: Double? = null,
    val tolerance: Double? = null,
    val durationMin: Double? = null,
    val durationMax: Double? = null,
    val countMin: Int? = null,
    val countMax: Int? = null,
    val totalMin: Double? = null,
    val totalMax: Double? = null,
    val discontinuity: Boolean? = null,
)

@Serializable
private data class RawReply(val rules: List<RawRule> = emptyList())

object HlsRuleProposals {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    private val HOST_CHARS = Regex("[a-z0-9.\\-]{4,}")

    /**
     * 解析模型的回答（```json 围起来的、前后带解释文字的都认），逐条核对，只留下站得住的。
     * [template] 给每条候选配上 id、作用范围和来源（第几条、名字）。
     */
    fun parse(reply: String, playlist: HlsPlaylist, template: (index: Int, name: String) -> HlsAdRule): List<RuleProposal> {
        val rules = rawRules(reply) ?: return emptyList()
        val out = ArrayList<RuleProposal>()
        rules.take(MAX_RULES).forEachIndexed { index, raw ->
            val match = sanitize(raw, playlist) ?: return@forEachIndexed
            val name = raw.name.trim().take(40)
            val rule = template(index, name).copy(match = match, minimumSignals = HlsAdRule.MIN_SIGNALS)
            if (match.signalCount < rule.minimumSignals) return@forEachIndexed
            val blocks = HlsAdAnalyzer.simulate(playlist, rule)
            val removed = blocks.sumOf { it.durationSec }
            if (blocks.isEmpty() || removed > (rule.maxTotalSec ?: 90.0)) return@forEachIndexed
            if (blocks.sumOf { it.segmentCount } >= playlist.segments.size) return@forEachIndexed
            out += RuleProposal(rule, blocks)
        }
        return out
    }

    /** 模型写的是不是完整的 JSON 对象（界面上据此提示「回答不是要求的格式」）。 */
    fun looksValid(reply: String): Boolean = rawRules(reply) != null

    private const val MAX_RULES = 12

    private fun rawRules(reply: String): List<RawRule>? {
        val text = reply.replace("```json", "\n").replace("```", "\n")
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val parsed = runCatching { json.parseToJsonElement(text.substring(start, end + 1)) }.getOrNull() ?: return null
        val root = parsed as? JsonObject ?: return null
        val list = (root["rules"] as? JsonArray) ?: return null
        return list.mapNotNull { runCatching { json.decodeFromJsonElement(RawRule.serializer(), it) }.getOrNull() }
    }

    /** 把每个字段收到合法范围；一条证据都没写的返回 null。 */
    internal fun sanitize(raw: RawRule, playlist: HlsPlaylist): HlsAdMatch? {
        val position = raw.position.trim().lowercase(Locale.ROOT).takeIf {
            it == HlsAdMatch.POSITION_HEAD || it == HlsAdMatch.POSITION_MIDDLE || it == HlsAdMatch.POSITION_TAIL
        } ?: HlsAdMatch.POSITION_ANY
        // 主机只认这一集里真出现过的：模型编不出来
        val hosts = raw.hosts.map { it.trim().lowercase(Locale.ROOT) }.filter { HOST_CHARS.matches(it) }
            .filter { h -> playlist.hosts.any { hostMatches(h, it) } }.distinct().take(4)
        val urls = raw.urlContains.map(String::trim).filter { it.length in 1..64 && it.none(Char::isWhitespace) }.distinct().take(4)
        fun duration(v: Double?) = v?.takeIf { it.isFinite() && it in 0.1..600.0 }
        val low = duration(raw.durationMin)
        val high = duration(raw.durationMax)
        val tolerance = raw.tolerance?.takeIf { it.isFinite() && it in 0.0..5.0 }
        val match = HlsAdMatch(
            position = position,
            crossHost = raw.crossHost,
            hosts = hosts,
            urlContains = urls,
            duration = duration(raw.duration),
            tolerance = if (raw.duration != null) tolerance else null,
            durationMin = low,
            durationMax = high?.takeIf { low == null || it >= low },
            countMin = raw.countMin?.takeIf { it > 0 }?.coerceAtMost(10_000),
            countMax = raw.countMax?.takeIf { it > 0 }?.coerceAtMost(10_000),
            totalMin = duration(raw.totalMin),
            totalMax = duration(raw.totalMax),
            discontinuity = raw.discontinuity,
        )
        return match.takeIf { it.signalCount > 0 }
    }
}
