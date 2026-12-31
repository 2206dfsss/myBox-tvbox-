package com.github.mytv.box.ui.player

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.github.mytv.box.data.AdBlockMode
import com.github.mytv.box.data.AdBlockPrefs
import com.github.mytv.box.data.PlayerSettingsRepository
import com.github.mytv.box.diag.AppLog
import com.github.mytv.box.harness.HarnessManager
import com.github.mytv.box.tvbox.adblock.AdBlock
import com.github.mytv.box.tvbox.adblock.AdReport
import com.github.mytv.box.tvbox.adblock.AdRules
import com.github.mytv.box.tvbox.adblock.AdSkip
import com.github.mytv.box.tvbox.adblock.AdTarget
import com.github.mytv.box.tvbox.adblock.AdTimeline
import com.github.mytv.box.tvbox.adblock.HlsAdAnalyzer
import com.github.mytv.box.tvbox.adblock.HlsCleaner
import com.github.mytv.box.tvbox.adblock.HlsPlaylist
import com.github.mytv.box.tvbox.adblock.HlsPlaylistParser
import com.github.mytv.box.tvbox.adblock.HlsRuleLearner
import com.github.mytv.box.tvbox.adblock.Learning
import com.github.mytv.box.tvbox.adblock.RuleProposal
import com.github.mytv.box.tvbox.sniff.Sniffer
import com.github.mytv.box.vod.download.M3u8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.net.URI
import java.util.Locale

// ---------------------------------------------------------------------------------------------
// HLS 去广告在播放链路里的部分。认广告、删分片、归纳规则的算法都在 :tvbox 的 adblock 包里，这里只管三件事：
//
// 1. AdBlockEngine：读设置、按配置准备旧正则、记每条规则的命中次数，给每次播放发一个会话；
// 2. AdPlayback：一次播放的会话。列表每经过一份就分析一份（Media3 在数据源里、FSPlayer 在本地代理里、
//    起播前的预取也算），存下结果，并在「彻底移除」时把广告分片从列表里删掉；
// 3. AdFilterDataSource：包在 Media3 的数据源外面，从头读、开头是 `#EXTM3U` 的那份读进内存交给会话。
//
// 时间轴：没有规则管这个地址（Emby、WebDAV、本地文件）时会话不读列表，没有任何开销。
// 「彻底移除」之后播放时间轴比原视频短，所以播放内核之外一律说「原视频时间」：进度、历史、遥控、弹幕、
// 用户设的片头片尾都按原视频记，进出内核时由会话换算（[AdPlayback.toPlayMs] / [AdPlayback.toSourceMs]）。
// ---------------------------------------------------------------------------------------------

/** 一次播放里去广告的状态。[report] 是实际在播的那份媒体列表的分析结果；还没看到列表时为 null。 */
data class AdState(
    val report: AdReport? = null,
    /** 「彻底移除」生效：交给播放器的列表已经删掉了广告分片，播放时间轴变短。 */
    val removed: Boolean = false,
    /** 「彻底移除」没做成（列表里有改不了的结构），这一集退回自动跳过。 */
    val fellBack: Boolean = false,
)

/** 给人看的去广告状态。面板上的状态卡和 myHarness 的播放医生共用一套说法。 */
data class AdDiagnosis(val title: String, val detail: String, val kind: Kind) {
    enum class Kind { Off, NoRules, NotList, Paused, Found, OverLimit, OutOfScope, Live, Unsupported, None }
}

/** 会话在一个时刻的样子（纯数据，诊断和测试用）。 */
data class AdSnapshot(
    val enabled: Boolean,
    val mode: AdBlockMode,
    val paused: Boolean,
    /** 配置正则或学出来的规则里有管这个地址的。 */
    val wanted: Boolean,
    /** 这份视频用不用得上列表规则：本地文件、媒体库、投屏接收进来的不是 m3u8 列表，用不上（那时没有会话）。 */
    val applicable: Boolean = true,
    val playlistHost: String? = null,
    val report: AdReport? = null,
    val removed: Boolean = false,
    val fellBack: Boolean = false,
    /** 学出来的规则一共几条。 */
    val ruleCount: Int = 0,
)

