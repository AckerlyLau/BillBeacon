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
package net.ankio.auto.ui.screen.apppick

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BookAppIcon
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeText

object AppPickerTags { fun row(pkg: String) = "apppick:$pkg" }

/** 记账应用条目（与 IAppAdapter 解耦，便于测试） */
data class AppEntry(val pkg: String, val name: String, val desc: String, val icon: String, val link: String, val installed: Boolean)

sealed interface AppClick {
    data class Select(val pkg: String) : AppClick
    data class OpenLink(val url: String) : AppClick
}

/** 未安装且有官网链接时打开链接，否则选中（与旧适配器一致） */
fun appClick(e: AppEntry): AppClick = if (!e.installed && e.link.isNotEmpty()) AppClick.OpenLink(e.link) else AppClick.Select(e.pkg)

@Composable
fun AppPicker(apps: List<AppEntry>, selected: String, onClick: (AppClick) -> Unit) {
    val d = AnkioTheme.design
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(apps, key = { it.pkg }) { a ->
            val checked = a.pkg == selected
            Row(
                Modifier.fillMaxWidth().testTag(AppPickerTags.row(a.pkg))
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (checked) d.colors.accentSoft else Color.Transparent)
                    .toggleable(checked, role = Role.Checkbox) { onClick(appClick(a)) }.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BookAppIcon(a.pkg, a.icon, 42.dp, a.installed)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ThemeText(a.name, d.type.rowTitle, d.colors.text, Modifier.weight(1f, fill = false))
                        if (!a.installed) {
                            StatusTag(stringResource(R.string.recognition_rules_uninstalled),
                                d.colors.muted, d.colors.muted.copy(alpha = 0.1f))
                        }
                    }
                    ThemeText(a.desc, d.type.rowSub, d.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ThemeText(a.pkg, d.type.caption, d.colors.muted)
                }
                ThemeCheckbox(checked = checked, onCheckedChange = null)
            }
        }
    }
}
