package com.github.mytv.box.diag

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppLogTest {
    @Before
    fun setUp() {
        AppLog.sink = null
        AppLog.enabled = true
        AppLog.clear()
    }

    @After
    fun tearDown() {
        AppLog.live = false
        AppLog.enabled = true
        AppLog.clear()
    }

    @Test
    fun ringBufferKeepsOnlyTheLatestEntries() {
        repeat(AppLog.MAX_ENTRIES + 37) { AppLog.add('I', "T", "第 $it 条", at = it.toLong()) }
        val all = AppLog.snapshot()
        assertEquals(AppLog.MAX_ENTRIES, all.size)
        assertEquals(AppLog.MAX_ENTRIES, AppLog.size)
        assertEquals("第 37 条", all.first().message)
        assertEquals("第 ${AppLog.MAX_ENTRIES + 36} 条", all.last().message)
    }

    @Test
    fun disablingClearsAndStopsRecording() {
        AppLog.i("T", "一条")
        assertEquals(1, AppLog.size)
        AppLog.enabled = false
        assertEquals(0, AppLog.size)
        AppLog.e("T", "关着时不记")
        assertTrue(AppLog.snapshot().isEmpty())
        AppLog.enabled = true
        AppLog.w("T", "又开了")
        assertEquals(listOf("又开了"), AppLog.snapshot().map { it.message })
    }

    @Test
    fun entriesAreRedactedOnWrite() {
        AppLog.e("Player", "Cookie: sid=1\nGET http://h.example/api?wd=片名&token=abc", IllegalStateException("password=hunter2"))
        val msg = AppLog.snapshot().single().message
        assertFalse(msg.contains("片名"))
        assertFalse(msg.contains("abc"))
        assertFalse(msg.contains("sid=1"))
        assertFalse(msg.contains("hunter2"))
        assertTrue(msg.contains("token=${Redactor.MASK}"))
        assertTrue(msg.contains("IllegalStateException"))
    }

    @Test
    fun exportIsOneLinePerEntry() {
        AppLog.add('D', "A", "x", at = 0)
        AppLog.add('W', "B", "y", at = 1)
        val lines = AppLog.exportText().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("D/A: x"))
        assertTrue(lines[1].endsWith("W/B: y"))
        // 「MM-dd HH:mm:ss.SSS L/…」：级别固定在第 19 个字符（日志页按它上色）
        assertEquals('W', lines[1][19])
    }

    @Test
    fun scriptOutputDoesNotPushOutAppEntries() {
        AppLog.i("Player", "应用的一条")
        repeat(AppLog.MAX_ENTRIES + 5) { AppLog.script('D', "csp_a", "第 $it 条") }
        val all = AppLog.snapshot()
        assertEquals(AppLog.MAX_ENTRIES + 1, all.size)
        assertEquals("应用的一条", all.first().message)
        assertEquals("脚本[csp_a]", all.last().tag)
        // 查不到是哪个站点时不写站点
        AppLog.script('I', null, "线程里的输出")
        assertEquals("脚本", AppLog.snapshot().last().tag)
    }

    @Test
    fun rawScriptTextIsKeptOnlyWhileLive() {
        val text = "http://h.example/api?wd=片名&token=abc"
        AppLog.script('D', "a", text)
        assertEquals(null, AppLog.snapshot().last().raw)
        AppLog.live = true
        AppLog.script('D', "a", text)
        val entry = AppLog.snapshot().last()
        assertEquals(text, entry.raw)
        // 复制、分享、崩溃报告用的始终是脱敏过的
        assertFalse(entry.format().contains("abc"))
        assertFalse(AppLog.exportText().contains("片名"))
        AppLog.live = false
        assertTrue(AppLog.snapshot().all { it.raw == null })
    }

    @Test
    fun awaitReturnsAsSoonAsSomethingArrives() {
        AppLog.live = true
        AppLog.i("T", "已有的")
        val last = AppLog.snapshot().last().seq
        assertEquals(1, AppLog.await(0, 5_000).size)
        assertTrue(AppLog.await(last, 30).isEmpty())
        val writer = Thread { Thread.sleep(80); AppLog.script('I', "a", "新的") }.apply { start() }
        val started = System.nanoTime()
        assertEquals(listOf("新的"), AppLog.await(last, 10_000).map { it.message })
        assertTrue(System.nanoTime() - started < 5_000_000_000)
        writer.join()
    }
}
