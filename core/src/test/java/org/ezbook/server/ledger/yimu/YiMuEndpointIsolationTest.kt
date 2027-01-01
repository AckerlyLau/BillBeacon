/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.refund.RefundCandidateFinder
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth
import org.ezbook.server.tools.localDate

class YiMuEndpointIsolationTest : CoreTestBase() {
    private val cutoff = System.currentTimeMillis() - 60_000
    private val bill = ExternalBillModel(source = "yimu_mcp", remoteId = "same", type = "expense",
        time = cutoff - 5_000, money = 26.0, category = "交通", syncedAt = cutoff)
    private val dao get() = db.externalBillDao()

    @Test fun cachedBillsAndRefundsRequireANewerMirrorAndNewAssociations() = runBlocking<Unit> {
        val local = db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = bill.time,
            money = bill.money, shopName = "旧商户", state = BillState.Synced))
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = local, remoteBillId = bill.remoteId,
            action = "link", createdAt = cutoff))
        dao.insert(bill)
        val refund = BillInfoModel(type = BillType.IncomeRefund, money = 6.0, time = cutoff,
            extendData = bill.remoteId, id = 155)
        db.refundMatchDao().insert(RefundMatchModel(strategy = ADJUST_ORIGIN, targetRemoteId = bill.remoteId,
            status = "applied", matchType = "partial", refundAmount = 6.0, createdAt = cutoff))
        val finder = RefundCandidateFinder(null, cutoff)
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(endpointChangedAt = cutoff)
            val reader = YiMuLedgerReader(config)
            val period = YearMonth.from(localDate(bill.time))
            server.redirect = true
            assertTrue(reader.recent().groups.isEmpty())
            assertTrue(reader.listGrouped(year = period.year, month = period.monthValue).groups.isEmpty())
            assertTrue(finder.find(refund).isEmpty())
            assertFalse(RefundExecutor(config).execute(refund).success)
            val fresh = bill.copy(syncedAt = cutoff + 1)
            dao.upsert(fresh)
            val view = reader.recent()
            assertTrue(view.degraded)
            assertEquals(26.0, view.groups.single().bills.single().money, 0.0)
            assertTrue(view.groups.single().bills.single().shopName.isBlank())
            val ref = view.remoteLinks.values.single()
            assertEquals(cutoff, ref.endpointChangedAt)
            assertEquals(0L, ref.localBillId)
            assertEquals(26.0, finder.find(refund).single().money, 0.0)
            db.refundMatchDao().insert(RefundMatchModel(localBillId = refund.id, targetRemoteId = bill.remoteId,
                status = "suggested", refundAmount = refund.money, createdAt = cutoff))
            val before = server.server.requestCount
            assertFalse(RefundExecutor(config).execute(refund).success)
            assertEquals(before, server.server.requestCount)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun firstPullAfterSwitchUsesNewBaselineAndDiscardsOldReviewAndRefundState() = runBlocking<Unit> {
        val now = cutoff + 30_000
        val old = bill.copy(origin = "external_auto", reviewState = "pending", refundedAmount = 5.0,
            suggestedPatchJson = """{"category":"旧建议"}""")
        val id = dao.insert(old)
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = old.remoteId, status = "applied",
            matchType = "full", refundAmount = old.money, createdAt = cutoff))
        db.ledgerSyncStateDao().billsSynced(cutoff - 1)
        FakeYiMuMcpServer().use { server ->
            val config = server.config().copy(endpointChangedAt = cutoff)
            val client = YiMuConnection.client(config)
            assertTrue(runCatching { YiMuReviewPipeline(client).applyReviewSuggestion(id) }.exceptionOrNull() is McpException)
            assertNull(YiMuReviewPipeline(client).process(old))
            assertEquals("pending", dao.byId(id)!!.reviewState)
            assertTrue(server.calls.isEmpty())
            server.nextToolResponse = bill.copy(money = 19.0).queryResponse()
            val pull = YiMuBillPuller(client, now = { now }).pullAndReview()
            assertTrue(pull.newBills.isEmpty())
            assertEquals(localDate(now - 7 * 86_400_000L).toString(), server.last("query_bills").str("start_date"))
            val fresh = dao.find(bill.source, bill.remoteId)!!
            assertTrue(fresh.belongsToEndpoint(cutoff))
            assertEquals("history", fresh.origin)
            assertEquals("none", fresh.reviewState)
            assertEquals(19.0, fresh.money, 0.0)
            assertEquals(0.0, fresh.refundedAmount, 0.0)
            assertFalse(fresh.suggestedPatchJson.contains("旧建议"))
            assertEquals(now, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
        }
    }

    @Test fun stalePendingPairCannotBeAutoMergedAndReturningToSameUrlRequiresNewSession() = runBlocking<Unit> {
        val id = db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, auto = true,
            money = bill.money, time = bill.time, state = BillState.Edited))
        dao.insert(bill.copy(reviewState = "duplicate_suspected", suggestedPatchJson = args("localBillId" to id).toString()))
        FakeYiMuMcpServer().use { server ->
            val original = server.config()
            val config = original.copy(endpointChangedAt = cutoff)
            val old = YiMuConnection.client(original)
            assertSame(old, YiMuConnection.client(original))
            val client = YiMuConnection.client(config)
            assertNotSame(old, client)
            assertEquals(cutoff, client.forSync { true }.endpointChangedAt)
            assertEquals(AutoMergeSummary(0, 0), YiMuMcpAPI.autoMergeDuplicates(config))
            YiMuReviewPipeline(client).afterMerge(id)
            assertTrue(server.calls.isEmpty())
            assertEquals(BillState.Edited, db.billInfoDao().queryId(id)!!.state)
            assertEquals(1, dao.pending().size)
            val disabled = runCatching { YiMuConnection.client(config.copy(enabled = false)) }.exceptionOrNull() as McpException
            assertTrue(disabled.safeToFallback)
        }
    }

    @Test fun switchingWhileARequestRunsDoesNotImportTheOldReplyOrDeleteANewMirror() = runBlocking<Unit> {
        val previous = YiMuEndpoint.lastChange
        try {
            FakeYiMuMcpServer().use { server ->
                val old = YiMuConnection.client(server.config())
                server.respond = { _, _ ->
                    YiMuEndpoint.lastChange = { cutoff }
                    bill.queryResponse()
                }
                assertTrue(runCatching { YiMuBillPuller(old).pullAndReview() }.exceptionOrNull() is McpException)
                assertEquals(0, dao.count())
                assertNull(db.ledgerSyncStateDao().get())
                assertTrue(runCatching { old.deleteBill("same") }.exceptionOrNull() is McpException)
                assertEquals(listOf("query_bills"), server.calls.map { it.first })

                val live = bill.copy(syncedAt = cutoff + 100)
                dao.insert(live)
                val current = YiMuConnection.client(server.config().copy(endpointChangedAt = cutoff))
                server.respond = { _, _ ->
                    YiMuEndpoint.lastChange = { cutoff + 1 }
                    """{"success":true,"deleted":{"id":"same"}}"""
                }
                val error = runCatching { current.deleteBill("same") }.exceptionOrNull() as McpException
                assertFalse(error.safeToFallback)
                assertEquals(McpException.Kind.PROTOCOL, error.kind)
                assertEquals(1, dao.count())
                assertEquals(listOf("query_bills", "delete_bill"), server.calls.map { it.first })
            }
        } finally {
            YiMuEndpoint.lastChange = previous
        }
    }
}
