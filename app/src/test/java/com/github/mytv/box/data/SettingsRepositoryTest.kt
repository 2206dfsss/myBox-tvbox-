package com.github.mytv.box.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SettingsRepositoryTest {
    @Test
    fun `标准界面大小为百分之九十且各档递增`() {
        assertEquals(UiScale.Standard, AppSettings().uiScale)
        assertEquals(listOf(0.8f, 0.9f, 1f, 1.1f), UiScale.entries.map { it.factor })
    }

    @Test
    fun `电视侧栏配置写入DataStore并能单独或随外观恢复默认`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = SettingsRepository(context)
        repository.resetTvNavigation()

        repository.updateTvNavigation { items ->
            TvNavLayout.setHidden(TvNavLayout.move(items, TvNavDestination.Mine, -1), TvNavDestination.Live, true)
        }
        val saved = repository.current().tvNavigation
        assertEquals(
            listOf(
                TvNavDestination.Home,
                TvNavDestination.Live,
                TvNavDestination.Search,
                TvNavDestination.Mine,
                TvNavDestination.Library,
            ),
            saved.map { it.destination },
        )
        assertEquals(listOf(TvNavDestination.Live), saved.filter { it.hidden }.map { it.destination })

        repository.resetTvNavigation()
        assertEquals(TvNavLayout.defaults(), repository.current().tvNavigation)

        repository.updateTvNavigation { TvNavLayout.setHidden(it, TvNavDestination.Search, true) }
        repository.resetAppearance()
        assertEquals(TvNavLayout.defaults(), repository.current().tvNavigation)
    }

    @Test
    fun `无痕模式写入DataStore并随数据组恢复默认`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = SettingsRepository(context)
        repository.resetDataGroup()
        assertEquals(false, repository.current().noHistory)

        repository.setNoHistory(true)
        assertEquals(true, repository.current().noHistory)

        repository.resetDataGroup()
        assertEquals(false, repository.current().noHistory)
    }
}
