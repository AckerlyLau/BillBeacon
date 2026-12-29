package net.ankio.auto.ui.page.settings

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.prefs.AiAssistantPrefs
import net.ankio.auto.ui.screen.prefs.PromptEntry
import net.ankio.auto.ui.screen.prompt.PromptEditorScreen
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.SystemUtils

/** 只传设置项标识，提示词正文留在编辑页。 */
class PromptEditorPage : ComposePage() {
    companion object {
        private const val KEY = "prompt"
        fun args(entry: PromptEntry) = Bundle().apply { putString(KEY, entry.key) }
    }

    @Composable
    override fun Content() {
        val entry = PromptEntry.entries.firstOrNull { it.key == arguments?.getString(KEY) }
        if (entry == null) {
            LaunchedEffect(Unit) { navigateUp() }
            return
        }
        val store = remember { AiAssistantPrefs.store() }
        val initial = remember(entry) { store.str(entry.key) }
        PromptEditorScreen(
            entry, initial, onBack = ::navigateUp,
            onCopy = { SystemUtils.copyToClipboard(it) },
            onSave = { text ->
                store.setStr(entry.key, text)
                val message = when {
                    text.isNotEmpty() -> R.string.prompt_saved
                    entry.type.appendOnly -> R.string.prompt_agent_cleared
                    else -> R.string.prompt_restored
                }
                ToastUtils.success(message)
                navigateUp()
            },
        )
    }
}
