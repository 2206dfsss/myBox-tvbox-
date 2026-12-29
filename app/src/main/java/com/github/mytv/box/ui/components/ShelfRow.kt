package com.github.mytv.box.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.mytv.box.ui.theme.LocalIsTv

/**
 * 横排的卡片 / 标签：电视上代替 LazyRow，两头各多伸出 [bleed]，内容的位置不变。
 *
 * LazyRow 会裁掉左右两边以外的东西。电视上焦点项要放大（`tvFocus`），第一张贴着行首、滚到头时最后一张贴着行尾，
 * 长出来的那一圈连同描边就被切掉了。手机上不放大，和 LazyRow 完全一样。
 *
 * 外面要有至少 [bleed] 的空白给它伸，否则滚出去的卡片会盖到旁边的内容上。空白够宽就伸到页边，
 * 外发光才不会在半路被切出一道直边。
 */
@Composable
fun ShelfRow(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.Start,
    verticalAlignment: Alignment.Vertical = Alignment.Top,
    bleed: Dp = ShelfBleed,
    content: LazyListScope.() -> Unit,
) {
    val tv = LocalIsTv.current
    LazyRow(
        modifier = if (tv) modifier.bleed(bleed) else modifier,
        state = state,
        contentPadding = if (tv) contentPadding.widened(bleed) else contentPadding,
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = verticalAlignment,
        content = content,
    )
}

/** [ShelfRow] 的普通 Row 版：代替 `horizontalScroll(rememberScrollState())`，电视上两头各多伸出 [ShelfBleed]。 */
@Composable
fun Modifier.shelfScroll(): Modifier {
    val state = rememberScrollState()
    return if (LocalIsTv.current) bleed(ShelfBleed).horizontalScroll(state).padding(horizontal = ShelfBleed) else horizontalScroll(state)
}

/** 比 `tvFocus` 每边最多长出的 12 dp 再宽一点，外发光也露得出来。 */
private val ShelfBleed = 16.dp

/** 左右各多量 [extra]，占的位置不变。 */
private fun Modifier.bleed(extra: Dp): Modifier = layout { measurable, constraints ->
    val px = if (constraints.hasBoundedWidth) extra.roundToPx() else 0
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth + px * 2,
            maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + px * 2 else constraints.maxWidth,
        ),
    )
    layout((placeable.width - px * 2).coerceAtLeast(0), placeable.height) { placeable.place(-px, 0) }
}

@Composable
private fun PaddingValues.widened(extra: Dp): PaddingValues {
    val dir = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(dir) + extra, end = calculateEndPadding(dir) + extra,
        top = calculateTopPadding(), bottom = calculateBottomPadding(),
    )
}
