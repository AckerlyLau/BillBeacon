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

package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.gson.Gson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.CategoryAPI
import net.ankio.auto.http.api.selectorRows
import net.ankio.auto.autoApp
import net.ankio.auto.ui.screen.common.PageEventEffect
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BookSelectorDialog
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.agent.CategoryIconAssistant
import net.ankio.auto.ui.screen.category.CategoryMessage
import net.ankio.auto.ui.screen.category.CategoryRepository
import net.ankio.auto.ui.screen.category.CategoryScreen
import net.ankio.auto.ui.screen.category.CategoryViewModel
import net.ankio.auto.ui.utils.CategoryUtils
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel

/** 分类管理 —— nav_graph 宿主；参数 [ARG_BOOK_MODEL] 为账本 JSON */
class CategoryPage : ComposePage() {
    companion object {
        const val ARG_BOOK_MODEL = "arg_book_model"
    }

    private var vm: CategoryViewModel? = null

    private object Repo : CategoryRepository {
        override suspend fun list(bookRemoteId: String, type: BillType, parentRemoteId: String) = CategoryAPI.list(bookRemoteId, type, parentRemoteId)
        override suspend fun delete(id: Long) = CategoryAPI.delete(id)

        // 图标任务查整个账本，包括未展开的子分类，不把面板和添加按钮当作待处理项。
        suspend fun needsIcons(bookId: String) = listOf(BillType.Expend, BillType.Income).any { type ->
            CategoryAPI.selectorRows(bookId, type).any {
                it.icon.isNullOrBlank() && !it.name.isNullOrBlank() && !it.isPanel() && !it.isAddBtn()
            }
        }

        override suspend fun restoreDefaults(book: BookNameModel) {
            val defaults: List<CategoryModel> = CategoryUtils().setDefaultCategory(book)
            check(defaults.isNotEmpty()) // 资源解析失败时不可把账本清空
            CategoryAPI.replaceBook(book.remoteId, defaults)
        }
    }

    override fun onResume() {
        vm?.refresh()
    }

    @Composable
    override fun Content() {
        val book = arguments?.getString(ARG_BOOK_MODEL)?.let { runCatching { Gson().fromJson(it, BookNameModel::class.java) }.getOrNull() }
        if (book == null) {
            LaunchedEffect(Unit) { navigateUp() }
            return
        }
        val viewModel = viewModel<CategoryViewModel>(factory = viewModelFactory {
            initializer { CategoryViewModel(book, Repo) }
        }).also { if (vm == null) { vm = it; it.refresh() } }
        PageEventEffect(viewModel, viewModel.events) { message ->
            when (message) {
                is CategoryMessage.Info -> ToastUtils.info(message.res)
                is CategoryMessage.Error -> ToastUtils.error(message.res)
            }
        }
        val chat = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        val scope = rememberCoroutineScope()
        var checking by remember { mutableStateOf(false) }
        var showIcons by rememberSaveable { mutableStateOf(false) }
        if (showIcons) {
            // 重建只恢复会话。发送始终由下方的点击事件触发。
            LaunchedEffect(chat) { chat.refresh("") }
            CategoryIconAssistant(chat, close = {
                showIcons = false
                scope.launch {
                    snapshotFlow { chat.saving }.first { !it }
                    viewModel.refresh()
                }
            }, expand = {
                showIcons = false
                appNav().navigate(R.id.aiAssistantChatPage, AiAssistantChatPage.iconTaskArgs())
            })
        }
        CategoryScreen(
            viewModel, onBack = ::navigateUp,
            onMigrate = { openSkill(AgentSkill.MIGRATE_CLEANUP_CATEGORY) },
            onAiIcons = {
                if (checking || !chat.canManageSessions) {
                    ToastUtils.info(R.string.category_ai_icons_busy)
                } else {
                    checking = true
                    val current = viewModel.book
                    scope.launch {
                        try {
                            val missing = Repo.needsIcons(current.remoteId)
                            if (current !== viewModel.book) return@launch
                            if (!missing) {
                                ToastUtils.info(R.string.category_ai_icons_empty)
                                return@launch
                            }
                            val prompt = autoApp.getString(R.string.category_ai_icons_book, current.name) + "\n" +
                                AgentSkill.ASSIGN_CATEGORY_ICONS.prompt(autoApp)
                            showIcons = chat.startIconTask(prompt)
                            if (!showIcons) ToastUtils.info(
                                if (chat.sessionError) R.string.agent_session_error else R.string.category_ai_icons_busy
                            )
                        } finally {
                            checking = false
                        }
                    }
                }
            },
            onSwitchBook = {
                BaseSheetDialog.create<BookSelectorDialog>(requireContext()).setShowSelect(false)
                    .setCallback { b, _ ->
                        viewModel.switchBook(b)
                        // 写回参数（存于返回栈条目 SavedStateHandle），重建后仍打开切换后的账本
                        arguments?.putString(ARG_BOOK_MODEL, Gson().toJson(b))
                    }.show()
            },
            onEdit = { t ->
                appNav().navigate(R.id.categoryEditPage, Bundle().apply {
                    putLong("categoryId", t.categoryId)
                    putString("bookName", viewModel.book.name)
                    putString("bookRemoteId", viewModel.book.remoteId)
                    putString("billType", viewModel.type.name)
                    putString("parentId", t.parentId)
                    putString("parentCategoryName", t.parentName)
                })
            },
        )
    }
}
