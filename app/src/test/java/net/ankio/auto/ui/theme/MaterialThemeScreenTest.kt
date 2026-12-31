/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.theme

import net.ankio.theme.toast.toastForeground
import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import net.ankio.auto.testing.field
import net.ankio.theme.AnkioTheme
import net.ankio.theme.AutoTheme
import net.ankio.theme.AppSettings
import net.ankio.theme.ThemeMode
import net.ankio.theme.DesignPalette
import net.ankio.theme.ThemeSettings
import net.ankio.theme.compat.ThemeTextField
import net.ankio.theme.currentColorScheme
import net.ankio.theme.seedColorFromThemeKey
import net.ankio.theme.settings.UiSettingsScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h700dp")
class MaterialThemeScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.getSharedPreferences("theme_prefs", Context.MODE_PRIVATE)

    @Before fun setUp() {
        prefs.edit().clear().commit()
        ThemeSettings.init(app)
    }

    @Test fun fixedPalettesKeepForegroundsReadableOnTheirOwnSurfaces() {
        fun verify(foreground: Color, background: Color) {
            val a = foreground.luminance()
            val b = background.luminance()
            val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
            assertTrue("Contrast $ratio for $foreground on $background", ratio >= 4.5f)
        }
        for (c in listOf(DesignPalette.light, DesignPalette.dark)) {
            verify(c.onAccent, c.accent)
            verify(c.accent, c.accentSoft)
            verify(c.muted, c.card)
            verify(c.text, c.tonal)
            verify(c.warm, c.warmSoft)
            verify(c.warning, c.warningSoft)
            verify(c.success, c.successSoft)
            verify(c.danger, c.dangerSoft)
        }
    }

    @Test fun legacyEngineKeyIsIgnoredWhileDarkPaletteAndScaleSurvive() {
        prefs.edit().clear().putString("ui_mode", "miuix").putInt("color_mode", 2)
            .putInt("display_percentage", 110).putString("theme_color", "MATERIAL_BLUE")
            .putBoolean("follow_system_accent", false).commit()
        ThemeSettings.init(app)
        compose.setContent {
            AutoTheme {
                val scheme = MaterialTheme.colorScheme
                val colors = AnkioTheme.design.colors
                val density = LocalDensity.current
                SideEffect {
                    assertEquals(DesignPalette.dark, colors)
                    assertEquals(colors.accent, scheme.primary)
                    assertEquals(colors.bg, scheme.surface)
                    assertEquals(app.resources.displayMetrics.density * 1.1f, density.density, 0.001f)
                    assertEquals(app.resources.configuration.fontScale, density.fontScale, 0.001f)
                }
                UiSettingsScreen(Modifier.verticalScroll(rememberScrollState()))
            }
        }
        compose.onNodeWithTag("appearance:mode").assertExists()
        compose.onNodeWithTag("appearance:preview").assertExists()
        compose.onNodeWithText("Beacon Tonal").assertExists()
        compose.onNodeWithText("Miuix", substring = true, ignoreCase = true).assertDoesNotExist()
        assertEquals("miuix", prefs.getString("ui_mode", null))
        assertEquals("MATERIAL_BLUE", prefs.getString("theme_color", null))
        assertEquals(0, ThemeSettings.keyColor)
    }

    @Test fun switchesBetweenDynamicColorsSeedAndAmoledFromAppearance() {
        var changed = 0
        compose.setContent {
            AutoTheme {
                UiSettingsScreen(Modifier.verticalScroll(rememberScrollState())) { changed++ }
            }
        }
        compose.onNodeWithTag("appearance:mode").performClick()
        compose.onNodeWithText(app.getString(R.string.color_mode_light)).performClick()
        compose.onNodeWithTag("appearance:seed").assertExists()
        compose.onNodeWithTag("appearance:dynamic").performClick()
        assertEquals(dynamicLightColorScheme(app).primary, currentColorScheme(app).primary)
        compose.onNodeWithTag("appearance:dynamic").performClick()
        compose.onNodeWithTag("appearance:seed").performClick()
        compose.onNodeWithText(app.getString(R.string.color_red)).performClick()
        compose.runOnIdle {
            assertEquals("MATERIAL_RED", ThemeSettings.themeColor)
            assertFalse(ThemeSettings.dynamicColor)
        }
        compose.onNodeWithTag("appearance:dynamic").performClick()
        compose.onNodeWithTag("appearance:scale").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(115f)) }
        compose.onNodeWithTag("appearance:amoled").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(ThemeSettings.dynamicColor)
            assertEquals(115, ThemeSettings.displayPercentage)
            assertEquals(ThemeMode.LIGHT, ThemeSettings.mode)
            assertTrue(ThemeSettings.amoled)
            assertEquals(dynamicLightColorScheme(app).surface, currentColorScheme(app).surface)
            assertEquals(7, changed)
        }
        compose.onNodeWithTag("appearance:mode").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.color_mode_dark)).performClick()
        compose.runOnIdle {
            assertEquals(ThemeMode.DARK, ThemeSettings.mode)
            assertEquals(Color.Black, currentColorScheme(app).surface)
            assertEquals(Color.Black, currentColorScheme(app).background)
            assertEquals(8, changed)
        }
        compose.onNodeWithTag("appearance:mode").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.color_mode_system)).performClick()
        compose.onNodeWithTag("appearance:amoled").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(ThemeMode.SYSTEM, ThemeSettings.mode)
            assertTrue(ThemeSettings.dynamicColor)
            assertFalse(ThemeSettings.amoled)
            assertEquals("MATERIAL_RED", ThemeSettings.themeColor)
        }
    }

    @Test fun oldModesMigrateOnceFromEitherGenerationOfThemeXml() {
        for (key in listOf("color_mode", "theme_color_mode")) {
            for (id in 0..6) {
                prefs.edit().clear().putInt(key, id).commit()
                ThemeSettings.init(app)
                val settings = ThemeSettings.getAppSettings()
                assertEquals(when (id) {
                    0, 3 -> ThemeMode.SYSTEM
                    1, 4 -> ThemeMode.LIGHT
                    else -> ThemeMode.DARK
                }, settings.mode)
                assertEquals(id >= 3, settings.dynamicColor)
                assertEquals(id == 6, settings.amoled)
                ThemeSettings.amoled = !settings.amoled
                ThemeSettings.init(app)
                assertEquals(settings.copy(amoled = !settings.amoled), ThemeSettings.getAppSettings())
            }
        }
        prefs.edit().clear().putString("theme_color_mode", "6").putBoolean("follow_system_accent", false)
            .putString("theme_color", "MATERIAL_BLUE").commit()
        ThemeSettings.init(app)
        assertEquals(seedColorFromThemeKey("MATERIAL_BLUE"), ThemeSettings.keyColor)
        assertFalse(ThemeSettings.dynamicColor)
        assertEquals(Color.Black, currentColorScheme(app).surface)
    }

    @Test fun legacyBackupRestoresModeEvenOverExistingPreferencesJustOnce() {
        ThemeSettings.mode = ThemeMode.LIGHT
        val legacy = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        legacy.edit().putString("theme_color_mode", "6").commit()
        ThemeSettings.init(app, legacy)
        assertEquals(ThemeMode.DARK, ThemeSettings.mode)
        assertTrue(ThemeSettings.dynamicColor)
        assertTrue(ThemeSettings.amoled)
        assertFalse(legacy.contains("theme_color_mode"))
        ThemeSettings.mode = ThemeMode.SYSTEM
        ThemeSettings.amoled = false
        ThemeSettings.init(app, legacy)
        assertEquals(ThemeMode.SYSTEM, ThemeSettings.mode)
        assertTrue(ThemeSettings.dynamicColor)
        assertFalse(ThemeSettings.amoled)
    }

    @Test fun stateFieldPreservesCursorAndFocusAndAcceptsOnlyModelApprovedText() {
        var value by mutableStateOf("13")
        compose.setContent {
            AutoTheme {
                ThemeTextField(value, { if (it.all(Char::isDigit)) value = it }, Modifier.testTag("amount"))
            }
        }
        val input = compose.field("amount").performClick()
        input.performTextInputSelection(TextRange(1))
        input.performTextInput("2")
        input.assertTextEquals("123").assertIsFocused()
        assertEquals(TextRange(2), input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        input.performTextReplacement("bad")
        input.assertTextEquals("123")
        compose.runOnIdle { value = "87" }
        input.assertTextEquals("87").assertIsFocused()
        input.performTextInput("9")
        compose.runOnIdle { assertEquals("879", value) }
    }

    @Test fun secureFieldMasksInputAndKeepsItSeparateFromPlainText() {
        var value by mutableStateOf("")
        compose.setContent {
            AutoTheme {
                Column {
                    ThemeTextField("abc", {}, Modifier.testTag("plain"))
                    ThemeTextField(value, { value = it }, Modifier.testTag("password"), secure = true)
                }
            }
        }
        val password = compose.field("password")
        password.performTextReplacement("example")
        compose.runOnIdle { assertEquals("example", value) }
        val config = password.fetchSemanticsNode().config
        assertTrue(SemanticsProperties.Password in config)
        assertFalse(SemanticsActions.CopyText in config)
        assertEquals("•".repeat(value.length), config[SemanticsProperties.EditableText].text)
        assertEquals("•".repeat(value.length), config[SemanticsProperties.InputText].text)
        // SecureTextField 在排版阶段逐个替换码点，校验实际渲染的字符。
        val layouts = mutableListOf<TextLayoutResult>()
        password.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val rendered = layouts.single().layoutInput.text.text
        assertEquals(value.length, rendered.length)
        assertTrue(rendered.none(Char::isLetterOrDigit))
        compose.field("plain").assertTextEquals("abc")
    }

    @Test fun toastTextAlwaysContrastsWithItsActualSemanticBackground() {
        var mode by mutableStateOf(AppSettings(ThemeMode.LIGHT, 0))
        var backgrounds = emptyList<Color>()
        compose.setContent {
            AutoTheme(appSettings = mode) {
                val c = AnkioTheme.semantic
                SideEffect { backgrounds = listOf(c.info.text, c.warning.text, c.error.text, c.success.text) }
            }
        }
        for (candidate in listOf(
            AppSettings(ThemeMode.LIGHT, 0), AppSettings(ThemeMode.DARK, 0),
            AppSettings(ThemeMode.DARK, 0, dynamicColor = true),
            AppSettings(ThemeMode.DARK, 0, dynamicColor = true, amoled = true),
            AppSettings(ThemeMode.DARK, 0, amoled = true),
        )) {
            compose.runOnIdle { mode = candidate }
            compose.runOnIdle {
                assertEquals(4, backgrounds.size)
                backgrounds.forEach { bg ->
                    val y = bg.luminance()
                    val fg = toastForeground(bg).luminance()
                    assertTrue((maxOf(y, fg) + .05f) / (minOf(y, fg) + .05f) >= 4.5f)
                }
            }
        }
    }
}
