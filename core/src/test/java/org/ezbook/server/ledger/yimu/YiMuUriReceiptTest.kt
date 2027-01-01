/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.LedgerChannel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuUriReceiptTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 12:03:10")!!
    private val local = BillInfoModel(type = BillType.Expend, time = time, money = 18.0,
        accountNameFrom = "示例卡1111", bookName = "日常", remark = "午餐")

    private fun row(id: String, delta: Long = 0, account: String = local.accountNameFrom, remark: String = local.remark) =
        ExternalBillModel(source = "yimu_mcp", remoteId = id, time = time + delta, type = "expense",
            money = local.money, account = account, bookName = local.bookName, remark = remark).withFingerprint()

    private fun page(vararg rows: ExternalBillModel, next: Int? = null) = args(
        "bills" to rows.map { args("id" to it.remoteId, "amount" to it.money, "time" to it.time,
            "type" to it.type, "book" to it.bookName, "account" to it.account, "remark" to it.remark) },
        "truncated" to (next != null), "next_offset" to next,
    ).toString()

    private suspend fun cached(id: String) = requireNotNull(db.externalBillDao().find("yimu_mcp", id))

    @Test fun manualPullPrefersAnExactUriReceiptOnTheNextPageAndReviewsTheCloserBill() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val bill = local.copy(id = db.billInfoDao().insert(local))
            // 授权失败时真实走 URI 降级，调起成功后由下一次拉取认领。
            val adapter = YiMuAdapter { server.config().copy(token = "invalid") }
            val result = adapter.syncBill(bill, LedgerSyncOptions()) { it.scheme == "yimu" }
            assertTrue(result.success)
            assertEquals(LedgerChannel.URI, result.channel)
            db.billInfoDao().updateStatus(bill.id, BillState.Synced)
            val first = row("R1", -1_000, "示例卡2222", "另一笔")
            val exact = row("R2", 25_000)
            assertTrue(YiMuSelfWrites.contains(exact.fingerprint))
            server.respond = { name, params ->
                if (name != "query_bills") null
                else if (params["offset"].asInt == 0) page(first, next = 1) else page(exact)
            }
            val client = YiMuMcpClient(server.config())
            val puller = YiMuBillPuller(client, YiMuReviewPipeline(client) { ReviewSuggestion() }) { time + 60_000 }
            val review = puller.pullAndReview(7)
            assertEquals(2, review.processed)
            assertEquals("R1", review.newBills.single().remoteId)
            assertEquals("duplicate_suspected", cached("R1").reviewState)
            assertEquals(bill.id, cached("R1").duplicateLocalId())
            assertEquals("self_written", cached("R2").origin)
            assertFalse(YiMuSelfWrites.contains(exact.fingerprint))
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            assertEquals(listOf("query_bills", "query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun firstPullMatchesTheNearestBillWhenAccountAndRemarkAreRewritten() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            YiMuSelfWrites.remember(local, null)
            server.nextToolResponse = page(row("R1", -100_000, "现金", "早餐"), row("R2", -10_000, "银行卡", "午餐支出"))
            val puller = YiMuBillPuller(YiMuMcpClient(server.config())) { time + 60_000 }
            assertTrue(puller.pullAndReview().newBills.isEmpty())
            assertEquals("history", cached("R1").origin)
            assertEquals("self_written", cached("R2").origin)
            assertTrue(db.externalBillDao().pending().isEmpty())
        }
    }

    @Test fun incrementalExcludesKnownBillsButALinkAloneIsNotAWrite() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val puller = YiMuBillPuller(YiMuMcpClient(server.config())) { time + 60_000 }
            server.nextToolResponse = page(row("baseline"))
            puller.pullAndReview()
            db.externalBillDao().insert(row("self").copy(origin = "self_written"))
            db.externalBillDao().insert(row("pending").copy(origin = "external_auto", reviewState = "duplicate_suspected"))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(action = "add_bill", localBillId = 41, remoteBillId = "audit"))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(action = "link", localBillId = 42, remoteBillId = "linked"))
            YiMuSelfWrites.remember(local, null)
            server.nextToolResponse = page(row("audit"), row("self"), row("pending"), row("baseline"),
                row("linked", 10_000, remark = "改写"))
            assertTrue(puller.pullAndReview().newBills.isEmpty())
            assertEquals("history", cached("baseline").origin)
            assertEquals("duplicate_suspected", cached("pending").reviewState)
            assertEquals("external_auto", cached("pending").origin)
            for (id in listOf("audit", "self", "linked")) assertEquals(id, "self_written", cached(id).origin)
        }
    }

    @Test fun receiptsCreatedDuringReviewWaitForANewPullOrStandaloneProcess() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val pipeline = YiMuReviewPipeline(client) {
                if (it.remoteId == "first") YiMuSelfWrites.remember(local, null)
                ReviewSuggestion()
            }
            server.nextToolResponse = page(row("first", -5_000), row("second"))
            val result = YiMuBillPuller(client, pipeline) { time + 60_000 }.pullAndReview(7)
            assertEquals(listOf("first", "second"), result.newBills.map { it.remoteId })
            assertNull(pipeline.process(row("later")))
            assertEquals("self_written", cached("later").origin)
            assertEquals("reviewed", pipeline.process(row("another"))?.reviewState)
        }
    }

    @Test fun nearestPairsAreGlobalAndEachReceiptAndRemoteIdAreUsedOnlyOnce() = runBlocking<Unit> {
        val early = row("early", -110_000, remark = "改写")
        val close = row("close", 90_000, remark = "改写")
        val late = row("late", 200_000, remark = "改写")
        for (batch in listOf(listOf(early, close, late), listOf(late, close, early))) {
            YiMuSelfWrites.remember(local, null)
            YiMuSelfWrites.remember(local.copy(time = time + 100_000), null)
            assertEquals(setOf("close", "early"), YiMuSelfWrites.consumeBatch(batch) { true })
        }
        YiMuSelfWrites.remember(local, null)
        YiMuSelfWrites.remember(local, null)
        assertEquals(setOf("same"), YiMuSelfWrites.consumeBatch(listOf(row("same"), row("same"))) { true })
        assertTrue(YiMuSelfWrites.consume(row("other")))
        assertFalse(YiMuSelfWrites.consume(row("last")))
    }

    @Test fun onlyLiveCompatibleReceiptsTriggerEligibilityChecks() = runBlocking<Unit> {
        val bill = row("test")
        assertTrue(YiMuSelfWrites.consumeBatch(listOf(bill)) { error("no receipts") }.isEmpty())
        YiMuSelfWrites.remember(local, null)
        val unrelated = listOf(bill.copy(type = "income"), bill.copy(money = 19.0), row("old", -180_001))
        assertTrue(YiMuSelfWrites.consumeBatch(unrelated) { error("not a candidate") }.isEmpty())
        assertTrue(YiMuSelfWrites.consume(row("boundary", -180_000)))
        YiMuSelfWrites.remember(local, null, now = 1_000)
        assertTrue(YiMuSelfWrites.contains(bill.fingerprint, now = 180_999))
        assertFalse(YiMuSelfWrites.consume(bill, now = 181_000))
    }
}
