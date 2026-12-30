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

package net.ankio.auto.ui.screen.assetedit

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.AssetIconCatalog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssetEditScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "zh-rCN")
    fun searchSelectSave() {
        val repo = FakeAssetEditRepository()
        val vm = AssetEditViewModel(0, repo, assetTypes(true))
        compose.setContent { TestTheme { AssetEditScreen(vm, {}) } }
        compose.field(AssetEditTags.NAME).performTextInput("招商银行")
        compose.field(AssetEditTags.SEARCH).performTextInput("招商")
        compose.onNodeWithTag(AssetEditTags.icon(0)).performClick()
        compose.onNodeWithTag(AssetEditTags.SAVE).performClick()
        assertEquals("招商银行", repo.saved.single().name)
        assertEquals("builtin:asset_icon_bank_card", repo.saved.single().icon)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-night")
    fun rankedSuggestionsCanBeSwitchedResetAndSavedExplicitly() {
        val repo = FakeAssetEditRepository().apply {
            suggest = { name, type ->
                assertEquals("工作报销", name)
                assertEquals(AssetsType.BORROWER, type)
                listOf("reimburse", "receivable").map { AssetIconCatalog.byKey(it)!! }
            }
        }
        val vm = AssetEditViewModel(0, repo, assetTypes(true))
        vm.updateType(AssetsType.BORROWER)
        compose.setContent { TestTheme { AssetEditScreen(vm, {}) } }
        compose.field(AssetEditTags.NAME).performTextInput("工作报销")
        compose.onNodeWithTag(AssetEditTags.SUGGEST).performClick()
        compose.onNodeWithTag(AssetEditTags.pick(0)).assertIsSelected()
        assertEquals("builtin:asset_icon_reimburse", vm.icon)
        compose.onNodeWithTag(AssetEditTags.pick(1)).performClick().assertIsSelected()
        assertEquals("builtin:asset_icon_receivable", vm.icon)
        compose.onNodeWithTag(AssetEditTags.AUTO).performClick()
        assertEquals("", vm.icon)
        assertTrue(repo.saved.isEmpty())
        compose.onNodeWithTag(AssetEditTags.pick(1)).performClick()
        compose.onNodeWithTag(AssetEditTags.SAVE).performClick()
        assertEquals("builtin:asset_icon_receivable", repo.saved.single().icon)
        assertEquals("工作报销", repo.saved.single().name)
    }
}
