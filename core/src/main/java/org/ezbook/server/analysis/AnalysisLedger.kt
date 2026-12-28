/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import org.ezbook.server.db.dao.AmountRow

/** 统计只依赖完整期间明细。宿主在恢复分析任务前挂载，当前期和对照期共用同一来源。 */
interface AnalysisLedger {
    suspend fun amountRows(start: Long, end: Long): List<AmountRow>

    companion object {
        @Volatile var provider: () -> AnalysisLedger? = { null }
    }

    class Unavailable(val diagnostic: String) : Exception(diagnostic)
}
