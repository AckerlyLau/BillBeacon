/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.tools.parseTime
import org.junit.Assert.*
import org.junit.Test

class YiMuUncertainTest : CoreTestBase() {
    private val at = parseTime("2026-06-02 08:32")!!
    private val transfer = ExternalBillModel(
        source = "yimu_mcp", remoteId = "R1", time = at, type = "transfer", money = 18.0,
        account = "转出卡1234", toAccount = "转入卡5678", bookName = "家庭", syncedAt = at + 1,
    )
    private val expense = transfer.copy(type = "expense", category = "餐饮", subCategory = "早餐",
        toAccount = "", remark = "一木备注", tagsJson = """["原标签"]""")
    private val sms = BillInfoModel(
        type = BillType.Income, flag = BillInfoModel.FLAG_UNCERTAIN or BillInfoModel.FLAG_NOT_BUDGET,
        time = at + 450_000, money = transfer.money, app = "com.android.phone", channel = "短信",
        bookName = transfer.bookName, accountNameFrom = "储蓄卡", rawAccountNameFrom = "尾号5678",
        cateName = "其他", remark = "短信摘要", tags = "手机", state = BillState.Wait2Edit,
    )
    private val outgoing = sms.copy(type = BillType.Expend, rawAccountNameFrom = "卡1234")
    private val config = YiMuMcpConfig(enabled = true, mergeLevel = "off")
    private val mirrors get() = db.externalBillDao()
    private val bills get() = db.billInfoDao()
    private suspend fun save(bill: BillInfoModel) = bill.copy(id = bills.insert(bill))
    private suspend fun mirror() = mirrors.find(transfer.source, transfer.remoteId)!!
    private suspend fun linked() = YiMuMcpAPI.linkedLocalBills(transfer.remoteId).map { it.id }.toSet()

