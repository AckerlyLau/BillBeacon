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

package net.ankio.theme.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Percent
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.DesignPalette
import net.ankio.theme.ThemeMode
import net.ankio.theme.ThemeSettings
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.seedColorFromThemeKey

/** 明暗、壁纸取色、深色下的纯黑背景彼此独立。 */
@Composable
fun UiSettingsScreen(
    modifier: Modifier = Modifier,
    moreSettings: @Composable () -> Unit = {},
    onThemeChanged: () -> Unit = {},
) {
    var mode by remember { mutableStateOf(ThemeSettings.mode) }
    var dynamic by remember { mutableStateOf(ThemeSettings.dynamicColor) }
    var seed by remember { mutableStateOf(ThemeSettings.themeColor) }
    var amoled by remember { mutableStateOf(ThemeSettings.amoled) }

    Column(modifier.fillMaxWidth().padding(horizontal = AnkioTheme.design.dimens.pageMargin)) {
        PalettePreview(seed, dynamic)
        ThemeSectionHeader(stringResource(R.string.theme_section_appearance))
        AppearanceChoice(
            modifier = Modifier.testTag("appearance:mode"),
            title = stringResource(R.string.theme_color_mode),
            subtitle = stringResource(R.string.theme_color_mode_summary),
            icon = Icons.Filled.DarkMode,
            position = SettingCardPosition.First,
            selected = mode,
            options = listOf(
                ThemeMode.SYSTEM to stringResource(R.string.color_mode_system),
                ThemeMode.LIGHT to stringResource(R.string.color_mode_light),
                ThemeMode.DARK to stringResource(R.string.color_mode_dark),
            ),
        ) {
            mode = it
            ThemeSettings.mode = it
            onThemeChanged()
        }
        ThemeSettingSwitch(
            title = stringResource(R.string.theme_follow_system_accent),
            summary = stringResource(R.string.theme_follow_system_accent_summary),
            checked = dynamic,
            onCheckedChange = {
                dynamic = it
                ThemeSettings.dynamicColor = it
                onThemeChanged()
            },
            startAction = { Icon(Icons.Filled.WaterDrop, null, tint = AnkioTheme.colorScheme.primary) },
            modifier = Modifier.testTag("appearance:dynamic"),
            position = if (dynamic) SettingCardPosition.Last else SettingCardPosition.Middle,
        )
        if (!dynamic) {
            AppearanceChoice(
                modifier = Modifier.testTag("appearance:seed"),
                title = stringResource(R.string.theme_theme_color),
                subtitle = stringResource(R.string.theme_theme_color_summary),
                icon = Icons.Filled.Palette,
                position = SettingCardPosition.Last,
                selected = seed,
                options = listOf(ThemeSettings.BEACON to stringResource(R.string.theme_default_seed)) +
                    stringArrayResource(R.array.color_values).zip(stringArrayResource(R.array.color_texts)),
                swatch = { if (it == ThemeSettings.BEACON) DesignPalette.light.accent else Color(seedColorFromThemeKey(it)) },
            ) {
                seed = it
                ThemeSettings.themeColor = it
                onThemeChanged()
            }
        }
        ThemeSectionHeader(stringResource(R.string.theme_section_display))
        DisplayScale(onThemeChanged)
        ThemeSettingSwitch(
            title = stringResource(R.string.theme_amoled_black),
            summary = stringResource(R.string.theme_amoled_black_summary),
            checked = amoled,
            onCheckedChange = {
                amoled = it
                ThemeSettings.amoled = it
                onThemeChanged()
            },
            startAction = { Icon(Icons.Filled.BrightnessLow, null, tint = AnkioTheme.colorScheme.primary) },
            modifier = Modifier.testTag("appearance:amoled"),
            position = SettingCardPosition.Last,
        )
        moreSettings()
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PalettePreview(seed: String, dynamic: Boolean) {
    val d = AnkioTheme.design
    val c = d.colors
    val caption = when {
        dynamic -> R.string.theme_palette_wallpaper
        seed == ThemeSettings.BEACON -> R.string.theme_beacon
        else -> R.string.theme_palette_custom
    }
    ThemeCard(
        modifier = Modifier.fillMaxWidth().testTag("appearance:preview"),
        containerColor = c.tonal,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                ThemeText(stringResource(caption), d.type.cardTitle, c.text)
                ThemeText(stringResource(R.string.theme_current_palette), d.type.rowSub, c.muted)
            }
            Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
                listOf(c.accent, c.highlight, c.success, c.card).forEach { color ->
                    Box(Modifier.size(30.dp).background(color, CircleShape).border(2.dp, c.tonal, CircleShape))
                }
            }
        }
    }
}

@Composable
private fun <T> AppearanceChoice(
    modifier: Modifier,
    title: String,
    subtitle: String,
    icon: ImageVector,
    position: SettingCardPosition,
    selected: T,
    options: List<Pair<T, String>>,
    swatch: ((T) -> Color)? = null,
    onChoice: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SettingCard(
            icon = { Icon(icon, null, tint = AnkioTheme.colorScheme.primary) },
            title = title,
            subtitle = subtitle,
            trailingValue = options.firstOrNull { it.first == selected }?.second ?: options.first().second,
            position = position,
            modifier = modifier,
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (key, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = swatch?.let { color ->
                        { Box(Modifier.size(20.dp).background(color(key), CircleShape)) }
                    },
                    onClick = {
                        expanded = false
                        onChoice(key)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DisplayScale(onThemeChanged: () -> Unit) {
    var percentage by remember { mutableIntStateOf(ThemeSettings.displayPercentage) }
    val state = rememberSliderState(
        value = percentage.toFloat(),
        steps = ThemeSettings.displayPercentageSliderSteps,
        trackRange = ThemeSettings.displayPercentageValueRange,
    )
    val d = AnkioTheme.design
    ThemeCard(shape = SettingCardPosition.First.toShape(), modifier = Modifier.fillMaxWidth().padding(vertical = 1.5.dp)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(38.dp).background(d.colors.tonalLow, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Percent, null, tint = AnkioTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    ThemeText(stringResource(R.string.theme_display_percentage), d.type.rowTitle, d.colors.text)
                    ThemeText(stringResource(R.string.theme_display_percentage_summary), d.type.rowSub, d.colors.muted)
                }
                ThemeText("$percentage%", d.type.rowTitle, d.colors.accent)
            }
            Spacer(Modifier.height(8.dp))
            Slider(
                state = state,
                modifier = Modifier.fillMaxWidth().testTag("appearance:scale"),
                onValueChange = { percentage = ThemeSettings.snapDisplayPercentage(it) },
                onValueChangeFinished = {
                    // 仅在松手后写入并请求刷新，避免拖动过程中反复重建 Activity。
                    ThemeSettings.displayPercentage = percentage
                    onThemeChanged()
                },
            )
        }
    }
}
