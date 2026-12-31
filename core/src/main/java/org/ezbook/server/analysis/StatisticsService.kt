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
 *   limitations under the License.
 */

package org.ezbook.server.analysis

import java.util.Locale

/**
 * 统计服务：根据时间范围智能选择聚合粒度，只统计基础收入支出。
 */
object StatisticsService {

    /**
     * 为WebView生成完整的消费分析数据
     * 返回Map格式，供summary.html使用
     */
    suspend fun buildSummaryForWebView(
        startTime: Long,
        endTime: Long,
        period: String,
        config: AnalysisLedger? = AnalysisLedger.provider(),
        base: String? = null,
    ): Map<String, Any?> {
        val window = SummaryPeriod(startTime, endTime)
        val periodDays = window.days
        val figures = PeriodFigures.load(startTime, endTime, base, config)
        val current = figures.metrics()
        val previous = PeriodFigures.load(window.previousStart, window.previousEnd, figures.base, config).metrics()
        val hours = ChartSeriesBuilder.buildHourStats(figures.expenses)
        val expenses = current.expenseCategories.sumOf { it.count }
        val incomes = current.incomeCategories.sumOf { it.count }

        return buildMap {
            put("period", period)
            putAll(current.report(periodDays, previous, forModel = false))
            put("bills", emptyList<Any>()) // 图表不下发逐笔明细
            put("overview", mapOf(
                "totalTransactions" to current.totalTransactions,
                "netIncome" to current.netIncome,
                "savingsRate" to current.savingsRate,
                "incomeChange" to formatChange(current.income, previous.income),
                "expenseChange" to formatChange(current.expense, previous.expense),
                "dailyTransactions" to current.totalTransactions / periodDays.toDouble(),
            ))
            put("dailyStats", mapOf(
                "totalExpenseCount" to expenses,
                "totalIncomeCount" to incomes,
                "dailyExpenseFreq" to expenses / periodDays.toDouble(),
                "dailyIncomeFreq" to incomes / periodDays.toDouble(),
            ))
            putAll(ChartSeriesBuilder.build(current, periodDays, figures.expenses, hours))
            putAll(ConsumptionInsightsBuilder.build(current, periodDays, figures.expenses, hours))
        }
    }

    /**
     * 计算同比变化百分比文本
     */
    private fun formatChange(current: Double, last: Double): String {
        if (last == 0.0) return when {
            current > 0 -> "+100%"
            current < 0 -> "-100%"
            else -> "0%"
        }
        val change = (current - last) / kotlin.math.abs(last) * 100
        return String.format(Locale.US, "%+.1f%%", change)
    }
}
