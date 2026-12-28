/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import org.ezbook.server.analysis.AnalysisLedger
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.AmountRow
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse

fun YiMuMcpConfig.analysisLedger(): AnalysisLedger? = if (enabled) YiMuAnalysisLedger(this) else null

/** 一木返回已冲减的净额，仅按有效关联补商户，不叠加本地父单或再次应用退款。 */
private data class YiMuAnalysisLedger(private val config: YiMuMcpConfig) : AnalysisLedger {
    override suspend fun amountRows(start: Long, end: Long): List<AmountRow> = try {
        val query = BillQuery(startDate = localDate(start), endDate = localDate(end), includeExcluded = true)
        val rows = YiMuConnection.client(config).queryAllBills(query, requireComplete = true)
        if (rows.any { it.time <= 0L || it.type.isBlank() || !it.money.isFinite() }) invalidResponse()
        val included = rows.filter { it.time in start..end && !it.isExcluded &&
            (it.type == "income" || it.type == "expense" || it.type == "refund") }
        val audit = Db.get().mcpWriteAuditDao()
        val context = included.map { it.remoteId }.chunked(400)
            .flatMap { audit.contexts(it, config.endpointChangedAt) }
            .distinctBy { it.remoteBillId }.associate { it.remoteBillId to it.local }
        included.map { row ->
            val local = context[row.remoteId]
            val type = when (row.type) {
                "income" -> BillType.Income
                "refund" -> BillType.IncomeRefund
                else -> BillType.Expend
            }
            AmountRow(row.time, type, row.money, row.currency, 0, row.path(),
                local?.shopName.orEmpty(), local?.shopItem.orEmpty())
        }
    } catch (e: McpException) {
        throw AnalysisLedger.Unavailable(e.diagnostic())
    }
}
