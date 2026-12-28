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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable

/** 屏幕与弹窗共享的 Material 配色、业务状态色和排版。 */
object AnkioTheme {
    val colorScheme: ColorScheme
        @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme

    val semantic: AppExtraColors
        @Composable @ReadOnlyComposable get() = LocalAppExtraColors.current

    val design: DesignTokens
        @Composable @ReadOnlyComposable get() = LocalDesignTokens.current

    val textStyles: ThemeTextStyles
        @Composable @ReadOnlyComposable get() = ThemeTextStyles(MaterialTheme.typography)
}

@Immutable
@JvmInline
value class ThemeTextStyles(private val type: Typography) {
    val main get() = type.bodyLarge
    val body1 get() = type.bodyLarge
    val body2 get() = type.bodyMedium
    val button get() = type.labelLarge
    val footnote1 get() = type.bodySmall
    val footnote2 get() = type.labelSmall
    val subtitle get() = type.titleSmall
    val title1 get() = type.headlineLarge
    val title2 get() = type.headlineMedium
    val title3 get() = type.titleMedium
    val title4 get() = type.titleSmall
}
