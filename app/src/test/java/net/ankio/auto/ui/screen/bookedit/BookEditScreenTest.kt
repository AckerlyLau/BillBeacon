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

package net.ankio.auto.ui.screen.bookedit

import android.app.Application
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.awaitCancellation
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import org.ezbook.server.constant.BookIconCatalog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BookEditScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-night")
    fun chooseAmongRankedPicksOrGridAndSaveOnlyOnConfirmation() {
        val repo = FakeBookEditRepository().apply {
            suggest = { listOf("advance", "reimburse").map { BookIconCatalog.byKey(it)!! } }
        }
        val vm = BookEditViewModel(null, repo)
        compose.setContent { TestTheme { BookEditScreen(vm, {}) { vm.updateIcon("data:image/png;base64,AA") } } }
        compose.field(BookEditTags.NAME).performTextInput("预付报销")
        compose.onNodeWithTag(BookEditTags.SUGGEST).performClick()
        compose.onNodeWithTag(BookEditTags.pick(0)).assertIsSelected()
        compose.onNodeWithTag(BookEditTags.pick(1)).performClick().assertIsSelected()
        assertEquals("builtin:book_icon_reimburse", vm.icon)
        compose.onNodeWithTag(BookEditTags.ALBUM).performClick()
        assertEquals("data:image/png;base64,AA", vm.icon)
        compose.onNodeWithTag(BookEditTags.AUTO).performClick()
        assertEquals("", vm.icon)
        compose.field(BookEditTags.SEARCH).performTextInput("旅行")
        compose.onNodeWithTag(BookEditTags.icon("travel")).performClick().assertIsSelected()
        assertEquals(0, repo.added.size)
        compose.onNodeWithTag(BookEditTags.SAVE).performClick()
        assertEquals("builtin:book_icon_travel", repo.added.single().icon)
        assertEquals("预付报销", repo.added.single().name)
    }

    @Test fun cancelLeavesTheExistingPreviewIntact() {
        val repo = FakeBookEditRepository().apply { suggest = { awaitCancellation() } }
        val vm = BookEditViewModel(null, repo)
        vm.updateName("家庭")
        vm.updateIcon("builtin:book_icon_home")
        compose.setContent { TestTheme { BookEditScreen(vm, {}) {} } }
        compose.onNodeWithTag(BookEditTags.SUGGEST).performClick()
        compose.onNodeWithTag(BookEditTags.CANCEL).performClick()
        assertEquals(false, vm.recommending)
        assertEquals("builtin:book_icon_home", vm.icon)
        assertEquals(0, repo.added.size)
    }

    @Test fun pickIconAndSave() {
        val repo = FakeBookEditRepository()
        val vm = BookEditViewModel(null, repo)
        var picks = 0
        compose.setContent { TestTheme { BookEditScreen(vm, {}) { picks++ } } }
        compose.onNodeWithTag(BookEditTags.ICON).performClick()
        assertEquals(1, picks)
        compose.field(BookEditTags.NAME).performTextInput("家庭")
        compose.onNodeWithTag(BookEditTags.SAVE).performClick()
        assertEquals("家庭", repo.added.single().name)
    }
}
