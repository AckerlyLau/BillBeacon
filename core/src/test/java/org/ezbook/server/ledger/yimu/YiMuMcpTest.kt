package org.ezbook.server.ledger.yimu

import android.net.Uri
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpHttpClient
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.time.LocalDate
import java.time.YearMonth
import org.ezbook.server.tools.fingerprint
import org.ezbook.server.tools.parseTime

class YiMuMcpTest : CoreTestBase() {
    private val time = parseTime("2026-03-04 05:06:59")!!
    private val bill = BillInput("expense", 15.6, time, "餐饮", "早餐", "钱包", "家庭", "包子", listOf("早餐"))
    private val local = BillInfoModel(id = 5, type = BillType.Expend, time = time, money = 15.6, fee = 0.5,
        accountNameFrom = "钱包", accountNameTo = "信用卡", cateName = "餐饮-早餐", bookName = "家庭", tags = "早餐,",
        remark = "包子")
    private val options = LedgerSyncOptions(skipDuplicateCheck = true)

    private fun scenario(block: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.block() }
    }

    @Test fun handshakeSseAndCapabilityProbeUseTheSessionAndPersist() = scenario {
        val cfg = config()
        val adapter = YiMuAdapter { cfg }
        assertTrue(adapter.capabilities.isBidirectionalMcp)
        val client = YiMuConnection.client(cfg)
        client.ping()
        val caps = client.probeCapabilities()
        assertTrue(caps.supportsSilentWrite && caps.supportsBillQuery && caps.supportsCatalogSync && caps.supportsRefundUpdate)
        assertEquals(caps, adapter.capabilities)
        assertEquals(listOf("initialize", "notifications/initialized", "ping", "tools/list"), methods.toList())
        val cache = db.ledgerSyncStateDao().get()!!
        assertTrue(JsonParser.parseString(cache.capabilitiesJson).asJsonObject["supportsSilentWrite"].asBoolean)
        availableTools = listOf("query_bills")
        val readOnly = YiMuMcpAPI.probe(cfg)
        assertTrue(readOnly.supportsBillQuery && !readOnly.supportsSilentWrite)
        assertTrue(adapter.capabilities.isBidirectionalMcp)
    }

    @Test fun rejectsLanAndMalformedEndpointsBeforeSendingAndDoesNotFollowRedirects() = scenario {
        val secret = FakeYiMuMcpServer.SECRET
        listOf("https://example.com/mcp", "http://10.0.0.4/mcp", "http://192.168.1.2/mcp",
            "file:///mcp", "ftp://localhost/mcp", "http://localhost@127.0.0.1/mcp", "http://127.0.0.2",
            "http://127.1", "http://localhost.evil", "http://127.0.0.1/mcp?token=$secret",
            "http://$secret@localhost").forEach { url ->
            val failure = runCatching { McpHttpClient(url, secret).ping() }.exceptionOrNull()
            assertTrue(failure is SecurityException)
            assertFalse(failure.toString().contains(secret))
        }
        McpHttpClient.validateEndpoint("http://[::1]:8067/mcp")
        for (host in listOf("192.168.2.1", "nas.local", "phone.tailnet.ts.net", "100.64.0.1", "100.127.255.254", "[fd01::2]")) {
            McpHttpClient.validateEndpoint("https://$host", false)
            assertTrue(runCatching { McpHttpClient.validateEndpoint("https://$host") }.isFailure)
        }
        for (host in listOf("100.63.255.255", "100.128.0.0", "8.8.8.8", "[2001:db8::2]")) {
            assertTrue(runCatching { McpHttpClient.validateEndpoint("https://$host", false) }.isFailure)
        }
        assertEquals(0, server.requestCount)
        redirect = true
        assertTrue(runCatching { YiMuMcpClient(config()).ping() }.exceptionOrNull() is McpException)
        assertEquals(1, server.requestCount)
    }

    @Test fun authorizationAndBusinessErrorsAndLinksNeverEchoBearer() = scenario {
        val secret = FakeYiMuMcpServer.SECRET
        val error = runCatching { YiMuMcpAPI.probe(config().copy(token = secret + "bad")) }.exceptionOrNull() as McpException
        assertEquals(401, error.code)
        assertFalse(error.stackTraceToString().contains(secret))
        assertFalse(db.ledgerSyncStateDao().get().toString().contains(secret))
        val client = YiMuMcpClient(config())
        val result = client.addBill(bill, 2)
        assertFalse(result.toString().contains(secret))
        val audit = db.mcpWriteAuditDao().byLocalBill(2).single()
        assertFalse(audit.toString().contains(secret))
        assertEquals("", audit.beforeJson + audit.afterJson + audit.summary)
        assertFalse(config().toString().contains(secret))
        failWrite = true
        val denial = runCatching { client.addBill(bill, 3) }.exceptionOrNull() as McpException
        assertFalse(denial.stackTraceToString().contains(secret))
        assertTrue(db.mcpWriteAuditDao().activeForBill(3).isEmpty())
        assertFalse(ShadowLog.getLogs().any { it.msg.contains(secret) })
    }

    @Test fun jsonPaginationUsesServerOffsetAndRejectsNonProgress() = scenario {
        wrapSse = false
        val client = YiMuMcpClient(config())
        val rows = client.queryAllBills(BillQuery(startDate = LocalDate.of(2026, 1, 2),
            endDate = LocalDate.of(2026, 2, 3), includeExcluded = true, account = "零钱"))
        assertEquals(listOf(0, 500, 1000), calls.map { it.second["offset"].asInt })
        assertEquals(1021, rows.size)
        assertEquals("1020", rows.last().remoteId)
        assertEquals(15.6, rows.first().money, 0.0)
        assertEquals("日常账本", rows.last().bookName)
        assertTrue(rows.first().isExcluded)
        assertEquals("2026-01-02", last("query_bills").str("start_date"))
        assertEquals("2026-02-03", last("query_bills").str("end_date"))
        assertTrue(runCatching { BillQuery(limit = 501) }.isFailure)
        stallPage = true
        assertTrue(runCatching { client.queryAllBills(BillQuery(limit = 2)) }.exceptionOrNull() is McpException)
    }

    @Test fun catalogRefreshKeepsIdsAndPersonalIconsAcrossRemoteRenumberingAndBooks() = scenario {
        val catalog = db.categoryDao()
        YiMuMcpAPI.syncCatalog(config())
        val icons = listOf("builtin:cate_icon_food", "data:image/png;base64,AA==", "content://sample/picture")
        val original = catalog.all().sortedBy { it.id }
        original.forEachIndexed { index, row ->
            catalog.updateIcon(row.id, if (row.remoteBookId == "10") icons[index % icons.size] else "https://example.test/old")
        }
        val saved = catalog.all()
        respond = { name, _ -> if (name == "list_categories")
            """{"expense":[{"name":"餐饮","id":101,"icon":"https://example.test/new",
               "sub_categories":[{"name":"早餐","id":102,"icon":"https://example.test/new"}]}],
               "income":[{"name":"工资","icon":"https://example.test/new"}]}""" else null }
        YiMuMcpAPI.syncCatalog(config())
        val refreshed = catalog.all()
        assertEquals(6, refreshed.size)
        for (row in saved) {
            val updated = refreshed.single { it.remoteBookId == row.remoteBookId && it.name == row.name }
            assertEquals(row.id, updated.id)
            if (row.isChild()) assertNotEquals(row.remoteParentId, updated.remoteParentId)
            assertEquals(if (row.remoteBookId == "10") row.icon else "https://example.test/new", updated.icon)
        }
    }

    @Test fun catalogIsCompleteAndFailureDoesNotEraseThePreviousSnapshot() = scenario {
        val result = YiMuMcpAPI.syncCatalog(config())
        assertEquals(CatalogResult("家庭", 2, 6, 4, 2), result)
        assertEquals("家庭", db.settingDao().query(Setting.DEFAULT_BOOK_NAME)!!.value)
        assertEquals(setOf("10", "9"), db.bookNameDao().load().map { it.remoteId }.toSet())
        val categories = db.categoryDao().all().filter { it.remoteBookId == "10" }
        val root = categories.single { it.name == "餐饮" }
        assertFalse(root.isChild())
        val child = categories.single { it.name == "早餐" }
        assertTrue(child.isChild())
        assertEquals(root.remoteId, child.remoteParentId)
        assertEquals(BillType.Income, categories.single { it.name == "工资" }.type)
        assertFalse(last("list_accounts")["include_investments"].asBoolean)
        val card = db.assetsDao().query("信用卡")!!
        assertEquals(AssetsType.CREDIT, card.type)
        assertEquals(7, JsonParser.parseString(card.extras).asJsonObject["bill_day"].asInt)
        assertEquals(AssetsType.BORROWER, db.assetsDao().query("报销账户")!!.type)
        assertEquals(AssetsType.CREDITOR, db.assetsDao().query("贷款账户")!!.type)
        assertEquals("交通", db.tagDao().queryByName("地铁")!!.group)
        val synced = db.ledgerSyncStateDao().get()!!.lastCatalogSyncTime
        assertTrue(synced > 0)
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "副账本")
        brokenCatalog = true
        assertTrue(runCatching { YiMuMcpAPI.syncCatalog(config()) }.isFailure)
        assertEquals(synced, db.ledgerSyncStateDao().get()!!.lastCatalogSyncTime)
        assertEquals(2, db.tagDao().count())
        brokenCatalog = false
        assertEquals("副账本", YiMuMcpAPI.syncCatalog(config()).defaultBook)
    }

    @Test fun addTransferAndRefundAreSilentAndMirroredWithLinks() = scenario {
        val adapter = YiMuAdapter { config() }
        var nextId = 5L
        suspend fun write(type: BillType) = adapter.syncBill(local.copy(id = nextId++, type = type), options) { error("URI") }
        val result = write(BillType.Expend)
        assertEquals(LedgerChannel.MCP, result.channel)
        assertEquals("R1", result.remoteId)
        assertEquals("self_written", db.externalBillDao().find("yimu_mcp", "R1")!!.origin)
        val expense = last("add_bill")
        assertEquals("餐饮", expense.str("category"))
        assertEquals("早餐", expense.str("sub_category"))
        assertEquals("2026-03-04 05:06", expense.str("time"))
        assertTrue(expense.flag("create_tags"))
        assertTrue(write(BillType.Income).success)
        assertFalse(last("add_bill").has("sub_category"))
        assertTrue(write(BillType.Transfer).success && write(BillType.ExpendRepayment).success)
        val transfer = last("add_transfer")
        assertEquals(setOf("from_account", "to_account", "amount", "fee", "time", "remark"), transfer.keySet())
        assertEquals("2026-03-04 05:06", transfer.str("time"))
        assertEquals(0.0, transfer.number("fee"), 0.0)
        assertTrue(write(BillType.IncomeRefund).success)
        val refund = last("add_bill")
        assertEquals("income", refund.str("type"))
        assertTrue(refund.str("remark").contains("退款"))
        assertEquals("退款", refund.str("category"))
        assertTrue(refund.items("tags").any { it.asString == "退款" })
        assertEquals(5, db.externalBillDao().count())
        for (id in 5L..9L) assertEquals(1, db.mcpWriteAuditDao().byLocalBill(id).size)
    }

    @Test fun blankAccountAndBookAreOmittedFromAddBillAndAddBills() = scenario {
        val adapter = YiMuAdapter { config() }
        val plain = local.copy(id = 41, type = BillType.Expend, accountNameFrom = "", accountNameTo = "", bookName = "")
        assertTrue(adapter.syncBill(plain, options) { error("URI") }.success)
        val single = last("add_bill")
        assertFalse(single.has("account"))
        assertFalse(single.has("book"))

        val client = YiMuMcpClient(config())
        client.addBills(listOf(
            BillInput("expense", 12.0, local.time, "餐饮", account = "  ", book = ""),
            BillInput("expense", 15.0, local.time, "餐饮", account = "现金", book = "日常"),
        ))
        val batch = last("add_bills").items("bills")
        assertFalse(batch[0].asJsonObject.has("account"))
        assertFalse(batch[0].asJsonObject.has("book"))
        assertEquals("现金", batch[1].str("account"))
        assertEquals("日常", batch[1].str("book"))
    }

    @Test fun noServiceAtEndpointFallsBackOrLeavesPending() = runBlocking {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        var cfg = YiMuMcpConfig("http://127.0.0.1:$closed/mcp", "privateToken", enabled = true)
        val adapter = YiMuAdapter { cfg }
        assertEquals(LedgerChannel.URI, adapter.syncBill(local, options) { true }.channel)
        cfg = cfg.copy(fallbackUri = false)
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
    }

    @Test fun unauthorizedFallbackNeverDropsRefundAndBusinessRejectionNeverDuplicates() = scenario {
        var cfg = config().copy(token = "incorrect")
        val adapter = YiMuAdapter { cfg }
        val refund = local.copy(type = BillType.IncomeRefund)
        var uri: Uri? = null
        val result = adapter.syncBill(refund, options) { uri = it; true }
        assertTrue(result.success && result.channel == LedgerChannel.URI)
        assertEquals("收入", uri!!.getQueryParameter("parentCategory"))
        assertEquals("退款", uri.getQueryParameter("childCategory"))
        assertTrue(uri.getQueryParameter("tags")!!.contains("退款"))
        assertTrue(YiMuSelfWrites.contains(fingerprint("家庭", "income", 15.6, time / 60_000, "钱包", "", "退款 包子")))
        cfg = cfg.copy(fallbackUri = false)
        assertFalse(adapter.syncBill(refund, options) { error("unexpected") }.success)
        cfg = config()
        failWrite = true
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
        assertEquals(0, db.mcpWriteAuditDao().list().size)
        cfg = config().copy(enabled = false)
        assertTrue(adapter.syncBill(refund, options) { true }.success)
    }

    @Test fun nestedFailureDoesNotCreateALinkAndCorrectionCanRetry() = scenario {
        val cfg = config()
        val adapter = YiMuAdapter { cfg }
        nextToolResponse = """{"success":true,"data":{"success":false,"error":"拒绝写入","write_log_id":"e1","bill_id":"bad"}}"""
        assertFalse(adapter.syncBill(local, options) { error("unexpected") }.success)
        assertEquals(0, db.externalBillDao().count())
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        nextToolResponse = """{"success":true,"data":{"write_log_id":"ok1","bill_id":"bill1"}}"""
        val written = adapter.syncBill(local, options) { error("unexpected") }
        assertTrue(written.success)
        assertEquals("bill1", db.mcpWriteAuditDao().list().single().remoteBillId)
        assertEquals(1, db.externalBillDao().count())
    }

    @Test fun invalidBatchIdsNeverCreatePartialMirrors() = scenario {
        val client = YiMuMcpClient(config())
        for (ids in listOf(listOf("1"), listOf("1", "1"), listOf("", "2"))) {
            nextToolResponse = args("write_log_id" to "batch", "bill_ids" to ids).toString()
            val error = runCatching { client.addBills(listOf(bill, bill)) }.exceptionOrNull()
            assertTrue(error is McpException && error.kind == McpException.Kind.PROTOCOL)
            assertEquals(0, db.externalBillDao().count())
        }
    }

    @Test fun tagOnlyAndPatchLimitFieldsAndBatchDoesNotCreatePhantomLinks() = scenario {
        val client = YiMuMcpClient(config())
        assertTrue(runCatching { BillPatch(type = "income") }.isFailure)
        assertTrue(runCatching { client.updateBill("1", BillPatch()) }.isFailure)
        assertTrue(runCatching { client.setBillTags(List(101) { "$it" }, listOf("A")) }.isFailure)
        assertTrue(runCatching { client.addBills(List(51) { bill }) }.isFailure)
        val a = client.updateBill("1", BillPatch(remark = "新备注"))
        assertEquals(setOf("id", "remark"), last("update_bill").keySet())
        val b = client.setBillTags(listOf("1"), listOf("退款"))
        assertTrue(last("set_bill_tags").flag("create_tags"))
        assertEquals(a.remoteId, b.remoteId)
        val batch = client.addBills(listOf(bill, bill))
        assertEquals(listOf("B1", "B2"), batch.remoteIds)
        assertEquals(2, db.externalBillDao().count())
        client.deleteBill("B2")
        assertEquals("B1", db.externalBillDao().list().single().remoteId)
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
    }

    @Test fun remainingDetailAndStatToolsHaveTypedResults() = scenario {
        val c = YiMuMcpClient(config())
        val p = Period(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31))
        assertEquals("1", c.queryAccountFlow("卡", p).single().id)
        assertEquals(18.0, c.listDebts().items.single().amount)
        assertEquals("1", c.listReimbursements().single().billId)
        assertEquals("A", c.listInvestments().single().name)
        assertEquals(18.0, c.queryInvestmentRecords("卡", p).single().amount, 0.0)
        assertEquals(3.0, c.getOverview().balance, 0.0)
        assertEquals(18.0, c.getCategoryStats(p).single().amount, 0.0)
        assertEquals("A", c.getTagStats(p).single().name)
        assertEquals("A", c.getTimeStats(p).single().name)
        assertEquals(200.0, c.getBudget(YearMonth.of(2026, 1)).total, 0.0)
        assertEquals(5.0, c.comparePeriods(p, p).current.expense, 0.0)
        assertEquals("A", c.getUpcoming().single().name)
        assertFalse(last("get_tag_stats").has("type"))
        assertTrue(last("list_reimbursements").keySet().isEmpty())
        assertEquals(args("days" to 7), last("get_upcoming"))
    }

    @Test fun overviewUsesCurrentCalendarOnlyAndPeriodStatsUseBothDates() = scenario {
        val c = YiMuMcpClient(config())
        val today = LocalDate.now()
        val book = "日常账本"
        for (end in setOf(today, YearMonth.from(today).atEndOfMonth())) {
            val summary = c.getPeriodOverview(Period(today.withDayOfMonth(1), end, book))
            assertEquals(15.0, summary.expense, 0.0)
            assertEquals(args("book" to book), last("get_overview"))
        }
        val range = Period(LocalDate.of(2025, 1, 28), LocalDate.of(2025, 2, 5), book)
        nextToolResponse = """{"book_name":"日常账本","group_by":"month","total_expense":45.75,"total_income":50,
            "periods":[{"period":"2025-01","expense":25.75,"income":50},{"period":"2025-02","expense":20,"income":0}]}"""
        assertEquals(4.25, c.getPeriodOverview(range).balance, 0.0)
        assertEquals(args("start_date" to "2025-01-28", "end_date" to "2025-02-05",
            "group_by" to "month", "book" to book), last("get_time_stats"))

        nextToolResponse = """[{"period":"2025-01","expense":0.1,"income":5},{"period":"2025-02","expense":0.2,"income":8}]"""
        val combined = c.getPeriodOverview(range)
        assertEquals(0.3, combined.expense, 0.0)
        assertEquals(13.0, combined.income, 0.0)
        nextToolResponse = """{"expense":5,"income":12}"""
        assertEquals(7.0, c.getOverview().balance, 0.0)
        assertTrue(last("get_overview").keySet().isEmpty())
    }

    @Test fun monthBudgetDistinguishesUnsetFromZeroAndPreservesCustomBudgets() = scenario {
        val c = YiMuMcpClient(config())
        val month = YearMonth.of(2026, 12)
        nextToolResponse = """{"year":2026,"month":12,"month_budget":null,"tip":"该月未设置预算",
            "custom_budgets":[{"name":"通勤","amount":80,"used":22,"remaining":58}]}"""
        val unset = c.getBudget(month)
        assertEquals(args("year" to 2026, "month" to 12), last("get_budget"))
        assertFalse(unset.configured)
        assertEquals("该月未设置预算", unset.tip)
        assertEquals(CustomBudget("通勤", 80.0, 22.0, 58.0), unset.customBudgets.single())
        nextToolResponse = """{"month_budget":{"budget":0,"used":0,"remaining":0}}"""
        assertTrue(c.getBudget(month).configured)
        nextToolResponse = """{"total":100,"spent":12.75}"""
        assertEquals(87.25, c.getBudget(month).remaining, 0.0)
    }

    @Test fun comparisonUsesFlatDatePairsAndKeepsIncomeDistinctFromExpense() = scenario {
        val c = YiMuMcpClient(config())
        val current = Period(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 27), "日常账本")
        val previous = Period(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), "日常账本")
        nextToolResponse = """{"type":"expense","a":{"total":970.25,"count":61,"daily_average":35.94},
            "b":{"total":2145.61,"count":70,"daily_average":71.52},"diff":-1175.36,"change_percent":-54.78,"note":"按自然日"}"""
        val expense = c.comparePeriods(current, previous)
        assertEquals(args("a_start_date" to "2026-12-01", "a_end_date" to "2026-12-27",
            "b_start_date" to "2026-11-01", "b_end_date" to "2026-11-30", "type" to "expense",
            "book" to "日常账本"), last("compare_periods"))
        assertEquals(970.25, expense.current.expense, 0.0)
        assertFalse(expense.current.hasIncome)
        assertEquals(61, expense.current.count)
        assertEquals(71.52, expense.previous.dailyAverage)
        assertEquals(-1175.36, expense.diff)
        assertEquals(-54.78, expense.changePercent)
        assertEquals("按自然日", expense.note)
        val income = c.comparePeriods(current, previous, "income")
        assertEquals("income", last("compare_periods").str("type"))
        assertFalse(income.previous.hasExpense)
        assertEquals(10.0, income.previous.income, 0.0)
        nextToolResponse = """{"current":{"expense":9},"previous":{"expense":4}}"""
        assertEquals(9.0, c.comparePeriods(current, previous).current.expense, 0.0)
        nextToolResponse = """{"period_a":{"income":9},"period_b":{"income":4}}"""
        assertEquals(4.0, c.comparePeriods(current, previous, "income").previous.income, 0.0)
    }

    @Test fun debtSummaryCarriesTotalsAndKeepsAllThreeKindsOfAccounts() = scenario {
        val c = YiMuMcpClient(config())
        nextToolResponse = """{"total_receivable":0,"total_payable":0,"home_loan_remaining_principal":0,
            "instalment_remaining":0,"note":"无未结债务","lend_accounts":[],"home_loans":[],"instalments":[]}"""
        assertEquals(DebtSummary(emptyList(), 0.0, 0.0, 0.0, 0.0, "无未结债务"), c.listDebts())
        assertFalse(last("list_debts").has("book"))
        nextToolResponse = """{"lend_accounts":[{"name":"借出账户","amount":80}],
            "home_loans":[{"name":"住房贷款","remaining_principal":600}],
            "instalments":[{"name":"设备分期","remaining":50}]}"""
        val items = c.listDebts().items.associateBy { it.type }
        assertEquals(80.0, items.getValue("lend").amount)
        assertEquals(600.0, items.getValue("home_loan").remaining)
        assertEquals(50.0, items.getValue("instalment").remaining)
        nextToolResponse = """{"debts":[{"account":"示例账户","amount":12}]}"""
        assertEquals("示例账户", c.listDebts().items.single().account)
    }

    @Test fun tagsAndInvestmentRecordsAcceptDeviceAndLegacyLists() = scenario {
        val c = YiMuMcpClient(config())
        val p = Period(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 31))
        nextToolResponse = """{"tags":[{"name":"通勤","sub_tags":["地铁"]},
            {"name":"餐饮","children":[{"name":"午餐"}]},{"name":"单项","sub_tags":[]}]}"""
        assertEquals(listOf(YiMuTag("地铁", "通勤"), YiMuTag("午餐", "餐饮"), YiMuTag("单项", "")), c.listTags())
        c.getTagStats(p, "income")
        assertEquals("income", last("get_tag_stats").str("type"))
        for (key in listOf("records", "investments")) {
            nextToolResponse = """{"$key":[{"id":2,"amount":18.75}]}"""
            assertEquals(18.75, c.queryInvestmentRecords("示例投资", p).single().amount, 0.0)
            assertEquals("示例投资", last("query_investment_records").str("investment"))
            assertFalse(last("query_investment_records").has("account"))
        }
    }

    @Test fun negativeFeeIsSentAsPositiveAndDiscountIsNotAFee() = scenario {
        val adapter = YiMuAdapter { config() }
        for ((index, fee) in listOf(-1.75, 2.50, 0.0).withIndex()) {
            assertTrue(adapter.syncBill(local.copy(id = 50L + index, fee = fee, type = BillType.Transfer), options) { false }.success)
            val payload = last("add_transfer")
            assertEquals(if (fee < 0) -fee else 0.0, payload.number("fee"), 0.0)
            assertFalse(payload.has("book"))
        }
    }

    @Test fun connectionReusesSessionAndColdCapabilitiesRespectTheLiveFlags() = scenario {
        val base = config()
        val reader = base.copy(silentWrite = false)
        val adapter = YiMuAdapter { reader }
        assertTrue(adapter.capabilities.isBidirectionalMcp)
        assertTrue(adapter.capabilities.supportsDirectRemoteEdit)
        assertEquals(0, server.requestCount)
        YiMuConnection.client(base).ping()
        YiMuConnection.client(reader).ping()
        assertEquals(1, methods.count { it == "initialize" })
        assertFalse(YiMuConnection.capabilities(base.copy(enabled = false)).isBidirectionalMcp)
        assertTrue(adapter.syncBill(local, options) { true }.channel == LedgerChannel.URI)
        assertTrue(calls.isEmpty())
    }

    @Test fun successfulAddUsesOnlyTheBillIdAndDoesNotNeedAWriteLog() = scenario {
        val c = YiMuMcpClient(config())
        nextToolResponse = """{"bill_id":"B1","success":true}"""
        assertEquals("B1", c.addBill(bill, 20).remoteId)
        val row = db.mcpWriteAuditDao().list().single()
        assertEquals(20L, row.localBillId)
        assertEquals("", row.writeLogId + row.summary + row.beforeJson + row.afterJson)
    }
}
