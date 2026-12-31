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

package net.ankio.auto.ui.screen.categoryedit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.CategoryUrlIcon
import net.ankio.auto.ui.screen.common.IconChoice
import net.ankio.auto.ui.screen.common.IconEditorGrid
import net.ankio.auto.ui.screen.common.IconGridTags
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.db.model.CategoryModel

object CategoryEditTags : IconGridTags("categoryEdit") {
    const val NAME = "categoryEdit:name"
    const val SAVE = "categoryEdit:save"
    fun icon(i: Int) = "categoryEdit:icon:$i"
}

@Composable
fun CategoryEditScreen(vm: CategoryEditViewModel, onBack: () -> Unit) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    ListPage(stringResource(if (vm.isEditing) R.string.edit_category else R.string.add_category), onBack) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IconEditorGrid(
                vm.picks, CategoryEditTags, vm.visibleIcons, R.string.category_icon_search,
                enabled = vm.loaded, suggest = vm::recommend, modifier = Modifier.weight(1f),
                tag = { i, _ -> CategoryEditTags.icon(i) },
                choice = { icon, tag -> IconOption(vm, icon, tag) },
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ThemeCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            val path = if (vm.args.parentName.isBlank()) vm.name else "${vm.args.parentName} - ${vm.name}"
                            CategoryUrlIcon(vm.selected?.icon, Modifier.size(48.dp), name = path, billType = vm.args.billType)
                            Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) {
                                ThemeText(
                                    stringResource(R.string.book_info_label) + "：" + vm.args.bookName,
                                    text.body2, colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                ThemeText(
                                    stringResource(R.string.parent_category_label) + "：" +
                                        if (vm.args.parentId == "-1") stringResource(R.string.no_parent_category) else vm.args.parentName,
                                    text.body2, colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ThemeTextField(vm.name, vm::updateName, Modifier.fillMaxWidth().testTag(CategoryEditTags.NAME),
                        label = stringResource(R.string.category_name_hint))
                }
            }
            ThemePrimaryButton(
                onClick = vm::save,
                text = stringResource(if (vm.isEditing) R.string.btn_save else R.string.btn_create),
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).testTag(CategoryEditTags.SAVE),
                enabled = vm.loaded,
            )
        }
    }
}

@Composable
private fun IconOption(vm: CategoryEditViewModel, icon: CategoryModel, tag: String) {
    val selected = vm.selected?.icon == icon.icon && vm.selected?.name == icon.name
    IconChoice(icon.name.orEmpty(), selected, tag, { vm.selectIcon(icon) }) {
        CategoryUrlIcon(icon.icon, it, name = icon.name.orEmpty())
    }
}
