/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import com.google.gson.Gson
import net.ankio.auto.R
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.AiAssistantChatPage
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.db.model.AssetsModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "zh-rCN-w320dp-h640dp")
class AgentProgressTest : IconAssistantTestBase() {
    private fun open() {
        val page = AiAssistantChatPage(asTab = true)
        compose.setContent { page.Render(null) }
        await { exists("agent:input") && chat.model == "demo-model" }
    }

    private fun send(question: String) {
        compose.field("agent:input").performTextInput(question)
        tap("agent:send")
    }

    private fun assertStage(message: Int) {
        val text = app.getString(message)
        await { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasTestTag("agent:progress") and hasAnyAncestor(hasTestTag("agent:list"))).assertIsDisplayed()
        val spinner = compose.onNodeWithTag("agent:progress:spinner").assertIsDisplayed()
            .assertRangeInfoEquals(ProgressBarRangeInfo.Indeterminate).getUnclippedBoundsInRoot()
        val label = compose.onNodeWithText(text).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(spinner.right <= label.left)
    }

    private fun stop() {
        tap("agent:stop")
        await { chat.canManageSessions && !exists("agent:progress") }
    }

    private fun assertTool(id: Int, title: Int, status: Int) {
        val tag = "agent:trace:tool:$id"
        compose.onNodeWithTag(tag)
            .assert(hasAnyDescendant(hasText(app.getString(title))))
            .assert(hasAnyDescendant(hasText(app.getString(status))))
    }

