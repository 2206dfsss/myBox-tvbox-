package com.github.mytv.box.spider

import android.app.Application
import com.github.catvod.crawler.SpiderDebug
import com.github.mytv.box.spider.py.PyHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SpiderLogTest {
    private val got = mutableListOf<Triple<Char, String?, String>>()

    @Before
    fun connect() {
        SpiderLog.sink = { level, site, message -> got += Triple(level, site, message) }
    }

    @After
    fun disconnect() {
        SpiderLog.sink = null
    }

    @Test
    fun `jar 和 Python 的输出记在正在调用的站点名下`() {
        SpiderLog.within("csp_a") {
            SpiderDebug.log("第一条")
            SpiderDebug.log("Net", "%s 用了 %d ms", "首页", 12)
            SpiderLog.within("py_b") { PyHost.log("W", "print 的内容") }
            SpiderDebug.log("回到 a")
        }
        SpiderDebug.log("没有站点")
        assertEquals(
            listOf(
                Triple('D', "csp_a", "第一条"),
                Triple('D', "csp_a", "Net: 首页 用了 12 ms"),
                Triple('W', "py_b", "print 的内容"),
                Triple('D', "csp_a", "回到 a"),
                Triple('D', null, "没有站点"),
            ),
            got,
        )
    }

    @Test
    fun `异常带调用栈，空内容不记，接收方出错不影响脚本`() {
        SpiderDebug.log(IllegalStateException("坏了"))
        val (level, _, message) = got.single()
        assertEquals('E', level)
        assertTrue(message, message.contains("IllegalStateException: 坏了") && message.contains("SpiderLogTest"))
        SpiderDebug.log("")
        SpiderLog.write('D', "  \n")
        assertEquals(1, got.size)
        SpiderLog.sink = { _, _, _ -> error("接收方坏了") }
        SpiderDebug.log("照常返回")
    }
}
