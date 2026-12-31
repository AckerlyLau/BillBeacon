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

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.tools.roundAmount
import java.util.Locale

internal data class HourStats(val hours: List<String>, val amounts: List<Double>, val counts: List<Int>) {
    fun asMap() = mapOf("hours" to hours, "amounts" to amounts, "counts" to counts)
}

/** 图表序列始终按完整周期计算。 */
internal object ChartSeriesBuilder {
    private const val DAYS_IN_MONTH = 31L
    private const val DAYS_IN_YEAR = 365L

    fun build(metrics: PeriodMetrics, days: Long, expenses: List<BillSummaryModel>, hours: HourStats) = mapOf(
        "trend" to buildTrendData(metrics.bills, days),
        "hourStats" to hours.asMap(),
        "heatmap" to buildHeatmapData(expenses),
        "amountDistribution" to buildAmountDistribution(expenses),
        "scatter" to buildScatterData(metrics.expenseCategories),
        "wordCloud" to buildWordCloudData(metrics.expenseCategories),
    )

    private fun buildTrendData(bills: List<BillSummaryModel>, periodDays: Long): Map<String, Any?> {
        val length = when {
            periodDays > DAYS_IN_YEAR -> 4
            periodDays > DAYS_IN_MONTH -> 7
            else -> 10
        }
        val groups = bills.groupBy { it.localTime().toLocalDate().toString().take(length) }.toSortedMap()
        val incomes = groups.values.map { rows ->
            rows.sumOf { if (it.type == BillType.Income) it.money else 0.0 }.roundAmount()
        }
        val expenses = groups.values.map { rows ->
            rows.sumOf {
                when (it.type) {
                    BillType.Expend -> it.money
                    BillType.IncomeRefund -> -it.money
                    else -> 0.0
                }
            }.roundAmount()
        }
        return mapOf("labels" to groups.keys.toList(), "incomes" to incomes, "expenses" to expenses)
    }

    fun buildHourStats(expenses: List<BillSummaryModel>): HourStats {
        val groups = expenses.groupBy { it.localTime().hour }
        val hours = (0..23).map { String.format(Locale.US, "%02d", it) }
        val amounts = (0..23).map { groups[it].orEmpty().sumOf { it.money }.roundAmount() }
        val counts = (0..23).map { groups[it].orEmpty().size }
        return HourStats(hours, amounts, counts)
    }

    /**
     * 构建消费生物钟热力图数据（2小时为一个桶）
     */
    private fun buildHeatmapData(expenses: List<BillSummaryModel>): Map<String, Any?> {
        val weekDays = listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        val hours = (0..11).map { index ->
            val startHour = index * 2
            String.format(Locale.US, "%02d:00", startHour)
        }
        val matrix = Array(7) { DoubleArray(12) }
        for (bill in expenses) {
            val time = bill.localTime()
            matrix[time.dayOfWeek.value % 7][time.hour / 2] += bill.money
        }

        val values = mutableListOf<List<Any>>()
        var maxValue = 0.0
        for (day in 0..6) {
            for (hour in 0..11) {
                val amount = matrix[day][hour].roundAmount()
                if (amount > maxValue) {
                    maxValue = amount
                }
                values.add(listOf(hour, day, amount))
            }
        }

        return mapOf(
            "weekDays" to weekDays,
            "hours" to hours,
            "values" to values,
            "maxValue" to maxValue
        )
    }

    /**
     * 构建金额分布统计数据
     */
    private fun buildAmountDistribution(expenses: List<BillSummaryModel>): Map<String, Any?> {
        val buckets = listOf("0-50", "50-100", "100-200", "200-500", "500-1000", "1000+")
        val thresholds = listOf(50, 100, 200, 500, 1000)
        val counts = IntArray(buckets.size)
        for (bill in expenses) counts[thresholds.count { bill.money >= it }]++
        return mapOf("labels" to buckets, "counts" to counts.toList())
    }

    private fun buildScatterData(expenseCategories: List<CategoryStatsModel>): Map<String, Any?> {
        if (expenseCategories.isEmpty()) {
            return mapOf("points" to emptyList<Any>())
        }

        val freqList = expenseCategories.map { it.count }.sorted()
        val avgList = expenseCategories.map { it.amount / it.count }.sorted()
        val medianFreq = freqList[freqList.size / 2]
        val medianAvg = avgList[avgList.size / 2]

        val points = expenseCategories.map { cat ->
            val avgPrice = if (cat.count > 0) (cat.amount / cat.count) else 0.0
            val color = when {
                cat.count > medianFreq && avgPrice > medianAvg -> "#ef4444"
                cat.count > medianFreq && avgPrice <= medianAvg -> "#f59e0b"
                cat.count <= medianFreq && avgPrice > medianAvg -> "#8b5cf6"
                else -> "#10b981"
            }
            val size = kotlin.math.sqrt(cat.count * avgPrice) / 10 + 10
            mapOf(
                "name" to cat.cateName,
                "freq" to cat.count,
                "avgPrice" to avgPrice,
                "amount" to cat.amount,
                "color" to color,
                "size" to size
            )
        }

        return mapOf(
            "medianFreq" to medianFreq,
            "medianAvg" to medianAvg,
            "points" to points
        )
    }

    /**
     * 构建消费热词云数据
     */
    private fun buildWordCloudData(
        expenseCategories: List<CategoryStatsModel>
    ): Map<String, Any?> {
        val colors =
            listOf("#3b82f6", "#10b981", "#f59e0b", "#ef4444", "#8b5cf6", "#ec4899", "#06b6d4")
        val words = mutableListOf<Map<String, Any>>()


        expenseCategories.forEach { cat ->
            words.add(
                mapOf(
                    "name" to cat.cateName,
                    "value" to (cat.amount * 1.5),
                    "color" to colors[Math.floorMod(cat.cateName.hashCode(), colors.size)]
                )
            )
        }

        return mapOf("words" to words)
    }
}
