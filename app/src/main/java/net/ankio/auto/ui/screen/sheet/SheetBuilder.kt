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
package net.ankio.auto.ui.screen.sheet

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText

object SheetTags {
    const val TITLE = "sheet_title"
    const val POSITIVE = "sheet_pos"
    const val NEGATIVE = "sheet_neg"
}

/** 弹窗按钮：文字 + 点击回调 */
data class SheetButton(val text: String, val onClick: () -> Unit)

/** 通用 标题 / 内容 / 取消-确认 按钮 布局（BottomSheetDialogBuilder 的 Compose 内容） */
@Composable
fun SheetBuilderContent(
    title: String?,
    messages: List<String>,
    positive: SheetButton?,
    negative: SheetButton?,
    body: @Composable () -> Unit = {},
) {
    val d = AnkioTheme.design
    FormSheetLayout(actions = if (positive == null && negative == null) null else ({
        negative?.let { ThemeSecondaryButton(onClick = it.onClick, text = it.text, modifier = Modifier.weight(1f).testTag(SheetTags.NEGATIVE)) }
        positive?.let { ThemePrimaryButton(onClick = it.onClick, text = it.text, modifier = Modifier.weight(1f).testTag(SheetTags.POSITIVE)) }
    })) {
        if (!title.isNullOrEmpty()) ThemeText(title, d.type.subPageTitle.copy(fontSize = 18.sp, lineHeight = 24.sp),
            d.colors.text, Modifier.testTag(SheetTags.TITLE))
        messages.forEach { ThemeText(it, d.type.rowTitle.copy(fontWeight = FontWeight.Normal), d.colors.muted) }
        body()
    }
}
