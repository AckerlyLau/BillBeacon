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

import org.ezbook.server.db.model.BillSummaryModel
import org.ezbook.server.db.model.CategoryStatsModel
import org.ezbook.server.tools.roundAmount

internal object ConsumptionInsightsBuilder {
    fun build(metrics: PeriodMetrics, days: Long, expenses: List<BillSummaryModel>, hours: HourStats) = mapOf(
        "timeInsight" to buildTimeInsight(hours),
        "categoryInsight" to buildCategoryInsight(
            metrics.expenseCategories, metrics.incomeCategories, metrics.grossExpense, metrics.income,
        ),
        "insights" to buildInsightsData(expenses, metrics.expenseCategories, metrics.grossExpense,
            metrics.netIncome, metrics.income, days),
    )

    private fun buildTimeInsight(hourStats: HourStats): Map<String, Any?> {
        val (hours, amounts, counts) = hourStats

        var peakIndex = 0
        var peakAmount = 0.0
        amounts.forEachIndexed { index, amount ->
            if (amount > peakAmount) {
                peakAmount = amount
                peakIndex = index
            }
        }

        val nightAmount = amounts.filterIndexed { index, _ -> index !in 6..<22 }.sum()
        val dayAmount = amounts.filterIndexed { index, _ -> index in 6..21 }.sum()
        val total = nightAmount + dayAmount
        val nightRatio = if (total > 0) (nightAmount / total * 100) else 0.0

        val (patternText, patternTag) = when {
            nightRatio > 30 -> "夜猫子型" to "tag-danger"
            nightRatio > 20 -> "深夜消费较多" to "tag-warning"
            else -> "消费较规律" to "tag-success"
        }

        return mapOf(
            "peakHour" to (hours.getOrNull(peakIndex) ?: "00:00"),
            "peakAmount" to peakAmount,
            "peakCount" to (counts.getOrNull(peakIndex) ?: 0),
            "nightRatio" to nightRatio,
            "patternText" to patternText,
            "patternTag" to patternTag
        )
    }

    /**
     * 构建分类洞察数据
     */
    private fun buildCategoryInsight(
        expenseCategories: List<CategoryStatsModel>,
        incomeCategories: List<CategoryStatsModel>,
        totalExpense: Double,
        totalIncome: Double
    ): Map<String, Any?> {
        val expenseTop = expenseCategories.firstOrNull()
        val incomeTop = incomeCategories.firstOrNull()

        return mapOf(
            "expense" to mapOf(
                "category" to (expenseTop?.cateName ?: ""),
                "amount" to (expenseTop?.amount ?: 0.0),
                "percentage" to if (totalExpense > 0) ((expenseTop?.amount
                    ?: 0.0) / totalExpense * 100) else 0.0,
                "count" to (expenseTop?.count ?: 0),
                "avgPerTransaction" to (expenseTop?.takeIf { it.count > 0 }?.let { it.amount / it.count } ?: 0.0)
            ),
            "income" to mapOf(
                "category" to (incomeTop?.cateName ?: ""),
                "amount" to (incomeTop?.amount ?: 0.0),
                "percentage" to if (totalIncome > 0) ((incomeTop?.amount
                    ?: 0.0) / totalIncome * 100) else 0.0,
                "count" to (incomeTop?.count ?: 0),
                "avgPerTransaction" to (incomeTop?.takeIf { it.count > 0 }?.let { it.amount / it.count } ?: 0.0)
            )
        )
    }

