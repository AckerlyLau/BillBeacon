/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import org.ezbook.server.ledger.mcp.invalidResponse

private fun difference(total: Double, used: Double): Double =
    (total.toBigDecimal() - used.toBigDecimal()).toDouble().takeIf { it.isFinite() } ?: invalidResponse()

/** 真机对比只返回指定方向的 total，另一方向的缺省值不能作为实际收支对外展示。 */
internal fun JsonElement.overview(comparisonType: String? = null): Overview {
    val total = if (comparisonType != null) optionalMoney("total") else null
    val out = if (total == null) optionalMoney("expense", "total_expense") else total.takeIf { comparisonType == "expense" }
    val incoming = if (total == null) optionalMoney("income", "total_income") else total.takeIf { comparisonType == "income" }
    if (out == null && incoming == null || comparisonType == null && (out == null || incoming == null)) invalidResponse()
    val expense = out ?: 0.0
    val income = incoming ?: 0.0
    val balance = optionalMoney("balance", "net") ?: difference(income, expense)
    return Overview(expense, income, balance, billCount(), out != null, incoming != null, optionalMoney("daily_average"))
}

internal fun JsonElement.periodOverview(): Overview {
    val expense = optionalMoney("total_expense", "expense")
    val income = optionalMoney("total_income", "income")
    if (expense != null && income != null) {
        return Overview(expense, income, optionalMoney("balance", "net") ?: difference(income, expense), billCount())
    }
    // 旧版只有 periods 或直接返回数组。金额按十进制累计，不猜测单列 amount 的收支方向。
    val periods = items("periods", "stats")
    fun sum(vararg keys: String): Double = periods.sumOf { it.requiredMoney(*keys).toBigDecimal() }
        .toDouble().takeIf { it.isFinite() } ?: invalidResponse()
    val out = expense ?: sum("expense", "total_expense")
    val incoming = income ?: sum("income", "total_income")
    val counts = periods.mapNotNull { it.billCount() }
    val count = billCount() ?: counts.takeIf { it.size == periods.size }?.sum()
    return Overview(out, incoming, difference(incoming, out), count)
}

internal fun JsonElement.stats(field: String): List<Stat> = items(field, "stats").map {
    val amount = it.optionalMoney("amount", "total")
    val expense = it.optionalMoney("expense", "total_expense")
    val income = it.optionalMoney("income", "total_income")
    val main = it.str("name", "category", "category_name", "tag", "tag_name", "date", "period", "time", "day", "week", "month")
    val sub = it.str("sub_category", "subCategory")
    val name = if (field == "categories" && main.isNotBlank() && sub.isNotBlank()) "$main - $sub" else main
    if (name.isBlank() || amount == null && expense == null && income == null) invalidResponse()
    Stat(name, amount ?: 0.0, it.billCount(), expense, income, amount != null)
}

internal fun JsonElement.budget(): Budget {
    val custom = field("custom_budgets")?.items().orEmpty().map {
        CustomBudget(
            it.str("name", "budget_name", "title", "category"), it.optionalMoney("total", "budget", "amount"),
            it.optionalMoney("spent", "used"), it.optionalMoney("remaining"),
        )
    }
    val tip = str("tip")
    if (isJsonObject && asJsonObject["month_budget"]?.isJsonNull == true) {
        return Budget(0.0, 0.0, 0.0, configured = false, tip = tip, customBudgets = custom)
    }
    val month = field("month_budget") ?: this
    val total = month.requiredMoney("total", "budget", "amount")
    val spent = month.requiredMoney("spent", "used")
    val remaining = month.optionalMoney("remaining") ?: difference(total, spent)
    return Budget(total, spent, remaining, tip = tip, customBudgets = custom)
}

internal fun JsonElement.comparison(requestedType: String): Comparison {
    val type = when (str("type").lowercase()) {
        "income", "收入" -> "income"
        "expense", "支出" -> "expense"
        else -> requestedType
    }
    return Comparison(
        field("a", "current", "period_a")?.overview(type) ?: invalidResponse(),
        field("b", "previous", "period_b")?.overview(type) ?: invalidResponse(),
        type, optionalMoney("diff"), optionalMoney("change_percent"), str("note"),
        field("categories")?.items().orEmpty().map { row ->
            CategoryComparison(
                row.str("category", "name", "category_name"),
                row.comparisonAmount("a", "current"), row.comparisonAmount("b", "previous"),
                row.optionalMoney("diff", "difference"), row.optionalMoney("change_percent", "changePercent"),
                row.str("sub_category", "subCategory"),
            )
        },
    )
}

private fun JsonElement.comparisonAmount(side: String, alias: String): Double? {
    val value = field(side, alias)
    return if (value?.isJsonObject == true) value.optionalMoney("total", "amount")
    else optionalMoney(side, alias, "${side}_amount", "amount_$side", "${side}_total")
}

internal fun JsonElement.debtSummary(): DebtSummary {
    fun JsonElement.debt(source: String) = Debt(
        str("id", "account_id"), str("account", "account_name", "name", "title", "loan_name", "bank"),
        str("type", "debt_type").ifBlank { source },
        optionalMoney("amount", "total", "principal", "total_amount", "loan_amount", "total_principal"),
        optionalMoney("remaining", "balance", "remaining_principal", "remaining_amount", "unpaid_amount"),
    )
    val groups = listOf("lend_accounts" to "lend", "home_loans" to "home_loan", "instalments" to "instalment")
    val debts = if (groups.any { field(it.first) != null }) {
        groups.flatMap { (key, type) -> field(key)?.items().orEmpty().map { it.debt(type) } }
    } else {
        items("debts").map { it.debt("") }
    }
    return DebtSummary(
        debts, optionalMoney("total_receivable"), optionalMoney("total_payable"),
        optionalMoney("home_loan_remaining_principal"), optionalMoney("instalment_remaining"), str("note"),
    )
}
