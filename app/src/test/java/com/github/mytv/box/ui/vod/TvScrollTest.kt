package com.github.mytv.box.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 电视上焦点元素停在列表的哪里（数字按电视首页的列表：高 281 dp，每边最多长出 12 dp）。 */
class TvScrollTest {
    private val list = 281f
    private fun rest(size: Float) = focusRestPosition(size, list, growth = 12f)

    @Test
    fun `放得下的停在三成处`() = assertEquals(84.3f, rest(146f), 0.01f)

    @Test
    fun `三成处放不下时往上挪，放大后的底边正好在列表里`() {
        listOf(225f, 254f).forEach { size ->
            assertTrue(rest(size) >= 0f)
            assertEquals(list, rest(size) + size + 24f, 0.01f)
        }
    }

    @Test
    fun `放大后放不下时居中，两头超出一样多`() = assertEquals(-6.5f, rest(270f), 0.01f)

    @Test
    fun `比列表还高的从头看起`() = assertEquals(0f, rest(400f), 0f)

    @Test
    fun `滚动距离是现在的位置减去要停的位置`() {
        assertEquals(500f - 84.3f, TvBringIntoViewSpec(12f).calculateScrollDistance(500f, 146f, list), 0.01f)
    }
}
