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
import net.ankio.auto.ui.screen.common.PageEventEffect
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.assetedit.AssetEditEvent
import net.ankio.auto.ui.screen.assetedit.AssetEditRepository
import net.ankio.auto.ui.screen.assetedit.AssetEditScreen
import net.ankio.auto.ui.screen.assetedit.AssetEditViewModel
import net.ankio.auto.ui.screen.assetedit.assetTypes
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager

/** 资产编辑 —— nav_graph 宿主 */
class AssetEditPage : ComposePage() {
    @Composable
    override fun Content() {
        val id = arguments?.getLong("assetId", 0L) ?: 0L
        val vm = viewModel<AssetEditViewModel>(factory = viewModelFactory {
            initializer { AssetEditViewModel(id, AssetEditRepository.Default, assetTypes(PrefManager.featureDebt)) }
        })
        PageEventEffect(vm, vm.events) { event ->
            when (event) {
                is AssetEditEvent.Toast -> if (event.error) ToastUtils.error(event.res) else ToastUtils.info(event.res)
                AssetEditEvent.Close -> navigateUp()
            }
        }
        AssetEditScreen(vm, onBack = ::navigateUp)
    }
}
