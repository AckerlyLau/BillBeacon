/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.SchemeTonalSpot

/**
 * 颜色模式：7 种。
 *
 * 0: 跟随系统(固定色), 1: 浅色(固定色), 2: 深色(固定色)
 * 3: 跟随系统(Monet), 4: 浅色(Monet), 5: 深色(Monet), 6: 深色 AMOLED
 */
enum class ColorMode(val value: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2),
    MONET_SYSTEM(3),
    MONET_LIGHT(4),
    MONET_DARK(5),
    DARK_AMOLED(6);

    companion object {
        fun fromValue(value: Int) = entries.find { it.value == value } ?: SYSTEM
    }

    val isSystem: Boolean get() = value == 0 || value == 3
    val isDark: Boolean get() = value == 2 || value == 5 || value == 6
    val isAmoled: Boolean get() = value == 6
    val isMonet: Boolean get() = value >= 3
}

/**
 * 主题配置：颜色模式 + 强调色 + 显示比例。
 * @param keyColor 0=跟随系统动态色，否则为种子色 ARGB
 * @param displayPercentage 全局缩放百分比（影响 [androidx.compose.ui.platform.LocalDensity]，默认 100）
 */
data class AppSettings(
    val colorMode: ColorMode,
    val keyColor: Int,
    val displayPercentage: Int = 100,
)

/**
 * 单类语义色的 text（主色/文字）与 bg（背景色）配对。
 * text 用于图标、文字；bg 用于容器、高亮背景。
 */
@Immutable
data class SemanticColorPair(
    val text: Color,
    val bg: Color,
)

/**
 * 四类语义色：信息、警告、错误、成功。
 * 不属于标准 Material 3 token，业务层通过 [AnkioTheme.semantic] 使用。
 */
@Immutable
data class AppExtraColors(
    val info: SemanticColorPair,
    val warning: SemanticColorPair,
    val error: SemanticColorPair,
    val success: SemanticColorPair,
)

/** 沿用原主题色键，旧配置中的未知值回落至默认紫色。 */
private val seeds = mapOf(
    "MATERIAL_DEFAULT" to 0xFF6750A4.toInt(),
    "MATERIAL_SAKURA" to 0xFFFF9CA8.toInt(),
    "MATERIAL_RED" to 0xFFF44336.toInt(),
    "MATERIAL_PINK" to 0xFFE91E63.toInt(),
    "MATERIAL_PURPLE" to 0xFF9C27B0.toInt(),
    "MATERIAL_DEEP_PURPLE" to 0xFF673AB7.toInt(),
    "MATERIAL_INDIGO" to 0xFF3F51B5.toInt(),
    "MATERIAL_BLUE" to 0xFF2196F3.toInt(),
    "MATERIAL_LIGHT_BLUE" to 0xFF03A9F4.toInt(),
    "MATERIAL_CYAN" to 0xFF00BCD4.toInt(),
    "MATERIAL_TEAL" to 0xFF009688.toInt(),
    "MATERIAL_GREEN" to 0xFF4FAF50.toInt(),
    "MATERIAL_LIGHT_GREEN" to 0xFF8BC3A4.toInt(),
    "MATERIAL_LIME" to 0xFFCDDC39.toInt(),
    "MATERIAL_YELLOW" to 0xFFFFEB3B.toInt(),
    "MATERIAL_AMBER" to 0xFFFFC107.toInt(),
    "MATERIAL_ORANGE" to 0xFFFF9800.toInt(),
    "MATERIAL_DEEP_ORANGE" to 0xFFFF5722.toInt(),
    "MATERIAL_BROWN" to 0xFF795548.toInt(),
    "MATERIAL_BLUE_GREY" to 0xFF607D8F.toInt(),
)

fun seedColorFromThemeKey(themeKey: String): Int = seeds[themeKey] ?: seeds.getValue("MATERIAL_DEFAULT")

private fun Int.toComposeColor(): Color = Color(this)

/**
 * 使用 Material 自带的色彩算法从种子色生成 ColorScheme。
 */
