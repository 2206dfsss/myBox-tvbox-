package com.github.mytv.box.ui.theme

import com.github.mytv.box.data.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** 所有资源限定都使用同一固定品牌深色，避免冷启动随系统 night 或用户外观闪白。 */
class SplashColorsTest {
    private fun xmlColor(dir: String): String {
        val xml = File("src/main/res/$dir/colors.xml").readText()
        return Regex("""<color name="splash_surface">#([0-9A-Fa-f]{8})</color>""").find(xml)!!.groupValues[1].uppercase()
    }

    @Test
    fun `splash_surface resources use the fixed brand background`() {
        assertEquals("values/colors.xml", "FF321117", xmlColor("values"))
        assertEquals("values-night/colors.xml", "FF321117", xmlColor("values-night"))
        assertEquals("values-television/colors.xml", "FF321117", xmlColor("values-television"))
    }

    @Test
    fun `tv is always dark and system mode follows the system`() {
        val system = AppSettings()
        assertEquals(true, useDarkTheme(system, tv = true, systemDark = false))
        assertEquals(false, useDarkTheme(system, tv = false, systemDark = false))
        assertEquals(true, useDarkTheme(system, tv = false, systemDark = true))
        assertEquals(false, useDarkTheme(system.copy(themeMode = com.github.mytv.box.data.ThemeMode.Light), tv = false, systemDark = true))
    }
}
