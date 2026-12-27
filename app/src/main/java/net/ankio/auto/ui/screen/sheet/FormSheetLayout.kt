/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.sheet

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 复用主题外壳的边距。IME 已由悬浮窗消费时这里的附加高度为零。 */
@Composable
internal fun FormSheetLayout(
    actions: (@Composable RowScope.() -> Unit)? = null,
    lazyContent: Boolean = false,
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().imePadding().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * .9f),
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        // 先为操作行保留可用高度。LazyColumn 自带滚动，不能再包一层无界纵向滚动。
        val body = Modifier.weight(1f, fill = false).fillMaxWidth().testTag("form:body")
        Column(
            if (lazyContent) body else body.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
        if (actions != null) Row(
            Modifier.fillMaxWidth().testTag("form:actions"),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}
