/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UncertainDuplicateTest {
    private fun bill(type: BillType, uncertain: Boolean = false) = BillInfoModel(
        type = type, time = 120_000, money = 33.50, bookName = "家庭",
        channel = if (uncertain) "银行" else "支付",
    ).apply { setFlag(BillInfoModel.FLAG_UNCERTAIN, uncertain) }

    @Test fun onlyOneUncertainSourceAllowsSpecificCrossDirectionMatchesInEitherOrder() {
        val allowed = mapOf(
            BillType.Expend to setOf(BillType.Expend, BillType.Transfer, BillType.ExpendRepayment),
            BillType.Income to setOf(BillType.Income, BillType.Transfer, BillType.IncomeRefund),
            BillType.Transfer to setOf(BillType.Expend, BillType.Income, BillType.Transfer, BillType.ExpendRepayment),
        )
        for ((direction, targets) in allowed) {
            val unsure = bill(direction, true)
            assertTrue(unsure.toDedupCandidate("CNY")!!.uncertain)
            for (type in BillType.entries) {
                val other = bill(type)
                assertEquals("$direction → $type", type in targets, DuplicateDetector.isDuplicate(unsure, other))
                assertEquals("$type ← $direction", type in targets, DuplicateDetector.isDuplicate(other, unsure))
            }
            for (type in allowed.keys) {
                val other = bill(type)
                assertEquals(direction == type, DuplicateDetector.isDuplicate(bill(direction).copy(channel = "银行"), other))
                other.setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
                assertEquals(direction == type, DuplicateDetector.isDuplicate(unsure, other))
            }
        }
    }

    @Test fun transferMatchesOnlyTheCorrespondingCardAcrossRawAndMappedSides() {
        val transfer = ExternalBillModel(
            type = "transfer", time = 120_000, money = 33.50, bookName = "家庭",
            account = "转出卡(1234)", toAccount = "转入卡(5678)",
        ).toDedupCandidate()!!
        fun matches(type: BillType, display: String, raw: String): Boolean {
            val local = bill(type, true).copy(
                accountNameFrom = display, rawAccountNameFrom = raw,
            ).toDedupCandidate("CNY")!!
            return DuplicateDetector.isPotentialDuplicate(local, transfer, 0)
        }
        assertTrue(matches(BillType.Income, "日常卡", "尾号5678"))
        assertFalse(matches(BillType.Income, "日常卡", "尾号1234"))
        assertFalse(matches(BillType.Income, "卡1234", "尾号5678"))
        assertTrue(matches(BillType.Expend, "日常卡", "尾号1234"))
        assertFalse(matches(BillType.Expend, "日常卡", "尾号5678"))
        val pending = bill(BillType.Transfer, true).copy(
            accountNameFrom = "转出卡", rawAccountNameFrom = "尾号1234",
            accountNameTo = "转入卡", rawAccountNameTo = "尾号5678",
        )
        val income = bill(BillType.Income).copy(accountNameTo = "到账5678")
        assertTrue(DuplicateDetector.isDuplicate(income, pending))
        assertFalse(DuplicateDetector.isDuplicate(income.copy(rawAccountNameTo = "卡1234"), pending))
        val repayment = bill(BillType.ExpendRepayment).copy(accountNameFrom = "卡1234", accountNameTo = "卡5678")
        assertTrue(DuplicateDetector.isDuplicate(pending, repayment))
        assertFalse(DuplicateDetector.isDuplicate(pending, repayment.copy(rawAccountNameTo = "卡9012")))
        assertFalse(DuplicateDetector.isDuplicate(pending, repayment.copy(rawAccountNameFrom = "卡9012")))
    }

    @Test fun uncertainTransferChecksTheOnlyKnownCardButNeverMixesTwoSides() {
        val fromOnly = bill(BillType.Transfer, true).copy(accountNameFrom = "工资卡", rawAccountNameFrom = "尾号5678")
        val toOnly = bill(BillType.Transfer, true).copy(accountNameTo = "储蓄卡9999")
        val both = toOnly.copy(rawAccountNameFrom = fromOnly.rawAccountNameFrom)
        fun check(transfer: BillInfoModel, type: BillType, expected: String, different: String) {
            val same = bill(type).copy(accountNameFrom = expected)
            val other = same.copy(accountNameFrom = different)
            assertTrue(DuplicateDetector.isDuplicate(transfer, same))
            assertTrue(DuplicateDetector.isDuplicate(same, transfer))
            assertFalse(DuplicateDetector.isDuplicate(transfer, other))
            assertFalse(DuplicateDetector.isDuplicate(other, transfer))
        }
        check(fromOnly, BillType.Income, "卡5678", "卡9999")
        check(toOnly, BillType.Expend, "卡9999", "卡5678")
        check(both, BillType.Income, "卡9999", "卡5678")
        check(both, BillType.Expend, "卡5678", "卡9999")
    }

    @Test fun moneyCurrencyTimeBookAndSourceRemainHardConditions() {
        val pending = bill(BillType.Expend, true).copy(shopName = "商店")
        val transfer = bill(BillType.Transfer).copy(shopName = "商店")
        for (amount in listOf(0.01, 28_000.0)) {
            val a = pending.copy(money = amount)
            assertTrue(DuplicateDetector.isDuplicate(a, transfer.copy(money = amount)))
            assertFalse(DuplicateDetector.isDuplicate(a, transfer.copy(money = amount + 0.01)))
        }
        assertFalse(DuplicateDetector.isDuplicate(pending, transfer.copy(bookName = "差旅")))
        assertTrue(DuplicateDetector.isDuplicate(pending, transfer.copy(bookName = "默认账本")))
        assertFalse(DuplicateDetector.isDuplicate(pending, transfer.copy(channel = pending.channel)))
        assertFalse(DuplicateDetector.isDuplicate(pending, transfer.copy(time = pending.time + 10_001), windowMillis = 10_000))
        val foreign = pending.copy(currency = CurrencyModel("USD", "CNY", 7.0).toJson())
        assertFalse(DuplicateDetector.isDuplicate(foreign, transfer))
        assertFalse(DuplicateDetector.isDuplicate(foreign, transfer.copy(currency = CurrencyModel("EUR", "CNY", 7.0).toJson())))
        assertTrue(DuplicateDetector.isDuplicate(foreign, transfer.copy(money = 234.50)))
        assertTrue(DuplicateDetector.isDuplicate(foreign, transfer.copy(currency = foreign.currency)))
        assertFalse(DuplicateDetector.isDuplicate(foreign.copy(currency = "USD"), transfer))
    }
}
