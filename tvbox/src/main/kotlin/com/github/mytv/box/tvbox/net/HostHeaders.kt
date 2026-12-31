package com.github.mytv.box.tvbox.net

import com.github.mytv.box.tvbox.HostHeader
import com.github.mytv.box.tvbox.containOrMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap

/**
 * 规范 §8.6 的 UA 宏：请求头 `User-Agent` 写成这些名字时展开成真实 UA。取值与 drpy 系爬虫的同名常量一致。
 */
object UserAgents {
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 11; M2007J3SC Build/RKQ1.200826.002; wv) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/77.0.3865.120 MQQBrowser/6.2 TBS/045714 Mobile Safari/537.36"
    const val PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/95.0.4638.54 Safari/537.36"
    const val UC_UA =
        "Mozilla/5.0 (Linux; U; Android 9; zh-CN; MI 9 Build/PKQ1.181121.001) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Version/4.0 Chrome/57.0.2987.108 UCBrowser/12.5.5.1035 Mobile Safari/537.36"
    const val IOS_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 13_2_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) " +
            "Version/13.0.3 Mobile/15E148 Safari/604.1"
    const val UA = "Mozilla/5.0"

    private val MACROS = mapOf("MOBILE_UA" to MOBILE_UA, "PC_UA" to PC_UA, "UC_UA" to UC_UA, "IOS_UA" to IOS_UA, "UA" to UA)

    /** 值恰好是宏名（忽略首尾空白）时展开，否则原样返回。 */
    fun expand(value: String): String = MACROS[value.trim()] ?: value
}

/**
 * 按主机附加请求头（规范 §8.6，FongMi `RequestInterceptor` + `Header`）：
 * - [HostHeader.host] 用「包含或正则」匹配请求主机名，空或 `*` 匹配所有主机；所有命中的规则按顺序叠加，规则的值覆盖请求原有的同名头；
 * - `User-Agent` 支持宏（[UserAgents.expand]）；
 * - `Cookie` 写成 `http(s)://` 地址时，用 [cookieClient] 拉取该地址的文本作为 Cookie（缓存 [cookieTtlMillis]）。
 *
 * 本机地址（本地代理）不加头。
 */
class HostHeaderInterceptor(
    private val rules: List<HostHeader>,
    private val cookieClient: OkHttpClient? = null,
    private val cookieTtlMillis: Long = 10 * 60 * 1000L,
) : Interceptor {

    private class CachedCookie(val value: String, val expiresAt: Long)

    private val cookies = ConcurrentHashMap<String, CachedCookie>()

    /** 命中 [host] 的全部请求头（已展开宏，Cookie 地址未拉取）。 */
    fun headersFor(host: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (rule in rules) {
            val pattern = rule.host.trim()
            val hit = pattern.isEmpty() || pattern == "*" || containOrMatch(host, pattern)
            if (!hit) continue
            for ((name, value) in rule.header) {
                val v = if (name.equals("User-Agent", ignoreCase = true)) UserAgents.expand(value) else value
                out.keys.filter { it.equals(name, ignoreCase = true) }.forEach { out.remove(it) }
                out[name] = v
            }
        }
        return out
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host
        if (rules.isEmpty() || host == "127.0.0.1" || host == "localhost") return chain.proceed(request)
        val extra = headersFor(host)
        if (extra.isEmpty()) return chain.proceed(request)
        val builder = request.newBuilder()
        for ((name, value) in extra) {
            val resolved = if (name.equals("Cookie", ignoreCase = true)) resolveCookie(value) else value
            if (resolved.isEmpty()) continue
            try {
                builder.header(name, resolved)
            } catch (_: IllegalArgumentException) {
                // 非法头值（换行、中文等）跳过
            }
        }
        return chain.proceed(builder.build())
    }

    /** Cookie 值是地址时拉取（同步，在拦截器线程上），失败返回空串。 */
    internal fun resolveCookie(value: String): String {
        val trimmed = value.trim()
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) return value
        val client = cookieClient ?: return ""
        val now = System.currentTimeMillis()
        cookies[trimmed]?.takeIf { it.expiresAt > now }?.let { return it.value }
        val url = trimmed.toHttpUrlOrNull() ?: return ""
        val text = try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.isSuccessful) response.body.string().trim() else ""
            }
        } catch (_: Exception) {
            ""
        }
        // 去掉 BOM 与换行：Cookie 头不能跨行
        val cookie = text.removePrefix("﻿").lines().joinToString("; ") { it.trim() }.trim(';', ' ')
        if (cookie.isNotEmpty()) cookies[trimmed] = CachedCookie(cookie, now + cookieTtlMillis)
        return cookie
    }
}

