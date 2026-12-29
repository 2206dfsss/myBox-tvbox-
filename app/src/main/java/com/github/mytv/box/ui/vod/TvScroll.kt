package com.github.mytv.box.ui.vod

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec

/**
 * 电视上焦点移动时列表滚到哪：和系统给电视的默认规则一样，让焦点停在离开头 30% 的地方，
 * 但按放大后的大小算，每边多算 [growth] px，放大的部分和描边不会伸到列表外面。
 *
 * 默认规则按放大前的大小贴着列表边缘放，首页海报的底边会伸到屏幕外；它也只认系统标明是电视的设备，
 * 很多国产电视盒子没标，用的是手机的规则（刚好露出来就停），焦点卡片总是贴着边。
 */
@OptIn(ExperimentalFoundationApi::class)
internal class TvBringIntoViewSpec(private val growth: Float) : BringIntoViewSpec {
    // 放大的层在可聚焦元素外面：传进来的 offset 是放大后的开头，size 却是放大前的大小
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        offset - focusRestPosition(size, containerSize, growth)
}

/** 大小为 [size]、每边会长出 [growth] 的元素在长 [container] 的列表里停在哪：放大后的开头到列表开头的距离。 */
internal fun focusRestPosition(size: Float, container: Float, growth: Float): Float {
    val pivot = container * 0.3f
    val full = size + growth * 2
    return when {
        pivot + full <= container -> pivot
        full <= container -> container - full
        // 放大后放不下：居中，两头超出一样多；放大前就放不下的从头看起
        size <= container -> (container - full) / 2
        else -> 0f
    }
}
