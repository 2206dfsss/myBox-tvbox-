package com.github.mytv.box.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.github.mytv.box.appContainer
import com.github.mytv.box.tvbox.SniffPage
import com.github.mytv.box.tvbox.sniff.Sniffer
import com.github.mytv.box.tvbox.sniff.StreamSignature
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// ---------------------------------------------------------------------------------------------
// 网页嗅探（设计稿 S11 第二屏，规范 §5.7）：后台 WebView 打开解析页，拦每个子请求——广告返回空响应，
// 第一个判成视频的地址带上网页的请求头（Referer、UA、Cookie）交给播放器，立即停止。
// 每页最多 20 秒；站点 click（「页面片段;JS」）原样执行。
// 页面里嵌的播放框架（iframe）另开一个网页单独打开（FongMi `ParseWebView`）：脚本、点击规则都按框架自己的地址来。
// 打开的地址不是网页时（没有扩展名、伪装成图片的播放列表），看它的内容是不是视频，是的话直接就用它。
// ---------------------------------------------------------------------------------------------

enum class SniffLogKind { Request, Ad, Hit }

data class SniffLog(val url: String, val kind: SniffLogKind)

/**
 * 一个嗅探页面的状态：WebView、计数和请求日志（界面线程读，拦截线程写的部分先投递到主线程）。
 * [videoCheck] 是站点爬虫自己的判定（`manualVideoCheck` 为 true 时才有）：有结论就以它为准，返回 null 再走通用规则。
 */
