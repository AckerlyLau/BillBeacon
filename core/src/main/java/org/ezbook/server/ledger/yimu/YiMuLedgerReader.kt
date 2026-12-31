package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.ui.models.OrderGroup
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.settings.SettingUtils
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
    private val source: Any,
    private val connection: () -> YiMuMcpClient,
) {
    constructor(client: YiMuMcpClient) : this(true, client.endpointChangedAt, Any(), { client })
    constructor(config: YiMuMcpConfig) : this(
        config.enabled, config.endpointChangedAt, fingerprint(config.endpoint, config.endpointChangedAt),
        { YiMuConnection.client(config) },
    )

    // 仅在内存保留确认过的总额。来源键不保存令牌和地址，地址切回时由变更时间隔离。
    private data class Key(val source: Any, val period: YearMonth, val base: String)
    private data class Report(val totals: Map<String, Double>, val started: Long)

    internal companion object {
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
            val groups = BillAPI.listGrouped(filter.toMutableList(), year, month)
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
                val reportStart = beginReport()
                val window = if (recent) YiMuMcpClient.BillWindow(connection().queryBills(query).bills, false)
                    else connection().queryWindow(query)
                val incoming = window.bills
                if (incoming.any { it.remoteId.isBlank() || it.time <= 0 || it.type.isBlank() || !it.money.isFinite() }) invalidResponse()
                val rows = incoming.filter { it.time in from..until }.distinctBy { it.remoteId }
                val display = refresh(rows, from, until, complete = window.complete, started)
                if (period != null && window.complete) {
                    val base = SettingUtils.baseCurrency()
                    val totals = CacheTotals(display.map { CachedBill(it, null) }, base).monthly()
                    remember(Key(source, period, base), Report(totals, reportStart))
                }
                val contexts = Db.get().remoteContexts(display, endpointChangedAt)
                project(display.map { CachedBill(it, contexts[it.remoteId]) }, keyword, recent, degraded = false)
            }
        }.getOrElse {
            warn("list", it)
            val cached = Db.get().remoteRows(from, until, endpointChangedAt)
            project(cached, keyword, recent, degraded = true)
        }
    }

    /** 只有完整未过滤的窗口才可裁剪。history 来源给哨兵保留首次分类和查重的机会。 */
    private suspend fun refresh(
        rows: List<ExternalBillModel>, start: Long, end: Long, complete: Boolean, started: Long,
    ): List<ExternalBillModel> {
        val db = Db.get()
        return db.withTransaction {
            val dao = db.externalBillDao()
            val ids = rows.mapTo(hashSetOf()) { it.remoteId }
            val old = ids.chunked(400).flatMap { dao.findRemote(it) }.associateBy { it.remoteId }
            val display = rows.map { row ->
                if (YiMuSyncBatch.stale(row.remoteId)) invalidResponse()
                val cached = old[row.remoteId]
                row.mergeRemote(cached, started, endpointChangedAt)?.let { dao.upsert(it) }
                // 展示沿用远端净额与最新远端属性，不直接展示镜像的退款前原额。
                row
            }
            if (!complete) return@withTransaction display
            for (cached in dao.ledgerRange(start, end)) {
                if (!cached.belongsToEndpoint(endpointChangedAt) || cached.remoteId in ids || cached.reviewState in setOf("pending", "duplicate_suspected") ||
                    cached.syncedAt > started || YiMuSyncBatch.stale(cached.remoteId) ||
                    db.refundMatchDao().hasUnfinishedRefund(cached.remoteId, endpointChangedAt)) continue
                dao.delete(cached.source, cached.remoteId)
            }
            display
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
        if (!enabled) return@withContext BillAPI.getMonthlyStats(year, month)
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
    type = when (type) {
        "expense" -> BillType.Expend
        "income" -> BillType.Income
        "repayment" -> BillType.ExpendRepayment
        else -> BillType.Transfer
    },
    state = BillState.Synced, money = money, currency = currency, time = time, bookName = bookName,
    fee = if ((type == "transfer" || type == "repayment") && fee > 0) -fee else fee,
    cateName = listOf(category, subCategory).filter(String::isNotBlank).joinToString(" - "),
    accountNameFrom = account, accountNameTo = toAccount, remark = remark,
    flag = (if (isExcluded) BillInfoModel.FLAG_NOT_COUNT else 0) or
        (if (isNotBudget) BillInfoModel.FLAG_NOT_BUDGET else 0),
    shopName = local?.shopName.orEmpty(), shopItem = local?.shopItem.orEmpty(),
    rawAccountNameFrom = local?.rawAccountNameFrom.orEmpty(), rawAccountNameTo = local?.rawAccountNameTo.orEmpty(),
    channel = local?.channel.orEmpty(), extendData = local?.extendData.orEmpty(), ruleName = local?.ruleName.orEmpty(),
).apply { setTagList(tags) }
