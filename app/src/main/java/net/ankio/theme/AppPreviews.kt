/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.theme

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameterProvider

data class ThemePreviewConfig(val name: String, val appSettings: AppSettings)

class ThemePreviewParameterProvider : PreviewParameterProvider<ThemePreviewConfig> {
    private val configs = listOf(ColorMode.LIGHT, ColorMode.DARK, ColorMode.MONET_LIGHT, ColorMode.MONET_DARK, ColorMode.DARK_AMOLED)
        .map { mode ->
            val seed = if (mode.isMonet) "MATERIAL_RED" else "MATERIAL_DEFAULT"
            ThemePreviewConfig(mode.name, AppSettings(mode, seedColorFromThemeKey(seed)))
        }

    override val values = configs.asSequence()
    override fun getDisplayName(index: Int): String? = configs.getOrNull(index)?.name
}

@Preview(widthDp = 390, heightDp = 320)
annotation class PreviewAll

@Composable
fun PreviewAllThemes(config: ThemePreviewConfig, content: @Composable () -> Unit) {
    ThemeSettings.init(LocalContext.current)
    val override = Configuration(LocalConfiguration.current).apply {
        uiMode = if (config.appSettings.colorMode.isDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
    }
    CompositionLocalProvider(LocalConfiguration provides override) {
        AutoTheme(config.appSettings) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
        }
    }
}
