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

package net.ankio.auto.ui.screen.categoryedit

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CategoryEditScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Config(qualifiers = "zh-rCN-w320dp-h700dp-night")
    @Test fun picksPreviewOnlyAndKeepTheCategoryNameUntilExplicitSave() {
        val entries = listOf("coffee", "milktea", "bakery").map { CategoryIconCatalog.byKey(it)!! }
        val repo = FakeCategoryEditRepository().apply {
            iconList = entries.map { e -> CategoryModel().apply { name = e.zhName; icon = e.value } }
            suggest = { name, parent, type ->
                assertEquals("饮品", name)
                assertEquals("餐饮", parent)
                assertEquals(BillType.Expend, type)
                entries.drop(1)
            }
        }
        val vm = CategoryEditViewModel(CategoryEditArgs(parentName = "餐饮"), repo)
        compose.setContent { TestTheme { CategoryEditScreen(vm) {} } }
        compose.onNodeWithTag(CategoryEditTags.SUGGEST).performClick()
        compose.onNodeWithTag(CategoryEditTags.pick(0)).assertIsSelected()
        assertEquals(entries[1].value, vm.selected?.icon)
        compose.onNodeWithTag(CategoryEditTags.icon(0)).performClick().assertIsSelected()
        assertEquals(entries[0].value, vm.selected?.icon)
        compose.onNodeWithTag(CategoryEditTags.pick(1)).performClick().assertIsSelected()
        assertTrue(repo.saved.isEmpty())
        assertEquals("饮品", vm.name)
        compose.onNodeWithTag(CategoryEditTags.SAVE).performClick()
        assertEquals(entries[2].value, repo.saved.single().icon)
        assertEquals("饮品", repo.saved.single().name)
    }

    @Test fun cancelAndEmptyReplyLeaveTheExistingSelectionIntact() {
        val gate = CompletableDeferred<List<CategoryIconCatalog.Entry>>()
        val repo = FakeCategoryEditRepository().apply { suggest = { _, _, _ -> gate.await() } }
        val events = mutableListOf<CategoryEditEvent>()
        val vm = CategoryEditViewModel(CategoryEditArgs(), repo, events::add)
        compose.setContent { TestTheme { CategoryEditScreen(vm) {} } }
        compose.onNodeWithTag(CategoryEditTags.SUGGEST).performClick()
        compose.onNodeWithTag(CategoryEditTags.CANCEL).performClick()
        gate.complete(listOf(CategoryIconCatalog.entries.first()))
        compose.runOnIdle {
            assertTrue(vm.suggestions.isEmpty())
            vm.updateName(" ")
        }
        compose.onNodeWithTag(CategoryEditTags.SUGGEST).performClick()
        assertEquals(CategoryEditEvent.Toast(R.string.category_name_empty, true), events.single())
        compose.runOnIdle {
            vm.updateName("茶铺")
            repo.suggest = { _, _, _ -> emptyList() }
        }
        compose.onNodeWithTag(CategoryEditTags.SUGGEST).performClick()
        compose.onNodeWithText("No matching built-in icons found.", substring = true).assertIsDisplayed()
        assertEquals(repo.iconList.first(), vm.selected)
        assertTrue(repo.saved.isEmpty())
    }

    @Test fun searchSelectSave() {
        val repo = FakeCategoryEditRepository()
        val vm = CategoryEditViewModel(CategoryEditArgs(bookName = "默认"), repo)
        compose.setContent { TestTheme { CategoryEditScreen(vm) {} } }
        compose.field(CategoryEditTags.SEARCH).performTextInput("购")
        compose.onNodeWithTag(CategoryEditTags.icon(0)).performClick()
        assertEquals("购物", vm.name)
        compose.onNodeWithTag(CategoryEditTags.SAVE).performClick()
        assertEquals("u/购物", repo.saved.single().icon)
    }
}