    @Test fun oneInListSpinnerFollowsThinkingLookupAndStreamUntilStopped() {
        val lookup = CountDownLatch(1)
        val stream = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (license.requestCount == 1) {
                    check(lookup.await(15, TimeUnit.SECONDS))
                    val call = """{"id":"t","type":"function","function":{"name":"search_buffer_pending","arguments":"{}"}}"""
                    return MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[$call]}}]}""")
                }
                check(stream.await(15, TimeUnit.SECONDS))
                val frame = """data: {"choices":[{"delta":{"content":"目前没有待办。"}}]}""" + "\n\n"
                return MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576)
            }
        }
        open()
        try {
            val skill = AgentSkill.TRIAGE_BUFFER_PENDING
            val prompt = skill.prompt(app)
            skill.tools.forEach { assertTrue(it in prompt) }
            send(prompt)
            assertStage(R.string.agent_progress_thinking)
            compose.onNodeWithTag("agent:thinking").assertDoesNotExist()
            lookup.countDown()
            await { license.requestCount == 2 && exists("agent:trace:tool:1") }
            assertTool(1, R.string.agent_trace_buffer_pending, R.string.agent_trace_done)
            compose.onNodeWithText(app.getString(R.string.agent_search_buffer)).assertDoesNotExist()
            assertStage(R.string.agent_progress_thinking)
            stream.countDown()
            assertStage(R.string.agent_progress_replying)
            compose.onNodeWithText("目前没有待办。").assertIsDisplayed()
            compose.onNodeWithTag("agent:trace:tool:1").assertIsDisplayed()
            stop()
            compose.onNodeWithTag("agent:trace:tool:1").assertDoesNotExist()
            tap("agent:thinking")
            assertTool(1, R.string.agent_trace_buffer_pending, R.string.agent_trace_done)
            compose.onNodeWithTag("agent:progress:spinner").assertDoesNotExist()
            assertEquals(2, license.requestCount)
        } finally {
            lookup.countDown()
            stream.countDown()
        }
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h640dp-night")
    fun quickSheetUsesTheSameProgressInsideTheConversation() {
        tool("list_asset_icons", "{}")
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val assistant = chat
        compose.setContent { TestTheme { IconAssistant(assistant, AgentSkill.ASSIGN_ASSET_ICONS, {}, {}) } }
        send(AgentSkill.ASSIGN_ASSET_ICONS.prompt(app))
        await { license.requestCount == 2 && exists("agent:trace:tool:1") }
        assertTool(1, R.string.agent_trace_asset_icons, R.string.agent_trace_done)
        assertStage(R.string.agent_progress_thinking)
        compose.onNodeWithText(app.getString(AgentSkill.ASSIGN_ASSET_ICONS.summary)).assertIsDisplayed()
        compose.onNode(hasTestTag("agent:progress") and hasAnyAncestor(hasTestTag("agent:icons:sheet")))
            .assertIsDisplayed()
        stop()
        compose.onNodeWithTag("agent:trace:tool:1").assertDoesNotExist()
    }

    @Test fun restoredIconQuestionsKeepTheirShortDescriptionAndBookScope() {
        val assets = AgentSkill.ASSIGN_ASSET_ICONS
        val categories = AgentSkill.ASSIGN_CATEGORY_ICONS
        val scope = "只处理日常账本。"
        val exchanges = listOf(Exchange(assets.prompt(app), "检查完毕。"),
            Exchange("$scope\n${categories.prompt(app)}", "已生成预览。"))
        drive { AgentSessions.access { save(ChatSession(SessionInfo(title = "图标"), exchanges)) } }
        open()
        await { chat.turns.size == exchanges.size && chat.ready }
        compose.onNodeWithText("$scope\n${app.getString(categories.summary)}").assertExists()
        compose.onNodeWithTag("agent:list").performScrollToNode(hasText(app.getString(assets.summary)))
        compose.onNodeWithText(app.getString(assets.summary)).assertIsDisplayed()
        assertFalse(exists("agent:thinking"))
        assertEquals(0, license.requestCount)
    }

    @Test fun longTraceFollowsLiveToolAndRetryStartsFreshAfterInterruption() {
        PrefManager.agentThinkingEnabled = true
        val first = "先按月份查找。"
        val next = "换个条件检查账单。".repeat(64)
        fun lookup(thought: String, args: String) {
            val call = """{"id":"t","type":"function","function":{"name":"query_yimu_bills","arguments":${Gson().toJson(args)}}}"""
            license.enqueue(MockResponse().setBody(
                """{"choices":[{"message":{"reasoning_content":"$thought","tool_calls":[$call]}}]}"""))
        }
        MockWebServer().use { mcp ->
            mcp.start(InetAddress.getByName("127.0.0.1"), 0)
            val ledger = LedgerTestServer(mcp)
            mcp.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = ledger.dispatch(request)
                    return if (ledger.tools.lastOrNull() == "query_bills") {
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    } else response
                }
            }
            lookup(first, """{"month":"本月"}""")
            lookup(next, """{"keyword":"内部筛选条件"}""")
            open()
            send("查一下这个月的账单")
            await { "query_bills" in ledger.tools }
            // 不主动滚动，也不依赖正文增量，超出一屏的思考后应直接看到正在执行的步骤。
            assertStage(R.string.agent_bills)
            compose.onNodeWithTag("agent:trace:tool:2").assertIsDisplayed()
                .assert(hasAnyDescendant(hasTestTag("agent:progress:spinner")))
            assertTool(1, R.string.agent_trace_bills, R.string.agent_trace_failed)
            compose.onNodeWithText(next).assertExists()
            compose.onNodeWithText("query_yimu_bills", substring = true).assertDoesNotExist()
            compose.onNodeWithText("内部筛选条件", substring = true).assertDoesNotExist()
            stop()
            compose.onNodeWithText(first).assertDoesNotExist()
            tap("agent:thinking")
            assertTool(2, R.string.agent_trace_bills, R.string.agent_trace_interrupted)
            compose.onNodeWithText(app.getString(R.string.agent_bills)).assertDoesNotExist()
            compose.onNodeWithTag("agent:progress:spinner").assertDoesNotExist()
            tap("agent:thinking")
            tool("list_catalog", "{}")
            license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            tap("agent:retry")
            await { license.requestCount == 4 && exists("agent:trace:tool:1") }
            assertStage(R.string.agent_progress_thinking)
            assertTool(1, R.string.agent_trace_catalog, R.string.agent_trace_done)
            compose.onNodeWithTag("agent:trace:tool:2").assertDoesNotExist()
            compose.onNodeWithText(next).assertDoesNotExist()
            stop()
        }
    }

    @Test fun compactingUsesTheProgressRowAndCancellationPreservesTheTurns() {
        val exchanges = List(5) { Exchange("问题 $it", "回复 $it") }
        drive { AgentSessions.access { save(ChatSession(SessionInfo(title = "账单"), exchanges)) } }
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        open()
        tap("agent:compact")
        assertStage(R.string.agent_compacting)
        stop()
        assertEquals(exchanges.size, chat.turns.size)
        assertEquals(0, chat.compactedCount)
    }

    @Test fun confirmedWriteShowsSavingInsteadOfThinkingAndRemovesSpinnerOnReceipt() {
        drive { db.assetsDao().insert(AssetsModel().apply { name = "现金" }) }
        MockWebServer().use { mcp ->
            mcp.start(InetAddress.getByName("127.0.0.1"), 0)
            val ledger = LedgerTestServer(mcp)
            ledger.reply = """{"success":true,"bill_id":72,"write_log_id":901}"""
            val save = CountDownLatch(1)
            mcp.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = ledger.dispatch(request)
                    if (ledger.tools.lastOrNull() == "add_bill") check(save.await(15, TimeUnit.SECONDS))
                    return response
                }
            }
            open()
            tool("propose_ledger_writes", """{"summary":"记早餐","operations":[
                {"action":"add_bill","type":"expense","amount":12,"category":"餐饮","account":"现金"}]}""")
            send("请记早餐 12 元")
            await { chat.ready && exists("agent:write:execute") }
            assertTrue(ledger.tools.isEmpty())
            try {
                compose.onNodeWithTag("agent:write:execute").performScrollTo().performClick()
                await { "add_bill" in ledger.tools }
                assertStage(R.string.agent_progress_saving)
                compose.onNodeWithText(app.getString(R.string.agent_progress_thinking)).assertDoesNotExist()
            } finally {
                save.countDown()
            }
            await { exists("agent:write:undo:0") && !exists("agent:progress") }
            assertEquals(listOf("add_bill"), ledger.tools)
        }
    }
}
