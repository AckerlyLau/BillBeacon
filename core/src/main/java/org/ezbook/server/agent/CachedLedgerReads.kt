/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.CacheTotals
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.localDate
import org.ezbook.server.ledger.yimu.path
import org.ezbook.server.ledger.yimu.tags
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.YearMonth

/** 两种本地目录都只给出已保存的名字与类型，绝不把额度、估值或空值当成实时余额。 */
private suspend fun AppDatabase.directory(q: StatsQuery): ReadStats? = when (q.metric) {
    "accounts" -> statRows(assetsDao().load().map { obj("name" to it.name, "type" to it.type.name) },
        obj("balancesAvailable" to false))
    "books" -> {
        val catalog = catalog()
        val default = catalog.effectiveBook("")
        statRows(catalog.books.keys.map { obj("name" to it, "isDefault" to (it == default)) })
    }
    "categories" -> {
        val catalog = catalog()
        val book = q.book ?: catalog.effectiveBook("")
        val rows = catalog.categories[book].orEmpty().flatMap { (type, paths) ->
            val direction = if (type == BillType.Income.name) "income" else "expense"
            if (q.direction != null && direction != q.direction) emptyList() else paths.map { path ->
                val (parent, child) = CategoryPath.split(path, direction == "income")
                categoryEntry(book, direction, child.ifBlank { parent }, parent.takeIf { child.isNotBlank() })
            }
        }
        statRows(rows, obj("book" to book))
    }
    "tags" -> statRows(tagDao().list().map { obj("name" to it.name, "group" to it.group) })
    else -> null
}

private fun ExternalBillModel.signedAmount() =
    if (type == "refund") -money.toBigDecimal() else money.toBigDecimal()

private fun List<ExternalBillModel>.totals(direction: String?): JsonObject {
    val income = filter { it.type == "income" }.sumOf { it.signedAmount() }
    val expense = filter { it.type != "income" }.sumOf { it.signedAmount() }
    return obj("income" to income.takeUnless { direction == "expense" },
        "expense" to expense.takeUnless { direction == "income" },
        "balance" to (income - expense).takeIf { direction == null }, "count" to size)
}

private fun CacheTotals.report(direction: String? = null) = included.totals(direction).apply {
    if (missing > 0) addProperty("missingRateCount", missing)
}

private fun List<ExternalBillModel>.byCategory(q: StatsQuery) =
    groupBy { if (q.withSubCategory == false) it.category else it.path() }

private fun compare(q: StatsQuery, current: CacheTotals, previous: CacheTotals): ReadStats {
    fun change(a: BigDecimal, b: BigDecimal): JsonObject {
        val diff = a - b
        val percent = if (b.signum() > 0) diff.movePointRight(2).divide(b, 2, RoundingMode.HALF_UP) else null
        return obj("diff" to diff, "changePercent" to percent)
    }
    fun CacheTotals.groups() = included.byCategory(q).mapValues { (_, rows) -> rows.sumOf { it.signedAmount() } }
    val a = current.groups()
    val b = previous.groups()
    val data = change(a.values.sumOf { it }, b.values.sumOf { it }).apply {
        add("current", current.report(q.direction))
        add("previous", previous.report(q.direction))
    }
    val rows = (a.keys + b.keys).map { category ->
        val first = a[category] ?: BigDecimal.ZERO
        val second = b[category] ?: BigDecimal.ZERO
        change(first, second).apply {
            addProperty("name", category)
            addProperty("a", first)
            addProperty("b", second)
        }
    }
    return statRows(rows, data, "categories")
}

internal suspend fun AppDatabase.readCachedStats(
    q: StatsQuery, config: YiMuMcpConfig?, privacy: AgentPrivacy,
): ReadStats? {
    if (q.metric !in setOf("overview", "category_stats", "time_stats", "tag_stats", "compare_periods"))
        return directory(q)

    val base = SettingUtils.baseCurrency()
    suspend fun load(window: Window): CacheTotals {
        val rows = ledgerRows(config, window)
        val type = q.direction ?: return CacheTotals(rows, base)
        // 退款冲减支出。先筛方向，笔数和缺汇率提示也只统计该方向。
        return CacheTotals(rows.filter { it.row.type == type || type == "expense" && it.row.type == "refund" }, base)
    }
    val totals = load(checkNotNull(q.window))
    val current = totals.included
    val groups = when (q.metric) {
        "overview" -> return ReadStats(totals.report())
        "compare_periods" -> return compare(q, totals, load(checkNotNull(q.comparison)))
        "category_stats" -> current.byCategory(q)
        "time_stats" -> current.groupBy {
            val date = localDate(it.time)
            when (q.granularity) {
                "month" -> YearMonth.from(date).toString()
                "week" -> date.with(DayOfWeek.MONDAY).toString()
                else -> date.toString()
            }
        }.toSortedMap()
        "tag_stats" -> {
            val parents = if (q.mergeSubTags == true)
                tagDao().list().filter { it.group.isNotBlank() }.associate { it.name to it.group } else emptyMap()
            current.flatMap { row ->
                privacy.tags(row.tags()).map { parents[it] ?: it }.distinct().map { it to row }
            }.groupBy({ it.first }, { it.second })
        }
        else -> invalid("metric")
    }
    return statRows(groups.map { (name, bills) ->
        bills.totals(q.direction).apply {
            addProperty("name", name)
            q.direction?.let { add("amount", get(it)) }
        }
    }, obj("missingRateCount" to totals.missing))
}
