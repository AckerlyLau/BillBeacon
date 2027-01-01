package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LocalBillReader
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 仅远端主键可用于编辑。localBillId 只用于检索识别来源，展示 ID 始终为负。 */
data class RemoteBillRef(
    val remoteId: String,
    val initialTags: List<String>,
    val localBillId: Long = 0L,
    val type: String = "",
    val isExcluded: Boolean = false,
    val isNotBudget: Boolean = false,
    val isReimburse: Boolean = false,
    val refundedAmount: Double = 0.0,
    val location: String = "",
    val endpointChangedAt: Long = 0L,
)

data class LedgerBillView(
    val groups: List<OrderGroup>,
    val remoteLinks: Map<Long, RemoteBillRef> = emptyMap(),
    val fromRemote: Boolean = false,
    val degraded: Boolean = false,
)

/** 双向模式只展示一木账本。账单缓冲区由宿主独立查询，不覆盖或混入远端记录。 */
class YiMuLedgerReader private constructor(
    private val enabled: Boolean,
    private val endpointChangedAt: Long,
    private val source: String,
    private val connection: () -> YiMuMcpClient,
) {
    constructor(client: YiMuMcpClient) : this(true, client.endpointChangedAt, client.ledgerSource, { client })
    constructor(config: YiMuMcpConfig) : this(
        config.enabled, config.endpointChangedAt, fingerprint(config.endpoint, config.endpointChangedAt),
        { YiMuConnection.client(config) },
    )

    // 仅在内存保留确认过的总额。来源键不保存令牌和地址，地址切回时由变更时间隔离。
    private data class Key(val source: String, val period: YearMonth, val base: String)
    private data class Report(val totals: Map<String, Double>, val started: Long)

    // 只在请求在途时记录后来已到达的窗口和 ID。最近五笔不能证明其余账单不存在。
    private class Refresh(val source: String, val order: Long, val range: LongRange) {
        val newerIds = mutableSetOf<String>()
        val newerWindows = mutableListOf<LongRange>()
        fun superseded(row: ExternalBillModel) =
            row.remoteId in newerIds || newerWindows.any { row.time in it }
    }

    internal companion object {
        private val running = mutableSetOf<Refresh>()

        @Synchronized private fun beginRefresh(source: String, range: LongRange) =
            Refresh(source, ++sequence, range).also { running.add(it) }

        @Synchronized private fun finish(request: Refresh) {
            running.remove(request)
        }

        // 在 Room 串行写事务结束前公布覆盖范围，旧请求即使拿到已删除行也不能重新插入。
        @Synchronized private fun publish(request: Refresh, ids: Set<String>, complete: Boolean) {
            for (older in running) {
                if (older.source != request.source || older.order >= request.order) continue
                older.newerIds += ids
                if (complete && request.range.first <= older.range.last && request.range.last >= older.range.first) {
                    older.newerWindows += request.range
                }
            }
        }

        private val reports = linkedMapOf<Key, Report>()

        // 请求次序与失效边界使用同一序列，避免写入前发出的慢请求重新填回过期月报。
        private var sequence = 0L
        private var invalidatedAt = 0L

        @Synchronized private fun beginReport() = ++sequence

        @Synchronized fun resetReports() {
            invalidatedAt = ++sequence
            reports.clear()
        }

        @Synchronized private fun remember(key: Key, report: Report) {
            val old = reports[key]
            if (report.started < invalidatedAt || old != null && old.started > report.started) return
            reports.remove(key)
            reports[key] = report
            if (reports.size > 24) reports.remove(reports.keys.first())
        }

        @Synchronized private fun cached(key: Key) = reports[key]?.totals
    }

    suspend fun listGrouped(
        states: List<String> = emptyList(), year: Int? = null, month: Int? = null, keyword: String = "",
    ) = read(states, year, month, keyword, recent = false)

    suspend fun recent() = read(emptyList(), null, null, "", recent = true)

    private suspend fun read(
        states: List<String>, year: Int?, month: Int?, keyword: String, recent: Boolean,
    ): LedgerBillView = withContext(Dispatchers.IO) {
        val filter = states.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { BillState.entries.map { it.name } }
        if (!enabled) {
            val groups = runCatchingExceptCancel { LocalBillReader.listGrouped(filter, year, month) }
                .getOrElse { warn("local_list", it); emptyList() }
            return@withContext LedgerBillView(groups.mapNotNull { group ->
                val bills = group.bills.filter { it.matches(keyword) }
                if (bills.isEmpty()) null else group.copy(bills = bills)
            })
        }
        if (BillState.Synced.name !in filter) return@withContext LedgerBillView(emptyList(), fromRemote = true)
        val period = if (year != null && month != null) YearMonth.of(year, month) else null
        val today = LocalDate.now()
        val start = period?.atDay(1) ?: today.minusDays(89)
        val end = period?.atEndOfMonth() ?: today
        // 关键词必须在附着商户、商品等本地字段后统一过滤。
        val query = if (period != null) BillQuery(month = period, includeExcluded = true)
        else BillQuery(startDate = start, endDate = end, includeExcluded = true, limit = if (recent) 5 else 500)
        val from = start.startMillis()
        val until = end.plusDays(1).startMillis() - 1
        runCatchingExceptCancel {
            YiMuSyncBatch.run {
                val started = System.currentTimeMillis()
                val request = beginRefresh(source, from..until)
                try {
                    val window = if (recent) BillWindow(connection().queryBills(query).bills, false)
                        else connection().queryWindow(query)
                    val incoming = window.bills
                    if (incoming.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() || !it.money.isFinite() }) invalidResponse()
                    val rows = incoming.filter { it.time in request.range }.distinctBy { it.remoteId }
                    val current = refresh(rows, request, window.complete, started)
                    if (!current) {
                        // 已有更新的明细，不能再展示或按这份过期响应缓存月报。
                        return@run project(Db.get().remoteRows(from, until, endpointChangedAt), keyword, recent, degraded = true)
                    }
                    if (period != null && window.complete) {
                        val base = SettingUtils.baseCurrency()
                        val totals = CacheTotals(rows.map { CachedBill(it, null) }, base).monthly()
                        remember(Key(source, period, base), Report(totals, request.order))
                    }
                    val contexts = Db.get().remoteContexts(rows, endpointChangedAt)
                    project(rows.map { CachedBill(it, contexts[it.remoteId]) }, keyword, recent, degraded = false)
                } finally {
                    finish(request)
                }
            }
        }.getOrElse {
            warn("list", it)
            val cached = Db.get().remoteRows(from, until, endpointChangedAt)
            project(cached, keyword, recent, degraded = true)
        }
    }

    /** 只有完整未过滤的窗口才可裁剪。history 来源给哨兵保留首次分类和查重的机会。 */
    private suspend fun refresh(
        rows: List<ExternalBillModel>, request: Refresh, complete: Boolean, started: Long,
    ): Boolean {
        val db = Db.get()
        return db.withTransaction {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            val dao = db.externalBillDao()
            val ids = rows.mapTo(mutableSetOf()) { it.remoteId }
            val old = ids.chunked(400).flatMap { dao.findRemote(it) }.associateBy { it.remoteId }
            val absent = if (!complete) emptyList() else dao.ledgerRange(request.range.first, request.range.last).filter {
                it.belongsToEndpoint(endpointChangedAt) && it.remoteId !in ids
            }
            val current = request.newerWindows.isEmpty() && rows.none(request::superseded) && absent.none(request::superseded)
            val refunds = (ids + absent.map { it.remoteId }).chunked(400)
                .flatMap { db.refundMatchDao().activeForTargets(it, endpointChangedAt) }
                .groupBy { it.targetRemoteId }

            // 已有主键直接批量更新。切换端点后同号只保留主键，不能继承旧端点的复核/退款。
            val (added, changed) = rows.mapNotNull { row ->
                if (request.superseded(row) || YiMuBillLocks.isRemoteLocked(row.remoteId)) return@mapNotNull null
                if (YiMuSyncBatch.stale(row.remoteId)) invalidResponse()
                val previous = old[row.remoteId]
                val merged = row.mergeSnapshot(previous, started, endpointChangedAt, refunds[row.remoteId].orEmpty())
                    ?: return@mapNotNull null
                if (merged === previous || !merged.changesMirror(previous, endpointChangedAt)) return@mapNotNull null
                merged.copy(id = previous?.id ?: 0L)
            }.partition { it.id == 0L }
            if (added.isNotEmpty()) dao.insertAll(added)
            if (changed.isNotEmpty()) dao.updateAll(changed)
            val removed = absent.filterNot { cached ->
                cached.reviewStatus?.awaitingReview != false || cached.syncedAt > started ||
                    request.superseded(cached) || YiMuBillLocks.isRemoteLocked(cached.remoteId) ||
                    YiMuSyncBatch.stale(cached.remoteId) || refunds[cached.remoteId].orEmpty().any { it.status != "applied" }
            }
            removed.map { it.id }.chunked(400).forEach { dao.deleteMirrors(it) }
            // 同一 ID 可能改过日期。裁剪过的 ID 也要保护，避免慢请求用上个月的旧值将它补回。
            removed.mapTo(ids) { it.remoteId }
            publish(request, ids, complete)
            current
        }
    }

    private fun project(rows: List<CachedBill>, keyword: String, recent: Boolean, degraded: Boolean): LedgerBillView {
        val links = mutableMapOf<Long, RemoteBillRef>()
        val visible = rows.sortedByDescending { it.row.time }.let { if (recent) it.take(5) else it }
        val bills = visible.mapNotNull { (row, local) ->
            val tags = row.tags()
            val display = row.toDisplayBill(local, tags)
            if (!display.matches(keyword, row.location)) return@mapNotNull null
            links[display.id] = RemoteBillRef(
                row.remoteId, tags, local?.id ?: 0L, row.type,
                isExcluded = row.isExcluded, isNotBudget = row.isNotBudget, isReimburse = row.isReimburse,
                refundedAmount = row.refundedAmount, location = row.location, endpointChangedAt = endpointChangedAt,
            )
            display
        }
        val groups = bills.groupBy { localDate(it.time).toString() }.map { (date, list) -> OrderGroup(date, list) }
        return LedgerBillView(groups, links, fromRemote = !degraded, degraded = degraded)
    }

    /** 兼容离线镜像合计调用。首页和分析仅用 monthlyStatsOrNull，绝不把局部合计当作完整月报。 */
    suspend fun monthlyStats(year: Int, month: Int): Map<String, Double> {
        monthlyStatsOrNull(year, month)?.let { return it }
        if (!enabled) return emptyMap()
        val period = YearMonth.of(year, month)
        val rows = Db.get().remoteRows(period.atDay(1).startMillis(),
            period.plusMonths(1).atDay(1).startMillis() - 1, endpointChangedAt)
        return CacheTotals(rows, SettingUtils.baseCurrency()).monthly()
    }

    /** 明确区分真实零收支、完整月报与局部镜像。最近五笔和增量拉取都不构成月报。 */
    suspend fun monthlyStatsOrNull(year: Int, month: Int, base: String? = null): Map<String, Double>? = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext runCatchingExceptCancel { LocalBillReader.monthlyStats(year, month) }
            .getOrElse { warn("local_month", it); null }
        val period = YearMonth.of(year, month)
        val key = Key(source, period, base ?: SettingUtils.baseCurrency())
        val started = beginReport()
        runCatchingExceptCancel {
            val summary = connection().getPeriodOverview(Period(period.atDay(1), period.atEndOfMonth()))
            if (!summary.hasIncome || !summary.hasExpense || !summary.income.isFinite() || !summary.expense.isFinite()) {
                invalidResponse()
            }
            mapOf("income" to summary.income, "expense" to summary.expense).also {
                remember(key, Report(it, started))
            }
        }.getOrElse {
            warn("overview", it)
            cached(key)
        }
    }

    private fun warn(operation: String, error: Throwable) {
        val kind = (error as? McpException)?.kind?.name ?: "UNAVAILABLE"
        ServerLog.w("YiMuLedgerReader operation=$operation degraded=true kind=$kind")
    }

    private fun LocalDate.startMillis() = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun BillInfoModel.matches(keyword: String, location: String = "") = keyword.isEmpty() ||
        listOf(remark, location, cateName, shopName, shopItem, tags, accountNameFrom, accountNameTo, bookName)
            .any { it.contains(keyword, ignoreCase = true) }
}