/**
 * 图片防盗链后缀（规范 §8.6、§8.10）：`http://x/a.jpg@Referer=http://y@User-Agent=okhttp` → 地址 + 请求头。
 * 另外两种写法也认：
 * - `@Headers={"User-Agent":"…","Referer":"…"}`：不少 JAR 爬虫（Djuu、PanWebShare、MeijuMei 等）这样拼；
 * - `@Headers=User-Agent=okhttp&Referer=https://x.com`：键值对写法。
 *
 * 地址经过 OkHttp 解析后，后缀里的空格、引号、花括号已经按 URL 规则编码（`%20`、`%22`、`%7B`…），
 * 所以后缀先还原再拆。只认 `@名称=值` 段，名称里不含 `/`，避免把地址里正常的 `@`（如 `user@host`）误拆；
 * 有的爬虫把后缀拼成 `?@Referer=…`，地址末尾多出来的 `?` 一并去掉。
 */
object ImageUrls {
    private val SEGMENT = Regex("@([A-Za-z][A-Za-z0-9-]*)=")

    data class Parsed(val url: String, val headers: Map<String, String>)

    fun parse(raw: String): Parsed {
        val first = SEGMENT.find(raw) ?: return Parsed(raw, emptyMap())
        val url = raw.substring(0, first.range.first).let { if (it.endsWith("?")) it.dropLast(1) else it }
        val headers = LinkedHashMap<String, String>()
        val tail = percentDecode(raw.substring(first.range.start))
        var index = 0
        while (index < tail.length) {
            val m = SEGMENT.find(tail, index)?.takeIf { it.range.first == index } ?: break
            val name = m.groupValues[1]
            val valueStart = m.range.last + 1
            if (name.equals("Headers", ignoreCase = true)) {
                if (tail.getOrNull(valueStart) == '{') {
                    val end = jsonObjectEnd(tail, valueStart)
                    if (end > 0) {
                        parseJsonHeaders(tail.substring(valueStart, end), headers)
                        index = end
                        continue
                    }
                }
                val next = SEGMENT.find(tail, valueStart)?.range?.first ?: tail.length
                tail.substring(valueStart, next).split('&', ';').forEach { pair ->
                    val eq = pair.indexOf('=')
                    if (eq > 0) put(headers, pair.substring(0, eq).trim(), pair.substring(eq + 1).trim())
                }
                index = next
                continue
            }
            val next = SEGMENT.find(tail, valueStart)?.range?.first ?: tail.length
            put(headers, name, tail.substring(valueStart, next))
            index = next
        }
        return Parsed(url, headers)
    }

    private fun put(headers: MutableMap<String, String>, name: String, value: String) {
        if (name.isBlank() || name.equals("Headers", ignoreCase = true)) return
        headers[name] = if (name.equals("User-Agent", ignoreCase = true)) UserAgents.expand(value) else value
    }

    private fun parseJsonHeaders(json: String, headers: MutableMap<String, String>) {
        val obj = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return
        for ((name, value) in obj) {
            if (value is JsonNull) continue
            val primitive = value as? JsonPrimitive ?: continue
            put(headers, name, primitive.content)
        }
    }

    /** 从 [start] 处的 `{` 找到配对的 `}`（跳过字符串里的括号与转义），返回 `}` 后一位；不完整返回 -1。 */
    private fun jsonObjectEnd(s: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until s.length) {
            val ch = s[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i + 1
                    }
                }
            }
        }
        return -1
    }

    /** 还原 URL 里的 `%XX`（按 UTF-8 字节）；不成对的 `%` 原样保留。 */
    private fun percentDecode(s: String): String {
        if ('%' !in s) return s
        val out = StringBuilder(s.length)
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length && hex(s[i + 1]) >= 0 && hex(s[i + 2]) >= 0) {
                bytes.reset()
                while (i + 2 < s.length && s[i] == '%' && hex(s[i + 1]) >= 0 && hex(s[i + 2]) >= 0) {
                    bytes.write(hex(s[i + 1]) * 16 + hex(s[i + 2]))
                    i += 3
                }
                out.append(String(bytes.toByteArray(), Charsets.UTF_8))
            } else {
                out.append(s[i])
                i++
            }
        }
        return out.toString()
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}

/**
 * 图片加载前的地址改写：剥掉 [ImageUrls] 认出的 `@Referer=…` 等后缀，并把它们作为请求头发出去。
 * 豆瓣系的爬虫（如 `csp_NewDouBanGuard`）给的海报地址都带这种后缀，豆瓣图床不带 Referer 会回 418。
 */
class ImageUrlHeadersInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val raw = request.url.toString()
        if (!raw.contains('@')) return chain.proceed(request)
        val parsed = ImageUrls.parse(raw)
        if (parsed.headers.isEmpty()) return chain.proceed(request)
        val base = parsed.url.toHttpUrlOrNull() ?: return chain.proceed(request)
        val builder = request.newBuilder().url(base)
        // 豆瓣图床只带 Referer 时仍可能 403（老缓存里没有 @User-Agent 段）：补一个浏览器 UA
        if (base.host.endsWith("doubanio.com") && parsed.headers.keys.none { it.equals("User-Agent", true) }) {
            builder.header("User-Agent", UserAgents.PC_UA)
        }
        for ((name, value) in parsed.headers) {
            try {
                builder.header(name, value)
            } catch (_: IllegalArgumentException) {
                // 非法头值（换行、中文等）跳过
            }
        }
        return chain.proceed(builder.build())
    }
}
