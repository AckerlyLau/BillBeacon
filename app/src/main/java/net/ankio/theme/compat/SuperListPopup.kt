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
 *  WITHOUT WARRANTIES OR CONDITIONS FOR A PARTICULAR PURPOSE.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.theme.compat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import net.ankio.theme.AnkioTheme

/** 菜单锚定在触发控件下方，空间不足时向上展开。 */
@Composable
fun ThemeSuperListPopup(
    show: Boolean,
    onDismissRequest: () -> Unit,
    popupModifier: Modifier = Modifier,
    offset: IntOffset = IntOffset.Zero,
    maxHeight: Dp? = null,
    minWidth: Dp = 200.dp,
    content: @Composable () -> Unit,
) {
    if (!show) return
    Popup(
        popupPositionProvider = remember(offset) { AnchoredListPopupPositionProvider(offset) },
        onDismissRequest = onDismissRequest,
    ) {
        Surface(
            modifier = popupModifier.widthIn(min = minWidth, max = 320.dp)
                .then(if (maxHeight != null) Modifier.heightIn(max = maxHeight) else Modifier),
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 3.dp,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.width(IntrinsicSize.Max).verticalScroll(rememberScrollState())) {
                content()
            }
        }
    }
}

@Composable
fun ThemeListPopupColumn(content: @Composable () -> Unit) {
    Column { content() }
}

@Composable
fun ThemeListPopupItem(
    text: String,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        color = Color.Transparent,
    ) {
        ThemeText(
            text = text,
            style = AnkioTheme.textStyles.body1,
            color = AnkioTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

private class AnchoredListPopupPositionProvider(private val offset: IntOffset) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val start = if (layoutDirection == LayoutDirection.Rtl) anchorBounds.right - popupContentSize.width
            else anchorBounds.left
        val x = (start + offset.x).coerceIn(0, maxX)
        val below = anchorBounds.bottom + offset.y
        val y = if (below + popupContentSize.height <= windowSize.height) below
            else (anchorBounds.top - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}
