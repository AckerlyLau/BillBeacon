/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.LocalDate
import java.time.YearMonth
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.fingerprint
import org.ezbook.server.tools.parseTime

/** 请求、协议校验和响应转换。端点有效性由宿主提供，传输层不读写本地镜像。 */
open class YiMuRpcClient(
    protected val http: McpHttpClient,
    private val filter: ReceiptIdFilter? = null,
    private val verifyEndpoint: () -> Unit = {},
) {
    private companion object {
        private val receiptFormat = Regex("[A-Za-z0-9_.-]{1,128}")
        private val textFields = listOf("remark", "account", "from_account", "to_account",
            "book", "category", "sub_category")
    }

    suspend fun ping() = http.ping()

    internal fun conflict(): Nothing = throw McpException(McpException.Kind.TOOL, "一木账单已变更，请刷新后重新编辑")

    internal suspend fun readOne(id: String): ExternalBillModel = readOneOrNull(id) ?: conflict()

    /** 精确回读只有在服务端明确确认匹配数为零时才表示缺单。残缺页、错号仍是冲突。 */
    internal suspend fun readOneOrNull(id: String): ExternalBillModel? {
        val page = queryBills(BillQuery(ids = listOf(id), includeExcluded = true))
        if (!page.truncated && page.total == 0 && page.bills.isEmpty()) return null
        return page.bills.singleOrNull()?.takeIf {
            !page.truncated && it.remoteId == id && it.type.isNotBlank() && it.time > 0
        } ?: conflict()
    }

    /** 复核只认精确 ID 的空页或明确缺单回执。网络失败、错号和不完整结果原样上抛。 */
    internal suspend fun reviewTargetOrNull(id: String): ExternalBillModel? = try {
        readOneOrNull(id)
    } catch (e: McpException) {
        if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
        null
    }

    internal suspend fun fetchCapabilities(): LedgerCapabilities {
        http.initialize()
        val tools = http.listTools().map { it.name }.toSet()
        val caps = LedgerCapabilities(
            supportsCatalogSync = tools.containsAll(listOf("list_books", "list_categories", "list_accounts", "list_tags")),
            supportsBillQuery = "query_bills" in tools,
            supportsSilentWrite = "add_bill" in tools && "add_transfer" in tools,
            supportsRefundUpdate = "update_bill" in tools && "set_bill_tags" in tools,
            supportsUriFallback = true,
        )
        ServerLog.i("YiMu probeCapabilities tools=${tools.size} catalog=${caps.supportsCatalogSync} " +
            "query=${caps.supportsBillQuery} write=${caps.supportsSilentWrite} refund=${caps.supportsRefundUpdate}")
        return caps
    }

    suspend fun listBooks(): List<YiMuBook> {
        val data = http.callTool("list_books")
        val current = data.str("current_book")
        val items = data.items("books")
        val books = items.map {
            val name = it.str("name", "book", "book_name").ifBlank { invalidResponse() }
            YiMuBook(
                it.str("id", "book_id").ifBlank { name }, name,
                it.flag("is_default", "default", "isDefault"), it.str("icon"),
            )
        }
        val selected = books.firstOrNull { it.name == current } ?: books.firstOrNull { it.id == current }
            ?: books.getOrNull(items.indexOfFirst { it.flag("current", "is_current", "isCurrent") })
            ?: return books
        return books.map { it.copy(isDefault = it == selected) }
    }

    suspend fun listCategories(book: String): List<YiMuCategory> {
        val data = http.callTool("list_categories", args("book" to book))
        val root = data.field("categories") ?: data
        val categories = mutableListOf<YiMuCategory>()
        fun parse(item: JsonElement, type: String, parent: String = "-1") {
            val name = item.str("name", "category", "category_name").ifBlank { invalidResponse() }
            val parentId = item.str("parent_id", "parentId", "remoteParentId").takeUnless { it.isBlank() || it == "0" } ?: parent
            val id = item.str("id", "category_id", "remoteId").ifBlank { fingerprint(book, type, parentId, name) }
            categories += YiMuCategory(id, name, type, parentId, item.str("icon"))
            if (parentId == "-1") {
                item.field("sub_categories", "children", "subcategories", "subCategories", "subs")?.items()
                    ?.forEach { parse(it, type, id) }
            }
        }
        val expense = root.field("expense", "expenses", "expense_categories", "支出")
        val income = root.field("income", "incomes", "income_categories", "收入")
        if (expense != null || income != null) {
            expense?.items()?.forEach { parse(it, "expense") }
            income?.items()?.forEach { parse(it, "income") }
        } else {
            root.items().forEach { parse(it, it.str("type").ifBlank { "expense" }) }
        }
        return categories
    }

    private suspend fun accountData(book: String?, includeInvestments: Boolean) =
        http.callTool("list_accounts", args("book" to book, "include_investments" to includeInvestments))

    suspend fun listAccounts(book: String? = null, includeInvestments: Boolean = false): List<YiMuAccount> =
        accountData(book, includeInvestments).catalogAccounts()

    suspend fun listAccountsSnapshot(book: String? = null, includeInvestments: Boolean = false): AccountsSnapshot =
        accountData(book, includeInvestments).accountsSnapshot()

    suspend fun listTags(): List<YiMuTag> {
        val groups = http.callTool("list_tags").items("tags", "groups")
        fun tag(value: JsonElement, group: String) =
            YiMuTag(value.str("name", "tag").ifBlank { invalidResponse() }, group)
        return groups.flatMap { item ->
            val group = item.str("group", "group_name")
            val children = item.field("tags", "sub_tags", "children")?.items()
            if (children.isNullOrEmpty()) listOf(tag(item, group))
            else children.map { tag(it, group.ifBlank { item.str("name", "tag") }) }
        }
    }

    suspend fun queryBills(query: BillQuery = BillQuery()): BillPage = queryBills(query) { it }

    /** 助手可在逗号分词前检查原始文本，不改变普通查账、镜像或写入使用的字段。 */
    internal suspend fun queryBills(query: BillQuery, protectTags: (String) -> String): BillPage =
        fetchPage(query, null, protectTags)

    private suspend fun fetchPage(query: BillQuery, previousTotal: Int?, protectTags: (String) -> String): BillPage = with(query) {
        val exact = !ids.isNullOrEmpty()
        val response = http.callChecked("query_bills", args(
            "month" to month?.toString(), "start_date" to startDate?.toString(), "end_date" to endDate?.toString(),
            "book" to book, "type" to type, "category" to category, "tag" to tag, "account" to account,
            "keyword" to keyword, "min_amount" to minAmount, "max_amount" to maxAmount, "ids" to ids?.map(::mcpId),
            "include_excluded" to includeExcluded, "sort" to sort, "limit" to limit, "offset" to offset,
        ))
        val pagination = ResultPagination(response.envelopes, exact)
        val data = response.data
        verifyEndpoint()
        val defaultBook = data.str("book_name", "book")
        val bills = data.items("bills").map { it.queryBill(exact, defaultBook, protectTags) }
        val page = pagination.page(bills, offset, previousTotal)
        BillPage(page.items, page.nextOffset != null, page.nextOffset, page.total)
    }

    suspend fun queryAllBills(query: BillQuery = BillQuery(), requireComplete: Boolean = false): List<ExternalBillModel> {
        val window = queryWindow(query)
        if (!window.complete && (requireComplete || !query.ids.isNullOrEmpty())) invalidResponse()
        return window.bills
    }

    /** 翻页时账本可能新增或删除记录。已读行仍可用，但不能凭变化中的窗口推断缺单。 */
    internal suspend fun queryWindow(query: BillQuery): BillWindow {
        val rows = linkedMapOf<String, ExternalBillModel>()
        var offset = query.offset
        var total: Int? = null
        var stable = true
        var received = 0L
        while (true) {
            val page = fetchPage(query.copy(offset = offset), total) { it }
            if (page.total != null) {
                if (total != null && page.total != total) stable = false
                total = page.total
            }
            received += page.bills.size
            for (row in page.bills) {
                if (row.remoteId.isBlank()) invalidResponse()
                if (rows.put(row.remoteId, row) != null) stable = false
            }
            if (!page.truncated) {
                // 删除发生在翻页之间时，末页可能为空或不再提供 total。
                if (total != null && query.offset == 0 && rows.size != total) stable = false
                if (offset != query.offset && page.bills.isEmpty()) stable = false
                return BillWindow(rows.values.toList(), stable)
            }
            if (received > 1_000_000) invalidResponse()
            offset = page.nextOffset ?: invalidResponse()
        }
    }

    private fun Period.params(vararg extra: Pair<String, Any?>) = args(
        "start_date" to startDate.toString(), "end_date" to endDate.toString(), "book" to book, *extra,
    )

    /** 保留旧的无分页签名和请求参数，助手按服务端游标分次读取。 */
    suspend fun queryAccountFlow(account: String, period: Period) =
        http.callTool("query_account_flow", period.params("account" to account)).accountFlows()

    suspend fun queryAccountFlow(account: String, period: Period, limit: Int, offset: Int): DetailPage<AccountFlow> =
        detailPage("query_account_flow", args(
            "account" to account, "start_date" to period.startDate.toString(), "end_date" to period.endDate.toString(),
        ), limit, offset) { it.accountFlows() }

    suspend fun listDebts(includeSettled: Boolean = false): DebtSummary =
        http.callTool("list_debts", args("include_settled" to includeSettled)).debtSummary()

    suspend fun listReimbursements() =
        http.callTool("list_reimbursements").reimbursements()

    suspend fun listReimbursements(includeEnded: Boolean, limit: Int, offset: Int): DetailPage<Reimbursement> =
        detailPage("list_reimbursements", args("include_ended" to includeEnded), limit, offset) { it.reimbursements() }

    suspend fun listInvestments(book: String? = null) =
        http.callTool("list_investments", args("book" to book)).investments()

    suspend fun queryInvestmentRecords(account: String, period: Period) =
        http.callTool("query_investment_records", period.params("investment" to account, "type" to "all")).investmentRecords()

    suspend fun queryInvestmentRecords(
        investment: String?, type: String, period: Period?, limit: Int, offset: Int,
    ): DetailPage<InvestmentRecord> {
        require(type in listOf("all", "buy", "sell", "income"))
        return detailPage("query_investment_records", args(
            "investment" to investment, "type" to type,
            "start_date" to period?.startDate?.toString(), "end_date" to period?.endDate?.toString(),
        ), limit, offset) { it.investmentRecords() }
    }

    private suspend fun <T> detailPage(
        tool: String, params: JsonObject, limit: Int, offset: Int, parse: (JsonElement) -> List<T>,
    ): DetailPage<T> {
        require(limit > 0 && offset >= 0)
        params.addProperty("limit", limit)
        params.addProperty("offset", offset)
        val response = http.callChecked(tool, params)
        val pagination = ResultPagination(response.envelopes)
        val data = response.data
        val balance = if (tool == "query_account_flow") data.optionalMoney("balance", "current_balance") else null
        return pagination.page(parse(data), offset, balance = balance)
    }

    suspend fun listWriteLog(limit: Int = 20): List<WriteLog> {
        require(limit in 1..50)
        val data = http.callTool("list_write_log", args("limit" to limit))
        return data.items("logs", "write_logs", "write_log", "entries").take(limit).mapNotNull { row ->
            val id = row.field("write_log_id", "writeLogId", "id", "log_id")
                ?.takeIf { it.isJsonPrimitive && !it.asJsonPrimitive.isBoolean }?.asString?.trim()
                ?: return@mapNotNull null
            if (!trustedId(id, emptyList())) return@mapNotNull null
            WriteLog(
                id, http.redact(row.str("summary", "description")),
                http.redact(row.str("action", "tool", "tool_name", "operation")),
                parseTime(row.str("time", "created_at", "create_time", "timestamp")),
                row.flag("undone", "is_undone") || row.str("status") == "undone",
            )
        }
    }

    suspend fun getOverview(book: String? = null): Overview {
        val data = http.callTool("get_overview", args("book" to book))
        return (data.field("this_month") ?: data).overview()
    }

    /** get_overview 固定为当月。历史月份和自定义起止日必须按指定区间统计。 */
    suspend fun getPeriodOverview(period: Period): Overview {
        val today = LocalDate.now()
        if (period.startDate == today.withDayOfMonth(1) &&
            (period.endDate == today || period.endDate == today.withDayOfMonth(today.lengthOfMonth()))
        ) return getOverview(period.book)
        return timeStats(period, "month").periodOverview()
    }

    suspend fun getCategoryStats(period: Period, type: String = "expense", withSubCategory: Boolean? = null) =
        http.callTool("get_category_stats", period.params(
            "type" to type, "with_sub_category" to withSubCategory,
        )).stats("categories")

    private suspend fun timeStats(period: Period, granularity: String) =
        http.callTool("get_time_stats", period.params("group_by" to granularity))

    suspend fun getTimeStats(period: Period, granularity: String = "day") =
        timeStats(period, granularity).stats("periods")

    suspend fun getTagStats(period: Period, type: String? = null, mergeSubTags: Boolean? = null) =
        http.callTool("get_tag_stats", period.params(
            "type" to type, "merge_sub_tags" to mergeSubTags,
        )).stats("tags")

    suspend fun getBudget(month: YearMonth): Budget =
        http.callTool("get_budget", args("year" to month.year, "month" to month.monthValue)).budget()

    suspend fun comparePeriods(
        current: Period, previous: Period, type: String = "expense", withSubCategory: Boolean? = null,
    ): Comparison =
        http.callTool("compare_periods", args(
            "a_start_date" to current.startDate.toString(), "a_end_date" to current.endDate.toString(),
            "b_start_date" to previous.startDate.toString(), "b_end_date" to previous.endDate.toString(),
            "type" to type, "book" to current.book, "with_sub_category" to withSubCategory,
        )).comparison(type)

    suspend fun getUpcoming(days: Int = 7): List<Upcoming> {
        require(days in 1..366)
        return http.callTool("get_upcoming", args("days" to days)).items("upcoming", "events").map {
            Upcoming(it.str("name", "title"), it.date(), it.optionalMoney("amount"), it.str("type"))
        }
    }

    /** 关联和撤销只接受可信编号，排除服务端回显的凭据与账单正文。 */
    internal fun trustedId(value: String, inputs: List<JsonElement>): Boolean {
        if (!receiptFormat.matches(value) || value.none(Char::isLetterOrDigit) ||
            value.lowercase() in setOf("null", "undefined", "true", "false", "nan", "infinity") ||
            value.contains("authorization", true) ||
            value.contains("bearer", true) || http.redact(value) != value || filter?.echoesText(value) == true) {
            return false
        }
        return inputs.none { bill ->
            textFields.any { ReceiptIdFilter.echoes(value, bill.str(it)) } ||
                listOf("tags", "add", "remove").any { key ->
                    bill.field(key)?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.any { it.isJsonPrimitive && ReceiptIdFilter.echoes(value, it.asString) } == true
                }
        }
    }

    private fun ExternalBillModel.withReportedDetails(
        confirmed: JsonElement?, result: JsonElement?, data: JsonElement,
    ): ExternalBillModel {
        // 默认账本/账户有时只出现在快照外层或批量回执中。已指定的值仍以发送参数为准。
        val details = confirmed?.takeIf { it.isJsonObject }?.bill()
        fun defaultName(value: String?, vararg keys: String) = http.redact(
            value.orEmpty().ifBlank { result?.str(*keys).orEmpty() }.ifBlank { data.str(*keys) },
        )
        val saved = copy(
            bookName = bookName.ifBlank { defaultName(details?.bookName, "book_name", "book") },
            account = account.ifBlank { defaultName(details?.account, "account") },
        )
        if (details == null) return saved
        return saved.copy(
            isExcluded = details.isExcluded, isNotBudget = details.isNotBudget, isReimburse = details.isReimburse,
            location = http.redact(details.location), refundedAmount = details.refundedAmount,
            currency = http.redact(details.currency),
        )
    }

    internal suspend fun sendWrite(
        action: String, params: JsonObject, proof: YiMuWriteTarget, beforeSend: suspend () -> Unit,
    ): ConfirmedWrite {
        val data = http.callChecked(action, params, beforeSend, proof::check).data
        if (action == "undo_write") {
            return ConfirmedWrite(action, WriteResult(proof.remoteIds.filter { trustedId(it, emptyList()) }))
        }
        val inputs = when (action) {
            "add_bills" -> params.items("bills")
            "add_bill", "add_transfer" -> listOf(params)
            else -> emptyList()
        }
        val ids = proof.remoteIds
        if (inputs.isNotEmpty() && (ids.size != inputs.size || ids.any { !trustedId(it, inputs) })) {
            throw McpException(McpException.Kind.PROTOCOL, "一木未返回有效账单编号，请确认后重试")
        }

        val receipt = proof.writeLogId.takeIf { trustedId(it, inputs.ifEmpty { listOf(params) }) }
        val confirmedWrite = WriteResult(ids, receipt.orEmpty())
        val created = inputs.mapIndexed { index, input ->
            val item = if (action == "add_bills") {
                data.field("bills", "results", "added")?.takeIf { it.isJsonArray }?.asJsonArray?.elementAtOrNull(index)
            } else data
            val snapshot = item?.field("after", "bill", "transfer")
                ?: item?.field("added")?.takeIf { it.isJsonObject } ?: item
            val row = input.bill().withReportedDetails(snapshot, item, data)
            val type = when {
                action != "add_transfer" -> row.type
                snapshot?.str("type") == "repayment" -> "repayment"
                else -> "transfer"
            }
            row.copy(remoteId = ids[index], origin = ExternalBillOrigin.SELF_WRITTEN.value, type = type).withFingerprint()
        }
        return ConfirmedWrite(action, confirmedWrite, created)
    }
}

internal data class ConfirmedWrite(
    val action: String,
    val result: WriteResult,
    val created: List<ExternalBillModel> = emptyList(),
)

internal data class BillWindow(val bills: List<ExternalBillModel>, val complete: Boolean)
