package net.ankio.auto.ui.screen.agent

import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.page.AiAssistantChatPage
import net.ankio.auto.ai.AgentSettings
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.screen.rule.CLOUD_RULES
import net.ankio.auto.ui.screen.rule.LOCAL_RULES
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.agent.ChangeImpact
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.agent.RecognitionPreview
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AgentChatPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private var destination = 0
    private var backCount = 0
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest }
        override fun back() { backCount++ }
    }

    @Before fun prepare() {
        ToastUtils.init(app)
        PrefManager.bookApp = "com.wangc.bill"
        PrefManager.saveAiProfile(chatProfile(), "test-agent-\"credential\\escape==")
        runBlocking { db.assetsDao().insert(AssetsModel().apply { name = "现金" }) }
    }

    private fun chatProfile(url: String = license.url("/v1").toString()) =
        AiModelProfile("chat", "Chat", AiProtocol.OPENAI_CHAT, url, "custom-m")

    private fun addBase(path: String, model: String, key: String = "") {
        PrefManager.saveAiProfile(AiModelProfile("base", "Base", AiProtocol.OPENAI_CHAT,
            license.url(path).toString(), model), key)
    }

    private fun open(tab: MappingTab? = null, args: Bundle? = tab?.let { AiAssistantChatPage.args(it) }): AiAssistantChatPage {
        val page = AiAssistantChatPage()
        page.arguments = args
        compose.setContent { page.Render(nav) }
        waitUntil { compose.onAllNodesWithText("custom-m", substring = true).fetchSemanticsNodes().isNotEmpty() }
        return page
    }

    private fun waitUntil(test: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun click(tag: String) {
        waitUntil { exists(tag) }
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun answer(reply: String, promptTokens: Int = 0): MockResponse {
        val usage = if (promptTokens == 0) "" else ""","usage":{"prompt_tokens":$promptTokens}"""
        return MockResponse().setBody("""{"choices":[{"message":{"content":${Gson().toJson(reply)}}}]$usage}""")
    }

    /** 只检查回环模型收到的对话，排除系统提示。 */
    private fun sentMessages(): List<String> {
        val body = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        val messages = JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages")
        return messages.drop(1).map { it.asJsonObject["content"].asString }
    }

    private fun List<String>.withoutSummary() = mapIndexed { index, message ->
        if (index == 0) message.substringAfter("\n\n用户提问：\n") else message
    }

    private fun ask(question: String, reply: String, promptTokens: Int = 0) {
        license.enqueue(answer(reply, promptTokens))
        compose.field("agent:input").performTextInput(question)
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && compose.onAllNodesWithText(reply).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun showSummary(turns: Int) {
        compose.onNodeWithTag("agent:list").performScrollToNode(hasTestTag("agent:summary"))
        compose.onNodeWithTag("agent:summary").assertIsDisplayed()
            .assertTextContains(app.getString(R.string.agent_compacted_turns, turns))
    }

    private fun proposalResponse(): MockResponse {
        val args = """{"summary":"映射测试","operations":[
            {"type":"UPSERT_ASSET_MAP","name":"银联","mapName":"现金"},
            {"type":"UPSERT_ASSET_MAP","name":"离线卡","mapName":"现金"}]}"""
        val call = """{"id":"t1","type":"function","function":{"name":"propose_rule_changes","arguments":${Gson().toJson(args)}}}"""
        return MockResponse().setBody("""{"choices":[{"message":{"reasoning_content":"仅测试推理块","tool_calls":[$call]}}]}""")
    }

    private fun sendProposal(enqueue: Boolean = true) {
        if (enqueue) license.enqueue(proposalResponse())
        compose.field("agent:input").performTextInput("帮我调一下")
        compose.onNodeWithTag("agent:send").performClick()
        // 计划卡先于会话持久化完成出现。等应用按钮可交互，避免在禁用时点选或提交。
        waitUntil {
            compose.onAllNodes(hasTestTag("agent:apply") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 2))
    }

    private fun tool(name: String, args: String = if (name == "query_yimu_stats") """{"metric":"compare_periods"}""" else "{}") {
        val call = """{"id":"t1","type":"function","function":{"name":"$name","arguments":${Gson().toJson(args)}}}"""
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[$call]}}]}"""))
    }

    private fun example(skill: AgentSkill) {
        click("agent:quick:${skill.id}")
        compose.field("agent:input").assertTextContains(skill.prompt(app))
    }

    @Test fun bothFinanceExamplesPopulateTheDraftAndUseTheSameChat() {
        open()
        for ((name, skill) in listOf("query_yimu_stats" to AgentSkill.COMPARE_MONTHLY_SPENDING,
            "reconcile_ledger" to AgentSkill.RECONCILE_AND_AUDIT)) {
            val before = license.requestCount
            example(skill)
            assertEquals(before, license.requestCount)
            tool(name)
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"本地缓存"}}]}"""))
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil {
                compose.onAllNodesWithText("本地缓存").fetchSemanticsNodes().isNotEmpty() && exists("agent:send")
            }
            compose.onNodeWithText("本地缓存").assertExists()
            assertTrue(skill.prompt(app) in sentMessages())
            assertTrue(requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8().contains("local_cache"))
            clearCurrentConversation()
        }
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    @Test fun groupedShortcutsAndLibraryUseTheSameEditablePromptWithoutSending() {
        open()
        val expected = listOf("write_local_rule", "block_false_capture", "tune_remark_template",
            "consolidate_category_rules", "fix_unmapped_assets", "migrate_cleanup_category", "assign_category_icons",
            "assign_book_icons", "assign_asset_icons", "triage_buffer_pending", "compare_monthly_spending", "reconcile_and_audit")
        assertEquals(expected, AgentSkill.entries.map { it.id })
        for (group in SkillGroup.entries) {
            compose.onNodeWithText(app.getString(group.title)).assertExists()
            assertEquals(2, AgentSkill.featured.count { it.group == group })
        }
        val quick = AgentSkill.BLOCK_FALSE_CAPTURE
        example(quick)
        click("agent:all-skills")
        val list = compose.onNodeWithTag("agent:skill-list")
        for (skill in AgentSkill.entries) {
            list.performScrollToNode(hasTestTag("agent:skill:${skill.id}"))
            compose.onNodeWithTag("agent:skill:${skill.id}").assertTextContains(app.getString(skill.title))
                .assertTextContains(app.getString(skill.summary))
            assertTrue(skill.tools.isNotEmpty() && skill.tools.all { it in skill.prompt(app) })
        }
        list.performScrollToNode(hasTestTag("agent:skill:${quick.id}"))
        click("agent:skill:${quick.id}")
        compose.onNodeWithText(quick.prompt(app)).assertExists()
        for (tool in quick.tools) compose.onNodeWithText(tool).assertExists()
        click("agent:use:${quick.id}")
        compose.field("agent:input").assertTextContains(quick.prompt(app)).performTextReplacement("编辑技能指令")
        compose.onNodeWithTag("agent:send").assertIsEnabled()
        fun editIconPrompt(skill: AgentSkill, lookup: String, query: String, instruction: String) {
            assertEquals(SkillGroup.MAPPING, skill.group)
            assertEquals(listOf(lookup, query, "propose_rule_changes"), skill.tools)
            click("agent:all-skills")
            compose.onNodeWithTag("agent:skill-list").performScrollToNode(hasTestTag("agent:skill:${skill.id}"))
            click("agent:skill:${skill.id}")
            click("agent:use:${skill.id}")
            compose.field("agent:input").assertTextContains(skill.prompt(app)).performTextReplacement(instruction)
            compose.onNodeWithTag("agent:send").assertIsEnabled()
        }
        editIconPrompt(AgentSkill.ASSIGN_CATEGORY_ICONS, "list_builtin_icons", "list_category_icons", "只匹配交通分类")
        editIconPrompt(AgentSkill.ASSIGN_BOOK_ICONS, "list_builtin_book_icons", "list_book_icons", "只匹配出游账本")
        editIconPrompt(AgentSkill.ASSIGN_ASSET_ICONS, "list_builtin_asset_icons", "list_asset_icons", "只匹配信用账户")
        assertEquals(0, license.requestCount)
    }

    @Test fun drawerSkillsCanBeCancelledOrUsedInAnExistingConversation() {
        val page = open()
        ask("已有提问", "已有答复")
        sentMessages()
        val sessions = drive { AgentSessions.access { list() } }
        compose.field("agent:input").performTextInput("保留草稿")
        tap("agent:drawer")
        waitUntil { enabled("agent:skills") }
        tap("agent:skills")
        compose.onNodeWithTag("agent:skill-list").assertIsDisplayed()
        compose.runOnIdle { page.requireActivity().onBackPressedDispatcher.onBackPressed() }
        awaitDrawerClosed()
        compose.field("agent:input").assertTextContains("保留草稿")
        tap("agent:drawer")
        tap("agent:skills")
        val skill = AgentSkill.WRITE_LOCAL_RULE
        click("agent:skill:${skill.id}")
        click("agent:use:${skill.id}")
        awaitDrawerClosed()
        compose.field("agent:input").assertTextContains(skill.prompt(app))
        compose.onNodeWithText("已有答复").assertExists()
        assertEquals(sessions, drive { AgentSessions.access { list() } })
        assertEquals(1, license.requestCount)
    }

    @Test fun eachLedgerLookupShowsProgressAndStopsWithoutAFollowUpRequest() {
        open()
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpUrl = license.url("/mcp").toString()
        for ((name, status) in listOf("query_yimu_stats" to R.string.agent_stats,
            "query_yimu_bills" to R.string.agent_bills, "reconcile_ledger" to R.string.agent_reconcile)) {
            PrefManager.yimuMcpToken = "mock-$name"
            tool(name)
            license.enqueue(MockResponse().setBody("""{"id":1,"jsonrpc":"2.0","result":{}}"""))
            license.enqueue(MockResponse().setResponseCode(202))
            // 持续发送未完成的正文，避免把 MCP 读超时错认成主动取消。
            license.enqueue(MockResponse().setBody(" ".repeat(256 * 1024)).throttleBody(8192, 500, TimeUnit.MILLISECONDS))
            val before = license.requestCount
            compose.field("agent:input").performTextInput("巡检")
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil {
                license.requestCount == before + 4 &&
                    compose.onAllNodesWithText(app.getString(status)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(app.getString(status)).assertExists()
            compose.onNodeWithTag("agent:stop").performClick()
            waitUntil { exists("agent:send") }
            compose.onNodeWithText(app.getString(status)).assertDoesNotExist()
            val saved = drive { AgentSessions.access { read(list().single()).messages.last() } }
            assertEquals(listOf(TraceStep.Tool(1, TraceTool.fromFunction(name), ToolStatus.INTERRUPTED)), saved.trace)
            assertEquals(before + 4, license.requestCount)
        }
        sendProposal()
    }

    @Test fun captureToolsShowTheirOwnProgressAndStopWithoutChangingSettings() {
        open()
        val original = PrefManager.noteFormat
        for ((name, status) in listOf("search_raw_data" to R.string.agent_trace_raw_data,
            "search_recognition_rules" to R.string.agent_trace_recognition_rules,
            "get_capture_config" to R.string.agent_trace_capture_config,
            "search_buffer_pending" to R.string.agent_trace_buffer_pending)) {
            val before = license.requestCount
            tool(name)
            // 让本地只读工具完成，在模型开始续答前检查实际显示的工具状态。
            license.enqueue(MockResponse().setBody(" ".repeat(256 * 1024)).throttleBody(8192, 500, TimeUnit.MILLISECONDS))
            compose.field("agent:input").performTextInput("检查采集")
            tap("agent:send")
            waitUntil { license.requestCount == before + 2 && exists("agent:trace:tool:1") }
            compose.onNodeWithText(app.getString(status)).assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.agent_trace_done)).assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.agent_progress_thinking)).assertIsDisplayed()
            tap("agent:stop")
            waitUntil { exists("agent:send") }
            compose.onNodeWithText(app.getString(status)).assertDoesNotExist()
        }
        assertEquals(original, PrefManager.noteFormat)
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
    }

    @Test fun stopAfterFirstFinancialSseChunkAllowsNewMessage() {
        seedSessions(2)
        open()
        example(AgentSkill.COMPARE_MONTHLY_SPENDING)
        tool("query_yimu_stats")
        val frame = """data: {"choices":[{"delta":{"content":"对比结果"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            // 只发首帧并保持连接，剩余字节永远不会到达。
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { compose.onAllNodesWithText("对比结果").fetchSemanticsNodes().isNotEmpty() }
        assertDrawerLocked()
        compose.onNodeWithText("对比结果").assertExists()
        compose.onNodeWithTag("agent:stop").performClick()
        waitUntil { exists("agent:send") }
        sendProposal()
        sentMessages()
        sentMessages()
        // 保留停止时已显示的正文，但不把半段 SSE 当成完整问答重发。
        assertEquals(listOf("帮我调一下"), sentMessages())
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun repeatedManualCompactionIncludesProposalsAndKeepsTheOriginalBubbles() {
        open()
        val initial = app.getString(R.string.agent_context_usage_estimated, "0% · 128K")
        compose.onNodeWithTag("agent:usage").assertContentDescriptionEquals(initial)
        val compact = compose.onNodeWithTag("agent:compact")
        compact.assertIsDisplayed().assertIsNotEnabled()
        sendProposal()
        waitUntil { exists("agent:send") }
        sentMessages()
        compact.assertIsNotEnabled()
        ask("第二问", "第二答", 30720)
        assertEquals(listOf("帮我调一下", "映射测试", "第二问"), sentMessages())
        compose.onNodeWithTag("agent:usage").assertTextEquals("24% · 128K")
        license.enqueue(answer("旧意图"))
        compact.assertIsEnabled().performTouchInput { click() }
        waitUntil { license.requestCount == 3 && exists("agent:send") }
        compose.onNodeWithTag("agent:summary").assertIsDisplayed()
        val first = sentMessages().single()
        assertTrue("映射测试" in first && "第二问" !in first)
        showSummary(1)
        compact.assertIsNotEnabled()
        compose.onNodeWithTag("agent:usage").assertTextContains("≈", substring = true)
        compose.onNodeWithText("旧意图").assertDoesNotExist()
        compose.onNodeWithTag("agent:summary").performClick()
        compose.onNodeWithText("旧意图").assertIsDisplayed()
        compose.onNodeWithTag("agent:summary").performClick()
        compose.onNodeWithText("旧意图").assertDoesNotExist()
        compose.onNodeWithTag("agent:list").performScrollToNode(hasTestTag("agent:apply"))
        compose.onNodeWithTag("agent:apply").assertIsEnabled()

        ask("第三问", "第三答")
        val third = sentMessages()
        assertTrue(third.first().contains("旧意图"))
        assertEquals(listOf("第二问", "第二答", "第三问"), third.withoutSummary())
        license.enqueue(answer("融合意图"))
        compact.assertIsEnabled().performClick()
        waitUntil { license.requestCount == 5 && exists("agent:send") }
        val second = sentMessages().single()
        assertTrue("旧意图" in second && "第二答" in second && "第三问" !in second)
        showSummary(2)
        ask("第四问", "第四答", 96000)
        val fourth = sentMessages()
        assertTrue(fourth.first().contains("融合意图"))
        assertEquals(listOf("第三问", "第三答", "第四问"), fourth.withoutSummary())

        clearCurrentConversation()
        compose.onNodeWithTag("agent:summary").assertDoesNotExist()
        compose.onNodeWithTag("agent:usage").assertContentDescriptionEquals(initial)
        compact.assertIsNotEnabled()
        ask("全新提问", "全新答复")
        assertEquals(listOf("全新提问"), sentMessages())
        compose.onNodeWithTag("agent:usage").assertTextContains("≈", substring = true)
        compose.onNodeWithTag("agent:usage").assert(!hasText("75%", substring = true))
    }

    @Test fun automaticCompactionLeavesTwoRecentPairsAndNoDuplicateHistory() {
        open()
        for (i in 1..3) {
            ask("问题$i", "答复$i", if (i == 3) 110000 else 2200)
            sentMessages()
        }
        license.enqueue(answer("早期讨论"))
        ask("问题4", "答复4", 1800)
        compose.onNodeWithText("答复4").assertIsDisplayed()
        val summary = sentMessages().single()
        assertTrue("问题1" in summary && "问题2" !in summary && "问题4" !in summary)
        val fourth = sentMessages()
        assertTrue("早期讨论" in fourth.first())
        assertEquals(listOf("问题2", "答复2", "问题3", "答复3", "问题4"), fourth.withoutSummary())
        showSummary(1)
        ask("问题5", "答复5")
        assertEquals(fourth + listOf("答复4", "问题5"), sentMessages())
    }

    @Test fun stoppingAndClearingPendingCompactionsDoNotRefillHistory() {
        open()
        ask("账本甲", "甲答")
        ask("账本乙", "乙答")
        sentMessages()
        sentMessages()
        listOf("agent:stop", "agent:clear").forEachIndexed { i, action ->
            license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            compose.onNodeWithTag("agent:compact").assertIsDisplayed().performClick()
            waitUntil { license.requestCount == 3 + i && exists("agent:stop") }
            compose.onNodeWithText(app.getString(R.string.agent_compacting)).assertIsDisplayed()
            compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
            tap("agent:drawer")
            compose.onNodeWithTag("agent:history").assertIsNotEnabled().performTouchInput { click() }
            tap("agent:scrim")
            awaitDrawerClosed()
            compose.onNodeWithTag("agent:stop").assertIsDisplayed()
            if (action == "agent:clear") clearCurrentConversation()
            else compose.onNodeWithTag(action).assertIsDisplayed().performClick()
            waitUntil { exists("agent:send") }
            sentMessages()
            compose.onNodeWithTag("agent:summary").assertDoesNotExist()
            if (i == 0) {
                compose.onNodeWithText("乙答").assertExists()
                compose.onNodeWithTag("agent:compact").assertIsEnabled()
            }
        }
        compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
        ask("重新开始", "新答")
        assertEquals(listOf("重新开始"), sentMessages())
        assertEquals(5, license.requestCount)
    }

    @Test fun brokenModelConfigurationKeepsManualCompactionRetryable() {
        open()
        ask("昨天", "昨日汇总")
        ask("今天", "今日汇总")
        sentMessages()
        sentMessages()
        PrefManager.deleteAiProfile("chat")
        compose.onNodeWithTag("agent:compact").performClick()
        val failure = app.getString(R.string.agent_compact_failed)
        waitUntil { compose.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("agent:compact").assertIsEnabled()
        compose.onNodeWithTag("agent:summary").assertDoesNotExist()
        assertEquals(2, license.requestCount)
        PrefManager.saveAiProfile(chatProfile(), "synthetic")
        license.enqueue(answer("昨天的结论"))
        compose.onNodeWithTag("agent:compact").performClick()
        waitUntil { license.requestCount == 3 && exists("agent:send") }
        assertTrue("昨日汇总" in sentMessages().single())
        showSummary(1)
        compose.onNodeWithText(failure).assertDoesNotExist()
    }

    @Test fun chatShowsStatusWithoutErrorBodyAndModelDraftKeepsKeyAcrossProviders() {
        val vm = AiViewModel()
        vm.updateToken("local-key")
        vm.updateApiUri("https://")
        vm.updateApiUri(license.url("/v1").toString())
        assertTrue(vm.token == "local-key")
        vm.updateProvider(AiProtocol.OPENAI_RESPONSES.id)
        assertTrue(vm.token == "local-key")
        vm.updateToken("")
        assertTrue(vm.token.isEmpty())

        open()
        repeat(4) {
            license.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("private-429-body"))
        }
        compose.field("agent:input").performTextInput("对账")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && license.requestCount == 4 }
        compose.onNodeWithText("HTTP 429 · " + app.getString(R.string.ai_failure_rate_limit)).assertIsDisplayed()
        compose.onNodeWithText("private-429-body", substring = true).assertDoesNotExist()
    }

    @Test fun providerQuotaUsesDistinctMessageAndDoesNotRetry() {
        open()
        license.enqueue(MockResponse().setResponseCode(429)
            .setBody("""{"error":{"code":"insufficient_quota","message":"private-provider-note"}}"""))
        compose.field("agent:input").performTextInput("本月趋势")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && license.requestCount == 1 }
        compose.onNodeWithText(app.getString(R.string.ai_failure_quota)).assertIsDisplayed()
        compose.onNodeWithText("private-provider-note", substring = true).assertDoesNotExist()
        val budget = net.ankio.auto.ui.screen.intro.ai.AiNotice.from("budget_exceeded")
        assertEquals(app.getString(R.string.ai_failure_budget), budget.text(app))
    }

    @Test fun truncatedAnswerIsNotPartOfTheNextConversation() {
        open()
        license.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"content":"回答前半段"},"finish_reason":"length"}]}"""))
        compose.field("agent:input").performTextInput("长问题")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && license.requestCount == 1 }
        compose.onNodeWithText(app.getString(R.string.agent_output_truncated)).assertIsDisplayed()
        assertEquals(listOf("长问题"), sentMessages())
        ask("短问题", "完整答复")
        assertEquals(listOf("短问题"), sentMessages())
        compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
    }

    @Test fun overflowErrorIsReadableAndFailedQuestionIsNotInFutureHistory() {
        open()
        // 没有历史或工具结果可折叠，不能原样重发。
        license.enqueue(MockResponse().setResponseCode(413)
            .setBody("""{"error":{"code":"context_length_exceeded","message":"too many tokens"}}"""))
        compose.field("agent:input").performTextInput("超长分析")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && license.requestCount == 1 }
        compose.onNodeWithText(app.getString(R.string.agent_context_overflow)).assertIsDisplayed()
        compose.onNodeWithText("too many tokens", substring = true).assertDoesNotExist()
        assertEquals(listOf("超长分析"), sentMessages())
        ask("精简提问", "精简答复")
        assertEquals(listOf("精简提问"), sentMessages())
        assertEquals(2, license.requestCount)
        compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
    }

    @Test fun contextualPromptModelChipAndVoiceUnavailable() {
        open(MappingTab.Asset)
        waitUntil { exists("agent:ref:0") }
        compose.onNodeWithTag("agent:ref:0").assertTextContains(app.getString(AgentSkill.FIX_UNMAPPED_ASSETS.title), substring = true)
        compose.onNodeWithTag("agent:voice").performClick()
        assertEquals(app.getString(R.string.agent_voice_error), ShadowToast.getTextOfLatestToast())
        compose.onNodeWithTag("agent:model").performClick()
        compose.onNodeWithTag("ai:follow").assertIsSelected().assertTextContains("Chat")
        tap("agent:manage-models")
        assertEquals(R.id.aiConfigPage, destination)
        assertEquals(0, license.requestCount)
    }

    @Test fun noLibraryOpensSettingsDirectly() {
        PrefManager.deleteAiProfile("chat")
        val page = AiAssistantChatPage()
        compose.setContent { page.Render(nav) }
        waitUntil { enabled("agent:model") }
        tap("agent:model")
        assertEquals(R.id.aiConfigPage, destination)
        compose.onNodeWithTag("ai:choices").assertDoesNotExist()
    }

    @Test fun changingSettingsWhileStreamingDefersModelAndTokenRefreshUntilStop() {
        val page = open()
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())["ai_tab", AgentChatViewModel::class.java] }
        val frame = """data: {"choices":[{"delta":{"content":"分析中"}}]}""" + "\n\n"
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frame + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
        compose.field("agent:input").performTextInput("统计本周")
        tap("agent:send")
        waitUntil { vm.turns.lastOrNull()?.text == "分析中" }
        val tokens = vm.usedTokens
        assertTrue(tokens > 0)
        compose.runOnIdle {
            PrefManager.saveAiProfile(chatProfile().copy(model = "next-model"), "")
            page.onResume()
        }
        compose.waitForIdle()
        assertEquals(tokens, vm.usedTokens)
        assertEquals("custom-m", vm.model)
        tap("agent:stop")
        waitUntil { vm.ready && vm.model == "next-model" }
        assertEquals(1, license.requestCount)
    }

    @Test fun returningFromInstructionsReestimatesTheSameModelWithoutSending() {
        val vm = AgentChatViewModel()
        val resume = mutableStateOf(0)
        compose.setContent {
            LaunchedEffect(resume.value) { vm.refresh("") }
            TestTheme { AgentChatScreen(vm, null) {} }
        }
        waitUntil { vm.model == "custom-m" }
        ask("本月交通", "示例答复", 30720)
        assertTrue(vm.usageMeasured)
        compose.runOnIdle {
            PrefManager.aiAgentExtraPrompt = "先列出变化最大的三项。"
            resume.value++
        }
        waitUntil { !vm.usageMeasured && vm.usedTokens > 0 }
        val withInstructions = vm.usedTokens
        compose.runOnIdle {
            PrefManager.aiAgentExtraPrompt = ""
            resume.value++
        }
        waitUntil { vm.usedTokens in 1 until withInstructions }
        assertEquals("custom-m", vm.model)
        compose.onNodeWithText("示例答复").assertExists()
        assertEquals(1, license.requestCount)
    }

    @Test fun modelChipSwitchesOnlyTheAssistantResetsUsageAndKeepsTheConversation() {
        PrefManager.saveAiProfile(AiModelProfile("independent", "Personal", AiProtocol.GEMINI,
            license.url("/gem/v1beta").toString(), "custom-m"), "only-for-agent")
        val vm = AgentChatViewModel()
        compose.setContent {
            LaunchedEffect(vm) { vm.refresh("") }
            TestTheme { AgentChatScreen(vm, null) {} }
        }
        waitUntil { vm.model == "custom-m" }
        ask("本月交通", "示例答复", 30720)
        assertTrue(vm.usageMeasured)
        assertEquals(30720, vm.usedTokens)
        compose.field("agent:input").performTextInput("继续追问")
        tap("agent:model")
        compose.onNodeWithTag("ai:choice:independent").assertTextContains("Google Gemini", substring = true)
        tap("ai:choice:independent")
        waitUntil { !vm.usageMeasured && vm.usedTokens > 0 }
        assertNotEquals(30720, vm.usedTokens)
        assertEquals("independent", PrefManager.agentAiProfileId)
        assertEquals("chat", PrefManager.activeAiProfileId)
        assertEquals(AiProtocol.GEMINI, vm.modelProtocol)
        assertTrue(vm.custom)
        compose.onNodeWithTag("agent:model")
            .assertContentDescriptionContains(app.getString(R.string.agent_custom), substring = true)
        compose.onNodeWithTag("agent:usage").assertTextContains("≈", substring = true)
        tap("agent:model")
        compose.onNodeWithTag("ai:choice:independent").assertIsSelected()
        tap("ai:follow")
        waitUntil { vm.modelProtocol == AiProtocol.OPENAI_CHAT && vm.usedTokens > 0 }
        assertFalse(vm.custom)
        assertFalse(vm.usageMeasured)
        assertEquals("", PrefManager.agentAiProfileId)
        compose.onNodeWithTag("agent:model")
            .assertContentDescriptionContains(app.getString(R.string.agent_shared), substring = true)
        assertEquals("继续追问", vm.input)
        assertEquals("示例答复", vm.turns.single().text)
        assertEquals(1, license.requestCount)
    }

    @Test fun cannotSwitchModelWhileARequestIsInFlight() {
        addBase("/next/v1", "next", "next-key")
        val vm = AgentChatViewModel()
        compose.setContent {
            LaunchedEffect(vm) { vm.refresh("") }
            TestTheme { AgentChatScreen(vm, null) {} }
        }
        waitUntil { vm.model == "custom-m" }
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        compose.field("agent:input").performTextInput("稍后返回")
        tap("agent:send")
        waitUntil { vm.running && license.requestCount == 1 }
        compose.onNodeWithTag("agent:model").assertIsNotEnabled()
        compose.runOnIdle { vm.selectModel("base") }
        assertEquals("", PrefManager.agentAiProfileId)
        assertEquals("custom-m", vm.model)
        tap("agent:stop")
        waitUntil { enabled("agent:model") }
    }

    @Test fun recognitionRulePromptsStayEditableWithoutSendingOrReplacingTheTabDraft() {
        val original = seedSessions(1)
        val tab = AiAssistantChatPage(asTab = true)
        val page = mutableStateOf(tab)
        val navigator = object : AppNavigator by nav {
            override fun back() { page.value = tab }
        }
        compose.setContent {
            val current = page.value
            key(current) { current.Render(navigator) }
        }
        waitUntil { compose.onAllNodesWithText("custom-m", substring = true).fetchSemanticsNodes().isNotEmpty() }
        val draft = "底栏未发送的提问"
        compose.field("agent:input").performTextInput(draft)
        val vm = compose.runOnIdle {
            ViewModelProvider(tab.requireActivity())["ai_tab", AgentChatViewModel::class.java]
        }

        fun checkPrompt(creator: String, segment: Int, appName: String, scope: String) {
            val args = AiAssistantChatPage.ruleArgs(creator, appName)
            compose.runOnIdle { page.value = AiAssistantChatPage().apply { arguments = args } }
            waitUntil { exists("agent:ref:0") && vm.active.id != original.single().id }
            val ref = vm.references.single()
            assertTrue(app.getString(segment) in ref.title && scope in ref.title)
            compose.field("agent:input").assertTextContains(app.getString(R.string.entry_prompt_tune))
                .performTextReplacement("只检查通知")
            compose.field("agent:input").assertTextContains("只检查通知")
            compose.onNodeWithTag("agent:send").assertIsEnabled()
            compose.runOnIdle {
                assertSame(vm, ViewModelProvider(page.value.requireActivity())["ai_tab", AgentChatViewModel::class.java])
                assertEquals("只检查通知", vm.input)
                assertTrue(vm.turns.isEmpty())
            }
            tap(BackTopBarTags.BACK)
            compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
            compose.field("agent:input").assertTextContains("只检查通知")
            compose.runOnIdle { vm.selectSession(original.single()) }
            waitUntil { vm.active.id == original.single().id && vm.canManageSessions }
            compose.field("agent:input").assertTextContains(draft)
            assertTrue(vm.references.isEmpty())
        }
        checkPrompt(CLOUD_RULES, R.string.recognition_rules_cloud, "示例支付", "示例支付")
        checkPrompt(LOCAL_RULES, R.string.recognition_rules_local, "", app.getString(R.string.agent_rule_all_apps))
        assertEquals(original.single(), drive { AgentSessions.access { list().first() } })
        assertEquals(3, drive { AgentSessions.access { list().distinctBy { it.id }.size } })
        assertEquals(0, license.requestCount)
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    @Test fun localRuleConfirmationShowsSampleFieldsRisksAndOnlyActualIgnoreHits() {
        val result = RecognitionPreview(true, false,
            mapOf("money" to "18.50", "shopName" to "样例店铺", "time" to "09:15"),
            tested = 35, hits = 3, possibleFalsePositives = 1, examples = listOf("#21 脱敏样本"))
        val preview = mutableStateOf<RecognitionPreview?>(result)
        val type = mutableStateOf(ChangeType.CREATE_LOCAL_RULE)
        val selected = mutableStateOf(true)
        compose.setContent {
            TestTheme {
                val change = PlannedChange(1, type.value, "旧条件", "新条件", type.value.isDelete,
                    ChangeImpact(0, 0, emptyList(), 0, preview.value))
                ChangeRow(change, selected.value, enabled = true) { selected.value = it }
            }
        }
        val target = compose.onNodeWithTag("agent:target:1")
        target.assertTextEquals(app.getString(R.string.agent_preview_matched))
        for (value in listOf("18.50", "样例店铺", "09:15", "#21 脱敏样本")) {
            compose.onNodeWithText(value, substring = true).assertExists()
        }
        compose.onNodeWithTag("agent:preview-counts:1").assertTextEquals(app.getString(R.string.agent_preview_counts, 35, 3, 1))
        compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
        compose.runOnIdle { preview.value = result.copy(uncertain = true) }
        compose.onNodeWithTag("agent:uncertain:1").assertTextEquals(app.getString(R.string.rule_preview_uncertain))
        target.assertTextEquals(app.getString(R.string.agent_preview_matched))
        compose.onNodeWithText("18.50", substring = true).assertExists()
        compose.onNodeWithTag("agent:select:1").performClick()
        compose.runOnIdle {
            assertFalse(selected.value)
            type.value = ChangeType.UPDATE_LOCAL_RULE
            preview.value = result.copy(ignored = true, extracted = emptyMap())
        }
        compose.onNodeWithText(app.getString(R.string.agent_local_update)).assertExists()
        compose.onNodeWithTag("agent:uncertain:1").assertDoesNotExist()
        target.assertTextEquals(app.getString(R.string.agent_preview_blocked))
        compose.onNodeWithText("18.50", substring = true).assertDoesNotExist()
        compose.runOnIdle { preview.value = result.copy(targetMatched = false, ignored = true, extracted = emptyMap()) }
        target.assertTextEquals(app.getString(R.string.agent_preview_missed))
        compose.runOnIdle { preview.value = result.copy(targetMatched = null, extracted = emptyMap()) }
        target.assertTextEquals(app.getString(R.string.agent_preview_no_target))
        for ((kind, title) in listOf(ChangeType.DELETE_LOCAL_RULE to R.string.agent_local_delete,
            ChangeType.TOGGLE_RECOGNITION_RULE to R.string.agent_recognition_toggle)) {
            compose.runOnIdle { preview.value = null; type.value = kind }
            compose.onNodeWithText(app.getString(title)).assertExists()
            compose.onNodeWithTag("agent:recognition:1").assertDoesNotExist()
            compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
        }
    }

    @Test fun remarkSkillPreviewsConfigurationBeforeConfirmationAndSupportsRollback() {
        val old = PrefManager.noteFormat
        val updated = "【商户名称】 · 【金额】"
        open(args = AiAssistantChatPage.skillArgs(AgentSkill.TUNE_REMARK_TEMPLATE))
        waitUntil { exists("agent:ref:0") }
        tool("get_capture_config")
        tool("propose_rule_changes", """{"summary":"调整备注","operations":[
            {"type":"UPDATE_CAPTURE_CONFIG","key":"noteFormat","value":"$updated"}]}""")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { enabled("agent:apply") }
        compose.onNodeWithText(app.getString(R.string.agent_config_update)).assertExists()
        compose.onNodeWithText(updated, substring = true).assertExists()
        compose.onNodeWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertDoesNotExist()
        assertEquals(old, PrefManager.noteFormat)
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        assertEquals(updated, PrefManager.noteFormat)
        assertEquals(updated, drive { org.ezbook.server.settings.SettingUtils.noteFormat() })
        assertNull(drive { db.settingDao().query(Setting.NOTE_FORMAT) })
        click("agent:undo")
        waitUntil { exists("agent:undone") }
        assertEquals(old, PrefManager.noteFormat)
        assertTrue(drive { db.ruleChangeAuditDao().list().single().undone })
    }

    @Test fun consolidationReadsBothRuleStatesAndOnlyAppliesCheckedCleanupAfterDryRun() {
        val condition = CategoryRuleCompiler.text("shopName", false, "示例早餐店", "商户包含示例早餐店")
        val ids = drive {
            listOf("支付宝", "微信").mapIndexed { index, oldCategory ->
                val (script, fields) = CategoryRuleSpec(listOf(condition), category = oldCategory).build()
                db.categoryRuleDao().insert(CategoryRuleModel().apply {
                    enabled = index == 1
                    js = script
                    element = fields
                })
            }
        }
        fun rules() = drive { db.categoryRuleDao().loadAll().map { it.toJson() } }
        val original = rules()
        open(args = AiAssistantChatPage.consolidateArgs())
        val prompt = app.getString(R.string.agent_consolidate_prompt)
        for (name in listOf("list_catalog", "search_category_rules", "propose_rule_changes")) assertTrue(name in prompt)
        waitUntil { exists("agent:ref:0") }
        compose.field("agent:input").assertTextContains(app.getString(R.string.entry_prompt_cleanup))
        assertEquals(0, license.requestCount)
        tool("list_catalog")
        tool("search_category_rules", """{"enabledOnly":false}""")
        tool("propose_rule_changes", """{"summary":"清理失效分类","operations":[
            {"type":"DELETE_CATEGORY_RULE","id":${ids.first()}},
            {"type":"DELETE_CATEGORY_RULE","id":${ids.last()}}]}""")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { enabled("agent:apply") }
        assertEquals(3, license.requestCount)
        repeat(2) { requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)) }
        val proposal = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        val result = JsonParser.parseString(proposal).asJsonObject["messages"].asJsonArray.last().asJsonObject["content"].asString
        val found = JsonParser.parseString(result).asJsonObject["items"].asJsonArray
        assertEquals(mapOf(ids.first() to false, ids.last() to true), found.associate {
            it.asJsonObject["id"].asLong to it.asJsonObject["enabled"].asBoolean
        })
        compose.onAllNodesWithText(app.getString(R.string.agent_impact, 0, 0, 0)).assertCountEquals(2)
        assertEquals(original, rules())
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        click("agent:select:2")
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 1))
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        assertEquals(ids.last(), drive { db.categoryRuleDao().loadAll().single().id })
        click("agent:undo")
        waitUntil { exists("agent:undone") }
        assertEquals(original, rules())
        assertTrue(drive { db.ruleChangeAuditDao().list().single().undone })
    }

    @Test fun proposalIsReadOnlyUntilConfirmedSelectionAndCardRollback() {
        open()
        sendProposal()
        compose.onNodeWithText("仅测试推理块").assertDoesNotExist()
        click("agent:thinking")
        compose.onNodeWithText("仅测试推理块").assertExists()
        click("agent:thinking")
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() })
        click("agent:select:2")
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.onNodeWithTag("agent:apply").assertTextContains(app.getString(R.string.agent_apply, 1))
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        assertEquals("银联", runBlocking { db.assetsMapDao().list().single().name })
        click("agent:undo")
        waitUntil { exists("agent:undone") }
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() && db.ruleChangeAuditDao().list().single().undone })
    }

    private val addBill = """{"action":"add_bill","type":"expense","amount":15,"category":"餐饮","account":"现金","remark":"示例新增"}"""

    private fun enabled(tag: String) =
        compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private fun proposeWrites(vararg operations: String) {
        val args = """{"summary":"账单变更测试","operations":[${operations.joinToString(",")}]}"""
        tool("propose_ledger_writes", args)
        compose.field("agent:input").performTextInput("请预览账单变更")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { enabled("agent:write:select:0") }
        compose.onNodeWithTag("agent:write:execute").assertIsEnabled()
    }

    private fun existingBill(): BillInfoModel {
        val bill = BillInfoModel(type = BillType.Expend, money = 9.0, time = System.currentTimeMillis(),
            state = BillState.Synced, accountNameFrom = "现金", cateName = "餐饮", remark = "示例原单")
        return bill.copy(id = drive { db.billInfoDao().insert(bill) })
    }

    @Test fun localWriteCardExecutesOnlySelectedChangesAndRestoresBothSnapshots() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val before = existingBill()
        fun rows() = drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) }
        val page = open()
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())["ai_tab", AgentChatViewModel::class.java] }
        proposeWrites(addBill, """{"action":"delete_bill","id":"${before.id}"}""")
        compose.onNodeWithTag("agent:write:danger:1").assertTextContains(app.getString(R.string.agent_write_delete_warning))
        compose.onNodeWithText("示例原单", substring = true).assertExists()
        compose.onNodeWithTag("agent:write:select:1").assertIsOff()
        compose.onNodeWithTag("agent:write:execute").assertTextContains(app.getString(R.string.agent_write_adds, 1))
        assertEquals(listOf(before), rows())
        click("agent:write:select:0")
        compose.onNodeWithTag("agent:write:execute").assertIsNotEnabled()
        click("agent:write:select:0")
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:0") }
        compose.onNodeWithTag("agent:write:select:1").assertIsOff()
        compose.onNodeWithTag("agent:write:execute").assertIsNotEnabled()
        assertEquals(setOf("示例原单", "示例新增"), rows().map { it.remark }.toSet())
        click("agent:write:select:1")
        compose.onNodeWithTag("agent:write:execute").assertTextContains(app.getString(R.string.agent_write_deletes, 1, 1))
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:1") }
        compose.onNodeWithTag("agent:write:execute").assertDoesNotExist()
        assertEquals("示例新增", rows().single().remark)
        click("agent:write:undo:1")
        waitUntil { !exists("agent:write:undo:1") && enabled("agent:write:undo:0") }
        assertEquals(before, rows().single { it.id == before.id })
        click("agent:write:undo:0")
        // The undo button disappears before the final receipt is atomically saved.
        waitUntil { !exists("agent:write:undo:0") && !vm.saving }
        assertEquals(listOf(before), rows())
        assertEquals(1, license.requestCount)
        val saved = app.filesDir.resolve("agent_sessions").listFiles()!!.joinToString { it.readText() }
        for (field in listOf("示例原单", "示例新增", "delete_bill", "writeStates")) {
            assertTrue(field in saved)
        }
        assertFalse("propose_ledger_writes" in saved || "undoToken" in saved || "test-agent-" in saved)
    }

    @Config(qualifiers = "en-rUS-w320dp-h640dp-night")
    @Test fun narrowDeleteCardDeselectsWithoutWritingOrDiscardingTheProposal() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val before = existingBill()
        open()
        compose.onNodeWithTag("agent:model").assertContentDescriptionContains("OpenAI Chat", substring = true)
        compose.onNodeWithTag("agent:send").assertContentDescriptionEquals(app.getString(R.string.agent_send))
        proposeWrites(addBill, """{"action":"delete_bill","id":"${before.id}"}""")
        click("agent:write:select:1")
        val cancel = compose.onNodeWithTag("agent:write:cancel").performScrollTo().assertIsEnabled()
        val execute = compose.onNodeWithTag("agent:write:execute").assertIsEnabled()
        assertTrue(cancel.getUnclippedBoundsInRoot().bottom <= execute.getUnclippedBoundsInRoot().top)
        cancel.performClick()
        execute.assertIsNotEnabled()
        compose.onNodeWithTag("agent:write:select:0").assertIsOff()
        compose.onNodeWithTag("agent:write:select:1").assertIsOff()
        compose.onNodeWithTag("agent:write:danger:1").assertTextContains(app.getString(R.string.agent_write_delete_warning))
        assertEquals(listOf(before), drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) })
        click("agent:write:select:1")
        execute.assertTextContains(app.getString(R.string.agent_write_deletes, 1, 1))
        assertEquals(1, license.requestCount)
    }

    @Test fun writeRowTogglesOnceAndExecutesJustTheCheckedTarget() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val keep = existingBill()
        val remove = existingBill()
        open()
        proposeWrites(
            """{"action":"update_bill","args":{"id":"${keep.id}","amount":12}}""",
            """{"action":"delete_bill","id":"${remove.id}"}""",
        )
        val update = compose.onNodeWithTag("agent:write:select:0")
        val delete = compose.onNodeWithTag("agent:write:select:1")
        val execute = compose.onNodeWithTag("agent:write:execute")
        execute.assertTextContains(app.getString(R.string.agent_write_updates, 1))
        update.assertIsOn().performScrollTo().performTouchInput { click(Offset(12f, center.y)) }
        update.assertIsOff()
        execute.assertIsNotEnabled().assertTextContains(app.getString(R.string.agent_write_none))
        delete.assertIsOff().performScrollTo().performTouchInput { click(center) }
        delete.assertIsOn()
        execute.assertIsEnabled().assertTextContains(app.getString(R.string.agent_write_deletes, 1, 1))
        update.performScrollTo().performTouchInput { click(center) }
        update.assertIsOn()
        execute.assertTextContains(app.getString(R.string.agent_write_deletes, 2, 1))
        update.performClick()
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:1") }
        update.assertIsOff()
        execute.assertIsNotEnabled()
        assertEquals(listOf(keep), drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) })
    }

    @Test fun staleUpdateShowsTheDiffAndErrorAndKeepsTheUnexecutedItem() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val before = existingBill()
        open()
        proposeWrites("""{"action":"update_bill","args":{"id":"${before.id}","amount":12}}""", addBill)
        compose.onNodeWithTag("agent:write:execute").assertTextContains(app.getString(R.string.agent_write_changes, 2))
        compose.onNodeWithText("→", substring = true)
            .assertTextContains("9.0", substring = true).assertTextContains("12.0", substring = true)
        val manual = before.copy(money = 17.0)
        drive { db.billInfoDao().update(manual) }
        click("agent:write:execute")
        waitUntil { exists("agent:write:status:0") && enabled("agent:write:select:1") }
        compose.onNodeWithTag("agent:write:select:0").assertDoesNotExist()
        compose.onNodeWithTag("agent:write:undo:0").assertDoesNotExist()
        compose.onNodeWithTag("agent:write:status:1").assertDoesNotExist()
        assertEquals(listOf(manual), drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) })
        compose.onNodeWithTag("agent:write:select:1").assertIsOn()
        compose.onNodeWithTag("agent:write:execute").assertTextContains(app.getString(R.string.agent_write_adds, 1))
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:1") }
        assertEquals(manual, drive { db.billInfoDao().queryId(before.id) })
    }

    @Test fun yimuRejectionAllowsExplicitRetryAndUndoUsesItsReceipt() {
        MockWebServer().use { mcp ->
            mcp.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val ledger = LedgerTestServer(mcp)
            ledger.reply = """{"success":false,"message":"未开启允许AI记账"}"""
            open()
            proposeWrites(addBill)
            assertTrue(ledger.tools.isEmpty())
            click("agent:write:execute")
            waitUntil { exists("agent:write:status:0") && enabled("agent:write:execute") }
            compose.onNodeWithTag("agent:write:status:0").assertTextContains("记账", substring = true)
            compose.onNodeWithTag("agent:write:undo:0").assertDoesNotExist()
            assertEquals(listOf("add_bill"), ledger.tools)
            ledger.reply = """{"success":true,"bill_id":72,"write_log_id":901}"""
            click("agent:write:execute")
            waitUntil { enabled("agent:write:undo:0") }
            assertEquals(listOf("add_bill", "add_bill"), ledger.tools)
            assertNotNull(drive { db.externalBillDao().find("yimu_mcp", "72") })
            ledger.reply = """{"success":true,"undone_write_log_id":901}"""
            click("agent:write:undo:0")
            waitUntil { !exists("agent:write:undo:0") }
            assertEquals(listOf("add_bill", "add_bill", "undo_write"), ledger.tools)
            assertEquals("901", JsonParser.parseString(ledger.updated).asJsonObject["id"].asString)
            assertNull(drive { db.externalBillDao().find("yimu_mcp", "72") })
            assertEquals(1, license.requestCount)
        }
    }

    @Test fun restoredPeriodSummaryAndLiveResponseRenderMarkdownInTheChat() {
        drive {
            AgentSessions.access {
                save(ChatSession(SessionInfo(title = "回顾", period = "2026-12"),
                    messages = listOf(Exchange("此前提问", "此前回答")),
                    analysis = "本期 **现金**", summary = "**摘要内容**", compacted = 1))
            }
        }
        open()
        compose.onNodeWithTag("agent:period").assertTextEquals("本期 现金")
        showSummary(1)
        click("agent:summary")
        compose.onNodeWithText("摘要内容").assertIsDisplayed()
        license.enqueue(answer("## 支出趋势\n```chart\n" +
            """{"type":"bar","labels":["周一","周二"],"values":[2,6]}""" + "\n```"))
        compose.field("agent:input").performTextInput("画图")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:chart:bar") && exists("agent:send") }
        compose.onNodeWithText("支出趋势").assertExists()
        compose.onNodeWithTag("agent:chart:bar").performScrollTo().assertIsDisplayed()
    }

    @Test fun historyOutlivesSessionAndCanUndoBatch() {
        open()
        sendProposal()
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        clearCurrentConversation()
        tap("agent:drawer")
        waitUntil { enabled("agent:history") }
        tap("agent:history")
        val audit = runBlocking { db.ruleChangeAuditDao().list().single() }
        click("agent:rollback:${audit.id}")
        compose.onNodeWithTag("agent:session-list").assertDoesNotExist()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        waitUntil { runBlocking { db.ruleChangeAuditDao().get(audit.id)!!.undone } }
        assertTrue(runBlocking { db.assetsMapDao().list().isEmpty() })
        tap(BackTopBarTags.BACK)
        awaitDrawerClosed()
        assertEquals(0, backCount)
    }

    @Test fun stopCancelsUnresponsiveConnectionAndAllowsAnotherMessage() = cancelAndResend(false)

    @Test fun laterRequestDispatchedBeforeCancelledRequestReturns() = cancelAndResend(true)

    private fun cancelAndResend(reverse: Boolean) {
        // The server listens only on 127.0.0.1. Exercise hostname resolution and classify
        // requests by the latest user turn, even when the first call is still in dispatch.
        PrefManager.saveAiProfile(chatProfile("http://localhost:${license.port}/v1"), "test-agent-key")
        val arrived = java.util.concurrent.CountDownLatch(1)
        val second = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val body = com.google.gson.JsonParser.parseString(request.body.clone().readUtf8()).asJsonObject
                val user = body.getAsJsonArray("messages").last { it.asJsonObject["role"].asString == "user" }
                return when (user.asJsonObject["content"].asString) {
                    "取消这个请求" -> {
                        arrived.countDown()
                        if (reverse) check(second.await(8, java.util.concurrent.TimeUnit.SECONDS))
                        events.add("first")
                        completed.countDown()
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    }
                    "帮我调一下" -> {
                        events.add("second")
                        second.countDown()
                        proposalResponse()
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }
        try {
            open()
            compose.field("agent:input").performTextInput("取消这个请求")
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { arrived.count == 0L && (reverse || completed.count == 0L) }
            compose.onNodeWithTag("agent:stop").performClick()
            waitUntil { exists("agent:send") }
            sendProposal(enqueue = false)
            waitUntil { completed.count == 0L }
            assertEquals(if (reverse) listOf("second", "first") else listOf("first", "second"), events.toList())
        } finally {
            second.countDown()
        }
    }

    @Test fun ordinaryLinksAndEmailSurviveChatRedactionInCurrentAndPreviousTurns() {
        addBase("/idle/v1", "offline", "SPARE_UNUSED_FIXTURE")
        open()
        val reference = "https://example.invalid/help?lang=zh 和 support@example.invalid"
        val question = "请解释 $reference，SPARE_UNUSED_FIXTURE，凭据 api_key=CHAT_SECRET"
        for ((index, prompt) in listOf(question, "继续").withIndex()) {
            val answer = "答复$index"
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"$answer"}}]}"""))
            compose.field("agent:input").performTextInput(prompt)
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { exists("agent:send") && compose.onAllNodesWithText(answer).fetchSemanticsNodes().isNotEmpty() }
            val body = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            val turns = com.google.gson.JsonParser.parseString(body).asJsonObject.getAsJsonArray("messages")
            val first = turns.first { it.asJsonObject["role"].asString == "user" }.asJsonObject
            assertTrue(reference in first["content"].asString)
            assertFalse("CHAT_SECRET" in body)
            assertFalse("SPARE_UNUSED_FIXTURE" in body)
        }
    }

    private fun editSetting(tag: String, value: String) {
        val target = if (tag == "agentTemp") PrefsTags.item(tag) else tag
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(target)), useUnmergedTree = true)
            .performScrollTo().performTextReplacement(value)
        compose.waitForIdle()
    }

    private fun chooseRecognition(id: String) {
        click("ai:slot:recognition")
        tap("ai:choice:$id")
        waitUntil { !exists("ai:choices") }
        assertEquals(id, PrefManager.activeAiProfileId)
    }

    private fun chooseSetting(tag: String, option: String) {
        click(PrefsTags.item(tag))
        selectOption(option)
    }

    private fun selectOption(option: String) {
        waitUntil { compose.onAllNodesWithText(option).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText(option) and !hasSetTextAction()).performClick()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun independentCustomEndpointListsSelectsPersistsAndProbesOnlyItsOwnModel() {
        addBase("/base/v1", "base-model", "base-test-key")
        PrefManager.activateAiProfile("base")
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())[AiViewModel::class.java] }
        val savedKey = PrefManager.aiProfileKey("chat")
        click("ai_profile_edit:chat")
        click(AiFormTags.PROVIDER)
        selectOption("OpenAI Responses")
        assertEquals(savedKey, vm.token)
        assertTrue(vm.targetChanged)
        assertEquals(savedKey, PrefManager.aiProfileKey("chat"))
        click(AiFormTags.PROVIDER)
        selectOption("OpenAI Chat")
        assertEquals(savedKey, vm.token)
        assertFalse(vm.targetChanged)
        editSetting(AiFormTags.URI, "invalid-url-without-scheme")
        click(AiFormTags.FETCH)
        compose.onNodeWithText(app.getString(R.string.ai_endpoint_invalid_format)).assertExists()
        assertEquals(0, license.requestCount)

        val url = license.url("/assistant/v1").toString()
        val key = "loopback-key-custom"
        editSetting(AiFormTags.URI, url)
        editSetting(AiFormTags.TOKEN, key)
        editSetting(AiFormTags.MODEL, "manual")
        assertEquals(key, vm.token)
        assertEquals(savedKey, PrefManager.aiProfileKey("chat"))
        assertEquals("manual", vm.model)
        compose.onNodeWithText(key, substring = true, useUnmergedTree = true).assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"small"},{"id":"assistant-2"},{"id":"$key"}]}"""))
        click(AiFormTags.FETCH)
        selectOption("assistant-2")
        assertEquals("assistant-2", vm.model)
        val list = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/assistant/v1/models", list.path)
        assertTrue(list.getHeader("Authorization") == "Bearer $key")
        compose.onNodeWithContentDescription(app.getString(R.string.ai_choose_model)).performScrollTo().performClick()
        compose.onNodeWithText(key, substring = true, useUnmergedTree = true).assertDoesNotExist()
        selectOption("small")

        compose.onNodeWithTag(PrefsTags.item("agentTemp")).assertDoesNotExist()
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertDoesNotExist()
        val originalCache = PrefManager.agentToolsCapabilityCache
        tool("list_catalog")
        click(AiFormTags.TOOLS)
        waitUntil { compose.onAllNodesWithText(app.getString(R.string.agent_native_ok)).fetchSemanticsNodes().isNotEmpty() }
        val probe = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/assistant/v1/chat/completions", probe.path)
        assertTrue(probe.getHeader("Authorization") == "Bearer $key")
        val body = probe.body.readUtf8()
        assertFalse(key in body)
        assertEquals("small", com.google.gson.JsonParser.parseString(body).asJsonObject["model"].asString)
        click("ai_profile_save")
        assertEquals("base-model", PrefManager.apiModel)
        assertEquals("base-test-key", PrefManager.apiKey)
        assertEquals(originalCache, PrefManager.agentToolsCapabilityCache)
        chooseRecognition("chat")
        editSetting("agentTemp", "2.0")
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertIsNotEnabled()
        assertEquals("0.2", PrefManager.agentTemperature)
        editSetting("agentTemp", "0.7")
        click(PrefsTags.item("agentThinking"))
        chooseSetting("agentMode", app.getString(R.string.agent_native))
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        val active = drive { AgentSettings.client().profile }
        assertFalse(active.custom)
        assertEquals(url, active.endpoint)
        assertEquals("small", active.model)
        assertEquals("native", active.mode)
        assertFalse(active.thinking)
        assertEquals(0.7, active.temperature, 0.0)
        assertEquals("small", PrefManager.apiModel)
        assertEquals(url, PrefManager.apiUri)
        assertEquals(key, PrefManager.apiKey)
        val base = PrefManager.aiProfiles.single { it.id == "base" }
        assertEquals("base-model", base.model)
        assertEquals(license.url("/base/v1").toString(), base.baseUrl)
        assertEquals("base-test-key", PrefManager.aiProfileKey("base"))
        click("ai_profile_edit:chat")
        editSetting(AiFormTags.URI, "http://127.0.0.1:1/v1")
        assertEquals(key, vm.token)
        assertTrue(vm.targetChanged)
        assertEquals(key, PrefManager.aiProfileKey("chat"))
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertDoesNotExist()
        compose.onNodeWithTag(AiFormTags.TOOLS).assertIsEnabled()
    }

    @Test fun changingEndpointDropsLateModelsAndAllowsImmediateRefresh() {
        val release = CountDownLatch(1)
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val old = request.path == "/v1/models"
                if (old) release.await(10, TimeUnit.SECONDS)
                val id = if (old) "old-model" else "current-model"
                return MockResponse().setBody("""{"data":[{"id":"$id"}]}""")
            }
        }
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        click("ai_profile_edit:chat")
        click(AiFormTags.FETCH)
        waitUntil { license.requestCount == 1 }
        val firstLoad = compose.runOnIdle {
            ViewModelProvider(page.requireActivity())[AiViewModel::class.java]
                .viewModelScope.coroutineContext.job.children.single()
        }
        try {
            compose.onNodeWithTag(AiFormTags.FETCH).assertIsNotEnabled()
            editSetting(AiFormTags.URI, license.url("/new/v1").toString())
            click(AiFormTags.FETCH)
            selectOption("current-model")
        } finally {
            release.countDown()
        }
        drive { firstLoad.join() }
        assertTrue(firstLoad.isCancelled)
        assertEquals(2, license.requestCount)
        assertEquals("/v1/models", license.takeRequest().path)
        assertEquals("/new/v1/models", license.takeRequest().path)
        compose.onNodeWithContentDescription(app.getString(R.string.ai_choose_model)).performScrollTo().performClick()
        compose.onNodeWithText("old-model").assertDoesNotExist()
        selectOption("current-model")
        click("ai_profile_save")
        assertEquals("current-model", PrefManager.apiModel)
    }

    @Test fun switchingToSharedWhileProbingDropsOldResultAndAllowsReactFallback() {
        addBase("/base/v1", "shared")
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        click(PrefsTags.item("agentProbe"))
        waitUntil { license.requestCount == 1 }
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertIsNotEnabled()
        chooseRecognition("base")
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        license.enqueue(MockResponse().setResponseCode(400).setBody("tools not supported"))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click(PrefsTags.item("agentProbe"))
        waitUntil { compose.onAllNodesWithText(app.getString(R.string.agent_react_ok)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("/v1/chat/completions", license.takeRequest().path)
        repeat(2) {
            val current = license.takeRequest()
            assertEquals("/base/v1/chat/completions", current.path)
            assertNull(current.getHeader("Authorization"))
        }
        assertEquals("custom-m", PrefManager.aiProfiles.single { it.id == "chat" }.model)
        assertEquals("base", PrefManager.activeAiProfileId)
        assertFalse(PrefManager.agentUseCustomModel)
        assertTrue(PrefManager.agentToolsCapabilityCache.contains("false"))
    }

    @Test fun sharedProbeUsesUnsavedFormAndSwitchingPreservesBothProfiles() {
        val independentKey = PrefManager.aiProfileKey("chat")
        addBase("/saved/v1", "saved-model", "saved-test-key")
        PrefManager.activateAiProfile("base")
        PrefManager.featureAiAvailable = false
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())[AiViewModel::class.java] }
        waitUntil { !vm.isLoading }
        val fields = listOf(AiFormTags.PROVIDER, AiFormTags.URI, AiFormTags.TOKEN, AiFormTags.MODEL)
        fun checkFields(visible: Boolean) {
            assertFalse(exists(PrefsTags.item("agentCustom")))
            for (key in fields) assertEquals(key, visible, exists(key))
            assertEquals(visible, exists(AiFormTags.TOOLS))
            for (key in listOf("agentTemp", "agentThinking", "agentMode", "agentProbe")) {
                val node = compose.onNodeWithTag(PrefsTags.item(key))
                if (visible) node.assertDoesNotExist() else node.assertIsEnabled()
            }
        }
        fun probe(path: String, model: String, key: String) {
            tool("list_catalog")
            click(if (vm.editing) AiFormTags.TOOLS else PrefsTags.item("agentProbe"))
            val ok = app.getString(R.string.agent_native_ok)
            waitUntil { compose.onAllNodesWithText(ok).fetchSemanticsNodes().isNotEmpty() }
            val request = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
            assertEquals(path, request.path)
            assertTrue(request.getHeader("Authorization") == "Bearer $key")
            val body = request.body.readUtf8()
            assertFalse(key in body)
            assertEquals(model, com.google.gson.JsonParser.parseString(body).asJsonObject["model"].asString)
        }
        fun field(tag: String) = compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        checkFields(false)
        click("ai_profile_edit:base")
        checkFields(true)
        field(AiFormTags.URI).performTextReplacement(license.url("/draft/v1").toString())
        field(AiFormTags.TOKEN).performTextReplacement("draft-test-key")
        field(AiFormTags.MODEL).performTextReplacement("draft-model")
        assertEquals(license.url("/draft/v1").toString(), vm.apiUri)
        probe("/draft/v1/chat/completions", "draft-model", "draft-test-key")
        assertEquals("draft-model", vm.model)
        click("ai_profile_cancel")
        chooseRecognition("chat")
        checkFields(false)
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        probe("/v1/chat/completions", "custom-m", independentKey)
        chooseRecognition("base")
        checkFields(false)
        assertEquals("saved-model", vm.model)
        assertFalse(PrefManager.featureAiAvailable)
        assertEquals("saved-model", PrefManager.apiModel)
        assertTrue(PrefManager.apiKey == "saved-test-key")
        assertEquals("custom-m", PrefManager.aiProfiles.single { it.id == "chat" }.model)
        assertTrue(PrefManager.aiProfileKey("chat") == independentKey)
        val active = drive {
            AgentSettings.client().profile
        }
        assertFalse(active.custom)
        assertEquals("saved-model", active.model)
        assertEquals(license.url("/saved/v1").toString(), active.endpoint)
    }

    @Test fun configMasksKeyAndProbeDoesNotCopyCredentialsToDatabaseOrDiagnostics() {
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        click("ai_profile_edit:chat")
        compose.onNodeWithText("test-agent-", substring = true).assertDoesNotExist()
        license.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"银行敏感标记"}}"""))
        click(AiFormTags.FETCH)
        val unauthorized = "HTTP 401 · " + app.getString(R.string.ai_failure_auth)
        waitUntil { compose.onAllNodesWithText(unauthorized).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("银行敏感标记", substring = true).assertDoesNotExist()
        assertEquals("custom-m", PrefManager.aiProfiles.single { it.id == "chat" }.model)
        editSetting(AiFormTags.MODEL, "manual-after-failure")
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[{"id":"t","function":{"name":"list_catalog","arguments":"{}"}}]}}]}"""))
        val originalCache = PrefManager.agentToolsCapabilityCache
        click(AiFormTags.TOOLS)
        val success = app.getString(R.string.agent_native_ok)
        waitUntil { compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(originalCache, PrefManager.agentToolsCapabilityCache)
        click("ai_profile_cancel")
        compose.onNodeWithText(success).assertDoesNotExist()
        tool("list_catalog")
        click(PrefsTags.item("agentProbe"))
        waitUntil { compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertIsEnabled()
        assertTrue(PrefManager.agentToolsCapabilityCache.contains("true"))
        assertFalse(PrefManager.agentToolsCapabilityCache.contains("127.0.0.1"))
        assertFalse(PrefManager.agentToolsCapabilityCache.contains("test-agent"))
        assertNull(runBlocking { db.settingDao().query(Setting.AGENT_API_KEY) })
        assertNull(runBlocking { db.settingDao().query(Setting.AI_PROFILE_KEYS) })
        assertFalse(runBlocking { db.settingDao().load().any { "test-agent-" in it.value } })
        license.enqueue(MockResponse().setResponseCode(500).setBody("Authorization: Bearer ${PrefManager.apiKey} 银行敏感标记"))
        click(PrefsTags.item("agentProbe"))
        val serviceError = "HTTP 500 · " + app.getString(R.string.ai_failure_service)
        waitUntil { ShadowToast.getTextOfLatestToast() == serviceError }
        compose.onNodeWithText(serviceError).assertExists()
        compose.onNodeWithText("银行敏感标记", substring = true).assertDoesNotExist()
        val report = drive { Logger.packageLogs(app).readText() } +
            ShadowLog.getLogs().joinToString { it.msg } + runBlocking { db.logDao().loadPage(1000, 0).joinToString { it.message } }
        for (s in listOf("test-agent", "credential\\escape", "银行敏感标记", "Authorization", "Bearer ")) assertFalse(s in report)
    }

    private fun tap(tag: String) {
        waitUntil { exists(tag) }
        compose.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled().performClick()
    }

    private fun clearCurrentConversation() {
        waitUntil { enabled("agent:clear") }
        tap("agent:clear")
        tap(ConfirmTags.OK)
        waitUntil { !exists(ConfirmTags.OK) && !enabled("agent:clear") }
    }

    @Test fun clearRequiresConfirmationAndOnlyErasesTheActiveSession() {
        val other = ChatSession(SessionInfo(title = "历史会话"), listOf(Exchange("上月", "上月答复")))
        val active = ChatSession(SessionInfo(title = "本月"), listOf(Exchange("本月问题", "本月答复")))
        drive { AgentSessions.access { save(other); save(active) } }
        fun saved() = drive { AgentSessions.access { list().map { read(it) } } }
        open()
        compose.field("agent:input").performTextInput("未发送的草稿")
        val clear = compose.onNodeWithTag("agent:clear")
        val new = compose.onNodeWithTag("agent:top-new")
        assertTrue(new.getUnclippedBoundsInRoot().right < clear.getUnclippedBoundsInRoot().left)
        clear.performTouchInput { click() }
        compose.onNodeWithText(app.getString(R.string.agent_clear_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.agent_clear_body)).assertIsDisplayed()
        tap(ConfirmTags.CANCEL)
        compose.field("agent:input").assertTextContains("未发送的草稿")
        compose.onNodeWithText("本月答复").assertExists()
        assertEquals(listOf(active, other), saved())

        clearCurrentConversation()
        clear.assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithTag(ConfirmTags.OK).assertDoesNotExist()
        compose.onNodeWithText("本月答复").assertDoesNotExist()
        assertEquals("", compose.field("agent:input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(listOf(ChatSession(SessionInfo(id = active.info.id)), other), saved())
        assertEquals(0, license.requestCount)
    }

    private fun seedSessions(count: Int) = drive {
        AgentSessions.access {
            repeat(count) { save(ChatSession(SessionInfo(title = "示例会话 $it"))) }
            list()
        }
    }

    private fun awaitDrawerClosed() {
        waitUntil { !exists("agent:scrim") && !exists("agent:session-list") && exists("agent:input") }
    }

    private fun assertDrawerLocked() {
        val before = drive { AgentSessions.access { list() } }
        val id = before.last().id
        tap("agent:drawer")
        waitUntil { exists("agent:session:$id") }
        compose.onNodeWithTag("agent:session:$id").assertIsNotEnabled()
        compose.onNodeWithTag("agent:skills").assertIsEnabled()
        compose.onNodeWithTag("agent:history").assertIsNotEnabled()
        compose.onNodeWithTag("agent:settings").assertIsNotEnabled()
        // 两种主题对禁用按钮的语义标注不同，直接点按并核对会话没有被改写。
        for (tag in listOf("agent:new", "agent:session:$id", "agent:rename:$id", "agent:delete:$id")) {
            compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }
        }
        compose.onNodeWithTag("agent:session-name").assertDoesNotExist()
        compose.onNodeWithTag(ConfirmTags.OK).assertDoesNotExist()
        compose.onNodeWithTag("agent:session:${before.first().id}").assertIsSelected()
        tap("agent:scrim")
        awaitDrawerClosed()
        assertEquals(before, drive { AgentSessions.access { list() } })
    }

    @Test fun callbacksFromAnotherSessionCannotChangeSelectionOrExecuteTheOldCard() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val page = open()
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())["ai_tab", AgentChatViewModel::class.java] }
        proposeWrites(addBill)
        waitUntil { vm.canManageSessions }
        val source = vm.active
        val stale = vm.turns.single()
        assertEquals(setOf(0), stale.writeCard!!.selected)
        compose.runOnIdle { vm.newSession() }
        waitUntil { vm.canManageSessions && vm.active.id != source.id }
        compose.runOnIdle {
            vm.selectWrites(stale, emptySet())
            vm.executeWrites(stale)
        }
        assertEquals(setOf(0), stale.writeCard!!.selected)
        assertTrue(vm.turns.isEmpty())
        assertTrue(drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty() })
        compose.runOnIdle { vm.selectSession(source) }
        waitUntil { enabled("agent:write:execute") && vm.canManageSessions }
        compose.onNodeWithTag("agent:write:select:0").assertIsOn()
        click("agent:write:execute")
        waitUntil { vm.canManageSessions && exists("agent:write:status:0") }
        val restored = vm.turns.single()
        compose.runOnIdle {
            vm.selectWrites(restored, setOf(0))
            vm.executeWrites(restored)
        }
        assertTrue(restored.writeCard!!.selected.isEmpty())
        assertEquals("示例新增", drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).single().remark })
        assertEquals(1, license.requestCount)
    }

    @Test fun unavailableSessionStoreStopsBatchUntilReceiptCanBeSaved() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val page = open()
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())["ai_tab", AgentChatViewModel::class.java] }
        proposeWrites(addBill, addBill.replace("示例新增", "第二笔"))
        waitUntil { vm.canManageSessions }
        val index = app.filesDir.resolve("agent_sessions/index.json")
        val valid = index.readText()
        fun rows() = drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) }
        try {
            index.writeText("invalid")
            click("agent:write:execute")
            waitUntil { vm.sessionError && !vm.saving }
            assertEquals(app.getString(R.string.agent_receipt_save_failed), ShadowToast.getTextOfLatestToast())
            assertEquals("示例新增", rows().single().remark)
            assertTrue(vm.turns.single().writeCard!!.states.getValue(0).done)
            assertEquals(setOf(1), vm.turns.single().writeCard!!.selected)
            compose.runOnIdle { vm.newSession() }
            waitUntil { !vm.loadingSession }
            assertEquals(1, vm.turns.size)
        } finally {
            index.writeText(valid)
        }
        click("agent:write:execute")
        waitUntil { vm.ready && !vm.sessionError }
        assertEquals(listOf("示例新增", "第二笔").sorted(), rows().map { it.remark }.sorted())
        val saved = drive { AgentSessions.access { read(list().single()) } }
        val restored = ChatTurn(saved.messages.single().question)
        drive { restored.restore(saved.messages.single()) }
        assertEquals(2, restored.writeCard!!.states.values.count { it.done })
        assertTrue(restored.writeCard!!.selected.isEmpty())
    }

    @Test fun savingALedgerWriteAllowsOpeningButLocksSessionActions() {
        runWithSavingWrite { assertDrawerLocked() }
        waitUntil { enabled("agent:write:undo:0") }
        tap("agent:drawer")
        tap("agent:new")
        awaitDrawerClosed()
        assertEquals(3, drive { AgentSessions.access { list().size } })
    }

    @Test fun analysisSwitchWaitsForWriteAndStoresReceiptInOriginalChat() {
        val request = AnalysisRequest(1704103200000L, 1704106800000L, 10.0, 2.0)
        lateinit var original: SessionInfo
        val vm = runWithSavingWrite { chat ->
            original = chat.active
            compose.runOnIdle { chat.openAnalysis(request) }
            waitUntil { chat.loadingSession }
            assertEquals(original, chat.active)
            assertTrue(chat.saving)
        }
        waitUntil { vm.active.period == request.key && vm.canManageSessions }
        assertTrue(vm.turns.isEmpty())
        val saved = drive { AgentSessions.access { read(original) } }
        val restored = ChatTurn(saved.messages.single().question)
        drive { restored.restore(saved.messages.single()) }
        assertTrue(restored.writeCard!!.states.getValue(0).done)
        assertTrue(restored.writeCard!!.selected.isEmpty())
        assertTrue(drive { AgentSessions.access { read(vm.active).messages.isEmpty() } })
    }

    private fun runWithSavingWrite(whileSaving: (AgentChatViewModel) -> Unit): AgentChatViewModel {
        seedSessions(2)
        assertEquals(2, drive { AgentSessions.access { list().size } })
        MockWebServer().use { mcp ->
            mcp.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val ledger = LedgerTestServer(mcp)
            ledger.reply = """{"success":true,"bill_id":72,"write_log_id":901}"""
            val release = CountDownLatch(1)
            mcp.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val reply = ledger.dispatch(request)
                    if (ledger.tools.lastOrNull() == "add_bill") check(release.await(30, TimeUnit.SECONDS))
                    return reply
                }
            }
            val page = open()
            val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())["ai_tab", AgentChatViewModel::class.java] }
            proposeWrites(addBill)
            try {
                click("agent:write:execute")
                waitUntil { "add_bill" in ledger.tools }
                whileSaving(vm)
            } finally {
                release.countDown()
            }
            waitUntil { !vm.saving }
            assertEquals(listOf("add_bill"), ledger.tools)
            return vm
        }
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun compactMaterialTabKeepsDrawerActionsFixedAndProtectsTheDraft() =
        checkDrawerNavigation(asTab = true)

    @Config(qualifiers = "w480dp-h800dp")
    @Test fun materialSubpageKeepsBackBesideMenuAndOpensAssistantSettings() =
        checkDrawerNavigation(asTab = false)

    private fun checkDrawerNavigation(asTab: Boolean) {
        val rows = seedSessions(16)
        val page = AiAssistantChatPage(asTab)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            page.Render(nav)
        }
        waitUntil { compose.onAllNodesWithText("custom-m", substring = true).fetchSemanticsNodes().isNotEmpty() }
        val title = if (asTab) DesignTags.PAGE_TITLE else BackTopBarTags.TITLE
        compose.onNodeWithTag(title).assertTextEquals(app.getString(R.string.agent_title))
        if (asTab) compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        else compose.onNodeWithTag(BackTopBarTags.BACK).assertIsDisplayed()
        compose.onNodeWithTag("agent:history").assertDoesNotExist()
        compose.onNodeWithTag("agent:settings").assertDoesNotExist()
        compose.field("agent:input").performTextInput("只保留为草稿")
        tap("agent:drawer")
        waitUntil { exists("agent:session:${rows.first().id}") }
        compose.onNodeWithTag("agent:session:${rows.first().id}").assertIsSelected()
        val panel = compose.onNodeWithTag("agent:drawer-panel").getUnclippedBoundsInRoot()
        val window = compose.onRoot().getUnclippedBoundsInRoot()
        assertEquals(minOf(304f, (window.right - window.left).value * .82f), (panel.right - panel.left).value, 1f)
        val settings = compose.onNodeWithTag("agent:settings")
        val fixed = settings.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithTag("agent:session-list").performScrollToNode(hasTestTag("agent:session:${rows.last().id}"))
        compose.onNodeWithTag("agent:session:${rows.last().id}").assertIsDisplayed().assertIsNotSelected()
        compose.onNodeWithTag("agent:new").assertIsDisplayed()
        compose.onNodeWithTag("agent:skills").assertIsDisplayed()
        compose.onNodeWithTag("agent:history").assertIsDisplayed()
        assertEquals(fixed, settings.getUnclippedBoundsInRoot())

        fun keyboard(height: Int) {
            compose.runOnIdle {
                val type = WindowInsetsCompat.Type.ime()
                ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder()
                    .setVisible(type, height > 0).setInsets(type, Insets.of(0, 0, 0, height)).build())
            }
            compose.waitForIdle()
        }
        keyboard(view.height / 3)
        assertTrue(settings.assertIsDisplayed().getUnclippedBoundsInRoot().bottom < fixed.bottom)
        keyboard(0)
        // 在底下的发送按钮范围内点遮罩，关闭抽屉且不能误发送。
        val send = compose.onNodeWithTag("agent:send").fetchSemanticsNode().boundsInRoot
        val scrim = compose.onNodeWithTag("agent:scrim")
        val touch = Offset(send.right - 6f, send.center.y)
        val shade = scrim.fetchSemanticsNode().boundsInRoot
        assertTrue(shade.contains(touch))
        scrim.performTouchInput { click(touch - shade.topLeft) }
        awaitDrawerClosed()
        compose.field("agent:input").assertTextContains("只保留为草稿")
        tap("agent:drawer")
        compose.runOnIdle { page.requireActivity().onBackPressedDispatcher.onBackPressed() }
        awaitDrawerClosed()
        assertEquals(0, backCount)
        tap("agent:drawer")
        tap("agent:settings")
        awaitDrawerClosed()
        assertEquals(R.id.aiConfigPage, destination)
        tap("agent:top-new")
        waitUntil { exists("agent:input") && !exists("agent:scrim") }
        val after = drive { AgentSessions.access { list() } }
        assertEquals(rows, after.drop(1))
        compose.field("agent:input").assert(!hasText("只保留为草稿", substring = true))
        if (!asTab) {
            tap(BackTopBarTags.BACK)
            assertEquals(1, backCount)
        }
        assertEquals(0, license.requestCount)
    }

    @Test fun sessionControlsSelectRenameAndDeleteWithoutSendingOtherConversations() {
        val page = open()
        ask("甲的提问", "回答甲")
        sentMessages()
        tap("agent:drawer")
        val first = drive { AgentSessions.access { list().single() } }
        tap("agent:rename:${first.id}")
        compose.field("agent:session-name").performTextReplacement("取消修改")
        compose.runOnIdle { page.requireActivity().onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("agent:session:${first.id}").assertIsSelected().assertTextContains("甲的提问")
        tap("agent:rename:${first.id}")
        compose.field("agent:session-name").performTextReplacement("季度预算")
        tap("agent:session-save")
        awaitDrawerClosed()
        tap("agent:drawer")
        waitUntil { exists("agent:session:${first.id}") }
        compose.onNodeWithTag("agent:session:${first.id}").assertTextContains("季度预算")
        tap("agent:new")
        awaitDrawerClosed()
        ask("乙的提问", "回答乙")
        assertEquals(listOf("乙的提问"), sentMessages())
        tap("agent:drawer")
        tap("agent:session:${first.id}")
        awaitDrawerClosed()
        compose.onNodeWithText("回答甲").assertIsDisplayed()
        compose.onNodeWithText("回答乙").assertDoesNotExist()
        ask("继续甲", "下个月的预算")
        assertEquals(listOf("甲的提问", "回答甲", "继续甲"), sentMessages())
        tap("agent:drawer")
        tap("agent:delete:${first.id}")
        tap(ConfirmTags.CANCEL)
        compose.onNodeWithTag("agent:session:${first.id}").assertIsSelected()
        assertTrue(app.filesDir.resolve("agent_sessions/${first.id}.json").exists())
        tap("agent:delete:${first.id}")
        tap(ConfirmTags.OK)
        awaitDrawerClosed()
        assertFalse(app.filesDir.resolve("agent_sessions/${first.id}.json").exists())
        val remaining = drive { AgentSessions.access { list().single() } }
        tap("agent:drawer")
        waitUntil { exists("agent:session:${remaining.id}") }
        compose.onNodeWithTag("agent:session:${remaining.id}").assertIsSelected()
        compose.onNodeWithTag("agent:session:${first.id}").assertDoesNotExist()
        tap("agent:session:${remaining.id}")
        awaitDrawerClosed()
        compose.onNodeWithText("回答乙").assertIsDisplayed()
        clearCurrentConversation()
        val cleared = drive { AgentSessions.access { read(list().single()) } }
        assertTrue(cleared.messages.isEmpty() && cleared.summary.isBlank() && cleared.info.title.isBlank())
    }

    /** 重建 VM 只读磁盘会话，不保留内存里的执行器或撤销令牌。 */
    private fun restartingChat(): () -> AgentChatViewModel {
        val current = mutableStateOf(AgentChatViewModel())
        compose.setContent {
            val vm = current.value
            key(vm) {
                LaunchedEffect(vm) { vm.refresh("") }
                TestTheme { AgentChatScreen(vm, null) {} }
            }
        }
        waitUntil { current.value.model == "custom-m" }
        return {
            waitUntil { current.value.canManageSessions }
            compose.runOnIdle { current.value = AgentChatViewModel() }
            waitUntil { exists("agent:input") && current.value.model == "custom-m" && !current.value.loadingSession }
            current.value
        }
    }

    @Test fun ruleSelectionSurvivesReopeningAppliedAuditAndUndoStayInSync() {
        val restart = restartingChat()
        sendProposal()
        click("agent:select:2")
        val vm = restart()
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        compose.onNodeWithTag("agent:apply").assertIsEnabled().assertTextContains(app.getString(R.string.agent_apply, 1))
        val original = vm.active
        compose.runOnIdle { vm.newSession() }
        waitUntil { vm.active != original && vm.canManageSessions }
        compose.runOnIdle { vm.selectSession(original) }
        waitUntil { enabled("agent:apply") && vm.canManageSessions }
        compose.onNodeWithTag("agent:select:2").assertIsOff()
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        val audit = drive { db.ruleChangeAuditDao().list().single() }
        assertEquals("银联", drive { db.assetsMapDao().list().single().name })
        val applied = restart().turns.single()
        assertEquals(audit.id, applied.ruleCard!!.applied?.auditId)
        compose.onNodeWithTag("agent:apply").assertDoesNotExist()
        compose.onNodeWithTag("agent:undo").assertIsEnabled()
        // 另一界面通过历史记录撤销，本会话仍保存「已应用」的旧值。
        drive { org.ezbook.server.agent.RuleChangeExecutor().rollback(audit.id) }
        assertTrue(restart().turns.single().ruleCard!!.undone)
        compose.onNodeWithTag("agent:undone").assertExists()
        compose.onNodeWithTag("agent:undo").assertDoesNotExist()
        assertEquals(1, license.requestCount)
    }

    @Test fun changedDirectoryRestoresThePreviewButCannotApplyIt() {
        val restart = restartingChat()
        sendProposal()
        drive { db.assetsMapDao().insert(org.ezbook.server.db.model.AssetsMapModel().apply {
            name = "银联"
            mapName = "其他账户"
        }) }
        val vm = restart()
        compose.onNodeWithText("映射测试").assertExists()
        compose.onNodeWithTag("agent:expired").assertExists()
        compose.onNodeWithTag("agent:select:1").assertIsNotEnabled()
        compose.onNodeWithTag("agent:apply").assertDoesNotExist()
        compose.runOnIdle { vm.apply(vm.turns.single()) }
        assertTrue(drive { db.ruleChangeAuditDao().list().isEmpty() })
        assertEquals("其他账户", drive { db.assetsMapDao().list().single().mapName })
        assertEquals(1, license.requestCount)
    }

    @Test fun restoredCardsWithOverlappingIdsAreIndependentAndWritesStayReadOnlyAfterExecution() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val original = existingBill()
        val restart = restartingChat()
        val rule = """{"summary":"补齐映射","operations":[{"type":"UPSERT_ASSET_MAP","name":"云闪付","mapName":"现金"}]}"""
        val write = """{"summary":"检查账单","operations":[$addBill,{"action":"delete_bill","id":"${original.id}"}]}"""
        fun call(id: Int, name: String, arguments: String) =
            """{"id":"t$id","type":"function","function":{"name":"$name","arguments":${Gson().toJson(arguments)}}}"""
        fun step(text: String, vararg calls: String) = MockResponse().setBody(
            """{"choices":[{"message":{"content":"$text","tool_calls":[${calls.joinToString()}]}}]}""")
        license.enqueue(step("先检查待办。", call(1, "search_buffer_pending", "{}")))
        license.enqueue(step("再检查账户。", call(2, "list_catalog", "{}")))
        license.enqueue(step("请分别核对两项操作。", call(3, "propose_ledger_writes", write),
            call(4, "propose_rule_changes", rule)))
        compose.field("agent:input").performTextInput("处理账单并补齐映射")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { enabled("agent:apply") && enabled("agent:write:execute") }
        compose.onNodeWithTag("agent:select:1").assertIsOn()
        compose.onNodeWithTag("agent:write:select:1").assertIsOff()
        click("agent:select:1")
        click("agent:write:select:1")
        val restored = restart().turns.single()
        assertEquals("请分别核对两项操作。", restored.text)
        compose.onNodeWithText(app.getString(R.string.agent_trace_count, 4)).assertExists()
        assertEquals("先检查待办。\n\n再检查账户。", restored.thinking)
        compose.onNodeWithText("先检查待办。", substring = true).assertDoesNotExist()
        click("agent:thinking")
        assertEquals(listOf(
            TraceStep.Thought("先检查待办。"),
            TraceStep.Tool(1, TraceTool.BUFFER_PENDING, ToolStatus.DONE),
            TraceStep.Thought("再检查账户。"),
            TraceStep.Tool(2, TraceTool.CATALOG, ToolStatus.DONE),
            TraceStep.Tool(3, TraceTool.WRITE_PLAN, ToolStatus.DONE),
            TraceStep.Tool(4, TraceTool.RULE_PLAN, ToolStatus.DONE),
        ), restored.trace)
        compose.onNodeWithText("先检查待办。").assertExists()
        compose.onNodeWithText("再检查账户。").assertExists()
        (1..4).forEach { compose.onNodeWithTag("agent:trace:tool:$it").assertExists() }
        compose.onNodeWithTag("agent:select:1").assertIsOff()
        compose.onNodeWithTag("agent:write:select:1").assertIsOn()
        click("agent:write:select:1")
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:0") }
        click("agent:select:1")
        click("agent:apply")
        waitUntil { enabled("agent:undo") }
        val vm = restart()
        compose.onNodeWithTag("agent:write:status:0").assertExists()
        compose.onNodeWithTag("agent:write:select:0").assertDoesNotExist()
        compose.onNodeWithTag("agent:write:undo:0").assertDoesNotExist()
        compose.onNodeWithTag("agent:write:select:1").assertIsOff()
        compose.onNodeWithTag("agent:undo").assertIsEnabled()
        assertEquals("云闪付", drive { db.assetsMapDao().list().single().name })
        // 重开后还能执行原先未选择的第二项，第一项绝不能再执行。
        click("agent:write:select:1")
        click("agent:write:execute")
        waitUntil { enabled("agent:write:undo:1") && vm.canManageSessions }
        val rows = drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) }
        assertEquals("示例新增", rows.single().remark)
        assertEquals(2, restart().turns.single().writeCard!!.states.values.count { it.done })
        compose.onNodeWithTag("agent:write:execute").assertDoesNotExist()
        assertEquals(3, license.requestCount)
    }

    @Test fun restoredDeleteRechecksOriginalBillOnConfirmation() {
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val original = existingBill()
        val restart = restartingChat()
        proposeWrites(addBill, """{"action":"delete_bill","id":"${original.id}"}""")
        click("agent:write:select:0")
        click("agent:write:select:1")
        val vm = restart()
        val changed = original.copy(money = 45.0)
        drive { db.billInfoDao().update(changed) }
        click("agent:write:execute")
        waitUntil { exists("agent:write:status:1") && vm.canManageSessions }
        assertFalse(vm.turns.single().writeCard!!.states.getValue(1).done)
        assertEquals(changed, drive { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).single() })
    }

    @Test fun coldRestoreKeepsSummaryAndOnlyReplaysCompleteUncompressedPairs() {
        val current = mutableStateOf(AgentChatViewModel())
        compose.setContent {
            val vm = current.value
            key(vm) {
                LaunchedEffect(vm) { vm.refresh("") }
                TestTheme { AgentChatScreen(vm, null) {} }
            }
        }
        waitUntil { current.value.model == "custom-m" }
        sendProposal()
        waitUntil { exists("agent:send") }
        sentMessages()
        ask("普通问题", "普通答复")
        sentMessages()
        license.enqueue(answer("账户：现金，用于早饭"))
        tap("agent:compact")
        waitUntil { exists("agent:summary") && exists("agent:send") }
        sentMessages()
        val dir = app.filesDir.resolve("agent_sessions")
        val snapshot = drive { AgentSessions.access { read(list().single()) } }
        assertEquals(1, snapshot.compacted)
        assertEquals("账户：现金，用于早饭", snapshot.summary)
        val raw = dir.listFiles()!!.joinToString { it.readText() }
        assertTrue("UPSERT_ASSET_MAP" in raw && "仅测试推理块" in raw && "离线卡" in raw)
        assertFalse("propose_rule_changes" in raw || "tool_calls" in raw || "test-agent-" in raw)
        compose.runOnIdle { current.value = AgentChatViewModel() }
        waitUntil { current.value.model == "custom-m" }
        showSummary(1)
        tap("agent:summary")
        compose.onNodeWithText(snapshot.summary).assertExists()
        compose.onNodeWithText("映射测试").assertExists()
        compose.onNodeWithTag("agent:apply").assertIsEnabled()
        compose.onNodeWithText("仅测试推理块").assertDoesNotExist()
        click("agent:thinking")
        compose.onNodeWithText("仅测试推理块").assertExists()
        assertEquals(3, license.requestCount)
        ask("追问", "答复")
        val sent = sentMessages()
        assertTrue(snapshot.summary in sent.first())
        assertEquals(listOf("普通问题", "普通答复", "追问"), sent.withoutSummary())
    }

    @Test fun trimAndClearNeverRecycleChatTurnIdentity() {
        val vm = AgentChatViewModel()
        val ids = List(42) {
            val turn = ChatTurn("重复问题").apply { text = "回复$it"; finish() }
            vm.turns.add(turn)
            turn.id
        }
        assertTrue(ids.zipWithNext().all { (a, b) -> b > a })
        compose.setContent { TestTheme { AgentChatScreen(vm, null) {} } }
        ask("继续提问", "已收到")
        val expected = (0 until 42).flatMap { listOf("重复问题", "回复$it") } + "继续提问"
        assertEquals(expected, sentMessages())
        assertEquals(43, vm.turns.size)
        compose.onNodeWithTag("agent:list").performScrollToNode(hasText("回复0"))
        compose.onNodeWithText("回复0").assertIsDisplayed()
        clearCurrentConversation()
        assertTrue(vm.turns.isEmpty())
        assertTrue(ChatTurn("重复问题").id > ids.last())
    }

    @Test fun reactReplacesItsStreamingPreviewWithTheAuthoritativeReply() {
        PrefManager.agentToolMode = "react"
        open()
        val answer = """{"action":"final","answer":"一段示例"}"""
        for ((response, visible) in listOf(answer to "一段示例", "$answer 之后是解释" to "$answer 之后是解释")) {
            val stream = response.chunked(3).joinToString("") {
                """data: {"choices":[{"delta":{"content":${Gson().toJson(it)}}}]}""" + "\n\n"
            }
            license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(stream + "data: [DONE]\n\n"))
            example(AgentSkill.RECONCILE_AND_AUDIT)
            compose.onNodeWithTag("agent:send").performClick()
            waitUntil { exists("agent:send") && compose.onAllNodesWithText(visible).fetchSemanticsNodes().size == 1 }
            clearCurrentConversation()
        }
        assertEquals(2, license.requestCount)
    }

    @Test fun failedToolAndRecoveryAreOrderedAndPrivateAfterReopening() {
        val restart = restartingChat()
        PrefManager.agentThinkingEnabled = true
        fun checkTool(thought: String, args: String) {
            // 两步故意复用上游的调用 ID，第二次用修正后的参数重试。
            val call = """{"id":"same-id","type":"function","function":{"name":"list_catalog","arguments":${Gson().toJson(args)}}}"""
            license.enqueue(MockResponse().setBody(
                """{"choices":[{"message":{"reasoning_content":"$thought","tool_calls":[$call]}}]}"""))
        }
        checkTool("先核对目录。", "无效参数")
        checkTool("再查一次。", """{"keyword":"仅作查询的内部条件"}""")
        ask("有哪些可选分类", "请从已有分类中选择。")
        compose.onNodeWithTag("agent:trace:tool:1").assertDoesNotExist()
        val turn = restart().turns.single()
        assertEquals(listOf(
            TraceStep.Thought("先核对目录。"),
            TraceStep.Tool(1, TraceTool.CATALOG, ToolStatus.FAILED),
            TraceStep.Thought("再查一次。"),
            TraceStep.Tool(2, TraceTool.CATALOG, ToolStatus.DONE),
        ), turn.trace)
        assertEquals("请从已有分类中选择。", turn.pair?.answer)
        compose.onNodeWithText("再查一次。").assertDoesNotExist()
        click("agent:thinking")
        val bounds = listOf(
            compose.onNodeWithText("先核对目录。"), compose.onNodeWithTag("agent:trace:tool:1"),
            compose.onNodeWithText("再查一次。"), compose.onNodeWithTag("agent:trace:tool:2"),
        ).map { it.getUnclippedBoundsInRoot() }
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        val disk = app.filesDir.resolve("agent_sessions").listFiles()!!.joinToString { it.readText() }
        for (secret in listOf("list_catalog", "same-id", "无效参数", "仅作查询的内部条件", "tool_calls", "test-agent-")) {
            assertFalse(secret in disk)
        }
    }

    @Test fun reopeningAfterReasoningOnlyFailurePreservesThinkingAndExactErrorWithoutPollutingContext() {
        PrefManager.agentThinkingEnabled = true
        val current = mutableStateOf(AgentChatViewModel())
        compose.setContent {
            val vm = current.value
            key(vm) {
                LaunchedEffect(vm) { vm.refresh("") }
                TestTheme { AgentChatScreen(vm, null) {} }
            }
        }
        waitUntil { enabled("agent:model") && current.value.model == "custom-m" && current.value.turns.isEmpty() }

        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            """data: {"choices":[{"delta":{"reasoning_content":"先核对两笔同账户转账"}}]}""" + "\n\n" +
                """data: {"choices":[{"delta":{"reasoning_content":"\n"}}]}""" + "\n\n" +
                """data: {"choices":[{"delta":{"reasoning_content":"准备生成忽略规则"}}]}""" + "\n\n" +
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n" +
                "data: [DONE]\n\n"
        ))
        compose.field("agent:input").performTextInput("自己转自己能否忽略")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:send") && license.requestCount == 1 }
        assertEquals(listOf("自己转自己能否忽略"), sentMessages())
        val expectedError = app.getString(R.string.ai_failure_empty_reasoning)
        compose.onNodeWithText(expectedError).assertIsDisplayed()
        compose.onNodeWithTag("agent:thinking").assertIsDisplayed()

        // 离开再重进会话：思考过程与真实失败原因必须保留，且仍不进入后续上下文。
        compose.runOnIdle { current.value = AgentChatViewModel() }
        waitUntil {
            current.value.model == "custom-m" && current.value.turns.size == 1 &&
                compose.onAllNodesWithText(expectedError).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(app.getString(R.string.agent_interrupted)).assertDoesNotExist()
        click("agent:thinking")
        compose.onNodeWithText("先核对两笔同账户转账\n准备生成忽略规则").assertIsDisplayed()

        ask("换个简单问题", "好的")
        assertEquals(listOf("换个简单问题"), sentMessages())
        compose.onNodeWithTag("agent:retry").assertDoesNotExist()
    }

    @Test fun retryReRunsFailedTurnInPlaceAfterReopenAndJoinsSubsequentContext() {
        PrefManager.agentThinkingEnabled = true
        val current = mutableStateOf(AgentChatViewModel())
        compose.setContent {
            val vm = current.value
            key(vm) {
                LaunchedEffect(vm) { vm.refresh("") }
                TestTheme { AgentChatScreen(vm, null) {} }
            }
        }
        waitUntil { enabled("agent:model") && current.value.model == "custom-m" && current.value.turns.isEmpty() }

        // 首次失败：返回仅思考过程 -> 显示失败原因和重试按钮。
        license.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            """data: {"choices":[{"delta":{"reasoning_content":"尝试分析转账规则"}}]}""" + "\n\n" +
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" + "\n\n" +
                "data: [DONE]\n\n"
        ))
        compose.field("agent:input").performTextInput("忽略自己转自己")
        compose.onNodeWithTag("agent:send").performClick()
        waitUntil { exists("agent:retry") && exists("agent:send") }
        assertEquals(listOf("忽略自己转自己"), sentMessages())

        // 离开重进会话后仍可直接点击重试，原地重发而不复制用户气泡。
        compose.runOnIdle { current.value = AgentChatViewModel() }
        waitUntil { current.value.model == "custom-m" && exists("agent:retry") }
        license.enqueue(answer("可以添加一条忽略规则"))
        click("agent:retry")
        waitUntil {
            exists("agent:send") &&
                compose.onAllNodesWithText("可以添加一条忽略规则").fetchSemanticsNodes().size == 1
        }
        assertEquals(1, current.value.turns.size)
        assertEquals(listOf("忽略自己转自己"), sentMessages())
        compose.onNodeWithTag("agent:retry").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.ai_failure_empty_reasoning)).assertDoesNotExist()

        // 重试成功后，本轮问答正常进入后续对话上下文，且磁盘持久化清除旧错误码。
        val saved = drive { AgentSessions.access { read(list().single()) } }
        assertEquals("可以添加一条忽略规则", saved.messages.single().answer)
        assertNull(saved.messages.single().errorCode)
        assertTrue(saved.messages.single().trace.isEmpty())
        compose.onNodeWithTag("agent:thinking").assertDoesNotExist()
        ask("再确认一下", "已确认")
        assertEquals(listOf("忽略自己转自己", "可以添加一条忽略规则", "再确认一下"), sentMessages())
    }
}
