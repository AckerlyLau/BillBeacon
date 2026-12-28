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

package net.ankio.auto.ui.screen.intro

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import net.ankio.theme.AnkioTheme

/** 欢迎和完成页共用同一组可承载正文的浅层表面。 */
@Composable
internal fun Modifier.introBackdrop(): Modifier {
    val colors = AnkioTheme.design.colors
    val angle by rememberInfiniteTransition(label = "breathing").animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(5000, easing = LinearEasing)),
        label = "angle",
    )
    return drawBehind {
        val radius = size.maxDimension * 0.75f
        if (radius <= 0f) return@drawBehind
        val offset = Offset(size.width * cos(angle), size.height * sin(angle)) * 0.25f
        drawRect(Brush.radialGradient(listOf(colors.accentSoft, colors.tonal, colors.bg), center + offset, radius))
    }
}
