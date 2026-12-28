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

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Beacon Tonal 的表面与语义色。强调色用于文字、选中态和主操作，暖色用于辅助信息。 */
@Immutable
data class DesignColors(
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    /** 一级概览、二级分组和输入底色，保持不透明，嵌套时不叠色。 */
    val tonal: Color,
    val tonalLow: Color,
    val warm: Color,
    val warmSoft: Color,
    /** 环图、装饰图形的亮色，文字请用 warm。 */
    val highlight: Color,
    val bg: Color,
    val card: Color,
    val text: Color,
    val muted: Color,
    val line: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
) {
    /** 同一分类在图形和图例中的颜色由下标确定。 */
    fun chartColor(index: Int): Color = when (index % 8) {
        0 -> accent
        1 -> highlight
        2 -> success
        3 -> danger
        4 -> Color(0xFF9B81C9)
        5 -> Color(0xFF488FA9)
        6 -> Color(0xFFBA7194)
        else -> Color(0xFF8492A8)
    }
}

/** 尺寸令牌 */
@Immutable
data class DesignDimens(
    val pageMargin: Dp = 16.dp,
    val cardRadius: Dp = 22.dp,
    val joinRadius: Dp = 5.dp,
    val cardPadding: Dp = 16.dp,
    val sectionGap: Dp = 18.dp,
    val itemGap: Dp = 12.dp,
    val rowAvatar: Dp = 38.dp,
    val rowAvatarRadius: Dp = 12.dp,
    val quickIcon: Dp = 44.dp,
    val quickIconRadius: Dp = 14.dp,
    val emptyIcon: Dp = 56.dp,
    val emptyIconRadius: Dp = 18.dp,
    val buttonRadius: Dp = 24.dp,
    val fieldRadius: Dp = 16.dp,
    val sheetRadius: Dp = 28.dp,
    val tabBarHeight: Dp = 64.dp,
)

/** 排版令牌 */
@Immutable
data class DesignType(
    val pageTitle: TextStyle = TextStyle(fontSize = 25.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold),
    val subPageTitle: TextStyle = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
    val pageSubtitle: TextStyle = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    val sectionLabel: TextStyle = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
    val bigNumber: TextStyle = TextStyle(
        fontSize = 36.sp, lineHeight = 43.sp, fontWeight = FontWeight.Bold,
        fontFeatureSettings = "tnum",
    ),
    val sheetAmount: TextStyle = TextStyle(
        fontSize = 40.sp, lineHeight = 46.sp, fontWeight = FontWeight.Bold,
        fontFeatureSettings = "tnum", textAlign = TextAlign.Center,
    ),
    val cardTitle: TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    val rowTitle: TextStyle = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium),
    val rowSub: TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    val body: TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    val caption: TextStyle = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
    val amount: TextStyle = TextStyle(
        fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum",
    ),
    val button: TextStyle = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold),
)

@Immutable
data class DesignTokens(
    val colors: DesignColors,
    val dimens: DesignDimens = DesignDimens(),
    val type: DesignType = DesignType(),
    /** true=使用设计稿固定调色板；false=Monet 模式派生 */
    val fixedPalette: Boolean = true,
)

object DesignPalette {
    val Accent = Color(0xFF50559E)
    val AccentDark = Color(0xFFC1C5FF)

    val light = DesignColors(
        accent = Accent,
        onAccent = Color.White,
        accentSoft = Color(0xFFE1E3FF),
        tonal = Color(0xFFE9EAFB),
        tonalLow = Color(0xFFF1F1FB),
        warm = Color(0xFF884E10),
        warmSoft = Color(0xFFFFEFD6),
        highlight = Color(0xFFF1B75A),
        bg = Color(0xFFF8F8FE),
        card = Color.White,
        text = Color(0xFF23243B),
        muted = Color(0xFF666983),
        line = Color(0xFFDEDFF0),
        success = Color(0xFF166E60),
        successSoft = Color(0xFFE0F3EC),
        warning = Color(0xFF97510C),
        warningSoft = Color(0xFFFFEBD4),
        danger = Color(0xFFB73246),
        dangerSoft = Color(0xFFFDE8EC),
    )

