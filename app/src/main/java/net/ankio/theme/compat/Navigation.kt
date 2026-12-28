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

package net.ankio.theme.compat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import net.ankio.theme.AnkioTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemeTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
) {
    CenterAlignedTopAppBar(
        title = { Text(title) },
        modifier = modifier,
        navigationIcon = navigationIcon,
        actions = actions,
    )
}

@Composable
fun ThemeNavigationBar(
    modifier: Modifier = Modifier,
    containerColor: Color = AnkioTheme.colorScheme.surface,
    contentColor: Color = AnkioTheme.colorScheme.onSurface,
    showDivider: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Column(modifier = modifier) {
        if (showDivider) {
            ThemeHorizontalDivider()
        }
        NavigationBar(
            containerColor = containerColor,
            contentColor = contentColor,
            tonalElevation = NavigationBarDefaults.Elevation,
            content = content,
        )
    }
}

@Composable
fun RowScope.ThemeNavigationBarItem(
    selected: Boolean,
    onClick: () -> Unit,
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = AnkioTheme.colorScheme
    NavigationBarItem(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        icon = {
            ThemeIcon(
                imageVector = icon,
                contentDescription = label,
                tint = if (selected) colors.primary else colors.onSurfaceVariant,
            )
        },
        label = {
            ThemeText(
                text = label,
                style = AnkioTheme.textStyles.footnote1,
                color = if (selected) colors.primary else colors.onSurfaceVariant,
            )
        },
        colors = NavigationBarItemDefaults.colors(
            indicatorColor = colors.primaryContainer,
        ),
    )
}
