package com.github.mytv.box.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.github.mytv.box.tvbox.adblock.HlsAdMatch
import com.github.mytv.box.tvbox.adblock.HlsAdRule
import com.github.mytv.box.tvbox.adblock.HlsAdRules
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayerSettingsRepositoryTest {
    @Test
    fun `底部进度条默认关闭，可持久化、同步并随播放设置恢复默认`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = PlayerSettingsRepository(context)
        repository.resetPlayback()

        assertFalse(repository.settings.first().showBottomProgress)

        repository.setShowBottomProgress(true)
        assertTrue(repository.settings.first().showBottomProgress)
        assertTrue(repository.syncable().getValue("player_progress_bar").toBoolean())

        repository.applySyncable(mapOf("player_progress_bar" to "false"))
        assertFalse(repository.settings.first().showBottomProgress)

        repository.setShowBottomProgress(true)
        repository.resetPlayback()
        assertFalse(repository.settings.first().showBottomProgress)
    }

    @Test
    fun `后台听默认关闭，可持久化、同步并随播放设置恢复默认`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = PlayerSettingsRepository(context)
        repository.resetPlayback()

        assertFalse(repository.settings.first().backgroundListen)

        repository.setBackgroundListen(true)
        assertTrue(repository.settings.first().backgroundListen)
        assertTrue(repository.syncable().getValue("player_background_listen").toBoolean())

        repository.applySyncable(mapOf("player_background_listen" to "false"))
        assertFalse(repository.settings.first().backgroundListen)

        repository.setBackgroundListen(true)
        repository.resetPlayback()
        assertFalse(repository.settings.first().backgroundListen)
    }

    @Test
    fun `去广告默认开着、自动跳过，可持久化、同步、恢复默认`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = PlayerSettingsRepository(context)
        repository.resetAdBlock()

        val defaults = repository.settings.first().adBlock
        assertTrue(defaults.enabled)
        assertEquals(AdBlockMode.Skip, defaults.mode)
        assertFalse(defaults.ai)
        assertTrue(defaults.rules.isEmpty())

        val rule = HlsAdRule("learned_abc", name = "片头广告", match = HlsAdMatch(crossHost = true), siteName = "站点甲")
        repository.setAdBlock { it.copy(mode = AdBlockMode.Remove, ai = true, rules = listOf(rule.copy(enabled = false), rule)) }
        val saved = repository.settings.first().adBlock
        assertEquals(AdBlockMode.Remove, saved.mode)
        assertTrue(saved.ai)
        assertEquals(listOf(rule.copy(enabled = false), rule), saved.rules)
        val sync = repository.syncable()
        assertEquals("true", sync.getValue("player_adblock"))
        assertEquals("Remove", sync.getValue("player_adblock_mode"))
        assertEquals("true", sync.getValue("player_adblock_ai"))
        assertEquals(listOf(rule.copy(enabled = false), rule), HlsAdRules.decode(sync.getValue("player_adblock_rules")))

        // 同步来的值：规则一条都没有（坏掉的 JSON、空列表）时不拿空列表覆盖本机的规则
        repository.applySyncable(
            mapOf(
                "player_adblock" to "false", "player_adblock_mode" to "Skip", "player_adblock_ai" to "false",
                "player_adblock_rules" to "not json",
            ),
        )
        val applied = repository.settings.first().adBlock
        assertFalse(applied.enabled)
        assertEquals(AdBlockMode.Skip, applied.mode)
        assertFalse(applied.ai)
        assertEquals(2, applied.rules.size)
        repository.applySyncable(mapOf("player_adblock_rules" to "[]"))
        assertEquals(2, repository.settings.first().adBlock.rules.size)
        repository.applySyncable(mapOf("player_adblock_rules" to HlsAdRules.encode(listOf(rule))))
        assertEquals(listOf(rule), repository.settings.first().adBlock.rules)

        repository.setAdBlock { it.copy(enabled = true, mode = AdBlockMode.Remove) }
        repository.resetPlayback()
        // 恢复「播放」这一组不动去广告
        assertEquals(AdBlockMode.Remove, repository.settings.first().adBlock.mode)
        repository.resetAdBlock()
        assertEquals(defaults, repository.settings.first().adBlock)
    }

    @Test
    fun `规则最多存一百条`() = runBlocking {
        val repository = PlayerSettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        repository.setAdBlock { p -> p.copy(rules = (0 until 150).map { HlsAdRule("r$it") }) }
        assertEquals(100, repository.settings.first().adBlock.rules.size)
        repository.resetAdBlock()
    }

    @Test
    fun `片头片尾连同手动标的广告一起存，老格式读得出来`() = runBlocking {
        val repository = PlayerSettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val key = PlayerSettingsRepository.seriesKey("site", "vod")
        repository.setSkipTimes(key, SkipTimes(openingEndMs = 75_000, endingLengthMs = 120_000, middles = listOf(600_000L until 630_000L)))
        assertEquals(SkipTimes(75_000, 120_000, listOf(600_000L until 630_000L)), repository.skipTimes(key).first())
        repository.setSkipTimes(key, SkipTimes())
        assertEquals(SkipTimes(), repository.skipTimes(key).first())
        // 存的格式：`片头,片尾,起-止|起-止`；老版本只存前两个数
        assertEquals("75000,120000", PlayerSettingsRepository.encodeSkip(SkipTimes(75_000, 120_000)))
        assertEquals("75000,120000,900000-915000|600000-630000", PlayerSettingsRepository.encodeSkip(SkipTimes(75_000, 120_000, listOf(900_000L until 915_000L, 600_000L until 630_000L))))
        assertEquals(SkipTimes(75_000, 120_000, listOf(600_000L until 630_000L)), PlayerSettingsRepository.parseSkip("75000,120000,600000-630000"))
        assertEquals(SkipTimes(75_000, 120_000), PlayerSettingsRepository.parseSkip("75000,120000"))
        assertEquals(SkipTimes(), PlayerSettingsRepository.parseSkip(null))
        assertEquals(SkipTimes(0, 120_000), PlayerSettingsRepository.parseSkip("abc,120000,坏了-1,100-90"))
    }
}