@Stable
class SniffSession(
    private val context: Context,
    val page: SniffPage,
    private val sniffer: Sniffer,
    private val siteClick: String?,
    private val videoCheck: ((String) -> Boolean?)? = null,
) {
    var checked by mutableIntStateOf(0)
        private set
    var ads by mutableIntStateOf(0)
        private set
    var clicked by mutableStateOf(false)
        private set
    var currentUrl by mutableStateOf(page.url)
        private set

    /** 页面打不开（断网、HTTP 错误、网页进程崩溃）时的原因：不用再干等满 20 秒。 */
    var failure by mutableStateOf<String?>(null)
        private set
    val log = mutableStateListOf<SniffLog>()
    var onHit: (String, Map<String, String>) -> Unit = { _, _ -> }

    private val done = AtomicBoolean(false)
    private val client = context.appContainer.mediaHttp.client()

    /** 已经单独打开过的播放框架地址（拦截线程写）。 */
    private val framed: MutableSet<String> = Collections.synchronizedSet(HashSet())
    private val children = ArrayList<Frame>()
    private val root = Frame(page.url, page.headers, detect = true)

    val webView: WebView get() = root.webView

    fun start() = root.start()

    /** 再执行一次点击脚本（有的播放器要等页面里的脚本初始化完）。 */
    fun runScripts() {
        root.runScripts()
        children.toList().forEach { it.runScripts() }
    }

    fun destroy() {
        done.set(true)
        children.forEach { it.destroy() }
        children.clear()
        root.destroy()
    }

    private fun record(entry: SniffLog) {
        mainHandler.post {
            checked++
            if (entry.kind == SniffLogKind.Ad) ads++
            log += entry
            if (log.size > MAX_LOG) log.removeRange(0, log.size - MAX_LOG)
        }
    }

    /** 主线程：给播放框架单独开一个网页。 */
    private fun openFrame(url: String, headers: Map<String, String>) {
        if (done.get() || failure != null) return
        val child = Frame(url, headers, detect = false)
        children += child
        child.start()
    }

    private fun onFrameFailed(frame: Frame, reason: String) {
        if (done.get()) return
        frame.failed = reason
        if (frame !== root) {
            children -= frame
            // 还在它自己的回调里，等回调走完再销毁
            mainHandler.post { frame.destroy() }
        }
        // 外层页面坏了，已经单独打开的播放框架仍可能出地址
        root.failed?.let { if (children.isEmpty()) failure = it }
    }

    /** 一个 WebView：站点给的页面，或者从它里面拎出来的播放框架。只有外层页面再往下找框架（[detect]）。 */
    private inner class Frame(val url: String, val headers: Map<String, String>, val detect: Boolean) {
        @Volatile private var pageUrl: String = url
        private var generation = 0
        private var destroyed = false
        private var crashed = false
        var failed: String? = null

        @SuppressLint("SetJavaScriptEnabled")
        val webView: WebView = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadWithOverviewMode = true
                useWideViewPort = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.let { userAgentString = it.value }
            }
            // 不设 WebChromeClient：alert / confirm 直接当作关闭，不会弹出来把页面脚本卡住
            webViewClient = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) CrashSafeClient() else Client()
            // WebView 显示不了的内容（没有扩展名的播放列表常是 application/octet-stream）会变成下载
            setDownloadListener { url, _, _, _, _ -> peek(url, ownPage = false) }
        }
        private val userAgent: String = webView.settings.userAgentString

        fun start() {
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
                headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
                    ?.split(';')?.map(String::trim)?.filter { it.contains('=') }?.forEach { setCookie(url, it) }
            }
            // 播放框架的网页不挂到界面上，要自己给它一个尺寸：0×0 的页面里播放器不初始化，也没法点
            if (!detect) {
                val metrics = context.resources.displayMetrics
                webView.measure(
                    View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
                )
                webView.layout(0, 0, metrics.widthPixels, metrics.heightPixels)
            }
            webView.loadUrl(url, headers.filterKeys { !it.equals("User-Agent", true) })
        }

        fun runScripts(thenClick: Boolean = false) {
            if (done.get() || destroyed || crashed) return
            val at = pageUrl
            val scripts = (sniffer.pageScripts(at) + listOfNotNull(page.click?.takeIf(String::isNotBlank)) + sniffer.clickScripts(at, siteClick)).distinct()
            scripts.forEach { webView.evaluateJavascript(it, null) }
            val selectors = if (thenClick) sniffer.clickSelectors(at) else emptyList()
            if (scripts.isNotEmpty() || selectors.isNotEmpty()) clicked = true
            if (selectors.isNotEmpty()) click(selectors, 0, 0, generation)
        }

        fun destroy() {
            if (destroyed) return
            destroyed = true
            if (crashed) {
                // 网页进程已经没了，除了移除和销毁，别的调用都不行
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
                return
            }
            webView.apply {
                stopLoading()
                webViewClient = WebViewClient()
                (parent as? ViewGroup)?.removeView(this)
                loadUrl("about:blank")
                clearHistory()
                removeAllViews()
                destroy()
            }
        }

        /** 依次点 [selectors]：元素还没出来就每 250 ms 再找一次，最多 5 秒；页面跳走了就停。 */
        private fun click(selectors: List<String>, index: Int, attempt: Int, at: Int) {
            if (done.get() || destroyed || at != generation || index >= selectors.size) return
            webView.evaluateJavascript(locateScript(selectors[index])) { value ->
                if (done.get() || destroyed || at != generation) return@evaluateJavascript
                val point = runCatching { JSONArray(value).let { a -> List(a.length()) { a.getDouble(it).toFloat() } } }.getOrNull()
                if (point == null || point.size != 4 || point[2] <= 0 || point[3] <= 0) {
                    if (attempt + 1 < CLICK_ATTEMPTS) mainHandler.postDelayed({ click(selectors, index, attempt + 1, at) }, CLICK_RETRY_MS)
                    return@evaluateJavascript
                }
                touch(point[0] * webView.width / point[2], point[1] * webView.height / point[3])
                mainHandler.postDelayed({ click(selectors, index + 1, 0, at) }, CLICK_RETRY_MS)
            }
        }

        private fun touch(x: Float, y: Float) {
            val downTime = SystemClock.uptimeMillis()
            fun send(action: Int) {
                val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                webView.dispatchTouchEvent(event)
                event.recycle()
            }
            send(MotionEvent.ACTION_DOWN)
            mainHandler.postDelayed({ if (!destroyed) send(MotionEvent.ACTION_UP) }, 50)
        }

        private val peeked = HashSet<String>()

        /** 主线程：[address] 返回的不是网页，看内容是不是视频。[ownPage]：它就是当前页面，不是视频就不用再等了。 */
        private fun peek(address: String, ownPage: Boolean) {
            if (done.get() || destroyed || !peeked.add(address)) return
            val sent = playHeaders(headers, address)
            thread(name = "SniffPeek") {
                val kind = client.peekKind(address, sent)
                mainHandler.post {
                    if (destroyed) return@post
                    if (kind == StreamSignature.Kind.Unknown) {
                        if (ownPage && address == pageUrl) onFrameFailed(this, "地址返回的不是网页，也不是视频")
                    } else if (done.compareAndSet(false, true)) {
                        record(SniffLog(address, SniffLogKind.Hit))
                        onHit(address, sent)
                    }
                }
            }
        }

        /** 播放 [address] 要带的请求头：网页发出的那些，加上网页的 UA 和 Cookie。 */
        private fun playHeaders(sent: Map<String, String>, address: String): Map<String, String> {
            val headers = LinkedHashMap<String, String>()
            sent.forEach { (k, v) -> if (!k.equals("Range", true) && !k.equals("Accept-Encoding", true)) headers[k] = v }
            if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = userAgent
            CookieManager.getInstance().getCookie(address)?.takeIf(String::isNotBlank)?.let { headers["Cookie"] = it }
            return headers
        }

        private fun isVideo(url: String, document: Boolean): Boolean {
            // 单独打开的播放框架，它自己的地址里常带着原始 m3u8，不能算命中
            if (!detect && url == this.url) return false
            videoCheck?.invoke(url)?.let { return it }
            // 网页文档只看路径：`/player.php?vid=….m3u8` 是播放页，不是视频
            if (document && !Sniffer.isMediaPath(url)) return false
            return sniffer.isMedia(url, pageUrl)
        }

        private open inner class Client : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                generation++
                pageUrl = url
                if (detect) currentUrl = url
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (failed != null) return
                pageUrl = url
                runScripts(thenClick = true)
                if (url.startsWith("http")) view.evaluateJavascript("document.contentType") { type ->
                    if (!type.contains("html") && !type.contains("xml") && type != "null") peek(url, ownPage = true)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // 网页想拉起别的应用（intent://、weixin:// …）时拦下
                return scheme != "http" && scheme != "https"
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // 与 TVBox 一致：解析页证书常有问题，嗅探页里继续加载（页面不接触用户数据）
                handler.proceed()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) onFrameFailed(this@Frame, "网页打不开（${error.description}）")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (!request.isForMainFrame) return
                // Cloudflare 的验证页也是 403 / 503，但过几秒会自己跳到正常页面
                if (response.responseHeaders.orEmpty().any { it.key.equals("cf-mitigated", true) }) return
                onFrameFailed(this@Frame, "网页返回 HTTP ${response.statusCode}")
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (done.get()) return empty()
                val url = request.url.toString()
                if (url.startsWith("data:") || url.startsWith("blob:") || url.startsWith("about:")) return null
                if (sniffer.isAd(url)) {
                    record(SniffLog(url, SniffLogKind.Ad))
                    return empty()
                }
                val requestHeaders = request.requestHeaders.orEmpty()
                val accept = requestHeaders.entries.firstOrNull { it.key.equals("Accept", true) }?.value
                val document = request.isForMainFrame || accept?.contains("text/html") == true
                if (isVideo(url, document)) {
                    if (!done.compareAndSet(false, true)) return empty()
                    record(SniffLog(url, SniffLogKind.Hit))
                    // 网页没带 Referer 就不补：播放页常特意设成 no-referrer，补上反而会被视频服务器拒绝
                    val headers = playHeaders(requestHeaders, url)
                    mainHandler.post { onHit(url, headers) }
                    return empty()
                }
                record(SniffLog(url, SniffLogKind.Request))
                if (detect && !request.isForMainFrame && (accept == null || document) && Sniffer.isPlayerFrame(url) &&
                    framed.size < MAX_FRAMES && framed.add(url)
                ) {
                    mainHandler.post { openFrame(url, requestHeaders) }
                }
                return null
            }

            private fun empty() = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }

        /** 网页进程崩溃（低内存电视盒子上常见）时只算这个页面失败，不带垮应用。 */
        @RequiresApi(Build.VERSION_CODES.O)
        private inner class CrashSafeClient : Client() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                crashed = true
                onFrameFailed(this@Frame, "网页进程异常退出")
                return true
            }
        }
    }

    companion object {
        const val MAX_LOG = 60

        /** 一个页面里最多单独打开几个播放框架：每个都是一个完整网页，电视盒子内存有限。 */
        private const val MAX_FRAMES = 3
        private const val CLICK_ATTEMPTS = 20
        private const val CLICK_RETRY_MS = 250L

        /** 找到元素、滚到中间，返回 `[中心 x, 中心 y, 视口宽, 视口高]`（CSS 像素）；没有或不可见返回 null。 */
        private fun locateScript(selector: String): String =
            "(function(){var e=document.querySelector(${JSONObject.quote(selector)});if(!e)return null;" +
                "e.scrollIntoView({block:'center',inline:'center'});" +
                "var r=e.getBoundingClientRect(),s=getComputedStyle(e);" +
                "if(r.width<=0||r.height<=0||s.display==='none'||s.visibility==='hidden')return null;" +
                "return [r.left+r.width/2,r.top+r.height/2,innerWidth,innerHeight];})()"
    }
}

