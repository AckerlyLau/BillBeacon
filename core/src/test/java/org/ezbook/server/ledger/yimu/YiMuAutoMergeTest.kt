/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuAutoMergeTest : CoreTestBase() {
    private val at = parseTime("2026-06-02 12:00")!!
    private val remote = ExternalBillModel(
        source = "yimu_mcp", remoteId = "R1", type = "expense", time = at, money = 15.0,
        category = "其他", account = "卡1234", bookName = "日常",
    )
    private val local = BillInfoModel(
        type = BillType.Expend, state = BillState.Edited, auto = true, time = at, money = remote.money,
        cateName = "餐饮", accountNameFrom = remote.account, bookName = remote.bookName,
    )
    private val bills get() = db.billInfoDao()
    private val mirrors get() = db.externalBillDao()
    private val links get() = db.mcpWriteAuditDao()

    private fun scenario(block: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking<Unit> {
        db.seedExpenseBook("日常", "餐饮", "其他")
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            fake.block()
        }
    }

    private suspend fun save(bill: BillInfoModel = local) = bill.copy(id = bills.insert(bill))

    private suspend fun queue(id: String): BillInfoModel {
        val bill = save()
        db.withTransaction { saveDuplicate(remote.copy(remoteId = id), bill, "sentinel") }
        return bill
    }

    private suspend fun FakeYiMuMcpServer.submit(bill: BillInfoModel, cfg: YiMuMcpConfig = config()) =
        YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }

    private suspend fun assertLinked(bill: BillInfoModel, id: String) {
        assertEquals(BillState.Synced, bills.queryId(bill.id)?.state)
        val link = links.activeForBill(bill.id).single()
        assertEquals("link", link.action)
        assertEquals(id, link.remoteBillId)
    }

    @Test fun standardByDefaultUsesCurrentMergeLevelEvenInSuggestMode() = scenario {
        val cfg = config()
        assertEquals("suggest", cfg.reviewMode)
        assertEquals("standard", cfg.mergeLevel)
        assertEquals(YiMuMergeLevel.STANDARD, YiMuMergeLevel.parse("unknown"))
        for (level in YiMuMergeLevel.entries) assertEquals(level, YiMuMergeLevel.parse(level.value))
        val bill = save()
        assertTrue(submit(bill).success)
        assertLinked(bill, remote.remoteId)
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(setOf("id", "category"), last("update_bill").keySet())
        assertEquals(local.cateName, mirrors.find(remote.source, remote.remoteId)?.category)
        assertTrue(mirrors.pending().isEmpty())
    }

    @Test fun resolvedDefaultBookDoesNotConflictWithNamedRemoteBook() = scenario {
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "家庭")
        val bill = save(local.copy(bookName = "家庭"))
        assertTrue(submit(bill).success)
        assertLinked(bill, remote.remoteId)
        assertEquals(setOf("id", "category"), last("update_bill").keySet())
        assertEquals(remote.bookName, mirrors.find(remote.source, remote.remoteId)?.bookName)
    }

    @Test fun offLinksAnOtherwiseEqualBillWithoutEditingTags() = scenario {
        val row = remote.copy(category = local.cateName, tagsJson = """["原单"]""")
        respond = { tool, _ -> if (tool == "query_bills") row.queryResponse() else null }
        val bill = save(local.copy(tags = "本地"))
        assertTrue(submit(bill, config().copy(mergeLevel = "off")).success)
        assertLinked(bill, remote.remoteId)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals(row.tagsJson, mirrors.find(remote.source, remote.remoteId)?.tagsJson)
    }

    @Test fun preInsertCanIdentifyRepaymentRecordedAsTransfer() = scenario {
        val row = remote.copy(type = "repayment", category = "", toAccount = "信用卡5678")
        respond = { tool, _ -> if (tool == "query_bills") row.queryResponse() else null }
        val bill = save(local.copy(type = BillType.Transfer, accountNameTo = row.toAccount, cateName = ""))
        assertTrue(submit(bill).success)
        assertLinked(bill, remote.remoteId)
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun preInsertChoosesCompatibleCardOverCloserConflictAndIgnoresOppositeDirection() = scenario {
        val bill = save()
        respond = { tool, _ ->
            if (tool == "query_bills") args("bills" to listOf(
                args("id" to "other", "type" to "expense", "amount" to 15, "time" to at, "account" to "卡5678"),
                args("id" to "income", "type" to "income", "amount" to 15, "time" to at, "account" to "卡1234"),
                args("id" to "foreign", "type" to "expense", "amount" to 15, "time" to at, "currency" to "USD"),
                args("id" to "same", "type" to "expense", "amount" to 15, "time" to at + 2_000,
                    "account" to "卡1234", "book" to "日常", "category" to "餐饮"),
            )).toString() else null
        }
        assertTrue(submit(bill).success)
        assertLinked(bill, "same")
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertTrue(mirrors.pending().isEmpty())
    }

    @Test fun failedPreInsertLookupDoesNotClaimAnOldMirrorOrWrite() = scenario {
        mirrors.insert(remote)
        val bill = save()
        // 令回环鉴权失败，MCP 客户端不能把这次查询当作完整的空窗口。
        val result = submit(bill, config().copy(token = "incorrect", fallbackUri = false))
        assertFalse(result.success)
        assertFalse(result.duplicateSuspected)
        assertEquals(BillState.Edited, bills.queryId(bill.id)?.state)
        assertTrue(links.activeForBill(bill.id).isEmpty())
        assertTrue(calls.isEmpty())
        assertEquals(remote.category, mirrors.find(remote.source, remote.remoteId)?.category)
    }

    @Test fun silentWriteOffLinksPreInsertAndSentinelWithoutUpdatingYiMu() = scenario {
        val cfg = config().copy(silentWrite = false)
        val first = save()
        assertTrue(submit(first, cfg).success)
        assertLinked(first, remote.remoteId)
        val recent = remote.copy(remoteId = "R2", money = 24.0, time = System.currentTimeMillis() - 60_000)
        val next = save(local.copy(money = recent.money, time = recent.time))
        respond = { tool, _ -> if (tool == "query_bills") recent.queryResponse() else null }
        assertEquals(1, YiMuMcpAPI.pullAndReview(cfg, 1).processed)
        assertLinked(next, recent.remoteId)
        assertEquals(remote.category, mirrors.find(recent.source, recent.remoteId)?.category)
        assertTrue(calls.all { it.first == "query_bills" })
        assertTrue(mirrors.pending().isEmpty())
    }

    @Test fun changedDirectionOnAnExistingLinkCannotBeClaimedByAnotherSourceOrOverwrittenOnRetry() = scenario {
        val bill = save(local.copy(state = BillState.Synced))
        linkBill(bill.id, remote.remoteId, "link")
        val unrelated = save(local.copy(type = BillType.Income))
        val pipe = YiMuReviewPipeline(YiMuMcpClient(config()), mergeLevel = "aggressive")
        val changed = remote.copy(type = "income")
        val review = pipe.process(changed)!!
        assertEquals("duplicate_suspected", review.reviewState)
        assertEquals(bill.id, review.duplicateLocalId())
        assertNull(pipe.process(changed))
        assertTrue(submit(bill).duplicateSuspected)
        assertTrue(links.activeForBill(unrelated.id).isEmpty())
        assertEquals(review.id, mirrors.pending().single().id)
        assertTrue(calls.isEmpty())
    }

    @Test fun defaultAfterMergeResolvesPendingButOffNeverReplaysIt() = scenario {
        val bill = save()
        val manual = config().copy(reviewMode = "auto_apply", mergeLevel = "off")
        assertTrue(submit(bill, manual).duplicateSuspected)
        val initial = mirrors.pending().single()
        YiMuMcpAPI.reviewMerged(manual, bill.id)
        assertEquals(initial, mirrors.pending().single())
        assertEquals(listOf("query_bills"), calls.map { it.first })
        YiMuMcpAPI.reviewMerged(config(), bill.id)
        YiMuMcpAPI.reviewMerged(config(), bill.id)
        assertLinked(bill, remote.remoteId)
        assertEquals("applied", mirrors.byId(initial.id)?.reviewState)
        assertEquals(listOf("query_bills", "query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertEquals(remote.remoteId, last("query_bills")["ids"].asJsonArray.single().asString)
    }

    @Test fun recheckingDisabledOrReadOnlyMcpUsesTheMirrorAndLeavesConflicts() = scenario {
        val bill = queue("one")
        val conflict = queue("two")
        bills.update(conflict.copy(rawAccountNameFrom = "尾号5678"))
        val disabled = config().copy(enabled = false)
        assertEquals(AutoMergeSummary(1, 1), YiMuMcpAPI.autoMergeDuplicates(disabled))
        assertLinked(bill, "one")
        assertTrue(links.activeForBill(conflict.id).isEmpty())
        val next = queue("three")
        val readOnly = config().copy(silentWrite = false)
        assertEquals(AutoMergeSummary(1, 1), YiMuMcpAPI.autoMergeDuplicates(readOnly))
        assertLinked(next, "three")
        val late = queue("four")
        YiMuMcpAPI.reviewMerged(readOnly, late.id)
        assertLinked(late, "four")
        assertEquals("two", mirrors.pending().single().remoteId)
        assertTrue(methods.isEmpty())
        assertTrue(mirrors.list().all { it.category == remote.category })
    }

    @Test fun batchReadsCurrentVersionsKeepsFailuresAndCountsOnlySuspectedDuplicates() = scenario {
        // 同时刻按 ID 倒序，最后一条成功以证明前面的回读、写入失败不会中断整个批次。
        val ok = queue("ok")
        val refused = queue("refused")
        val missing = queue("missing")
        val reverse = queue("reverse")
        mirrors.insert(remote.copy(remoteId = "categoryOnly", reviewState = "pending"))
        respond = { name, params -> when (name) {
            "query_bills" -> when (val id = params["ids"].asJsonArray.single().asString) {
                "missing" -> """{"bills":[]}"""
                "reverse" -> remote.copy(remoteId = id, type = "income").queryResponse()
                else -> remote.copy(remoteId = id, remark = "已调整", isNotBudget = true).queryResponse()
            }
            "update_bill" -> if (params.str("id") == "refused") """{"success":false}""" else null
            else -> null
        } }
        assertEquals(AutoMergeSummary(1, 3, 2), YiMuMcpAPI.autoMergeDuplicates(config()))
        assertEquals(listOf("reverse", "missing", "refused", "refused", "ok", "ok"),
            calls.filter { it.first == "query_bills" }.map { it.second["ids"].asJsonArray.single().asString })
        assertEquals(listOf("refused", "ok"), calls.filter { it.first == "update_bill" }.map { it.second.str("id") })
        assertTrue(calls.all { it.first == "query_bills" || it.second.keySet() == setOf("id", "category") })
        assertLinked(ok, "ok")
        val saved = mirrors.find(remote.source, "ok")!!
        assertEquals("已调整", saved.remark)
        assertTrue(saved.isNotBudget)
        assertEquals("applied", saved.reviewState)
        assertEquals(setOf("refused", "missing", "reverse", "categoryOnly"), mirrors.pending().map { it.remoteId }.toSet())
        for (bill in listOf(refused, missing, reverse)) {
            assertEquals(bill, bills.queryId(bill.id))
            assertTrue(links.activeForBill(bill.id).isEmpty())
        }
    }

    @Test fun recheckNeverFollowsChangedLocalAmountRemoteAmountOrTimeToAnotherPayment() = scenario {
        val changed = queue("local")
        bills.update(changed.copy(money = 21.0))
        queue("amount")
        queue("time")
        respond = { tool, params ->
            if (tool != "query_bills") null else when (val id = params["ids"].asJsonArray.single().asString) {
                "amount" -> remote.copy(remoteId = id, money = 20.0).queryResponse()
                "time" -> remote.copy(remoteId = id, time = at + 3_600_000).queryResponse()
                else -> remote.copy(remoteId = id).queryResponse()
            }
        }
        assertEquals(AutoMergeSummary(0, 3), YiMuMcpAPI.autoMergeDuplicates(config()))
        assertEquals(listOf("query_bills", "query_bills", "query_bills"), calls.map { it.first })
        assertEquals(AutoMergeSummary(0, 3), YiMuMcpAPI.autoMergeDuplicates(config().copy(enabled = false)))
        assertEquals(20.0, mirrors.find(remote.source, "amount")!!.money, 0.0)
        assertTrue(links.list().isEmpty())
    }

    @Test fun twoConcurrentBatchActionsWriteOnceAndDoNotReplayResolvedItems() = scenario {
        val bill = queue(remote.remoteId)
        val cfg = config()
        val results = coroutineScope {
            List(2) { async { YiMuMcpAPI.autoMergeDuplicates(cfg) } }.awaitAll()
        }
        assertEquals(listOf(0, 1), results.map { it.merged }.sorted())
        assertTrue(results.all { it.remaining == 0 && it.failed == 0 })
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        assertLinked(bill, remote.remoteId)
        assertEquals(AutoMergeSummary(0, 0), YiMuMcpAPI.autoMergeDuplicates(cfg))
        assertEquals(3, calls.size)
    }

    @Test fun cancellingAnInFlightReadLeavesBothReviewsAndDoesNotStartAnotherRequest() = scenario {
        queue("first")
        queue("second")
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        respond = { tool, params ->
            if (tool == "query_bills") {
                reading.complete(Unit)
                runBlocking { release.await() }
                remote.copy(remoteId = params["ids"].asJsonArray.single().asString).queryResponse()
            } else null
        }
        val cfg = config()
        coroutineScope {
            val batch = async { YiMuMcpAPI.autoMergeDuplicates(cfg) }
            try {
                withTimeout(5_000) { reading.await() }
                batch.cancel()
            } finally {
                release.complete(Unit)
            }
            batch.join()
            assertTrue(batch.isCancelled)
        }
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals(2, mirrors.pending().size)
        assertTrue(links.list().isEmpty())
    }

    @Test fun originalOrConvertedAmountMatchesOnlyWhenPairedWithItsCurrency() = scenario {
        val snapshot = """{"code":"USD","baseCurrency":"CNY","rate":7.2}"""
        for ((index, payment) in listOf(10.0 to "USD", 72.0 to "CNY", 72.0 to "").withIndex()) {
            val bill = save(local.copy(money = 10.0, currency = snapshot, time = at + index * 86400000L))
            val match = remote.copy(remoteId = "real$index", money = payment.first, currency = payment.second,
                category = local.cateName, time = bill.time)
            respond = { method, _ -> if (method == "query_bills") match.queryResponse() else null }
            assertTrue(submit(bill).success)
            assertLinked(bill, match.remoteId)
            val stored = mirrors.find(match.source, match.remoteId)!!
            assertEquals(match.currency, stored.currency)
            assertEquals(match.money, stored.money, 0.0)
            val again = bill.copy(state = BillState.Synced, remark = "更新备注")
            assertTrue(submit(again).success)
            assertFalse(last("update_bill").has("amount"))
        }
        assertTrue(calls.none { it.first == "add_bill" })
    }
}
