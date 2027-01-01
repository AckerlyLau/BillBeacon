package org.ezbook.server.ledger.yimu

import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.ezbook.server.tools.parseTime

class YiMuLedgerReaderTest : CoreTestBase() {
    private val time = parseTime("2024-02-29 12:00")!!
    private val local = BillInfoModel(time = time - 1000, type = BillType.Income, state = BillState.Synced,
        money = 55.0, shopName = "shop", shopItem = "item", ruleName = "rule", channel = "sms",
        rawAccountNameFrom = "raw", rawAccountNameTo = "raw2", tags = "old", extendData = "ext")
    private fun remote(id: String, money: Double = 11.5, time: Long = this.time) = args(
        "bill_id" to id, "time" to time, "amount" to money, "category" to "出行", "sub_category" to "地铁",
        "type" to "expense", "book" to "家庭", "account" to "现金", "to_account" to "备用",
        "remark" to "edited", "tags" to listOf("tag", "test"), "is_excluded" to true,
    )
    private suspend fun link(id: Long, remote: String = "one") = db.mcpWriteAuditDao().insert(
        McpWriteAuditModel(localBillId = id, remoteBillId = remote, writeLogId = "L$id", action = "add_bill"))
    private fun scenario(action: suspend FakeYiMuMcpServer.(YiMuLedgerReader) -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { it.action(YiMuLedgerReader(it.config())) }
    }
    private val LedgerBillView.rows get() = groups.flatMap { it.bills }
    private suspend fun YiMuLedgerReader.feb(key: String = "") = listGrouped(year = 2024, month = 2, keyword = key)

