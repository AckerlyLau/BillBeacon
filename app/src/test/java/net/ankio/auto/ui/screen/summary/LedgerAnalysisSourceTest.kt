/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.summary

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.agent.AnalysisRequest
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.home.home.cards.month.MonthlyCardViewModel
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LedgerAnalysisSourceTest : AppServerTestBase() {
    private fun ViewModel.finishLoading() = drive { viewModelScope.coroutineContext.job.children.toList().joinAll() }

    @Test fun offlineRefreshKeepsAuthoritativeTotalsAndFollowUpAfterRecentBills() {
        val ledger = LedgerTestServer(license)
        PrefManager.homePrivacyMode = false
        PrefManager.baseCurrency = "CNY"
        ledger.overview = """{"this_month":{"expense":322,"income":960}}"""
        val monthly = MonthlyCardViewModel()
        monthly.refresh()
        monthly.finishLoading()
        val before = drive { monthly.analysis.context() }
        assertTrue(BillTool.formatAmount(322.0) in before)
        val time = System.currentTimeMillis()
        ledger.rows = (1..5).joinToString(",", "[", "]") {
            """{"id":$it,"type":"expense","time":$time,"amount":12}"""
        }
        assertEquals(5, drive { YiMuLedgerReader(PrefManager.yimuConfig()).recent().remoteLinks.size })
        ledger.unavailable = true
        monthly.refresh()
        monthly.finishLoading()
        assertEquals(BillTool.formatAmount(960.0), monthly.incomeAmount)
        assertEquals(BillTool.formatAmount(322.0), monthly.expenseAmount)
        assertEquals(before, drive { monthly.analysis.context() })
        assertEquals(before, drive { AnalysisRequest.month(monthly.month).context() })
    }

    @Test fun customPeriodUsesConfirmedBillsAndRejectsDraftTotalsDuringOutage() {
        val ledger = LedgerTestServer(license)
        PrefManager.baseCurrency = "CNY"
        val day = LocalDate.of(2026, 4, 15)
        val start = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() - 1
        ledger.rows = """[{"id":"remote","time":$start,"amount":42,"type":"expense"}]"""
        drive { db.billInfoDao().insert(BillInfoModel(time = start, money = 23.0, type = BillType.Expend, state = BillState.Edited)) }
        val vm = SummaryViewModel(start, end)
        val output = mutableListOf<String>()
        vm.runJs = { output += it }
        vm.finishLoading()
        assertFalse(vm.unavailable)
        val result = JsonParser.parseString(output.single().removePrefix("window.setJson(").removeSuffix(")")).asJsonObject
        assertEquals(42.0, result["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
        val task = AnalysisTaskModel().apply { startTime = start; endTime = end }
        val request = AnalysisRequest.task(task, 0.0, 23.0)
        val expected = app.getString(R.string.agent_period_totals, "$day — $day", "CNY",
            BillTool.formatAmount(0.0), BillTool.formatAmount(42.0))
        assertEquals(expected, drive { request.context() })
        ledger.unavailable = true
        vm.reload()
        vm.finishLoading()
        assertTrue(vm.unavailable)
        assertEquals(1, output.size)
        assertEquals(app.getString(R.string.agent_period_unavailable, "$day — $day"), drive { request.context() })
        ledger.unavailable = false
        vm.reload()
        vm.finishLoading()
        assertFalse(vm.unavailable)
        assertEquals(2, output.size)
    }

    @Test fun monthlyAnalysisNeedsBothAiSwitchesAtCreationAndOnRefresh() {
        PrefManager.aiMonthlySummary = true
        PrefManager.featureAiAvailable = false
        val monthly = MonthlyCardViewModel()
        assertFalse(monthly.showAiButton)
        PrefManager.featureAiAvailable = true
        monthly.refresh()
        monthly.finishLoading()
        assertTrue(monthly.showAiButton)
        PrefManager.aiMonthlySummary = false
        monthly.refresh()
        monthly.finishLoading()
        assertFalse(monthly.showAiButton)
    }
}
