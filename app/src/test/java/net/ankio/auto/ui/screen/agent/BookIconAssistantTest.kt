/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.screen.book.BookTags
import net.ankio.auto.ui.screen.book.BookViewModel
import net.ankio.auto.ui.screen.common.BackTopBarTags
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.agent.BookIconPreview
import org.ezbook.server.agent.ChangeImpact
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.model.BookNameModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BookIconAssistantTest : IconAssistantTestBase() {
    private fun book(name: String, icon: String = "") = drive {
        db.bookNameDao().insertOrReplace(BookNameModel().apply { this.name = name; this.icon = icon })
    }

    private fun open(draft: String = "") =
        openPage(R.id.bookPage, BookTags.AI_ICONS, BookViewModel::class.java, draft)

    private fun propose(vararg choices: Pair<Long, String>) {
        val items = choices.joinToString { (id, key) -> """{"type":"UPDATE_BOOK_ICON","id":$id,"iconKey":"$key"}""" }
        tool("propose_rule_changes", """{"summary":"补全账本图标","operations":[$items]}""")
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    fun newTaskSkipsExistingIconsAndKeepsSelectionThroughExpansion() {
        val previous = ChatSession(SessionInfo(title = "月度总结"), listOf(Exchange("上次的提问", "上次的分析")))
        drive { AgentSessions.access { save(previous) } }
        val family = book("家庭开支", "builtin:book_icon_family")
        val trip = book("周末旅行", "  ")
        val food = book("美食探店")
        val page = open("底栏的草稿")
        val assistant = chat
        assertEquals(previous.info.id, assistant.active.id)
        compose.onNodeWithTag(BookTags.icon(food)).assertIsDisplayed()
        tool("list_book_icons", "{}")
        tool("list_builtin_book_icons", "{}")
        propose(food to "food", trip to "travel")
        sendIcons(BookTags.AI_ICONS, AgentSkill.ASSIGN_BOOK_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:icons:sheet").assertIsDisplayed()
        compose.onNodeWithTag("agent:icons:title").assertIsDisplayed().assertTextEquals(app.getString(R.string.skill_assign_book_icons))
        assertEquals(IconDomain.BOOK, chat.turns.single().references.single().iconDomain)
        compose.onNodeWithTag("agent:select:1").assertIsOn().assertTextContains("美食探店")
            .assertTextContains(app.getString(R.string.agent_icon_unset))
            .assertTextContains(app.getString(R.string.book_label_food))
        val first = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        val prompt = AgentSkill.ASSIGN_BOOK_ICONS.shortPrompt(app)
        assertEquals(chat.turns.single().references.withQuestion(prompt), JsonParser.parseString(first).asJsonObject["messages"].asJsonArray.last()
            .asJsonObject["content"].asString)
        assertFalse("上次的提问" in first || "底栏的草稿" in first)
        val directory = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("美食探店" in directory && "周末旅行" in directory && "家庭开支" !in directory)
        val saved = drive { AgentSessions.access { list().map { read(it) } } }
        assertEquals(listOf(assistant.active.id, previous.info.id), saved.map { it.info.id })
        assertEquals(previous, saved.last())
        assertEquals(prompt, saved.first().messages.single().question)
        assertEquals(IconDomain.BOOK, saved.first().messages.single().references.single().iconDomain)
        compose.onNodeWithTag("agent:select:2").performScrollTo().performClick()
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.field("agent:input").performTextInput("换个旅行图标")
        val turn = assistant.turns.single()
        tap("agent:icons:expand")
        await { exists("agent:drawer") && !exists("agent:icons:sheet") }
        assertSame(assistant, chat)
        assertSame(turn, chat.turns.single())
        compose.field("agent:input").assertTextContains("换个旅行图标")
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 1))
            .performScrollTo().performClick()
        await { exists("agent:undo") }
        assertEquals("1/2 · 美食探店", drive { db.ruleChangeAuditDao().list().single().summary })
        tap(BackTopBarTags.BACK)
        await { page.books.single { it.id == food }.icon == "builtin:book_icon_food" }
        assertEquals("  ", page.books.single { it.id == trip }.icon)
        assertEquals("builtin:book_icon_family", page.books.single { it.id == family }.icon)
        tap(BackTopBarTags.BACK)
        compose.field("agent:input").assertTextContains("换个旅行图标")
        restoreDraft(previous.info, "底栏的草稿")
        assertEquals(3, license.requestCount)
    }

    @Test fun expandingAnUnsentDraftKeepsTheEditedQuestionAndRemovableReference() {
        book("旅行")
        open()
        tap(BookTags.AI_ICONS)
        await { exists("agent:ref:0") }
        val current = chat.active.id
        val ref = chat.references.single()
        compose.field("agent:input").performTextReplacement("换成暖色")
        tap("agent:icons:expand")
        await { exists("agent:drawer") && exists("agent:ref:0") }
        assertEquals(current, chat.active.id)
        assertSame(ref, chat.references.single())
        compose.field("agent:input").assertTextContains("换成暖色")
        tap("agent:ref:remove:0")
        assertTrue(chat.references.isEmpty())
        tap(BackTopBarTags.BACK)
        tap(BookTags.AI_ICONS)
        await { exists("agent:icons:sheet") && exists("agent:ref:0") }
        assertNotEquals(current, chat.active.id)
        assertEquals(0, license.requestCount)
    }

    @Test fun followUpInSheetThenCloseRefreshesAndNoMissingIconsDoesNotSend() {
        val trip = book("周末旅行")
        val page = open()
        propose(trip to "travel")
        sendIcons(BookTags.AI_ICONS, AgentSkill.ASSIGN_BOOK_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:apply").performScrollTo().performClick()
        await { exists("agent:undo") && chat.ready }
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"已全部匹配"}}]}"""))
        compose.field("agent:input").performTextInput("还缺图标吗")
        tap("agent:send")
        await { chat.turns.last().text == "已全部匹配" && chat.canManageSessions }
        tap("agent:icons:close")
        await { page.books.single().icon == "builtin:book_icon_travel" }
        tap(BookTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.book_ai_icons_empty) }
        assertFalse(exists("agent:icons:sheet"))
        assertEquals(2, license.requestCount)
        assertEquals(1, drive { AgentSessions.access { list().size } })
    }

    @Test fun busyAssistantCannotBeInterruptedByReopeningBookIcons() {
        book("餐饮")
        open()
        val frame = """data: {"choices":[{"delta":{"content":"查询中"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        sendIcons(BookTags.AI_ICONS, AgentSkill.ASSIGN_BOOK_ICONS)
        await { chat.turns.singleOrNull()?.text == "查询中" && exists("agent:stop") }
        val turn = chat.turns.single()
        tap("agent:icons:expand")
        await { exists("agent:drawer") && exists("agent:stop") }
        tap(BackTopBarTags.BACK)
        tap(BookTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.category_ai_icons_busy) }
        assertTrue(chat.running)
        assertSame(turn, chat.turns.single())
        assertFalse(exists("agent:icons:sheet"))
        assertEquals(1, license.requestCount)
        compose.runOnIdle { chat.stop() }
        await { chat.ready }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun comparisonUsesBookArtworkAndHidesOriginalImageData() {
        val raw = "data:image/png;base64,U1lOVEhFVElD"
        compose.setContent {
            TestTheme {
                Column {
                    listOf("builtin:book_icon_daily", "external").forEachIndexed { index, before ->
                        val preview = BookIconPreview("Dining", before, "builtin:book_icon_food")
                        ChangeRow(PlannedChange(index, ChangeType.UPDATE_BOOK_ICON, raw, raw,
                            false, ChangeImpact(0, 0, emptyList(), 0), bookIcon = preview), true, true) {}
                    }
                }
            }
        }
        compose.onNodeWithTag("agent:select:0").assertTextContains(app.getString(R.string.book_label_daily))
            .assertTextContains(app.getString(R.string.book_label_food))
        compose.onNodeWithTag("agent:select:1").assertTextContains(app.getString(R.string.agent_icon_existing))
        compose.onNodeWithTag("agent:icon:before:0", true).assertIsDisplayed()
        compose.onNodeWithTag("agent:icon:after:0", true).assertIsDisplayed()
        compose.onNodeWithText("base64", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
    }
}
