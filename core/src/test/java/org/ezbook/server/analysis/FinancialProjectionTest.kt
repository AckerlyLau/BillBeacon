package org.ezbook.server.analysis

import org.ezbook.server.ledger.yimu.analysisLedger
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.args
import org.ezbook.server.ledger.yimu.str
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.db.model.baseAmountOrNull
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class FinancialProjectionTest : CoreTestBase() {
    private val now = LocalDate.of(2026, 9, 12).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val usd = """{"code":"USD","baseCurrency":"CNY","rate":7.0}"""
    private val missing = """{"code":"USD","baseCurrency":"CNY","rate":0.0}"""

    @Test fun remoteAnalysisPagesUseExactRangeAndNetAmountsWithoutDraftsOrDoubleCounting() = runBlocking<Unit> {
        val bill = BillInfoModel(type = BillType.Expend, time = now, money = 82.0, shopName = "识别商户", state = BillState.Synced)
        val id = db.billInfoDao().insert(bill)
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, action = "add_bill", remoteBillId = "linked"))
        db.billInfoDao().insert(bill.copy(money = 45.0, shopName = "待同步", state = BillState.Edited))
        FakeYiMuMcpServer().use { server ->
            val config = server.config().analysisLedger()
            fun row(id: String, amount: Double, at: Long = now, type: String = "expense") =
                args("id" to id, "time" to at, "type" to type, "amount" to amount, "category" to "消费")
            server.respond = { _, request ->
                if (request.str("offset") == "0") args("bills" to listOf(
                    row("linked", 62.0).apply { addProperty("refunded_amount", 20) },
                    row("manual", 7.25).apply { addProperty("not_into_budget", true) },
                    row("previous", 21.0, now - 1),
                ), "has_more" to true, "next_offset" to 3).toString()
                else args("bills" to listOf(
                    row("income", 300.0, now + 1, "income"),
                    row("excluded", 40.0).apply { addProperty("not_into_total", true) },
                    row("foreign", 1.0).apply { addProperty("currency", "USD") },
                    row("transfer", 15.0, type = "transfer"),
                    row("late", 199.0, now + 2),
                )).toString()
            }
            val summary = BillAPI.summary(now, now + 1, "测试", config)!!
            val totals = summary["basicStats"] as Map<*, *>
            assertEquals(69.25, totals["totalExpense"])
            assertEquals(300.0, totals["totalIncome"])
            assertEquals(1, totals["missingRateCount"])
            val data = SummaryService.getPeriodData(now, now + 1, config)
            assertEquals(3, data.bills.size)
            assertEquals("识别商户", data.bills.first { it.money == 62.0 }.shopName)
            val ai = JsonParser.parseString(SummaryService.generateSummary(now, now + 1, "测试", config)).asJsonObject
            assertEquals(69.25, ai["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
            val previous = ai["historicalData"].asJsonObject["lastPeriod"].asJsonObject
            assertEquals(21.0, previous["totalExpense"].asDouble, 0.0)
            assertEquals(listOf("0", "3"), server.calls.take(2).map { it.second.str("offset") })
            assertTrue(server.calls.all { it.first == "query_bills" })
            assertEquals(0, db.externalBillDao().count())
            assertEquals(127.0, BillAPI.periodTotals(now, now + 1, config = null)?.get("expense"))
            assertEquals(69.25, BillAPI.periodTotals(now, now + 1, config)?.get("expense"))
            server.respond = { _, args ->
                if (args.str("offset") == "0") """{"bills":[{"id":"p","time":$now,"amount":2,"type":"expense"}],"truncated":true}"""
                else """{"success":false}"""
            }
            assertNull(BillAPI.summary(now, now + 1, "测试", config))
            assertNull(BillAPI.periodTotals(now, now + 1, config))
        }
    }

    @Test fun localProjectionUsesRateAndDoesNotInventParity() = runBlocking<Unit> {
        val foreign = BillInfoModel(type = BillType.Expend, time = now, money = 10.0, currency = usd, cateName = "交通")
        for (currency in listOf(missing, "USD", "{}", """{"code":"USD"}""", "broken")) {
            assertNull(foreign.copy(currency = currency).baseAmountOrNull())
        }
        assertEquals(70.0, foreign.baseAmountOrNull()!!, 0.0)
        assertEquals(70.0, foreign.baseAmountOrNull("CNY")!!, 0.0)
        assertNull(foreign.baseAmountOrNull("EUR"))
        assertNull(foreign.copy(currency = "CNY").baseAmountOrNull("EUR"))
        assertEquals(10.0, foreign.copy(currency = "EUR").baseAmountOrNull("EUR")!!, 0.0)
        val dao = db.billInfoDao()
        dao.insert(foreign)
        dao.insert(foreign.copy(money = 10.0, currency = "CNY"))
        dao.insert(foreign.copy(type = BillType.Income))
        dao.insert(foreign.copy(currency = missing))
        dao.insert(foreign.copy(currency = missing, flag = 1))
        dao.insert(foreign.copy(groupId = 77))
        val totals = BillAPI.getMonthlyStats(2026, 9)!!
        assertEquals(mapOf("income" to 70.0, "expense" to 80.0, "missingRateCount" to 1.0), totals)
        val summary = SummaryService.getPeriodData(now, now)
        assertEquals(80.0, summary.expense, 0.0)
        assertEquals(70.0, summary.income, 0.0)
        assertEquals(1, summary.missingRateCount)
        assertEquals(3, summary.bills.size)
        assertEquals(10.0, dao.getBillsByTimeRange(now, now).first().money, 0.0)
        val page = StatisticsService.buildSummaryForWebView(now, now, "本日")
        assertEquals(1, (page["basicStats"] as Map<*, *>)["missingRateCount"])
        assertEquals(listOf(80.0), (page["trend"] as Map<*, *>)["expenses"])
    }

    @Test fun refundsUseNetTotalsAndGrossSharesIncludingCategoriesMergedByName() = runBlocking<Unit> {
        val base = BillInfoModel(type = BillType.Expend, time = now, money = 30.0, cateName = "日常 - 出行")
        val dao = db.billInfoDao()
        dao.insert(base)
        dao.insert(base.copy(cateName = "旅游 - 出行", money = 10.0, currency = usd))
        dao.insert(base.copy(type = BillType.IncomeRefund, money = 80.0))
        val page = StatisticsService.buildSummaryForWebView(now, now, "今日")
        assertEquals(20.0, (page["basicStats"] as Map<*, *>)["totalExpense"])
        val category = (page["expenseByCategory"] as List<*>).single() as Map<*, *>
        assertEquals("出行", category["category"])
        assertEquals(2, category["count"])
        assertEquals(100.0, category["percentage"])
        val weekend = (page["insights"] as Map<*, *>)["weekend"] as Map<*, *>
        assertEquals(100.0, weekend["ratio"])
        val summary = JsonParser.parseString(SummaryService.generateSummary(now, now, "今日")).asJsonObject
        assertEquals(20.0, summary["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
        assertEquals(100.0, summary["expenseByCategory"].asJsonArray.single().asJsonObject["percentage"].asDouble, 0.0)
    }

    @Test fun reportAndChartsUseTheSameMetricsAndIndependentMerchantRankings() = runBlocking<Unit> {
        val dao = db.billInfoDao()
        val base = BillInfoModel(type = BillType.Expend, time = now, money = 40.0)
        repeat(21) { dao.insert(base.copy(shopName = "商户$it")) }
        repeat(3) { dao.insert(base.copy(shopName = "早餐", money = 2.0)) }
        val json = JsonParser.parseString(SummaryService.generateSummary(now, now, "今日")).asJsonObject
        val page = com.google.gson.Gson().toJsonTree(StatisticsService.buildSummaryForWebView(now, now, "今日")).asJsonObject
        for (field in listOf("basicStats", "expenseByCategory", "incomeByCategory", "merchantAnalysis")) {
            assertEquals(field, json[field], page[field])
        }
        val merchants = json["merchantAnalysis"].asJsonObject
        assertEquals("早餐", merchants["topByFrequency"].asJsonArray.first().asJsonObject["merchant"].asString)
        assertEquals(20, merchants["topByAmount"].asJsonArray.size())
        assertEquals(0, page["bills"].asJsonArray.size())
        assertEquals(24, json["bills"].asJsonArray.size())
    }

    @Test fun onlyMissingRatesAreReportedAndInvertedIntervalsAreRejected() = runBlocking<Unit> {
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = now, money = 10.0, currency = missing))
        val summary = JsonParser.parseString(SummaryService.generateSummary(now, now, "今日")).asJsonObject
        assertEquals(1, summary["basicStats"].asJsonObject["missingRateCount"].asInt)
        assertTrue(runCatching { SummaryPeriod(2, 1) }.isFailure)
        assertTrue(runCatching { SummaryService.getPeriodData(2, 1) }.isFailure)
        assertNull(BillAPI.summary(2, 1, "错误区间"))
    }

    @Test fun merchantRankingsAndCountsUseOnlyIncomeAndExpenses() = runBlocking<Unit> {
        val dao = db.billInfoDao()
        val expense = BillInfoModel(type = BillType.Expend, time = now, money = 1.0, shopName = "常去早餐店")
        repeat(3) { dao.insert(expense) }
        repeat(21) { dao.insert(expense.copy(shopName = "商户$it", money = 100.0 + it)) }
        dao.insert(expense.copy(shopName = "   ", money = 999.0))
        dao.insert(expense.copy(type = BillType.Transfer, currency = missing))
        dao.insert(expense.copy(type = BillType.ExpendRepayment))
        dao.insert(expense.copy(flag = BillInfoModel.FLAG_NOT_COUNT, money = 1000.0))
        val page = StatisticsService.buildSummaryForWebView(now, now, "今日")
        assertEquals(25, (page["overview"] as Map<*, *>)["totalTransactions"])
        assertEquals(0, (page["basicStats"] as Map<*, *>)["missingRateCount"])
        assertFalse("月光族" in page["insights"].toString())
        val merchants = page["merchantAnalysis"] as Map<*, *>
        val amount = merchants["topByAmount"] as List<*>
        val frequency = merchants["topByFrequency"] as List<*>
        assertEquals(20, amount.size)
        assertEquals(20, frequency.size)
        assertEquals("商户20", (amount.first() as Map<*, *>)["merchant"])
        assertEquals("常去早餐店", (frequency.first() as Map<*, *>)["merchant"])
        assertEquals(3, (frequency.first() as Map<*, *>)["count"])
    }

    @Test fun changeFromNetRefundUsesAbsolutePreviousBase() = runBlocking<Unit> {
        val refund = BillInfoModel(type = BillType.IncomeRefund, time = now - 1, money = 20.0)
        db.billInfoDao().insert(refund)
        db.billInfoDao().insert(refund.copy(time = now, money = 5.0))
        val page = StatisticsService.buildSummaryForWebView(now, now, "今日")
        assertEquals("+75.0%", (page["overview"] as Map<*, *>)["expenseChange"])
    }

    @Test fun minimumIntegerHashIsAValidWordCloudKey() = runBlocking<Unit> {
        val name = "polygenelubricants"
        assertEquals(Int.MIN_VALUE, name.hashCode())
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = now, money = 30.0, cateName = name))
        val page = StatisticsService.buildSummaryForWebView(now, now, "test")
        assertTrue(page["wordCloud"].toString().contains(name))
    }
}
