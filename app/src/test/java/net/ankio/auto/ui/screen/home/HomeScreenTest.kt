package net.ankio.auto.ui.screen.home

import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.google.gson.Gson
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.api.LocalAppNavigator
import net.ankio.auto.ui.api.findComponentActivity
import net.ankio.auto.ui.nav.ComposeNavigator
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.CategoryPage
import net.ankio.auto.ui.page.MappingPage
import net.ankio.auto.ui.page.RuleManagePage
import net.ankio.auto.ui.screen.agent.AgentChatViewModel
import net.ankio.auto.ui.screen.agent.AgentSessions
import net.ankio.auto.ui.screen.agent.AgentSkill
import net.ankio.auto.ui.screen.aisummary.AiSummaryTags
import net.ankio.auto.ui.screen.assetmap.AssetMapTags
import net.ankio.auto.ui.screen.category.CategoryTags
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.ui.screen.common.EmptyStateTags
import net.ankio.auto.ui.screen.data.DataTags
import net.ankio.auto.ui.screen.datafilter.DataFilterTags
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardTags
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.mapping.MappingTags
import net.ankio.auto.ui.screen.remark.RemarkFormatTags
import net.ankio.auto.ui.screen.rule.LOCAL_RULES
import net.ankio.auto.ui.screen.rule.RuleTags
import net.ankio.auto.ui.screen.rule.rule
import net.ankio.auto.ui.screen.setting.SettingTags
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.constant.AnalysisTaskStatus
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class HomeScreenTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private lateinit var nav: NavHostController
    private lateinit var view: View
    private val navigator = ComposeNavigator { nav }

    private fun openTabs() {
        PrefManager.helpDocumentationOpened = true
        PrefManager.saveAiProfile(AiModelProfile("tab", "Tab", AiProtocol.OPENAI_CHAT,
            license.url("/v1").toString(), "tab-model"), "synthetic")
        compose.setContent {
            TestTheme {
                view = LocalView.current
                nav = rememberNavController()
                CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(nav) }
            }
        }
    }

    private fun select(tab: HomeTabs) {
        compose.onNode(hasText(app.getString(tab.titleResId)) and hasAnyAncestor(hasTestTag("home:tabs"))).performClick()
        if (tab == HomeTabs.AI) await { compose.onAllNodesWithTag("agent:input").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun await(check: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }

    @Test fun overviewTaskAndDetailOpenTheCorrectBottomTabAndReuseOnlyTheRequestedMonth() {
        PrefManager.featureAiAvailable = true
        PrefManager.aiMonthlySummary = true
        val month = YearMonth.now()
        val previous = month.minusMonths(1)
        fun start(m: YearMonth) = m.atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val taskId = drive {
            BillAPI.put(BillInfoModel(time = start(month), state = BillState.Synced, type = BillType.Expend, money = 42.55))
            BillAPI.put(BillInfoModel(time = start(previous), state = BillState.Synced, type = BillType.Income, money = 507.0))
            db.analysisTaskDao().insert(AnalysisTaskModel().apply {
                title = "上月收支"
                startTime = start(previous)
                endTime = start(month) - 1
                status = AnalysisTaskStatus.COMPLETED
                resultHtml = """{"healthScore":83,"headerDescription":"报告样例正文"}"""
            })
        }
        openTabs()
        val tabs = compose.runOnIdle { nav.currentBackStackEntry!! }
        fun period(m: YearMonth, amount: String) {
            await {
                compose.onAllNodes(hasTestTag("agent:period") and hasText(m.atDay(1).toString(), substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("agent:period").assertIsDisplayed().assertTextContains(m.atDay(1).toString(), true)
                .assertTextContains(m.atEndOfMonth().toString(), true).assertTextContains(amount, true)
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
            compose.onNodeWithTag("home:tabs").assertIsDisplayed()
            compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        }
        compose.onNodeWithTag(MonthlyCardTags.ANALYZE).performScrollTo().performClick()
        period(month, "42.55")
        assertEquals(0, license.requestCount)

        compose.runOnIdle { navigator.navigate(R.id.aiSummaryPage) }
        val shortcut = "ai_summary:analyze:$taskId"
        await { compose.onAllNodesWithTag(shortcut).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(shortcut).performClick()
        period(previous, "507.00")
        assertEquals(0, license.requestCount)
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"上月收入分析"}}]}"""))
        compose.field("agent:input").performTextInput("其中哪些是固定收入？")
        compose.onNodeWithTag("agent:send").performClick()
        await { compose.onAllNodesWithText("上月收入分析").fetchSemanticsNodes().isNotEmpty() }
        val sent = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue(previous.atDay(1).toString() in sent && "507.00" in sent && "固定收入" in sent)
        assertFalse("报告样例正文" in sent || "42.55" in sent)

        select(HomeTabs.HOME)
        compose.onNodeWithTag(MonthlyCardTags.ANALYZE).performScrollTo().performClick()
        period(month, "42.55")
        compose.onNodeWithText("上月收入分析").assertDoesNotExist()
        compose.runOnIdle { navigator.navigate(R.id.aiSummaryPage) }
        await { compose.onAllNodesWithTag(AiSummaryTags.row(taskId)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(AiSummaryTags.row(taskId)).performClick()
        await { compose.onAllNodesWithTag("analysis:analyze").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("analysis:analyze").performClick()
        period(previous, "507.00")
        compose.onNodeWithTag("agent:list").performScrollToNode(hasText("上月收入分析"))
        compose.onNodeWithText("上月收入分析").assertIsDisplayed()
        assertEquals(2, drive { AgentSessions.access { list().size } })
        assertEquals(1, license.requestCount)
    }

    @Test fun monthlyShortcutStopsAnOldTurnAndStartsWithOnlyTheNewPeriod() {
        openTabs()
        select(HomeTabs.AI)
        license.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        compose.field("agent:input").performTextInput("以前的通勤预算")
        compose.onNodeWithTag("agent:send").performClick()
        await { license.requestCount == 1 }
        assertNotNull(license.takeRequest(1, TimeUnit.SECONDS))
        select(HomeTabs.HOME)
        compose.onNodeWithTag(MonthlyCardTags.ANALYZE).performScrollTo().performClick()
        await { compose.onAllNodesWithTag("agent:period").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("以前的通勤预算").assertDoesNotExist()
        assertEquals(1, license.requestCount)
        val prior = drive { AgentSessions.access { read(list().single { it.period.isEmpty() }) } }
        assertEquals("以前的通勤预算", prior.messages.single().question)
        assertNull(prior.messages.single().answer)

        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"当月分析"}}]}"""))
        val prompt = app.getString(R.string.agent_period_suggestions)
        compose.onNodeWithTag("agent:list").performScrollToNode(hasText(prompt))
        compose.onNodeWithText(prompt).performScrollTo().assertIsDisplayed().performClick()
        compose.field("agent:input").assertTextContains(prompt)
        compose.onNodeWithTag("agent:send").performClick()
        await { compose.onAllNodesWithText("当月分析").fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithTag("agent:send").fetchSemanticsNodes().isNotEmpty() }
        val sent = requireNotNull(license.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
        assertTrue(YearMonth.now().atDay(1).toString() in sent && prompt in sent)
        assertFalse("以前的通勤预算" in sent)
    }

    @Test fun tabsShareOneEntryAndReturnToSelectionAfterPageSlide() {
        openTabs()
        val tabs = compose.runOnIdle { nav.currentBackStackEntry!! }
        assertEquals(NavRegistry.TABS, tabs.destination.route)
        for (tab in HomeTabs.entries) {
            select(tab)
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
        compose.runOnIdle { navigator.navigate(R.id.recordingPreferencePage, null) }
        compose.runOnIdle { assertEquals(NavRegistry.PAGE, nav.currentDestination?.route) }
        compose.runOnIdle { navigator.back() }
        compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }
        compose.onNodeWithTag(SettingTags.PURCHASE).assertExists()
    }

    @Test fun aiTabAndMappingChatKeepSeparateDraftsAndBackBehavior() {
        openTabs()
        select(HomeTabs.AI)
        val title = app.getString(R.string.agent_title)
        compose.onNodeWithTag(DesignTags.PAGE_TITLE).assertTextEquals(title)
        compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        compose.onNodeWithTag("agent:clear").assertIsNotEnabled()
        compose.onNodeWithTag("agent:history").assertDoesNotExist()
        compose.onNodeWithTag("agent:drawer").performClick()
        compose.onNodeWithTag("agent:history").assertIsDisplayed().assertHasClickAction()
        compose.runOnIdle { view.context.findComponentActivity().onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("agent:session-list").assertDoesNotExist()
        compose.field("agent:input").performTextInput("保留这个草稿")
        compose.runOnIdle { navigator.navigate(R.id.mappingPage, MappingPage.args(MappingTab.Category)) }
        compose.onNodeWithText(app.getString(R.string.agent_tune)).performClick()
        compose.runOnIdle { assertEquals(R.id.aiAssistantChatPage, nav.currentBackStackEntry!!.arguments!!.getInt("dest")) }
        compose.onNodeWithTag("home:tabs").assertDoesNotExist()
        compose.onNodeWithTag(BackTopBarTags.TITLE).assertTextEquals(title)
        compose.onNodeWithTag("agent:drawer").assertIsDisplayed().assertHasClickAction()
        compose.field("agent:input").assertTextContains(app.getString(R.string.agent_mapping_prompt,
            app.getString(MappingTab.Category.title)))
        compose.onNodeWithTag("agent:clear").performClick()
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        compose.field("agent:input").assertTextContains(app.getString(R.string.agent_mapping_prompt,
            app.getString(MappingTab.Category.title)))
        compose.onNodeWithTag("agent:clear").performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        compose.onNodeWithTag("agent:clear").assertIsNotEnabled()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.onNodeWithText(app.getString(R.string.agent_tune)).assertExists()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.onNodeWithTag(BackTopBarTags.BACK).assertDoesNotExist()
        compose.field("agent:input").assertTextContains("保留这个草稿")
        assertEquals(0, license.requestCount)
    }

    @Test fun selectedRecognitionRuleAppOpensAnEditableQuestionAndPreservesTheTabDraft() {
        val pkg = "com.tencent.mm"
        drive { db.ruleDao().insert(rule(1, pkg, "system")) }
        openTabs()
        select(HomeTabs.AI)
        val draft = "下周的预算"
        compose.field("agent:input").performTextInput(draft)
        compose.runOnIdle { navigator.navigate(R.id.rulePage) }
        await { compose.onAllNodesWithTag(RuleTags.app(pkg)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(RuleTags.app(pkg)).performClick()
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(R.id.aiAssistantChatPage, nav.currentBackStackEntry!!.arguments!!.getInt("dest")) }
        compose.field("agent:input").assertTextContains(app.getString(R.string.agent_rule_prompt,
            app.getString(R.string.recognition_rules_cloud), app.getString(R.string.rule_app_wechat)))
            .performTextReplacement("只看通知规则")
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertIsDisplayed()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.field("agent:input").assertTextContains(draft)
        assertEquals(0, license.requestCount)
    }

    @Test fun categoryRulesUseTheSameQuestionFromBothThePageAndTheMappingTab() {
        openTabs()
        select(HomeTabs.AI)
        val draft = "保留本周预算草稿"
        compose.field("agent:input").performTextInput(draft)
        val tab = MappingTab.CategoryRule
        val question = app.getString(R.string.agent_mapping_prompt, app.getString(tab.title))
        fun checkEntry(tag: String) {
            compose.onAllNodesWithText(app.getString(R.string.agent_tune)).assertCountEquals(1)
            compose.onNodeWithTag(tag).assertIsDisplayed().performClick()
            compose.field("agent:input").assertTextContains(question)
            compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
            compose.onNodeWithTag(tag).assertIsDisplayed()
            compose.onNodeWithTag(RuleTags.CONSOLIDATE).assertIsDisplayed().performClick()
            compose.field("agent:input").assertTextContains(app.getString(R.string.agent_consolidate_prompt))
                .performTextReplacement("仅合并重复条件")
            compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
            compose.onNodeWithTag(RuleTags.CONSOLIDATE).assertIsDisplayed()
            compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
            compose.field("agent:input").assertTextContains(draft)
        }
        compose.runOnIdle { navigator.navigate(R.id.rulePage, Bundle().apply { putInt(RuleManagePage.ARG_TAB, 1) }) }
        compose.onNodeWithTag(BackTopBarTags.TITLE).assertTextEquals(app.getString(tab.title))
        checkEntry(RuleTags.ASSISTANT)
        compose.runOnIdle { navigator.navigate(R.id.mappingPage, MappingPage.args(tab)) }
        compose.onNodeWithTag(BackTopBarTags.TITLE).assertTextEquals(app.getString(R.string.mapping_and_rules))
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertDoesNotExist()
        checkEntry(MappingTags.ASSISTANT)
        assertEquals(0, license.requestCount)
    }

    private fun openSkillEntry(tag: String, skill: AgentSkill, sampleId: Long = 0L) {
        await { compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val button = compose.onNodeWithTag(tag)
        if (!button.isDisplayed()) button.performScrollTo()
        button.assertIsDisplayed().performClick()
        compose.runOnIdle {
            val entry = nav.currentBackStackEntry!!
            assertEquals(R.id.aiAssistantChatPage, entry.arguments!!.getInt("dest"))
            val args = requireNotNull(entry.savedStateHandle.get<Bundle>(NavRegistry.ARGS_KEY))
            assertEquals(skill.id, args.getString("skill"))
            assertEquals(sampleId, args.getLong("appDataId"))
            assertEquals(if (sampleId > 0) setOf("skill", "appDataId") else setOf("skill"), args.keySet())
        }
        val prompt = skill.prompt(app, sampleId)
        await { compose.onAllNodesWithTag("agent:input").fetchSemanticsNodes().isNotEmpty() }
        compose.field("agent:input").assertTextContains(prompt).performTextReplacement("仅检查样例")
        compose.onNodeWithTag("agent:send").assertIsEnabled()
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        assertEquals(0, license.requestCount)
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    @Test fun rawDataAndLocalRuleEntriesKeepTheOriginalSessionAndTabDraft() {
        val sample = drive {
            db.dataDao().insert(AppDataModel().apply {
                app = "example.capture"
                time = System.currentTimeMillis()
                data = "合成报文不进草稿"
            })
        }
        openTabs()
        select(HomeTabs.AI)
        compose.field("agent:input").performTextInput("底栏独立草稿")
        val original = drive { AgentSessions.access { list() } }
        compose.runOnIdle { navigator.navigate(R.id.dataPage) }
        val question = AgentSkill.WRITE_LOCAL_RULE.prompt(app, sample)
        assertTrue("search_raw_data(id=$sample)" in question && "action=ignore" in question)
        assertFalse("合成报文不进草稿" in question)
        openSkillEntry(DataTags.agent(sample), AgentSkill.WRITE_LOCAL_RULE, sample)
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.runOnIdle { navigator.navigate(R.id.rulePage) }
        compose.onNodeWithTag(RuleTags.WRITE).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.chip("creator$LOCAL_RULES")).performClick()
        openSkillEntry(EmptyStateTags.ACTION, AgentSkill.WRITE_LOCAL_RULE)
        openSkillEntry(RuleTags.WRITE, AgentSkill.WRITE_LOCAL_RULE)
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        compose.field("agent:input").assertTextContains("底栏独立草稿")
        assertEquals(original, drive { AgentSessions.access { list() } })
    }

    @Test fun ignoreBadgeAppearsOnlyForLocalIgnoreRules() {
        drive {
            db.ruleDao().insert(rule(1, "example.capture"))
            db.ruleDao().insert(rule(2, "example.capture").apply {
                struct = LocalRuleCompiler.toStruct(LocalRuleSpec(action = "ignore", regex = "sample"), "skipSample")
            })
        }
        openTabs()
        compose.runOnIdle { navigator.navigate(R.id.rulePage) }
        compose.onNodeWithTag(RuleTags.chip("creator$LOCAL_RULES")).performClick()
        await { compose.onAllNodesWithTag(RuleTags.details(1)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(RuleTags.ignore(2), useUnmergedTree = true)
            .assertIsDisplayed().assertTextEquals(app.getString(R.string.skill_ignore_badge))
        compose.onNodeWithTag(RuleTags.ignore(1), useUnmergedTree = true).assertDoesNotExist()
        openSkillEntry(RuleTags.WRITE, AgentSkill.WRITE_LOCAL_RULE)
    }

    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    @Test fun settingsMappingsAndBufferOpenTheRightSkillsWithSeparateDrafts() {
        PrefManager.featureAssetManage = true
        openTabs()
        select(HomeTabs.AI)
        compose.field("agent:input").performTextInput("This stays in the tab")
        fun check(dest: Int, tag: String, skill: AgentSkill, args: Bundle? = null) {
            compose.runOnIdle { navigator.navigate(dest, args) }
            openSkillEntry(tag, skill)
            compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
            compose.field("agent:input").assertTextContains("This stays in the tab")
        }
        check(R.id.dataFilterPage, DataFilterTags.AI, AgentSkill.BLOCK_FALSE_CAPTURE)
        check(R.id.remarkFormatPage, RemarkFormatTags.AI, AgentSkill.TUNE_REMARK_TEMPLATE)
        check(R.id.assetMapPage, AssetMapTags.AI, AgentSkill.FIX_UNMAPPED_ASSETS)
        check(R.id.mappingPage, AssetMapTags.AI, AgentSkill.FIX_UNMAPPED_ASSETS, MappingPage.args(MappingTab.Asset))
        check(R.id.categoryPage, CategoryTags.AI, AgentSkill.MIGRATE_CLEANUP_CATEGORY, Bundle().apply {
            putString(CategoryPage.ARG_BOOK_MODEL, Gson().toJson(BookNameModel().apply { name = "Example" }))
        })
        check(R.id.billBufferPage, "buffer:ai", AgentSkill.TRIAGE_BUFFER_PENDING)
    }

    @Test fun imeHidesOnlyTheAiBarAndReleasesTheSpaceWhenClosed() {
        openTabs()
        fun ime(height: Int) {
            compose.runOnIdle {
                val type = WindowInsetsCompat.Type.ime()
                ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder()
                    .setVisible(type, height > 0).setInsets(type, Insets.of(0, 0, 0, height)).build())
            }
            compose.waitForIdle()
        }
        val bar = compose.onNodeWithTag("home:tabs")
        ime(320)
        bar.assertIsDisplayed()
        ime(0)
        select(HomeTabs.AI)
        compose.field("agent:input").performTextInput("键盘切换")
        val original = compose.field("agent:input").getUnclippedBoundsInRoot().bottom
        ime(view.height / 3)
        bar.assertDoesNotExist()
        val raised = compose.field("agent:input").assertIsDisplayed().assertIsFocused().getUnclippedBoundsInRoot().bottom
        assertTrue(raised < original)
        ime(0)
        bar.assertIsDisplayed()
        compose.field("agent:input").assertTextContains("键盘切换")
        assertEquals(original, compose.field("agent:input").getUnclippedBoundsInRoot().bottom)
    }

    @Test fun compressedSummaryAndDraftSurviveLeavingTheTab() {
        openTabs()
        select(HomeTabs.AI)
        for (i in 1..2) {
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"回复$i"}}]}"""))
            compose.field("agent:input").performTextInput("草稿$i")
            compose.onNodeWithTag("agent:send").performClick()
            await { compose.onAllNodesWithText("回复$i").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("agent:send").fetchSemanticsNodes().isNotEmpty() }
        }
        compose.field("agent:input").performTextInput("下一步")
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"历史归纳"}}]}"""))
        compose.onNodeWithTag("agent:compact").assertIsEnabled().performClick()
        await { compose.onAllNodesWithTag("agent:summary").fetchSemanticsNodes().isNotEmpty() }
        select(HomeTabs.ORDER)
        select(HomeTabs.AI)
        compose.onNodeWithTag("agent:list").performScrollToNode(hasTestTag("agent:summary"))
        compose.onNodeWithTag("agent:summary").performClick()
        compose.onNodeWithText("历史归纳").assertIsDisplayed()
        compose.field("agent:input").assertTextContains("下一步")
        compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
        assertEquals(3, license.requestCount)
    }

    @Test fun answerStreamsWhileAwayAndSurvivesAllTabSwitches() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val delta = if (license.requestCount == 1) {
                    """{"content":"先看目录","tool_calls":[{"id":"one","function":{"name":"list_catalog","arguments":"{}"}}]}"""
                } else {
                    arrived.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    """{"content":"本月餐费最多。"}"""
                }
                val frame = """data: {"choices":[{"delta":$delta}]}"""
                val usage = """data: {"choices":[],"usage":{"prompt_tokens":30720,"completion_tokens":5}}"""
                return MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("$frame\n\n$usage\n\ndata: [DONE]\n\n")
            }
        }
        try {
            openTabs()
            select(HomeTabs.AI)
            compose.field("agent:input").performTextInput("开始分析")
            compose.onNodeWithTag("agent:send").performClick()
            await { arrived.count == 0L && compose.onAllNodesWithTag("agent:thinking").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("先看目录").assertIsDisplayed()
            compose.onNodeWithTag("agent:trace:tool:1").assertIsDisplayed()
            compose.onNodeWithTag("agent:compact").assertIsNotEnabled()
            select(HomeTabs.SETTING)
            compose.onNodeWithTag("agent:input").assertDoesNotExist()
            val vm = compose.runOnIdle {
                ViewModelProvider(view.context.findComponentActivity())["ai_tab", AgentChatViewModel::class.java]
            }
            assertTrue(vm.running)
            release.countDown()
            await { !vm.running }
            assertEquals("先看目录", vm.turns.single().thinking)
            assertEquals("本月餐费最多。", vm.turns.single().text)
            select(HomeTabs.HOME)
            select(HomeTabs.ORDER)
            select(HomeTabs.AI)
            compose.onNodeWithText("本月餐费最多。").assertIsDisplayed()
            compose.onNodeWithText("先看目录").assertDoesNotExist()
            compose.onNodeWithTag("agent:trace:tool:1").assertDoesNotExist()
            compose.onNodeWithTag("agent:thinking").performClick()
            compose.onNodeWithText("先看目录").assertIsDisplayed()
            compose.onNodeWithTag("agent:trace:tool:1").assertIsDisplayed()
            compose.onNodeWithTag("agent:usage").assertTextEquals("24% · 128K")
                .assertContentDescriptionEquals(app.getString(R.string.agent_context_usage_measured, "24% · 128K"))
            compose.onNodeWithTag("agent:send").assertExists()
            assertEquals(2, license.requestCount)
        } finally {
            release.countDown()
        }
    }
}
