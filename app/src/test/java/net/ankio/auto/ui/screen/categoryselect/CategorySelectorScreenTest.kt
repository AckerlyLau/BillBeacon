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
package net.ankio.auto.ui.screen.categoryselect

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.screen.common.EmptyStateTags
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun cat(id: Long, remote: String, parent: String = "-1") =
    CategoryModel().apply { this.id = id; name = "c$id"; remoteId = remote; remoteParentId = parent }

private val data = listOf(
    cat(1, "p1"), cat(2, "p2"), cat(99, "-9998"), cat(100, "-9999"),
    cat(11, "s11", "p1"), cat(12, "s12", "p1"),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CategorySelectorScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun state(current: String? = null, items: List<CategoryModel> = data) =
        CategorySelectorState(current) { items }.also { runBlocking { it.refresh() } }

    @Test fun addButtonFilteredAndChildrenLoaded() {
        val s = state("c1 - c12")
        assertEquals(listOf(1L, 2L), s.parents.map { it.id })
        assertEquals(listOf(11L, 12L), s.children.map { it.id })
        assertEquals(12L, s.selected?.child?.id)
        s.selectParent(s.parents[1])
        assertEquals(emptyList<CategoryModel>(), s.children)
        assertEquals(12L, s.selected?.child?.id)
        assertNull(state("c1").selected?.child)
    }

    @Test fun lateChildrenDoNotReplaceNewlySelectedParentIcons() {
        val delayed = CompletableDeferred<List<CategoryModel>>()
        val expense = CategorySelectorState { delayed.await() }
        val income = CategorySelectorState { listOf(cat(3, "new")) }
        val current = mutableStateOf(BillType.Expend)
        compose.setContent {
            TestTheme {
                val state = if (current.value == BillType.Expend) expense else income
                LaunchedEffect(state) { state.refresh() }
                CategorySelector(state, type = current.value, onTypeChange = { current.value = it }) { _, _ -> }
            }
        }
        compose.onNodeWithTag(CategorySelectorTags.type("Income")).performClick()
        compose.onNodeWithTag(CategorySelectorTags.parent(3)).assertIsDisplayed()
        delayed.complete(data)
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).assertDoesNotExist()
        compose.onNodeWithTag(CategorySelectorTags.parent(3)).assertIsSelected()
    }

    @Test fun pickParentChildAndConfirm() {
        val s = state("c2")
        val picks = mutableListOf<Pair<Long?, Long?>>()
        compose.setContent { TestTheme { CategorySelector(s) { p, c -> picks += p?.id to c?.id } } }
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).performClick()
        compose.runOnIdle { assertEquals(0, picks.size) }
        compose.onNodeWithTag(CategorySelectorTags.child(11)).performClick()
        compose.onNodeWithTag("catsel_ok").assertDoesNotExist()
        assertEquals(listOf(1L to 11L), picks)
    }

    @Test fun directParentAndLeafEachConfirmInOneTap() {
        val s = state("c1")
        val picks = mutableListOf<Pair<Long?, Long?>>()
        compose.setContent { TestTheme { CategorySelector(s) { p, c -> picks += p?.id to c?.id } } }
        compose.onNodeWithTag(CategorySelectorTags.DIRECT).assertIsSelected().performClick()
        compose.onNodeWithTag(CategorySelectorTags.parent(2)).performClick()
        assertEquals(listOf(1L to null, 2L to null), picks)
    }

    @Test fun currentPathScrollsToBothLevelsAndDisambiguatesEqualChildNames() {
        val roots = (1L..20L).map { cat(it, "p$it") }
        val children = (21L..42L).map { cat(it, "s$it", "p20") }
        val duplicate = cat(43, "s43", "p1").apply { name = "c42" }
        val rows = roots + children + duplicate
        assertNull(state("c42", rows).selected)
        val s = state("c20 - c42", rows)
        compose.setContent { TestTheme { CategorySelector(s) { _, _ -> } } }
        compose.onNodeWithTag(CategorySelectorTags.parent(20)).assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag(CategorySelectorTags.child(42)).assertIsDisplayed().assertIsSelected()
        compose.onNodeWithTag(CategorySelectorTags.DIRECT).assertIsNotSelected()
        compose.onNodeWithTag(CategorySelectorTags.PARENTS).performScrollToIndex(0)
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).performClick()
        compose.onNodeWithTag(CategorySelectorTags.child(43)).assertIsNotSelected()
        compose.onNodeWithTag(CategorySelectorTags.PARENTS).performScrollToIndex(19)
        compose.onNodeWithTag(CategorySelectorTags.parent(20)).performClick()
        compose.onNodeWithTag(CategorySelectorTags.child(42)).assertIsDisplayed().assertIsSelected()
    }

    @Test fun liveSearchMatchesBothLevelsAndClearingKeepsTheCurrentSelection() {
        var reads = 0
        val s = CategorySelectorState("c1 - c11") { reads++; data }
        runBlocking { s.refresh() }
        var got: Pair<Long?, Long?>? = null
        compose.setContent { TestTheme { CategorySelector(s) { p, c -> got = p?.id to c?.id } } }
        val search = compose.field(CategorySelectorTags.SEARCH)
        search.performTextInput("C1")
        compose.onNodeWithTag(CategorySelectorTags.result(1)).assertIsDisplayed()
        compose.onNodeWithTag(CategorySelectorTags.result(11)).assertTextContains("c1 - c11").assertIsSelected()
        compose.onNodeWithTag(CategorySelectorTags.result(2)).assertDoesNotExist()
        search.performTextInput("x")
        compose.onNodeWithTag(CategorySelectorTags.RESULTS).assertDoesNotExist()
        compose.onNodeWithTag(EmptyStateTags.ROOT).assertIsDisplayed()
        compose.onNodeWithTag(CategorySelectorTags.CLEAR).performClick()
        compose.onNodeWithTag(CategorySelectorTags.child(11)).assertIsSelected()
        search.performTextInput("12")
        compose.onNodeWithText("c1 - c12").performClick()
        assertEquals(1L to 12L, got)
        assertEquals(1, reads)
    }

    @Test fun narrowSheetKeepsDirectActionVisibleWhileScrollingPaintedChildren() {
        val parent = cat(1L, "p").apply { icon = "builtin:cate_icon_dining" }
        val children = (10L..30L).map { cat(it, "s$it", "p").apply { icon = "builtin:cate_icon_meal" } }
        val state = state(items = listOf(parent) + children)
        var selected: Long? = null
        compose.setContent {
            TestTheme {
                Box(Modifier.size(280.dp, 380.dp)) {
                    CategorySelector(state) { _, c -> selected = c?.id }
                }
            }
        }
        compose.onNodeWithTag(CategorySelectorTags.parent(1)).performClick()
        compose.onNodeWithTag(CategorySelectorTags.CHILDREN).performScrollToIndex(children.lastIndex)
        compose.onNodeWithTag(CategorySelectorTags.DIRECT).assertIsDisplayed()
        compose.onNodeWithTag(CategorySelectorTags.child(30)).assertIsDisplayed().performClick()
        assertEquals(30L, selected)
    }

    @Test fun titleAndTypeToggle() {
        val s = state()
        var picked: org.ezbook.server.constant.BillType? = null
        compose.setContent {
            TestTheme {
                CategorySelector(s, title = "T", type = org.ezbook.server.constant.BillType.Expend, onTypeChange = { picked = it }) { _, _ -> }
            }
        }
        compose.onNodeWithTag(CategorySelectorTags.TITLE).assertExists()
        compose.onNodeWithTag(CategorySelectorTags.type("Income")).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(org.ezbook.server.constant.BillType.Income, picked)
    }

    @Test fun noToggleWithoutType() {
        val state = state()
        compose.setContent { TestTheme { CategorySelector(state, type = BillType.Expend) { _, _ -> } } }
        compose.onNodeWithTag(CategorySelectorTags.type("Income")).assertDoesNotExist()
    }
}

class CategoryChangedTypeTest {
    @Test fun changedTypeOnlyWhenSwitched() {
        assertEquals(org.ezbook.server.constant.BillType.Income,
            changedType(org.ezbook.server.constant.BillType.Expend, org.ezbook.server.constant.BillType.Income))
        assertNull(changedType(org.ezbook.server.constant.BillType.Expend, org.ezbook.server.constant.BillType.Expend))
    }
}