fun colorSchemeFromSeed(seedColor: Int, darkTheme: Boolean): ColorScheme {
    val scheme = SchemeTonalSpot(Hct.fromInt(seedColor), darkTheme, 0.0)

    return ColorScheme(
        primary = scheme.primary.toComposeColor(),
        onPrimary = scheme.onPrimary.toComposeColor(),
        primaryContainer = scheme.primaryContainer.toComposeColor(),
        onPrimaryContainer = scheme.onPrimaryContainer.toComposeColor(),
        inversePrimary = scheme.inversePrimary.toComposeColor(),
        secondary = scheme.secondary.toComposeColor(),
        onSecondary = scheme.onSecondary.toComposeColor(),
        secondaryContainer = scheme.secondaryContainer.toComposeColor(),
        onSecondaryContainer = scheme.onSecondaryContainer.toComposeColor(),
        tertiary = scheme.tertiary.toComposeColor(),
        onTertiary = scheme.onTertiary.toComposeColor(),
        tertiaryContainer = scheme.tertiaryContainer.toComposeColor(),
        onTertiaryContainer = scheme.onTertiaryContainer.toComposeColor(),
        background = scheme.background.toComposeColor(),
        onBackground = scheme.onBackground.toComposeColor(),
        surface = scheme.surface.toComposeColor(),
        onSurface = scheme.onSurface.toComposeColor(),
        surfaceVariant = scheme.surfaceVariant.toComposeColor(),
        onSurfaceVariant = scheme.onSurfaceVariant.toComposeColor(),
        surfaceTint = scheme.surfaceTint.toComposeColor(),
        inverseSurface = scheme.inverseSurface.toComposeColor(),
        inverseOnSurface = scheme.inverseOnSurface.toComposeColor(),
        error = scheme.error.toComposeColor(),
        onError = scheme.onError.toComposeColor(),
        errorContainer = scheme.errorContainer.toComposeColor(),
        onErrorContainer = scheme.onErrorContainer.toComposeColor(),
        outline = scheme.outline.toComposeColor(),
        outlineVariant = scheme.outlineVariant.toComposeColor(),
        scrim = scheme.scrim.toComposeColor(),
        surfaceBright = scheme.surfaceBright.toComposeColor(),
        surfaceDim = scheme.surfaceDim.toComposeColor(),
        surfaceContainer = scheme.surfaceContainer.toComposeColor(),
        surfaceContainerHigh = scheme.surfaceContainerHigh.toComposeColor(),
        surfaceContainerHighest = scheme.surfaceContainerHighest.toComposeColor(),
        surfaceContainerLow = scheme.surfaceContainerLow.toComposeColor(),
        surfaceContainerLowest = scheme.surfaceContainerLowest.toComposeColor(),
        primaryFixed = scheme.primaryFixed.toComposeColor(),
        primaryFixedDim = scheme.primaryFixedDim.toComposeColor(),
        onPrimaryFixed = scheme.onPrimaryFixed.toComposeColor(),
        onPrimaryFixedVariant = scheme.onPrimaryFixedVariant.toComposeColor(),
        secondaryFixed = scheme.secondaryFixed.toComposeColor(),
        secondaryFixedDim = scheme.secondaryFixedDim.toComposeColor(),
        onSecondaryFixed = scheme.onSecondaryFixed.toComposeColor(),
        onSecondaryFixedVariant = scheme.onSecondaryFixedVariant.toComposeColor(),
        tertiaryFixed = scheme.tertiaryFixed.toComposeColor(),
        tertiaryFixedDim = scheme.tertiaryFixedDim.toComposeColor(),
        onTertiaryFixed = scheme.onTertiaryFixed.toComposeColor(),
        onTertiaryFixedVariant = scheme.onTertiaryFixedVariant.toComposeColor(),
    )
}

/** 返回业务扩展色，根据深浅模式提供适配的 text/bg 配色 */
fun appExtraColors(darkTheme: Boolean): AppExtraColors {
    return if (darkTheme) {
        AppExtraColors(
            info = SemanticColorPair(text = Color(0xFF64B5F6), bg = Color(0x3364B5F6)),
            warning = SemanticColorPair(text = Color(0xFFFFB74D), bg = Color(0x33FFB74D)),
            error = SemanticColorPair(text = Color(0xFFEF5350), bg = Color(0x33EF5350)),
            success = SemanticColorPair(text = Color(0xFF66BB6A), bg = Color(0x3366BB6A)),
        )
    } else {
        AppExtraColors(
            info = SemanticColorPair(text = Color(0xFF1976D2), bg = Color(0x1F1976D2)),
            warning = SemanticColorPair(text = Color(0xFFF57C00), bg = Color(0x1FF57C00)),
            error = SemanticColorPair(text = Color(0xFFC62828), bg = Color(0x1FC62828)),
            success = SemanticColorPair(text = Color(0xFF2E7D32), bg = Color(0x1F2E7D32)),
        )
    }
}
