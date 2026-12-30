/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.sheet

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.screen.assetedit.AssetEditScreen
import net.ankio.auto.ui.screen.assetedit.AssetEditTags
import net.ankio.auto.ui.screen.assetedit.AssetEditViewModel
import net.ankio.auto.ui.screen.assetedit.FakeAssetEditRepository
import net.ankio.auto.ui.screen.assetedit.assetTypes
import net.ankio.auto.ui.screen.bookedit.BookEditScreen
import net.ankio.auto.ui.screen.bookedit.BookEditTags
import net.ankio.auto.ui.screen.bookedit.BookEditViewModel
import net.ankio.auto.ui.screen.bookedit.FakeBookEditRepository
import net.ankio.auto.ui.screen.categoryedit.CategoryEditArgs
import net.ankio.auto.ui.screen.categoryedit.CategoryEditScreen
import net.ankio.auto.ui.screen.categoryedit.CategoryEditTags
import net.ankio.auto.ui.screen.categoryedit.CategoryEditViewModel
import net.ankio.auto.ui.screen.categoryedit.FakeCategoryEditRepository
import net.ankio.auto.ui.screen.dataeditor.DataEditor
import net.ankio.auto.ui.screen.dataeditor.DataEditorState
import net.ankio.auto.ui.screen.dataeditor.DataEditorTags
import net.ankio.auto.ui.screen.datafilter.DataFilterScreen
import net.ankio.auto.ui.screen.datafilter.DataFilterStore
import net.ankio.auto.ui.screen.datafilter.DataFilterTags
import net.ankio.auto.ui.screen.datafilter.DataFilterViewModel
import net.ankio.auto.ui.screen.prefs.PrefSection
import net.ankio.auto.ui.screen.prefs.PrefsController
import net.ankio.auto.ui.screen.prefs.PrefsScreen
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.screen.prefs.TextPref
import net.ankio.auto.ui.screen.remark.RemarkFormatScreen
import net.ankio.auto.ui.screen.remark.RemarkFormatTags
import net.ankio.auto.ui.screen.remark.RemarkFormatViewModel
import net.ankio.auto.ui.screen.rule.CategoryRuleEditScreen
import net.ankio.auto.ui.screen.rule.CategoryRuleEditTags
import net.ankio.auto.ui.screen.rule.CategoryRuleEditViewModel
import net.ankio.auto.ui.screen.tagedit.FakeTagEditRepository
import net.ankio.auto.ui.screen.tagedit.TagEditScreen
import net.ankio.auto.ui.screen.tagedit.TagEditTags
import net.ankio.auto.ui.screen.tagedit.TagEditViewModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp", application = Application::class)
class FormImeTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()
    private val paste = (1..25).joinToString("\n") { "配置行$it" }

    /** 弹层与页面可能有不同的 Window，向实际输入框所在的 Compose 根派发 IME。 */
    private fun showKeyboard(field: SemanticsNodeInteraction, action: String) {
        field.performClick().assertIsFocused()
        val root = field.fetchSemanticsNode().root as View
        val keyboard = root.height * 2 / 5
        val bottom = root.height - keyboard
        compose.runOnIdle {
            val ime = WindowInsetsCompat.Type.ime()
            ViewCompat.dispatchApplyWindowInsets(root, WindowInsetsCompat.Builder().setVisible(ime, true)
                .setInsets(ime, Insets.of(0, 0, 0, keyboard)).build())
        }
        compose.waitForIdle()
        val button = compose.onNodeWithTag(action).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("按钮底部 ${button.bottom}，键盘顶部 $bottom", button.bottom <= bottom + 1)
        val input = field.assertIsDisplayed().assertIsFocused().fetchSemanticsNode().boundsInRoot
        assertTrue(input.bottom <= button.top)
    }

    @Test fun longConnectionPasteKeepsBothActionsVisibleAndConfirmsAllLines() {
        var submitted = ""
        val pref = TextPref("paste", R.drawable.icon_edit, R.string.yimu_paste,
            { it.getString(R.string.yimu_paste_note) }, { "" }, { submitted = it; true }, multiLine = true)
        val controller = PrefsController(listOf(PrefSection(R.string.yimu_connection, listOf(pref))))
        compose.setContent { TestTheme { PrefsScreen("MCP", controller, {}) } }
        compose.onNodeWithTag(PrefsTags.item("paste")).performClick()
        val field = compose.field(PrefsTags.EDIT_FIELD)
        field.performTextReplacement(paste)
        field.assertTextContains(paste)
        assertTrue(compose.onNodeWithTag(PrefsTags.EDIT_FIELD).getUnclippedBoundsInRoot().height <= 220.dp)
        showKeyboard(field, PrefsTags.EDIT_OK)
        compose.onNodeWithTag("prefs:editCancel").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag(PrefsTags.EDIT_OK).performClick()
        assertEquals(paste, submitted)
        compose.onNodeWithTag(PrefsTags.EDIT_FIELD).assertDoesNotExist()
    }

    @Test fun dataEditorScrollsOnlyItsContentAbovePinnedActions() {
        val state = DataEditorState(paste)
        var cancelled = false
        compose.setContent {
            TestTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    DataEditor(state, {}, {}, { cancelled = true })
                }
            }
        }
        val target = compose.field(DataEditorTags.TARGET)
        target.performScrollTo().performTextInput("替换")
        showKeyboard(target, DataEditorTags.OK)
        val cancel = compose.onNodeWithTag(DataEditorTags.CANCEL)
        val before = cancel.getUnclippedBoundsInRoot()
        compose.onNodeWithTag(DataEditorTags.REPLACE).performScrollTo().assertIsDisplayed()
        assertEquals(before, cancel.getUnclippedBoundsInRoot())
        cancel.assertIsDisplayed().performClick()
        assertTrue(cancelled)
        assertEquals(paste, state.content)
    }

    @Test fun fullPageCanEditBottomFieldAndSaveWithIme() {
        val store = object : DataFilterStore {
            override var whitelist = paste
            override var blacklist = ""
        }
        val vm = DataFilterViewModel(store)
        var saved = false
        compose.setContent { TestTheme { DataFilterScreen(vm, {}, { saved = true }) } }
        val field = compose.field(DataFilterTags.BLACKLIST)
        field.performScrollTo().performTextInput("过滤词")
        showKeyboard(field, DataFilterTags.SAVE)
        compose.onNodeWithTag(DataFilterTags.SAVE).performClick()
        assertTrue(saved)
        assertEquals("过滤词", store.blacklist)
    }

    @Test fun iconPickerStaysScrollableWhileTypingACategoryQuery() {
        val vm = CategoryEditViewModel(CategoryEditArgs(bookName = "默认"), FakeCategoryEditRepository())
        compose.setContent { TestTheme { CategoryEditScreen(vm) {} } }
        val query = compose.field(CategoryEditTags.SEARCH)
        showKeyboard(query, CategoryEditTags.SAVE)
        query.performTextInput("购")
        query.assertIsFocused().assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(CategoryEditTags.icon(0)))
        compose.onNodeWithTag(CategoryEditTags.icon(0)).assertIsDisplayed().performClick()
        assertEquals("购物", vm.name)
    }

    @Test fun assetSearchAndSaveStayAboveIme() {
        val vm = AssetEditViewModel(0, FakeAssetEditRepository(), assetTypes(true))
        compose.setContent { TestTheme { AssetEditScreen(vm, {}) } }
        compose.field(AssetEditTags.NAME).performTextInput("招商银行")
        val query = compose.field(AssetEditTags.SEARCH)
        showKeyboard(query, AssetEditTags.SAVE)
        query.performTextInput("招商")
        query.assertIsFocused().assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(AssetEditTags.icon(0)))
        compose.onNodeWithTag(AssetEditTags.icon(0)).assertIsDisplayed().performClick()
        assertEquals("招商银行", vm.name)
        assertEquals("builtin:asset_icon_bank_card", vm.icon)
    }

    @Test fun bookNameAndSubmitRemainReachable() {
        val repo = FakeBookEditRepository()
        val vm = BookEditViewModel(null, repo)
        compose.setContent { TestTheme { BookEditScreen(vm, {}, {}) } }
        val name = compose.field(BookEditTags.NAME)
        name.performTextInput("家用")
        showKeyboard(name, BookEditTags.SAVE)
        compose.onNodeWithTag(BookEditTags.SAVE).performClick()
        assertEquals("家用", repo.added.single().name)
    }

    @Test fun tagGroupAndSubmitRemainReachable() {
        val repo = FakeTagEditRepository()
        val vm = TagEditViewModel(0, repo)
        compose.setContent { TestTheme { TagEditScreen(vm) {} } }
        compose.field(TagEditTags.NAME).performTextInput("午餐")
        val group = compose.field(TagEditTags.GROUP)
        group.performTextInput("工作")
        showKeyboard(group, TagEditTags.SAVE)
        compose.onNodeWithTag(TagEditTags.SAVE).performClick()
        assertEquals("工作", repo.saved.single().group)
    }

    @Test fun longTemplateCanBeSavedWithIme() {
        var saved = ""
        val vm = RemarkFormatViewModel({ "" }, { saved = it })
        compose.setContent { TestTheme { RemarkFormatScreen(vm, {}, {}) } }
        val template = compose.field(RemarkFormatTags.TEMPLATE)
        template.performTextReplacement(paste)
        showKeyboard(template, RemarkFormatTags.SAVE)
        compose.onNodeWithTag(RemarkFormatTags.SAVE).performClick()
        assertEquals(paste, saved)
    }

    @Test fun categoryRuleRemarkKeepsApplyVisibleInItsOwnSheet() {
        val vm = CategoryRuleEditViewModel(null, {}, { _, _ -> "" }, {}, {})
        compose.setContent { TestTheme { CategoryRuleEditScreen(vm, {}, {}, {}) } }
        compose.runOnIdle { vm.openRemark() }
        val remark = compose.field(CategoryRuleEditTags.FIELD1)
        remark.performTextReplacement(paste)
        showKeyboard(remark, CategoryRuleEditTags.APPLY)
        compose.onNodeWithTag(CategoryRuleEditTags.APPLY).performClick()
        assertEquals(paste, vm.spec.remark)
    }
}