    val dark = DesignColors(
        accent = AccentDark,
        onAccent = Color(0xFF1D2355),
        accentSoft = Color(0xFF383F73),
        tonal = Color(0xFF2C2F4B),
        tonalLow = Color(0xFF252739),
        warm = Color(0xFFF3C379),
        warmSoft = Color(0xFF503A20),
        highlight = Color(0xFFF1B75A),
        bg = Color(0xFF11121D),
        card = Color(0xFF212333),
        text = Color(0xFFEEEDFF),
        muted = Color(0xFFB5B5CD),
        line = Color(0xFF3A3C52),
        success = Color(0xFF83DBBF),
        successSoft = Color(0xFF183D39),
        warning = Color(0xFFFFBE79),
        warningSoft = Color(0xFF4A3325),
        danger = Color(0xFFFFA7B2),
        dangerSoft = Color(0xFF502932),
    )

    fun of(dark: Boolean): DesignColors = if (dark) this.dark else light

    /** 动态色/种子色沿用用户的主色和系统前景色。低阶表面取自同一张色板。 */
    fun fromScheme(s: ColorScheme, dark: Boolean): DesignColors {
        val card = if (dark) s.surfaceContainerLow else s.surfaceContainerLowest
        return of(dark).copy(
            accent = s.primary,
            onAccent = s.onPrimary,
            // 厂商动态色的 primaryContainer 可能接近 primary 本身。
            // 在真实卡片表面上仅叠加少量主色，区分选中、总览和输入三级表面。
            accentSoft = lerp(card, s.primary, if (dark) .21f else .15f),
            tonal = lerp(card, s.primary, if (dark) .12f else .085f),
            tonalLow = lerp(card, s.primary, .055f),
            bg = s.background,
            card = card,
            text = s.onSurface,
            muted = s.onSurfaceVariant,
            line = s.outlineVariant,
        )
    }

    /** 固定配色与 Material 组件共用角色，弹层始终使用可承载表单的卡片底。 */
    fun materialScheme(dark: Boolean): ColorScheme {
        val c = of(dark)
        return colorSchemeFromSeed(c.accent.toArgb(), dark).copy(
            primary = c.accent,
            onPrimary = c.onAccent,
            primaryContainer = c.accentSoft,
            onPrimaryContainer = c.accent,
            secondary = c.accent,
            onSecondary = c.onAccent,
            secondaryContainer = c.tonal,
            onSecondaryContainer = c.accent,
            tertiary = c.warm,
            tertiaryContainer = c.warmSoft,
            onTertiaryContainer = c.warm,
            background = c.bg,
            onBackground = c.text,
            surface = c.bg,
            onSurface = c.text,
            surfaceVariant = c.tonalLow,
            onSurfaceVariant = c.muted,
            surfaceContainerLowest = c.card,
            surfaceContainerLow = c.card,
            surfaceContainer = c.tonalLow,
            surfaceContainerHigh = c.card,
            surfaceContainerHighest = c.tonal,
            surfaceTint = c.accent,
            outline = c.muted,
            outlineVariant = c.line,
            error = c.danger,
            errorContainer = c.dangerSoft,
            onErrorContainer = c.danger,
        )
    }

    fun extraColors(c: DesignColors) = AppExtraColors(
        info = SemanticColorPair(c.accent, c.accentSoft),
        warning = SemanticColorPair(c.warning, c.warningSoft),
        error = SemanticColorPair(c.danger, c.dangerSoft),
        success = SemanticColorPair(c.success, c.successSoft),
    )
}

internal val LocalDesignTokens = staticCompositionLocalOf { DesignTokens(DesignPalette.light) }
