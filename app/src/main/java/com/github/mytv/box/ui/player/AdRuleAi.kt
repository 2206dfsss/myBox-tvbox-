package com.github.mytv.box.ui.player

import com.github.mytv.box.tvbox.adblock.AdBlock
import com.github.mytv.box.tvbox.adblock.AdTarget
import com.github.mytv.box.tvbox.adblock.HlsAdMatch
import com.github.mytv.box.tvbox.adblock.HlsAdRule
import com.github.mytv.box.tvbox.adblock.HlsAdScope
import com.github.mytv.box.tvbox.adblock.HlsEvidence
import com.github.mytv.box.tvbox.adblock.HlsPlaylist
import com.github.mytv.box.tvbox.adblock.HlsRuleProposals
import com.github.mytv.box.tvbox.adblock.RuleProposal
import java.util.Locale
import java.util.UUID

/**
 * 「AI 找广告」里不用联网就能测的部分：给模型的提示词、证据打包、回答的核对。
 * 真正发请求在 [AdBlockEngine.askModel]（只调用一次，不走对话循环）。
 *
 * 发出去的只有 [HlsEvidence.json] 那份结构摘要（主机、每段的位置和时长；不带播放地址、不带查询串，路径里的数字换成 `#`），
 * 加上用户标出广告时所在的秒数和已经生效的规则。模型给的规则逐条在本集上仿真，什么都命中不了或者命中太多的直接丢掉。
 */
object AdRuleAi {
    const val USER_PREFIX = "learned_"
    const val AI_PREFIX = "ai_"

    const val SYSTEM_PROMPT = """你帮用户给视频播放器写「HLS 去广告规则」。

用户在看一部点播视频时遇到了广告，会给你这一集媒体列表（m3u8）的结构摘要：主机、每一段分片的位置和时长、不连续标记。广告是拼在正片前、后或中间的一小段分片：常夹在不连续标记之间，每片时长和正片不同，可能在另一个主机上。

你要判断哪些段是广告，并写成规则。规则只在列表结构上匹配，所以必须保守：宁可漏掉一段广告，也不能写一条会把正片也当成广告的规则。

只输出一个 JSON 对象，不要任何解释文字：
{"rules":[{"name":"片头广告","position":"head","crossHost":null,"hosts":["cdn.example.com"],"urlContains":["/ad/"],"duration":6.43,"durationMin":null,"durationMax":null,"countMin":null,"countMax":null,"totalMin":null,"totalMax":null,"discontinuity":true}]}

字段：
- position：这一段在列表里的位置，head 开头、middle 中间、tail 结尾、any 不限；
- crossHost：分片是否在和正片不同的主机上；hosts：分片所在主机，只能用摘要里出现过的；
- urlContains：分片路径里包含的字样；
- duration：每一片的固定秒数，时长不整齐时用 durationMin / durationMax 给范围；
- countMin / countMax：一共几片；totalMin / totalMax：这一段加起来的秒数；
- discontinuity：两侧是否都有不连续标记。
每条规则至少要同时写两类互相独立的证据（比如 主机 + 每片时长，或 位置 + 不连续标记 + 片数）；只凭时长、或只凭不连续标记不够。一条规则一集最多去掉 90 秒，不要写会命中大半个列表的规则。没有把握就返回 {"rules":[]}。"""

    /** 发给模型的那一条消息：结构摘要 + 用户标广告时所在的位置 + 已经生效的规则。 */
    fun userMessage(playlist: HlsPlaylist, positionMs: Long?, enabled: List<HlsAdRule>): String = buildString {
        appendLine("这一集的媒体列表结构：")
        appendLine(HlsEvidence.json(playlist))
        if (positionMs != null && positionMs >= 0) {
            appendLine()
            appendLine("用户在原视频第 ${String.format(Locale.ROOT, "%.1f", positionMs / 1000.0)} 秒处标了一段广告（按 segments 的 startSec 对应到分片）。")
        }
        if (enabled.isNotEmpty()) {
            appendLine()
            appendLine("目前已经生效的规则（这些已经会去掉，不用重复给出）：")
            enabled.forEachIndexed { i, r -> appendLine("${i + 1}. ${r.name.ifBlank { "（未命名）" }}：${r.match.describe()}") }
        }
        appendLine()
        append("请找出列表里其它的广告段，按要求的格式给出规则。")
    }

    /** 新规则的底子：编号、来源、作用范围（按列表的主机；没有主机时按站点）。名字和条件由学习者或模型填。 */
    fun template(prefix: String, target: AdTarget, playlist: HlsPlaylist): HlsAdRule {
        val host = playlist.host
        val scope = when {
            host != null -> HlsAdScope(hosts = listOf(host))
            target.siteKey != null -> HlsAdScope(sites = listOf(target.siteKey!!))
            else -> HlsAdScope()
        }
        return HlsAdRule(
            id = prefix + UUID.randomUUID().toString().replace("-", "").take(10),
            origin = if (prefix.startsWith(AI_PREFIX)) HlsAdRule.ORIGIN_AI else HlsAdRule.ORIGIN_USER,
            createdAt = System.currentTimeMillis(),
            siteName = target.siteName,
            scope = scope,
        )
    }

    /** 模型的回答 → 站得住的候选规则。和已经启用的规则条件一样的不要，同一次回答里重复的只留一条。 */
    fun parse(reply: String, playlist: HlsPlaylist, target: AdTarget, existing: List<HlsAdRule>): List<RuleProposal> {
        val proposals = HlsRuleProposals.parse(reply, playlist) { index, name -> template("$AI_PREFIX$index$", target, playlist).copy(name = name) }
        val live = existing.filter { it.enabled }.map { it.match }.toSet()
        return proposals.distinctBy { it.rule.match }.filter { it.rule.match !in live }
    }

    /** 几段广告（原视频时间轴）在哪几处：「片头 0:00–0:15、片中 10:02–10:17」。[segmentCount] 是列表的全部分片数，用来判断片头片尾。 */
    fun blocksText(blocks: List<AdBlock>, segmentCount: Int): String {
        if (blocks.isEmpty()) return "这一集里什么都不命中"
        return blocks.joinToString("、") { b ->
            val position = when (HlsAdMatch.positionOf(b.firstIndex, b.lastIndex, segmentCount)) {
                HlsAdMatch.POSITION_HEAD -> "片头"
                HlsAdMatch.POSITION_TAIL -> "片尾"
                else -> "片中"
            }
            "$position ${formatTime(b.rangeMs.first)}–${formatTime(b.rangeMs.last + 1)}"
        }
    }
}
