package com.github.mytv.box.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 焦点放大的上限：海报照常放大 8%，整行宽的元素每边最多长出 12 dp（这里按 1 dp = 2 px 算）。 */
class TvFocusScaleTest {
    private val limit = MaxGrowth.value * 2

    @Test
    fun `海报和横版卡片按原来的倍数放大`() {
        assertEquals(1.08f, cappedScale(1.08f, 225 * 2, limit), 0f)
        assertEquals(1.08f, cappedScale(1.08f, 260 * 2, limit), 0f)
    }

    @Test
    fun `整行宽的元素每边只长出上限那么多`() {
        val side = 840 * 2
        val scale = cappedScale(1.08f, side, limit)

        assertTrue(scale > 1f)
        assertEquals(limit, side * (scale - 1f) / 2, 0.01f)
    }

    @Test
    fun `没有尺寸时不改倍数`() {
        assertEquals(1.08f, cappedScale(1.08f, 0, limit), 0f)
    }
}
