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

import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.gson.Gson
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.autoApp
import net.ankio.auto.ui.screen.common.PageEventEffect
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BookSelectorDialog
import net.ankio.auto.ui.dialog.CategorySelectorDialog
import net.ankio.auto.ui.screen.rule.CategoryRuleEditScreen
import net.ankio.auto.ui.screen.rule.CategoryRuleEditViewModel
import net.ankio.auto.ui.screen.rule.CategoryRuleSpec
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import org.ezbook.server.db.model.CategoryRuleModel

/** 分类规则编辑 —— nav_graph 宿主 */
class CategoryRuleEditPage : ComposePage() {

    @Composable
    override fun Content() {
        val raw = arguments?.getString("data")
        val vm = viewModel<CategoryRuleEditViewModel>(factory = viewModelFactory {
            initializer {
                val model = raw?.takeIf { it.isNotEmpty() }
                    ?.let { runCatching { Gson().fromJson(it, CategoryRuleModel::class.java) }.getOrNull() }
                CategoryRuleEditViewModel(model, { check(CategoryRuleAPI.put(it, keepOrder = true) > 0) },
                    { res, args -> if (args.isEmpty()) autoApp.getString(res) else autoApp.getString(res, *args.toTypedArray()) })
            }
        })
        PageEventEffect(vm, vm.events) { message ->
            ToastUtils.info(message.res)
            if (message.saved) navigateUp()
        }
        CategoryRuleEditScreen(vm, onBack = ::navigateUp,
            onPickBook = {
                BaseSheetDialog.create<BookSelectorDialog>(requireContext()).setShowSelect(false)
                    .setCallback { book, _ -> vm.setBook(book.name, book.remoteId) }.show(cancel = true)
            },
            onPickCategory = {
                BaseSheetDialog.create<BookSelectorDialog>(requireContext()).setShowSelect(true)
                    .setCallback { book, type ->
                        BaseSheetDialog.create<CategorySelectorDialog>(requireContext()).setBook(book.remoteId).setType(type)
                            .setCurrentCategory(vm.spec.category).allowTypeSwitch()
                            .setCallback { parent, child ->
                                vm.setCategory(parent?.name?.let { BillTool.getCateName(it, child?.name) } ?: CategoryRuleSpec.DEFAULT_CATEGORY)
                            }.show(cancel = true)
                    }.show(cancel = true)
            })
    }
}
