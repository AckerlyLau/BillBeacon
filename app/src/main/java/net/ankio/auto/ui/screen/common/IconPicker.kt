/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCircularProgressIndicator
import net.ankio.theme.compat.ThemeText

/** 分类、账本与资产共用推荐条。候选与下方完整网格共享选中态，搜索不隐藏推荐。 */
internal fun <T> LazyGridScope.iconSuggestions(
    loading: Boolean,
    issue: AiNotice?,
    suggestions: List<T>,
    option: @Composable (Int, T) -> Unit,
) {
    if (loading) item(span = { GridItemSpan(maxLineSpan) }) {
        val d = AnkioTheme.design
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeCircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            ThemeText(stringResource(R.string.category_icon_picking), d.type.rowSub, d.colors.muted)
        }
    }
    if (issue != null) item(span = { GridItemSpan(maxLineSpan) }) {
        val d = AnkioTheme.design
        ThemeText(issue.text(), d.type.rowSub, d.colors.danger)
    }
    if (suggestions.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
        val d = AnkioTheme.design
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemeText(stringResource(R.string.category_icon_picks), d.type.rowTitle, d.colors.accent)
                ThemeText(stringResource(R.string.category_icon_preview), d.type.caption, d.colors.muted, Modifier.weight(1f))
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(suggestions) { i, item -> option(i, item) }
            }
        }
    }
}

@Composable
internal fun IconChoice(label: String, selected: Boolean, tag: String, onClick: () -> Unit, image: @Composable () -> Unit) {
    val d = AnkioTheme.design
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.widthIn(min = 64.dp).clip(shape)
            .background(if (selected) d.colors.accentSoft else d.colors.card)
            .then(if (selected) Modifier.border(1.5.dp, d.colors.accent, shape) else Modifier)
            .testTag(tag).selectable(selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        image()
        ThemeText(label, d.type.caption.copy(textAlign = TextAlign.Center), d.colors.text,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
