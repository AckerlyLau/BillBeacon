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

/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger

import org.ezbook.server.tools.LedgerTime
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.analysis.PeriodFigures
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import java.util.Calendar

/** 本地列表与月报的统一读入口，纯本地模式不经过外部账本或 HTTP 门面。 */
internal object LocalBillReader {
    private val defaultStates = listOf(BillState.Edited.name, BillState.Synced.name, BillState.Wait2Edit.name)

    private fun monthBounds(year: Int, month: Int): Pair<Long, Long> {
        val calendar = Calendar.getInstance().apply {
            set(year, month - 1, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = calendar.timeInMillis
        calendar.add(Calendar.MONTH, 1)
        return start to calendar.timeInMillis
    }

    suspend fun listGrouped(
        type: List<String>, year: Int? = null, month: Int? = null, keyword: String = ""
    ): List<OrderGroup> {
        val states = type.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { defaultStates }
        // 区间 DAO 包含结束毫秒。按月查询只取到次月零点前一毫秒。
        val (start, end) = if (year != null && month != null) {
            val (first, next) = monthBounds(year, month)
            first to next - 1L
        } else 0L to Long.MAX_VALUE
        return Db.get().billInfoDao().getBillsByTimeRange(start, end).asSequence()
            .filter { it.groupId == -1L && it.state.name in states }
            .filter {
                keyword.isEmpty() ||
                    it.shopName.contains(keyword, ignoreCase = true) ||
                    it.shopItem.contains(keyword, ignoreCase = true) ||
                    it.remark.contains(keyword, ignoreCase = true) ||
                    it.cateName.contains(keyword, ignoreCase = true) ||
                    it.tags.contains(keyword, ignoreCase = true) ||
                    it.accountNameFrom.contains(keyword, ignoreCase = true) ||
                    it.accountNameTo.contains(keyword, ignoreCase = true)
            }
            .sortedByDescending { it.time }
            .groupBy { LedgerTime.DATE.format(it.time) }
            .map { (date, bills) -> OrderGroup(date, bills) }
    }

    suspend fun monthlyStats(year: Int, month: Int): Map<String, Double> {
        val (start, end) = monthBounds(year, month)
        return PeriodFigures.load(start, end - 1L, config = null).totals()
    }
}

internal fun PeriodFigures.totals(): Map<String, Double> = buildMap {
    put("income", income)
    put("expense", expense)
    if (missingRateCount > 0) put("missingRateCount", missingRateCount.toDouble())
}