    @Test fun monthPrefetchesMirrorsAndRefundsByChunkAndKeepsOriginalKeys() = scenario { reader ->
        val refundReads = AtomicInteger()
        val mirrorReads = AtomicInteger()
        db.close()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries()
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                val query = sql.trimStart()
                if (query.startsWith("SELECT * FROM refund_match")) refundReads.incrementAndGet()
                if (query.startsWith("SELECT * FROM external_bill")) mirrorReads.incrementAndGet()
            }, Executor { it.run() }).build()
        Db.useForTest(db)
        val dao = db.externalBillDao()
        val key = dao.insert(remote("1", 14.0).bill().copy(refundedAmount = 2.0, reviewState = "ignored"))
        dao.insert(remote("2", 20.0).bill())
        dao.insert(remote("waiting").bill())
        dao.insert(remote("deleted").bill())
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "1", status = "applied",
            strategy = "strategy_a_adjust_origin", refundAmount = 2.0, matchType = "partial"))
        for (id in listOf("2", "waiting")) {
            db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = id, status = "confirmed"))
        }
        val rows = (1..405).map { remote(it.toString(), 12.0) }
        respond = { name, params ->
            if (name != "query_bills") null else {
                val page = rows.drop(params["offset"].asInt).take(params["limit"].asInt)
                args("matched_count" to rows.size, "bills" to page).toString()
            }
        }
        val view = reader.feb()
        assertTrue(view.fromRemote)
        assertEquals(405, view.rows.size)
        assertTrue(view.rows.all { it.money == 12.0 })
        assertEquals(2, refundReads.get())
        assertEquals(3, mirrorReads.get())
        val original = dao.find("yimu_mcp", "1")!!
        assertEquals(key, original.id)
        assertEquals("ignored", original.reviewState)
        assertEquals(14.0, original.money, 0.0)
        assertEquals(20.0, dao.find("yimu_mcp", "2")!!.money, 0.0)
        assertNotNull(dao.find("yimu_mcp", "waiting"))
        assertNull(dao.find("yimu_mcp", "deleted"))
    }

    @Test fun refreshingUnchangedRowsDoesNotMoveTheReviewSnapshot() = scenario { reader ->
        val dao = db.externalBillDao()
        val stable = remote("stable").bill().copy(origin = "external_auto", reviewState = "reviewed", syncedAt = 42)
        val key = dao.insert(stable)
        nextToolResponse = stable.queryResponse()
        assertTrue(reader.feb().fromRemote)
        assertEquals(stable.copy(id = key), dao.byId(key))
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(config()))
        assertNull(pipeline.process(stable.copy(syncedAt = 100), incremental = true))
        assertEquals(stable.copy(id = key), dao.byId(key))
        assertNull(pipeline.process(stable.copy(remark = "手改", syncedAt = 101), incremental = true))
        assertEquals("手改", dao.byId(key)!!.remark)
        assertEquals(101L, dao.byId(key)!!.syncedAt)
    }

    @Test fun activeWritesShieldTheirRowsFromRefreshAndPruningWithoutBlockingOthers() = scenario { reader ->
        val dao = db.externalBillDao()
        val locked = remote("editing").bill().copy(origin = "external_auto", reviewState = "reviewed")
        val absent = locked.copy(remoteId = "deleting")
        val key = dao.insert(locked)
        val otherKey = dao.insert(absent)
        nextToolResponse = args("bills" to listOf(remote("editing", 23.0), remote("free"))).toString()
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(config()))
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val writer = async {
                YiMuBillLocks.run(remoteIds = listOf(locked.remoteId, absent.remoteId)) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            try {
                withTimeout(5_000) {
                    entered.await()
                    assertTrue(reader.feb().fromRemote)
                    assertNull(pipeline.process(locked.copy(money = 77.0), incremental = true))
                    assertEquals(locked.copy(id = key), dao.byId(key))
                    assertEquals(absent.copy(id = otherKey), dao.byId(otherKey))
                    assertNotNull(dao.find(locked.source, "free"))
                }
            } finally {
                release.complete(Unit)
            }
            writer.await()
        }
        assertFalse(YiMuBillLocks.isRemoteLocked(locked.remoteId))
    }

    private suspend fun FakeYiMuMcpServer.reverseResponses(
        first: String, second: String, early: suspend () -> LedgerBillView, late: suspend () -> LedgerBillView,
    ): LedgerBillView = coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        respond = { _, _ ->
            if (entered.complete(Unit)) {
                check(release.await(10, TimeUnit.SECONDS))
                first
            } else second
        }
        val delayed = async { early() }
        try {
            withTimeout(5_000) {
                entered.await()
                assertTrue(late().fromRemote)
            }
        } finally {
            release.countDown()
        }
        delayed.await()
    }

    @Test fun olderHomeResponseCannotReinsertDeletedBillOrReplaceNewMonthlyAmount() = scenario { reader ->
        val now = System.currentTimeMillis()
        val month = YearMonth.now()
        val other = YiMuLedgerReader(YiMuMcpClient(config()))
        val dao = db.externalBillDao()
        val removed = remote("deleted", 2.0, now)
        dao.insert(removed.bill().copy(syncedAt = 1))
        val moved = remote("moved", 4.0, now).bill()
        dao.insert(moved.copy(syncedAt = 1))
        val oldDate = month.atDay(1).minusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val earlier = args("bills" to listOf(remote("edited", 10.0, now), removed, remote("moved", 4.0, oldDate))).toString()
        val current = remote("edited", 25.0, now).apply { remove("is_excluded") }.bill()
        val home = reverseResponses(earlier, current.queryResponse(), { reader.recent() }) {
            other.listGrouped(year = month.year, month = month.monthValue)
        }
        assertEquals(listOf(25.0), home.rows.map { it.money })
        assertNull(dao.find("yimu_mcp", "deleted"))
        assertNull(dao.find("yimu_mcp", "moved"))
        assertEquals(25.0, dao.find("yimu_mcp", "edited")!!.money, 0.0)
        redirect = true
        assertEquals(25.0, reader.monthlyStatsOrNull(month.year, month.monthValue)?.get("expense"))
        assertEquals(listOf(25.0), reader.recent().rows.map { it.money })
    }

    @Test fun newerHomePageProtectsItsIdsButDoesNotOwnTheWholeMonth() = scenario { reader ->
        val now = System.currentTimeMillis()
        val month = YearMonth.now()
        val dao = db.externalBillDao()
        val stable = remote("stable", 3.0, now)
        dao.insert(stable.bill().copy(syncedAt = 1))
        dao.insert(remote("obsolete", 1.0, now).bill().copy(syncedAt = 1))
        val earlier = args("bills" to listOf(remote("edited", 10.0, now), remote("other", 2.0, now))).toString()
        val current = args("bills" to listOf(remote("edited", 25.0, now), stable)).toString()
        val result = reverseResponses(earlier, current, {
            reader.listGrouped(year = month.year, month = month.monthValue)
        }) { reader.recent() }
        assertEquals(listOf(2.0, 3.0, 25.0), result.rows.map { it.money }.sorted())
        assertEquals(1L, dao.find("yimu_mcp", "stable")!!.syncedAt)
        assertNull(dao.find("yimu_mcp", "obsolete"))
        redirect = true
        assertEquals(listOf(2.0, 3.0, 25.0), reader.recent().rows.map { it.money }.sorted())
        assertNull(reader.monthlyStatsOrNull(month.year, month.monthValue))
    }

    @Test fun concurrentDeletesWaitOnlyForTheSameTargetAndInvalidateReports() = scenario { reader ->
        assertNotNull(reader.monthlyStatsOrNull(2024, 2))
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        respond = { name, params ->
            if (name == "delete_bill" && params.str("id") == "one") {
                entered.complete(Unit)
                release.await(10, TimeUnit.SECONDS)
            }
            null
        }
        coroutineScope {
            val first = async { YiMuMcpAPI.deleteRemoteBill(config(), "one") }
            val queued = try {
                withTimeout(5_000) { entered.await() }
                val deletion = async(start = CoroutineStart.UNDISPATCHED) {
                    YiMuMcpAPI.deleteRemoteBill(config(), "one")
                }
                val edit = async(start = CoroutineStart.UNDISPATCHED) {
                    YiMuMcpAPI.updateRemoteBill(config(), "one", local, emptyList())
                }
                assertTrue(withTimeout(5_000) { YiMuMcpAPI.deleteRemoteBill(config(), "two") }.success)
                assertFalse(deletion.isCompleted)
                assertFalse(edit.isCompleted)
                listOf(deletion, edit)
            } finally {
                release.countDown()
            }
            assertTrue(first.await().success)
            queued.forEach { assertFalse(it.await().success) }
        }
        assertEquals(listOf("one", "two"), calls.filter { it.first == "delete_bill" }.map { it.second.str("id") })
        assertTrue(calls.none { it.first == "update_bill" })
        redirect = true
        assertNull(reader.monthlyStatsOrNull(2024, 2))
    }

    @Test fun changingTotalKeepsUniqueLiveRowsWithoutPruningOrAdvancingTheSentinel() = scenario { reader ->
        val dao = db.externalBillDao()
        dao.insert(ExternalBillModel(source = "yimu_mcp", remoteId = "unseen", time = time, type = "expense", money = 4.0))
        respond = { name, query ->
            if (name != "query_bills") null
            else if (query["offset"].asInt == 0) args("bills" to listOf(remote("1")), "total" to 2, "has_more" to true).toString()
            else args("bills" to listOf(remote("1"), remote("2")), "total" to 3, "has_more" to false).toString()
        }
        val result = reader.feb()
        assertTrue(result.fromRemote && !result.degraded)
        assertEquals(setOf("1", "2"), result.remoteLinks.values.map { it.remoteId }.toSet())
        assertNotNull(dao.find("yimu_mcp", "unseen"))
        val client = YiMuMcpClient(config())
        assertTrue(runCatching { client.queryAllBills(requireComplete = true) }.isFailure)
        val before = db.ledgerSyncStateDao().get()?.lastBillSyncTime
        YiMuBillPuller(client, YiMuReviewPipeline(client) { ReviewSuggestion() }).pullAndReview()
        assertEquals(before, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
    }

    @Test fun emptyTailAfterDeletionDoesNotTurnAnIncompleteListIntoADeletion() = scenario { reader ->
        val dao = db.externalBillDao()
        dao.insert(ExternalBillModel(source = "yimu_mcp", remoteId = "other", time = time, type = "expense", money = 4.0))
        respond = { _, query ->
            if (query["offset"].asInt == 0) args("bills" to listOf(remote("1")), "total" to 2).toString()
            else """{"bills":[],"has_more":false}"""
        }
        val result = reader.feb()
        assertTrue(result.fromRemote && !result.degraded)
        assertEquals("1", result.remoteLinks.values.single().remoteId)
        assertNotNull(dao.find("yimu_mcp", "other"))
        assertEquals(listOf(0, 1), calls.map { it.second["offset"].asInt })
    }

    @Test fun bufferProjectionUsesLedgerFieldsWithoutTouchingStorage() = runBlocking<Unit> {
        val external = ExternalBillModel(id = 27, source = "yimu_mcp", remoteId = "receipt", type = "repayment",
            time = time, money = 30.25, fee = 1.5, bookName = "家庭", category = "金融", subCategory = "还款",
            account = "现金", toAccount = "信用卡", remark = "还款", isExcluded = true, tagsJson = """["日常","备用"]""")
        val shown = external.toDisplayBill()
        assertTrue(shown.id < 0)
        assertEquals(BillInfoModel(id = shown.id, type = BillType.ExpendRepayment, state = BillState.Synced,
            time = time, money = 30.25, fee = -1.5, bookName = "家庭", cateName = "金融 - 还款",
            accountNameFrom = "现金", accountNameTo = "信用卡", remark = "还款", flag = BillInfoModel.FLAG_NOT_COUNT,
            tags = "日常,备用"), shown)
        assertEquals(shown, external.toDisplayBill(local = null, tags = listOf("日常", "备用")))
        val legacy = external.copy(type = "income", category = "", tagsJson = "")
        assertEquals(shown.id, legacy.toDisplayBill().id)
        assertEquals("还款", legacy.toDisplayBill().cateName)
        assertTrue(legacy.toDisplayBill().tags.isEmpty())
        assertTrue(BillAPI.range().isEmpty())
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun locationAndFlagsSurviveAnOfflineReadAndBudgetOnlyBillsStillCount() = scenario { reader ->
        val rows = listOf(
            args("bill_id" to 31, "type" to "expense", "time" to time, "amount" to 12.5,
                "location" to "Gate A", "not_into_budget" to true),
            args("bill_id" to 32, "type" to "income", "time" to time, "amount" to 30,
                "location" to "Gate B", "not_into_budget" to true),
            args("bill_id" to 33, "type" to "expense", "time" to time, "amount" to 4,
                "currency" to "USD", "not_into_budget" to true, "not_into_total" to true,
                "location" to "Gate C", "is_reimburse" to true, "refunded_amount" to 1.25),
        )
        respond = { name, _ -> if (name == "query_bills") args("bills" to rows).toString() else null }
        val live = reader.feb("gate a")
        assertTrue(live.fromRemote && !live.degraded)
        assertEquals("31", live.remoteLinks.values.single().remoteId)
        assertEquals(BillInfoModel.FLAG_NOT_BUDGET, live.rows.single().flag)
        assertEquals("", live.rows.single().currency)
        assertEquals(3, db.externalBillDao().count())
        val online = reader.feb()
        val foreign = online.rows.single { it.currency == "USD" }
        val link = RemoteBillRef("33", emptyList(), type = "expense", isExcluded = true, isNotBudget = true,
            isReimburse = true, refundedAmount = 1.25, location = "Gate C")
        assertEquals(link, online.remoteLinks[foreign.id])
        assertEquals(BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET, foreign.flag)

        redirect = true
        val cached = reader.feb("GATE A")
        assertTrue(cached.degraded && !cached.fromRemote)
        assertEquals(live.rows, cached.rows)
        val offline = reader.feb()
        assertEquals(foreign, offline.rows.single { it.currency == "USD" })
        assertEquals(link, offline.remoteLinks[foreign.id])
        assertEquals(mapOf("income" to 30.0, "expense" to 12.5), reader.monthlyStats(2024, 2))
    }

    @Test fun newerCompleteMonthReplacesOverviewAndWritesInvalidateTheResult() = scenario { reader ->
        assertEquals(15.0, reader.monthlyStatsOrNull(2024, 2)?.get("expense"))
        nextToolResponse = args("bills" to listOf(remote("new", 27.5).apply { addProperty("is_excluded", false) })).toString()
        assertTrue(reader.feb().fromRemote)
        redirect = true
        assertEquals(27.5, reader.monthlyStatsOrNull(2024, 2)?.get("expense"))
        redirect = false
        YiMuMcpClient(config()).addBill(BillInput("expense", 10.0, time, "出行"))
        assertEquals("add_bill", calls.last().first)
        redirect = true
        assertNull(reader.monthlyStatsOrNull(2024, 2))
    }

    @Test fun offlineProjectionUsesLinkedMerchantAndSkipsRefundedAndZeroRows() = runBlocking<Unit> {
        link(BillAPI.put(local))
        val dao = db.externalBillDao()
        dao.insert(remote("one").bill())
        dao.insert(remote("zero").bill().copy(money = 0.0))
        dao.insert(remote("refunded").bill())
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "refunded", strategy = ADJUST_ORIGIN,
            status = "applied", matchType = "partial", refundAmount = 11.5))
        val cached = db.remoteRows(time, time).single()
        assertEquals("one", cached.row.remoteId)
        assertEquals("shop", cached.context?.shopName)
        assertTrue(cached.matches(BillQuery(keyword = "item")))
        assertEquals("repayment", local.copy(type = BillType.ExpendRepayment).localRow().type)
        assertEquals("薪资-兼职", local.copy(cateName = "薪资-兼职").localRow().category)
    }

    @Test fun readerFollowsSparseRemoteOmissionsAndExplicitClears() = scenario { reader ->
        val dao = db.externalBillDao()
        dao.insert(remote("legacy").bill().copy(isNotBudget = true, location = "西区", currency = "EUR"))
        val present = remote("legacy", money = 8.5).apply {
            addProperty("not_into_budget", true)
            addProperty("location", "西区")
            addProperty("currency", "EUR")
        }
        nextToolResponse = args("bills" to listOf(present)).toString()
        val known = reader.feb("西区")
        assertTrue(known.fromRemote)
        assertEquals(8.5, known.rows.single().money, 0.0)
        assertEquals("EUR", known.rows.single().currency)
        assertTrue(known.rows.single().hasFlag(BillInfoModel.FLAG_NOT_BUDGET))

        // 真机一木取消不计预算、清空地点或切回本位币时会省略这些键，拉取应立即同步清除。
        val sparse = remote("legacy", money = 9.0)
        nextToolResponse = args("bills" to listOf(sparse)).toString()
        val omitted = reader.feb()
        assertTrue(omitted.fromRemote)
        assertEquals(9.0, omitted.rows.single().money, 0.0)
        assertEquals(BillInfoModel.FLAG_NOT_COUNT, omitted.rows.single().flag)
        assertEquals("", omitted.rows.single().currency)
        assertEquals("", dao.list().single().location)

        sparse.addProperty("not_into_budget", false)
        sparse.addProperty("location", "")
        sparse.addProperty("currency", "")
        nextToolResponse = args("bills" to listOf(sparse)).toString()
        val cleared = reader.feb()
        assertTrue(cleared.fromRemote)
        assertEquals(BillInfoModel.FLAG_NOT_COUNT, cleared.rows.single().flag)
        assertEquals("", cleared.rows.single().currency)
        assertEquals("", dao.list().single().location)
    }

    @Test fun remoteFieldsWinAndDeletedBillsDisappearWithoutCreatingLocalRows() = scenario { reader ->
        val id = BillAPI.put(local)
        link(id)
        val saved = BillAPI.get(id)
        BillAPI.put(local.copy(shopName = "unlinked"))
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("one"), remote("Aa"), remote("BB"))).toString() else null }
        val view = reader.feb()
        assertTrue(view.fromRemote && !view.degraded)
        assertEquals(3, view.rows.size)
        assertEquals(3, view.rows.map { it.id }.filter { it < 0 }.distinct().size)
        assertEquals("2024-02", last("query_bills").str("month"))
        assertTrue(last("query_bills").flag("include_excluded"))
        val row = view.rows.single { view.remoteLinks.getValue(it.id).localBillId == id }
        assertEquals(local.copy(id = row.id, time = time, type = BillType.Expend, money = 11.5,
            cateName = "出行 - 地铁", bookName = "家庭", accountNameFrom = "现金", accountNameTo = "备用",
            remark = "edited", tags = "tag,test", flag = BillInfoModel.FLAG_NOT_COUNT), row)
        assertEquals(id, view.remoteLinks.getValue(row.id).localBillId)
        assertTrue(view.remoteLinks.filterKeys { it != row.id }.values.all { it.localBillId == 0L && it.initialTags == listOf("tag", "test") })
        for (key in listOf("SHOP","item","地铁","EDITED","tag","现金","备用","家庭")) {
            assertTrue(key, reader.feb(key).rows.any { it.id == row.id })
        }
        assertTrue(reader.feb("old").rows.isEmpty())
        assertEquals(view.remoteLinks.keys, reader.feb().remoteLinks.keys)
        assertEquals(mapOf("income" to 18.0, "expense" to 15.0), reader.monthlyStats(2024, 2))
        assertEquals("2024-02-01", last("get_time_stats").str("start_date"))
        assertEquals("2024-02-29", last("get_time_stats").str("end_date"))
        assertEquals("month", last("get_time_stats").str("group_by"))
        respond = { name, _ ->
            if (name == "query_bills") """{"bills":[]}""" else """{"total_income":0,"total_expense":0}"""
        }
        assertTrue(reader.feb().rows.isEmpty())
        assertEquals(0.0, reader.monthlyStats(2024, 2).getValue("income"), 0.0)
        assertEquals(saved, BillAPI.get(id))
        assertEquals(2, BillAPI.range().size)
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun monthlyCardReadsCurrentAndHistoricalTotalsAndFallsBackOnlyWhenMissing() = scenario { reader ->
        val now = YearMonth.now()
        val dao = db.externalBillDao()
        dao.insert(remote("recent", 9.5, System.currentTimeMillis()).bill().copy(isExcluded = false))
        dao.insert(remote("old", 21.5).bill().copy(isExcluded = false))
        respond = { name, _ -> when (name) {
            "get_overview" -> """{"income":2,"expense":3,"this_month":{"income":42,"expense":31.5}}"""
            "get_time_stats" -> """{"total_income":18,"total_expense":7.5,"periods":[]}"""
            else -> null
        } }
        assertEquals(mapOf("income" to 42.0, "expense" to 31.5), reader.monthlyStats(now.year, now.monthValue))
        assertTrue(last("get_overview").entrySet().isEmpty())
        assertEquals(mapOf("income" to 18.0, "expense" to 7.5), reader.monthlyStats(2024, 2))
        assertEquals(listOf("get_overview", "get_time_stats"), calls.map { it.first })
        respond = { _, _ -> "{}" }
        assertEquals(mapOf("income" to 42.0, "expense" to 31.5), reader.monthlyStatsOrNull(now.year, now.monthValue))
        assertEquals(mapOf("income" to 18.0, "expense" to 7.5), reader.monthlyStatsOrNull(2024, 2))
        assertEquals(2, dao.count())
    }

    @Test fun recentSliceIsNeverAMonthlyReportAndVerifiedZeroCanReplaceTheLastOverview() = scenario { reader ->
        val month = YearMonth.now()
        suspend fun report(source: YiMuLedgerReader, base: String = "CNY") =
            source.monthlyStatsOrNull(month.year, month.monthValue, base)
        val recent = (1..5).map { remote("recent$it", 15.0, System.currentTimeMillis()).apply { remove("is_excluded") } }
        nextToolResponse = args("bills" to recent, "total" to 12, "truncated" to true, "next_offset" to 5).toString()
        assertEquals(5, reader.recent().rows.size)
        redirect = true
        assertNull(report(reader))
        redirect = false
        nextToolResponse = """{"this_month":{"income":900,"expense":245}}"""
        val confirmed = report(reader)
        assertEquals(mapOf("income" to 900.0, "expense" to 245.0), confirmed)
        redirect = true
        assertEquals(confirmed, report(YiMuLedgerReader(config())))
        assertNull(report(reader, "EUR"))
        assertNull(report(YiMuLedgerReader(config().copy(endpointChangedAt = System.currentTimeMillis()))))
        redirect = false
        nextToolResponse = """{"this_month":{"income":0,"expense":0}}"""
        assertEquals(mapOf("income" to 0.0, "expense" to 0.0), report(reader))
    }

    @Test fun pendingQueueDoesNotOverlayRemoteAndLocalModeRetainsFilters() = scenario { reader ->
        val id = BillAPI.put(local.copy(state = BillState.Edited, bookName = "待同步"))
        link(id)
        val wait = BillAPI.put(local.copy(state = BillState.Wait2Edit))
        BillAPI.put(local.copy(groupId = wait, state = BillState.Wait2Edit))
        val moved = BillAPI.put(local.copy(state = BillState.Edited, time = time + 86_400_000L))
        link(moved, "two")
        val localReader = YiMuLedgerReader(config().copy(enabled = false))
        assertEquals(id, localReader.listGrouped(listOf("Edited"), 2024, 2, "待同步").rows.single().id)
        assertEquals(wait, localReader.listGrouped(listOf("Wait2Edit")).rows.single().id)
        assertTrue(reader.listGrouped(listOf("Edited")).rows.isEmpty())
        assertEquals(0, server.requestCount)
        respond = { _, _ -> args("bills" to listOf(remote("one"), remote("two"), remote("three"))).toString() }
        val view = reader.feb()
        assertEquals(3, view.rows.size)
        assertEquals(setOf(id, moved, 0L), view.remoteLinks.values.map { it.localBillId }.toSet())
        assertTrue(view.rows.all { it.id < 0 && it.state == BillState.Synced && it.money == 11.5 })
        assertEquals(3, reader.feb("edited").rows.size)
        assertEquals(3, reader.listGrouped(listOf("Synced"), 2024, 2).rows.size)
    }

    @Test fun allTimeIsBoundedAndRecentRequestsFiveWithoutUnfinishedQueue() = scenario { reader ->
        BillAPI.put(local.copy(state = BillState.Wait2Edit))
        val date = LocalDate.now()
        respond = { _, _ -> args("bills" to listOf(remote("new", time = System.currentTimeMillis()))).toString() }
        assertEquals(1, reader.listGrouped().rows.size)
        val query = last("query_bills")
        assertEquals(date.minusDays(89).toString(), query.str("start_date"))
        assertEquals(date.toString(), query.str("end_date"))
        assertEquals(1, reader.recent().rows.size)
        assertEquals(5, last("query_bills").get("limit").asInt)
    }

    @Test fun invalidOrMissingMoneyDegradesWhileRealZeroStaysRemote() = scenario { reader ->
        val id = BillAPI.put(local)
        for (bad in listOf(null, "wrong", "NaN", "Infinity", "1e400", "1e-400", "1f")) {
            val item = remote("invalid").apply {
                remove("amount")
                if (bad != null) addProperty("amount", bad)
            }
            nextToolResponse = args("bills" to listOf(item)).toString()
            val view = reader.feb()
            assertTrue(view.degraded)
            assertTrue(view.rows.isEmpty())
            assertNotNull(BillAPI.get(id))
            nextToolResponse = args("total_income" to bad, "total_expense" to 42).toString()
            assertEquals(mapOf("income" to 0.0, "expense" to 0.0), reader.monthlyStats(2024, 2))
        }
        nextToolResponse = args("bills" to listOf(remote("zero", 0.0))).toString()
        assertEquals(0.0, reader.feb().rows.single().money, 0.0)
    }

    @Test fun failedSecondPageAndBrokenOverviewFallBackToMirrorOnly() = scenario { reader ->
        BillAPI.put(local)
        db.externalBillDao().insert(remote("cache", 19.0).bill().copy(isExcluded = false))
        respond = { _, p ->
            if (p.str("offset") == "0") args("bills" to listOf(remote("partial")), "truncated" to true, "next_offset" to 1).toString()
            else """{"success":false}"""
        }
        val fallback = reader.feb()
        assertTrue(!fallback.fromRemote && fallback.degraded && fallback.remoteLinks.values.single().remoteId == "cache")
        assertEquals(19.0, fallback.rows.single().money, 0.0)
        assertNull(db.externalBillDao().find("yimu_mcp", "partial"))
        assertEquals(2, calls.size)
        nextToolResponse = """{"income":"invalid"}"""
        assertEquals(mapOf("income" to 0.0, "expense" to 19.0), reader.monthlyStats(2024, 2))
        redirect = true
        assertTrue(reader.recent().degraded)
        assertEquals(mapOf("income" to 0.0, "expense" to 19.0), reader.monthlyStats(2024, 2))
    }

    @Test fun linkedEditAndDeleteLeaveRecognitionHistoryIntact() = scenario { reader ->
        val id = BillAPI.put(local)
        val saved = BillAPI.get(id)
        link(id)
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("one"))).toString() else null }
        val view = reader.feb()
        val ref = view.remoteLinks.values.single()
        assertEquals(id, ref.localBillId)
        val edited = view.rows.single().copy(money = 24.0)
        assertTrue(YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, edited, ref.initialTags, ref.localBillId).success)
        assertEquals(24.0, db.externalBillDao().list().single().money, 0.0)
        assertEquals(saved, BillAPI.get(id))
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), ref.remoteId, id).success)
        assertEquals(saved, BillAPI.get(id))
        assertEquals(0, db.externalBillDao().count())
        assertTrue(db.mcpWriteAuditDao().activeForBill(id).isEmpty())
        assertEquals(listOf("query_bills", "update_bill", "delete_bill"), calls.map { it.first })
    }

    @Test fun pureExpenseAndIncomeUseOnlyTheTargetAndTagDiff() = scenario { reader ->
        val current = remote("only")
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(current)).toString() else null }
        val view = reader.feb()
        val bill = view.rows.single()
        val ref = view.remoteLinks.getValue(bill.id)
        assertEquals(0L, BillAPI.put(bill))
        val mistaken = YiMuAdapter { config() }.syncBill(bill, org.ezbook.server.ledger.LedgerSyncOptions()) {
            error("unexpected URI")
        }
        assertFalse(mistaken.success)
        YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, bill.copy(remark = "new", tags = "test,tag"), ref.initialTags)
        assertEquals("new", last("update_bill").str("remark"))
        assertFalse(last("update_bill").has("sub_category"))
        current.addProperty("remark", "new")
        val second = reader.feb().remoteLinks.getValue(bill.id)
        assertEquals("only", last("update_bill").str("id"))
        YiMuMcpAPI.updateRemoteBill(config(), ref.remoteId, bill.copy(type = BillType.Income,
            cateName = "工资", tags = "tag,bonus", money = 65.0), second.initialTags)
        assertEquals("income", last("update_bill").str("type"))
        assertEquals(listOf("bonus"), last("set_bill_tags").items("add").map { it.asString })
        assertEquals(listOf("test"), last("set_bill_tags").items("remove").map { it.asString })
        assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill", "set_bill_tags"), calls.map { it.first })
        assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        assertTrue(BillAPI.range().isEmpty())
        assertEquals(65.0, db.externalBillDao().find("yimu_mcp","only")!!.money, 0.0)
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), "only").success)
        assertEquals("only", last("delete_bill").str("id"))
        assertEquals(0, db.externalBillDao().count())
    }

    @Test fun refusalKeepsMirrorAndExplicitAbsenceClearsOnlyTheTarget() = scenario { reader ->
        var target = "delete"
        var failure = "permission denied"
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote(target))).toString()
            else args("success" to false, "message" to failure).toString() }
        val dao = db.externalBillDao()
        listOf("edit", "delete", "other").forEach { dao.insert(ExternalBillModel(source = "yimu_mcp", remoteId = it)) }
        val delete = reader.feb().remoteLinks.values.single()
        assertFalse(YiMuMcpAPI.deleteRemoteBill(config(), delete.remoteId).success)
        assertEquals(3, dao.count())
        target = "edit"
        failure = "原账单已删除"
        val edit = reader.feb().remoteLinks.values.single()
        val error = YiMuMcpAPI.updateRemoteBill(config(), "edit", local.copy(id = -50), edit.initialTags)
        assertTrue(error.remoteMissing)
        failure = "bill not found"
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), delete.remoteId).success)
        assertEquals("other", dao.list().single().remoteId)
        assertTrue(BillAPI.range().isEmpty())
    }

    @Test fun feeIsNegativeForTransfersAndRepaymentsOnly() = scenario { reader ->
        val rows = listOf("transfer", "repayment", "expense").map { name ->
            remote(name).apply { addProperty("type", name); addProperty("fee", 1.25) }
        }
        respond = { _, _ -> args("bills" to rows).toString() }
        val view = reader.feb()
        assertEquals(3, view.rows.size)
        view.rows.forEach { bill ->
            val kind = view.remoteLinks.getValue(bill.id).remoteId
            assertEquals(if (kind == "expense") 1.25 else -1.25, bill.fee, 0.0)
        }
    }

    @Test fun deletingRemoteOnlyAfterEvictionClosesAllAndOnlyItsReceipts() = scenario { reader ->
        respond = { name, _ -> if (name == "query_bills") args("bills" to listOf(remote("gone"))).toString() else null }
        link(700, "gone")
        link(800, "survivor")
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(action = "update_bill", remoteBillId = "gone", writeLogId = "Z"))
        assertTrue(YiMuMcpAPI.deleteRemoteBill(config(), reader.feb().remoteLinks.values.single().remoteId).success)
        assertEquals("survivor", db.mcpWriteAuditDao().list().single().remoteBillId)
        assertTrue(db.mcpWriteAuditDao().activeForBill(700).isEmpty())
    }
}
