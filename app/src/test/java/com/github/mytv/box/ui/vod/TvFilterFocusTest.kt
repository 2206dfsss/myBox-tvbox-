package com.github.mytv.box.ui.vod

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.github.mytv.box.tvbox.VodFilter
import com.github.mytv.box.tvbox.VodFilterValue
import com.github.mytv.box.tvbox.VodItem
import com.github.mytv.box.ui.home.CategoryState
import com.github.mytv.box.ui.theme.LocalIsTv
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 电视分类页的「分类筛选」条什么时候可以拿走焦点：只有用户自己收起面板的那一次。 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "w960dp-h540dp-land")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvFilterFocusTest {
    @get:Rule
    val compose = createComposeRule()

    private val summaryRow = hasText("分类筛选") and hasClickAction()
    private val groups = listOf(VodFilter("area", "地区", values = listOf(VodFilterValue("全部", ""), VodFilterValue("大陆", "cn"))))
    private var expanded by mutableStateOf(false)

    @Test
    fun channelRowKeepsFocusWhenFilterBarAppears() {
        setHome()

        // 焦点停在哪个频道就换到哪个，和首页频道行一样；中间等内容加载完、筛选条出现
        for (i in 1 until CHANNELS) {
            compose.onNodeWithTag("ch${i - 1}").performKeyInput { pressKey(Key.DirectionRight) }
            settle()
            compose.onNodeWithTag("ch$i").assertIsFocused()
            compose.onNode(summaryRow).assertExists()
        }
    }

    @Test
    fun closingPanelReturnsFocusToSummaryRow() {
        setHome()
        compose.onNodeWithTag("ch0").performKeyInput { pressKey(Key.DirectionRight) }
        settle()
        compose.runOnIdle { expanded = true }
        settle()
        compose.onNodeWithTag("ch1").assertIsFocused()

        compose.runOnIdle { expanded = false }
        settle()
        compose.onNode(summaryRow).assertIsFocused()
    }

    /** 先等界面换好，再走过抢焦点前的那段延时。 */
    private fun settle() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private fun setHome() {
        val first = FocusRequester()
        lateinit var input: InputModeManager
        compose.setContent {
            input = LocalInputModeManager.current
            var selected by remember { mutableStateOf(0) }
            val grids = remember { List(CHANNELS) { LazyGridState() } }
            CompositionLocalProvider(LocalIsTv provides true) {
                Column {
                    Row {
                        repeat(CHANNELS) { i ->
                            Surface(
                                onClick = {},
                                modifier = Modifier.testTag("ch$i")
                                    .then(if (i == 0) Modifier.focusRequester(first) else Modifier)
                                    .onFocusChanged { if (it.hasFocus) selected = i },
                            ) { Text("频道 $i") }
                        }
                    }
                    CategoryPane(
                        // 第一个频道是「推荐」，没有筛选条；其余都是站点分类
                        state = CategoryState(items = List(8) { VodItem("$selected-$it", "影片 $it") }, page = 1),
                        groups = if (selected == 0) emptyList() else groups,
                        filterable = true,
                        onFilter = { _, _ -> }, onReset = {}, onLoadMore = {}, onRetry = {}, onItem = {},
                        gridState = grids[selected],
                        filtersExpanded = expanded,
                        onFiltersToggle = { expanded = !expanded },
                    )
                }
            }
        }
        compose.runOnIdle {
            input.requestInputMode(InputMode.Keyboard)
            first.requestFocus()
        }
        settle()
        compose.onNodeWithTag("ch0").assertIsFocused()
    }

    private companion object {
        const val CHANNELS = 5
    }
}
