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

package net.ankio.auto.ui.screen.book

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BookUrlIcon
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCard
import net.ankio.theme.compat.ThemeFloatingActionButton
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.BookNameModel

object BookTags {
    const val ADD = "book_add"
    const val AI_ICONS = "book_ai_icons"
    fun icon(id: Long) = "book_icon_$id"
    fun edit(id: Long) = "book_edit_$id"
    fun setDefault(id: Long) = "book_default_$id"
    fun delete(id: Long) = "book_delete_$id"
}

@Composable
fun BookScreen(
    viewModel: BookViewModel,
    onBack: () -> Unit,
    onEdit: (BookNameModel?) -> Unit,
    onAiIcons: (() -> Unit)? = null,
) {
    val colors = AnkioTheme.colorScheme
    val d = AnkioTheme.design
    Box(Modifier.fillMaxSize()) {
        ListPage(stringResource(R.string.title_books), onBack, actions = {
            if (onAiIcons != null) {
                Box(Modifier.padding(end = 12.dp)) {
                    CompactActionButton(R.string.book_ai_icons, ActionTone.SECONDARY, BookTags.AI_ICONS,
                        enabled = viewModel.loaded, onClick = onAiIcons)
                }
            }
        }) {
            if (viewModel.loaded && viewModel.books.isEmpty()) EmptyHint()
            else LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(viewModel.books, key = { it.id }) { book ->
                    ThemeCard(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BookUrlIcon(book.icon, book.name, Modifier.size(54.dp).testTag(BookTags.icon(book.id)))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val isDefault = book.name == viewModel.defaultBook
                                Row(verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ThemeText(book.name, d.type.cardTitle, d.colors.text, Modifier.weight(1f, fill = false))
                                    if (isDefault) ThemeText(stringResource(R.string.setting_default_book),
                                        d.type.caption, d.colors.accent)
                                }
                                // 操作从左向右排列，右侧为悬浮新增按钮留出空间。
                                FlowRow(
                                    Modifier.padding(end = 52.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    CompactActionButton(R.string.edit, ActionTone.SECONDARY, BookTags.edit(book.id)) {
                                        onEdit(book)
                                    }
                                    if (!isDefault) {
                                        CompactActionButton(R.string.set_default_book, ActionTone.PRIMARY, BookTags.setDefault(book.id)) {
                                            viewModel.setDefault(book)
                                        }
                                    }
                                    CompactActionButton(R.string.delete, ActionTone.DANGER, BookTags.delete(book.id)) {
                                        viewModel.requestDelete(book)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        ThemeFloatingActionButton(onClick = { onEdit(null) },
            modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp).testTag(BookTags.ADD)) {
            ThemeIcon(Icons.Filled.Add, stringResource(R.string.add), tint = colors.onPrimaryContainer)
        }
    }
    viewModel.pendingDelete?.let { b ->
        ConfirmSheet(
            title = stringResource(R.string.delete),
            message = stringResource(R.string.delete_book_message, b.name),
            onConfirm = viewModel::confirmDelete,
            onDismiss = viewModel::cancelDelete,
        )
    }
}
