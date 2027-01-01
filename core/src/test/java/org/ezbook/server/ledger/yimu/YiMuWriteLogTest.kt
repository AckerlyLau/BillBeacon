/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuWriteLogTest : CoreTestBase() {
    private val input = BillInput("expense", 12.0, parseTime("2026-04-03 08:00")!!, "餐饮")

    @Test fun receiptsBelongToTheWriteAndAreNeverCopiedToLocalLinks() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val first = client.addBill(input, 91)
            val batch = client.addBills(listOf(input, input.copy(amount = 15.0)))
            val transfer = client.addTransfer("甲", "乙", 11.0, 0.0, input.time, "")
            val update = client.updateBill(first.remoteId, BillPatch(category = "食品"))
            val tagged = client.setBillTags(listOf(first.remoteId), add = listOf("日常"))
            val deleted = client.deleteBill(first.remoteId)
            assertEquals(listOf("L1", "L2", "L3", "L4", "L5", "L6"),
                listOf(first, batch, transfer, update, tagged, deleted).map { it.writeLogId })
            assertEquals(listOf("B1", "B2"), batch.remoteIds)
            assertNull(db.externalBillDao().find("yimu_mcp", first.remoteId))
            server.nextToolResponse = """{"success":true,"data":{"bill_id":71,"writeLogId":802}}"""
            val numeric = client.addBill(input, 92)
            assertEquals(WriteResult(listOf("71"), "802"), numeric)
            val link = db.mcpWriteAuditDao().activeForBill(92).single()
            assertEquals("71", link.remoteBillId)
            assertTrue(link.writeLogId.isEmpty() && link.summary.isEmpty())
            server.nextToolResponse = """{"bill_id":"72"}"""
            assertEquals("", client.addBill(input).writeLogId)
        }
    }

    @Test fun fullTagPatchAndSingleTagChangesRespectProvidedMirrors() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.nextToolResponse = """{"bill_id":71}"""
            val id = client.addBill(input).remoteId
            val dao = db.externalBillDao()
            val before = dao.find("yimu_mcp", id)!!
            val withTags = before.copy(tagsJson = """["甲","乙"]""")
            val patch = BillPatch(tags = listOf("甲", " 乙 ", "乙"), createTags = true)
            server.nextToolResponse = """{"write_log_id":102,"after":{"bill_id":71,"tags":["乙","甲"]}}"""
            assertEquals("102", client.updateBill(id, patch, 0, withTags).writeLogId)
            assertEquals(args("id" to 71, "tags" to listOf("甲", "乙"), "create_tags" to true), server.last("update_bill"))
            assertEquals(listOf("甲", "乙"), dao.find("yimu_mcp", id)!!.tagNames())

            val withOne = before.copy(tagsJson = """["甲"]""")
            client.setBillTags(listOf(id), emptyList(), listOf("乙"), false, 0, withOne)
            assertEquals(listOf("甲"), dao.find("yimu_mcp", id)!!.tagNames())
            server.nextToolResponse = """{"after":{"bill_id":71,"tags":["甲"]}}"""
            val clear = BillPatch(tags = emptyList(), createTags = false)
            val refused = runCatching { client.updateBill(id, clear, 0, before) }.exceptionOrNull() as McpException
            assertEquals(McpException.ToolFailure.TARGET_MISMATCH, refused.toolFailure)
            assertEquals(listOf("甲"), dao.find("yimu_mcp", id)!!.tagNames())
            client.updateBill(id, clear, 0, before)
            assertEquals(args("id" to 71, "tags" to emptyList<String>(), "create_tags" to false), server.last("update_bill"))
            assertTrue(dao.find("yimu_mcp", id)!!.tagNames().isEmpty())
        }
    }

    @Test fun readLogSupportsAliasesAndOnlyReturnsNamedSummaryFields() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.respond = { _, _ -> """{"write_logs":[
                {"id":45,"tool":"update_bill","summary":"修改分类","created_at":"2026-04-03 08:00","before":{"note":"hidden"}},
                {"write_log_id":"W_9","action":"add_bill","description":"新增","status":"undone","other":"hidden"}
            ]}""" }
            val logs = client.listWriteLog()
            assertEquals(args("limit" to 20), server.last("list_write_log"))
            assertEquals(WriteLog("45", "修改分类", "update_bill", input.time, false), logs.first())
            assertEquals(WriteLog("W_9", "新增", "add_bill", null, true), logs.last())
            assertFalse(logs.toString().contains("hidden"))
            assertEquals(1, client.listWriteLog(1).size)
            assertEquals(2, client.listWriteLog(50).size)
            for (n in listOf(0, 51)) assertTrue(runCatching { client.listWriteLog(n) }.isFailure)
            assertEquals(3, server.calls.size)
            assertTrue(server.calls.all { it.first == "list_write_log" })
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        }
    }

    @Test fun undoValidatesLogIdAndReturnsOnlyExplicitBillIdsWithoutMutatingMirrors() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.nextToolResponse = """{"bill_id":72,"write_log_id":901}"""
            val added = client.addBill(input, 47)
            server.nextToolResponse = """{"undone_write_log_id":"901","bill_id":72}"""
            val undo = client.undoWrite(added.writeLogId)
            assertEquals(WriteResult(listOf("72")), undo)
            assertEquals(args("id" to 901), server.last("undo_write"))
            assertTrue(server.last("undo_write")["id"].asJsonPrimitive.isNumber)
            assertEquals(1, db.externalBillDao().count())
            assertEquals("72", db.mcpWriteAuditDao().activeForBill(47).single().remoteBillId)
            server.nextToolResponse = """{"status":"undone","undoneWriteLogId":"W_9","bill_ids":[73,74]}"""
            assertEquals(listOf("73", "74"), client.undoWrite("W_9").remoteIds)
            assertEquals(args("id" to "W_9"), server.last("undo_write"))
            server.nextToolResponse = """{"undone":true,"id":902,"after":{"id":902}}"""
            assertTrue(client.undoWrite("902").remoteIds.isEmpty())
        }
    }

    @Test fun incorrectOrUnconfirmedUndoCannotReportSuccessOrResend() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.nextToolResponse = """{"success":true,"undone_write_log_id":903,"bill_id":901}"""
            val error = runCatching { client.undoWrite("901") }.exceptionOrNull() as McpException
            assertEquals(McpException.ToolFailure.TARGET_MISMATCH, error.toolFailure)
            for (response in listOf("""{"bill_id":901}""", """{"success":false}""", """{"status":"pending"}""")) {
                server.nextToolResponse = response
                assertTrue(runCatching { client.undoWrite("901") }.exceptionOrNull() is McpException)
            }
            for (id in listOf("", FakeYiMuMcpServer.SECRET)) {
                assertTrue(runCatching { client.undoWrite(id) }.isFailure)
            }
            assertEquals(List(4) { "undo_write" }, server.calls.map { it.first })
            assertEquals(0, db.externalBillDao().count())
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
        }
    }
}
