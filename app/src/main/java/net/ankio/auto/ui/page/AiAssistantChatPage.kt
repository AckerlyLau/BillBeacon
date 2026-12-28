package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.agent.AgentChatScreen
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.rule.CLOUD_RULES
import net.ankio.auto.ui.screen.rule.LOCAL_RULES

class AiAssistantChatPage(private val asTab: Boolean = false) : ComposePage() {
    private var tick by mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        tick++
    }

    @Composable
    override fun Content() {
        val vm = viewModel<AgentChatViewModel>(viewModelStoreOwner = requireActivity(), key = "ai_tab")
        val tab = MappingTab.entries.firstOrNull { it.name == arguments?.getString("mapping") }
        val creator = arguments?.getString("ruleCreator")
        val appName = arguments?.getString("ruleAppName").orEmpty()
        // 共用会话，映射与识别规则入口各自编辑提示，保留底栏未发送的草稿。
        val editor = when {
            arguments?.getBoolean("consolidate") == true -> remember(vm.active.id) {
                mutableStateOf(getString(R.string.agent_consolidate_prompt))
            }
            tab != null -> remember(tab, vm.active.id) {
                mutableStateOf(getString(R.string.agent_mapping_prompt, getString(tab.title)))
            }
            creator == CLOUD_RULES || creator == LOCAL_RULES -> remember(creator, appName, vm.active.id) {
                val segment = if (creator == CLOUD_RULES) R.string.recognition_rules_cloud else R.string.recognition_rules_local
                val scope = appName.ifBlank { getString(R.string.agent_rule_all_apps) }
                mutableStateOf(getString(R.string.agent_rule_prompt, getString(segment), scope))
            }
            else -> vm.draft
        }
        LaunchedEffect(tick) { vm.refresh("") }
        AgentChatScreen(vm, if (asTab) null else ::navigateUp, editor) { appNav().navigate(R.id.aiConfigPage) }
    }

    companion object {
        fun consolidateArgs() = Bundle().apply { putBoolean("consolidate", true) }

        fun args(tab: MappingTab) = Bundle().apply { putString("mapping", tab.name) }

        fun ruleArgs(creator: String, appName: String): Bundle = Bundle().apply {
            putString("ruleCreator", creator)
            putString("ruleAppName", appName)
        }
    }
}
