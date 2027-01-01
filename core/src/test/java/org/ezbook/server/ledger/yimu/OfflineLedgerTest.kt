/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.fingerprint

class OfflineLedgerTest : CoreTestBase() {
    private val local = BillInfoModel(time = 1_712_345_678_000L, type = BillType.Expend, state = BillState.Synced,
        money = 90.0, bookName = "日常", cateName = "餐饮 - 午餐", accountNameFrom = "零钱", tags = "B,A")

    @Test fun localProjectionUsesTheCurrencyCodeAndIndependentFlags() {
        val foreign = local.copy(currency = """{"code":"USD","baseCurrency":"CNY","rate":7.0}""")
        for (flags in listOf(0, BillInfoModel.FLAG_NOT_COUNT, BillInfoModel.FLAG_NOT_BUDGET,
            BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET)) {
            val row = foreign.copy(flag = flags).localRow()
            assertEquals("USD", row.currency)
            assertEquals(flags and BillInfoModel.FLAG_NOT_COUNT != 0, row.isExcluded)
            assertEquals(flags and BillInfoModel.FLAG_NOT_BUDGET != 0, row.isNotBudget)
            assertEquals(flags, row.toDisplayBill().flag)
            assertEquals("USD", row.toDisplayBill().currency)
        }
    }

    @Test fun onlyMatchingBudgetLocationAndCurrencyConsumeAnUnlinkedCopy() = runBlocking {
        db.billInfoDao().insert(local)
        val row = local.localRow()
        assertEquals("CNY", row.currency)
        val mirror = row.copy(source = "yimu_mcp", remoteId = "31", currency = "")
        val dao = db.externalBillDao()
        dao.insert(mirror)
        assertEquals(1, db.offlineRows(local.time, local.time).size)
        for (other in listOf(mirror.copy(isNotBudget = true), mirror.copy(location = "东区"), mirror.copy(currency = "USD"))) {
            assertNotEquals(row.consumptionDigest(), other.consumptionDigest())
            dao.upsert(other)
            assertEquals(2, db.offlineRows(local.time, local.time).size)
        }
    }

    @Test fun convertedLocalAmountMatchesTheBaseCurrencyWrittenToYiMu() = runBlocking {
        val foreign = local.copy(money = 3.0, currency = """{"code":"USD","baseCurrency":"CNY","rate":7.0}""",
            flag = BillInfoModel.FLAG_NOT_BUDGET)
        db.billInfoDao().insert(foreign)
        db.externalBillDao().insert(foreign.localRow().copy(source = "yimu_mcp", remoteId = "33",
            money = 21.0, currency = ""))
        val rows = db.offlineRows(local.time, local.time)
        assertEquals("33", rows.single().row.remoteId)
        assertEquals(21.0, CacheTotals(rows, "CNY").monthly().getValue("expense"), 0.0)
    }

    @Test fun totalsUseTheSelectedBaseAndNeverConvertAnAlreadyProjectedAmountTwice() {
        fun expense(currency: String) = CachedBill(local.localRow().copy(money = 3.0, currency = currency), null)
        val rows = listOf(expense("USD"), expense("CNY"), expense("""{"code":"EUR","baseCurrency":"USD","rate":1.2}"""))
        val totals = CacheTotals(rows, "USD")
        assertEquals(mapOf("expense" to 6.6, "income" to 0.0, "missingRateCount" to 1.0), totals.monthly())
        assertEquals(listOf(3.0, 3.6), totals.included.map { it.money })
        assertTrue(rows.all { it.row.money == 3.0 })
    }

    @Test fun legacyRefundDigestStillOffsetsOneLocalTwinAfterMigrationAndCacheEviction() = runBlocking {
        val original = local.localRow().copy(source = "yimu_mcp", remoteId = "32", currency = "")
        // v24 保存的是原有字段顺序、排序后的标签集合，不含 v25 三列。
        val oldDigest = fingerprint(listOf(local.time, "expense", 90.0, 0.0, "日常", "餐饮", "午餐",
            "零钱", "", "", false, false, sortedSetOf("A", "B")))
        assertEquals(oldDigest, original.consumptionDigest())
        assertEquals(oldDigest, local.localRow().consumptionDigest())
        db.billInfoDao().insert(local)
        db.externalBillDao().insert(original.copy(refundedAmount = 20.0))
        db.refundMatchDao().insert(RefundMatchModel(localBillId = 42, targetRemoteId = original.remoteId,
            strategy = ADJUST_ORIGIN, status = "applied", matchType = "partial", refundAmount = 20.0)
            .withOrigin(oldDigest, 90.0, 20.0))
        assertEquals(70.0, db.offlineRows(local.time, local.time).single().row.money, 0.0)
        db.externalBillDao().delete(original.source, original.remoteId)
        assertEquals(70.0, db.offlineRows(local.time, local.time).single().row.money, 0.0)
    }
}