    /**
     * 构建消费洞察数据
     */
    private fun buildInsightsData(
        expenses: List<BillSummaryModel>,
        expenseCategories: List<CategoryStatsModel>,
        totalExpense: Double,
        netIncome: Double,
        totalIncome: Double,
        periodDays: Long
    ): Map<String, Any?> {
        val topCategory = expenseCategories.firstOrNull()
        val totalExpenseCount = expenseCategories.sumOf { it.count }
        val avgExpensePerTransaction =
            if (totalExpenseCount > 0) totalExpense / totalExpenseCount else 0.0

        // 拿铁因子（小额消费）
        val small = expenses.filter { it.money < 100 }
        val latteAmount = small.sumOf { it.money }.roundAmount()
        val latteCount = small.size
        val large = expenses.filter { it.money >= 1000 }
        val largeAmount = large.sumOf { it.money }.roundAmount()
        val largeRatio = if (totalExpense > 0) (largeAmount / totalExpense * 100) else 0.0

        // 周末消费
        val weekendAmount = expenses.sumOf {
            if (it.localTime().dayOfWeek.value >= 6) it.money else 0.0
        }.roundAmount()
        val weekendRatio = if (totalExpense > 0) (weekendAmount / totalExpense * 100) else 0.0

        // 消费画像与标签
        val profile = mapOf(
            "text" to resolveProfileText(topCategory?.cateName),
            "category" to (topCategory?.cateName ?: "理性消费"),
            "avgExpense" to avgExpensePerTransaction
        )
        val tags = buildInsightTags(netIncome, totalIncome, totalExpenseCount, periodDays)

        return mapOf(
            "profile" to profile,
            "tags" to tags,
            "latteFactor" to mapOf(
                "amount" to latteAmount,
                "count" to latteCount,
                "coffee" to if (latteAmount > 0) (latteAmount / 30) else 0.0,
                "suggestion" to ""
            ),
            "largeExpense" to mapOf(
                "amount" to largeAmount,
                "count" to large.size,
                "ratio" to largeRatio,
                "suggestion" to ""
            ),
            "weekend" to mapOf(
                "amount" to weekendAmount,
                "ratio" to weekendRatio,
                "suggestion" to ""
            )
        )
    }

    /**
     * 构建洞察标签
     */
    private fun buildInsightTags(
        netIncome: Double,
        totalIncome: Double,
        totalExpenseCount: Int,
        periodDays: Long
    ): List<Map<String, String>> {
        val tags = mutableListOf<Map<String, String>>()
        val savingsRate = if (totalIncome > 0) (netIncome / totalIncome * 100) else 0.0
        val avgFreq = if (periodDays > 0) totalExpenseCount / periodDays.toDouble() else 0.0

        when {
            savingsRate > 30 -> tags.add(mapOf("text" to "储蓄达人", "class" to "tag-success"))
            totalIncome > 0 && savingsRate < 10 -> tags.add(mapOf("text" to "月光族", "class" to "tag-danger"))
        }

        when {
            avgFreq > 5 -> tags.add(mapOf("text" to "高频消费", "class" to "tag-warning"))
            avgFreq < 2 -> tags.add(mapOf("text" to "理性消费", "class" to "tag-success"))
        }

        return tags
    }

    /**
     * 根据消费分类判断画像类型
     */
    private fun resolveProfileText(category: String?): String {
        val name = category?.trim().orEmpty()
        if (name.isEmpty()) return "理性消费者"

        // 正则匹配：覆盖常见命名差异
        val regexMatch = listOf(
            Regex("美食|餐|外卖") to "美食爱好者",
            Regex("交通|出行") to "出行达人",
            Regex("购物") to "购物狂热者",
            Regex("鞋子|衣服|服饰|穿搭") to "潮流穿搭派",
            Regex("住房|房租|水电") to "安居乐业型",
            Regex("娱乐|电影") to "文艺青年",
            Regex("游戏") to "游戏玩家",
            Regex("医疗|健康") to "健康关注者",
            Regex("教育|学习") to "终身学习者",
            Regex("数码|电子") to "数码达人",
            Regex("旅行|酒店") to "旅行达人",
            Regex("亲子|母婴") to "暖心父母",
            Regex("健身|运动") to "活力健身派",
            Regex("宠物") to "铲屎官"
        )
        regexMatch.firstOrNull { (regex, _) -> regex.containsMatchIn(name) }
            ?.let { return it.second }

        return "理性消费者"
    }

}


