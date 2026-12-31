package com.github.mytv.box.ui.components

import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.basicMarquee
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 单行文字：放不下时来回滚动（跑马灯），放得下时和普通 [Text] 一样。
 * 用在片名、规则名这类会被省略号截断、看不全的名称上。
 */
@Composable
fun MarqueeText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    initialDelayMillis: Int = 1_200,
    repeatDelayMillis: Int = 1_500,
) = MarqueeText(AnnotatedString(text), style, modifier, color, fontWeight, initialDelayMillis, repeatDelayMillis)

/** 带样式（如搜索关键词高亮）的版本。 */
@Composable
fun MarqueeText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    initialDelayMillis: Int = 1_200,
    repeatDelayMillis: Int = 1_500,
) {
    Text(
        text = text,
        modifier = modifier.basicMarquee(
            initialDelayMillis = initialDelayMillis,
            repeatDelayMillis = repeatDelayMillis,
            spacing = MarqueeSpacing(32.dp),
        ),
        color = color,
        style = style,
        fontWeight = fontWeight,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
