package org.ezbook.server.agent

import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.yimu.BillPage
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.log.ServerLog
import java.time.LocalDate

/** 适配器传入 null 时只访问本地账本。一木只读查询不拉取、不回填镜像，也不发起复核。 */
internal class LedgerReads(
    private val db: AppDatabase,
    private val evaluator: DryRunEvaluator,
    private val config: YiMuMcpConfig?,
    private val privacy: AgentPrivacy,
) {
    private val fallbackSource = if (config == null) "local_ledger" else "local_cache"

    suspend fun read(name: String, args: JsonObject): String {
        val today = LocalDate.now()
        return when (name) {
            STATS -> {
                val query = args.statsQuery(today)
                online { it.readStatistics(query, privacy).render(query, YIMU, privacy) }
                    ?: db.readCachedStats(query, config, privacy)?.render(query, fallbackSource, privacy)
                    ?: unavailable(query.metric)
            }
            BILLS -> {
                val (window, query) = args.billQuery(today)
                bills(window, query)
            }
            RECONCILE -> {
                val requested = args.reconciliationWindow(today)
                if (config == null) return unavailable(RECONCILE)
                val window = if (requested.period.book == DefaultData.DEFAULT_BOOK_NAME)
                    requested.copy(period = requested.period.copy(book = db.defaultLedgerBook()))
                else requested
                online { client ->
                    YiMuSyncBatch.run {
                        val rows = client.queryAllBills(window.query(), requireComplete = true).checked(window.period.book)
                        db.reconcile(window, rows, evaluator, privacy, config)
                    }
                } ?: db.reconcile(window, null, evaluator, privacy, config)
            }
            else -> invalid("unknown_tool")
        }
    }

    private fun unavailable(metric: String) = privacy.result(obj(
        "metric" to metric, "source" to fallbackSource, "available" to false, "degraded" to (config != null),
        "reason" to if (config == null) "unsupported_by_ledger" else "yimu_mcp_unavailable",
    ))

    private suspend fun <T> online(read: suspend (YiMuMcpClient) -> T): T? {
        if (config == null || !config.enabled) return null
        return try {
            read(YiMuConnection.client(config))
        } catch (e: McpException) {
            currentCoroutineContext().ensureActive()
            // 明确拒绝工具或认证失败不能伪装成正常离线结果。
            if (e.kind == McpException.Kind.AUTH || e.kind == McpException.Kind.TOOL) throw e
            ServerLog.w("LedgerReads degraded=true ${e.diagnostic()}")
            null
        }
    }

    private fun List<ExternalBillModel>.checked(book: String?): List<ExternalBillModel> {
        val unique = linkedMapOf<String, ExternalBillModel>()
        for (row in this) {
            if (row.remoteId.isBlank() || row.type.isBlank() || row.time <= 0L || !row.money.isFinite()) invalidResponse()
            if (book != null && row.bookName.isBlank()) invalidResponse()
            val old = unique.putIfAbsent(row.remoteId, row)
            if (old != null && old.copy(syncedAt = row.syncedAt) != row) invalidResponse()
        }
        return unique.values.toList()
    }

    private suspend fun bills(window: Window?, query: BillQuery): String {
        fun render(rows: List<ExternalBillModel>, page: BillPage? = null, missing: Int = 0): String {
            val header = obj("source" to if (page == null) fallbackSource else YIMU,
                "degraded" to (page == null && config != null), "period" to window?.dates(),
                "offset" to query.offset, "sort" to query.sort, "includeExcluded" to query.includeExcluded)
            if (missing > 0) header.addProperty("missingRateCount", missing)
            val items = rows.take(query.limit).map { it.details(privacy) }
            return privacy.result(header, mapOf("items" to items)) { emitted ->
                // 整页已读完时服从服务端游标。因字节或条数截断时，定位原始页中第一笔未输出的账单。
                // 离线查询先筛选再分页，偏移量才等于已输出条数。
                val unread = rows.getOrNull(emitted)
                if (unread == null) page?.nextOffset else {
                    val index = page?.bills?.indexOfFirst { it.remoteId == unread.remoteId } ?: emitted
                    if (index <= 0 || index > Int.MAX_VALUE - query.offset) invalidResponse()
                    query.offset + index
                }
            }
        }

        return online { client ->
            val page = client.queryBills(query, privacy::redact)
            val rows = page.bills.checked(query.book).filter { query.accepts(it) && window?.includes(it) != false }
            render(rows, page)
        } ?: run {
            val cache = db.ledgerRows(config, window, query.ids)
            val page = cache.filtered(query).drop(query.offset).take(query.limit + 1)
            render(page.map { it.row }, missing = cache.count { it.missingRate })
        }
    }
}
