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

import android.app.Activity
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

private val AppTypography = DesignType().let { type ->
    Typography(
        bodyLarge = type.rowTitle.copy(fontWeight = FontWeight.Normal),
        bodyMedium = type.body,
        bodySmall = type.rowSub,
        labelLarge = type.button,
        labelSmall = type.caption,
        titleMedium = type.cardTitle,
        titleSmall = type.rowTitle,
        headlineMedium = type.subPageTitle,
        headlineLarge = type.pageTitle,
    )
}

/** Compose 侧业务扩展色的 CompositionLocal */
internal val LocalAppExtraColors = staticCompositionLocalOf<AppExtraColors> {
    error("AppExtraColors 未通过 AutoTheme 初始化")
}

/**
 * 界面缩放（「显示比例」）的真正入口。
 *
 * 基准密度取自 `LocalContext` 的 `displayMetrics`，**不是** [LocalDensity]：
 * ThemeToast / ThemeSheetWindow / ThemeLoadingDialog 各自开新窗口，
 * 窗口的 LocalDensity 是系统原始密度。若以 LocalDensity 为基准，悬浮窗内容就不会被缩放，
 * 与 Activity 内的排版不一致。以设备密度为基准则所有窗口结果一致。
 */
@Composable
internal fun scaledDisplayDensity(scale: Float): Density {
    val metrics = LocalContext.current.resources.displayMetrics
    val fontScale = LocalContext.current.resources.configuration.fontScale
    return remember(metrics.density, fontScale, scale) {
        Density(
            density = metrics.density * scale,
            // dp 密度已缩放一次，sp 只叠加系统字体偏好，避免 130% 变成 169%。
            fontScale = fontScale,
        )
    }
}

@Composable
fun AutoTheme(
    appSettings: AppSettings? = null,
    content: @Composable () -> Unit
) {
    val settings = appSettings ?: ThemeSettings.getAppSettings()
    val systemDark = isSystemInDarkTheme()
    val darkTheme = settings.mode.isDark(systemDark)
    val context = LocalContext.current
    val fixedPalette = !settings.dynamicColor && settings.keyColor == 0
    val scheme = remember(settings, darkTheme, context) {
        resolveColorScheme(context, settings, darkTheme)
    }
    val black = darkTheme && settings.amoled
    val tokens = remember(scheme, darkTheme, fixedPalette, black) {
        val palette = if (fixedPalette) DesignPalette.of(darkTheme) else DesignPalette.fromScheme(scheme, darkTheme)
        DesignTokens(
            colors = if (black) palette.copy(bg = Color.Black) else palette,
            fixedPalette = fixedPalette,
        )
    }
    val extraColors = remember(tokens) { DesignPalette.extraColors(tokens.colors) }
    LaunchedEffect(context, darkTheme) { applyStatusBarStyle(context, darkTheme) }

    // 全局缩放：把设备 density 按用户设置的百分比放缩，影响所有子组件的 dp/sp。
    // 修改 LocalDensity 后整棵子树自动按新密度重新测量。
    val scaledDensity = scaledDisplayDensity(settings.displayPercentage / 100f)

    CompositionLocalProvider(
        LocalDensity provides scaledDensity,
        LocalDesignTokens provides tokens,
        LocalAppExtraColors provides extraColors,
    ) {
        MaterialTheme(
            colorScheme = scheme,
            shapes = AppShapes,
            typography = AppTypography,
            content = content,
        )
    }
}

/** 网页和 Compose 使用相同的固定色、动态色、种子色和 AMOLED 处理。 */
fun currentColorScheme(context: Context): ColorScheme =
    resolveColorScheme(context, ThemeSettings.getAppSettings(), ThemeSettings.shouldUseDarkTheme(context))

private fun resolveColorScheme(context: Context, settings: AppSettings, dark: Boolean): ColorScheme {
    val scheme = when {
        settings.dynamicColor -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        settings.keyColor != 0 -> colorSchemeFromSeed(settings.keyColor, dark)
        else -> DesignPalette.materialScheme(dark)
    }
    return if (settings.amoled && dark) scheme.copy(background = Color.Black, surface = Color.Black) else scheme
}

/** 同步状态栏与导航栏图标深浅，仅当 context 是 Activity 时生效。 */
private fun applyStatusBarStyle(context: Context, darkTheme: Boolean) {
    val window = (context as? Activity)?.window ?: return
    WindowInsetsControllerCompat(window, window.decorView).apply {
        isAppearanceLightStatusBars = !darkTheme
        isAppearanceLightNavigationBars = !darkTheme
    }
}