/** 「为什么还有广告」：把去广告的状态翻成一句人话。 */
object AdDoctor {
    fun explain(s: AdSnapshot): AdDiagnosis {
        if (!s.enabled) return AdDiagnosis("去广告已关闭", "在 设置 › 去广告 里可以打开。", AdDiagnosis.Kind.Off)
        if (!s.applicable) return AdDiagnosis(
            "这份视频用不上列表规则",
            "本地文件、媒体库和投屏接收进来的影片不是 m3u8 播放列表，里面没有列表广告。",
            AdDiagnosis.Kind.NotList,
        )
        val report = s.report
        val blocks = report?.blocks.orEmpty()
        val seconds = report?.removedSec ?: 0.0
        fun sec(v: Double) = if (v >= 9.95) "${Math.round(v)} 秒" else "%.1f 秒".format(Locale.ROOT, v)
        val noRules = AdDiagnosis(
            "没有能用的规则",
            "配置里没有针对这个域名的 m3u8 去广规则，你也还没有学过规则（或者学过的规则都关掉了）。" +
                "播放到广告处用「标记广告」，myBox 会从这一集的列表里归纳一条。",
            AdDiagnosis.Kind.NoRules,
        )
        return when {
            report == null && !s.wanted -> noRules
            report == null -> AdDiagnosis(
                "这份视频用不上列表规则",
                "它不是 HLS 播放列表（或者列表还没加载出来）。列表规则只管拼在 m3u8 里的广告分片。",
                AdDiagnosis.Kind.NotList,
            )
            blocks.isNotEmpty() && s.paused -> AdDiagnosis(
                "本次播放暂停了去广告",
                "这一集有 ${blocks.size} 段共 ${sec(seconds)}列表广告，到下一集恢复。",
                AdDiagnosis.Kind.Paused,
            )
            blocks.isNotEmpty() -> {
                val how = when {
                    s.removed -> "已经从列表里删掉，不会出现。"
                    s.mode == AdBlockMode.Remove -> "列表里有改不了的结构，这一集播到广告时会自动跳过。"
                    else -> "播到广告时会自动跳过，提示条上可以撤销。"
                }
                AdDiagnosis(
                    "已认出 ${blocks.size} 段广告，共 ${sec(seconds)}",
                    how + "如果还是看到了广告，那是直接压进正片画面的，列表规则管不了，可以用「标记广告」。",
                    AdDiagnosis.Kind.Found,
                )
            }
            // 刚才还认出了广告，规则被关掉了
            !s.wanted -> noRules
            report.skip == AdSkip.OverLimit -> AdDiagnosis(
                "规则命中的分片太多，这一集没有去广告",
                "命中的时长或片数超过了安全线（35%，或单条规则 90 秒），怕误删正片，整份放弃。多半是有一条规则太宽，可以在 设置 › 去广告 里关掉它。",
                AdDiagnosis.Kind.OverLimit,
            )
            report.skip == AdSkip.NoRules -> AdDiagnosis(
                "有规则，但都不适用于这个域名",
                "${s.ruleCount} 条规则和配置里的正则，作用范围里都没有这个列表的主机（${s.playlistHost ?: "未知"}）。",
                AdDiagnosis.Kind.OutOfScope,
            )
            report.skip == AdSkip.Live -> AdDiagnosis("直播列表不处理", "只有带结束标记的点播列表才会去广告。", AdDiagnosis.Kind.Live)
            report.skip == AdSkip.Unsupported -> AdDiagnosis(
                "这份列表的结构不能改",
                "里面有字节范围、低延迟分片这类标签，改了会播不了，所以没有去广告。",
                AdDiagnosis.Kind.Unsupported,
            )
            else -> AdDiagnosis(
                "列表里没有认得出的广告",
                "要么这一集本来就没有列表广告，要么广告直接压进了正片，或者这个站点的写法还没有规则。播放到广告处用「标记广告」，或者让 AI 找规律。",
                AdDiagnosis.Kind.None,
            )
        }
    }
}

