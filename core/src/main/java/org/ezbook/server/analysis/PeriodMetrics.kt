/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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
 *  limitations under the License.
 */

package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.db.model.ShopStatsModel
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

// 统计页和 AI 的区间都包含结束毫秒。月卡单独使用下月月初作为开区间上界。
internal class SummaryPeriod(start: Long, end: Long, zone: ZoneId = ZoneId.systemDefault()) {
    init { require(start <= end) }
    private val first = Instant.ofEpochMilli(start).atZone(zone)
    private val last = Instant.ofEpochMilli(end).atZone(zone)
    val days = (ChronoUnit.DAYS.between(first.toLocalDate(), last.toLocalDate()) + 1).coerceAtLeast(1)
    val previousEnd = Math.subtractExact(start, 1L)
    val previousStart = if (first == first.toLocalDate().atStartOfDay(zone) &&
        last.plusNanos(1_000_000) == last.toLocalDate().plusDays(1).atStartOfDay(zone)) {
        first.toLocalDate().minusDays(days).atStartOfDay(zone).toInstant().toEpochMilli()
    } else Math.subtractExact(previousEnd, Math.subtractExact(end, start))
}

/** 图表和 AI 分析共用的周期指标。所有金额已经用账单汇率快照折算。 */
@ConsistentCopyVisibility
data class PeriodMetrics internal constructor(
    val income: Double,
    val expense: Double,
    val grossExpense: Double,
    val refund: Double,
    val baseCurrency: String,
    val missingRateCount: Int,
    val bills: List<BillSummaryModel>,
    val expenseCategories: List<CategoryStatsModel>,
    val incomeCategories: List<CategoryStatsModel>,
    val shops: List<ShopStatsModel>,
    val frequentShops: List<ShopStatsModel>,
) {
    val netIncome get() = income - expense
    val savingsRate get() = percentage(netIncome, income)
    val expenseIncomeRatio get() = percentage(expense, income)
    val totalTransactions get() = bills.size + missingRateCount

    // 在输出边界保持历史 JSON 字段名，避免 Web 图表与 AI 输入分头计算。
    private fun comparison() = mapOf(
        "totalIncome" to income,
        "totalExpense" to expense,
        "missingRateCount" to missingRateCount,
        "savingsRate" to savingsRate,
        "expenseIncomeRatio" to expenseIncomeRatio,
    )

    internal fun report(days: Long, previous: PeriodMetrics, forModel: Boolean): Map<String, Any> {
        fun List<CategoryStatsModel>.rows(total: Double) = map {
            mapOf("category" to it.cateName, "amount" to it.amount, "count" to it.count,
                "percentage" to percentage(it.amount, total), "avgPerDay" to it.amount / days)
        }
        fun List<ShopStatsModel>.rows() = map {
            mapOf("merchant" to it.shopName, "amount" to it.amount, "count" to it.count)
        }
        // 仅在模型输入边界限制明细数量，汇总值和频次榜不受截断影响。
        val expenses = if (forModel) expenseCategories.take(50) else expenseCategories
        val incomes = if (forModel) incomeCategories.take(50) else incomeCategories
        val history = if (forModel) {
            val last = previous.expenseCategories.associateBy { it.cateName }
            expenses.map {
                mapOf("category" to it.cateName, "currentAmount" to it.amount,
                    "lastPeriodAmount" to (last[it.cateName]?.amount ?: 0.0))
            }
        } else emptyList()
        return mapOf(
            "periodDays" to days,
            "basicStats" to comparison() + mapOf(
                "grossExpense" to grossExpense, "refund" to refund, "baseCurrency" to baseCurrency,
                "hasIncome" to (income > 0), "avgIncomePerDay" to income / days,
                "avgExpensePerDay" to expense / days,
            ),
            "expenseByCategory" to expenses.rows(grossExpense),
            "incomeByCategory" to incomes.rows(income),
            "historicalData" to mapOf("lastPeriod" to previous.comparison(), "categoryHistory" to history),
            "merchantAnalysis" to mapOf("topByAmount" to shops.rows(), "topByFrequency" to frequentShops.rows()),
        )
    }

    private fun percentage(amount: Double, total: Double) = if (total > 0) amount / total * 100 else 0.0
}

internal fun PeriodFigures.metrics() = PeriodMetrics(
    income, expense, grossExpense, refund, base, missingRateCount, bills,
    categories(BillType.Expend), categories(BillType.Income), shops(), frequentShops(),
)

internal fun BillSummaryModel.localTime() = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
