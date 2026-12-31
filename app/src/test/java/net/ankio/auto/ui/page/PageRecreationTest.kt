/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.page

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.isActive
import com.google.gson.Gson
import net.ankio.auto.R
import net.ankio.auto.http.api.TagAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.intro.ai.AgentParamsViewModel
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.ui.screen.category.CategoryTags
import net.ankio.auto.ui.screen.category.CategoryViewModel
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.tagedit.TagEditTags
import net.ankio.auto.ui.screen.tagedit.TagEditViewModel
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class PageRecreationTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Nav : AppNavigator {
        var returned = 0
        override fun navigate(dest: Int, args: Bundle?) = Unit
        override fun back() { returned++ }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(5_000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open(page: ComposePage): Nav {
        val nav = Nav()
        ToastUtils.init(app)
        compose.activityRule.scenario.onActivity { it.setContent { page.Render(nav) } }
        compose.waitForIdle()
        assertEquals(Lifecycle.State.RESUMED, compose.activity.lifecycle.currentState)
        return nav
    }

    @Test fun assistantParameterDraftSurvivesRecreationWithoutPartiallySaving() {
        open(AiConfigPage())
        val params = ViewModelProvider(compose.activity)[AgentParamsViewModel::class.java]
        val prior = PrefManager.agentContextLength
        compose.runOnIdle {
            params.toggleAdvanced()
            params.editBudget(params.budget.copy(context = ""))
            params.editTemperature("0.")
        }
        compose.activityRule.scenario.recreate()
        open(AiConfigPage())
        assertSame(params, ViewModelProvider(compose.activity)[AgentParamsViewModel::class.java])
        assertTrue(params.expanded)
        assertEquals("", params.budget.context)
        assertEquals("0.", params.temperature)
        assertEquals(prior, PrefManager.agentContextLength)
        compose.onNodeWithTag(PrefsTags.item("agentContextLength")).assertExists()
        compose.onNodeWithTag(PrefsTags.item("agentAdvanced")).assertTextContains(app.getString(R.string.agent_advanced_invalid))
    }

    @Test fun savedDraftReturnsOnlyFromTheRecreatedHost() {
        val original = compose.activity
        val oldNav = open(TagEditPage())
        compose.field(TagEditTags.NAME).performTextInput("早饭")
        val vm = ViewModelProvider(original)[TagEditViewModel::class.java]
        await { vm.name == "早饭" }
        compose.field(TagEditTags.NAME).assertTextContains("早饭")
        compose.activityRule.scenario.recreate()
        val newNav = open(TagEditPage())
        assertNotSame(original, compose.activity)
        assertSame(vm, ViewModelProvider(compose.activity)[TagEditViewModel::class.java])
        assertEquals("早饭", vm.name)
        compose.field(TagEditTags.NAME).assertTextContains("早饭")
        assertTrue(vm.viewModelScope.isActive)
        assertTrue(vm.canSave)
        compose.onNodeWithTag(TagEditTags.SAVE).performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(vm.saving)
        await { newNav.returned == 1 }
        assertEquals(0, oldNav.returned)
        assertEquals("早饭", drive { TagAPI.all() }.single().name)
        compose.activityRule.scenario.recreate()
        assertEquals(0, open(TagEditPage()).returned)
    }

    @Test fun categoryDeletionAfterRecreationAndDefaultsOnlyAffectThisBook() {
        val book = BookNameModel().apply { remoteId = "local"; name = "日常" }
        fun page() = CategoryPage().apply {
            arguments = Bundle().apply { putString(CategoryPage.ARG_BOOK_MODEL, Gson().toJson(book)) }
        }
        fun insert(bookId: String) = drive {
            db.categoryDao().insert(CategoryModel().apply {
                remoteBookId = bookId
                remoteId = "same"
                remoteParentId = "-1"
                type = BillType.Expend
                name = "我的分类"
                icon = "builtin:cate_icon_coffee"
            })
        }
        val here = insert(book.remoteId)
        val other = insert("another")
        open(page())
        val vm = ViewModelProvider(compose.activity)[CategoryViewModel::class.java]
        await { vm.parents.isNotEmpty() }
        compose.onNodeWithTag(CategoryTags.delete(here)).performClick()
        compose.activityRule.scenario.recreate()
        open(page())
        assertSame(vm, ViewModelProvider(compose.activity)[CategoryViewModel::class.java])
        compose.onNodeWithTag(ConfirmTags.OK).performSemanticsAction(SemanticsActions.OnClick)
        assertTrue(vm.viewModelScope.isActive)
        assertNull(vm.pendingDelete)
        await { vm.parents.isEmpty() }
        compose.waitForIdle()
        assertEquals(app.getString(R.string.delete_category_success), ShadowToast.getTextOfLatestToast())
        assertNull(drive { db.categoryDao().getById(here) })
        compose.onNodeWithTag(CategoryTags.RESTORE).performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performSemanticsAction(SemanticsActions.OnClick)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.restore_default_categories_success) }
        val rows = drive { db.categoryDao().all() }
        assertEquals(other, rows.single { it.remoteBookId == "another" }.id)
        assertTrue(rows.any { it.remoteBookId == book.remoteId })
    }
}
