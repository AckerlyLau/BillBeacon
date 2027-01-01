/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.refund

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchMetadata.Income
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.metadata
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.matchesBalance
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RefundVerificationTest : CoreTestBase() {
    private val now = System.currentTimeMillis()
    private val target = ExternalBillModel(source = "yimu_mcp", remoteId = "901", type = "expense",
        time = now - 60_000, syncedAt = now, money = 80.0, bookName = "日常")
    private val draft = BillInfoModel(type = BillType.IncomeRefund, money = 45.0, state = BillState.Edited,
        extendData = target.remoteId, time = now, bookName = target.bookName)
    private val matches get() = db.refundMatchDao()
    private val mirrors get() = db.externalBillDao()

    private suspend fun save(): BillInfoModel {
        val id = YiMuMcpAPI.saveRefundDraft(draft, 0, YiMuMcpAPI.refundFingerprint(target))
        assertTrue(id > 0)
        return draft.copy(id = id)
    }

    private suspend fun legacy(): BillInfoModel {
        mirrors.insert(target)
        val bill = save()
        val row = matches.byLocalBill(bill.id).single()
        matches.update(row.copy(status = "confirmed", strategy = RefundExecutor.B, matchType = "partial",
            errorMessage = "一木本地 MCP 连接失败或超时"))
        return bill
    }

    @Test fun secondDraftWaitsForTheFirstReceiptAndCannotAddAnotherIncome() = runBlocking<Unit> {
        mirrors.insert(target)
        val first = save()
        val second = save()
        FakeYiMuMcpServer().use { server ->
            server.refundOrigin = target
            val sending = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            server.respond = { tool, _ ->
                if (tool == "add_bill") {
                    sending.complete(Unit)
                    release.await(8, TimeUnit.SECONDS)
                    """{"status":"pending","bill_id":"received"}"""
                } else null
            }
            val submitted = async { YiMuMcpAPI.executeRefund(first, server.config()) }
            val next = try {
                withTimeout(5_000) { sending.await() }
                val inflight = matches.byLocalBill(first.id).single()
                assertEquals(Income.VERIFY, inflight.metadata.income)
                assertTrue(inflight.hasSelection)
                async(start = CoroutineStart.UNDISPATCHED) { YiMuMcpAPI.executeRefund(second, server.config()) }
                    .also { assertFalse(it.isCompleted) }
            } finally {
                release.countDown()
            }
            assertFalse(submitted.await().success)
            assertFalse(next.await().success)
            val pending = matches.byLocalBill(first.id).single()
            matches.update(pending.copy(errorMessage = "Check the ledger first"))
            assertTrue(BillAPI.sync().isEmpty())
            assertFalse(BillAPI.removeIfCurrent(first))
            assertFalse(YiMuMcpAPI.executeRefund(first, server.config()).success)
            assertFalse(YiMuMcpAPI.executeRefund(second, server.config().copy(refundStrategy = "strategy_a")).success)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), server.calls.map { it.first })
            assertEquals("suggested", matches.byLocalBill(second.id).single().status)
            assertEquals(0.0, mirrors.find(target.source, target.remoteId)!!.refundedAmount, 0.0)
        }
    }

    @Test fun disconnected136RefundCanBeReleasedOnceAndResumesAtIncomeWithoutRetagging() = runBlocking<Unit> {
        val bill = legacy()
        val held = RefundVerification.pending(0).single()
        assertTrue(held.needsVerification && held.canRelease)
        FakeYiMuMcpServer().use { server ->
            server.refundOrigin = target
            assertFalse(YiMuMcpAPI.executeRefund(bill, server.config()).success)
            assertTrue(BillAPI.sync().isEmpty())
            assertTrue(RefundVerification.resolve(held, RefundDecision.NOT_POSTED))
            assertFalse(RefundVerification.resolve(held, RefundDecision.POSTED))
            assertTrue(server.calls.isEmpty())
            assertEquals(bill, BillAPI.sync().single())
            assertEquals(Income.READY, matches.byLocalBill(bill.id).single().metadata.income)
            assertFalse(matches.hasUnfinishedRefund(target.remoteId))
            repeat(2) { assertTrue(YiMuMcpAPI.executeRefund(bill, server.config()).success) }
            assertEquals(listOf("query_bills", "add_bill"), server.calls.map { it.first })
            val settled = matches.byLocalBill(bill.id).single()
            assertNull(settled.metadata.income)
            assertEquals("applied", settled.status)
            assertTrue(settled.matchesBalance(target.money, bill.money))
        }
    }

    @Test fun verifiedIncomeSettlesTheLocalGroupAndMirroredBalanceExactlyOnce() = runBlocking<Unit> {
        val bill = legacy()
        val child = db.billInfoDao().insert(bill.copy(id = 0, groupId = bill.id, syncError = "未提交"))
        val income = target.copy(remoteId = "income", time = bill.time, money = bill.money, type = "income",
            remark = "原消费退款: 购物 (#901)")
        mirrors.insert(income)
        val pending = RefundVerification.pending(0).single()
        assertTrue(RefundVerification.resolve(pending, RefundDecision.POSTED))
        assertFalse(RefundVerification.resolve(pending, RefundDecision.POSTED))
        assertTrue(BillAPI.sync().isEmpty())
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertEquals(BillState.Synced, BillAPI.get(child)!!.state)
        assertEquals("", BillAPI.get(child)!!.syncError)
        assertEquals("income", db.mcpWriteAuditDao().activeForBill(bill.id).single().remoteBillId)
        val settled = matches.byLocalBill(bill.id).single()
        assertTrue(settled.matchesBalance(target.money, bill.money))
        val origin = mirrors.find(target.source, target.remoteId)!!
        assertEquals(target.money, origin.money, 0.0)
        assertEquals(bill.money, origin.refundedAmount, 0.0)
        assertTrue(RefundVerification.pending(0).isEmpty())
        FakeYiMuMcpServer().use { server ->
            assertFalse(YiMuMcpAPI.executeRefund(bill.copy(id = 500), server.config()).success)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun currentIncomeLinkCannotBeReleasedOrReplacedWithAnExpenseId() = runBlocking<Unit> {
        val bill = legacy()
        val row = matches.byLocalBill(bill.id).single()
        matches.update(row.withIncome(Income.VERIFY))
        val shown = RefundVerification.pending(0).single()
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = bill.id,
            remoteBillId = "receipt", action = "add_bill", createdAt = now))
        assertFalse(RefundVerification.resolve(shown, RefundDecision.NOT_POSTED))
        val linked = RefundVerification.pending(0).single()
        assertFalse(linked.canRelease)
        assertFalse(RefundVerification.resolve(linked, RefundDecision.NOT_POSTED))
        assertTrue(RefundVerification.resolve(linked, RefundDecision.POSTED))
        assertEquals("receipt", db.mcpWriteAuditDao().list().single().remoteBillId)
    }

    @Test fun failedLocalSettlementKeepsTheActualReceiptAndForbidsAnotherSend() = runBlocking<Unit> {
        mirrors.insert(target)
        val bill = save()
        FakeYiMuMcpServer().use { server ->
            server.refundOrigin = target
            db.openHelper.writableDatabase.execSQL(
                """CREATE TRIGGER denyClose BEFORE UPDATE ON refund_match
                WHEN NEW.status='applied' BEGIN SELECT RAISE(ABORT,'test'); END"""
            )
            try {
                assertFalse(YiMuMcpAPI.executeRefund(bill, server.config()).success)
            } finally {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER denyClose")
            }
            val hold = RefundVerification.pending(0).single()
            assertTrue(hold.needsVerification)
            assertNotNull(hold.incomeId)
            assertFalse(hold.canRelease)
            assertEquals(0.0, mirrors.find(target.source, target.remoteId)!!.refundedAmount, 0.0)
            assertTrue(BillAPI.sync().isEmpty())
            assertFalse(YiMuMcpAPI.executeRefund(bill, server.config()).success)
            assertFalse(RefundVerification.resolve(hold, RefundDecision.NOT_POSTED))
            assertTrue(RefundVerification.resolve(hold, RefundDecision.POSTED))
            assertEquals(bill.money, mirrors.find(target.source, target.remoteId)!!.refundedAmount, 0.0)
            assertEquals(listOf("query_bills", "set_bill_tags", "add_bill"), server.calls.map { it.first })
        }
    }

    @Test fun oldConnectionHoldCannotBlockSameRemoteIdOnNewConnection() = runBlocking<Unit> {
        mirrors.insert(target)
        val cutoff = now - 30_000
        matches.insert(RefundMatchModel(localBillId = 501, targetRemoteId = target.remoteId,
            strategy = RefundExecutor.B, status = "confirmed", refundAmount = draft.money, createdAt = cutoff))
        assertTrue(RefundVerification.pending(cutoff).isEmpty())
        FakeYiMuMcpServer().use { server ->
            server.refundOrigin = target
            val config = server.config().copy(endpointChangedAt = cutoff)
            assertTrue(YiMuMcpAPI.executeRefund(draft.copy(id = 502), config).success)
            assertEquals(1, server.calls.count { it.first == "add_bill" })
            assertEquals("confirmed", matches.byLocalBill(501).single().status)
        }
    }

    @Test fun deletedDraftOfAPartialAdjustmentCanBeClosedWithoutInventingAnIncome() = runBlocking<Unit> {
        mirrors.insert(target)
        val bill = save()
        val row = matches.byLocalBill(bill.id).single()
        matches.update(row.copy(status = "confirmed", strategy = RefundExecutor.A, matchType = "partial"))
        db.billInfoDao().deleteId(bill.id)
        val orphan = RefundVerification.pending(0).single()
        assertTrue(orphan.adjustment && orphan.needsVerification)
        assertTrue(RefundVerification.resolve(orphan, RefundDecision.POSTED))
        assertFalse(matches.hasUnfinishedRefund(target.remoteId))
        assertEquals(draft.money, matches.adjustments(target.remoteId).single().refundAmount, 0.0)
        assertTrue(db.mcpWriteAuditDao().byLocalBill(bill.id).isEmpty())
        assertTrue(BillAPI.sync().isEmpty())
    }

    @Test fun orphanAndObsoleteEndpointCannotUnlockOrAlterTheWrongRefund() = runBlocking<Unit> {
        val bill = legacy()
        db.billInfoDao().deleteId(bill.id)
        val orphan = RefundVerification.pending(0).single()
        assertNull(orphan.draft)
        val old = YiMuEndpoint.lastChange
        try {
            YiMuEndpoint.lastChange = { orphan.match.createdAt }
            assertTrue(RefundVerification.pending(orphan.match.createdAt).isEmpty())
            assertFalse(RefundVerification.resolve(orphan, RefundDecision.POSTED))
            assertFalse(RefundVerification.resolve(orphan, RefundDecision.NOT_POSTED))
        } finally {
            YiMuEndpoint.lastChange = old
        }
        assertTrue(RefundVerification.resolve(orphan, RefundDecision.NOT_POSTED))
        assertFalse(matches.hasUnfinishedRefund(target.remoteId))
        assertTrue(BillAPI.sync().isEmpty())
        assertTrue(save().id > 0)
    }

    @Test fun changedBalanceOrStaleMirrorCannotAuthorizeAnotherRefund() = runBlocking<Unit> {
        val bill = legacy()
        val shown = RefundVerification.pending(0).single()
        mirrors.upsert(target.copy(refundedAmount = 50.0))
        assertFalse(RefundVerification.resolve(shown, RefundDecision.POSTED))
        assertFalse(RefundVerification.resolve(RefundVerification.pending(0).single(), RefundDecision.POSTED))
        assertEquals(BillState.Edited, BillAPI.get(bill.id)!!.state)
        mirrors.upsert(target)
        matches.insert(RefundMatchModel(localBillId = 800, targetRemoteId = target.remoteId,
            strategy = RefundExecutor.B, status = "applied", refundAmount = 50.0, createdAt = now))
        assertFalse(RefundVerification.resolve(shown, RefundDecision.POSTED))
        assertTrue(RefundVerification.resolve(shown, RefundDecision.NOT_POSTED))
        FakeYiMuMcpServer().use { server ->
            server.refundOrigin = target
            assertFalse(YiMuMcpAPI.executeRefund(bill, server.config()).success)
            assertTrue(server.calls.isEmpty())
        }
    }
}
