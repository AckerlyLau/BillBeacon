package org.ezbook.server.agent

import org.ezbook.server.ledger.yimu.CacheTotals
import org.ezbook.server.ledger.yimu.path
import org.ezbook.server.ledger.yimu.tags
import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.ledger.yimu.BillPage
import org.ezbook.server.ledger.yimu.BillQuery
import org.ezbook.server.ledger.yimu.Overview
import org.ezbook.server.ledger.yimu.Stat
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.localDate
import org.ezbook.server.ledger.yimu.minute
import org.ezbook.server.settings.SettingUtils
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException

/** 只读入口。参数校验先于连接。永不调用拉取/复核管线，也不将查询结果回填到镜像。 */
internal class AgentLedger(
    private val db: AppDatabase,
    private val evaluator: DryRunEvaluator,
    private val config: YiMuMcpConfig,
    private val privacy: AgentPrivacy,
) {
    suspend fun read(name: String, args: JsonObject): String {
        val today = LocalDate.now()
        return when (name) {
            STATS -> {
                val query = args.statsQuery(today)
                online { stats(it, query) } ?: cachedStats(query)
            }
            BILLS -> {
                val (window, query) = args.billQuery(today)
                bills(window, query)
            }
            RECONCILE -> {
                val window = args.reconciliationWindow(today)
                online { client ->
                    YiMuSyncBatch.run {
                        val rows = client.queryAllBills(window.query(), requireComplete = true).checked(window)
                        db.reconcile(window, rows, evaluator, privacy)
                    }
                } ?: db.reconcile(window, null, evaluator, privacy)
            }
            else -> invalid("unknown_tool")
        }
    }

    private suspend fun <T> online(read: suspend (YiMuMcpClient) -> T): T? {
        if (!config.enabled) return null
        val client = try { YiMuConnection.client(config) } catch (_: SecurityException) { return null }
        return try {
            read(client)
        } catch (_: McpException) {
            // MCP HTTP 层负责脱敏诊断。取消不能转为缓存查询。
            currentCoroutineContext().ensureActive()
            null
        }
    }

    private fun List<ExternalBillModel>.checked(window: Window): List<ExternalBillModel> {
        val unique = linkedMapOf<String, ExternalBillModel>()
        for (row in this) {
            if (row.remoteId.isBlank() || row.type.isBlank() || row.time <= 0L || !row.money.isFinite()) invalidResponse()
            if (window.period.book != null && row.bookName.isBlank()) invalidResponse()
            val old = unique.putIfAbsent(row.remoteId, row)
            if (old != null && old.copy(syncedAt = row.syncedAt) != row) invalidResponse()
        }
        return unique.values.toList()
    }

    private suspend fun bills(window: Window, query: BillQuery): String {
        fun render(rows: List<ExternalBillModel>, page: BillPage? = null, missing: Int = 0): String {
            val header = obj("source" to if (page == null) "local_cache" else YIMU,
                "degraded" to (page == null), "period" to window.dates(), "offset" to query.offset)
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
            render(page.bills.checked(window).filter(window::includes), page)
        } ?: run {
            val cache = db.cached(window, config.enabled)
            render(cache.asSequence().filter { !it.missingRate && it.matches(query) }
                .drop(query.offset).take(query.limit + 1).map { it.row }.toList(), missing = cache.count { it.missingRate })
        }
    }

    private fun statsResult(
        q: StatsQuery, data: JsonObject = JsonObject(), rows: List<JsonObject>? = null, cached: Boolean = false,
    ): String {
        val header = obj("metric" to q.metric, "source" to if (cached) "local_cache" else YIMU,
            "available" to true, "degraded" to cached, "book" to q.book, "period" to q.window?.dates(),
            "comparePeriod" to q.comparison?.dates(), "type" to q.direction, "totalItems" to rows?.size)
        when (q.metric) {
            "time_stats" -> header.addProperty("granularity", q.granularity)
            "upcoming" -> header.addProperty("days", q.days)
        }
        data.entrySet().forEach { (key, value) -> header.add(key, value) }
        val field = if (q.metric == "budget") "customBudgets" else "items"
        return privacy.result(header, if (rows == null) emptyMap() else mapOf(field to rows))
    }

    private fun Overview.totals() = obj("income" to income.takeIf { hasIncome }, "expense" to expense.takeIf { hasExpense },
        "balance" to balance.takeIf { hasIncome && hasExpense }, "count" to count, "dailyAverage" to dailyAverage)

    private fun Stat.values() = obj("name" to name, "amount" to amount.takeIf { hasAmount },
        "expense" to expense, "income" to income, "count" to count)

    private fun List<Stat>.weekly(): List<JsonObject> {
        val weeks = try {
            groupBy { LocalDate.parse(it.name).with(DayOfWeek.MONDAY) }
        } catch (_: DateTimeParseException) {
            // 旧服务可能仅提供展示标签，无法推断它们对应的日期。
            return map { it.values() }
        }
        return weeks.toSortedMap().map { (monday, days) ->
            fun sum(value: (Stat) -> Double?) = days.mapNotNull(value).takeIf { it.isNotEmpty() }
                ?.sumOf { it.toBigDecimal() }
            obj("name" to monday.toString(), "amount" to sum { if (it.hasAmount) it.amount else null },
                "expense" to sum { it.expense }, "income" to sum { it.income },
                "count" to days.mapNotNull { it.count }.takeIf { it.size == days.size }?.sumOf { it.toLong() })
        }
    }

    private suspend fun stats(client: YiMuMcpClient, q: StatsQuery): String = with(client) {
        val period = q.window?.period
        when (q.metric) {
            "overview" -> statsResult(q, getPeriodOverview(checkNotNull(period)).totals())
            "compare_periods" -> {
                val result = comparePeriods(checkNotNull(period), checkNotNull(q.comparison).period, checkNotNull(q.direction))
                statsResult(q, obj("type" to result.type, "current" to result.current.totals(),
                    "previous" to result.previous.totals(), "diff" to result.diff,
                    "changePercent" to result.changePercent, "note" to result.note.ifBlank { null }))
            }
            "category_stats" -> statsResult(q,
                rows = getCategoryStats(checkNotNull(period), checkNotNull(q.direction)).map { it.values() })
            "time_stats" -> {
                val byWeek = q.granularity == "week"
                val stats = getTimeStats(checkNotNull(period), if (byWeek) "day" else q.granularity)
                statsResult(q, rows = if (byWeek) stats.weekly() else stats.map { it.values() })
            }
            "tag_stats" -> statsResult(q, rows = getTagStats(checkNotNull(period), q.direction).map { it.values() })
            "budget" -> {
                val result = getBudget(checkNotNull(q.window?.month))
                val data = obj("configured" to result.configured, "tip" to result.tip.ifBlank { null })
                if (result.configured) {
                    data.addProperty("total", result.total)
                    data.addProperty("spent", result.spent)
                    data.addProperty("remaining", result.remaining)
                }
                statsResult(q, data, result.customBudgets.map {
                    obj("name" to it.name, "total" to it.total, "spent" to it.spent, "remaining" to it.remaining)
                })
            }
            "upcoming" -> statsResult(q, rows = getUpcoming(q.days).map {
                obj("name" to it.name, "time" to it.time.takeIf { t -> t > 0 }?.let(::minute),
                    "amount" to it.amount, "type" to it.type)
            })
            "debts" -> {
                val result = listDebts()
                statsResult(q, obj("totalReceivable" to result.totalReceivable, "totalPayable" to result.totalPayable,
                    "homeLoanRemainingPrincipal" to result.homeLoanRemainingPrincipal,
                    "instalmentRemaining" to result.instalmentRemaining, "note" to result.note.ifBlank { null }),
                    result.items.map {
                        obj("account" to it.account, "type" to it.type, "amount" to it.amount, "remaining" to it.remaining)
                    })
            }
            "reimbursements" -> statsResult(q, rows = listReimbursements().map {
                obj("status" to it.status, "amount" to it.amount, "remark" to it.remark)
            })
            "investments" -> statsResult(q, rows = listInvestments(q.book).map {
                obj("name" to it.name, "balance" to it.balance, "profit" to it.profit)
            })
            else -> invalid("metric")
        }
    }

    private fun CacheTotals.report(direction: String? = null) = included.totals(direction).apply {
        if (missing > 0) addProperty("missingRateCount", missing)
    }

    private fun List<ExternalBillModel>.totals(direction: String? = null): JsonObject {
        val income = filter { it.type == "income" }.sumOf { it.money.toBigDecimal() }
        val expense = filter { it.type != "income" }.sumOf {
            if (it.type == "refund") -it.money.toBigDecimal() else it.money.toBigDecimal()
        }
        return obj("income" to income.takeUnless { direction == "expense" },
            "expense" to expense.takeUnless { direction == "income" },
            "balance" to (income - expense).takeIf { direction == null }, "count" to size)
    }

    private suspend fun cachedStats(q: StatsQuery): String {
        if (q.window == null || q.metric == "budget") return privacy.result(obj("metric" to q.metric, "available" to false,
            "reason" to "yimu_mcp_unavailable", "degraded" to true))
        val base = SettingUtils.baseCurrency()
        suspend fun load(window: Window): CacheTotals {
            val rows = db.cached(window, config.enabled)
            val type = q.direction ?: return CacheTotals(rows, base)
            // 退款冲减支出。先筛方向，笔数和缺汇率提示也只统计该方向。
            return CacheTotals(rows.filter { it.row.type == type || type == "expense" && it.row.type == "refund" }, base)
        }
        val totals = load(q.window)
        val current = totals.included
        val groups = when (q.metric) {
            "overview" -> return statsResult(q, totals.report(), cached = true)
            "compare_periods" -> {
                val previous = load(checkNotNull(q.comparison))
                return statsResult(q, obj("current" to totals.report(q.direction),
                    "previous" to previous.report(q.direction)), cached = true)
            }
            "category_stats" -> current.groupBy { it.path() }
            "time_stats" -> current.groupBy {
                val date = localDate(it.time)
                when (q.granularity) {
                    "month" -> YearMonth.from(date).toString()
                    "week" -> date.with(DayOfWeek.MONDAY).toString()
                    else -> date.toString()
                }
            }.toSortedMap()
            "tag_stats" -> current.flatMap { row -> privacy.tags(row.tags()).distinct().map { it to row } }
                .groupBy({ it.first }, { it.second })
            else -> invalid("metric")
        }
        return statsResult(q, data = obj("missingRateCount" to totals.missing), rows = groups.map { (name, bills) ->
            bills.totals(q.direction).apply {
                addProperty("name", name)
                q.direction?.let { add("amount", get(it)) }
            }
        }, cached = true)
    }
}