/** 每条规则命中了多少次（`adblock_stats`，不进备份和同步）。 */
class AdStats(private val prefs: SharedPreferences?) {
    class Hit(val count: Int, val lastAt: Long)

    fun hit(id: String) {
        val p = prefs ?: return
        val old = get(id)
        p.edit().putString(id, "${(old?.count ?: 0) + 1},${System.currentTimeMillis()}").apply()
    }

    fun get(id: String): Hit? {
        val raw = prefs?.getString(id, null) ?: return null
        val count = raw.substringBefore(',').toIntOrNull() ?: return null
        val at = raw.substringAfter(',', "").toLongOrNull() ?: return null
        return if (count <= 0) null else Hit(count, at)
    }

    fun clear() {
        prefs?.edit()?.clear()?.apply()
    }

    companion object {
        val NONE = AdStats(null)
    }
}

/** 要不要去看这个地址的列表：只有网络上的 http(s) 地址，本地服务给的（`127.0.0.1`、`localhost`、种子边下边播）不算。 */
internal fun isRemoteUrl(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    val host = runCatching { URI(url).host }.getOrNull()
        ?: url.substringAfter("://", "").substringBefore('/').substringBefore(':').lowercase(Locale.ROOT)
    return host.isNotEmpty() && host != "localhost" && !host.startsWith("127.") && host != "::1" && host != "[::1]" && host != "0.0.0.0"
}

