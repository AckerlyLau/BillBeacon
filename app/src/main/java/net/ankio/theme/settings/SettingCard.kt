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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText

/** 卡片在分组中的位置，用于控制圆角与上下间距 */
enum class SettingCardPosition {
    First, Middle, Last, Single
}

@Composable
internal fun SettingCardPosition.toShape(): Shape {
    val dims = AnkioTheme.design.dimens
    val top = if (this == SettingCardPosition.Middle || this == SettingCardPosition.Last) dims.joinRadius else dims.cardRadius
    val bottom = if (this == SettingCardPosition.First || this == SettingCardPosition.Middle) dims.joinRadius else dims.cardRadius
    return RoundedCornerShape(top, top, bottom, bottom)
}

/** 设置行是否显示左侧图标（设计稿二级设置页为纯文字行，可通过此开关关闭） */
val LocalSettingIcons = staticCompositionLocalOf { true }

/**
 * 通用设置项卡片：左侧图标、标题、副标题、右侧 Switch/下拉值。
 * 供主题模式、动态颜色等设置项复用。
 *
 * @param icon 左侧图标
 * @param title 主标题
 * @param modifier 可传入 menuAnchor 等，用于下拉锚点
 * @param subtitle 副标题（说明文字，标题下方）
 * @param onClick 点击回调，null 时卡片不可点击
 * @param trailing 右侧控件（如 Switch），与 trailingValue 二选一
 * @param trailingValue 下拉时右侧显示的值，与 trailing 二选一
 * @param position 分组位置，Single 时独立圆角+间距，First/Middle/Last 时连在一起
 */
@Composable
fun SettingCard(
    icon: @Composable () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
    trailingValue: String? = null,
    position: SettingCardPosition = SettingCardPosition.Single,
    containerColor: Color = AnkioTheme.design.colors.card,
) {
    val d = AnkioTheme.design
    ThemeCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 1.5.dp),
        containerColor = containerColor,
        shape = position.toShape(),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val showIcon = LocalSettingIcons.current
            if (showIcon) Box(
                modifier = Modifier.size(38.dp).background(d.colors.tonalLow, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                icon()
            }
            Column(Modifier
                .weight(1f)
                .padding(start = if (showIcon) 12.dp else 0.dp, end = 8.dp)) {
                ThemeText(
                    text = title,
                    style = AnkioTheme.design.type.rowTitle,
                    color = AnkioTheme.design.colors.text,
                )
                // 外观页的长模式名称跟随标题换行，避免挤压左栏。
                if (showIcon && !trailingValue.isNullOrBlank()) {
                    ThemeText(trailingValue, d.type.rowSub, d.colors.accent, Modifier.padding(top = 2.dp))
                }
                if (subtitle != null) {
                    Spacer(Modifier.height(2.dp))
                    ThemeText(
                        text = subtitle,
                        style = AnkioTheme.design.type.rowSub,
                        color = AnkioTheme.design.colors.muted,
                    )
                }
            }
            when {
                trailing != null -> trailing()
                trailingValue != null -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!showIcon && trailingValue.isNotBlank()) ThemeText(
                        text = trailingValue,
                        style = AnkioTheme.textStyles.footnote1,
                        color = d.colors.accent,
                    )
                    Icon(
                        imageVector = Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = AnkioTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

/** 分区标题与组首卡片对齐 */
@Composable
fun ThemeSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
) {
    ThemeText(
        text = text,
        style = AnkioTheme.design.type.sectionLabel,
        color = AnkioTheme.design.colors.text,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
    )
}

/**
 * 设置项点击行：左侧图标 + 标题/副标题，整卡可点（如跳转、外链）。
 */
@Composable
fun ThemeSettingClick(
    title: String,
    onClick: () -> Unit,
    startAction: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    position: SettingCardPosition = SettingCardPosition.Single,
) {
    SettingCard(
        icon = startAction,
        title = title,
        subtitle = summary,
        onClick = onClick,
        trailing = {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                modifier = Modifier.size(20.dp), tint = AnkioTheme.design.colors.muted)
        },
        modifier = modifier,
        position = position,
    )
}

/**
 * 设置项开关：与 [UiSettingsScreen] 分组卡片风格一致。
 */
@Composable
fun ThemeSettingSwitch(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    startAction: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    position: SettingCardPosition = SettingCardPosition.Single,
) {
    SettingCard(
        icon = startAction,
        title = title,
        subtitle = summary,
        onClick = { onCheckedChange(!checked) },
        trailing = {
            ThemeSwitch(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
        },
        modifier = modifier,
        position = position,
    )
}