    @Test fun pullConfirmsAllSmsSourcesAgainstIncomingCardWithoutRemoteChanges() = runBlocking<Unit> {
        val parent = save(sms)
        val child = save(sms.copy(groupId = parent.id, time = at + 10_000, state = BillState.Edited))
        FakeYiMuMcpServer().use { server ->
            server.respond = { name, _ -> if (name == "query_bills") transfer.queryResponse() else null }
            val client = YiMuMcpClient(server.config())
            val pipeline = YiMuReviewPipeline(client, "auto_apply", "off") { error("转账无需分类") }
            val puller = YiMuBillPuller(client, pipeline) { at + 500_000 }
            assertEquals(0, puller.pullAndReview(1).pending)
            assertEquals(setOf(parent.id), linked())
            for (id in listOf(parent.id, child.id)) {
                val confirmed = bills.queryId(id)!!
                assertEquals(BillState.Synced, confirmed.state)
                assertEquals(BillType.Transfer, confirmed.type)
                assertEquals(BillInfoModel.FLAG_NOT_BUDGET, confirmed.flag)
                assertEquals(transfer.account, confirmed.accountNameFrom)
                assertEquals(transfer.toAccount, confirmed.accountNameTo)
                assertEquals(sms.rawAccountNameFrom, confirmed.rawAccountNameTo)
                assertEquals("", confirmed.rawAccountNameFrom)
            }
            assertEquals(0, puller.pullAndReview(1).pending)
            assertEquals(1, db.mcpWriteAuditDao().activeForRemote(transfer.remoteId).size)
            assertEquals(listOf("query_bills", "query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun classifiedRemoteWinsWithoutSendingLocalFallbackTagsOrRemark() = runBlocking<Unit> {
        val parent = save(outgoing.copy(type = BillType.Transfer, rawAccountNameTo = "卡5678"))
        FakeYiMuMcpServer().use { server ->
            val pipeline = YiMuReviewPipeline(YiMuMcpClient(server.config()), "auto_apply", "aggressive") {
                error("一木已有分类")
            }
            pipeline.process(expense)
            val confirmed = bills.queryId(parent.id)!!
            assertEquals(BillState.Synced, confirmed.state)
            assertEquals(BillType.Expend, confirmed.type)
            assertEquals(expense.path(), confirmed.cateName)
            assertTrue(confirmed.rawAccountNameTo.isEmpty())
            val row = mirror()
            assertEquals(ReviewState.REVIEWED, row.reviewStatus)
            assertEquals(expense.remark, row.remark)
            assertEquals(expense.tagsJson, row.tagsJson)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun unclassifiedRemoteRetainsItsOwnSingleReviewAndNotifiesOnce() = runBlocking<Unit> {
        val parent = save(outgoing)
        val remote = expense.copy(category = "其他", subCategory = "")
        var notices = 0
        var analyses = 0
        YiMuReviewPipeline.onPending = { notices++ }
        try {
            val pipeline = YiMuReviewPipeline(YiMuMcpClient(config), mergeLevel = "off") {
                analyses++
                assertEquals(expense.remark, it.remark)
                ReviewSuggestion("餐饮", fromRule = true)
            }
            pipeline.process(remote)
            assertEquals(setOf(parent.id), linked())
            val row = mirror()
            assertEquals(ReviewState.PENDING, row.reviewStatus)
            assertEquals("餐饮", row.reviewPayload().fields.category)
            assertTrue(row.reviewPayload().tags.isEmpty())
            assertNull(pipeline.process(remote, incremental = true))
            assertEquals(1, analyses)
            assertEquals(1, notices)
        } finally {
            YiMuReviewPipeline.onPending = null
        }
    }

    @Test fun lateTransferFindsNearestEligibleIncomeAndDoesNotLinkAgain() = runBlocking<Unit> {
        val parent = save(outgoing.copy(type = BillType.Transfer, time = at, rawAccountNameTo = "卡5678"))
        val income = expense.copy(type = "income", category = "薪资", subCategory = "", account = "卡5678")
        val current = config.copy(endpointChangedAt = at)
        mirrors.insert(income.copy(remoteId = "old", syncedAt = at))
        mirrors.insert(income.copy(remoteId = "wrong-card", account = "卡1234"))
        mirrors.insert(income.copy(remoteId = "wrong-book", bookName = "出行"))
        mirrors.insert(income.copy(remoteId = "wrong-currency", currency = "USD"))
        mirrors.insert(income.copy(remoteId = "far", time = at - 50_000))
        mirrors.insert(income.copy(time = at + 9_000))
        assertTrue(YiMuMcpAPI.reconcileUncertain(current, parent.id))
        assertEquals(setOf(parent.id), linked())
        val saved = bills.queryId(parent.id)!!
        assertEquals(BillState.Synced, saved.state)
        assertEquals(BillType.Income, saved.type)
        assertEquals("卡5678", saved.rawAccountNameFrom)
        assertEquals("薪资", saved.cateName)
        assertFalse(saved.isUncertain())
        assertFalse(YiMuMcpAPI.reconcileUncertain(current, parent.id))
        assertEquals(1, db.mcpWriteAuditDao().activeForBill(parent.id).size)
    }

    @Test fun singleTransferCardGuardsBothPullAndLateMirrorMatchAndRetainsOriginalTail() = runBlocking<Unit> {
        val incoming = expense.copy(type = "income", category = "薪资", subCategory = "", account = "卡5678")
        val first = save(sms.copy(type = BillType.Transfer))
        FakeYiMuMcpServer().use { server ->
            val pipeline = YiMuReviewPipeline(YiMuMcpClient(server.config()), mergeLevel = "off")
            pipeline.process(incoming.copy(remoteId = "other-income", account = "卡9999"))
            assertEquals(first, bills.queryId(first.id))
            pipeline.process(incoming)
            assertTrue(server.calls.isEmpty())
        }
        assertEquals(setOf(first.id), linked())
        val received = bills.queryId(first.id)!!
        assertEquals(BillType.Income, received.type)
        assertFalse(received.isUncertain())
        assertEquals("尾号5678", received.rawAccountNameFrom)

        val debit = expense.copy(remoteId = "debit", money = 35.0)
        mirrors.insert(debit.copy(remoteId = "other-debit", account = "卡9999"))
        val late = save(sms.copy(type = BillType.Transfer, money = debit.money, accountNameFrom = "",
            rawAccountNameFrom = "", accountNameTo = "消费卡", rawAccountNameTo = "尾号1234"))
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, late.id))
        assertEquals(late, bills.queryId(late.id))
        mirrors.insert(debit)
        assertTrue(YiMuMcpAPI.reconcileUncertain(config, late.id))
        val spent = bills.queryId(late.id)!!
        assertEquals(BillType.Expend, spent.type)
        assertFalse(spent.isUncertain())
        assertEquals("尾号1234", spent.rawAccountNameFrom)
        assertEquals("", spent.rawAccountNameTo)
        assertEquals(debit.remoteId, db.mcpWriteAuditDao().activeForBill(late.id).single().remoteBillId)
    }

    @Test fun transferAlignmentNeverBorrowsTheMissingHalfOfAnAccountFromTheOtherSide() {
        val split = outgoing.copy(type = BillType.Transfer, accountNameFrom = "", accountNameTo = "入账卡5678")
        val income = split.alignTo(expense.copy(type = "income"))
        val debit = split.alignTo(expense)
        assertEquals("入账卡5678", income.accountNameFrom)
        assertEquals("", income.rawAccountNameFrom)
        assertEquals("", debit.accountNameFrom)
        assertEquals("卡1234", debit.rawAccountNameFrom)
    }

    @Test fun reviewedMirrorWithExistingLinkAcceptsAnotherSourceButNotSameChannelTwice() = runBlocking<Unit> {
        val previous = save(outgoing.copy(app = "test.notice", channel = "通知", time = at, flag = 0,
            state = BillState.Synced, cateName = expense.path()))
        mirrors.insert(expense.copy(reviewState = "reviewed"))
        linkBill(previous.id, expense.remoteId, "link")
        val late = save(outgoing)
        assertTrue(YiMuMcpAPI.reconcileUncertain(config, late.id))
        val extra = save(outgoing.copy(time = outgoing.time + 1_000))
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, extra.id))
        assertEquals(setOf(previous.id, late.id), linked())
        assertEquals(previous, bills.queryId(previous.id))
        assertEquals(extra, bills.queryId(extra.id))
    }

    @Test fun manualPullPrefersExactTimeExpenseOverEarlierTransfer() = runBlocking<Unit> {
        competingTransactions(incremental = false)
    }

    @Test fun incrementalPullPrefersExactTimeExpenseOverEarlierTransfer() = runBlocking<Unit> {
        competingTransactions(incremental = true)
    }

    private suspend fun competingTransactions(incremental: Boolean) {
        val parent = save(outgoing)
        if (incremental) db.ledgerSyncStateDao().billsSynced(at)
        val purchase = expense.copy(remoteId = "R2", time = outgoing.time)
        val page = JsonParser.parseString(transfer.queryResponse()).asJsonObject
        page.getAsJsonArray("bills").addAll(JsonParser.parseString(purchase.queryResponse()).asJsonObject.getAsJsonArray("bills"))
        FakeYiMuMcpServer().use { server ->
            server.respond = { name, _ -> if (name == "query_bills") page.toString() else null }
            val client = YiMuMcpClient(server.config())
            val pipeline = YiMuReviewPipeline(client, "auto_apply", "off") { ReviewSuggestion() }
            val puller = YiMuBillPuller(client, pipeline) { at + 500_000 }
            assertEquals(0, puller.pullAndReview(if (incremental) null else 1).pending)
            assertTrue(linked().isEmpty())
            assertEquals(listOf(parent.id), YiMuMcpAPI.linkedLocalBills(purchase.remoteId).map { it.id })
            val saved = bills.queryId(parent.id)!!
            assertEquals(BillState.Synced, saved.state)
            assertFalse(saved.isUncertain())
            assertEquals(BillType.Expend, saved.type)
            assertEquals(purchase.path(), saved.cateName)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun firstPullCanConfirmDraftButDoesNotReviewOldBills() = runBlocking<Unit> {
        val parent = save(outgoing)
        // 旧镜像更接近，但本次完整查询已没有该单，不能从缓存认领。
        mirrors.insert(expense.copy(remoteId = "removed", time = outgoing.time))
        FakeYiMuMcpServer().use { server ->
            server.respond = { name, _ -> if (name == "query_bills") expense.queryResponse() else null }
            val client = YiMuMcpClient(server.config())
            val pipeline = YiMuReviewPipeline(client) { error("首次拉取只建基线") }
            val result = YiMuBillPuller(client, pipeline) { at + 500_000 }.pullAndReview()
            assertTrue(result.newBills.isEmpty())
            assertEquals(setOf(parent.id), linked())
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun conflictingGroupOrEditedParentOrRefundRemainUntouchedInBothOrders() = runBlocking<Unit> {
        val parent = save(outgoing)
        val child = save(outgoing.copy(groupId = parent.id, rawAccountNameFrom = "卡9999"))
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(config), mergeLevel = "aggressive") { ReviewSuggestion() }
        pipeline.process(expense)
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        assertEquals(parent, bills.queryId(parent.id))
        assertEquals(child, bills.queryId(child.id))
        assertEquals(ReviewState.REVIEWED, mirror().reviewStatus)
        bills.update(child.copy(rawAccountNameFrom = outgoing.rawAccountNameFrom, flag = 0))
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        bills.update(child.copy(rawAccountNameFrom = outgoing.rawAccountNameFrom))
        val edited = parent.copy(state = BillState.Edited, auto = false, cateName = "手改")
        bills.update(edited)
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        assertEquals(edited, bills.queryId(parent.id))
        bills.update(parent)
        mirrors.update(mirror().copy(refundedAmount = 5.0))
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        mirrors.update(mirror().copy(refundedAmount = 0.0))
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = expense.remoteId, status = "confirmed"))
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        assertEquals(parent, bills.queryId(parent.id))
        assertTrue(linked().isEmpty())
    }

    @Test fun seenPendingMirrorAcceptsLateSourceWithoutReplacingItsReview() = runBlocking<Unit> {
        val remote = expense.copy(category = "其他", subCategory = "")
        var notices = 0
        YiMuReviewPipeline.onPending = { notices++ }
        try {
            val client = YiMuMcpClient(config)
            YiMuReviewPipeline(client) { ReviewSuggestion("餐饮", "早餐") }.process(remote)
            val original = mirror().reviewPayload()
            val parent = save(outgoing)
            val nextPull = YiMuReviewPipeline(client) { error("已复核，不得再分析") }
            assertNull(nextPull.process(remote, incremental = true))
            assertEquals(setOf(parent.id), linked())
            val after = mirror()
            assertEquals(ReviewState.PENDING, after.reviewStatus)
            assertEquals(original.fields, after.reviewPayload().fields)
            assertEquals(original.baseline, after.reviewPayload().baseline)
            assertEquals(original.appDataId, after.reviewSourceId())
            assertEquals(1, notices)
        } finally {
            YiMuReviewPipeline.onPending = null
        }
    }

    @Test fun repaymentSelectsNearestEligibleDebitAndPreservesOwnWrite() = runBlocking<Unit> {
        val remote = transfer.copy(type = "repayment")
        val income = save(sms.copy(time = at))
        val wrongCard = save(outgoing.copy(time = at + 100, rawAccountNameFrom = "卡5678"))
        val expired = save(outgoing.copy(time = at + 601_000))
        val far = save(outgoing)
        val nearest = save(outgoing.copy(time = at + 2_000))
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(config)) { error("还款无需分类") }
        assertNull(pipeline.process(remote, uriMatches = setOf(remote.remoteId)))
        assertEquals(ExternalBillOrigin.SELF_WRITTEN, mirror().billOrigin)
        assertEquals(setOf(nearest.id), linked())
        assertEquals(BillType.ExpendRepayment, bills.queryId(nearest.id)!!.type)
        for (unmatched in listOf(income, wrongCard, expired, far)) {
            assertEquals(unmatched, bills.queryId(unmatched.id))
            assertFalse(YiMuMcpAPI.reconcileUncertain(config, unmatched.id))
        }
    }

    @Test fun disabledOrChangedEndpointAndOldSourceLinkNeverConfirm() = runBlocking<Unit> {
        val parent = save(outgoing)
        mirrors.insert(expense)
        assertFalse(YiMuMcpAPI.reconcileUncertain(config.copy(enabled = false), parent.id))
        val original = YiMuEndpoint.lastChange
        try {
            YiMuEndpoint.lastChange = { at }
            assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        } finally {
            YiMuEndpoint.lastChange = original
        }
        linkBill(parent.id, "another", "link")
        assertFalse(YiMuMcpAPI.reconcileUncertain(config, parent.id))
        assertEquals(parent, bills.queryId(parent.id))
        assertTrue(linked().isEmpty())
    }

    @Test fun manualEditDuringIndependentAnalysisKeepsLocalDraftUntouched() = runBlocking<Unit> {
        val parent = save(outgoing)
        val edited = parent.copy(state = BillState.Edited, auto = false, cateName = "已修改")
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(config)) {
            bills.update(edited)
            ReviewSuggestion("餐饮")
        }
        pipeline.process(expense.copy(category = "其他", subCategory = ""))
        assertTrue(linked().isEmpty())
        assertEquals(edited, bills.queryId(parent.id))
        assertEquals(ReviewState.PENDING, mirror().reviewStatus)
    }
}
