package net.ankio.auto.ui.screen.prompt

import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.nav.NavDest
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.settings.AIAssistantPreferencePage
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.prefs.AiAssistantPrefs
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.screen.prefs.PromptEntry
import net.ankio.auto.ui.screen.prefs.promptStats
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.systemPrompt
import org.ezbook.server.analysis.PromptExamples
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
class PromptEditorTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = AiAssistantPrefs.store()

    private fun mount(restoration: StateRestorationTester? = null) {
        ToastUtils.init(app)
        PrefManager.featureAiAvailable = false
        val settings = AIAssistantPreferencePage()
        var editorArgs by mutableStateOf<Bundle?>(null)
        val nav = object : AppNavigator {
            override fun navigate(dest: Int, args: Bundle?) {
                assertEquals(R.id.promptEditorPage, dest)
                editorArgs = requireNotNull(args)
            }
            override fun back() {
                editorArgs = null
            }
        }
        val content: @Composable () -> Unit = {
            val args = editorArgs
            if (args == null) settings.Render(nav)
            else remember(args) {
                (NavRegistry.destOf(R.id.promptEditorPage) as NavDest.Page).create().apply { arguments = args }
            }.Render(nav)
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun click(tag: String) {
        node(tag).performClick()
        compose.waitForIdle()
    }

    private fun open(entry: PromptEntry) {
        node(PrefsTags.item(entry.key)).performScrollTo().performClick()
        compose.waitForIdle()
        node("prompt:field").assertTextEquals(entry.type.effective(store.str(entry.key)))
        node("prompt:save").assertIsNotEnabled()
    }

    private fun previewLayout(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node("prompt:system").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private fun assertExpanded(text: String) {
        val layout = previewLayout()
        assertFalse(layout.didOverflowHeight)
        assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1))
    }

    @Test fun allFiveEntriesOpenAndUseOnlySyntheticExamplesWithAiOff() {
        PrefManager.defaultBook = "不可出现在预览中的账本"
        mount()
        for (entry in PromptEntry.entries) {
            open(entry)
            compose.onNodeWithText(app.promptStats(entry.type.defaultText)).assertExists()
            click("prompt:preview")
            val marker = when (entry) {
                PromptEntry.BILL -> "Received At:"
                PromptEntry.ASSET -> "示例储蓄"
                PromptEntry.CATEGORY -> "Similar Historical Orders (Top 10"
                PromptEntry.SUMMARY -> "结构化数据JSON"
                PromptEntry.AGENT -> PromptExamples.userInput(entry.type)
            }
            node("prompt:user").assertTextContains(marker, substring = true)
            if (entry == PromptEntry.BILL) node("prompt:ocr").assertTextContains("OCR 辅助文本", substring = true)
            compose.onNodeWithText(PrefManager.defaultBook, substring = true).assertDoesNotExist()
            click(BackTopBarTags.BACK)
        }
        assertFalse(PrefManager.featureAiAvailable)
    }

    @Test fun agentPreviewsBothReadOnlyProtocolsAndSavesOnlyTheExtraText() {
        val entry = PromptEntry.AGENT
        val extra = "先给结论\n  用表格对比收支"
        PrefManager.agentToolMode = "auto"
        mount()
        node(PrefsTags.item(entry.key)).performScrollTo()
            .assertTextContains(app.getString(R.string.prompt_default), substring = true)
            .assertTextContains("0 行 · 0 字符", substring = true)
        open(entry)
        compose.onNodeWithText(app.getString(R.string.prompt_agent_placeholder)).assertIsDisplayed()
        node("prompt:copy").assertIsNotEnabled()
        node("prompt:reset").assertIsNotEnabled()
        click("prompt:preview")
        node("prompt:native").assertIsSelected()
        compose.onNodeWithText(app.getString(R.string.prompt_agent_native_scope)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.prompt_agent_unset)).assertIsDisplayed()
        click("prompt:expand")
        node("prompt:system").assertTextEquals(systemPrompt(true))
        click("prompt:expand")
        click("prompt:edit")
        node("prompt:field").performTextReplacement(extra)
        click("prompt:copy")
        assertEquals(extra, app.getSystemService(ClipboardManager::class.java)!!.primaryClip!!.getItemAt(0).text.toString())
        click("prompt:diff")
        compose.onNodeWithText("+ 2").assertIsDisplayed()
        compose.onNodeWithText("− 0").assertIsDisplayed()
        compose.onNodeWithText("  用表格对比收支").assertIsDisplayed()
        click("prompt:preview")
        node("prompt:extra").assertTextEquals(extra).assertIsDisplayed()
        click("prompt:expand")
        node("prompt:system").assertTextEquals(systemPrompt(true, extra))
        assertExpanded(systemPrompt(true, extra))
        click("prompt:expand")
        click("prompt:react")
        node("prompt:react").assertIsSelected()
        compose.onNodeWithText(app.getString(R.string.prompt_agent_react_scope)).assertIsDisplayed()
        click("prompt:expand")
        node("prompt:system").assertTextEquals(systemPrompt(false, extra))
        assertExpanded(systemPrompt(false, extra))
        node("prompt:extra").assertDoesNotExist()
        assertEquals("auto", PrefManager.agentToolMode)
        assertEquals("", PrefManager.aiAgentExtraPrompt)
        assertEquals(0, license.requestCount)
        click("prompt:save")
        assertEquals(extra, PrefManager.aiAgentExtraPrompt)
        node(PrefsTags.item(entry.key)).performScrollTo()
            .assertTextContains(app.getString(R.string.prompt_custom), substring = true)
            .assertTextContains(app.promptStats(extra), substring = true)
        open(entry)
    }

    @Test fun agentResetIsAConfirmedDraftUntilSavedAndBlankRestoresOnlyTheBase() {
        val entry = PromptEntry.AGENT
        val initial = "按周总结"
        PrefManager.aiAgentExtraPrompt = initial
        mount()
        open(entry)
        click("prompt:reset")
        compose.onNodeWithText(app.getString(R.string.prompt_agent_reset_message)).assertIsDisplayed()
        click(ConfirmTags.CANCEL)
        node("prompt:field").assertTextEquals(initial)
        click("prompt:reset")
        click(ConfirmTags.OK)
        node("prompt:field").assertTextEquals("")
        assertEquals(initial, PrefManager.aiAgentExtraPrompt)
        click("prompt:diff")
        compose.onNodeWithText(app.getString(R.string.prompt_agent_unset)).assertIsDisplayed()
        click(BackTopBarTags.BACK)
        click(ConfirmTags.OK)
        assertEquals(initial, PrefManager.aiAgentExtraPrompt)
        open(entry)
        node("prompt:field").performTextReplacement(" \n　")
        click("prompt:preview")
        click("prompt:expand")
        node("prompt:system").assertTextEquals(systemPrompt(true))
        click("prompt:save")
        assertEquals("", PrefManager.aiAgentExtraPrompt)
        open(entry)
        node("prompt:field").assertTextEquals("")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp-xhdpi")
    fun narrowEnglishEditorCanPreviewAndClearOnlyTheAssistantInstructions() {
        val extra = "Use a weekly table."
        PrefManager.aiAgentExtraPrompt = extra
        PrefManager.aiSummaryPrompt = "Keep totals by month."
        mount()
        open(PromptEntry.AGENT)
        node(BackTopBarTags.TITLE).assertTextEquals("AI chat instructions").assertIsDisplayed()
        click("prompt:preview")
        node("prompt:native").assertTextEquals("Native tools").assertIsDisplayed()
        node("prompt:react").assertTextEquals("JSON ReAct").assertIsDisplayed()
        node("prompt:extra").assertTextEquals(extra).assertIsDisplayed()
        click("prompt:reset")
        click(ConfirmTags.OK)
        compose.onNodeWithText(app.getString(R.string.prompt_agent_placeholder)).assertIsDisplayed()
        click("prompt:save")
        assertEquals("", PrefManager.aiAgentExtraPrompt)
        assertEquals("Keep totals by month.", PrefManager.aiSummaryPrompt)
    }

    @Test fun editComparePreviewCopySaveAndRestore() {
        val entry = PromptEntry.SUMMARY
        val draft = "提取本期趋势\n汇总每日金额"
        store.setStr(entry.key, draft)
        mount()
        open(entry)
        val changed = "$draft\n列出前三项支出"
        node("prompt:field").performTextReplacement(changed)
        compose.onNodeWithText(app.getString(R.string.prompt_unsaved)).assertExists()
        click("prompt:copy")
        assertEquals(changed, app.getSystemService(ClipboardManager::class.java)!!.primaryClip!!.getItemAt(0).text.toString())
        click("prompt:diff")
        node("prompt:changesOnly").assertIsSelected()
        click("prompt:changesOnly")
        node("prompt:changesOnly").assertIsNotSelected()
        click("prompt:preview")
        node("prompt:system").assertTextEquals(changed)
        click("prompt:edit")
        node("prompt:field").assertTextEquals(changed)
        click("prompt:save")
        assertEquals(changed, store.str(entry.key))
        open(entry)
        click("prompt:reset")
        click(ConfirmTags.CANCEL)
        node("prompt:field").assertTextEquals(changed)
        click("prompt:reset")
        click(ConfirmTags.OK)
        node("prompt:field").assertTextEquals(entry.type.defaultText)
        assertEquals(changed, store.str(entry.key))
        click("prompt:diff")
        compose.onNodeWithText(app.getString(R.string.prompt_no_changes)).assertExists()
        click("prompt:save")
        assertEquals("", store.str(entry.key))
    }

    @Test fun bothBackPathsProtectDraftAndDiscardDoesNotWrite() {
        val entry = PromptEntry.ASSET
        mount()
        open(entry)
        node("prompt:field").performTextReplacement("尚未保存")
        click(BackTopBarTags.BACK)
        click(ConfirmTags.CANCEL)
        node("prompt:field").assertTextEquals("尚未保存")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        click(ConfirmTags.OK)
        node("prompt:field").assertDoesNotExist()
        assertEquals("", store.str(entry.key))
    }

    @Test fun expandedMonthlyDraftSurvivesRecreationAndOnlySaveUpdatesTheOriginalEntry() {
        val restoration = StateRestorationTester(compose)
        val entry = PromptEntry.SUMMARY
        val extra = "按周列出消费趋势"
        val draft = entry.type.defaultText + "\n" + extra
        mount(restoration)
        open(entry)
        node("prompt:field").performTextReplacement(draft)
        click("prompt:diff")
        compose.onNodeWithText(extra).assertIsDisplayed()
        click("prompt:preview")
        assertTrue(previewLayout().didOverflowHeight)
        click("prompt:expand")
        assertExpanded(draft)

        restoration.emulateSavedInstanceStateRestore()
        node("prompt:preview").assertIsSelected()
        assertExpanded(draft)
        node("prompt:system").assertTextEquals(draft)
        click("prompt:edit")
        node("prompt:field").assertTextEquals(draft)
        assertEquals("", store.str(entry.key))
        click("prompt:save")
        node(PrefsTags.item(entry.key)).performScrollTo()
            .assertTextContains(app.getString(R.string.prompt_custom), substring = true)
            .assertTextContains(app.promptStats(draft), substring = true)
    }

    @Test fun clearUsesDefaultInPreviewAndSavesTheEmptySentinel() {
        val entry = PromptEntry.BILL
        store.setStr(entry.key, "旧内容")
        mount()
        open(entry)
        node("prompt:field").performTextClearance()
        click("prompt:preview")
        node("prompt:system").assertTextEquals(entry.type.defaultText)
        click("prompt:save")
        assertEquals("", store.str(entry.key))
    }

    @Test fun canonicalValuesReachPreferencesAndRoomWithoutManualFullSync() {
        val prefs = app.getSharedPreferences("it", 0)
        fun awaitRoom(key: String, expected: String) = drive {
            withTimeout(3000) {
                while (db.settingDao().query(key)?.value != expected) delay(10)
            }
        }
        for (entry in PromptEntry.entries) {
            val type = entry.type
            prefs.edit().putString(type.key, type.defaultText).apply()
            assertEquals("", store.str(entry.key))
            for (reset in listOf(type.defaultText, " \t\n ", "")) {
                val custom = "  按原文保留空格\n${entry.key}  "
                store.setStr(entry.key, custom)
                assertEquals(custom, store.str(entry.key))
                awaitRoom(type.key, custom)
                store.setStr(entry.key, reset)
                assertEquals("", prefs.getString(type.key, null))
                awaitRoom(type.key, "")
            }
        }
    }
}
