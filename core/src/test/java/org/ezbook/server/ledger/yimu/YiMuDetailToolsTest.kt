/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import org.ezbook.server.tools.parseTime

class YiMuDetailToolsTest : CoreTestBase() {
    private val period = Period(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 30), "示例账本")
    private fun scenario(block: suspend FakeYiMuMcpServer.(YiMuMcpClient) -> Unit) = runBlocking<Unit> {
        FakeYiMuMcpServer().use { it.block(YiMuMcpClient(it.config())) }
        assertEquals(0, db.externalBillDao().count())
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
    }

    @Test fun accountSnapshotSeparatesDebtAndUnknownBalancesFromCatalogDefaults() = scenario { client ->
        val payload = """{"accounts":[{"name":"甲","balance":125,"currency":"CNY","private":"hidden"},
            {"account_name":"乙","account_type":"信贷","current_balance":"-50.50","credit_limit":2000,"bill_day":7}],
            "debt_accounts":[{"name":"乙","amount":50.5},{"name":"丙","type":"贷款"}],
            "currency_totals":{"CNY":74.5,"USD":{"total":4,"assets":6,"liabilities":2}},
            "investment_market_value":28.5}"""
        respond = { _, _ -> payload }
        val row = client.listAccountsSnapshot(period.book, includeInvestments = true)
        assertEquals(args("book" to period.book, "include_investments" to true), last("list_accounts"))
        assertEquals(AccountBalance("甲", "", 125.0, "CNY", null, null), row.accounts.first())
        assertEquals(AccountBalance("乙", "信贷", -50.5, "", 2000.0, 7), row.accounts.last())
        assertEquals(listOf(50.5, null), row.debtAccounts.map { it.balance })
        assertEquals(listOf(CurrencyTotal("CNY", 74.5, null, null), CurrencyTotal("USD", 4.0, 6.0, 2.0)), row.currencyTotals)
        assertEquals(28.5, row.investmentMarketValue)
        assertFalse(McpJsonRpc.gson.toJson(row).contains("hidden"))
        assertEquals(listOf("甲", "乙", "丙"), client.listAccounts().map { it.name })
        assertEquals(args("include_investments" to false), last("list_accounts"))
        nextToolResponse = """{"accounts":[],"currency_totals":[{"currency":"CNY","balance":0}]}"""
        assertEquals(0.0, client.listAccountsSnapshot().currencyTotals.single().total)
    }

    @Test fun accountFlowsUseServerCursorAndKeepLatestAndRunningBalancesSeparate() = scenario { client ->
        respond = { _, params ->
            if (params["offset"].asInt == 0) """{
                "current_balance":70,"pagination":{"next_offset":2,"has_more":true},
                "flows":[{"bill_id":8,"time":"2026-04-03 12:00","type":"expense","category":"餐饮",
                    "amount":10,"balance_after":80,"remark":"样例","private":"hidden"}]}"""
            else """{"total_count":3,"transactions":[{"id":"A","amount":10,"balance":70}]}"""
        }
        val page = client.queryAccountFlow("账户甲", period, 1, 0)
        assertEquals(args("account" to "账户甲", "start_date" to "2026-04-01", "end_date" to "2026-04-30",
            "limit" to 1, "offset" to 0), last("query_account_flow"))
        assertEquals(2, page.nextOffset)
        assertEquals(70.0, page.balance)
        assertEquals(80.0, page.items.single().balance)
        assertEquals("8", page.items.single().id)
        assertEquals("餐饮", page.items.single().category)
        assertFalse(McpJsonRpc.gson.toJson(page.items).contains("hidden"))
        val last = client.queryAccountFlow("账户甲", period, 1, page.nextOffset!!)
        assertEquals(3, last.total)
        assertNull(last.nextOffset)
        assertEquals("A", last.items.single().id)
    }

    @Test fun reimbursementsAndSettledDebtsCarryTheirOwnOptions() = scenario { client ->
        nextToolResponse = """{"matched_count":6,"reimbursements":[{"bill_id":8,"amount":48,"reimbursed_amount":28,
            "pending_amount":20,"status":"partial","remark":"示例","category":"交通","account":"现金"}]}"""
        val page = client.listReimbursements(includeEnded = true, limit = 1, offset = 3)
        assertEquals(args("include_ended" to true, "limit" to 1, "offset" to 3), last("list_reimbursements"))
        assertEquals(6, page.total)
        assertEquals(4, page.nextOffset)
        assertEquals(Reimbursement("8", 48.0, "partial", "示例", 28.0, 20.0,
            category = "交通", account = "现金"), page.items.single())
        nextToolResponse = """{"lend_accounts":[],"home_loans":[],"instalments":[],"total_payable":0}"""
        assertEquals(0.0, client.listDebts(includeSettled = true).totalPayable)
        assertEquals(args("include_settled" to true), last("list_debts"))
    }

    @Test fun omittedMarketPriceKeepsCostAndNullPaginationStillUsesTotals() = scenario { client ->
        nextToolResponse = """{"investments":[{"id":1,"market_value":null,"cost":45}]}"""
        val item = client.listInvestments().single()
        assertEquals(45.0, item.balance, 0.0)
        assertNull(item.marketValue)
        nextToolResponse = """{"matched_count":1,"truncated":null,"bills":[
            {"bill_id":11,"amount":15,"time":"2026-04-01","type":"expense"}]}"""
        val page = client.queryBills()
        assertEquals("11", page.bills.single().remoteId)
        assertFalse(page.truncated)
        assertNull(page.nextOffset)
    }

    @Test fun investmentsAndRecordFiltersKeepMarketPriceAndCostDistinct() = scenario { client ->
        nextToolResponse = """{"investments":[{"investment_id":7,"name":"示例组合","shares":"5","cost":40,
            "current_price":9,"price_time":"2026-04-06 10:15","market_value":45,"profit":5,"currency":"CNY"}]}"""
        val item = client.listInvestments(period.book).single()
        assertEquals(Investment("7", "示例组合", 45.0, 5.0, 5.0, 40.0, 9.0, "2026-04-06 10:15", 45.0, "CNY"), item)
        assertEquals(args("book" to period.book), last("list_investments"))
        nextToolResponse = """{"truncated":true,"records":[{"record_id":6,"date":"2026-04-01","investment":"示例组合",
            "record_type":"buy","amount":40,"quantity":5,"unit_price":8,"fee":0}]}"""
        val page = client.queryInvestmentRecords("示例组合", "buy", period, 1, 3)
        assertEquals(args("investment" to "示例组合", "type" to "buy", "start_date" to "2026-04-01",
            "end_date" to "2026-04-30", "limit" to 1, "offset" to 3), last("query_investment_records"))
        assertEquals(4, page.nextOffset)
        assertEquals(InvestmentRecord("6", parseTime("2026-04-01")!!, "buy", 40.0, "示例组合", 5.0, 8.0, 0.0), page.items.single())
        nextToolResponse = """{"records":[],"total":0}"""
        assertTrue(client.queryInvestmentRecords(null, "all", null, 30, 0).items.isEmpty())
        assertEquals(args("type" to "all", "limit" to 30, "offset" to 0), last("query_investment_records"))
    }

    @Test fun compareAndGroupOptionsAreOptionalAndKeepCategoryDifferences() = scenario { client ->
        nextToolResponse = """{"categories":[{"category_name":"食品","sub_category":"午餐","amount":27}]}"""
        assertEquals("食品 - 午餐", client.getCategoryStats(period, "expense", true).single().name)
        assertTrue(last("get_category_stats")["with_sub_category"].asBoolean)
        nextToolResponse = """{"tags":[{"tag_name":"示例","total":9}]}"""
        assertEquals("示例", client.getTagStats(period, "income", false).single().name)
        assertEquals("income", last("get_tag_stats").str("type"))
        assertFalse(last("get_tag_stats")["merge_sub_tags"].asBoolean)
        nextToolResponse = """{"a":{"total":27},"b":{"total":20},"categories":[
            {"category":"食品","sub_category":"午餐","a":17,"b":10,"diff":7,"change_percent":70},
            {"name":"其他","amount_a":10,"amount_b":10,"diff":0}]}"""
        val previous = period.copy(startDate = period.startDate.minusMonths(1), endDate = period.startDate.minusDays(1))
        val comparison = client.comparePeriods(period, previous, "expense", true)
        assertTrue(last("compare_periods")["with_sub_category"].asBoolean)
        assertEquals("2026-03-31", last("compare_periods").str("b_end_date"))
        assertEquals(CategoryComparison("食品", 17.0, 10.0, 7.0, 70.0, "午餐"), comparison.categories.first())
        assertEquals(CategoryComparison("其他", 10.0, 10.0, 0.0, null), comparison.categories.last())
        client.getTagStats(period)
        client.getCategoryStats(period)
        assertFalse(last("get_tag_stats").has("merge_sub_tags"))
        assertFalse(last("get_category_stats").has("with_sub_category"))
    }

    @Test fun sortedBillIdsAndUpcomingRangeReachWireAndRejectInvalidBoundsLocally() = scenario { client ->
        nextToolResponse = """{"bills":[{"id":41,"time":"2026-04-01","amount":8,"type":"expense","not_into_total":true}]}"""
        val bill = client.queryBills(BillQuery(ids = listOf("41", "A"), sort = "amount_desc", includeExcluded = true))
        assertTrue(bill.bills.single().isExcluded)
        val request = last("query_bills")
        assertEquals("amount_desc", request.str("sort"))
        assertTrue(request["include_excluded"].asBoolean)
        assertTrue(request["ids"].asJsonArray.first().asJsonPrimitive.isNumber)
        assertEquals("A", request["ids"].asJsonArray.last().asString)
        for (days in listOf(1, 366)) {
            client.getUpcoming(days)
            assertEquals(args("days" to days), last("get_upcoming"))
        }
        for (days in listOf(0, 367)) assertTrue(runCatching { client.getUpcoming(days) }.isFailure)
        assertTrue(runCatching { client.listReimbursements(false, 0, 0) }.isFailure)
        assertTrue(runCatching { client.queryAccountFlow("账户甲", period, 2, -1) }.isFailure)
        assertEquals(3, calls.size)
    }

    @Test fun officialSortAndInvestmentChoicesAreCheckedBeforeSending() = scenario { client ->
        respond = { tool, _ ->
            if (tool == "query_bills") """{"bills":[]}""" else """{"records":[]}"""
        }
        client.queryBills()
        assertFalse(last("query_bills").has("sort"))
        for (sort in listOf("time_desc", "time_asc", "amount_desc", "amount_asc")) {
            client.queryBills(BillQuery(sort = sort))
            assertEquals(sort, last("query_bills").str("sort"))
        }
        client.queryInvestmentRecords("示例组合", period)
        assertEquals("all", last("query_investment_records").str("type"))
        for (type in listOf("all", "buy", "sell", "income")) {
            client.queryInvestmentRecords(null, type, null, 20, 0)
            assertEquals(type, last("query_investment_records").str("type"))
        }
        val sent = calls.size
        for (sort in listOf("date_asc", "date_desc")) {
            val failure = runCatching { client.queryBills(BillQuery(sort = sort)) }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        }
        val failure = runCatching { client.queryInvestmentRecords(null, "dividend", null, 20, 0) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals(sent, calls.size)
    }

    @Test fun incompleteDetailPageNeverInventsMoneyOrALoopingCursor() = scenario { client ->
        nextToolResponse = """{"records":[{"id":1,"amount":"NaN"}]}"""
        val amount = runCatching { client.queryInvestmentRecords(null, "all", null, 1, 0) }.exceptionOrNull()
        assertTrue(amount is McpException)
        nextToolResponse = """{"next_offset":1,"flows":[{"id":2,"amount":15}]}"""
        val cursor = runCatching { client.queryAccountFlow("账户甲", period, 1, 1) }.exceptionOrNull()
        assertTrue(cursor is McpException)
    }
}
