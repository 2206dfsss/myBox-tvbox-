package com.github.mytv.box.ui.vod

import android.app.Application
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.github.mytv.box.tvbox.VodItem
import com.github.mytv.box.ui.home.CategoryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 列表模式下长按卡片封面触发全局搜索；网格模式与点击不受影响。 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VodCardLongPressTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun listLongPressSearchesAndClickStillOpens() {
        var clicks = 0
        var searched: String? = null
        compose.setContent {
            VodCard(
                VodItem("v1", "长夜将尽"),
                onClick = { clicks++ },
                style = CardStyle("list", 16f / 9f),
                onLongClick = { searched = "长夜将尽" },
            )
        }
        compose.onNodeWithText("长夜将尽").performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals("长夜将尽", searched)
        assertEquals(0, clicks)

        compose.onNodeWithText("长夜将尽").performClick()
        compose.waitForIdle()
        assertEquals(1, clicks)
    }

    @Test
    fun categoryListLongPressTriggersSearch() {
        var searched: String? = null
        compose.setContent {
            CategoryPane(
                state = CategoryState(items = listOf(VodItem("v1", "长夜将尽")), page = 1),
                groups = emptyList(), filterable = false,
                onFilter = { _, _ -> }, onReset = {}, onLoadMore = {}, onRetry = {},
                onItem = {}, onItemLongClick = { searched = it.vodName },
                forceList = true,
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("长夜将尽").performTouchInput { longClick() }
        compose.waitForIdle()
        assertEquals("长夜将尽", searched)
    }

    @Test
    fun categoryGridLongPressDoesNotSearch() {
        var searched: String? = null
        compose.setContent {
            CategoryPane(
                state = CategoryState(items = listOf(VodItem("v1", "长夜将尽")), page = 1),
                groups = emptyList(), filterable = false,
                onFilter = { _, _ -> }, onReset = {}, onLoadMore = {}, onRetry = {},
                onItem = {}, onItemLongClick = { searched = it.vodName },
                forceList = false,
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("长夜将尽").performTouchInput { longClick() }
        compose.waitForIdle()
        assertNull(searched)
    }
}
