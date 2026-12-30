package com.github.mytv.box.diag

import com.github.mytv.box.remote.control.LanGate
import com.github.mytv.box.tvbox.LocalRequest
import com.github.mytv.box.tvbox.LocalResponse
import com.github.mytv.box.tvbox.LocalRoute
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「浏览器实时日志」：同一局域网的电脑或手机打开 `/logs`，边播边看运行日志（写脚本时调试用）。
 *
 * - `/logs`：网页，单文件，打包在 jar 资源里；
 * - `/logs/data?session=&after=`：[after] 之后的条目，没有新的就等一会儿再答（长轮询），所以网页上几乎是实时的。
 *
 * 脚本输出按原文给（见 [AppLog.live]），里面可能有账号和令牌，所以默认关着，要在设置里打开；同时受
 * 「允许局域网设备管理」约束，也不让别的网站跨域来读。
 */
class LogPageRoute(private val gate: LanGate, private val waitMs: Long = 20_000) : LocalRoute {
    override val prefix: String = PATH

    private val page: ByteArray? by lazy {
        LogPageRoute::class.java.getResourceAsStream("/mybox-logs/index.html")?.use { it.readBytes() }
    }

    override fun handle(request: LocalRequest): LocalResponse? {
        gate.check(request)?.let { return it }
        if (request.method != "GET" && request.method != "HEAD") return LocalResponse.text(405, "只支持 GET")
        if (fromOtherSite(request)) return LocalResponse.text(403, "不接受其它网站的请求")
        return when (request.path.trimEnd('/')) {
            PATH -> if (AppLog.live) html() else LocalResponse.text(403, CLOSED)
            "$PATH/data" -> if (AppLog.live) data(request) else LocalResponse.text(403, CLOSED)
            else -> null
        }
    }

    private fun html(): LocalResponse {
        val bytes = page ?: return LocalResponse.text(500, "日志页面缺失")
        return LocalResponse(200, "text/html; charset=utf-8", bytes.inputStream(), bytes.size.toLong(), NO_STORE)
    }

    private fun data(request: LocalRequest): LocalResponse {
        // 应用重启过：序号从头开始，网页手里的旧序号不作数
        val after = request.params["after"]?.toLongOrNull()?.takeIf { request.params["session"] == AppLog.session.toString() } ?: 0L
        val entries = AppLog.await(after, waitMs)
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        val body = Page(
            session = AppLog.session.toString(),
            last = entries.lastOrNull()?.seq ?: after,
            recording = AppLog.enabled,
            entries = entries.map { Line(time.format(Date(it.at)), it.level.toString(), it.tag, it.raw ?: it.message, it.script) },
        )
        val bytes = Json.encodeToString(body).toByteArray(Charsets.UTF_8)
        return LocalResponse(200, "application/json; charset=utf-8", bytes.inputStream(), bytes.size.toLong(), NO_STORE)
    }

    /** 本地服务对所有响应都放开了跨域，这里自己拦：同源的 GET 不带 Origin，带了又对不上就是别的网站。 */
    private fun fromOtherSite(request: LocalRequest): Boolean {
        fun header(name: String) = request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        val origin = header("Origin") ?: return false
        return origin.substringAfter("://") != header("Host")
    }

    @Serializable
    private class Page(val session: String, val last: Long, val recording: Boolean, val entries: List<Line>)

    @Serializable
    private class Line(val time: String, val level: String, val tag: String, val text: String, val script: Boolean)

    companion object {
        const val PATH = "/logs"

        /** 开关下面的说明：开着时给出浏览器里要打开的地址。 */
        fun hint(on: Boolean, lanAccess: Boolean, lanHost: String?, port: Int): String = when {
            !on -> "同一局域网的浏览器打开网页就能边播边看，脚本输出按原文显示"
            !lanAccess -> "打不开：先在「远程管理」里允许局域网设备管理"
            lanHost == null -> "没有连上局域网"
            else -> "浏览器打开 http://$lanHost:$port$PATH"
        }

        private const val CLOSED = "「浏览器实时日志」没有打开：在 myBox 的 设置 › 关于与更新 里打开后刷新本页。"
        private val NO_STORE = mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer")
    }
}
