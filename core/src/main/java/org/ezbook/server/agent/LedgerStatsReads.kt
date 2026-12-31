/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.ledger.yimu.AccountBalance
import org.ezbook.server.ledger.yimu.DetailPage
import org.ezbook.server.ledger.yimu.Overview
import org.ezbook.server.ledger.yimu.Stat
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.minute
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** 一木分页结果已经位于 offset。目录、统计与缓存全量结果才需要在本地跳过前几行。 */
internal class ReadStats(
    private val data: JsonObject = JsonObject(),
    private val groups: Map<String, List<JsonObject>> = emptyMap(),
    private val page: DetailPage<*>? = null,
) {
    fun render(q: StatsQuery, source: String, privacy: AgentPrivacy): String {
        val header = obj("metric" to q.metric, "source" to source, "available" to true,
            "degraded" to (source == "local_cache"), "book" to q.book, "period" to q.window?.dates(),
            "comparePeriod" to q.comparison?.dates(), "type" to q.direction, "account" to q.account,
            "investment" to q.investment)
        when (q.metric) {
            "time_stats" -> header.addProperty("granularity", q.granularity)
            "upcoming" -> header.addProperty("days", q.days)
        }
        data.entrySet().forEach { (key, value) -> header.add(key, value) }
        if (groups.isEmpty()) return privacy.result(header)

        val size = groups.values.sumOf { it.size }
        val total = if (page == null) size else page.total
        total?.let { header.addProperty("totalItems", it) }
        header.addProperty("offset", q.offset)
        var skip = if (page == null) q.offset else 0
        var left = q.limit
        val visible = groups.mapValues { (_, items) ->
            val first = minOf(items.size, skip)
            skip -= first
            val count = minOf(left, items.size - first)
            left -= count
            items.subList(first, first + count)
        }
        return privacy.result(header, visible) { emitted ->
            // 字节截断只消耗实际送出的行。整页消耗完毕时服从服务端游标，避免跳页或重复。
            when {
                page != null && emitted == size -> page.nextOffset
                page == null && q.offset + emitted >= size -> null
                else -> q.offset + emitted
            }
        }
    }
}

internal fun statRows(
    items: List<JsonObject>, data: JsonObject = JsonObject(), field: String = "items", page: DetailPage<*>? = null,
) = ReadStats(data, mapOf(field to items), page)

private fun Overview.totals() = obj("income" to income.takeIf { hasIncome }, "expense" to expense.takeIf { hasExpense },
    "balance" to balance.takeIf { hasIncome && hasExpense }, "count" to count, "dailyAverage" to dailyAverage)

private fun Stat.values() = obj("name" to name, "amount" to amount.takeIf { hasAmount },
    "expense" to expense, "income" to income, "count" to count)

private fun List<Stat>.weekly(): List<JsonObject> {
    val weeks = try {
        groupBy { LocalDate.parse(it.name).with(DayOfWeek.MONDAY) }
    } catch (_: DateTimeParseException) {
        // 旧服务可能仅提供展示标签，无法推断它们对应的日期。
        return map { it.values() }
    }
    return weeks.toSortedMap().map { (monday, days) ->
        fun sum(value: (Stat) -> Double?) = days.mapNotNull(value).takeIf { it.isNotEmpty() }
            ?.sumOf { it.toBigDecimal() }
        obj("name" to monday.toString(), "amount" to sum { if (it.hasAmount) it.amount else null },
            "expense" to sum { it.expense }, "income" to sum { it.income },
            "count" to days.mapNotNull { it.count }.takeIf { it.size == days.size }?.sumOf { it.toLong() })
    }
}

private fun AccountBalance.details() = obj("name" to name, "type" to type, "currency" to currency,
    "balance" to balance, "creditLimit" to creditLimit, "billDay" to billDay)

private fun Long?.timeText() = this?.takeIf { it > 0 }?.let(::minute)

internal fun categoryEntry(book: String, type: String, name: String, parent: String?) =
    obj("book" to book, "type" to type, "name" to name, "parent" to parent,
        "path" to if (parent == null) name else "$parent - $name")

