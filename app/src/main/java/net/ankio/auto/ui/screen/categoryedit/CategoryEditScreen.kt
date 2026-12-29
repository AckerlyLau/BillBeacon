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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.CategoryUrlIcon
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemeCircularProgressIndicator
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.db.model.CategoryModel

object CategoryEditTags {
    const val NAME = "categoryEdit:name"
    const val SEARCH = "categoryEdit:search"
    const val SAVE = "categoryEdit:save"
    const val SUGGEST = "categoryEdit:suggest"
    const val CANCEL = "categoryEdit:cancel"
    fun pick(i: Int) = "categoryEdit:pick:$i"
    fun icon(i: Int) = "categoryEdit:icon:$i"
}

@Composable
fun CategoryEditScreen(vm: CategoryEditViewModel, onBack: () -> Unit) {
    val colors = AnkioTheme.colorScheme
    val d = AnkioTheme.design
    val focus = LocalFocusManager.current
    val text = AnkioTheme.textStyles
    ListPage(stringResource(if (vm.isEditing) R.string.edit_category else R.string.add_category), onBack) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LazyVerticalGrid(
                GridCells.Adaptive(64.dp), Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ThemeTextField(vm.query, vm::updateQuery, Modifier.weight(1f).testTag(CategoryEditTags.SEARCH),
                            placeholder = stringResource(R.string.category_icon_search))
                        if (vm.recommending) {
                            CompactActionButton(R.string.btn_cancel, ActionTone.SECONDARY, CategoryEditTags.CANCEL,
                                onClick = vm::cancelRequest)
                        } else {
                            CompactActionButton(R.string.category_icon_suggest, ActionTone.SECONDARY, CategoryEditTags.SUGGEST,
                                enabled = vm.loaded) {
                                focus.clearFocus()
                                vm.recommend()
                            }
                        }
                    }
                }
                if (vm.recommending) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemeCircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        ThemeText(stringResource(R.string.category_icon_picking), d.type.rowSub, d.colors.muted)
                    }
                }
                vm.issue?.let { issue ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        ThemeText(issue.text(), d.type.rowSub, d.colors.danger)
                    }
                }
                if (vm.suggestions.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ThemeText(stringResource(R.string.category_icon_picks), d.type.rowTitle, d.colors.accent)
                            ThemeText(stringResource(R.string.category_icon_preview), d.type.caption, d.colors.muted,
                                Modifier.weight(1f))
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(vm.suggestions) { i, icon -> IconOption(vm, icon, CategoryEditTags.pick(i)) }
                        }
                    }
                }
                val list = vm.visibleIcons
                items(list.size) { i -> IconOption(vm, list[i], CategoryEditTags.icon(i)) }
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
    val d = AnkioTheme.design
    val selected = vm.selected?.icon == icon.icon && vm.selected?.name == icon.name
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.widthIn(min = 64.dp).clip(shape)
            .background(if (selected) d.colors.accentSoft else d.colors.card)
            .then(if (selected) Modifier.border(1.5.dp, d.colors.accent, shape) else Modifier)
            .testTag(tag).selectable(selected, role = Role.RadioButton) { vm.selectIcon(icon) }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CategoryUrlIcon(icon.icon, Modifier.size(34.dp), name = icon.name.orEmpty())
        ThemeText(icon.name.orEmpty(), d.type.caption.copy(textAlign = TextAlign.Center), d.colors.text,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