/**
 * 嗅探器本体加上 S11 的卡片：网页缩略、点击脚本提示、请求计数与日志、倒计时环。
 * [concurrent] 时同时打开所有页面（最多 4 个），否则只开 [pageIndex] 那一页。
 * [compact] 为 true 时只显示一行状态（电视的横排步骤条下方）。
 */
@Composable
fun WebSniffer(
    pages: List<SniffPage>,
    pageIndex: Int,
    concurrent: Boolean,
    sniffer: Sniffer,
    siteClick: String?,
    onHit: (String, Map<String, String>) -> Unit,
    onPageFailed: (Int, String) -> Unit,
    modifier: Modifier = Modifier,
    videoCheck: ((String) -> Boolean?)? = null,
) {
    val context = LocalContext.current
    val hit by rememberUpdatedState(onHit)
    val failed by rememberUpdatedState(onPageFailed)
    val active = if (concurrent) pages.take(4) else listOfNotNull(pages.getOrNull(pageIndex))
    val sessions = active.map { page ->
        key(page.url) {
            val session = remember { SniffSession(context, page, sniffer, siteClick, videoCheck) }
            session.onHit = { url, headers -> hit(url, headers) }
            DisposableEffect(session) {
                session.start()
                onDispose { session.destroy() }
            }
            session
        }
    }
    val first = sessions.firstOrNull() ?: return
    val total = Sniffer.TIMEOUT_MILLIS
    var remaining by remember(pageIndex, concurrent) { mutableLongStateOf(total) }
    LaunchedEffect(pageIndex, concurrent, pages) {
        val began = SystemClock.elapsedRealtime()
        var clickedAgain = false
        while (true) {
            val elapsed = SystemClock.elapsedRealtime() - began
            remaining = (total - elapsed).coerceAtLeast(0)
            if (!clickedAgain && elapsed > 3_000) {
                // 页面里的播放器常常要等脚本跑完才接得住点击
                sessions.forEach { it.runScripts() }
                clickedAgain = true
            }
            if (sessions.all { it.failure != null }) {
                failed(pageIndex, first.failure.orEmpty())
                break
            }
            if (remaining <= 0) {
                failed(pageIndex, "20 秒内没有视频请求")
                break
            }
            delay(250)
        }
    }

    Surface(modifier, shape = RoundedCornerShape(20.dp), color = Color(0xFF15161A), contentColor = Color.White) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // 网页缩成小卡片：WebView 按 640×360 排版后整体缩小，页面不会因为窗口太小换成手机版式
                Box(Modifier.size(160.dp, 90.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black)) {
                    sessions.forEachIndexed { i, s ->
                        AndroidView(
                            factory = { s.webView.also { (it.parent as? ViewGroup)?.removeView(it) } },
                            modifier = Modifier
                                .wrapContentSize(Alignment.TopStart, unbounded = true)
                                .requiredSize(640.dp, 360.dp)
                                .graphicsLayer {
                                    transformOrigin = TransformOrigin(0f, 0f)
                                    scaleX = 0.25f
                                    scaleY = 0.25f
                                    alpha = if (i == 0) 1f else 0f
                                },
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), tint = Color.White.copy(alpha = .6f))
                        Text(
                            first.currentUrl.substringAfter("://"), Modifier.padding(start = 4.dp),
                            style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .75f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (first.page.parseName.isNotBlank()) {
                        Text(first.page.parseName + if (concurrent && sessions.size > 1) " 等 ${sessions.size} 个页面" else "", style = MaterialTheme.typography.titleSmall)
                    }
                    if (sessions.any { it.clicked }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.TouchApp, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                            Text("已执行站点点击脚本", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(progress = { remaining / total.toFloat() }, modifier = Modifier.size(40.dp), strokeWidth = 3.dp)
                    Text("${(remaining + 999) / 1000}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
            Text(
                "已检查 ${sessions.sumOf { it.checked }} 个请求，拦掉广告 ${sessions.sumOf { it.ads }} 个",
                style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = .7f),
            )
            // 设计稿 S11：请求日志完整保留、可滚动；新请求进来时跟到底部
            val logState = rememberScrollState()
            LaunchedEffect(first.log.size) { logState.animateScrollTo(logState.maxValue) }
            Column(
                Modifier.heightIn(max = 180.dp).verticalScroll(logState),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                first.log.forEach { entry ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val (label, color) = when (entry.kind) {
                            SniffLogKind.Hit -> "命中" to MaterialTheme.colorScheme.primary
                            SniffLogKind.Ad -> "广告" to Color(0xFFE57373)
                            SniffLogKind.Request -> "GET" to Color.White.copy(alpha = .5f)
                        }
                        Text(label, Modifier.width(36.dp), color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        Text(
                            entry.url.substringAfter("://"), color = if (entry.kind == SniffLogKind.Hit) color else Color.White.copy(alpha = .7f),
                            fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            textDecoration = if (entry.kind == SniffLogKind.Ad) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                        )
                    }
                }
            }
        }
    }
}
