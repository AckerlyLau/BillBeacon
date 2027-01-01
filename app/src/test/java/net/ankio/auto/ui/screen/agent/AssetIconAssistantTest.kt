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
import net.ankio.auto.ui.screen.asset.AssetTags
import net.ankio.auto.ui.screen.asset.AssetViewModel
import net.ankio.auto.ui.screen.common.BackTopBarTags
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.agent.AssetIconPreview
import org.ezbook.server.agent.ChangeImpact
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.model.AssetsModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AssetIconAssistantTest : IconAssistantTestBase() {
    private fun account(name: String, type: AssetsType, icon: String = "") = drive {
        db.assetsDao().insert(AssetsModel().apply {
            this.name = name
            this.type = type
            this.icon = icon
            extras = "synthetic-private-extra"
        })
    }

    private fun open(draft: String = "") =
        openPage(R.id.assetPage, AssetTags.AI_ICONS, AssetViewModel::class.java, draft)

    private fun propose(vararg choices: Pair<Long, String>) {
        val items = choices.joinToString { (id, key) -> """{"type":"UPDATE_ASSET_ICON","id":$id,"iconKey":"$key"}""" }
        tool("propose_rule_changes", """{"summary":"补齐资产图标","operations":[$items]}""")
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    fun filteredPageMatchesAllMissingAccountsAndAppliesOnlySelectionAfterExpansion() {
        val previous = ChatSession(SessionInfo(title = "消费分析"), listOf(Exchange("此前的提问", "此前的回复")))
        drive { AgentSessions.access { save(previous) } }
        val salary = account("工资账户", AssetsType.NORMAL, "builtin:asset_icon_salary")
        val credit = account("通勤信用卡", AssetsType.CREDIT)
        val loan = account("周转借出", AssetsType.BORROWER, "  ")
        val page = open("底栏草稿")
        val assistant = chat
        assertEquals(previous.info.id, assistant.active.id)
        tap(AssetTags.filter(AssetsType.NORMAL))
        await { page.items.singleOrNull()?.id == salary }
        tool("list_asset_icons", "{}")
        tool("list_builtin_asset_icons", "{}")
        propose(credit to "credit_card", loan to "receivable")
        sendIcons(AssetTags.AI_ICONS, AgentSkill.ASSIGN_ASSET_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:icons:sheet").assertIsDisplayed()
        compose.onNodeWithTag("agent:icons:title").assertIsDisplayed().assertTextEquals(app.getString(R.string.skill_assign_asset_icons))
        compose.onNodeWithTag("agent:select:1").assertIsOn().assertTextContains("通勤信用卡")
            .assertTextContains(app.getString(R.string.agent_icon_unset))
            .assertTextContains(app.getString(R.string.asset_label_credit_card))
        val prompt = AgentSkill.ASSIGN_ASSET_ICONS.shortPrompt(app)
        val first = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertEquals(chat.turns.single().references.withQuestion(prompt), JsonParser.parseString(first).asJsonObject["messages"].asJsonArray.last()
            .asJsonObject["content"].asString)
        assertFalse("此前的提问" in first || "底栏草稿" in first)
        val directory = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue("通勤信用卡" in directory && "周转借出" in directory)
        assertFalse("工资账户" in directory || "synthetic-private-extra" in directory)
        await { assistant.canManageSessions }
        val saved = drive { AgentSessions.access { list().map { read(it) } } }
        assertEquals(listOf(assistant.active.id, previous.info.id), saved.map { it.info.id })
        assertEquals(previous, saved.last())
        assertEquals(prompt, saved.first().messages.single().question)
        assertEquals(IconDomain.ASSET, saved.first().messages.single().references.single().iconDomain)

        compose.onNodeWithTag("agent:select:2").performScrollTo().performClick()
        val turn = chat.turns.single()
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        assertEquals("", drive { db.assetsDao().getById(credit)?.icon })
        compose.field("agent:input").performTextInput("借出账户还能换什么图标")
        tap("agent:icons:expand")
        await { exists("agent:drawer") && !exists("agent:icons:sheet") }
        assertSame(assistant, chat)
        assertSame(turn, chat.turns.single())
        compose.field("agent:input").assertTextContains("借出账户还能换什么图标")
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 1))
            .performScrollTo().performClick()
        await { exists("agent:undo") && chat.ready }
        assertEquals("1/2 · 通勤信用卡", drive { db.ruleChangeAuditDao().list().single().summary })
        tap(BackTopBarTags.BACK)
        await { exists(AssetTags.AI_ICONS) }
        assertEquals(AssetsType.NORMAL, page.type)
        assertEquals("builtin:asset_icon_salary", page.items.single().icon)
        tap(AssetTags.filter(null))
        await { page.items.firstOrNull { it.id == credit }?.icon == "builtin:asset_icon_credit_card" }
        assertEquals("  ", page.items.single { it.id == loan }.icon)
        tap(BackTopBarTags.BACK)
        compose.field("agent:input").assertTextContains("借出账户还能换什么图标")
        restoreDraft(previous.info, "底栏草稿")
        assertEquals(3, license.requestCount)
    }

    @Test fun emptyAndFullyConfiguredPagesSkipRequestsAndClosingRefreshesAfterFollowUp() {
        val page = open()
        tap(AssetTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.asset_ai_icons_empty) }
        assertEquals(0, license.requestCount)
        val cash = account("日常现金", AssetsType.NORMAL)
        compose.runOnIdle { page.reload() }
        await { exists(AssetTags.row(cash)) }
        propose(cash to "cash")
        sendIcons(AssetTags.AI_ICONS, AgentSkill.ASSIGN_ASSET_ICONS)
        awaitPlan()
        compose.onNodeWithTag("agent:apply").performScrollTo().performClick()
        await { exists("agent:undo") && chat.ready }
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"都已配好"}}]}"""))
        compose.field("agent:input").performTextInput("还有遗漏吗")
        tap("agent:send")
        await { chat.turns.last().text == "都已配好" && chat.canManageSessions }
        tap("agent:icons:close")
        await { page.items.single().icon == "builtin:asset_icon_cash" }
        tap(AssetTags.AI_ICONS)
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.asset_ai_icons_complete) }
        assertFalse(exists("agent:icons:sheet"))
        assertEquals(2, license.requestCount)
        assertEquals(2, drive { AgentSessions.access { read(list().single()).messages.size } })
    }

    @Test fun closingWhileStreamingDoesNotCancelOrStartAnotherTask() {
        account("现金", AssetsType.NORMAL)
        open()
        val frame = """data: {"choices":[{"delta":{"content":"正在匹配"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        sendIcons(AssetTags.AI_ICONS, AgentSkill.ASSIGN_ASSET_ICONS)
        await { chat.turns.singleOrNull()?.text == "正在匹配" && exists("agent:stop") }
        val turn = chat.turns.single()
        tap("agent:icons:close")
        tap(AssetTags.AI_ICONS)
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
    fun previewUsesOnlyAssetArtworkAndNeverExposesTheRawImage() {
        val raw = "data:image/png;base64,U1lOVEhFVElD"
        compose.setContent {
            TestTheme {
                Column {
                    listOf("builtin:asset_icon_wallet", "external").forEachIndexed { index, before ->
                        val preview = AssetIconPreview("Daily cash", before, "builtin:asset_icon_cash")
                        ChangeRow(PlannedChange(index, ChangeType.UPDATE_ASSET_ICON, raw, raw,
                            false, ChangeImpact(0, 0, emptyList(), 0), assetIcon = preview), true, true) {}
                    }
                }
            }
        }
        compose.onNodeWithTag("agent:select:0").assertTextContains(app.getString(R.string.asset_label_wallet))
            .assertTextContains(app.getString(R.string.asset_label_cash))
        compose.onNodeWithTag("agent:select:1").assertTextContains(app.getString(R.string.agent_icon_existing))
        compose.onNodeWithTag("agent:icon:before:0", true).assertIsDisplayed()
        compose.onNodeWithTag("agent:icon:after:0", true).assertIsDisplayed()
        compose.onNodeWithText("base64", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
    }
}
