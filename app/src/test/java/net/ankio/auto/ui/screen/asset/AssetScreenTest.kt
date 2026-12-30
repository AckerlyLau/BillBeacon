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

package net.ankio.auto.ui.screen.asset

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import org.ezbook.server.constant.AssetsType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssetScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun narrowScreenKeepsIconMatchingEditAndReorderSeparate() {
        val repo = FakeAssetRepository(asset(1, "Daily wallet"), asset(2, "Cash", sort = 1))
        val vm = AssetViewModel(repo).apply { reload() }
        val edits = mutableListOf<Long>()
        var matches = 0
        compose.setContent {
            TestTheme {
                AssetScreen(vm, {}, showCurrency = true, onAiIcons = { matches++ }) { edits += it }
            }
        }
        compose.onNodeWithTag(AssetTags.AI_ICONS).assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithTag(AssetTags.icon(1), true).assertIsDisplayed()
        compose.onNodeWithText("Daily wallet", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(AssetTags.row(1)).performTouchInput { click() }
        compose.onNodeWithTag(AssetTags.down(1)).performTouchInput { click() }
        assertEquals(1, matches)
        assertEquals(listOf(1L), edits)
        assertEquals(listOf(2L, 1L), vm.items.map { it.id })
    }

    @Test fun filterEditMoveDelete() {
        val repo = FakeAssetRepository(asset(1, "a", sort = 0), asset(2, "b", sort = 1), asset(3, "c", AssetsType.CREDIT))
        val vm = AssetViewModel(repo).apply { reload() }
        val edits = mutableListOf<Long>()
        compose.setContent { TestTheme { AssetScreen(vm, {}) { edits += it } } }
        // 点击名称区域。窄屏行中心可能落在 Material 3 排序按钮的触控范围内。
        compose.onNodeWithTag(AssetTags.row(2)).performTouchInput { click(centerLeft.copy(x = width * 0.15f)) }
        compose.onNodeWithTag(AssetTags.ADD).performClick()
        assertEquals(listOf(2L, 0L), edits)
        compose.onNodeWithTag(AssetTags.down(1)).performClick()
        assertEquals(listOf(2L, 1L, 3L), vm.items.map { it.id })
        compose.onNodeWithTag(AssetTags.delete(3)).performClick()
        assertEquals(3L, vm.pendingDelete?.id)
        vm.cancelDelete()
        compose.onNodeWithTag(AssetTags.filter(AssetsType.CREDIT)).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(3L), vm.items.map { it.id })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp")
    fun narrowAssetFiltersAndLastDeleteActionAreReachableWithCurrencyEnabled() {
        val repo = FakeAssetRepository(*Array(12) { i -> asset(i + 1L, "日常账户$i", sort = i) })
        val vm = AssetViewModel(repo).apply { reload() }
        var added = false
        compose.setContent { TestTheme { AssetScreen(vm, {}, showCurrency = true) { added = true } } }
        compose.onNodeWithTag(AssetTags.filter(AssetsType.CREDITOR)).assertIsDisplayed().performTouchInput { click() }
        assertEquals(AssetsType.CREDITOR, vm.type)
        compose.onNodeWithTag(AssetTags.filter(null)).performTouchInput { click() }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(11)
        compose.onNodeWithTag(AssetTags.delete(12)).assertIsDisplayed().performTouchInput { click() }
        assertEquals(12L, vm.pendingDelete?.id)
        assertEquals(false, added)
    }
}
