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

package net.ankio.auto.ui.screen.home.home

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.home.home.cards.book.BookCard
import net.ankio.auto.ui.screen.home.home.cards.book.BookCardTags
import net.ankio.auto.ui.screen.home.home.cards.book.HomeAction
import net.ankio.auto.ui.screen.home.home.cards.book.HomeQuickGrid
import net.ankio.auto.ui.screen.home.home.cards.book.homeActions
import net.ankio.auto.ui.screen.setting.RecognitionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HomePageScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "zh-rCN-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chineseRecognitionShortcutsMatchSettings() =
        checkShortcuts("识别规则", "分类映射", "分类")

    @Test @Config(qualifiers = "en-rUS-w360dp-h800dp-xxhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun englishRecognitionShortcutsFitInFourColumns() =
        checkShortcuts("Recognition Rules", "Category Mapping", "Categories")

    private fun checkShortcuts(rules: String, mapping: String, category: String) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(rules, context.getString(RecognitionEntry.Rules.title))
        assertEquals(mapping, context.getString(RecognitionEntry.Mapping.title))
        compose.setContent {
            TestTheme {
                Box(Modifier.width(328.dp)) { HomeQuickGrid(homeActions(false, false, false)) {} }
            }
        }
        for ((action, label) in listOf(HomeAction.RULES to rules, HomeAction.CATEGORY_MAP to mapping, HomeAction.CATEGORY to category)) {
            compose.onNodeWithTag(BookCardTags.action(action)).assertIsDisplayed().assertTextEquals(label)
            val results = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            val text = results.single()
            assertFalse("$label ${text.size} paragraph=${text.multiParagraph.width}x${text.multiParagraph.height}",
                text.hasVisualOverflow || (0 until text.lineCount).any(text::isLineEllipsized))
        }
    }

    @Test fun canaryDebugNeedsAnExplicitButtonClick() {
        val env = FakeHomeEnv(appVersion = "Canary")
        val vm = HomeViewModel(env)
        compose.setContent { TestTheme { HomePage(vm, {}, {}, {}) {} } }
        assertFalse(env.debugMode)
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        assertTrue(env.debugMode)
    }

    @Test fun menuActionsAndHelpDoc() {
        val env = FakeHomeEnv(helpDocumentationOpened = false)
        val vm = HomeViewModel(env).apply { onResume() }
        val events = mutableListOf<String>()
        compose.setContent {
            TestTheme {
                HomePage(vm, { events += "explore" }, { events += "log" }, { events += "doc" }) {
                    BookCard("钱迹", "com.qj", null, true, homeActions(false, true, false),
                        { events += "app" }, { events += "sync" }, { events += it.name })
                }
            }
        }
        compose.onAllNodesWithTag("home:ai_assistant").assertCountEquals(0)
        compose.onNodeWithTag(HomeTags.LOG).performClick()
        compose.onNodeWithTag(HomeTags.EXPLORE).performClick()
        compose.onNodeWithTag(BookCardTags.APP).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(BookCardTags.SYNC).performClick()
        compose.onNodeWithTag(BookCardTags.action(HomeAction.ASSET_MAP)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onAllNodesWithTag(BookCardTags.action(HomeAction.TAG)).assertCountEquals(0)
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        assertEquals(listOf("log", "explore", "app", "sync", "ASSET_MAP", "doc"), events)
        assertTrue(env.helpDocumentationOpened)
    }

    @Test fun noDuplicateAssistantInHeaderOrShortcutGridOnNarrowScreen() {
        val vm = HomeViewModel(FakeHomeEnv())
        val context = ApplicationProvider.getApplicationContext<Application>()
        val events = mutableListOf<String>()
        compose.setContent {
            TestTheme {
                Box(Modifier.size(320.dp, 480.dp)) {
                    HomePage(
                        vm,
                        onExplore = { events += "explore" },
                        onLog = { events += "log" },
                        onOpenHelpDoc = {},
                        bookAppName = "Local ledger",
                        onBookAppClick = { events += "select" },
                    ) {
                        // 模拟首页状态与月度卡片占满首屏，快捷宫格需向下滚动。
                        Spacer(Modifier.height(500.dp))
                        HomeQuickGrid(homeActions(true, true, true)) { events += it.name }
                    }
                }
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.agent_title)).assertDoesNotExist()
        compose.onNodeWithTag("home:ai_assistant").assertDoesNotExist()
        val explore = compose.onNodeWithTag(HomeTags.EXPLORE)
        val log = compose.onNodeWithTag(HomeTags.LOG)
        assertTrue(explore.getUnclippedBoundsInRoot().right <= log.getUnclippedBoundsInRoot().left)
        explore.assertIsDisplayed().assertContentDescriptionEquals(context.getString(R.string.title_home))
            .performTouchInput { click() }
        log.assertIsDisplayed().performTouchInput { click() }
        val selector = compose.onNodeWithTag(HomeTags.BOOK_APP)
        assertTrue(selector.getUnclippedBoundsInRoot().right <= log.getUnclippedBoundsInRoot().left)
        selector.assertIsDisplayed().performTouchInput { click() }

        val data = compose.onNodeWithTag(BookCardTags.action(HomeAction.DATA))
        data.performScrollTo().assertIsDisplayed().assertTextEquals(context.getString(R.string.home_quick_data))
        compose.onNodeWithTag("bookCard:action:AI_ASSISTANT").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.agent_title)).assertDoesNotExist()
        val rules = compose.onNodeWithTag(BookCardTags.action(HomeAction.RULES))
        assertTrue(data.getUnclippedBoundsInRoot().right <= rules.getUnclippedBoundsInRoot().left)
        data.performTouchInput { click() }
        rules.performTouchInput { click() }
        assertEquals(listOf("explore", "log", "select", "DATA", "RULES"), events)
    }

    /** 分区：小标题位于卡片上方，分区之间留 16dp 间距 */
    @Test fun sectionsHaveTitleAboveContentAndConsistentGap() {
        val vm = HomeViewModel(FakeHomeEnv(helpDocumentationOpened = true)).apply { onResume() }
        compose.setContent {
            TestTheme {
                HomePage(vm, {}, {}, {}) {
                    HomeSection("本月概览") { Box(Modifier.testTag("c1").size(40.dp)) }
                    HomeSection("快捷入口") { Box(Modifier.testTag("c2").size(40.dp)) }
                }
            }
        }
        val title = compose.onNodeWithText("本月概览").getUnclippedBoundsInRoot()
        val c1 = compose.onNodeWithTag("c1").getUnclippedBoundsInRoot()
        val s1 = compose.onNodeWithTag(HomeTags.section("本月概览")).getUnclippedBoundsInRoot()
        val s2 = compose.onNodeWithTag(HomeTags.section("快捷入口")).getUnclippedBoundsInRoot()
        assertTrue(title.bottom <= c1.top)
        assertEquals(16f, (s2.top - s1.bottom).value, 0.5f)
    }
}

