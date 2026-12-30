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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.first
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.agent.AssetIconAssistant
import net.ankio.auto.ui.screen.asset.AssetRepository
import net.ankio.auto.ui.screen.asset.AssetScreen
import net.ankio.auto.ui.screen.asset.AssetViewModel
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager

/** 资产管理 —— nav_graph 宿主 */
class AssetPage : ComposePage() {
    private var reload by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        reload++
    }

    @Composable
    override fun Content() {
        val viewModel = viewModel<AssetViewModel>(factory = viewModelFactory {
            initializer { AssetViewModel(AssetRepository.Default) { ToastUtils.info(it) } }
        })
        val chat = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        var opening by remember { mutableStateOf(false) }
        var showIcons by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(reload) {
            if (reload > 0) {
                // 应用后可以立即收起，等本次提交结束再刷新当前筛选。
                snapshotFlow { chat.saving }.first { !it }
                viewModel.reload()
            }
        }
        if (opening) {
            LaunchedEffect(chat) {
                showIcons = chat.startIconTask(AgentSkill.ASSIGN_ASSET_ICONS.prompt(requireContext()))
                opening = false
                if (!showIcons) ToastUtils.info(
                    if (chat.sessionError) R.string.agent_session_error else R.string.category_ai_icons_busy
                )
            }
        }
        if (showIcons) {
            LaunchedEffect(chat) { chat.refresh("") }
            AssetIconAssistant(chat, close = {
                showIcons = false
                reload++
            }, expand = {
                showIcons = false
                appNav().navigate(R.id.aiAssistantChatPage, AiAssistantChatPage.iconTaskArgs())
            })
        }
        AssetScreen(viewModel, onBack = ::navigateUp, showCurrency = PrefManager.featureMultiCurrency, onAiIcons = {
            val hint = viewModel.iconTaskHint
            when {
                opening || !chat.canManageSessions -> ToastUtils.info(R.string.category_ai_icons_busy)
                hint != null -> ToastUtils.info(hint)
                else -> opening = true
            }
        }, onEdit = { id ->
            appNav().navigate(R.id.assetEditPage, Bundle().apply { putLong("assetId", id) })
        })
    }
}
