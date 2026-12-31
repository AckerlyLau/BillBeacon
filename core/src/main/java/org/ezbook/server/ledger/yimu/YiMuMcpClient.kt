package org.ezbook.server.ledger.yimu

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.ReceiptIdFilter
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.ledger.mcp.invalidResponse
import org.ezbook.server.log.ServerLog
import org.ezbook.server.tools.roundAmount
import java.time.LocalDate
import java.time.YearMonth

class YiMuMcpClient private constructor(
    private val http: McpHttpClient,
    isCurrent: (suspend () -> Boolean)?,
    filter: ReceiptIdFilter? = null,
    internal override val endpointChangedAt: Long = 0L,
) : YiMuWrites(http, isCurrent, filter) {
    constructor(http: McpHttpClient) : this(http, null)

    /** 复用连接和会话，核对回调只绑定本次同步，不修改共享客户端。 */
    internal fun forSync(isCurrent: (suspend () -> Boolean)?) =
        if (isCurrent == null) this else YiMuMcpClient(http, isCurrent, endpointChangedAt = endpointChangedAt)

    internal fun forSync(isCurrent: (suspend () -> Boolean)?, filter: ReceiptIdFilter) =
        YiMuMcpClient(http, isCurrent, filter, endpointChangedAt)

    constructor(config: YiMuMcpConfig) : this(
        McpHttpClient(config.endpoint, config.token, config.loopbackOnly), null, endpointChangedAt = config.endpointChangedAt,
    )

    @Volatile
    var capabilities: LedgerCapabilities? = null
        private set

    suspend fun ping() = http.ping()

    private fun conflict(): Nothing = throw McpException(McpException.Kind.TOOL, "一木账单已变更，请刷新后重新编辑")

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

    internal suspend fun reviewTarget(id: String): ExternalBillModel {
        reviewTargetOrNull(id)?.let { return it }
        withContext(NonCancellable) {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            removeRemote(id, endpointChangedAt)
        }
        val missing = McpException.ToolFailure.NOT_FOUND
        throw McpException(McpException.Kind.TOOL, missing.message, toolFailure = missing)
    }

    internal suspend fun originalForUpdate(id: String): ExternalBillModel {
        Db.get().externalBillDao().find("yimu_mcp", id)?.takeIf { it.belongsToEndpoint(endpointChangedAt) }?.let { return it }
        // 只读查询失败不能代替 update_bill 对明确目标的缺单回执。
        val live = try {
            readOne(id)
        } catch (e: McpException) {
            if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) conflict() else throw e
        }
        return live.mergeRemote(null, endpointChangedAt = endpointChangedAt)?.copy(origin = "external_auto") ?: conflict()
    }

    /** 只将草稿与打开时不同的字段合入最新一木版本。同一字段已被改成另一值时交回用户。 */
    internal suspend fun editorInput(
        initial: BillInput, draft: BillInput, current: ExternalBillModel, assetEnabled: Boolean,
    ): BillInput {
        val live = current.asInput().copy(amount = (current.money - current.appliedReduction(endpointChangedAt)).roundAmount())
        fun <T> merge(before: T, edit: T, now: T): T = when {
            edit == before -> now
            now == before || edit == now -> edit
            else -> conflict()
        }
        if (draft.amount != initial.amount && !initial.currency.equals(live.currency, ignoreCase = true)) conflict()
        val (type, parent, child) = merge(
            Triple(initial.type, initial.category, initial.subCategory),
            Triple(draft.type, draft.category, draft.subCategory),
            Triple(live.type, live.category, live.subCategory),
        )
        val editedMinute = merge(minute(initial.time), minute(draft.time), minute(live.time))
        return live.copy(
            type = type, category = parent, subCategory = child,
            amount = merge(initial.amount, draft.amount, live.amount),
            time = if (editedMinute == minute(live.time)) live.time else draft.time,
            account = if (assetEnabled) merge(initial.account, draft.account, live.account) else live.account,
            book = merge(initial.book, draft.book, live.book),
            remark = merge(initial.remark, draft.remark, live.remark),
            tags = merge(initial.tags.cleanTags().toSet(), draft.tags.cleanTags().toSet(), live.tags.toSet()).toList(),
        )
    }

    /** 只发送本次变化的字段。未知标签需在线读取，不能把丢失快照理解为没有标签。 */
    internal suspend fun updateLinkedBill(
        remoteId: String, localId: Long, input: BillInput, assetEnabled: Boolean,
        original: ExternalBillModel? = null, amountIsNet: Boolean = false,
    ): WriteResult {
        val old = original ?: originalForUpdate(remoteId)
        // 账单页编辑一木净额，缓冲区重试和疑重决议传本地原额。两种写回共用原额镜像。
        val reduction = old.appliedReduction(endpointChangedAt)
        val oldNet = (old.money - reduction).roundAmount()
        val net = if (amountIsNet) input.amount else (input.amount - reduction).roundAmount()
        if (reduction > 0 && net <= 0) conflict()
        val previousTags = old.tagNames()
        val tags = input.tags.cleanTags().toSet()
        val add = tags - previousTags.toSet()
        val remove = previousTags.toSet() - tags
        val type = input.type.takeIf { it != old.type && input.category.isNotBlank() }
        val patch = BillPatch(
            type = type, category = input.category.takeIf { it.isNotBlank() && (type != null || it != old.category) },
            subCategory = input.subCategory.takeIf { input.category.isNotBlank() && it != old.subCategory },
            amount = net.takeIf { it != oldNet },
            time = input.time.takeIf { minute(it) != minute(old.time) },
            remark = input.remark.takeIf { it != old.remark },
            book = input.book.takeIf { it.isNotBlank() && it != old.bookName },
            account = input.account.takeIf { assetEnabled && it.isNotBlank() && it != old.account },
        )
        // 只应用实际写出的差量。收支、预算、报销标记及地点和币种沿用原单，不能被编辑器缺省值覆盖。
        // 未改动的原消费字段（含秒级时间、已退额）参与后续退款核对。
        val mirror = old.copy(
            type = patch.type ?: old.type, category = patch.category ?: old.category,
            subCategory = patch.subCategory ?: old.subCategory,
            money = patch.amount?.let { (it + reduction).roundAmount() } ?: old.money,
            time = patch.time?.let { parseTime(minute(it)) } ?: old.time,
            remark = patch.remark ?: old.remark, bookName = patch.book ?: old.bookName,
            account = patch.account ?: old.account,
            origin = if (localId > 0) "self_written" else old.origin, syncedAt = System.currentTimeMillis(),
        ).withFingerprint()
        val update = if (patch != BillPatch()) updateBill(remoteId, patch, localId, mirror) else null
        if (add.isEmpty() && remove.isEmpty()) {
            return update ?: WriteResult(listOf(remoteId))
        }
        // 标签或权限不存在不意味着原账单已删除，只有 update_bill 本身的 NOT_FOUND 才可解绑。
        return try {
            setBillTags(listOf(remoteId), add.toList(), remove.toList(), true, localId,
                mirror.copy(tagsJson = McpJsonRpc.gson.toJson(tags)).withFingerprint())
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
            throw McpException(McpException.Kind.TOOL, "标签修改失败，请核对后重试")
        }
    }

    internal suspend fun correctCategory(row: org.ezbook.server.db.model.ExternalBillModel, path: String) {
        val category = if (row.type == "income") path else path.substringBefore(" - ")
        val sub = if (row.type == "income") null else path.substringAfter(" - ", "")
        updateBill(row.remoteId, BillPatch(category = category, subCategory = sub), 0,
            row.copy(category = category, subCategory = sub.orEmpty()).withFingerprint())
    }

    suspend fun probeCapabilities(persist: Boolean = true): LedgerCapabilities {
        http.initialize()
        val tools = http.listTools().map { it.name }.toSet()
        val caps = LedgerCapabilities(
            supportsCatalogSync = tools.containsAll(listOf("list_books", "list_categories", "list_accounts", "list_tags")),
            supportsBillQuery = "query_bills" in tools,
            supportsSilentWrite = "add_bill" in tools && "add_transfer" in tools,
            supportsRefundUpdate = "update_bill" in tools && "set_bill_tags" in tools,
            supportsUriFallback = true,
        )
        capabilities = caps
        if (persist) Db.get().ledgerSyncStateDao().saveCapabilities(McpJsonRpc.gson.toJson(caps), System.currentTimeMillis())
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
        val pagination = ResultPagination(exact)
        val data = http.callChecked("query_bills", args(
            "month" to month?.toString(), "start_date" to startDate?.toString(), "end_date" to endDate?.toString(),
            "book" to book, "type" to type, "category" to category, "tag" to tag, "account" to account,
            "keyword" to keyword, "min_amount" to minAmount, "max_amount" to maxAmount, "ids" to ids?.map(::mcpId),
            "include_excluded" to includeExcluded, "sort" to sort, "limit" to limit, "offset" to offset,
        ), inspectEnvelope = pagination::inspect)
        YiMuEndpoint.checkCurrent(endpointChangedAt)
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

    internal data class BillWindow(val bills: List<ExternalBillModel>, val complete: Boolean)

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
        val pagination = ResultPagination()
        val data = http.callChecked(tool, params, inspectEnvelope = pagination::inspect)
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
}

