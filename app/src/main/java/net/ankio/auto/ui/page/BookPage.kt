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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.gson.Gson
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.entry
import net.ankio.auto.ui.screen.book.BookRepository
import net.ankio.auto.ui.screen.book.BookScreen
import net.ankio.auto.ui.screen.book.BookViewModel
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.IconDomain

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
        val assign = rememberIconAssistantLauncher(IconDomain.BOOK, reload, { viewModel.refresh() }) { skill ->
            if (viewModel.needsIcons) skill.entry(requireContext()) else {
                ToastUtils.info(R.string.book_ai_icons_empty)
                null
            }
        }
        BookScreen(viewModel, onBack = ::navigateUp, onEdit = { book ->
            val bundle = Bundle().apply { book?.let { putString("bookModel", Gson().toJson(it)) } }
            appNav().navigate(R.id.bookEditPage, bundle)
        }, onAiIcons = assign)
    }
}
