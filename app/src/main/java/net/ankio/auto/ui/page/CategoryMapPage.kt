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
import net.ankio.auto.R
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.dialog.BookSelectorDialog
import net.ankio.auto.ui.dialog.CategorySelectorDialog
import net.ankio.auto.ui.screen.agent.mappingEntry
import net.ankio.auto.ui.screen.categorymap.CategoryMapScreen
import net.ankio.auto.ui.screen.categorymap.CategoryMapViewModel
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.utils.BillTool

/** 分类映射 —— nav_graph 宿主 */
class CategoryMapPage : ComposePage() {
    private var model: CategoryMapViewModel? = null

    override fun onResume() {
        super.onResume()
        model?.list?.reload()
    }

    internal fun openAssistant() =
        openEntry(requireContext().mappingEntry(MappingTab.Category, model?.search.orEmpty()))

    @Composable
    override fun Content() {
        val vm = viewModel<CategoryMapViewModel>()
        model = vm
        CategoryMapScreen(vm, onBack = ::navigateUp, onAgent = ::openAssistant, onEdit = { item ->
            BaseSheetDialog.create<BookSelectorDialog>(requireActivity())
                .setTitle(getString(R.string.map_pick_book, item.name))
                .setShowSelect(true)
                .setCallback { book, type ->
                    BaseSheetDialog.create<CategorySelectorDialog>(requireActivity())
                        .setTitle(getString(R.string.map_pick_category, item.name))
                        .setBook(book.remoteId)
                        .setType(type)
                        .setCurrentCategory(item.mapName).allowTypeSwitch()
                        .setCallback { c1, c2 ->
                            vm.updateMapping(item, BillTool.getCateName(c1?.name ?: "", c2?.name))
                        }
                        .show()
                }
                .show()
        })
    }
}
