/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.constant

import org.ezbook.server.constant.BillType

/** 一木读写共用的方向表。关联退款在本地单列，独立退款走普通收入。 */
internal enum class YiMuBillType(val code: String, val local: BillType) {
    EXPENSE("expense", BillType.Expend),
    INCOME("income", BillType.Income),
    TRANSFER("transfer", BillType.Transfer),
    REPAYMENT("repayment", BillType.ExpendRepayment),
    REFUND("refund", BillType.IncomeRefund);

    companion object {
        fun from(code: String) = entries.find { it.code == code }
        fun from(type: BillType) = entries.find { it.local == type }
        fun direction(type: BillType) = if (type == BillType.IncomeRefund) INCOME else from(type)
    }
}
