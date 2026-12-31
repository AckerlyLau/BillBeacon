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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BookIconResolver
import net.ankio.auto.ui.screen.common.BookUrlIcon
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.IconChoice
import net.ankio.auto.ui.screen.common.IconEditorGrid
import net.ankio.auto.ui.screen.common.IconGridTags
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField

object BookEditTags : IconGridTags("bookEdit") {
    const val ICON = "bookEdit:icon"
    const val NAME = "bookEdit:name"
    const val SAVE = "bookEdit:save"
    const val ALBUM = "bookEdit:album"
    const val AUTO = "bookEdit:auto"
    fun icon(key: String) = "bookEdit:icon:$key"
}

@Composable
fun BookEditScreen(vm: BookEditViewModel, onBack: () -> Unit, onPickIcon: () -> Unit) {
    val d = AnkioTheme.design
    ListPage(stringResource(if (vm.isEditing) R.string.edit_book else R.string.add_book), onBack) {
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IconEditorGrid(
                vm.picks, BookEditTags, vm.visibleIcons, R.string.book_icon_search,
                enabled = !vm.saving, suggest = vm::recommend, modifier = Modifier.weight(1f),
                tag = { _, icon -> BookEditTags.icon(icon.key) },
                choice = { icon, tag -> BookChoice(vm, icon, tag) },
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) { BookIconPreview(vm, onPickIcon) }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    val err = vm.nameError
                    ThemeTextField(vm.name, vm::updateName, Modifier.fillMaxWidth().testTag(BookEditTags.NAME),
                        label = stringResource(R.string.book_name_hint), enabled = !vm.saving,
                        isError = err != null,
                        supportingText = err?.let { { ThemeText(stringResource(it), d.type.rowSub, d.colors.danger) } })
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
        BookUrlIcon(icon.value, "", it)
    }
}
