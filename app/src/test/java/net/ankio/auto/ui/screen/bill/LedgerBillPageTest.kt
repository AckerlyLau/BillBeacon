package net.ankio.auto.ui.screen.bill

import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.BillPage
import net.ankio.auto.ui.screen.agent.AnalysisRequest
import net.ankio.auto.ui.screen.billeditor.BillEditorTags
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardContent
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardTags
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardViewModel
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LedgerBillPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private lateinit var ledger: LedgerTestServer
    private val remoteRow = SemanticsMatcher("remote bill") {
        it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("bill_row_-")
    }

    @Before fun prepare() {
        ToastUtils.init(app)
        ledger = LedgerTestServer(license)
        PrefManager.homePrivacyMode = false
        ledger.rows = """[{"id":"remote","time":${System.currentTimeMillis()},"type":"expense","amount":19.25,"category":"travel"}]"""
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun openPage() {
        val page = BillPage()
        compose.setContent { page.Render(null) }
    }

    private fun waitRemote() = await { compose.onAllNodes(remoteRow).fetchSemanticsNodes().size == 1 }

    private fun cacheLocal() = runBlocking {
        BillAPI.put(BillInfoModel(time = System.currentTimeMillis(), type = BillType.Expend, money = 88.0, state = BillState.Synced))
    }

    private fun mirror() = drive {
        db.externalBillDao().insert(org.ezbook.server.db.model.ExternalBillModel(
            source = "yimu_mcp", remoteId = "cached", type = "expense", money = 33.0,
            category = "cached category", time = System.currentTimeMillis()))
    }

    @Test fun badgeVisibilityIsIndependentAndDoesNotChangeTheBill() {
        val flags = BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET
        val row = bill(1).apply { flag = flags }
        val prefs = mutableStateOf(BillRowPrefs())
        compose.setContent { TestTheme { BillRow(row, prefs = prefs.value) } }
        val totals = compose.onNodeWithText(app.getString(R.string.bill_flag_not_count))
        val budget = compose.onNodeWithText(app.getString(R.string.bill_flag_not_budget))
        totals.assertIsDisplayed()
        budget.assertIsDisplayed()
        compose.runOnIdle { prefs.value = prefs.value.copy(flagNotCount = false) }
        totals.assertDoesNotExist()
        budget.assertIsDisplayed()
        compose.runOnIdle { prefs.value = prefs.value.copy(flagNotCount = true, flagNotBudget = false) }
        totals.assertIsDisplayed()
        budget.assertDoesNotExist()
        assertEquals(flags, row.flag)
    }

    @Test fun remoteTotalExclusionMatchesDayNetAndBudgetOnlyStillCounts() {
        PrefManager.baseCurrency = "CNY"
        val day = LocalDate.now()
        val noon = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        ledger.queryPage = """{"book_name":"示例账本","matched_count":2,"bills":[
            {"bill_id":101,"time":$noon,"type":"expense","amount":26,"category":"食品餐饮-午餐","not_into_total":true,"not_into_budget":true},
            {"bill_id":102,"time":$noon,"type":"expense","amount":9,"category":"交通","not_into_budget":true}
        ]}"""
        openPage()
        await { compose.onAllNodes(remoteRow).fetchSemanticsNodes().size == 2 }
        val excluded = app.getString(R.string.bill_flag_not_count)
        val outsideBudget = app.getString(R.string.bill_flag_not_budget)
        compose.onNode(remoteRow and hasText("食品餐饮 - 午餐")).assertIsDisplayed()
            .assertTextContains("示例账本").assertTextContains(excluded).assertTextContains(outsideBudget)
        compose.onNode(remoteRow and hasText("交通")).assertIsDisplayed()
            .assertTextContains("示例账本").assert(!hasText(excluded)).assertTextContains(outsideBudget)
        compose.onNode(hasText("-¥9.00") and hasAnyAncestor(hasTestTag(BillDayHeader.tag(day.toString())))).assertIsDisplayed()
        assertEquals(listOf("query_bills"), ledger.tools)
    }

    @Test fun monthlyCardUsesThisMonthAndHistoricalAnalysisUsesPeriodTotals() {
        PrefManager.baseCurrency = "CNY"
        ledger.overview = """{"income":135,"expense":114,"this_month":{"income":35,"expense":14}}"""
        compose.setContent {
            TestTheme { MonthlyCardContent(onNavigateToAiSummary = {}, onNavigateToStatistics = {}) }
        }
        await { compose.onAllNodesWithText("¥14.00").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(MonthlyCardTags.CARD).assertIsDisplayed()
            .assertTextContains("¥35.00").assertTextContains("¥14.00").assertTextContains("¥21.00")
        assertEquals(listOf("get_overview"), ledger.tools)
        assertTrue(ledger.statsArguments.keySet().all { it == "book" })

        val month = YearMonth.now().minusMonths(1)
        val summary = drive { AnalysisRequest.month(month).context() }
        val start = month.atDay(1).toString()
        val end = month.atEndOfMonth().toString()
        assertEquals(app.getString(R.string.agent_period_totals, "$start — $end", "CNY", "62.00", "9.00"), summary)
        assertEquals(listOf("get_overview", "get_time_stats"), ledger.tools)
        assertEquals(start, ledger.statsArguments["start_date"].asString)
        assertEquals(end, ledger.statsArguments["end_date"].asString)
        assertEquals("month", ledger.statsArguments["group_by"].asString)
    }

    @Test fun offlineLedgerIsReadOnlyAndDoesNotShowLocalHistory() {
        mirror()
        val cached = cacheLocal()
        ledger.unavailable = true
        openPage()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(app.getString(R.string.yimu_ledger_offline)).assertExists()
        compose.onNodeWithTag("bill.retry").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        compose.onNodeWithTag(BillTags.BUFFER).assertContentDescriptionEquals(app.getString(R.string.buffer_title))
        compose.onNodeWithTag("bill_row_$cached").assertDoesNotExist()
        compose.onNodeWithTag(BillTags.CLEAR).assertDoesNotExist()
        compose.onNode(remoteRow).performClick()
        compose.onNodeWithTag(BillEditorTags.SAVE).assertDoesNotExist()
        compose.onNode(remoteRow).performTouchInput { longClick() }
        compose.onNodeWithTag(ConfirmTags.OK).assertDoesNotExist()
        assertTrue(ledger.tools.isEmpty())
        ledger.unavailable = false
        compose.onNodeWithTag("bill.retry").performClick()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isEmpty() }
        waitRemote()
        compose.onNodeWithTag("bill.retry").assertDoesNotExist()
        compose.onNodeWithTag("bill_row_$cached").assertDoesNotExist()
        assertNotNull(runBlocking { BillAPI.get(cached) })
    }

    @Test fun monthlyRefreshKeepsTotalsAndAnalysisUntilSameSourceReturnsValidData() {
        val monthly = MonthlyCardViewModel()
        fun finish() = await { monthly.viewModelScope.coroutineContext.job.children.none() }
        monthly.refresh()
        finish()
        val analysis = drive { monthly.analysis.context() }
        fun assertRetained() {
            assertEquals(BillTool.formatAmount(35.0), monthly.incomeAmount)
            assertEquals(BillTool.formatAmount(14.0), monthly.expenseAmount)
            assertEquals(14f / 49f, monthly.spendingShare!!, 0.001f)
        }
        ledger.unavailable = true
        monthly.refresh()
        assertRetained()
        finish()
        assertRetained()
        assertEquals(analysis, drive { monthly.analysis.context() })

        ledger.unavailable = false
        ledger.overview = """{"this_month":{"income":0,"expense":0}}"""
        monthly.refresh()
        finish()
        assertEquals(BillTool.formatAmount(0.0), monthly.expenseAmount)
        assertNull(monthly.spendingShare)
    }

    @Test fun changedMonthlySourceDoesNotReusePreviousTotals() {
        val monthly = MonthlyCardViewModel()
        fun load() {
            monthly.refresh()
            await { monthly.expenseAmount == BillTool.formatAmount(14.0) }
        }
        load()
        PrefManager.baseCurrency = "USD"
        monthly.refresh()
        assertEquals("—", monthly.incomeAmount)
        load()
        PrefManager.yimuMcpUrl = license.url("/different").toString()
        monthly.refresh()
        assertEquals("—", monthly.expenseAmount)
        load()
        PrefManager.yimuMcpEnabled = false
        monthly.refresh()
        assertNull(monthly.spendingShare)
        await { monthly.viewModelScope.coroutineContext.job.children.none() }
    }

    private fun unavailableAnalysis(month: YearMonth) =
        app.getString(R.string.agent_period_unavailable, "${month.atDay(1)} — ${month.atEndOfMonth()}")

    @Test fun monthlyAnalysisDistinguishesUnavailableFromConfirmedZero() {
        val monthly = MonthlyCardViewModel()
        ledger.unavailable = true
        monthly.refresh()
        await { monthly.viewModelScope.coroutineContext.job.children.none() }
        assertEquals("—", monthly.expenseAmount)
        assertEquals(unavailableAnalysis(monthly.month), drive { monthly.analysis.context() })
        ledger.unavailable = false
        ledger.overview = """{"this_month":{"income":0,"expense":0}}"""
        monthly.refresh()
        await { monthly.expenseAmount == BillTool.formatAmount(0.0) }
        assertTrue(BillTool.formatAmount(0.0) in drive { monthly.analysis.context() })
    }

    @Test fun monthlyFallbackOnlyUsesMirrorsFromTheCurrentEndpoint() {
        fun load() = MonthlyCardViewModel().also { vm ->
            vm.refresh()
            await { vm.viewModelScope.coroutineContext.job.children.none() }
        }
        val period = YearMonth.now()
        fun loadWholeMonth() = drive {
            YiMuLedgerReader(PrefManager.yimuConfig()).listGrouped(year = period.year, month = period.monthValue)
        }
        drive { YiMuLedgerReader(PrefManager.yimuConfig()).recent() }
        ledger.unavailable = true
        assertEquals("—", load().expenseAmount)
        ledger.unavailable = false
        assertFalse(loadWholeMonth().degraded)
        ledger.unavailable = true
        assertEquals(BillTool.formatAmount(19.25), load().expenseAmount)
        MockWebServer().use { second ->
            second.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val replacement = LedgerTestServer(second)
            replacement.unavailable = true
            val boundary = PrefManager.yimuConfig().endpointChangedAt
            assertTrue(boundary > 0L)
            assertTrue(boundary in PrefManager.settingsForBackup().values)
            val vm = load()
            assertEquals("—", vm.expenseAmount)
            assertNull(vm.spendingShare)
            assertEquals(unavailableAnalysis(vm.month), drive { vm.analysis.context() })

            replacement.unavailable = false
            replacement.rows = """[{"id":"second","time":${System.currentTimeMillis()},"type":"expense","amount":7.5}]"""
            assertFalse(loadWholeMonth().degraded)
            assertEquals(2, drive { db.externalBillDao().count() })
            replacement.unavailable = true
            PrefManager.yimuMcpUrl = " ${PrefManager.yimuMcpUrl} "
            val fresh = load()
            assertEquals(BillTool.formatAmount(7.5), fresh.expenseAmount)
            assertTrue(BillTool.formatAmount(7.5) in drive { fresh.analysis.context() })
        }
    }

    @Test fun nonFiniteTotalsAndListAmountsFallBackTogetherAndRetryCleanly() {
        val cached = cacheLocal()
        mirror()
        val monthly = MonthlyCardViewModel()
        ledger.overview = """{"income":55,"expense":"Infinity"}"""
        monthly.refresh()
        await { monthly.viewModelScope.coroutineContext.job.children.none() }
        assertEquals("—", monthly.expenseAmount)
        assertEquals("—", monthly.incomeAmount)
        val valid = ledger.rows
        ledger.rows = valid.replace("19.25", "\"NaN\"")
        openPage()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bill_row_$cached").assertDoesNotExist()
        compose.onNode(remoteRow).assertExists()
        ledger.rows = valid
        compose.onNodeWithTag("bill.retry").performClick()
        await { compose.onAllNodesWithTag("bill.retry").fetchSemanticsNodes().isEmpty() }
        waitRemote()
        compose.onNodeWithTag("bill.retry").assertDoesNotExist()
    }

    @Test fun remoteDeletionAlwaysConfirmsAndRefusalLeavesRowVisible() {
        PrefManager.confirmDeleteBill = false
        val reason = "转账/有退款/报销账单不能删"
        ledger.reply = """{"success":false,"message":"$reason"}"""
        openPage()
        waitRemote()
        fun confirm() {
            compose.onNode(remoteRow).performTouchInput { longClick() }
            compose.onNodeWithText(app.getString(R.string.yimu_remote_only_delete)).assertExists()
            compose.onNodeWithTag("bill.deleteRemote").assertDoesNotExist()
            compose.onNodeWithTag(ConfirmTags.OK).performClick()
        }
        confirm()
        await { ShadowToast.getTextOfLatestToast() == reason }
        compose.onNode(remoteRow).assertExists()
        ledger.refuseWrite = true
        confirm()
        await { ShadowToast.getTextOfLatestToast() == "MCP HTTP 401" }
        compose.onNode(remoteRow).assertExists()
        assertNotNull(drive { db.externalBillDao().find("yimu_mcp", "remote") })
        ledger.refuseWrite = false
        ledger.reply = """{"success":true,"deleted":{"id":"remote","amount":19.25},"write_log_id":38}"""
        confirm()
        await { ledger.tools.size == 5 && compose.onAllNodes(remoteRow).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("query_bills", "delete_bill", "delete_bill", "delete_bill", "query_bills"), ledger.tools)
        assertNull(drive { db.externalBillDao().find("yimu_mcp", "remote") })
        assertTrue(runBlocking { BillAPI.range().isEmpty() })
    }

    @Test fun transferOpensNoEditorOrLocalSave() {
        ledger.rows = ledger.rows.replace("expense", "transfer")
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_edit_unsupported) }
        compose.onNodeWithTag(BillEditorTags.SAVE).assertDoesNotExist()
        assertEquals(listOf("query_bills"), ledger.tools)
    }

    @Test fun safeBusinessRefusalIsVisibleAndLeavesTheEditorOpen() {
        ledger.reply = """{"success":false,"message":"分类「外卖」不存在"}"""
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("changed")
        compose.onNodeWithTag(BillEditorTags.SAVE).assertIsDisplayed().performClick()
        await { ShadowToast.getTextOfLatestToast() == "分类「外卖」不存在" }
        compose.onNodeWithTag(BillEditorTags.SAVE).assertExists()
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), ledger.tools)
        assertTrue(runBlocking { BillAPI.range().isEmpty() })
    }

    @Test fun remoteRemarkCanSeedARuleOnlyAfterAnEnabledConfirmedSave() {
        PrefManager.rememberCategory = false
        ledger.rows = ledger.rows.replace("\"category\":\"travel\"", "\"category\":\"餐饮\",\"remark\":\"豆浆铺\"")
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        val remember = compose.onNodeWithTag(BillEditorTags.REMEMBER_CATEGORY)
        await { compose.onAllNodesWithTag(BillEditorTags.REMEMBER_CATEGORY).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("be:sources").assertDoesNotExist()
        compose.field(BillEditorTags.REMARK).performTextReplacement("修改后的备注")
        remember.performScrollTo().performClick()
        val save = compose.onNodeWithTag(BillEditorTags.SAVE)
        PrefManager.yimuMcpEnabled = false
        save.assertIsDisplayed().performClick()
        await { ShadowToast.getTextOfLatestToast() == app.getString(R.string.yimu_edit_changed) }
        assertEquals(listOf("query_bills"), ledger.tools)
        assertTrue(drive { CategoryRuleAPI.list().isEmpty() })
        assertFalse(PrefManager.rememberCategory)
        PrefManager.yimuMcpEnabled = true
        save.assertIsDisplayed().performClick()
        await { drive { CategoryRuleAPI.list().isNotEmpty() } && ledger.tools.size == 4 }
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), ledger.tools)
        val rule = drive { CategoryRuleAPI.list().single().element }
        assertTrue("豆浆铺" in rule && "餐饮" in rule && "修改后的备注" !in rule)
        assertTrue(drive { BillAPI.range().isEmpty() })
    }

    @Test fun remoteEditorWritesOnlyAnUpdateAndRefreshes() {
        openPage()
        waitRemote()
        compose.onNode(remoteRow).performClick()
        await { compose.onAllNodesWithTag(BillEditorTags.SAVE).fetchSemanticsNodes().isNotEmpty() }
        compose.field(BillEditorTags.REMARK).performTextReplacement("changed")
        compose.onNodeWithTag(BillEditorTags.SAVE).assertIsDisplayed().performClick()
        await { ledger.tools.size >= 4 }
        assertTrue("changed" in ledger.updated)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), ledger.tools)
        assertTrue(runBlocking { BillAPI.range().isEmpty() })
    }

    @Test fun recentContainsOnlyRemoteRowsAndOfflineMirror() {
        cacheLocal()
        val pending = drive { BillAPI.put(BillInfoModel(time = System.currentTimeMillis(), money = 10.0)) }
        val first = drive { BillRepository.Default.recent() }
        val remote = first.groups.single().bills.single()
        assertEquals(19.25, remote.money, 0.0)
        assertTrue(remote.id < 0)
        ledger.unavailable = true
        val cached = drive { BillRepository.Default.recent() }
        assertTrue(cached.degraded)
        assertEquals(remote.id, cached.groups.single().bills.single().id)
        assertEquals(pending, drive { BillAPI.uncommitted() }.single().id)
        ledger.unavailable = false
        ledger.rows = "[]"
        assertTrue(drive { BillRepository.Default.recent() }.groups.isEmpty())
    }

    @Test fun disabledOrDifferentBookStaysLocalAndOverviewRecoversFromOutage() {
        val id = cacheLocal()
        val monthly = MonthlyCardViewModel()
        for ((pkg, enabled) in listOf("com.wangc.bill" to false, "com.mutangtech.qianji" to true)) {
            PrefManager.bookApp = pkg
            PrefManager.yimuMcpEnabled = enabled
            val view = drive { BillRepository.Default.ledgerView(billStates(null), null, null, "") }
            assertFalse(view.fromRemote || view.degraded)
            assertEquals(id, drive { BillRepository.Default.recent() }.groups.single().bills.single().id)
            assertEquals(id, view.groups.single().bills.single().id)
            monthly.refresh()
            await { monthly.expenseAmount == BillTool.formatAmount(88.0) }
        }
        assertEquals(0, license.requestCount)
        PrefManager.bookApp = "com.wangc.bill"
        monthly.refresh()
        await { monthly.incomeAmount == BillTool.formatAmount(35.0) }
        assertEquals(BillTool.formatAmount(14.0), monthly.expenseAmount)
        mirror()
        drive { YiMuLedgerReader(PrefManager.yimuConfig()).recent() }
        ledger.unavailable = true
        monthly.refresh()
        await { monthly.viewModelScope.coroutineContext.job.children.none() }
        assertEquals(BillTool.formatAmount(14.0), monthly.expenseAmount)
        assertEquals(BillTool.formatAmount(35.0), monthly.incomeAmount)
        ledger.unavailable = false
        ledger.overview = """{"this_month":{"income":35,"expense":28}}"""
        monthly.refresh()
        await { monthly.expenseAmount == BillTool.formatAmount(28.0) }
    }
}
