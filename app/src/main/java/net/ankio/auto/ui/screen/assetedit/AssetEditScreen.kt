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

package net.ankio.auto.ui.screen.assetedit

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.asset.assetTypeName
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.AssetIconResolver
import net.ankio.auto.ui.screen.common.AssetUrlIcon
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.FilterDropdown
import net.ankio.auto.ui.screen.common.IconChoice
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.iconSuggestions
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.constant.Currency

object AssetEditTags {
    const val NAME = "assetEdit:name"
    const val SEARCH = "assetEdit:search"
    const val SAVE = "assetEdit:save"
    const val PREVIEW = "assetEdit:preview"
    const val AUTO = "assetEdit:auto"
    const val SUGGEST = "assetEdit:suggest"
    const val CANCEL = "assetEdit:cancel"
    fun pick(i: Int) = "assetEdit:pick:$i"
    fun icon(i: Int) = "assetEdit:icon:$i"
}

@Composable
fun AssetEditScreen(vm: AssetEditViewModel, onBack: () -> Unit, showCurrency: Boolean = true) {
    val d = AnkioTheme.design
    val focus = LocalFocusManager.current
    ListPage(stringResource(if (vm.isEditing) R.string.edit_asset else R.string.add_asset), onBack) {
        if (!vm.loaded) return@ListPage
        Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LazyVerticalGrid(
                GridCells.Adaptive(64.dp), Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) { AssetIconPreview(vm, showCurrency) }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    ThemeTextField(vm.name, vm::updateName, Modifier.fillMaxWidth().testTag(AssetEditTags.NAME),
                        label = stringResource(R.string.asset_name_hint), enabled = !vm.saving)
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ThemeTextField(vm.query, vm::updateQuery, Modifier.weight(1f).testTag(AssetEditTags.SEARCH),
                            placeholder = stringResource(R.string.asset_icon_search))
                        if (vm.recommending) {
                            CompactActionButton(R.string.btn_cancel, ActionTone.SECONDARY, AssetEditTags.CANCEL,
                                onClick = vm::cancelRequest)
                        } else {
                            CompactActionButton(R.string.category_icon_suggest, ActionTone.SECONDARY, AssetEditTags.SUGGEST,
                                enabled = !vm.saving) {
                                focus.clearFocus()
                                vm.recommend()
                            }
                        }
                    }
                }
                iconSuggestions(vm.recommending, vm.issue, vm.suggestions) { i, icon ->
                    AssetChoice(vm, icon, AssetEditTags.pick(i))
                }
                val icons = vm.visibleIcons
                if (icons.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    ThemeText(stringResource(R.string.book_icon_empty), d.type.rowSub, d.colors.muted, Modifier.padding(8.dp))
                }
                items(icons.size, key = { icons[it].key }) { i ->
                    AssetChoice(vm, icons[i], AssetEditTags.icon(i))
                }
            }
            ThemePrimaryButton(
                onClick = vm::save,
                text = stringResource(if (vm.saving) R.string.saving else if (vm.isEditing) R.string.btn_save else R.string.btn_create),
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp).testTag(AssetEditTags.SAVE), enabled = !vm.saving,
            )
        }
    }
}

@Composable
private fun AssetIconPreview(vm: AssetEditViewModel, showCurrency: Boolean) {
    val d = AnkioTheme.design
    val context = LocalContext.current
    ThemeCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AssetUrlIcon(vm.icon, vm.name, vm.type, Modifier.size(58.dp).clip(RoundedCornerShape(12.dp))
                    .testTag(AssetEditTags.PREVIEW))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val label = if (vm.icon.isBlank()) {
                        stringResource(R.string.book_icon_automatic, stringResource(AssetIconResolver.match(vm.name, vm.type).label))
                    } else stringResource(AssetIconResolver.builtin(vm.icon)?.label ?: R.string.book_icon_custom)
                    ThemeText(label, d.type.rowTitle, d.colors.text)
                    if (vm.icon.isNotBlank()) {
                        CompactActionButton(R.string.book_icon_auto, ActionTone.SECONDARY, AssetEditTags.AUTO,
                            enabled = !vm.saving) { vm.selectIcon(null) }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterDropdown(stringResource(assetTypeName(vm.type)),
                    vm.types.map { context.getString(assetTypeName(it)) to it }, { _, t -> vm.updateType(t) })
                if (showCurrency) FilterDropdown(vm.currency.name(context),
                    Currency.entries.map { it.name(context) to it }, { _, v -> vm.updateCurrency(v) })
            }
        }
    }
}

@Composable
private fun AssetChoice(vm: AssetEditViewModel, icon: AssetIconResolver.Icon, tag: String) {
    val label = stringResource(icon.label)
    IconChoice(label, vm.icon == icon.value, tag, { vm.selectIcon(icon, label) }) {
        AssetUrlIcon(icon.value, "", vm.type, Modifier.size(40.dp))
    }
}