/** 去广告总开关背后的东西：读设置、给每次播放发会话、记命中。应用里只有一个，挂在 [com.github.mytv.box.AppContainer.adBlock]。 */
class AdBlockEngine internal constructor(
    internal val stats: AdStats,
    prefs: Flow<AdBlockPrefs>,
    scope: CoroutineScope,
) {
    constructor(context: Context, settings: PlayerSettingsRepository, scope: CoroutineScope) : this(
        AdStats(context.getSharedPreferences("adblock_stats", Context.MODE_PRIVATE)),
        settings.settings.map { it.adBlock }.distinctUntilChanged(),
        scope,
    )

    private val _prefs = MutableStateFlow<AdBlockPrefs?>(null)

    /** 当前设置；刚启动还没读出来时为 null。 */
    val prefs: StateFlow<AdBlockPrefs?> = _prefs.asStateFlow()

    /** 最近一次点播播放的会话；去广告关着、或者播的不是网络地址时为 null。给 myHarness 的播放医生看。 */
    @Volatile
    var current: AdPlayback? = null
        private set

    init {
        prefs.onEach { _prefs.value = it }.launchIn(scope)
    }

    /**
     * 开始一次播放，返回这次播放的去广告会话（见 [session]），并记为「最近一次播放」，播放医生看的就是它。
     * 去广告关着、或者不是网络上的地址时返回 null。
     */
    fun begin(url: String, sniffer: Sniffer, siteKey: String?, siteName: String): AdPlayback? =
        session(url, sniffer, siteKey, siteName).also { current = it }

    /**
     * 给一个要看的列表地址开会话。[sniffer] 是当前配置的嗅探器（从里面取这个地址的 m3u8 去广正则）。
     * 去广告关着、或者不是网络上的地址（本地文件、本机服务给的 `http://127.0.0.1`）时返回 null：那种情况什么都不做。
     */
    fun session(url: String, sniffer: Sniffer, siteKey: String?, siteName: String): AdPlayback? {
        val p = _prefs.value ?: AdBlockPrefs()
        if (!p.enabled || !isRemoteUrl(url)) return null
        return AdPlayback(url, AdTarget(url, siteKey, siteName), this, runCatching { sniffer.adRegex(url) }.getOrDefault(emptyList()))
    }

    /** 设置写进去之后要等它传到引擎再重开播放；最多等 [timeoutMs]，等不到也往下走。 */
    suspend fun awaitPrefs(timeoutMs: Long = 3_000, predicate: (AdBlockPrefs) -> Boolean): Boolean =
        withTimeoutOrNull(timeoutMs) { prefs.first { it != null && predicate(it) } } != null

    /** 某条规则（或配置正则，[AdReport.LEGACY_RULE_ID]）的命中记录。 */
    fun hits(ruleId: String): AdStats.Hit? = stats.get(ruleId)

    fun clearHits() = stats.clear()

    /**
     * 「AI 找广告」：把这一集的列表结构摘要（主机、分片时长、分段位置；不带播放地址和查询串）交给用户在 myHarness
     * 里配置的模型，要回几条候选规则。只调用一次、不走对话，模型给的规则逐条在本集上仿真后才返回，存不存由用户决定。
     */
    suspend fun askModel(ad: AdPlayback, harness: HarnessManager, positionSourceMs: Long? = null): Result<List<RuleProposal>> {
        val p = _prefs.value ?: return Result.failure(IllegalStateException("设置还没有读出来"))
        if (!p.ai) return Result.failure(IllegalStateException("没有同意把列表结构交给模型"))
        val playlist = ad.playlist ?: return Result.failure(IllegalStateException("还没有拿到这一集的列表"))
        val profile = harness.store.state.value.activeProfile ?: return Result.failure(IllegalStateException("还没有配置模型服务，先在 myHarness 里添加一个"))
        val apiKey = harness.store.apiKey(profile.id)
        val model = profile.model.trim().ifEmpty { return Result.failure(IllegalStateException("还没有为「${profile.name}」选择模型")) }
        val request = com.github.mytv.box.harness.ProviderRequest(
            profile = profile, apiKey = apiKey, model = model,
            systemPrompt = AdRuleAi.SYSTEM_PROMPT,
            messages = listOf(com.github.mytv.box.harness.ChatMessage(com.github.mytv.box.harness.Role.User, AdRuleAi.userMessage(playlist, positionSourceMs, p.rules.filter { it.enabled }))),
            maxTokens = 1500, stream = false,
        )
        val reply = try {
            harness.providers.provider(profile.kind).complete(request) {}.text
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.github.mytv.box.harness.HarnessException) {
            return Result.failure(IllegalStateException("${e.code}：${e.message ?: "模型服务出错"}", e))
        } catch (e: Exception) {
            return Result.failure(IllegalStateException(e.message ?: e.javaClass.simpleName, e))
        }
        return withContext(Dispatchers.Default) {
            Result.success(AdRuleAi.parse(reply, playlist, ad.target, p.rules))
        }
    }
}

/**
 * 起播前把列表取回来看一遍（FSPlayer 的自动跳过；播放中要用「标记广告」而列表没经过数据源时也走这里）。
 * 主列表就跟到码率最高的那条线路。返回 true：拿到了一份媒体列表。取不到、不是列表都返回 false，不影响播放。
 */
suspend fun AdPlayback.fetch(client: OkHttpClient, headers: Map<String, String>): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        val source = DisguiseStrippingDataSource.Factory(OkHttpDataSource.Factory(client).setDefaultRequestProperties(headers))
        val first = source.list(url) ?: return@runCatching false
        var target = first.second
        var body = first.first
        if (M3u8.isMaster(body)) {
            target = M3u8.best(M3u8.variants(body, target))?.url ?: return@runCatching false
            body = source.list(target)?.first ?: return@runCatching false
        }
        take(body, target)
    }.getOrDefault(false)
}

