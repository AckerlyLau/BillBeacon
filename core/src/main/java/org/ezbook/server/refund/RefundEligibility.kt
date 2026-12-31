/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.refund

import com.google.gson.JsonParser
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.tools.roundAmount
import java.util.Currency

/** 关联冲减和新增退款收入都以本位币结算，不使用汇率换算后的同额作为退款凭据。 */
object RefundEligibility {
    fun localCurrency(bill: BillInfoModel, baseCurrency: String): String {
        val raw = bill.currency.trim()
        if (raw.isEmpty()) return baseCurrency.trim().uppercase()
        if (!raw.startsWith('{')) return raw.uppercase()
        return runCatching { JsonParser.parseString(raw).asJsonObject["code"].asString.trim().uppercase() }
            .getOrDefault("")
    }

    fun currency(row: ExternalBillModel, baseCurrency: String) = row.currency.trim().ifBlank { baseCurrency.trim() }.uppercase()

    fun acceptsCurrency(bill: BillInfoModel, row: ExternalBillModel, baseCurrency: String): Boolean {
        val base = baseCurrency.trim().uppercase()
        return localCurrency(bill, base) == base && currency(row, base) == base &&
            base != "XXX" && runCatching { Currency.getInstance(base) }.isSuccess
    }

    fun remaining(row: ExternalBillModel) = (row.money - row.refundedAmount).roundAmount()
}

internal fun ExternalBillModel.eligible(bill: BillInfoModel, base: String) =
    type == "expense" && remoteId.isNotBlank() && !isExcluded && time in 1..bill.time &&
        bill.money.isFinite() && bill.money > 0 && money.isFinite() && refundedAmount >= 0 &&
        money - refundedAmount + 0.005 >= bill.money && RefundEligibility.acceptsCurrency(bill, this, base)
