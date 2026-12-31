/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.tools

import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.YiMuBillType
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class LedgerFormatsTest {
    @Test fun categoriesKeepHyphensInIncomeAndSplitJustTheFirstExpenseSeparator() {
        assertEquals("兼职-日结" to "", CategoryPath.split(" 兼职-日结 ", income = true))
        assertEquals("餐饮" to "午餐-套餐", CategoryPath.split("餐饮-午餐-套餐"))
        assertEquals("餐饮 - 午餐", CategoryPath.join("餐饮 ", " 午餐"))
        assertEquals("餐饮", CategoryPath.join("餐饮", ""))
    }

    @Test fun directionsKeepRepaymentAndDistinguishStandaloneRefunds() {
        for (entry in YiMuBillType.entries) {
            assertEquals(entry, YiMuBillType.from(entry.local))
            assertEquals(entry, YiMuBillType.from(entry.code))
        }
        assertEquals("repayment", YiMuBillType.direction(BillType.ExpendRepayment)?.code)
        assertEquals("income", YiMuBillType.direction(BillType.IncomeRefund)?.code)
        assertEquals(BillType.IncomeRefund, YiMuBillType.from("refund")?.local)
    }

    @Test fun sharedFormattersUseTheZoneForTheCurrentRequest() {
        val time = Instant.parse("2026-12-31T16:05:06Z").toEpochMilli()
        assertEquals("2027-01-01 00:05", LedgerTime.MINUTE.format(time, ZoneId.of("Asia/Shanghai")))
        assertEquals("2026-12-31 16:05", LedgerTime.MINUTE.format(time, ZoneId.of("UTC")))
    }
}
