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

import com.google.gson.Gson
import org.ezbook.server.tools.LedgerTime

/**
 * 账单摘要服务 - 生成 AI 分析所需的数据
 */
object SummaryService {
    private val gson = Gson()

    suspend fun getPeriodData(
        startTime: Long, endTime: Long, config: AnalysisLedger? = AnalysisLedger.provider(),
    ): PeriodMetrics = PeriodFigures.load(startTime, endTime, config = config).metrics()

    /**
     * 生成财务分析数据 JSON
     */
    suspend fun generateSummary(
        startTime: Long, endTime: Long, periodName: String, config: AnalysisLedger? = AnalysisLedger.provider(),
    ): String {
        val period = SummaryPeriod(startTime, endTime)

        val current = getPeriodData(startTime, endTime, config)
        if (current.income == 0.0 && current.grossExpense == 0.0 && current.refund == 0.0 && current.missingRateCount == 0) return ""
        val last = PeriodFigures.load(period.previousStart, period.previousEnd, current.baseCurrency, config).metrics()

        return buildFinancialJson(periodName, startTime, endTime, current, last)
    }

    /**
     * 构建财务分析 JSON
     */
    internal fun buildFinancialJson(
        periodName: String,
        startTime: Long,
        endTime: Long,
        current: PeriodMetrics,
        last: PeriodMetrics
    ): String {
        val periodDays = SummaryPeriod(startTime, endTime).days

        val bills = current.bills.take(1000).map { bill ->
            mapOf(
                "type" to bill.type,
                "amount" to bill.money,
                "category" to bill.cateName,
                "merchant" to bill.shopName,
                "item" to bill.shopItem,
                "time" to bill.time,
                "date" to LedgerTime.DATE.format(bill.time),
                "hour" to bill.localTime().hour,
            )
        }
        return gson.toJson(mapOf("period" to periodName) +
            current.report(periodDays, last, forModel = true) + ("bills" to bills))
    }
}