/** 分页只读取响应包装层，绝不从账单正文、标签和备注推断完整性。 */
private class ResultPagination(private val exact: Boolean = false) {
    private var more: Boolean? = null
    private var cursor: Int? = null
    private var total: Int? = null

    private var rows: JsonElement? = null

    fun inspect(envelope: JsonObject) {
        if (exact) {
            // 同一信封不能同时声明两份不同的账单集合。只检查与 items("bills") 相同的结果层。
            for (key in listOf("bills", "items", "list", "data", "records")) {
                val value = envelope[key]?.takeUnless { it.isJsonNull } ?: continue
                if (key == "data" && value.isJsonObject) continue
                if (!value.isJsonArray || rows != null && rows != value) invalidResponse()
                rows = value
            }
        }
        read(envelope, depth = 0)
    }

    private fun read(fields: JsonObject, depth: Int) {
        if (depth >= 12) invalidResponse()
        fun <T> agree(old: T?, value: T): T {
            if (old != null && old != value) invalidResponse()
            return value
        }
        for ((key, item) in fields.entrySet()) {
            fun text() = item.takeIf { it.isJsonPrimitive }?.asString ?: invalidResponse()
            fun count() = text().toIntOrNull()?.takeIf { it >= 0 } ?: invalidResponse()
            when (McpJsonRpc.fieldKey(key)) {
                // 分页可以在 meta.pagination 等多层信封中，沿已知元数据字段合并证据。
                // 不遍历 bills/items 等业务数据，以免把账单自带的 total 当作总笔数。
                "pagination", "pageinfo", "paging", "pager", "meta", "metadata" -> if (!item.isJsonNull) {
                    if (!item.isJsonObject) invalidResponse()
                    read(item.asJsonObject, depth + 1)
                }
                "page" -> if (item.isJsonObject) read(item.asJsonObject, depth + 1)
                "truncated", "hasmore" -> if (!item.isJsonNull) more = agree(more, when (text().lowercase()) {
                    "true", "1", "是" -> true
                    "false", "0", "否" -> false
                    else -> invalidResponse()
                })
                "nextoffset" -> if (!item.isJsonNull) cursor = agree(cursor, count())
                "total", "totalcount", "matchedcount" -> if (!item.isJsonNull) total = agree(total, count())
            }
        }
    }

