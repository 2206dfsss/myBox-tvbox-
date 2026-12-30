package com.github.mytv.box.tvbox.adblock

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.abs

// ---------------------------------------------------------------------------------------------
// 去广告规则（一键学习和 AI 归纳出来的都是这一种）。
//
// 一条规则说的是「什么样的连续分片是广告」：主机（在别的服务器上 / 指定主机）、每片的时长、两侧有没有
// 不连续标记、在列表里的位置、地址里含什么、一共几片。写出来的条件必须全部成立，而且至少要有 [HlsAdRule.minimumSignals]
// 类互相独立的证据——只凭「时长是 15 秒」这一条就删分片，迟早删到正片。
// ---------------------------------------------------------------------------------------------

/** 规则对哪些播放生效。 */
@Serializable
data class HlsAdScope(
    /** 这些主机（或它们的子域）上的播放：列表自己的主机、分片的主机都算。空 = 只看 [sites]。 */
    val hosts: List<String> = emptyList(),
    /** 这些站点（配置里的 key）的播放。两个都空 = 对所有播放生效。 */
    val sites: List<String> = emptyList(),
) {
    val isAll: Boolean get() = hosts.isEmpty() && sites.isEmpty()
}

@Serializable
data class HlsAdMatch(
    /** [POSITION_HEAD] 列表开头、[POSITION_TAIL] 结尾、[POSITION_MIDDLE] 中间、[POSITION_ANY] 不限。 */
    val position: String = POSITION_ANY,
    /** true = 分片在别的服务器上（和时长最长的那个主机不同）；false = 在同一个服务器上；null = 不限。 */
    val crossHost: Boolean? = null,
    /** 分片所在的主机（或它们的子域）。 */
    val hosts: List<String> = emptyList(),
    /** 分片地址里要包含的字样（都要包含）。 */
    val urlContains: List<String> = emptyList(),
    /** 每一片的固定时长，秒（允许差 [tolerance]）。 */
    val duration: Double? = null,
    val tolerance: Double? = null,
    /** 每一片时长的范围，秒。 */
    val durationMin: Double? = null,
    val durationMax: Double? = null,
    /** 一共几片。 */
    val countMin: Int? = null,
    val countMax: Int? = null,
    /** 这一段加起来的时长的范围，秒。 */
    val totalMin: Double? = null,
    val totalMax: Double? = null,
    /** true = 两侧都有 `#EXT-X-DISCONTINUITY`（到列表头尾也算）；false = 不是；null = 不限。 */
    val discontinuity: Boolean? = null,
) {
    val hasHost: Boolean get() = crossHost != null || hosts.isNotEmpty()
    val hasDuration: Boolean get() = duration != null || durationMin != null || durationMax != null

    /** 几片的限制要真的限了东西才算证据（`至少 0 片` 等于没写）。 */
    val hasSize: Boolean get() = (countMin ?: 0) > 0 || (countMax ?: 0) > 0 || totalMin != null || totalMax != null
    val hasUrl: Boolean get() = urlContains.isNotEmpty()
    val hasPosition: Boolean get() = position != POSITION_ANY

    /** 写出来的条件里有几类互相独立的证据。 */
    val signalCount: Int
        get() = listOf(hasHost, hasDuration, discontinuity == true, hasPosition, hasUrl, hasSize).count { it }

    /** 条件的一句说明（规则列表里显示）。 */
    fun describe(): String = buildList {
        when (position) {
            POSITION_HEAD -> add("片头")
            POSITION_TAIL -> add("片尾")
            POSITION_MIDDLE -> add("片中")
        }
        if (hosts.isNotEmpty()) add("分片在 " + hosts.joinToString(" / "))
        else if (crossHost == true) add("分片在别的服务器上")
        else if (crossHost == false) add("分片和正片在同一服务器")
        duration?.let { d ->
            add(if (abs(d - Math.round(d)) < 0.001) "每片 ${seconds(d)} 秒" else "每片约 ${seconds(d)} 秒")
        }
        if (duration == null && (durationMin != null || durationMax != null)) {
            add("每片 ${seconds(durationMin ?: 0.0)}–${if (durationMax != null) seconds(durationMax!!) else "∞"} 秒")
        }
        if (discontinuity == true) add("两侧有不连续标记")
        if (hasUrl) add("地址含 " + urlContains.joinToString(" "))
        if (countMin != null || countMax != null) {
            add(
                when {
                    countMin == countMax -> "$countMin 片"
                    countMin == null -> "至多 $countMax 片"
                    countMax == null -> "至少 $countMin 片"
                    else -> "$countMin–$countMax 片"
                },
            )
        }
        if (totalMin != null || totalMax != null) {
            add(
                when {
                    totalMin == totalMax -> "共 ${seconds(totalMin!!)} 秒"
                    totalMin == null -> "总长至多 ${seconds(totalMax!!)} 秒"
                    totalMax == null -> "总长至少 ${seconds(totalMin!!)} 秒"
                    else -> "总长 ${seconds(totalMin!!)}–${seconds(totalMax!!)} 秒"
                },
            )
        }
    }.joinToString("，").ifEmpty { "不限" }

    companion object {
        const val POSITION_ANY = "any"
        const val POSITION_HEAD = "head"
        const val POSITION_MIDDLE = "middle"
        const val POSITION_TAIL = "tail"

        const val DEFAULT_TOLERANCE = 0.05

        fun positionOf(firstIndex: Int, lastIndex: Int, segmentCount: Int): String = when {
            segmentCount == 0 || (firstIndex == 0 && lastIndex == segmentCount - 1) -> POSITION_ANY
            firstIndex == 0 -> POSITION_HEAD
            lastIndex == segmentCount - 1 -> POSITION_TAIL
            else -> POSITION_MIDDLE
        }
    }
}