/** 显式选取每种工具的业务字段，未提供的数值保持缺失，不传图标、URL 或原响应。 */
internal suspend fun YiMuMcpClient.readStatistics(q: StatsQuery, privacy: AgentPrivacy): ReadStats {
    val period = q.window?.period
    return when (q.metric) {
        "overview" -> ReadStats(getPeriodOverview(checkNotNull(period)).totals())
        "compare_periods" -> {
            val result = comparePeriods(checkNotNull(period), checkNotNull(q.comparison).period,
                checkNotNull(q.direction), q.withSubCategory)
            val data = obj("type" to result.type, "current" to result.current.totals(),
                "previous" to result.previous.totals(), "diff" to result.diff,
                "changePercent" to result.changePercent, "note" to result.note.ifBlank { null })
            statRows(result.categories.map {
                obj("name" to it.name, "subCategory" to it.subCategory.ifBlank { null },
                    "a" to it.a, "b" to it.b, "diff" to it.diff, "changePercent" to it.changePercent)
            }, data, "categories")
        }
        "category_stats" -> statRows(getCategoryStats(checkNotNull(period),
            checkNotNull(q.direction), q.withSubCategory).map { it.values() })
        "time_stats" -> {
            val byWeek = q.granularity == "week"
            val stats = getTimeStats(checkNotNull(period), if (byWeek) "day" else q.granularity)
            statRows(if (byWeek) stats.weekly() else stats.map { it.values() })
        }
        "tag_stats" -> statRows(getTagStats(checkNotNull(period), q.direction, q.mergeSubTags).map { it.values() })
        "budget" -> {
            val result = getBudget(checkNotNull(q.window?.month))
            val data = obj("configured" to result.configured, "tip" to result.tip.ifBlank { null })
            if (result.configured) {
                data.addProperty("total", result.total)
                data.addProperty("spent", result.spent)
                data.addProperty("remaining", result.remaining)
            }
            statRows(result.customBudgets.map {
                obj("name" to it.name, "total" to it.total, "spent" to it.spent, "remaining" to it.remaining)
            }, data, "customBudgets")
        }
        "upcoming" -> statRows(getUpcoming(q.days).map {
            obj("name" to it.name, "time" to it.time.timeText(), "amount" to it.amount, "type" to it.type)
        })
        "debts" -> {
            val result = listDebts(q.includeSettled)
            statRows(result.items.map {
                obj("account" to it.account, "type" to it.type, "amount" to it.amount, "remaining" to it.remaining)
            }, obj("totalReceivable" to result.totalReceivable, "totalPayable" to result.totalPayable,
                "homeLoanRemainingPrincipal" to result.homeLoanRemainingPrincipal,
                "instalmentRemaining" to result.instalmentRemaining, "note" to result.note.ifBlank { null }))
        }
        "reimbursements" -> {
            val page = listReimbursements(q.includeEnded, q.limit, q.offset)
            statRows(page.items.map {
                obj("billId" to privacy.reference(it.billId), "status" to it.status, "amount" to it.amount,
                    "remark" to it.remark, "reimbursed" to it.reimbursed, "pending" to it.pending,
                    "time" to it.time.timeText(), "category" to it.category, "account" to it.account)
            }, page = page)
        }
        "investments" -> statRows(listInvestments(q.book).map {
            obj("name" to it.name, "balance" to it.balance, "profit" to it.profit, "shares" to it.shares,
                "cost" to it.cost, "currentPrice" to it.currentPrice, "priceTime" to it.priceTime.ifBlank { null },
                "marketValue" to it.marketValue, "currency" to it.currency.ifBlank { null })
        })
        "accounts" -> {
            val snapshot = listAccountsSnapshot(q.book, q.includeInvestments)
            ReadStats(obj("balancesAvailable" to true, "investmentMarketValue" to snapshot.investmentMarketValue),
                linkedMapOf("items" to snapshot.accounts.map { it.details() },
                    "debtAccounts" to snapshot.debtAccounts.map { it.details() },
                    "currencyTotals" to snapshot.currencyTotals.map {
                        obj("currency" to it.currency, "total" to it.total, "assets" to it.assets,
                            "liabilities" to it.liabilities)
                    }))
        }
        "account_flow" -> {
            val page = queryAccountFlow(checkNotNull(q.account), checkNotNull(period), q.limit, q.offset)
            statRows(page.items.map {
                obj("id" to privacy.reference(it.id), "time" to it.time.timeText(), "type" to it.type,
                    "amount" to it.amount, "balance" to it.balance, "remark" to it.remark,
                    "category" to it.category, "currency" to it.currency.ifBlank { null })
            }, obj("balance" to page.balance), page = page)
        }
        "investment_records" -> {
            val page = queryInvestmentRecords(q.investment, checkNotNull(q.direction), period, q.limit, q.offset)
            statRows(page.items.map {
                obj("id" to privacy.reference(it.id), "time" to it.time.timeText(), "type" to it.type,
                    "investment" to it.investment, "amount" to it.amount, "shares" to it.shares,
                    "price" to it.price, "fee" to it.fee, "remark" to it.remark)
            }, page = page)
        }
        "books" -> statRows(listBooks().map { obj("name" to it.name, "isDefault" to it.isDefault) })
        "categories" -> {
            val book = q.book ?: listBooks().let { books ->
                (books.firstOrNull { it.isDefault } ?: books.firstOrNull())?.name
            } ?: return statRows(emptyList())
            val rows = listCategories(book).filter { q.direction == null || it.type == q.direction }
            val names = rows.associate { (it.type to it.id) to it.name }
            statRows(rows.map { categoryEntry(book, it.type, it.name, names[it.type to it.parentId]) },
                obj("book" to book))
        }
        "tags" -> statRows(listTags().map { obj("name" to it.name, "group" to it.group) })
        "write_log" -> statRows(listWriteLog(minOf(50, q.offset + q.limit + 1)).map {
            obj("id" to privacy.reference(it.id), "action" to it.action, "summary" to it.summary,
                "time" to it.time.timeText(), "undone" to it.undone)
        })
        else -> invalid("metric")
    }
}
