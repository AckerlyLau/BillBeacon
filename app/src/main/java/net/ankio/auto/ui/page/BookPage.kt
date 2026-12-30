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
import androidx.compose.runtime.mutableIntStateOf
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
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.agent.BookIconAssistant
import net.ankio.auto.ui.screen.book.BookRepository
import net.ankio.auto.ui.screen.book.BookScreen
import net.ankio.auto.ui.screen.book.BookViewModel
import net.ankio.auto.ui.utils.ToastUtils

/** 账本管理 —— nav_graph 宿主 */
class BookPage : ComposePage() {
    private var reload by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        reload++
    }

    @Composable
    override fun Content() {
        val viewModel = viewModel<BookViewModel>(factory = viewModelFactory {
            initializer { BookViewModel(BookRepository.Default) { ToastUtils.info(it) } }
        })
        val chat = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        val scope = rememberCoroutineScope()
        var opening by remember { mutableStateOf(false) }
        var showIcons by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(reload) {
            if (reload > 0) {
                // 点完应用立即收起浮层或从全屏返回时，等事务结束后再读取图标。
                snapshotFlow { chat.saving }.first { !it }
                viewModel.refresh()
            }
        }
        if (showIcons) {
            LaunchedEffect(chat) { chat.refresh("") }
            BookIconAssistant(chat, close = {
                showIcons = false
                reload++
            }, expand = {
                showIcons = false
                appNav().navigate(R.id.aiAssistantChatPage, AiAssistantChatPage.iconTaskArgs())
            })
        }
        BookScreen(viewModel, onBack = ::navigateUp, onEdit = { book ->
            val bundle = Bundle().apply { book?.let { putString("bookModel", Gson().toJson(it)) } }
            appNav().navigate(R.id.bookEditPage, bundle)
        }, onAiIcons = {
            when {
                opening || !chat.canManageSessions -> ToastUtils.info(R.string.category_ai_icons_busy)
                !viewModel.needsIcons -> ToastUtils.info(R.string.book_ai_icons_empty)
                else -> {
                    opening = true
                    val prompt = AgentSkill.ASSIGN_BOOK_ICONS.prompt(requireContext())
                    scope.launch {
                        try {
                            showIcons = chat.startIconTask(prompt)
                            if (!showIcons) ToastUtils.info(
                                if (chat.sessionError) R.string.agent_session_error else R.string.category_ai_icons_busy
                            )
                        } finally {
                            opening = false
                        }
                    }
                }
            }
        })
    }
}
