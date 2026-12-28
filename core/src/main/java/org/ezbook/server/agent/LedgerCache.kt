package org.ezbook.server.agent

import org.ezbook.server.ledger.yimu.belongsToEndpoint
import com.google.gson.JsonObject
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.CachedBill
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.localRow
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.ledger.yimu.offlineRows
import org.ezbook.server.ledger.yimu.remoteRows
import org.ezbook.server.ledger.yimu.tags

internal const val YIMU = "yimu_mcp"

internal suspend fun AppDatabase.cached(window: Window, config: YiMuMcpConfig) =
    (if (config.enabled) remoteRows(window.start, window.end, config.endpointChangedAt)
    else offlineRows(window.start, window.end, config.endpointChangedAt)).filter { window.includes(it.row) }

/** 本地主账本和 URI 的已记记录只取本地父单，不访问一木镜像、写入关联或退款调整。 */
internal suspend fun AppDatabase.ledgerRows(
    config: YiMuMcpConfig?, window: Window?, ids: List<String>? = null,
): List<CachedBill> {
    if (config != null) {
        if (window != null) return cached(window, config)
        // 指定一木 ID 不受默认月份限制。先限缩镜像日期，再沿用已退款原消费的净额投影。
        val targets = externalBillDao().findRemote(checkNotNull(ids)).filter { it.belongsToEndpoint(config.endpointChangedAt) }
        if (targets.isEmpty()) return emptyList()
        return remoteRows(targets.minOf { it.time }, targets.maxOf { it.time }, config.endpointChangedAt)
    }
    val bills = if (window == null) checkNotNull(ids).mapNotNull { it.toLongOrNull()?.let { id -> billInfoDao().queryId(id) } }
        else billInfoDao().getBillsByTimeRange(window.start, window.end)
    return bills.mapNotNull { bill ->
        if (bill.groupId != -1L || bill.state != BillState.Synced ||
            window?.period?.book?.let { it != bill.bookName } == true) return@mapNotNull null
        CachedBill(bill.localRow().copy(remoteId = bill.id.toString()), bill)
    }
}

internal fun List<CachedBill>.filtered(query: BillQuery): List<CachedBill> {
    val rows = filter { !it.missingRate && query.accepts(it.row) && it.matches(query) }
    return when (query.sort) {
        "amount_desc" -> rows.sortedByDescending { it.row.money }
        "amount_asc" -> rows.sortedBy { it.row.money }
        "time_asc" -> rows.sortedBy { it.row.time }
        else -> rows.sortedByDescending { it.row.time }
    }
}

internal fun BillQuery.accepts(row: ExternalBillModel) =
    (ids == null || row.remoteId in ids) && (book == null || row.bookName == book) &&
        (includeExcluded || !row.isExcluded) && (type == "all" || type == row.type)

internal fun Window.includes(row: ExternalBillModel) =
    row.time in start..end && (period.book == null || row.bookName == period.book)

internal fun ExternalBillModel.details(privacy: AgentPrivacy): JsonObject {
    val labels = privacy.tags(tags())
    // 本地分类显示为分开的父子字段，需同时保护拆分前的原值。
    val hidePath = subCategory.isNotEmpty() && privacy.redact("$category-$subCategory") == "***"
    return obj("id" to privacy.reference(remoteId), "time" to minute(time), "amount" to money, "type" to type, "book" to bookName,
        "category" to if (hidePath) "***" else category, "subCategory" to if (hidePath) "***" else subCategory,
        "account" to account, "toAccount" to toAccount,
        "remark" to remark, "location" to location, "tags" to labels.take(20), "tagsTruncated" to (labels.size > 20),
        "isExcluded" to isExcluded, "notIntoBudget" to isNotBudget, "currency" to currency.ifBlank { null })
}
