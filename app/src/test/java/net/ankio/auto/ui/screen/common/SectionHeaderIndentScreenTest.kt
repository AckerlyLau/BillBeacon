package net.ankio.auto.ui.screen.common

import android.app.Application
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import net.ankio.theme.AppSettings
import net.ankio.theme.AutoTheme
import net.ankio.theme.ThemeMode
import net.ankio.theme.settings.ThemeSectionHeader
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SectionHeaderIndentScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun leftOf(mode: ThemeMode): Float {
        compose.setContent {
            AutoTheme(AppSettings(mode, 0)) { ThemeSectionHeader("Header") }
        }
        return compose.onNodeWithText("Header").getUnclippedBoundsInRoot().left.value
    }

    /** 分组标题不贴边：起点 ≥ 16dp（与卡片内容对齐） */
    @Test fun darkMaterialHeaderIsIndented() = assertTrue(leftOf(ThemeMode.DARK) >= 16f)

    @Test fun materialHeaderIsIndented() = assertTrue(leftOf(ThemeMode.LIGHT) >= 16f)
}
