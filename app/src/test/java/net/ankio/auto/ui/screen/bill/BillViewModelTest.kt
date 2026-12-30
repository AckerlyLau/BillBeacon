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

package net.ankio.auto.ui.screen.bill

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.ankio.auto.ui.page.RecentBillsViewModel
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.yimu.LedgerBillView
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.ui.models.OrderGroup
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.billRowData
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal
import java.util.Calendar

fun bill(id: Long, type: BillType = BillType.Expend, money: Double = 10.0) = BillInfoModel().apply {
    this.id = id; this.type = type; this.money = money; cateName = "餐饮"; accountNameFrom = "微信"; accountNameTo = "银行卡"
}

class FakeBillRepository(var data: List<OrderGroup> = emptyList()) : BillRepository {
    val calls = mutableListOf<Triple<List<String>, Pair<Int?, Int?>, String>>()
    val removed = mutableListOf<Long>()
    var cleared = false
    override suspend fun grouped(states: List<String>, year: Int?, month: Int?, keyword: String): List<OrderGroup> {
        calls += Triple(states, year to month, keyword); return data
    }
    override suspend fun remove(id: Long) { removed += id }
    override suspend fun clear() { cleared = true; data = emptyList() }
}

class BillViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    private val now = Calendar.getInstance().apply { set(2026, Calendar.MARCH, 5) }

    @Test fun helpers() {
        assertEquals(listOf("Synced", "Edited", "Wait2Edit"), billStates(null))
        assertEquals(listOf("Synced"), billStates(BillState.Synced))
        assertEquals("2026-03", monthLabel(2026, 3))
        val g = listOf(OrderGroup("d1", listOf(bill(1))), OrderGroup("d2", listOf(bill(2), bill(3))))
        assertEquals(listOf("d2"), removeBill(g, 1).map { it.date })
    }

    @Test fun filtersDriveQueries() {
        val repo = FakeBillRepository()
        val vm = BillViewModel(repo, now = now, searchDebounceMs = 0)
        vm.reload()
        vm.selectState(BillState.Wait2Edit)
        vm.selectAllTime()
        vm.openSearch(); vm.search("咖啡")
        vm.selectMonth(2025, 12)
        assertEquals(listOf(
            Triple(billStates(null), 2026 to 3, ""),
            Triple(listOf("Wait2Edit"), 2026 to 3, ""),
            Triple(listOf("Wait2Edit"), null to null, ""),
            Triple(listOf("Wait2Edit"), null to null, "咖啡"),
            Triple(listOf("Wait2Edit"), 2025 to 12, "咖啡"),
        ), repo.calls)
        vm.closeSearch()
        assertFalse(vm.searching); assertEquals("", repo.calls.last().third)
    }

    @Test fun deleteWithAndWithoutConfirm() {
        val repo = FakeBillRepository(listOf(OrderGroup("d", listOf(bill(1), bill(2)))))
        var confirm = true
        val vm = BillViewModel(repo, { confirm }, now)
        vm.reload()
        vm.requestDelete(vm.groups[0].bills[0])
        assertTrue(vm.pendingDelete != null); assertTrue(repo.removed.isEmpty())
        vm.confirmDeletePending()
        confirm = false
        vm.requestDelete(vm.groups[0].bills[0])
        assertNull(vm.pendingDelete)
        assertEquals(listOf(1L, 2L), repo.removed)
        assertTrue(vm.groups.isEmpty())
        vm.requestClear(); vm.clearAll()
        assertTrue(repo.cleared)
    }

    @Test fun rowData() {
        val prefs = BillRowPrefs(assetManage = true, baseCurrency = "CNY", flagNotCount = true, flagNotBudget = false, showMore = true, multiCurrency = false, expenseRed = true)
        val str: (Int, Array<out Any>) -> String = { id, a -> "$id:${a.joinToString()}" }
        val e = billRowData(bill(1), prefs, "默认账本", "12:00:00", str)
        assertEquals("餐饮", e.category); assertEquals("餐饮", e.categoryIconName)
        assertEquals("- ", e.sign); assertNull(e.toAccount); assertEquals("微信", e.fromAccount)
        val t = billRowData(bill(2, BillType.Transfer).apply { bookName = "默认账本"; flag = BillInfoModel.FLAG_NOT_COUNT }, prefs, "默认账本", "", str)
        assertEquals("${R.string.bill_result_transfer}:", t.category)
        assertEquals("银行卡", t.toAccount); assertEquals("", t.sign); assertNull(t.book); assertTrue(t.flagNotCount)
        val r = billRowData(bill(3, BillType.IncomeRefund), prefs.copy(assetManage = false), "x", "", str)
        assertEquals("${R.string.income_refund_info}:餐饮", r.category)
        assertEquals("+ ", r.sign); assertNull(r.fromAccount); assertEquals("餐饮", r.categoryIconName)
    }

    @Test fun savedFlagsDetermineBadgesAndOnlyNotCountAffectsDayNet() {
        val excluded = bill(1, money = 26.0).apply { flag = BillInfoModel.FLAG_NOT_COUNT }
        val outsideBudget = bill(2, money = 9.0).apply { flag = BillInfoModel.FLAG_NOT_BUDGET }
        val both = bill(3).apply { flag = excluded.flag or outsideBudget.flag }
        assertEquals(BigDecimal("-9.00"), BillDayHeader.net(listOf(excluded, outsideBudget, both), "CNY"))
        for (enabled in listOf(false, true)) {
            val prefs = BillRowPrefs(true, "CNY", enabled, enabled, true, false, true)
            fun badges(row: BillInfoModel) = billRowData(row, prefs, "", "") { _, _ -> "" }
                .let { it.flagNotCount to it.flagNotBudget }
            assertEquals(enabled to false, badges(excluded))
            assertEquals(false to enabled, badges(outsideBudget))
            assertEquals(enabled to enabled, badges(both))
            assertEquals(false to false, badges(bill(4)))
        }
    }

    @Test fun everyBillTypeKeepsTheOriginalIconNameAndShowsOnlyCurrencyCodes() {
        val prefs = BillRowPrefs(true, "CNY", true, true, false, true, true)
        val currency = CurrencyModel(code = "USD", rate = 7.0).toJson()
        for (type in BillType.entries) {
            val row = bill(1, type).copy(currency = currency, cateName = "餐饮 - 咖啡")
            val data = billRowData(row, prefs, "", "12:34") { _, _ -> "title" }
            assertEquals(row.cateName, data.categoryIconName)
            assertEquals(" USD", data.currencySuffix)
            assertTrue(data.conversion!!.endsWith(" CNY"))
        }
        val legacy = bill(2).copy(currency = "USD")
        assertEquals(" USD", billRowData(legacy, prefs, "", "") { _, _ -> "" }.currencySuffix)
        assertNull(billRowData(legacy, prefs, "", "") { _, _ -> "" }.conversion)
        assertEquals("", billRowData(bill(3), prefs.copy(baseCurrency = "USD"), "", "") { _, _ -> "" }.currencySuffix)
        val damaged = legacy.copy(currency = """{"code":"USD","rate":""")
        assertEquals("", billRowData(damaged, prefs, "", "") { _, _ -> "" }.currencySuffix)
    }

    @Test fun inPlaceEditRequeriesDateGroupsAndFilters() {
        val row = bill(9)
        val repo = FakeBillRepository(listOf(OrderGroup("old", listOf(row))))
        val vm = BillViewModel(repo, now = now)
        vm.reload()
        row.time += 86_400_000L
        repo.data = listOf(OrderGroup("new", listOf(row)))
        vm.updated(row)
        assertEquals("new", vm.groups.single().date)
        row.shopName = "changed"
        repo.data = emptyList()
        vm.updated(row)
        assertTrue(vm.groups.isEmpty())
        assertEquals(3, repo.calls.size)
    }

    @Test fun deleteInvalidatesLatePendingAndListSnapshots() {
        val wait = CompletableDeferred<Unit>()
        var stale = false
        val row = bill(9)
        val repo = object : BillRepository by FakeBillRepository() {
            override suspend fun uncommitted(): List<PendingBill> {
                if (stale) withContext(NonCancellable) { wait.await() }
                return listOf(PendingBill(row, false))
            }
            override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String): LedgerBillView {
                if (stale) withContext(NonCancellable) { wait.await() }
                return LedgerBillView(listOf(OrderGroup("d", listOf(row))))
            }
        }
        val vm = BillViewModel(repo)
        vm.reload()
        assertEquals(1, vm.pending.size)
        stale = true
        vm.reload()
        vm.requestDelete(row)
        vm.confirmDeletePending()
        wait.complete(Unit)
        assertTrue(vm.groups.isEmpty())
        assertTrue(vm.pending.isEmpty())
    }

    @Test fun refreshRetainsSameQueryOnFailureButNeverCarriesOverToNewEndpoint() {
        var active = BillSource("ledger", true, "http://localhost:8067", 10)
        var fail = false
        val repo = object : BillRepository by FakeBillRepository() {
            override val source get() = active
            override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String): LedgerBillView {
                if (fail) error("offline")
                return LedgerBillView(listOf(OrderGroup("d", listOf(bill(7)))))
            }
        }
        val vm = BillViewModel(repo, searchDebounceMs = 0)
        vm.reload()
        fail = true
        vm.reload()
        assertTrue(vm.degraded)
        assertEquals(7L, vm.groups.single().bills.single().id)
        active = active.copy(endpointChangedAt = 20)
        vm.reload()
        assertTrue(vm.groups.isEmpty())
        fail = false
        vm.reload()
        fail = true
        vm.search("changed")
        assertTrue(vm.groups.isEmpty())
    }

    @Test fun submitSurfacesBusinessRejectionAndKeepsOriginalDraft() {
        val errors = mutableListOf<String>()
        val repo = object : BillRepository by FakeBillRepository() {
            override suspend fun submit(bill: BillInfoModel) = LedgerSyncResult.failed("分类不存在")
        }
        val vm = BillViewModel(repo, onError = errors::add)
        val draft = bill(3).copy(state = BillState.Edited)
        vm.submit(draft)
        assertEquals(listOf("分类不存在"), errors)
        assertEquals(BillState.Edited, draft.state)
        assertNull(vm.submitting)
    }

    @Test fun recentRetainsContentForTheSameLedgerOnly() = runBlocking {
        val vm = RecentBillsViewModel()
        val source = BillSource("a", true, "local", 15)
        vm.refresh(source) { LedgerBillView(listOf(OrderGroup("d", listOf(bill(1))))) }
        vm.refresh(source) { error("offline") }
        assertTrue(vm.forSource(source)!!.degraded)
        assertEquals(1, vm.forSource(source)!!.groups.size)
        assertNull(vm.forSource(source.copy(endpointChangedAt = 16)))
        assertNull(vm.forSource(BillSource("b")))
    }

    @Test fun changingFiltersDuringDeletionStillLoadsTheNewSelection() {
        val deleting = CompletableDeferred<Unit>()
        val stale = CompletableDeferred<Unit>()
        var removed = false
        val repo = object : BillRepository by FakeBillRepository() {
            override suspend fun remove(id: Long) {
                deleting.await()
                removed = true
            }
            override suspend fun ledgerView(states: List<String>, year: Int?, month: Int?, keyword: String): LedgerBillView {
                val requestBeforeDelete = !removed
                if (keyword.isNotEmpty() && requestBeforeDelete) withContext(NonCancellable) { stale.await() }
                val row = if (requestBeforeDelete) bill(3) else bill(4)
                return LedgerBillView(listOf(OrderGroup("d", listOf(row))))
            }
        }
        val vm = BillViewModel(repo, searchDebounceMs = 0)
        vm.reload()
        vm.requestDelete(vm.groups.single().bills.single())
        vm.confirmDeletePending()
        vm.search("coffee")
        deleting.complete(Unit)
        stale.complete(Unit)
        assertTrue(vm.loaded)
        assertEquals(4L, vm.groups.single().bills.single().id)
    }
}
