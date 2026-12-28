package net.ankio.auto.ui.theme

import android.app.Application
import androidx.compose.ui.graphics.toArgb
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.ui.api.toARGBHex
import net.ankio.auto.ui.api.toHex
import net.ankio.theme.ColorMode
import net.ankio.theme.ThemeSettings
import net.ankio.theme.seedColorFromThemeKey
import net.ankio.theme.colorSchemeFromSeed
import net.ankio.theme.currentColorScheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 非 Compose 场景（WebView CSS 注入）的配色来自应用主题，而非 Material View 属性 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ThemeColorsTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() { ThemeSettings.init(app) }

    @Test fun currentSchemeFollowsThemeSettings() {
        ThemeSettings.colorMode = ColorMode.MONET_LIGHT.value
        ThemeSettings.themeColor = "MATERIAL_BLUE"
        val expected = colorSchemeFromSeed(seedColorFromThemeKey("MATERIAL_BLUE"), darkTheme = false)
        val actual = currentColorScheme(app)
        assertEquals(expected.primary.toArgb(), actual.primary.toArgb())
        assertEquals(expected.surface.toArgb(), actual.surface.toArgb())
    }

    @Test fun hexHelpers() {
        assertEquals("#123456", 0xFF123456.toInt().toHex())
        assertEquals("#12345680", 0x80123456.toInt().toARGBHex())
    }
}
