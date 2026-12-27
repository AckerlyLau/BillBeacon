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
        // 共用唯一的会话写入方。映射页的快捷提示不覆盖底栏未发送的草稿。
        val editor = if (tab == null) vm.draft else remember(tab, vm.active.id) {
            mutableStateOf(getString(R.string.agent_mapping_prompt, getString(tab.title)))
        }
        LaunchedEffect(tick) { vm.refresh("") }
        AgentChatScreen(vm, if (asTab) null else ::navigateUp, editor) { appNav().navigate(R.id.aiConfigPage) }
    }

    companion object {
        fun args(tab: MappingTab) = Bundle().apply { putString("mapping", tab.name) }
    }
}
