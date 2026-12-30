package com.github.mytv.box.diag

import com.github.mytv.box.remote.control.LanGate
import com.github.mytv.box.tvbox.LocalRequest
import com.github.mytv.box.tvbox.LocalResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LogPageRouteTest {
    private var lan = true
    private val route = LogPageRoute(LanGate { lan }, waitMs = 30)

    @Before
    fun setUp() {
        AppLog.sink = null
        AppLog.enabled = true
        AppLog.clear()
        AppLog.live = true
    }

    @After
    fun tearDown() {
        AppLog.live = false
        AppLog.enabled = true
        AppLog.clear()
    }

    private fun get(path: String, params: Map<String, String> = emptyMap(), headers: Map<String, String> = emptyMap()): LocalResponse? =
        route.handle(LocalRequest("GET", path, params, headers + ("Host" to "192.168.1.9:9978"), remoteAddress = "192.168.1.5"))

    private fun data(session: String = "", after: String = "0"): JsonObject {
        val response = get("/logs/data", mapOf("session" to session, "after" to after))!!
        assertEquals(200, response.status)
        return Json.parseToJsonElement(response.body!!.readBytes().toString(Charsets.UTF_8)).jsonObject
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.texts() = getValue("entries").jsonArray.map { it.jsonObject.text("text") }

    @Test
    fun `只给上次之后的条目，脚本是原文、应用的是脱敏过的`() {
        AppLog.i("Player", "打开 http://h/api?wd=片名")
        AppLog.script('W', "py_a", "请求 http://h/api?wd=片名&token=abc")
        val first = data()
        assertEquals(listOf("打开 http://h/api?wd=…", "请求 http://h/api?wd=片名&token=abc"), first.texts())
        val line = first.getValue("entries").jsonArray.last().jsonObject
        assertEquals("脚本[py_a]", line.text("tag"))
        assertEquals("W", line.text("level"))
        assertTrue(line.getValue("script").jsonPrimitive.boolean)

        val session = first.text("session")
        assertTrue(data(session, first.text("last")).texts().isEmpty())
        AppLog.script('I', "py_a", "新的")
        assertEquals(listOf("新的"), data(session, first.text("last")).texts())
        // 应用重启过：网页手里的旧序号不作数，从头给
        assertEquals(3, data("旧的", "9999").texts().size)
    }

    @Test
    fun `网页打包在应用里`() {
        val html = get("/logs")!!
        assertEquals(200, html.status)
        assertTrue(html.body!!.readBytes().toString(Charsets.UTF_8).contains("/logs/data"))
        assertNull(get("/logs/other"))
    }

    @Test
    fun `没打开、不允许局域网访问、别的网站跨域来读都拒绝`() {
        assertEquals(403, get("/logs/data", headers = mapOf("Origin" to "https://evil.example"))!!.status)
        assertEquals(200, get("/logs/data", headers = mapOf("origin" to "http://192.168.1.9:9978"))!!.status)
        lan = false
        assertEquals(403, get("/logs")!!.status)
        lan = true
        AppLog.live = false
        assertEquals(403, get("/logs")!!.status)
        assertEquals(403, get("/logs/data")!!.status)
    }

    @Test
    fun `运行日志关着时告诉网页`() {
        AppLog.enabled = false
        assertEquals("false", data().text("recording"))
    }
}
