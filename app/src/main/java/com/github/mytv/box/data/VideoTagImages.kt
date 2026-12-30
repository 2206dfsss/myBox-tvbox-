package com.github.mytv.box.data

import android.content.Context
import com.github.mytv.box.diag.AppLog
import com.github.mytv.box.tvbox.sniff.StreamSignature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 视频标签的徽章图片：在应用级协程里下载一次、存进应用目录，之后离线可用。
 *
 * 不能交给界面上的图片组件去加载：标签只随控制层显示几秒，控制层一收起请求就被取消，网络慢的时候永远下不完
 * （运行日志里一片 `IOException: Canceled`）。图片站 vercel.app 在国内经常连不上，连不上时改走 GitHub 镜像。
 */
class VideoTagImages(
    context: Context,
    client: OkHttpClient,
    private val scope: CoroutineScope,
    /** 一个 GitHub 地址的所有可用线路，按优先顺序。 */
    private val mirrors: (String) -> List<String>,
) {
    private val dir = File(context.filesDir, "video_tags/images")
    private val http = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val _files = MutableStateFlow<Map<String, File>>(emptyMap())

    /** 图片地址 → 本地文件；还没下载好的不在里面，界面先画文字。 */
    val files: StateFlow<Map<String, File>> = _files.asStateFlow()

    private val running: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val gate = Semaphore(PARALLEL)

    /** 上一次成功的线路序号，下一张图从它开始试，不用每张都把坏线路重新等一遍。 */
    @Volatile private var goodRoute = 0

    /** 要显示这些徽章：本地有的立即可用，没有的在后台下载。可以反复调用。 */
    fun request(urls: Collection<String>) {
        for (url in urls) {
            if (url in _files.value || !url.startsWith("http", ignoreCase = true)) continue
            if (System.currentTimeMillis() - (failedAt[url] ?: 0L) < RETRY_AFTER_MS) continue
            if (!running.add(url)) continue
            scope.launch(Dispatchers.IO) {
                try {
                    val file = File(dir, name(url))
                    if (file.isFile || gate.withPermit { download(url, file) }) {
                        _files.update { it + (url to file) }
                    } else {
                        failedAt[url] = System.currentTimeMillis()
                        AppLog.w("VideoTag", "徽章图片取不到，先显示文字：$url")
                    }
                } finally {
                    running -= url
                }
            }
        }
    }

    private fun download(url: String, target: File): Boolean {
        val routes = routes(url, mirrors)
        val first = goodRoute.takeIf { it in routes.indices } ?: 0
        for (index in listOf(first) + routes.indices.filter { it != first }) {
            val bytes = fetch(routes[index]) ?: continue
            val saved = runCatching {
                dir.mkdirs()
                val part = File(dir, target.name + ".part")
                part.writeBytes(bytes)
                part.renameTo(target)
            }.getOrDefault(false)
            if (!saved) return false
            goodRoute = index
            return true
        }
        return false
    }

    private fun fetch(url: String): ByteArray? = runCatching {
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            // 镜像出错时会用 200 返回一个网页，看内容才知道是不是图片
            response.body.bytes().takeIf { it.size <= MAX_BYTES && StreamSignature.looksLikeImage(it) }
        }
    }.getOrNull()

    private fun name(url: String): String =
        MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private const val PARALLEL = 3
        private const val MAX_BYTES = 512 * 1024
        private const val RETRY_AFTER_MS = 10 * 60 * 1000L

        /** 徽章图片站的源仓库：同一套 id，图片风格略有不同。 */
        private const val GITHUB_IMAGES =
            "https://raw.githubusercontent.com/zhiwan11/streambridge-studio-markers-v2/main/public/badges/tint3/"
        private val SITE_IMAGE = Regex("https://streambridge-studio-markers[^/]*\\.vercel\\.app/badges/[^/?#]+/([^/?#]+\\.png)(?:[?#].*)?")

        /** 依次尝试的地址：原地址，然后（是内置图片站的话）源仓库的各条镜像线路。 */
        fun routes(url: String, mirrors: (String) -> List<String>): List<String> {
            val file = SITE_IMAGE.matchEntire(url)?.groupValues?.get(1) ?: return listOf(url)
            return listOf(url) + mirrors(GITHUB_IMAGES + file)
        }
    }
}
