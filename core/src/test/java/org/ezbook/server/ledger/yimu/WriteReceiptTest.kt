package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class WriteReceiptTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val audits get() = db.mcpWriteAuditDao()
    private val mirrors get() = db.externalBillDao()
    private val input = BillInput("expense", 12.0, now, "食品")

    @Test fun normalIdsAndEmptyRpcSuccessAllowTargetedWritesAndNormalizedTags() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val id = "B2026-8888"
            server.nextToolResponse = """{"bill_id":"$id"}"""
            assertEquals(listOf(id), client.addBill(input.copy(tags = listOf("2026"), remark = "8888"), 4).remoteIds)
            server.nextToolResponse = "{}"
            client.updateBill(id, BillPatch(remark = "调整"))
            server.nextToolResponse = """{"after":{"tags":[" 早餐 ","早餐"," "]}}"""
            client.setBillTags(listOf(id), listOf(" 早餐 ", "早餐", " "), listOf("晚餐 "))
            assertEquals("早餐", server.last("set_bill_tags")["add"].asJsonArray.single().asString)
            server.nextToolResponse = "{}"
            client.deleteBill(id)
            assertNull(mirrors.find("yimu_mcp", id))
            assertEquals(listOf("add_bill", "update_bill", "set_bill_tags", "delete_bill"), server.calls.map { it.first })
        }
    }

    @Test fun onlyTheSpecifiedBillCanBeMissingAndBusinessHintsExcludeCredentials() {
        fun denied(text: String) = runCatching {
            YiMuWriteTarget(args("id" to "12345"), "delete_bill").check(args("success" to false, "message" to text))
        }.exceptionOrNull() as McpException
        for (message in listOf("账单 #12345 不存在", "Bill 12345 not found", "未找到账单 #12345")) {
            assertEquals(McpException.ToolFailure.NOT_FOUND, denied(message).toolFailure)
        }
        for (message in listOf("账单 #12346 不存在", "Bill 12346 not found", "not found", "分类不存在")) {
            assertEquals(McpException.ToolFailure.OTHER, denied(message).toolFailure)
        }
        assertEquals("分类「外卖」不存在", denied("分类「外卖」不存在").message)
        assertEquals("未开启允许AI记账", denied("未开启允许AI记账").message)
        assertFalse(denied("参数错误 token=TEST_SECRET").message!!.contains("TEST_SECRET"))
    }

    @Test fun conflictingAddsCannotCreateLinksOrFallBack() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(fallbackUri = true)
            val adapter = YiMuAdapter { config }
            val evidence = listOf(
                """"after":{"bill_id":"B"}""",
                """"data":{"remote_id":"B"}""",
                """"bill_ids":["A","B"]""",
            )
            for ((i, extra) in evidence.withIndex()) {
                val bill = BillInfoModel(money = 12.0, type = BillType.Expend, state = BillState.Edited, time = now + i)
                bill.id = BillAPI.put(bill)
                server.nextToolResponse = """{"success":true,"bill_id":"A","write_log_id":"L$i",$extra}"""
                suspend fun send() = adapter.syncBill(bill, LedgerSyncOptions(skipDuplicateCheck = true)) { error("unexpected URI") }
                val outcome = send()
                assertFalse(outcome.success)
                assertTrue(outcome.reason.isNotBlank())
                assertTrue(audits.activeForBill(bill.id).isEmpty())
                assertEquals(listOf("add_bill"), server.calls.drop(i).map { it.first })
                assertEquals(0, mirrors.count())
            }
        }
    }

    @Test fun completedStatusesAndHumanReadableTextRespectThePrimaryReceipt() {
        val statuses = listOf("ok", "success", "successful", "succeeded", "done", "completed", "applied",
            "created", "saved", "added", "updated", "deleted")
        val note = args("type" to "text", "text" to "[成功] 已记账")
        for (status in statuses) {
            val payload = args("status" to status, "bill_id" to 7, "write_log_id" to "L", "id" to "operation",
                "after" to args("bill_id" to "7"), "message" to "[成功] 已记账")
            val result = args("structuredContent" to payload, "content" to listOf(note))
            val proof = YiMuWriteTarget(input.params(), "add_bill")
            val rpc = args("jsonrpc" to "2.0", "id" to 1, "result" to result)
            val selected = McpJsonRpc.result(rpc, 1, proof::check)
            assertEquals(status, McpJsonRpc.toolData(selected).str("status"))
            assertEquals(listOf("7"), proof.remoteIds)
        }
    }

    @Test fun legacyTextAndStandardBooleansWorkForReadsAndWrites() {
        for ((yes, no) in listOf(true to false, 1 to 0, "是" to "否", "yes" to "no", "true" to "false")) {
            val payload = args("ok" to yes, "refused" to no, "writeLogId" to "L", "id" to "9")
            val text = args("text" to payload.toString())
            val result = args("isError" to no, "content" to listOf(text, args("text" to "说明")))
            val proof = YiMuWriteTarget(input.params(), "add_bill")
            proof.check(result)
            assertEquals(listOf("9"), proof.remoteIds)
            assertEquals(payload, McpJsonRpc.toolData(result))
            val denied = args("isError" to yes, "content" to listOf(args("text" to "金额必须大于0")))
            val failure = runCatching { McpJsonRpc.toolData(denied) }.exceptionOrNull() as McpException
            assertEquals(McpException.Kind.TOOL, failure.kind)
            assertEquals(McpException.ToolFailure.OTHER, failure.toolFailure)
        }
    }

    @Test fun batchRequiresCompleteUniqueIdsAndKeepsRequestOrder() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val inputs = listOf(input, input.copy(amount = 25.0))
            val incomplete = listOf(
                """{"write_log_id":"W","ids":["a","b"],"added_count":1}""",
                """{"write_log_id":"W","results":[{"bill_id":"a"},{}]}""",
                """{"write_log_id":"W","results":[{"bill_id":"a"},{"bill_id":"a"}]}""",
            )
            for ((i, fields) in incomplete.withIndex()) {
                server.nextToolResponse = fields
                assertTrue(runCatching { client.addBills(inputs, 21) }.isFailure)
                assertEquals(i + 1, server.calls.size)
                assertTrue(audits.activeForBill(21).isEmpty())
                assertEquals(0, mirrors.count())
            }
            server.nextToolResponse = """{"write_log_id":"W","ids":["b","a"],"added_count":2}"""
            assertEquals(listOf("b", "a"), client.addBills(inputs, 21).remoteIds)
            assertEquals(12.0, mirrors.find("yimu_mcp", "b")!!.money, 0.0)
            assertEquals(25.0, mirrors.find("yimu_mcp", "a")!!.money, 0.0)
        }
    }

    @Test fun displayAndPreviousSnapshotCannotSupplyMissingProof() {
        val info = args("bill_id" to "7", "write_log_id" to "W")
        val proof = YiMuWriteTarget(input.params(), "add_bill")
        assertTrue(runCatching { proof.check(args("success" to true, "before" to info, "remark" to info.toString(),
            "summary" to "已写入", "after_summary" to info)) }.isFailure)
        assertTrue(proof.remoteIds.isEmpty())
    }

    @Test fun transferConflictCannotAuthorizeAnUnrelatedBill() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val adapter = YiMuAdapter { server.config() }
            val bill = BillInfoModel(id = 27, money = 12.0, type = BillType.Transfer, time = now,
                state = BillState.Edited, accountNameFrom = "甲", accountNameTo = "乙")
            server.nextToolResponse = """{"write_log_id":"W","bill_id":"A","after":{"bill_id":"B"}}"""
            assertFalse(adapter.syncBill(bill, LedgerSyncOptions(skipDuplicateCheck = true)) { error("unexpected URI") }.success)
            assertEquals(listOf("add_transfer"), server.calls.map { it.first })
            assertTrue(audits.activeForBill(bill.id).isEmpty())
            assertEquals(0, mirrors.count())
        }
    }
}
