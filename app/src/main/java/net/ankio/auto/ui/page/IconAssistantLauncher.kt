/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.page

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentEntry
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.agent.IconAssistant
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.IconDomain

/** 共用活动级会话。点击仅准备新草稿，旋转或展开仅改变承载会话的界面。 */
@Composable
internal fun ComposePage.rememberIconAssistantLauncher(
    domain: IconDomain,
    reload: Int,
    refresh: () -> Unit,
    prepare: suspend (AgentSkill) -> AgentEntry?,
): () -> Unit {
    val skill = when (domain) {
        IconDomain.CATEGORY -> AgentSkill.ASSIGN_CATEGORY_ICONS
        IconDomain.BOOK -> AgentSkill.ASSIGN_BOOK_ICONS
        IconDomain.ASSET -> AgentSkill.ASSIGN_ASSET_ICONS
    }
    val chat = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
    val scope = rememberCoroutineScope()
    var opening by remember { mutableStateOf(false) }
    var showing by rememberSaveable { mutableStateOf(false) }
    var closed by remember { mutableIntStateOf(0) }
    val prepareEntry by rememberUpdatedState(prepare)
    val onRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(reload, closed) {
        // 允许用户在点应用后立即关闭。等事务结束再读图标。
        if (reload > 0 || closed > 0) {
            snapshotFlow { chat.saving }.first { !it }
            onRefresh()
        }
    }
    if (showing) {
        LaunchedEffect(chat) { chat.refresh("") }
        IconAssistant(chat, skill, close = {
            showing = false
            closed++
        }, expand = {
            showing = false
            appNav().navigate(R.id.aiAssistantChatPage)
        })
    }
    return remember(chat, skill, scope) {
        fun() {
            if (opening || !chat.canManageSessions) {
                ToastUtils.info(R.string.category_ai_icons_busy)
            } else {
                opening = true
                scope.launch {
                    try {
                        val entry = prepareEntry(skill) ?: return@launch
                        showing = chat.openContext(UUID.randomUUID().toString(), entry.prompt, entry.references)
                        if (!showing) ToastUtils.info(
                            if (chat.sessionError) R.string.agent_session_error else R.string.category_ai_icons_busy
                        )
                    } finally {
                        opening = false
                    }
                }
            }
        }
    }
}
