/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.google.gson.Gson
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.api.LocalAppNavigator
import net.ankio.auto.ui.nav.ComposeNavigator
import net.ankio.auto.ui.page.CategoryPage
import net.ankio.auto.ui.screen.category.CategoryTags
import net.ankio.auto.ui.screen.category.CategoryViewModel
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.home.HomeScreen
import net.ankio.auto.ui.screen.home.HomeTabs
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.agent.CategoryIconPreview
import org.ezbook.server.agent.ChangeImpact
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class CategoryIconAssistantTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val book = BookNameModel().apply { name = "日常账本"; remoteId = "daily" }
    private lateinit var nav: NavHostController
    private val navigator = ComposeNavigator { nav }
    private val chat get() = ViewModelProvider(compose.activity)["ai_tab", AgentChatViewModel::class.java]

    @Before fun configure() {
        ToastUtils.init(app)
        PrefManager.helpDocumentationOpened = true
        PrefManager.saveAiProfile(AiModelProfile("demo", "Demo", AiProtocol.OPENAI_CHAT,
            license.url("/v1").toString(), "demo-model"), "")
        drive { db.bookNameDao().insertOrReplace(book) }
    }

    private fun category(
        name: String, icon: String? = null, parent: String = "-1", type: BillType = BillType.Expend,
        bookId: String = book.remoteId,
    ) = drive {
        db.categoryDao().insert(CategoryModel().apply {
            this.name = name
            this.type = type
            this.icon = icon
            remoteBookId = bookId
            remoteId = name
            remoteParentId = parent
        })
    }

    private fun await(test: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun tap(tag: String) {
        await { exists(tag) }
        compose.onNodeWithTag(tag).performClick()
    }

    private fun open(tabDraft: String = ""): CategoryViewModel {
        compose.setContent {
            TestTheme {
                nav = rememberNavController()
                CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(nav) }
            }
        }
        if (tabDraft.isNotEmpty()) {
            compose.onNode(hasText(app.getString(HomeTabs.AI.titleResId)) and hasAnyAncestor(hasTestTag("home:tabs")))
                .performClick()
            await { exists("agent:input") }
            compose.field("agent:input").performTextInput(tabDraft)
        }
        compose.runOnIdle {
            navigator.navigate(R.id.categoryPage, Bundle().apply {
                putString(CategoryPage.ARG_BOOK_MODEL, Gson().toJson(book))
            })
        }
        await { exists(CategoryTags.AI_ICONS) }
        return compose.runOnIdle { ViewModelProvider(requireNotNull(nav.currentBackStackEntry))[CategoryViewModel::class.java] }
    }

    private fun tool(name: String, args: String) {
        val call = """{"id":"t","type":"function","function":{"name":"$name","arguments":${Gson().toJson(args)}}}"""
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[$call]}}]}"""))
    }

    private fun propose(vararg choices: Pair<Long, String>) {
        val items = choices.joinToString { (id, key) -> """{"type":"UPDATE_CATEGORY_ICON","id":$id,"iconKey":"$key"}""" }
        tool("propose_rule_changes", """{"summary":"补全分类图标","operations":[$items]}""")
    }

    private fun awaitPlan() = await {
        compose.onAllNodes(hasTestTag("agent:apply") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    fun pendingSelectionAndFollowUpTravelFromSheetToFullScreenWithoutAnotherRequest() {
        val previous = ChatSession(SessionInfo(title = "上月收支"), listOf(Exchange("原提问", "原回复")))
        drive { AgentSessions.access { save(previous) } }
        val coffee = category("咖啡")
        val salary = category("工资", type = BillType.Income)
        val page = open("底栏未发送的草稿")
        val vm = chat
        assertEquals(previous.info.id, vm.active.id)
        tool("list_category_icons", """{"book":"日常账本","missingOnly":true}""")
        tool("list_builtin_icons", """{"keyword":"coffee"}""")
        propose(coffee to "coffee", salary to "salary")
        tap(CategoryTags.AI_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:icons:sheet").assertIsDisplayed()
        compose.onNodeWithTag("agent:select:1").assertIsOn().assertTextContains(book.name)
            .assertTextContains("咖啡").assertTextContains(app.getString(R.string.agent_icon_unset))
            .assertTextContains(app.getString(R.string.cate_label_coffee))
        compose.onNodeWithTag("agent:select:2").performScrollTo().performClick()
        compose.field("agent:input").performTextInput("改用其他图标")
        val task = vm.active.id
        val turn = vm.turns.single()
        assertNotEquals(previous.info.id, task)
        val saved = drive { AgentSessions.access { list().map { read(it) } } }
        assertEquals(listOf(task, previous.info.id), saved.map { it.info.id })
        assertEquals(previous, saved.last())
        val prompt = saved.first().messages.single().question
        assertTrue(book.name in prompt && AgentSkill.ASSIGN_CATEGORY_ICONS.prompt(app) in prompt)
        val body = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        val messages = JsonParser.parseString(body).asJsonObject["messages"].asJsonArray
        assertEquals(prompt, messages.last().asJsonObject["content"].asString)
        assertEquals("底栏未发送的草稿", vm.input)
        assertFalse("原提问" in body || vm.input in body)
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        tap("agent:icons:close")
        tap(CategoryTags.AI_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        tap("agent:icons:expand")
        await { exists("agent:drawer") && !exists("agent:icons:sheet") }
        compose.runOnIdle {
            assertEquals(R.id.aiAssistantChatPage, nav.currentBackStackEntry?.arguments?.getInt("dest"))
            assertSame(vm, chat)
            assertSame(turn, chat.turns.single())
            assertEquals(task, chat.active.id)
        }
        compose.field("agent:input").assertTextContains("改用其他图标")
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 1))
            .performScrollTo().performClick()
        await { exists("agent:undo") }
        compose.onNodeWithText("1/2 · 咖啡").assertIsDisplayed()
        assertEquals("1/2 · 咖啡", drive { db.ruleChangeAuditDao().list().single().summary })
        assertEquals("builtin:cate_icon_coffee", drive { db.categoryDao().getById(coffee)?.icon })
        assertNull(drive { db.categoryDao().getById(salary)?.icon })
        assertEquals(3, license.requestCount)
        tap(BackTopBarTags.BACK)
        await { page.parents.singleOrNull()?.icon == "builtin:cate_icon_coffee" }
        tap(BackTopBarTags.BACK)
        compose.field("agent:input").assertTextContains("底栏未发送的草稿")
    }

    @Test fun childCanBeAppliedAndFollowedUpInSheetThenRefreshesWithoutCollapsing() {
        val root = category("餐饮", "builtin:cate_icon_dining")
        val child = category("午餐", "  ", parent = "餐饮")
        category("咖啡", bookId = "other")
        val page = open()
        await { exists(CategoryTags.parent(root)) }
        compose.onNodeWithTag(CategoryTags.parent(root)).performSemanticsAction(SemanticsActions.OnClick)
        await { page.children["餐饮"]?.singleOrNull()?.icon == "  " }
        propose(child to "meal")
        tap(CategoryTags.AI_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:select:1").assertTextContains("餐饮 - 午餐")
        compose.onNodeWithTag("agent:apply").performScrollTo().performClick()
        await { exists("agent:undo") && chat.ready }
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"已完成"}}]}"""))
        compose.field("agent:input").performTextInput("还有遗漏吗")
        tap("agent:send")
        await { chat.turns.last().text == "已完成" && chat.canManageSessions }
        tap("agent:icons:close")
        await { page.children["餐饮"]?.singleOrNull()?.icon == "builtin:cate_icon_meal" }
        tap(CategoryTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.category_ai_icons_empty) }
        assertFalse(exists("agent:icons:sheet"))
        assertEquals(2, license.requestCount)
    }

    private fun startStreaming(tabDraft: String = ""): ChatTurn {
        category("收入", type = BillType.Income)
        open(tabDraft)
        val frame = """data: {"choices":[{"delta":{"content":"准备图标"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        tap(CategoryTags.AI_ICONS)
        await { exists("agent:stop") && chat.turns.lastOrNull()?.text == "准备图标" }
        return chat.turns.single()
    }

    @Test fun closingDuringStreamingLeavesTheRequestRunningUntilStoppedInTheTab() {
        val turn = startStreaming("底栏草稿")
        tap("agent:icons:close")
        tap(BackTopBarTags.BACK)
        await { exists("agent:stop") && exists("home:tabs") }
        assertSame(turn, chat.turns.single())
        compose.field("agent:input").assertTextContains("底栏草稿")
        tap("agent:stop")
        await { chat.ready }
        assertEquals(1, license.requestCount)
    }

    @Test fun expansionDuringStreamingKeepsTheSameRequestAndBusyClickDoesNotInterruptIt() {
        val turn = startStreaming()
        tap("agent:icons:expand")
        await { exists("agent:drawer") && exists("agent:stop") }
        assertSame(turn, chat.turns.single())
        tap(BackTopBarTags.BACK)
        tap(CategoryTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.category_ai_icons_busy) }
        assertTrue(chat.running)
        assertFalse(exists("agent:icons:sheet"))
        assertEquals(1, license.requestCount)
        compose.runOnIdle { chat.stop() }
        await { chat.ready }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun previewUsesLocalArtworkAndNeverDisplaysTheExternalAddressOrGenericDiff() {
        val external = "https://example.invalid/synthetic-icon"
        compose.setContent {
            TestTheme {
                Column {
                    for ((i, old) in listOf("builtin:cate_icon_meal", external).withIndex()) {
                        val preview = CategoryIconPreview("Dining - Coffee", "Daily", old, "builtin:cate_icon_coffee")
                        ChangeRow(PlannedChange(i, ChangeType.UPDATE_CATEGORY_ICON, external, external,
                            false, ChangeImpact(0, 0, emptyList(), 0), preview), true, true) {}
                    }
                }
            }
        }
        compose.onNodeWithTag("agent:select:0").assertTextContains(app.getString(R.string.cate_label_meal))
            .assertTextContains(app.getString(R.string.cate_label_coffee))
        compose.onNodeWithTag("agent:select:1").assertTextContains(app.getString(R.string.agent_icon_existing))
        compose.onNodeWithTag("agent:icon:before:0", true).assertIsDisplayed()
        compose.onNodeWithTag("agent:icon:after:0", true).assertIsDisplayed()
        compose.onNodeWithText("synthetic-icon", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
    }
}