/** 一次播放的去广告会话。两个内核、数据源、本地代理、面板都认它。 */
class AdPlayback internal constructor(
    /** 站点给的播放地址。 */
    val url: String,
    val target: AdTarget,
    private val engine: AdBlockEngine,
    /** 配置里针对这个地址的 m3u8 去广告正则。 */
    private val legacy: List<String>,
) {
    private val lock = Any()

    @Volatile
    private var seen: HlsPlaylist? = null

    /** 第一份看到的媒体列表：时间轴换算和「发现广告」都以它为准（多码率列表里别的线路不改它）。 */
    private var primaryUrl: String? = null

    /** 命中已经记过账的列表地址（同一份列表再取一次不重复记）。 */
    private val counted = HashSet<String>()

    private val _state = MutableStateFlow(AdState())
    val state: StateFlow<AdState> = _state.asStateFlow()

    private val _paused = MutableStateFlow(false)

    /** 本次播放暂停：这一集不去广告，下一集恢复。 */
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    val prefs: AdBlockPrefs get() = engine.prefs.value ?: AdBlockPrefs()

    /** 现在要不要去广告（总开关开着，而且这次播放没有暂停）。 */
    val active: Boolean get() = prefs.enabled && !_paused.value

    /** 配置正则或学出来的规则里有管这个地址的：没有的话列表连看都不看。 */
    val wanted: Boolean get() = legacy.isNotEmpty() || prefs.rules.any { it.enabled }

    val report: AdReport? get() = _state.value.report

    /** 看过的媒体列表（归纳规则、AI 找规律用）；还没看到时为 null。 */
    val playlist: HlsPlaylist? get() = seen

    /** 播放时间轴上的总时长换到原视频时间轴（「彻底移除」之后两边不一样）。 */
    val timeline: AdTimeline get() = _state.value.report?.timeline?.takeIf { _state.value.removed } ?: AdTimeline(emptyList())

    /** 播放时间轴（毫秒）→ 原视频时间轴。 */
    fun toSourceMs(playMs: Long): Long = timeline.toSourceMs(playMs)

    /** 原视频时间轴（毫秒）→ 播放时间轴；落在被删掉的区间里时，算作紧接着的那一帧。 */
    fun toPlayMs(sourceMs: Long): Long = timeline.toPlayMs(sourceMs)

    /** 一段区间从原视频时间轴换到播放时间轴；整段都被删掉了时返回 null。 */
    fun toPlayRange(range: LongRange): LongRange? {
        val a = toPlayMs(range.first)
        val b = maxOf(toPlayMs(range.last), a)
        return if (b <= a) null else a..b
    }

    fun snapshot(): AdSnapshot = AdSnapshot(
        enabled = prefs.enabled, mode = prefs.mode, paused = _paused.value, wanted = wanted,
        playlistHost = seen?.host, report = report, removed = _state.value.removed, fellBack = _state.value.fellBack,
        ruleCount = prefs.rules.size,
    )

    fun setPaused(paused: Boolean) {
        _paused.value = paused
    }

    /**
     * 数据源和本地代理里每经过一份列表都调用，返回应该交给播放器的文字（不改时就是传进来的那个对象）：
     * 先看一遍（[watch]），方式是「彻底移除」时再把广告分片删掉（[clean]）。
     * 任何异常都退回原样：不能因为去广告而播不了。
     */
    fun process(text: String, playlistUrl: String): String {
        val prefs = prefs
        return if (prefs.mode == AdBlockMode.Remove) clean(text, playlistUrl) else text.also { watch(text, playlistUrl) }
    }

    /**
     * 把这一份列表里认出来的广告分片删掉，返回应该交给播放器的文字（不改时就是传进来的那个对象）。
     * 和设置里的方式无关：播放时的「彻底移除」、离线下载都走这里。删不了（有不能改写的结构、核对不过）就原样交出去，
     * 播放时这一集退回自动跳过。任何异常都退回原样。
     */
    fun clean(text: String, playlistUrl: String): String {
        val prefs = prefs
        if (!prefs.enabled) return text
        // 看的同时先把这一集记成「没删成」：从认出广告到删完之间那一瞬，界面不会以为该重开播放
        val seenList = inspect(text, playlistUrl, expectingRemoval = true) ?: return text
        val report = seenList.report ?: return text
        // 「认出了什么」只看第一份媒体列表（多码率列表里别的线路各删各的，不改状态）
        val primary = synchronized(lock) { primaryUrl == playlistUrl }
        if (!active || report.isEmpty) {
            // 这次播放暂停了，或者列表里没有广告：谈不上退回。只有列表里有改不了的结构的那种，才是「彻底移除」做不成
            if (primary) _state.update { it.copy(fellBack = report.skip == AdSkip.Unsupported) }
            return text
        }
        val cleaned = try {
            HlsCleaner.remove(seenList.playlist, report.blocks.flatMap { it.firstIndex..it.lastIndex })
        } catch (e: Exception) {
            AppLog.w("AdBlock", "删分片出错，这一集改成自动跳过", e)
            null
        }
        if (cleaned == null) {
            if (primary) _state.update { it.copy(fellBack = !it.removed) }
            AppLog.w("AdBlock", "列表删不了分片，这一集改成自动跳过：$playlistUrl")
            return text
        }
        if (primary) _state.update { it.copy(removed = true, fellBack = false) }
        AppLog.i("AdBlock", "彻底移除 ${cleaned.removedCount} 片，共 ${cleaned.removedSec} 秒")
        return cleaned.text
    }

    /** 看一份列表（不改文字）。是有规则管的媒体列表、分析过了才返回 true。 */
    fun watch(text: String, playlistUrl: String): Boolean = inspect(text, playlistUrl)?.report != null

    /** 只把列表记下来（归纳规则、AI 找规律要用），不要求有规则。返回 true：是一份媒体列表。 */
    fun take(text: String, playlistUrl: String): Boolean = inspect(text, playlistUrl) != null

    /** 看过的一份列表和它的分析结果（没有规则管这个地址时 [report] 为 null）。 */
    private class Seen(val playlist: HlsPlaylist, val report: AdReport?)

    /**
     * 看一份列表：是媒体列表就记下来；有规则管这个地址时再分析一遍、更新 [state]，并给命中的规则记一次账
     * （同一份列表只记一次）。不是媒体列表、是主列表、去广告关着时什么都不做，返回 null。
     * [expectingRemoval]：看完马上要删分片（[clean]），状态先记成「没删成」，删完再改。
     */
    private fun inspect(text: String, playlistUrl: String, expectingRemoval: Boolean = false): Seen? = try {
        val prefs = prefs
        if (!prefs.enabled) return null
        val lines = HlsPlaylistParser.lines(text) ?: return null
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) return null
        val playlist = HlsPlaylistParser.parse(lines, playlistUrl)
        synchronized(lock) {
            if (primaryUrl == null) primaryUrl = playlistUrl
            if (primaryUrl == playlistUrl) seen = playlist
        }
        if (!wanted) return Seen(playlist, forgotten(text, playlistUrl))
        val report = HlsAdAnalyzer.analyze(text, playlistUrl, AdRules(prefs.rules.filter { it.enabled }, legacy), target)
        synchronized(lock) {
            if (primaryUrl == playlistUrl) {
                _state.value = AdState(report = report, fellBack = expectingRemoval)
                if (report.blocks.isNotEmpty() && active && counted.add(playlistUrl)) {
                    report.blocks.flatMap { it.ruleIds }.distinct().forEach(engine.stats::hit)
                }
            }
        }
        Seen(playlist, report)
    } catch (e: Exception) {
        AppLog.w("AdBlock", "分析列表失败，这一集不去广告", e)
        null
    }

    /**
     * 没有规则管这个地址了（学过的规则都关掉了）：这一集之前认出、还没去掉的广告不再算数，状态换成「没有能用的规则」。
     * 已经删掉分片的除外：播放时间轴已经按它变短了，这一集认出的广告要留到播完，不然位置全对不上。
     * 返回现在算数的结果（本来就没认出什么、或者不是第一份列表时为 null）。
     */
    private fun forgotten(text: String, playlistUrl: String): AdReport? {
        val current = _state.value
        val report = current.report ?: return null
        if (synchronized(lock) { primaryUrl != playlistUrl }) return null
        if (current.removed) return report
        return HlsAdAnalyzer.analyze(text, playlistUrl, AdRules.EMPTY, target).also { _state.value = AdState(report = it) }
    }

    /** 规则变了（刚学出来一条、开关切换）：把看过的那份列表重新分析一遍。「彻底移除」要重新取列表，由调用方重开播放。 */
    fun reanalyze(): Boolean {
        val playlist = seen ?: return false
        val url = primaryUrl ?: return false
        return watch(playlist.text, url)
    }

    /** 用户在原视频时间轴的 [startMs]–[endMs] 标了一段广告：从列表结构里归纳规则。 */
    fun learn(startMs: Long, endMs: Long): Learning {
        val playlist = seen ?: return Learning.Failed(Learning.Reason.NoPlaylist)
        return try {
            HlsRuleLearner.learn(playlist, startMs / 1000.0, endMs / 1000.0, AdRuleAi.template(AdRuleAi.USER_PREFIX, target, playlist))
        } catch (e: Exception) {
            AppLog.w("AdBlock", "归纳规则失败", e)
            Learning.Failed(Learning.Reason.NoEvidence)
        }
    }
}

