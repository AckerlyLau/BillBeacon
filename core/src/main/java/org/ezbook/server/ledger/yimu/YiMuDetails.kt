/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.tools.parseTime

/** 目录不依赖余额字段。实时查询单独保留普通、负债两组及各币种汇总。 */
private fun JsonElement.accountGroups(): Pair<List<JsonElement>, List<JsonElement>> {
    val debts = field("debt_accounts", "debtAccounts")?.items()
    val accounts = if (debts == null) items("accounts") else field("accounts")?.items().orEmpty()
    return accounts to debts.orEmpty()
}

private fun JsonElement.accountName() = str("name", "account", "account_name").ifBlank { invalidResponse() }
private fun JsonElement.accountType() = str("type", "account_type", "kind")
private fun JsonElement.billDay() = str("bill_day", "billDay", "billing_day").toDoubleOrNull()
    ?.takeIf { it.isFinite() }?.toInt()

internal fun JsonElement.catalogAccounts(): List<YiMuAccount> {
    val (accounts, debts) = accountGroups()
    return (accounts + debts).map {
        YiMuAccount(
            it.accountName(), it.accountType(), it.number("credit_limit", "creditLimit", "limit"),
            it.billDay() ?: 0, it.str("icon"),
        )
    }.distinctBy { it.name }
}

internal fun JsonElement.accountsSnapshot(): AccountsSnapshot {
    fun balance(row: JsonElement) = AccountBalance(
        row.accountName(), row.accountType(), row.optionalMoney("balance", "current_balance", "amount"),
        row.str("currency", "currency_code"), row.optionalMoney("credit_limit", "creditLimit", "limit"), row.billDay(),
    )
    val (accounts, debts) = accountGroups()
    val totals = field("currency_totals", "currencyTotals")
    val currencies = when {
        totals == null -> emptyList()
        totals.isJsonObject -> totals.asJsonObject.entrySet().mapNotNull { (currency, value) ->
            // 币种键只接收代码，不把任意服务端扩展字段变成模型字段。
            if (currency.length != 3 || !currency.all(Char::isLetter)) null
            else if (value.isJsonObject) value.currencyTotal(currency)
            else CurrencyTotal(currency, totals.optionalMoney(currency), null, null)
        }
        else -> totals.items().map { it.currencyTotal(it.str("currency", "currency_code", "code")) }
    }
    return AccountsSnapshot(
        accounts.map(::balance), debts.map(::balance), currencies,
        optionalMoney("investment_market_value", "investmentMarketValue", "total_investment_market_value"),
    )
}

private fun JsonElement.currencyTotal(currency: String) = CurrencyTotal(
    currency, optionalMoney("total", "balance", "net", "net_assets"),
    optionalMoney("assets", "total_assets"), optionalMoney("liabilities", "debts", "total_liabilities"),
)

internal fun JsonElement.accountFlows(): List<AccountFlow> = items("flows", "transactions", "bills").map {
    AccountFlow(
        it.str("id", "bill_id", "flow_id"), it.date(), it.requiredMoney("amount", "change", "money"),
        it.optionalMoney("balance", "balance_after", "after_balance"), it.str("remark", "note"),
        it.str("type", "bill_type"), it.str("category", "category_name"), it.str("currency", "currency_code"),
    )
}

internal fun JsonElement.reimbursements(): List<Reimbursement> = items("reimbursements", "bills").map {
    Reimbursement(
        it.str("bill_id", "id"), it.requiredMoney("amount", "total_amount", "total"), it.str("status"), it.str("remark"),
        it.optionalMoney("reimbursed", "reimbursed_amount", "paid_amount"),
        it.optionalMoney("pending", "pending_amount", "unreimbursed", "unreimbursed_amount", "remaining", "remaining_amount"),
        parseTime(it.str("time", "date", "bill_time")), it.str("category"), it.str("account", "account_name"),
    )
}

internal fun JsonElement.investments(): List<Investment> = items("investments").map {
    val marketValue = it.optionalMoney("market_value", "marketValue", "current_value")
    val cost = it.optionalMoney("cost", "total_cost", "cost_price")
    Investment(
        it.str("id", "investment_id"), it.str("name", "investment", "investment_name"),
        it.optionalMoney("balance", "amount") ?: marketValue ?: cost ?: invalidResponse(),
        it.optionalMoney("profit", "profit_loss", "profit_and_loss", "gain"),
        it.optionalMoney("shares", "units", "quantity"), cost,
        it.optionalMoney("current_price", "price", "latest_price"), it.str("price_time", "priceTime"),
        marketValue, it.str("currency", "currency_code"),
    )
}

internal fun JsonElement.investmentRecords(): List<InvestmentRecord> = items("records", "investments").map {
    InvestmentRecord(
        it.str("id", "record_id"), it.date(), it.str("type", "record_type"), it.requiredMoney("amount", "money"),
        it.str("investment", "investment_name", "name"), it.optionalMoney("shares", "units", "quantity"),
        it.optionalMoney("price", "unit_price"), it.optionalMoney("fee", "commission"), it.str("remark", "note"),
    )
}
