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

package net.ankio.auto.ui.screen.bookedit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BookIconResolver
import net.ankio.auto.ui.screen.common.BookUrlIcon
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.IconChoice
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.iconSuggestions
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField

object BookEditTags {
    const val ICON = "bookEdit:icon"
    const val NAME = "bookEdit:name"
    const val SAVE = "bookEdit:save"
    const val ALBUM = "bookEdit:album"
    const val AUTO = "bookEdit:auto"
    const val SEARCH = "bookEdit:search"
    const val SUGGEST = "bookEdit:suggest"
    const val CANCEL = "bookEdit:cancel"
    fun pick(i: Int) = "bookEdit:pick:$i"
    fun icon(key: String) = "bookEdit:icon:$key"
}

@Composable
fun BookEditScreen(vm: BookEditViewModel, onBack: () -> Unit, onPickIcon: () -> Unit) {
    val d = AnkioTheme.design
    val focus = LocalFocusManager.current
    ListPage(stringResource(if (vm.isEditing) R.string.edit_book else R.string.add_book), onBack) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LazyVerticalGrid(
                GridCells.Adaptive(64.dp), Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) { BookIconPreview(vm, onPickIcon) }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    val err = vm.nameError
                    ThemeTextField(vm.name, vm::updateName, Modifier.fillMaxWidth().testTag(BookEditTags.NAME),
                        label = stringResource(R.string.book_name_hint), enabled = !vm.saving,
                        isError = err != null,
                        supportingText = err?.let { { ThemeText(stringResource(it), d.type.rowSub, d.colors.danger) } })
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ThemeTextField(vm.query, vm::updateQuery, Modifier.weight(1f).testTag(BookEditTags.SEARCH),
                            placeholder = stringResource(R.string.book_icon_search))
                        if (vm.recommending) {
                            CompactActionButton(R.string.btn_cancel, ActionTone.SECONDARY, BookEditTags.CANCEL,
                                onClick = vm::cancelRequest)
                        } else {
                            CompactActionButton(R.string.category_icon_suggest, ActionTone.SECONDARY, BookEditTags.SUGGEST,
                                enabled = !vm.saving) {
                                focus.clearFocus()
                                vm.recommend()
                            }
                        }
                    }
                }
                iconSuggestions(vm.recommending, vm.issue, vm.suggestions) { i, icon ->
                    BookChoice(vm, icon, BookEditTags.pick(i))
                }
                val icons = vm.visibleIcons
                if (icons.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    ThemeText(stringResource(R.string.book_icon_empty), d.type.rowSub, d.colors.muted, Modifier.padding(8.dp))
                }
                items(icons.size, key = { icons[it].key }) { i ->
                    BookChoice(vm, icons[i], BookEditTags.icon(icons[i].key))
                }
            }
            ThemePrimaryButton(
                onClick = vm::save,
                text = stringResource(if (vm.saving) R.string.saving else if (vm.isEditing) R.string.btn_save else R.string.btn_create),
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).testTag(BookEditTags.SAVE), enabled = !vm.saving,
            )
        }
    }
}

@Composable
private fun BookIconPreview(vm: BookEditViewModel, onPickIcon: () -> Unit) {
    val d = AnkioTheme.design
    ThemeCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BookUrlIcon(vm.icon, vm.name, Modifier.size(68.dp).clip(RoundedCornerShape(14.dp))
                .testTag(BookEditTags.ICON)
                .clickable(enabled = !vm.saving, onClickLabel = stringResource(R.string.book_icon_album), onClick = onPickIcon))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val label = if (vm.icon.isBlank()) {
                    stringResource(R.string.book_icon_automatic, stringResource(BookIconResolver.match(vm.name).label))
                } else stringResource(BookIconResolver.builtin(vm.icon)?.label ?: R.string.book_icon_custom)
                ThemeText(label, d.type.rowTitle, d.colors.text)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompactActionButton(R.string.book_icon_album, ActionTone.SECONDARY, BookEditTags.ALBUM,
                        enabled = !vm.saving, onClick = onPickIcon)
                    if (vm.icon.isNotBlank()) {
                        CompactActionButton(R.string.book_icon_auto, ActionTone.SECONDARY, BookEditTags.AUTO,
                            enabled = !vm.saving) { vm.updateIcon("") }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookChoice(vm: BookEditViewModel, icon: BookIconResolver.Icon, tag: String) {
    IconChoice(stringResource(icon.label), vm.icon == icon.value, tag, { vm.updateIcon(icon.value) }) {
        BookUrlIcon(icon.value, "", Modifier.size(40.dp))
    }
}