/** 账本与缓冲区共用的只读展示投影。负值 ID 仅供界面使用，不能据此操作本地或远端账单。 */
fun ExternalBillModel.toDisplayBill(
    local: BillInfoModel? = null,
    tags: List<String> = this.tags(),
): BillInfoModel = BillInfoModel(
    // String.hashCode 容易让 Aa 和 BB 等不同编号共用展示 ID。
    id = -1L - fingerprint(remoteId).take(15).toLong(16),
    type = YiMuBillType.from(type)?.local ?: BillType.Transfer,
    state = BillState.Synced, money = money, currency = currency, time = time, bookName = bookName,
    fee = if ((type == "transfer" || type == "repayment") && fee > 0) -fee else fee,
    cateName = CategoryPath.join(category, subCategory),
    accountNameFrom = account, accountNameTo = toAccount, remark = remark,
    flag = (if (isExcluded) BillInfoModel.FLAG_NOT_COUNT else 0) or
        (if (isNotBudget) BillInfoModel.FLAG_NOT_BUDGET else 0),
    shopName = local?.shopName.orEmpty(), shopItem = local?.shopItem.orEmpty(),
    rawAccountNameFrom = local?.rawAccountNameFrom.orEmpty(), rawAccountNameTo = local?.rawAccountNameTo.orEmpty(),
    channel = local?.channel.orEmpty(), extendData = local?.extendData.orEmpty(), ruleName = local?.ruleName.orEmpty(),
).apply { setTagList(tags) }
