/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuFusionTest : CoreTestBase() {
    private val at = parseTime("2026-06-02 08:32")!!
    private val original = ExternalBillModel(source = "yimu_mcp", remoteId = "R77", time = at,
        money = 13.5, type = "expense", account = "微信支付", bookName = "家庭", category = "其他",
        tagsJson = """["远端标签"]""", isExcluded = true, isReimburse = true)
    private val sms = BillInfoModel(app = "com.android.phone", channel = "银行", time = at + 400_000,
        accountNameFrom = "招商银行(1234)", type = BillType.Expend, money = original.money,
        bookName = "家庭", state = BillState.Edited, auto = true, syncError = "待重试")
    private val notice = sms.copy(app = "com.tencent.mm", channel = "微信通知", time = at + 1_000,
        accountNameFrom = "微信支付", shopName = "巷口豆浆", shopItem = "豆浆")
    private val dao get() = db.externalBillDao()
    private val notices = mutableListOf<ExternalBillModel>()
    private suspend fun store(row: BillInfoModel) = BillAPI.get(BillAPI.put(row.copy()))!!
    private suspend fun mirror() = dao.find(original.source, original.remoteId)!!
    private fun FakeYiMuMcpServer.auto() = config().copy(reviewMode = "auto_apply")
    private suspend fun FakeYiMuMcpServer.send(bill: BillInfoModel) =
        YiMuAdapter { auto() }.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }

    private fun scenario(block: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking<Unit> {
        db.seedExpenseBook("家庭", "餐饮 - 早餐", "交通", "其他")
        db.settingDao().set(Setting.AUTO_GROUP, "false")
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """if(shopName === '巷口豆浆' && shopItem === '豆浆') return {category:'餐饮 - 早餐'};"""
        })
        YiMuReviewPipeline.onPending = { notices += it }
        try {
            FakeYiMuMcpServer().use { server ->
                server.respond = { tool, _ -> if (tool == "query_bills") original.queryResponse() else null }
                server.block()
            }
        } finally {
            YiMuReviewPipeline.onPending = null
        }
    }

    private suspend fun FakeYiMuMcpServer.verifyBoth(first: BillInfoModel, second: BillInfoModel) {
        val row = mirror()
        assertEquals("餐饮", row.category)
        assertEquals("早餐", row.subCategory)
        assertEquals(sms.accountNameFrom, row.account)
        assertTrue(row.remark.contains(notice.shopName))
        assertTrue(row.isExcluded && row.isReimburse)
        assertEquals(original.tagsJson, row.tagsJson)
        val linked = YiMuMcpAPI.linkedLocalBills(row.remoteId)
        assertEquals(setOf(first.id, second.id), linked.map { it.id }.toSet())
        assertTrue(linked.all { it.state == BillState.Synced && it.syncError.isEmpty() })
        assertTrue(notices.isEmpty())
        assertTrue(calls.all { it.first in listOf("update_bill", "query_bills") })
        assertTrue(calls.filter { it.first == "update_bill" }.all { it.second.str("id") == row.remoteId })
    }

    @Test fun twoDifferentPurchasesOnOneCardInsideTheSmsWindowAreBothRecorded() = scenario {
        db.settingDao().set(Setting.AUTO_GROUP, "true")
        val adapter = YiMuAdapter { config() }
        suspend fun submit(row: BillInfoModel): String {
            val outcome = adapter.syncBill(row, LedgerSyncOptions(isCurrent = { BillAPI.get(row.id) == row })) {
                error("unexpected URI")
            }
            assertTrue(outcome.success)
            assertTrue(BillAPI.confirmSync(row))
            return requireNotNull(outcome.remoteId)
        }
        val purchase = sms.copy(time = at, money = 12.0, cateName = "餐饮", syncError = "")
        respond = { name, _ -> if (name == "query_bills") """{"bills":[]}""" else null }
        val first = store(purchase.copy(shopName = "向阳早餐店", remark = "向阳早餐店"))
        val firstId = submit(first)
        val existing = original.copy(remoteId = firstId, account = sms.accountNameFrom, money = first.money,
            category = first.cateName, remark = first.remark)
        respond = { name, _ -> if (name == "query_bills") existing.queryResponse() else null }
        val second = store(purchase.copy(time = at + 420_000, shopName = "街角咖啡店", remark = "街角咖啡店"))
        val secondId = submit(second)
        assertNotEquals(firstId, secondId)
        assertEquals(listOf(first.id), YiMuMcpAPI.linkedLocalBills(firstId).map { it.id })
        assertEquals(listOf(second.id), YiMuMcpAPI.linkedLocalBills(secondId).map { it.id })
        assertEquals(listOf("query_bills", "add_bill", "query_bills", "add_bill"), calls.map { it.first })
        assertTrue(notices.isEmpty())
    }

    @Test fun sentinelSkipsAnotherMerchantButRecognizesAReplayOfTheOriginalSms() = scenario {
        val purchase = sms.copy(time = at, channel = "", cateName = "餐饮")
        val first = store(purchase.copy(shopName = "早餐店"))
        val remote = original.copy(account = purchase.accountNameFrom, category = purchase.cateName, remark = first.shopName)
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(auto()), "auto_apply")
        pipeline.process(remote)
        val other = store(purchase.copy(shopName = "咖啡店"))
        assertNull(pipeline.process(remote))
        assertEquals(other, BillAPI.get(other.id))
        val repeated = store(purchase.copy(shopName = first.shopName))
        pipeline.process(remote)
        assertEquals(setOf(first.id, repeated.id), YiMuMcpAPI.linkedLocalBills(remote.remoteId).map { it.id }.toSet())
        assertEquals(other, BillAPI.get(other.id))
        assertTrue(calls.isEmpty() && notices.isEmpty())
    }

    @Test fun delayedSmsThenIndependentWechatUsesRealCategoryRuleOnLinkedContext() = scenario {
        val first = store(sms)
        assertTrue(send(first).success)
        val second = store(notice)
        val updated = mirror()
        assertEquals(sms.accountNameFrom, updated.account)
        assertEquals("", updated.remark)
        respond = { name, _ -> if (name == "query_bills") updated.queryResponse() else null }
        assertTrue(send(second).success)
        verifyBoth(first, second)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills", "query_bills", "update_bill"), calls.map { it.first })
    }

    @Test fun unchangedMonthRefreshDuringAnalysisDoesNotAbortTheLaterWrite() = scenario {
        val client = YiMuMcpClient(config())
        val source = store(notice)
        val key = dao.insert(original.copy(syncedAt = 42))
        val before = dao.byId(key)!!
        val result = reconcilePair(client, before, source, "sentinel", "standard", true,
            analyze = {
                val month = YiMuLedgerReader(client).listGrouped(year = 2026, month = 6)
                assertTrue(month.fromRemote)
                assertEquals(before, dao.byId(key))
                ReviewSuggestion("餐饮", "早餐", fromRule = true)
            }, mode = "auto_apply")
        assertFalse(result.failed)
        assertEquals("餐饮 - 早餐", mirror().path())
        assertEquals(BillState.Synced, BillAPI.get(source.id)!!.state)
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(original.remoteId, last("query_bills")["ids"].asJsonArray.single().asString)
    }

    @Test fun editsToTargetFieldsAndFinancialChangesAreQueuedWithLatestRemoteValues() = scenario {
        val client = YiMuMcpClient(config())
        val edits = listOf(
            original.copy(account = "手工选择的账户"),
            original.copy(money = 17.0),
            original.copy(currency = "USD"),
            original.copy(refundedAmount = 2.0),
            original.copy(type = "income"),
        )
        for ((index, changed) in edits.withIndex()) {
            val before = original.copy(remoteId = "change$index")
            val local = store(sms)
            val current = changed.copy(remoteId = before.remoteId)
            serveBills(current)
            val result = reconcilePair(client, before, local, "sentinel", "standard", true)
            assertFalse(result.failed)
            val queued = dao.byId(result.row.id)!!
            assertEquals("duplicate_suspected", queued.reviewState)
            assertEquals(local.id, queued.duplicateLocalId())
            assertEquals(current.asInput(), queued.asInput())
            assertEquals(current.refundedAmount, queued.refundedAmount, 0.0)
            assertEquals(BillState.Edited, BillAPI.get(local.id)!!.state)
            assertTrue(YiMuMcpAPI.linkedLocalBills(before.remoteId).isEmpty())
        }
        assertEquals(List(edits.size) { "query_bills" }, calls.map { it.first })
        assertEquals(edits.size, notices.size)
    }

    @Test fun changesDuringAnalysisDoNotOverwriteManualCategoryOrRemark() = scenario {
        val source = store(notice)
        val current = original.copy(category = "交通", remark = "本人填写")
        val result = reconcilePair(YiMuMcpClient(config()), original, source, "sentinel", "standard", true,
            analyze = {
                serveBills(current)
                ReviewSuggestion("餐饮", "早餐", fromRule = true)
            }, mode = "auto_apply")
        assertFalse(result.failed)
        assertEquals("duplicate_suspected", mirror().reviewState)
        assertEquals("交通", mirror().category)
        assertEquals("本人填写", mirror().remark)
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun enrichAppliesOnlyMissingFieldsToTheLatestBillWithoutRestoringDeletedTags() = scenario {
        val source = store(sms.copy(tags = "本地标签"))
        val current = original.copy(category = "交通", remark = "本人填写", location = "新地点",
            tagsJson = """["新标签"]""", isExcluded = false)
        serveBills(current)
        val result = reconcilePair(YiMuMcpClient(config()), original, source, "sentinel", "standard", true)
        assertFalse(result.failed)
        assertEquals(listOf("query_bills", "update_bill", "set_bill_tags"), calls.map { it.first })
        assertEquals(setOf("id", "account"), last("update_bill").keySet())
        assertEquals(current.copy(account = sms.accountNameFrom, tagsJson = """["新标签","本地标签"]""").asInput(),
            mirror().asInput())
        assertEquals(BillState.Synced, BillAPI.get(source.id)!!.state)
    }

    @Test fun matchingRemoteEditNeedsNoSecondWriteAndUnchangedPlanNeedsNoRead() = scenario {
        val source = store(sms)
        val current = original.copy(account = sms.accountNameFrom)
        serveBills(current)
        val client = YiMuMcpClient(config())
        assertFalse(reconcilePair(client, original, source, "sentinel", "standard", true).failed)
        val synced = BillAPI.get(source.id)!!
        assertEquals(BillState.Synced, synced.state)
        assertEquals(sms.accountNameFrom, mirror().account)
        assertFalse(reconcilePair(client, mirror(), synced, "sentinel", "standard", true).failed)
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun missingBillAfterAnalysisFailsWithoutWritingOrLinking() = scenario {
        val source = store(sms)
        nextToolResponse = """{"matched_count":0,"bills":[]}"""
        val result = reconcilePair(YiMuMcpClient(config()), original, source, "sentinel", "standard", true)
        assertTrue(result.failed)
        assertEquals("duplicate_suspected", mirror().reviewState)
        assertEquals(BillState.Edited, BillAPI.get(source.id)!!.state)
        assertTrue(YiMuMcpAPI.linkedLocalBills(original.remoteId).isEmpty())
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun sentinelFirstWechatThenLateSmsOnlySuppliesMissingAccount() = scenario {
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(auto()), "auto_apply")
        assertEquals("reviewed", pipeline.process(original)?.reviewState)
        val first = store(notice)
        pipeline.process(original)
        assertEquals("早餐", mirror().subCategory)
        val second = store(sms)
        val afterWechat = mirror()
        serveBills(afterWechat)
        pipeline.process(afterWechat)
        verifyBoth(first, second)
        assertEquals(setOf("id", "account"), last("update_bill").keySet())
        assertNull(pipeline.process(mirror()))
        assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), calls.map { it.first })
    }

    @Test fun lateWechatChildImprovesAutoLinkedParentWithoutResubmitting() = scenario {
        val first = store(sms)
        assertTrue(send(first).success)
        val child = store(notice.copy(groupId = first.id))
        val current = mirror()
        respond = { name, _ -> if (name == "query_bills") current.queryResponse() else null }
        YiMuMcpAPI.reviewMerged(auto(), first.id)
        assertEquals("早餐", mirror().subCategory)
        assertEquals(BillState.Synced, BillAPI.get(child.id)?.state)
        assertEquals(listOf(first.id), YiMuMcpAPI.linkedLocalBills(current.remoteId).map { it.id })
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertTrue(notices.isEmpty())
    }

    @Test fun appliedAndIgnoredDecisionsSurviveNewSourcesWithoutBeingReopened() = scenario {
        for ((i, state) in listOf("applied", "ignored").withIndex()) {
            val remote = original.copy(remoteId = "R$i", category = "出行", remark = "保留", money = 15.0 + i)
            dao.insert(remote.copy(reviewState = state, origin = "external_auto"))
            val bill = store(notice.copy(money = remote.money))
            respond = { name, _ -> if (name == "query_bills") remote.queryResponse() else null }
            assertTrue(send(bill).success)
            val saved = dao.find(remote.source, remote.remoteId)!!
            assertEquals(state, saved.reviewState)
            assertEquals("出行", saved.category)
            assertEquals(BillState.Synced, BillAPI.get(bill.id)?.state)
            YiMuMcpAPI.reviewMerged(auto(), bill.id)
        }
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertTrue(notices.isEmpty())
    }

    @Test fun coveredFieldsLinkEvenInSuggestModeAndPreserveTheRemoteRemark() = scenario {
        val remote = original.copy(account = "招商银行卡1234", category = "餐饮", remark = "保留")
        val bill = store(sms.copy(cateName = "餐饮"))
        val row = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        assertEquals("保留", row.remark)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)?.state)
        assertTrue(notices.isEmpty() && calls.isEmpty())
    }

    @Test fun concurrentSubmissionsDoNotRewriteTheSameRemote() = scenario {
        val bill = store(notice)
        delayWrite = true
        val results = coroutineScope { List(3) { async { send(bill) } }.awaitAll() }
        assertTrue(results.all { it.success })
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(1, db.mcpWriteAuditDao().activeForBill(bill.id).size)
        assertTrue(notices.isEmpty())
    }

    @Test fun conflictingCategoryIsNotOverwritten() = scenario {
        val bill = store(notice)
        val row = YiMuReviewPipeline(YiMuMcpClient(auto()), "auto_apply", mergeLevel = "off")
            .process(original.copy(category = "交通"))!!
        assertEquals("duplicate_suspected", row.reviewState)
        assertEquals("交通", row.category)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(calls.isEmpty())
        assertEquals(row.id, notices.single().id)
    }

    @Test fun failedPatchQueuesOnceAndCannotFallBackToUriOrAdd() = scenario {
        val bill = store(sms)
        respond = { name, _ -> when (name) {
            "query_bills" -> original.queryResponse()
            "update_bill" -> """{"success":false}"""
            else -> null
        } }
        repeat(2) { assertTrue(send(bill).duplicateSuspected) }
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(YiMuMcpAPI.linkedLocalBills(original.remoteId).isEmpty())
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(1, notices.size)
    }

    @Test fun mergedChildResolvesAnAutomaticParentAlreadyInTheReviewQueue() = scenario {
        val parent = store(sms)
        val pending = YiMuReviewPipeline(YiMuMcpClient(auto()), "suggest", mergeLevel = "off").process(original)!!
        assertEquals("duplicate_suspected", pending.reviewState)
        store(notice.copy(groupId = parent.id))
        YiMuMcpAPI.reviewMerged(auto(), parent.id)
        assertEquals("早餐", mirror().subCategory)
        assertEquals(sms.accountNameFrom, mirror().account)
        assertEquals("applied", mirror().reviewState)
        assertEquals(BillState.Synced, BillAPI.get(parent.id)?.state)
        YiMuMcpAPI.reviewMerged(auto(), parent.id)
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(1, notices.size)
    }

    @Test fun manualCorrectionOfTheParentPreventsLaterAutomaticWriteback() = scenario {
        val parent = store(sms.copy(auto = false, cateName = "出行"))
        val pending = YiMuReviewPipeline(YiMuMcpClient(auto()), "suggest", mergeLevel = "off").process(original)!!
        store(notice.copy(groupId = parent.id))
        YiMuMcpAPI.reviewMerged(auto(), parent.id)
        assertEquals(pending, mirror())
        assertEquals(parent, BillAPI.get(parent.id))
        assertTrue(calls.isEmpty())
    }

    @Test fun recheckingAnExistingLinkRefreshesOnlyTheMirror() = scenario {
        val bill = store(notice)
        assertTrue(send(bill).success)
        val current = mirror()
        val pipeline = YiMuReviewPipeline(YiMuMcpClient(auto()), "auto_apply") { error("must not re-evaluate") }
        assertNull(pipeline.process(current.copy(category = "外出", subCategory = "")))
        assertEquals("外出", mirror().category)
        assertTrue(notices.isEmpty())
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
    }

    @Test fun inFlightSentinelCannotUndoAConcurrentPreInsertMerge() = scenario {
        val bill = store(notice)
        val client = YiMuMcpClient(auto())
        val read = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coroutineScope {
            val delayed = async {
                YiMuSyncBatch.run {
                    val row = client.queryAllBills(BillQuery()).single()
                    read.complete(Unit)
                    resume.await()
                    YiMuReviewPipeline(client, "auto_apply").process(row)
                }
            }
            read.await()
            try {
                assertTrue(send(bill).success)
            } finally {
                resume.complete(Unit)
            }
            assertNull(delayed.await())
        }
        assertEquals("早餐", mirror().subCategory)
        assertEquals(listOf("query_bills", "query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertTrue(notices.isEmpty())
    }

    @Test fun partialRefundMatchesOriginalAmountWithoutApplyingAnotherReduction() = scenario {
        val bill = store(sms)
        dao.insert(original.copy(refundedAmount = 3.5))
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = original.remoteId,
            strategy = ADJUST_ORIGIN, status = "applied", matchType = "partial", refundAmount = 3.5))
        val net = original.copy(money = 10.0)
        respond = { name, _ -> if (name == "query_bills") net.queryResponse() else null }
        assertTrue(send(bill).duplicateSuspected)
        assertEquals("duplicate_suspected", mirror().reviewState)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(original.money, mirror().money, 0.0)
        assertEquals(3.5, mirror().refundedAmount, 0.0)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertTrue(YiMuMcpAPI.linkedLocalBills(original.remoteId).isEmpty())
    }

    @Test fun maskedCardStillPreventsMatchingWhenTheHostOmitsAssets() = scenario {
        val bill = store(sms)
        val otherCard = original.copy(account = "其他银行(8877)")
        respond = { name, _ -> if (name == "query_bills") otherCard.queryResponse() else null }
        val sent = send(bill.copy(accountNameFrom = ""))
        assertFalse(sent.success)
        assertTrue(sent.duplicateSuspected)
        assertNotEquals(otherCard.remoteId, sent.remoteId)
        assertTrue(YiMuMcpAPI.linkedLocalBills(otherCard.remoteId).isEmpty())
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(bill.id, mirror().duplicateLocalId())
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun ambiguousAccountsAreNotSilentlyReplaced() = scenario {
        val bill = store(notice.copy(accountNameFrom = "家庭储蓄"))
        val row = YiMuReviewPipeline(YiMuMcpClient(auto()), "auto_apply", mergeLevel = "conservative")
            .process(original.copy(account = "个人现金"))!!
        assertEquals("duplicate_suspected", row.reviewState)
        assertEquals("个人现金", row.account)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(calls.isEmpty())
    }
}