@Serializable
data class HlsAdRule(
    val id: String,
    val name: String = "",
    val enabled: Boolean = true,
    /** [ORIGIN_USER] 一键学习归纳的；[ORIGIN_AI] 模型归纳、用户确认的。只用来显示。 */
    val origin: String = ORIGIN_USER,
    val createdAt: Long = 0,
    /** 从哪个站点学到的（只用来显示）。 */
    val siteName: String = "",
    val scope: HlsAdScope = HlsAdScope(),
    val match: HlsAdMatch = HlsAdMatch(),
    /** 至少几类证据。学习出的规则不少于 [MIN_SIGNALS]。 */
    val minimumSignals: Int = MIN_SIGNALS,
    /** 这条规则一集最多去掉多少秒；null = 用默认值。 */
    val maxTotalSec: Double? = null,
) {
    companion object {
        const val ORIGIN_USER = "user"
        const val ORIGIN_AI = "ai"
        const val MIN_SIGNALS = 2
    }
}

/** 规则列表的存取（设置、同步、导入导出都用这一种 JSON）。 */
object HlsAdRules {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = false; explicitNulls = false }
    private val list = ListSerializer(HlsAdRule.serializer())

    fun encode(rules: List<HlsAdRule>): String = json.encodeToString(list, rules)

    /** 逐条解析：坏掉的那条跳过，不让整个列表读不出来。 */
    fun decode(text: String): List<HlsAdRule> {
        val all = runCatching { json.decodeFromString(list, text) }.getOrNull()
        if (all != null) return all.filter { it.id.isNotBlank() }
        // 兼容包着一层的写法：{"rules":[…]}
        val wrapped = runCatching {
            val root = json.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
            root?.get("rules")?.let { json.decodeFromJsonElement(list, it) }
        }.getOrNull()
        return wrapped.orEmpty().filter { it.id.isNotBlank() }
    }
}

/** 规则里的主机和实际主机对不对得上：相等，或者是它的子域。 */
internal fun hostMatches(ruleHost: String, host: String?): Boolean {
    if (host == null) return false
    val r = ruleHost.trim().trimEnd('.').lowercase(Locale.ROOT)
    if (r.isEmpty()) return false
    val h = host.lowercase(Locale.ROOT)
    return h == r || h.endsWith(".$r")
}

/** 去掉子域：`vip.lz-cdn2.com` → `lz-cdn2.com`，`a.b.co.jp` → `b.co.jp`；IP 原样。 */
internal fun registrable(host: String?): String? {
    val h = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
    if (h.startsWith("[") || h.none { it == '.' } || h.all { it.isDigit() || it == '.' || it == ':' }) return h
    val labels = h.split('.')
    if (labels.size < 2) return h
    val twoLevel = labels.size >= 3 && labels[labels.size - 1].length == 2 && labels[labels.size - 2] in SECOND_LEVEL
    return labels.takeLast(if (twoLevel) 3 else 2).joinToString(".")
}

private val SECOND_LEVEL = setOf("com", "net", "org", "gov", "edu", "co", "ac", "ne", "or", "go", "mil")

/** `15.0` → `15`，`6.433333` → `6.43`，`6.5` → `6.5`。 */
internal fun seconds(sec: Double): String {
    if (sec.isNaN() || sec.isInfinite()) return "?"
    if (abs(sec - Math.round(sec)) < 0.001) return Math.round(sec).toString()
    val text = String.format(Locale.ROOT, "%.2f", sec)
    return if (text.endsWith(".00")) "0" else text.trimEnd('0')
}