/**
 * 包在 Media3 的数据源外面（里面是去掉图片伪装的 [DisguiseStrippingDataSource]）。只看从头读、不带长度的请求：
 * 开头是 `#EXTM3U` 才整份读进内存交给会话，其余（切片、密钥、普通文件）读过开头几个字节就原样交回去。
 * 改写过的列表换掉全部内容，没改的把读出来的字节先吐回去再接着读，不多发请求（一次性地址也经得起）。
 */
@OptIn(UnstableApi::class)
class AdFilterDataSource private constructor(
    private val upstream: DataSource,
    private val ad: AdPlayback,
) : DataSource {

    class Factory(private val upstream: DataSource.Factory, private val ad: AdPlayback) : DataSource.Factory {
        override fun createDataSource(): DataSource = AdFilterDataSource(upstream.createDataSource(), ad)
    }

    /** 已经读出来、还没交给上层的一段字节。 */
    private var head: Pushback? = null

    /** 内容被换掉了：读完 [head] 就是结尾，不再读上游。 */
    private var replaced = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun getUri() = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        head = null
        replaced = false
        val length = upstream.open(dataSpec)
        if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) return length
        if (length > MAX_BYTES) return length
        var bytes = ByteArray(8_192)
        var size = upstream.fill(bytes, 0, SNIFF_BYTES)
        if (!HlsPlaylistParser.looksLikePlaylist(String(bytes, 0, size, Charsets.UTF_8))) {
            head = Pushback(bytes, 0, size)
            return length
        }
        var eof = false
        while (true) {
            if (size == bytes.size) bytes = bytes.copyOf(minOf(bytes.size * 2, MAX_BYTES))
            val read = upstream.read(bytes, size, bytes.size - size)
            if (read <= 0) {
                eof = read == C.RESULT_END_OF_INPUT
                break
            }
            size += read
            if (size >= MAX_BYTES) break
        }
        val text = String(bytes, 0, size, Charsets.UTF_8)
        val base = upstream.uri?.toString() ?: dataSpec.uri.toString()
        // 读到上限还没到结尾：太长了，不分析，读出来的照常交回去
        val out = if (!eof && size >= MAX_BYTES) text else runCatching { ad.process(text, base) }.getOrDefault(text)
        if (out === text) {
            head = Pushback(bytes, 0, size)
            return length
        }
        val body = out.toByteArray(Charsets.UTF_8)
        replaced = true
        head = Pushback(body, 0, body.size)
        return body.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        head?.let { h ->
            if (!h.isEmpty) return h.read(buffer, offset, length)
            head = null
        }
        if (replaced) return C.RESULT_END_OF_INPUT
        return upstream.read(buffer, offset, length)
    }

    override fun close() {
        head = null
        upstream.close()
    }

    companion object {
        /** 超过这么多字节的列表不分析（耗时和内存都不可控），原样交出去。 */
        const val MAX_BYTES = 2 * 1024 * 1024

        private const val SNIFF_BYTES = 64
    }
}
