/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatScreen
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentEntry
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.agent.entry
import net.ankio.auto.ui.screen.agent.mappingEntry
import net.ankio.auto.ui.screen.agent.rawEntry
import net.ankio.auto.ui.screen.agent.rulesEntry
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.rule.CLOUD_RULES
import net.ankio.auto.ui.screen.rule.LOCAL_RULES
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.agent.AgentPrivacy
import org.ezbook.server.tools.runCatchingExceptCancel

class AiAssistantChatPage(private val asTab: Boolean = false) : ComposePage() {
    private var tick by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        tick++
    }

    @Composable
    override fun Content() {
        val vm = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        val entryId = rememberSaveable { UUID.randomUUID().toString() }
        var opened by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(entryId) {
            if (opened) return@LaunchedEffect
            // 底栏、设置以及配图浮层的展开都沿用活跃会话。返回和旋转不再生成引用。
            val entry = if (asTab) null else initialEntry()
            if (entry != null && !vm.prepareEntry(entryId, entry)) {
                navigateUp()
                return@LaunchedEffect
            }
            opened = true
        }
        LaunchedEffect(tick, opened) { if (opened) vm.refresh("") }
        if (opened) AgentChatScreen(vm, if (asTab) null else ::navigateUp) { appNav().navigate(R.id.aiConfigPage) }
    }

    private suspend fun initialEntry(): AgentEntry? {
        val args = arguments ?: return null
        val context = requireContext()
        val sample = args.getLong("appDataId")
        if (sample > 0) {
            val row = runCatchingExceptCancel { AppDataAPI.referenceSamples(id = sample).singleOrNull() }.getOrNull()
            return context.rawEntry(sample, row)
        }
        val skillId = args.getString("skill")
        val skill = AgentSkill.entries.firstOrNull { it.id == skillId }
            ?: AgentSkill.CONSOLIDATE_CATEGORY_RULES.takeIf { args.getBoolean("consolidate") }
        if (skill != null) return skill.entry(context)
        val tab = MappingTab.entries.firstOrNull { it.name == args.getString("mapping") }
        if (tab != null) return context.mappingEntry(tab)
        val creator = args.getString("ruleCreator")
        if (creator == CLOUD_RULES || creator == LOCAL_RULES) {
            return context.rulesEntry(creator, args.getString("ruleAppName").orEmpty())
        }
        return null
    }

    companion object {
        fun skillArgs(skill: AgentSkill, appDataId: Long = 0L) = Bundle().apply {
            putString("skill", skill.id)
            if (appDataId > 0) putLong("appDataId", appDataId)
        }

        fun consolidateArgs() = skillArgs(AgentSkill.CONSOLIDATE_CATEGORY_RULES)

        fun args(tab: MappingTab) = Bundle().apply { putString("mapping", tab.name) }

        fun ruleArgs(creator: String, appName: String): Bundle = Bundle().apply {
            putString("ruleCreator", creator)
            putString("ruleAppName", AgentPrivacy.referenceText(appName))
        }
    }
}

private suspend fun AgentChatViewModel.prepareEntry(id: String, entry: AgentEntry): Boolean {
    if (openContext(id, entry.prompt, entry.references)) return true
    ToastUtils.info(if (sessionError) R.string.agent_session_error else R.string.category_ai_icons_busy)
    return false
}

/** 卡片和表单草稿只在活动内存交接，导航参数中不保存业务文本。 */
internal fun ComposePage.openEntry(entry: AgentEntry) {
    val vm = ViewModelProvider(requireActivity())["ai_tab", AgentChatViewModel::class.java]
    if (vm.loadingSession) return
    val id = UUID.randomUUID().toString()
    lifecycleScope.launch {
        if (vm.prepareEntry(id, entry) && activity != null) appNav().navigate(R.id.aiAssistantChatPage)
    }
}

internal fun ComposePage.openSkill(skill: AgentSkill, appDataId: Long = 0L) {
    appNav().navigate(R.id.aiAssistantChatPage, AiAssistantChatPage.skillArgs(skill, appDataId))
}
