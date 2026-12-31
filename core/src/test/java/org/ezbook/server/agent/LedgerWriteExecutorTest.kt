/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import org.ezbook.server.constant.Setting
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.qianji.QianJiAdapter
import org.ezbook.server.ledger.xiaoxin.XiaoXinAdapter
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yiyu.YiYuAdapter
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class LedgerWriteExecutorTest : CoreTestBase() {
    private var adapter: McpLedgerAdapter = LocalLedgerMcpAdapter()
    private val registry by lazy { AgentToolRegistry(db) { adapter } }
    private val executor by lazy { LedgerWriteExecutor(db) { adapter } }
    private val expense = obj("type" to "expense", "amount" to 12, "category" to "餐饮 - 午餐",
        "time" to "2026-01-01 12:00", "tags" to listOf("日常"))
    private val add = expense.deepCopy().apply { addProperty("action", "add_bill") }
    private val batch = obj("action" to "add_bills", "bills" to listOf(expense, expense))
    private val transfer = obj("action" to "add_transfer", "amount" to 15, "from_account" to "钱包",
        "to_account" to "现金", "fee" to 0.5)
    private fun update(id: Long) = obj("action" to "update_bill", "args" to obj(
        "id" to id, "amount" to 20, "tags" to listOf("午餐"), "create_tags" to true))
    private fun tag(id: Long) = obj("action" to "set_bill_tags", "ids" to listOf(id),
        "add" to listOf("新"), "remove" to listOf("旧"))
    private fun delete(id: Long) = obj("action" to "delete_bill", "id" to id)
    private val undo = obj("action" to "undo_write", "id" to 802)

    private suspend fun propose(vararg ops: JsonObject) =
        registry.call(PROPOSE_WRITES, obj("summary" to "请核对", "operations" to ops.toList()))

    private suspend fun plan(vararg ops: JsonObject) = checkNotNull(propose(*ops).writePlan)
    private suspend fun rows() = db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE)

    private fun useServer(server: FakeYiMuMcpServer) {
        adapter = YiMuMcpLedgerAdapter(server.config())
        server.respond = { tool, args ->
            when (tool) {
                "query_bills" -> obj("bills" to listOf(obj(
                    "bill_id" to args["ids"].asJsonArray.single(), "time" to "2026-01-03 11:33",
                    "type" to "expense", "amount" to 10, "account" to "零钱", "category" to "餐饮",
                    "remark" to "示例消费", "tags" to listOf("旧"),
                ))).toString()
                "list_write_log" -> """{"logs":[{"id":802,"summary":"示例操作","action":"update_bill"}]}"""
                else -> null
            }
        }
    }

    @Test fun categoryOnlyPatchKeepsHyphenatedIncomeName() {
        val update = obj("action" to "update_bill", "id" to 12, "category" to "兼职-日结")
        val operation = obj("operations" to listOf(update)).operations().single()
        val edited = operation.edited(ExternalBillModel(type = "income", category = "其他"))
        assertEquals("兼职-日结", edited.category)
        assertEquals("", edited.subCategory)
    }

    @Test fun newLocalBillsAndTransfersUseTheConfiguredBaseCurrency() = runBlocking {
        db.settingDao().set(Setting.SETTING_BASE_CURRENCY, "EUR")
        val plan = plan(batch, transfer)
        executor.execute(plan, plan.items.mapTo(mutableSetOf()) { it.id })
        assertEquals(3, rows().size)
        assertTrue(rows().all { it.currency == "EUR" })
    }

    @Test fun previewAllSevenReadsOnlyAndExecutionUpdatesMirrorsAndCanUndo() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val links = db.mcpWriteAuditDao()
            links.insert(McpWriteAuditModel(localBillId = 91, remoteBillId = "23", action = "link"))
            val all = plan(add, batch, transfer, update(21), tag(22), delete(23), undo)
            assertEquals(ledgerActions.toSet(), all.items.map { it.action }.toSet())
            assertEquals(listOf("query_bills", "query_bills", "query_bills", "list_write_log"), server.calls.map { it.first })
            assertEquals(0, db.externalBillDao().count())
            assertTrue(all.items[3].detail.contains("10.0 → 20.0"))
            assertTrue(all.items[4].detail.contains("旧 → 新"))
            for (part in listOf("零钱", "示例消费", "餐饮", "10.0", "2026-01-03")) assertTrue(part in all.items[5].detail)
            assertTrue("示例操作" in all.items[6].detail)
            val status = executor.execute(all, (0..6).toSet())
            assertEquals(7, status.size)
            assertTrue(status.values.all { it.done })
            assertTrue((0..5).all { status.getValue(it).canUndo })
            assertFalse(status.getValue(6).canUndo)
            assertEquals("802", server.last("undo_write")["id"].asString)
            assertEquals("午餐", server.last("update_bill")["tags"].asJsonArray.single().asString)
            assertTrue(server.last("update_bill")["create_tags"].asBoolean)
            val forbidden = listOf("is_excluded", "is_reimburse", "not_into_total", "not_into_budget", "location")
            for (action in listOf("add_bill", "add_bills", "update_bill")) {
                val actual = server.last(action).toString()
                assertFalse(forbidden.any { it in actual })
            }
            val dao = db.externalBillDao()
            assertEquals(20.0, dao.find(YIMU, "21")!!.money, 0.0)
            assertEquals("""["新"]""", dao.find(YIMU, "22")!!.tagsJson)
            assertTrue(links.activeForRemote("23").isEmpty())
            assertEquals(6, dao.count())
            server.nextToolResponse = """{"undone":{"write_log_id":"L6","bill_id":123},"write_log_id":"L7"}"""
            for (i in 5 downTo 0) assertTrue(executor.undo(all, i).undone)
            assertEquals(listOf("802", "L6", "L5", "L4", "L3", "L2", "L1"),
                server.calls.filter { it.first == "undo_write" }.map { it.second["id"].asString })
            assertEquals(3, dao.count())
            assertEquals(10.0, dao.find(YIMU, "21")!!.money, 0.0)
            assertEquals("""["旧"]""", dao.find(YIMU, "22")!!.tagsJson)
            assertNull(dao.find(YIMU, "23"))
            assertTrue(links.activeForRemote("23").isEmpty())
            assertEquals(10.0, dao.find(YIMU, "123")!!.money, 0.0)
            assertEquals(91L, links.activeForRemote("123").single().localBillId)
        }
    }

    @Test fun undoDeleteWithoutRestoredIdWaitsForPullRatherThanRestoringObsoleteLink() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val links = db.mcpWriteAuditDao()
            links.insert(McpWriteAuditModel(localBillId = 91, remoteBillId = "23"))
            val plan = plan(delete(23))
            assertTrue(executor.execute(plan, setOf(0)).getValue(0).canUndo)
            assertTrue(executor.undo(plan, 0).undone)
            assertNull(db.externalBillDao().find(YIMU, "23"))
            assertTrue(links.activeForBill(91).isEmpty())
        }
    }

    @Test fun undoFromHistoryRemovesConfirmedMissingBillFromOfflineDetailsAndTotals() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            adapter = YiMuMcpLedgerAdapter(server.config())
            server.respond = { tool, _ ->
                when (tool) {
                    "add_bill" -> """{"bill_id":72,"write_log_id":802}"""
                    "list_write_log" -> """{"logs":[{"id":802,"action":"add_bill","summary":"新增支出"}]}"""
                    "undo_write" -> """{"undone_write_log_id":802,"bill_id":72}"""
                    "query_bills" -> """{"bills":[],"matched_count":0,"truncated":false}"""
                    else -> null
                }
            }
            val counted = add.deepCopy().apply { addProperty("is_excluded", false) }
            assertTrue(executor.execute(plan(counted), setOf(0)).getValue(0).done)
            val undoPlan = plan(undo)
            val dao = db.externalBillDao()
            assertFalse(dao.find(YIMU, "72")!!.isExcluded)
            assertTrue(executor.execute(undoPlan, setOf(0)).getValue(0).done)
            val query = server.last("query_bills")
            assertEquals("72", query["ids"].asJsonArray.single().asString)
            assertTrue(query["include_excluded"].asBoolean)
            assertNull(dao.find(YIMU, "72"))

            server.redirect = true
            val detail = registry.call(BILLS, obj("ids" to listOf("72")))
            val data = JsonParser.parseString(detail.content).asJsonObject
            assertEquals("local_cache", data["source"].asString)
            assertEquals(0, data["items"].asJsonArray.size())
            val overview = registry.call(STATS, obj("metric" to "overview", "month" to "2026-01"))
            assertEquals(0.0, JsonParser.parseString(overview.content).asJsonObject["expense"].asDouble, 0.0)
        }
    }

    @Test fun historyUndoKeepsUncertainRowsAndRefreshesRemainingTargetsWithoutReplay() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val dao = db.externalBillDao()
            for (id in listOf("71", "72", "73", "802")) {
                dao.upsert(ExternalBillModel(source = YIMU, remoteId = id, money = 12.0, type = "expense"))
            }
            val normal = server.respond
            server.respond = { tool, args ->
                when {
                    tool == "undo_write" -> """{"undone_write_log_id":802,"bill_ids":[71,72,73]}"""
                    tool != "query_bills" -> normal?.invoke(tool, args)
                    args["ids"].asJsonArray.single().asInt == 71 -> """{"bills":[],"truncated":true}"""
                    args["ids"].asJsonArray.single().asInt == 73 -> """{"bills":[],"matched_count":0}"""
                    else -> normal?.invoke(tool, args)
                }
            }
            val undoPlan = plan(undo)
            val result = executor.execute(undoPlan, setOf(0)).getValue(0)
            assertTrue(result.done && !result.retryable && "待刷新" in result.message)
            assertEquals(12.0, dao.find(YIMU, "71")!!.money, 0.0)
            assertEquals(10.0, dao.find(YIMU, "72")!!.money, 0.0)
            assertNull(dao.find(YIMU, "73"))
            assertNotNull(dao.find(YIMU, "802"))
            executor.execute(undoPlan, setOf(0))
            assertEquals(1, server.calls.count { it.first == "undo_write" })
        }
    }

    @Test fun confirmedWriteShowsTheToolReasonWithoutExposingCredentials() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val writes = plan(add)
            suspend fun refuse(message: String): String {
                server.nextToolResponse = obj("success" to false, "message" to message).toString()
                val status = executor.execute(writes, setOf(0)).getValue(0)
                assertFalse(status.done)
                assertTrue(status.retryable)
                return status.message
            }
            val reason = "找不到账户: 工商银行(4344)"
            assertEquals(reason, refuse(reason))
            assertEquals("分类不存在: 其他-理财支出", refuse("分类不存在:\n其他-理财支出"))
            assertFalse(FakeYiMuMcpServer.SECRET in refuse("Bearer ${FakeYiMuMcpServer.SECRET}"))
        }
    }

    @Test fun rejectedWritesAreExplicitlyRetryableAndConcurrentConfirmDoesNotReplay() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val writes = plan(add, transfer)
            server.failWrite = true
            val rejected = executor.execute(writes, setOf(0, 1))
            assertTrue(rejected.getValue(0).retryable)
            assertFalse(rejected.containsKey(1))
            assertEquals(listOf("add_bill"), server.calls.map { it.first })
            server.failWrite = false
            server.delayWrite = true
            List(4) { async { executor.execute(writes, setOf(0, 1)) } }.awaitAll()
            assertEquals(listOf("add_bill", "add_bill", "add_transfer"), server.calls.map { it.first })
            List(3) { async { executor.undo(writes, 0) } }.awaitAll()
            assertEquals(1, server.calls.count { it.first == "undo_write" })
        }
    }

    @Test fun blankOptionalFieldsStayOutOfTheEditAndReadDenialReachesTheUser() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val writes = plan(obj("action" to "update_bill", "id" to 21, "account" to " ", "book" to "",
                "category" to "", "remark" to "新备注"))
            server.nextToolResponse = """{"success":false,"message":"查询权限未启用"}"""
            val denied = executor.execute(writes, setOf(0)).getValue(0)
            assertTrue(denied.retryable && !denied.done)
            assertEquals("查询权限未启用", denied.message)
            assertTrue(server.calls.none { it.first == "update_bill" })
            assertTrue(executor.execute(writes, setOf(0)).getValue(0).done)
            assertEquals(setOf("id", "remark"), server.last("update_bill").keySet())
            val saved = db.externalBillDao().find(YIMU, "21")!!
            assertEquals("零钱", saved.account)
            assertEquals("餐饮", saved.category)
        }
    }

    @Test fun endpointChangeOrEditedRemoteValueInvalidatesTheConfirmation() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val plan = plan(delete(31))
            adapter = YiMuMcpLedgerAdapter(server.config().copy(endpoint = "http://127.0.0.1:7991/mcp"))
            assertFalse(executor.execute(plan, setOf(0)).getValue(0).done)
            useServer(server)
            server.nextToolResponse = """{"bills":[{"bill_id":31,"amount":13,"type":"expense","time":"2026-01-03 11:33"}]}"""
            assertFalse(executor.execute(plan, setOf(0)).getValue(0).retryable)
            assertEquals(listOf("query_bills", "query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun ledgerSwitchWhileWaitingForTargetReadCannotAuthorizeDelete() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            val writes = plan(delete(31))
            val reply = server.respond
            server.respond = { name, args ->
                if (name == "query_bills") adapter = LocalLedgerMcpAdapter()
                reply?.invoke(name, args)
            }
            val result = executor.execute(writes, setOf(0))
            assertFalse(result.getValue(0).done)
            assertEquals(listOf("query_bills", "query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun invalidMixedOperationsAndCredentialsDoNotReachTheServer() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            useServer(server)
            for (bad in listOf(
                obj("action" to "do_anything"), obj("action" to "set_bill_tags", "ids" to listOf(99)),
                obj("action" to "update_bill", "id" to "1", "amount" to -1),
                add.deepCopy().apply { addProperty("is_excluded", true) },
                batch.deepCopy().apply { getAsJsonArray("bills")[1].asJsonObject.addProperty("is_excluded", true) },
                obj("action" to "update_bill", "id" to "1", "is_excluded" to false),
                obj("action" to "update_bill", "id" to "1", "is_reimburse" to true),
                add.deepCopy().apply { addProperty("remark", FakeYiMuMcpServer.SECRET) },
                add.deepCopy().apply { addProperty("account", "Bearer test-credential-abc") },
            )) {
                val result = propose(delete(7), bad)
                assertNull(result.writePlan)
                assertFalse(result.content.contains(FakeYiMuMcpServer.SECRET))
            }
            assertNull(propose(delete(7), tag(7)).writePlan)
            assertTrue(server.calls.isEmpty())
            adapter = YiMuMcpLedgerAdapter(YiMuMcpConfig())
            assertTrue("yimu_mcp_unavailable" in propose(add).content)
            assertTrue(rows().isEmpty())
        }
    }

    @Test fun localAllChangesUseSnapshotsAndDeletionRestoresChildren() = runBlocking<Unit> {
        val dao = db.billInfoDao()
        val old = BillInfoModel(type = BillType.Expend, state = BillState.Synced, money = 6.0, time = 1_700_000_000_000,
            flag = BillInfoModel.FLAG_NOT_BUDGET, cateName = "交通", tags = "旧", remark = "示例")
        val ids = List(3) { dao.insert(old) }
        val childId = dao.insert(old.copy(groupId = ids[2], appDataId = 17L))
        val original = rows().toSet()
        val localExpense = expense.deepCopy().apply { addProperty("is_excluded", true) }
        val localAdd = localExpense.deepCopy().apply { addProperty("action", "add_bill") }
        val localBatch = obj("action" to "add_bills", "bills" to listOf(localExpense, localExpense))
        val plan = plan(localAdd, localBatch, transfer, update(ids[0]), tag(ids[1]), delete(ids[2]))
        assertEquals(original.size, rows().size)
        assertTrue(executor.execute(plan, setOf(0, 1, 2, 3, 4, 5)).values.all { it.canUndo })
        assertEquals(6, rows().size)
        assertEquals(3, rows().count { it.cateName == "餐饮 - 午餐" && it.flag == 1 })
        assertEquals(-0.5, rows().single { it.type == BillType.Transfer }.fee, 0.0)
        assertEquals(20.0, dao.queryId(ids[0])!!.money, 0.0)
        assertEquals("新", dao.queryId(ids[1])!!.tags)
        assertNull(dao.queryId(childId))
        for (i in 5 downTo 0) assertTrue(executor.undo(plan, i).undone)
        assertEquals(original, rows().toSet())
        assertEquals(17L, dao.queryId(childId)!!.appDataId)
        assertTrue("unsupported_by_ledger" in propose(undo).content)
    }

    @Test fun localUndoNeverOverwritesSubsequentEditsOrTouchesPendingRows() = runBlocking<Unit> {
        val pending = db.billInfoDao().insert(BillInfoModel(money = 7.0, state = BillState.Edited))
        assertNull(propose(delete(pending)).writePlan)
        val plan = plan(add)
        assertTrue(executor.execute(plan, setOf(0)).getValue(0).canUndo)
        val newer = rows().first { it.id != pending }.copy(remark = "后来修改")
        db.billInfoDao().update(newer)
        assertFalse(executor.undo(plan, 0).undone)
        assertEquals(newer, db.billInfoDao().queryId(newer.id))
    }

    @Test fun uriLedgersOnlyLaunchConfirmedAddsAndRetainPartialBatchProgress() = runBlocking<Unit> {
        for (ledger in listOf(QianJiAdapter(), XiaoXinAdapter(), YiYuAdapter())) {
            val requests = mutableListOf<String>()
            var allow = false
            adapter = UriLedgerMcpAdapter(ledger, LedgerSyncOptions(featureAssetManage = true)) {
                requests.add(it.toString())
                allow
            }
            val before = rows().size
            for (bad in listOf(update(1), tag(1), delete(1), undo)) {
                val result = propose(add, bad)
                assertNull(result.writePlan)
                assertEquals("unsupported_by_ledger", JsonParser.parseString(result.content).asJsonObject["error"].asString)
            }
            val plan = plan(add, batch, transfer)
            assertTrue(requests.isEmpty())
            assertTrue(executor.execute(plan, setOf(0)).getValue(0).retryable)
            assertEquals(before, rows().size)
            allow = true
            adapter = LocalLedgerMcpAdapter()
            assertFalse(executor.execute(plan, setOf(0)).getValue(0).done)
            adapter = UriLedgerMcpAdapter(ledger, LedgerSyncOptions()) { requests.add(it.toString()); allow }
            val status = executor.execute(plan, setOf(0, 1, 2, 3))
            assertEquals(4, status.size)
            assertTrue(status.values.all { it.done && !it.canUndo })
            assertEquals(5, requests.size)
            assertEquals(before + 4, rows().size)
            assertTrue(requests.all { "://" in it })
        }
    }
}