    fun <T> page(
        items: List<T>, offset: Int, previousTotal: Int? = null, balance: Double? = null,
    ): DetailPage<T> {
        val end = offset.toLong() + items.size
        val expected = total
        val remaining = expected?.let { it > end }
        val changed = !exact && previousTotal != null && expected != null && expected != previousTotal
        if (!exact && previousTotal != null && items.isEmpty()) {
            return DetailPage(items, null, expected, balance)
        }
        if (!changed && remaining != null && more != null && more != remaining) invalidResponse()
        if (!changed && expected != null && items.isNotEmpty() && expected < end) invalidResponse()
        val truncated = more ?: remaining ?: (cursor != null)
        if (!truncated) return DetailPage(items, null, expected, balance)
        val next = cursor ?: end.takeIf { it <= Int.MAX_VALUE }?.toInt() ?: invalidResponse()
        if (next <= offset || items.isEmpty() || !changed && expected != null && next >= expected) invalidResponse()
        return DetailPage(items, next, expected, balance)
    }
}


/** 与退款选择凭据一致。备注、账户、分类及标签等以写前重读值为准。 */
internal fun ExternalBillModel.sameVersion(other: ExternalBillModel, base: String = ""): Boolean =
    remoteId == other.remoteId && type == other.type && time == other.time &&
        money == other.money && refundedAmount == other.refundedAmount &&
        currency.trim().ifBlank { base }.equals(other.currency.trim().ifBlank { base }, true)

/** 只接受指向目标账单的明确缺单回执，查询失败或权限错误不会清理镜像。 */
internal suspend fun YiMuMcpClient.reviewWrite(remoteId: String, write: suspend () -> Unit) {
    try {
        write()
    } catch (e: McpException) {
        if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) withContext(NonCancellable) {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            removeRemote(remoteId, endpointChangedAt)
        }
        throw e
    }
}
