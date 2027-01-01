/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.ezbook.server.tools.parseTime

class YiMuFusionPolicyTest : CoreTestBase() {
    private val remote = ExternalBillModel(
        source = "yimu_mcp", remoteId = "R10", money = 14.0, type = "expense", time = parseTime("2026-06-02 08:35")!!,
        bookName = "家庭", account = "储蓄卡1234", category = "其他",
    )
    private val local = BillInfoModel(
        type = BillType.Expend, money = remote.money, time = remote.time, bookName = remote.bookName,
        accountNameFrom = remote.account, state = BillState.Edited, syncError = "待同步", auto = true,
    )
    @Before fun catalog() = runBlocking {
        db.seedExpenseBook("家庭", "餐饮 - 早餐", "餐饮 - 午餐", "餐饮 - 正餐", "交通", "出行", "购物", "其他")
    }

    private val links get() = db.mcpWriteAuditDao()
    private val bills get() = db.billInfoDao()
    private suspend fun save(bill: BillInfoModel) = bill.copy(id = bills.insert(bill))
    private suspend fun pair(
        client: YiMuMcpClient?, row: ExternalBillModel, bill: BillInfoModel, level: String = "standard",
        allowWrite: Boolean = true, mode: String = "suggest", analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
    ) = reconcilePair(client, row, bill, "sentinel", level, allowWrite, analyze, mode)

    private suspend fun checkManual(result: FusionResult, bill: BillInfoModel) {
        assertFalse(result.failed)
        assertEquals("duplicate_suspected", result.row.reviewState)
        assertEquals(bill.id, result.row.duplicateLocalId())
        assertEquals(bill, bills.queryId(bill.id))
        assertTrue(links.activeForBill(bill.id).none { it.remoteBillId == result.row.remoteId })
    }

    @Test fun changedChildDuringAnalysisStopsWriteWithoutBlockingOtherBills() = runBlocking<Unit> {
        val parent = save(local.copy(shopName = "示例商户"))
        val child = save(local.copy(groupId = parent.id, shopItem = "早餐"))
        val edited = child.copy(shopItem = "午餐")
        FakeYiMuMcpServer().use { server ->
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val job = async {
                runCatching {
                    pair(YiMuMcpClient(server.config()), remote, parent, mode = "auto_apply") {
                        entered.complete(Unit)
                        resume.await()
                        ReviewSuggestion("餐饮", "早餐", fromRule = true)
                    }
                }
            }
            try {
                withTimeout(5_000) {
                    entered.await()
                    assertTrue(YiMuMcpAPI.deleteRemoteBill(server.config(), "other").success)
                    assertEquals(1, bills.update(edited))
                }
            } finally {
                resume.complete(Unit)
            }
            assertTrue(job.await().exceptionOrNull() is McpException)
            assertEquals(listOf("delete_bill"), server.calls.map { it.first })
            assertEquals(edited, bills.queryId(child.id))
            assertEquals(parent, bills.queryId(parent.id))
            assertTrue(links.activeForBill(parent.id).isEmpty())
            assertNull(db.externalBillDao().find(remote.source, remote.remoteId))
        }
    }

    @Test fun editDuringRemoteWriteIsNotReplacedByTheConfirmedSnapshot() = runBlocking<Unit> {
        val bill = save(local.copy(shopName = "示例商户"))
        val edited = bill.copy(money = 21.0)
        val key = db.externalBillDao().insert(remote)
        val original = remote.copy(id = key)
        FakeYiMuMcpServer().use { server ->
            val entered = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            server.respond = { name, _ ->
                if (name == "update_bill") {
                    entered.complete(Unit)
                    resume.await(10, TimeUnit.SECONDS)
                }
                if (name == "query_bills") original.queryResponse() else null
            }
            val job = async {
                runCatching {
                    pair(YiMuMcpClient(server.config()), original, bill, mode = "auto_apply") {
                        ReviewSuggestion("餐饮", "早餐", fromRule = true)
                    }
                }
            }
            try {
                withTimeout(5_000) {
                    entered.await()
                    assertEquals(1, bills.update(edited))
                }
            } finally {
                resume.countDown()
            }
            assertTrue(job.await().exceptionOrNull() is McpException)
            assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
            assertEquals(original, db.externalBillDao().byId(key))
            assertEquals(edited, bills.queryId(bill.id))
            assertTrue(links.activeForBill(bill.id).isEmpty())
        }
    }

    @Test fun failureToMarkSyncedRollsBackMirrorAndLinkTogether() = runBlocking<Unit> {
        val bill = save(local.copy(shopName = "示例商户", cateName = "餐饮"))
        val old = remote.copy(category = "餐饮")
        val key = db.externalBillDao().insert(old)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_sync BEFORE UPDATE OF state ON BillInfoModel BEGIN SELECT RAISE(ABORT,'stop'); END"
        )
        val error = runCatching { pair(null, old.copy(id = key), bill) }.exceptionOrNull()
        assertTrue(error is android.database.sqlite.SQLiteException)
        assertEquals(old.copy(id = key), db.externalBillDao().byId(key))
        assertTrue(links.activeForBill(bill.id).isEmpty())
        assertEquals(bill, bills.queryId(bill.id))
    }

    @Test fun ruleAndMappingRunOnCombinedContextAndNeverSendAmountOrDirection() = runBlocking<Unit> {
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """if (shopName === '巷口食堂' && shopItem === '豆浆' && window.channel.includes('通知')
                && ruleName.includes('短信')) return {category:'早点',remark:'规则生成',tags:['规则','已有']};"""
        })
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "早点"; mapName = "餐饮 - 早餐" })
        val row = remote.copy(category = "购物", remark = "示例小店", location = "园区", tagsJson = """["已有"]""",
            isExcluded = true, isNotBudget = true, isReimburse = true, fee = 1.0)
        val parent = save(local.copy(shopName = "财付通", ruleName = "银行卡短信", tags = "已有,父单"))
        val child = save(local.copy(groupId = parent.id, channel = "通知", shopName = "巷口食堂",
            shopItem = "豆浆", tags = "子单,已有"))
        val mapped = reviewRules(row, parent.copy(cateName = "早点"))
        assertTrue(mapped.fromRule)
        assertFalse(mapped.fromAi)
        assertEquals("早餐", mapped.subCategory)
        assertFalse(reviewRules(row, parent.copy(cateName = "购物")).fromRule)
        FakeYiMuMcpServer().use { server ->
            server.serveBills(row)
            val saved = pair(YiMuMcpClient(server.config()), row, parent).row
            assertEquals(listOf("query_bills", "update_bill", "set_bill_tags"), server.calls.map { it.first })
            assertEquals(setOf("id", "category", "sub_category"), server.last("update_bill").keySet())
            assertEquals("餐饮", saved.category)
            assertEquals("早餐", saved.subCategory)
            assertEquals(listOf("已有", "父单", "子单", "规则"), saved.tagNames())
            assertEquals(row.remark, saved.remark)
            assertEquals(row.location, saved.location)
            assertTrue(saved.isExcluded && saved.isNotBudget && saved.isReimburse)
            assertEquals(row.money, saved.money, 0.0)
            assertEquals(row.fee, saved.fee, 0.0)
            assertEquals(row.time, saved.time)
            assertEquals(row.type, saved.type)
            assertEquals("link", links.activeForBill(parent.id).single().action)
            for (bill in listOf(parent, child)) {
                assertEquals(bill.copy(state = BillState.Synced, syncError = ""), bills.queryId(bill.id))
            }
        }
    }

    @Test fun offLinksOnlyCoveredFieldsAndConservativeOnlyFillsMissingDetails() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val row = remote.copy(category = "餐饮")
            val same = save(local.copy(cateName = "餐饮"))
            pair(client, row, same, "off")
            assertEquals(row.remoteId, links.activeForBill(same.id).single().remoteBillId)
            val richer = save(local.copy(cateName = "餐饮 - 早餐", shopName = "示例食堂"))
            val pending = pair(client, row.copy(remoteId = "R11"), richer, "off")
            checkManual(pending, richer)
            assertTrue(server.calls.isEmpty())
            server.serveBills(pending.row)
            val done = pair(client, pending.row, richer, "conservative").row
            assertEquals("applied", done.reviewState)
            assertEquals(setOf("appDataId", "categoryTrace", "mergeAudit"), done.reviewData().keySet())
            assertEquals("auto", done.reviewData()["mergeAudit"].asJsonObject.str("mergeMode"))
            assertEquals("早餐", done.subCategory)
            assertEquals("示例食堂", done.remark)
            assertEquals(setOf("id", "remark", "sub_category"), server.last("update_bill").keySet())

            val explicit = row.copy(remoteId = "R12", subCategory = "晚餐", remark = "手工备注")
            val saved = pair(client, explicit, save(local), "conservative") {
                ReviewSuggestion("购物", remark = "新备注", fromRule = true)
            }.row
            assertEquals("pending", saved.reviewState)
            assertEquals("购物", saved.reviewData().str("category"))
            assertEquals(explicit.path(), saved.path())
            assertEquals(explicit.remark, saved.remark)
            assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
        }
    }

    @Test fun standardKeepsRealCategoryAndOnlyAggressiveMayAdoptAiFallback() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val ai = local.copy(cateName = "餐饮 - 早餐", ruleName = "模型 生成")
            assertTrue(reviewRules(remote, ai).fromAi)
            val explicit = remote.copy(category = "出行")
            for (level in listOf("standard", "aggressive")) {
                val bill = save(ai)
                val row = explicit.copy(remoteId = level)
                val linked = pair(client, row, bill, level).row
                assertEquals("出行", linked.category)
                assertEquals("pending", linked.reviewState)
                assertEquals("餐饮", linked.reviewData().str("category"))
                assertEquals(BillState.Synced, bills.queryId(bill.id)?.state)
            }
            val pending = save(ai)
            val review = pair(client, remote, pending)
            assertEquals("pending", review.row.reviewState)
            assertEquals(remote.remoteId, links.activeForBill(pending.id).single().remoteBillId)
            assertTrue(server.calls.isEmpty())
            // 切换合并档位不会授权 AI 改分类，必须启用自动修改。
            val linked = bills.queryId(pending.id)!!
            server.serveBills(remote, remote.copy(remoteId = "R21"))
            val applied = pair(client, review.row, linked, "aggressive", mode = "auto_apply").row
            assertEquals("餐饮 - 早餐", applied.path())
            assertEquals("applied", applied.reviewState)
            val suggested = ReviewSuggestion("出行", confidence = 0.7, fromAi = true)
            val inferred = pair(client, remote.copy(remoteId = "R21"), save(local), "standard", mode = "auto_apply") { suggested }
            assertEquals("出行", inferred.row.category)
            val known = pair(client, explicit.copy(remoteId = "R22"), save(ai)) { suggested.copy(category = "购物") }
            assertEquals("出行", known.row.category)
            assertEquals("pending", known.row.reviewState)
            assertEquals("购物", known.row.reviewData().str("category"))
            assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), server.calls.map { it.first })
        }
    }

    @Test fun mappingAnAiCategoryNeverPromotesItToADeterministicRule() = runBlocking<Unit> {
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "早点"; mapName = "餐饮 - 早餐" })
        val ai = local.copy(cateName = "早点", ruleName = "模型 生成")
        val row = remote.copy(category = "交通")
        val suggestion = reviewRules(row, ai)
        assertTrue(suggestion.fromAi)
        assertFalse(suggestion.fromRule)
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val bill = save(ai)
            assertEquals("交通", pair(client, row, bill, "aggressive").row.category)
            assertEquals(BillState.Synced, bills.queryId(bill.id)?.state)
            val next = save(ai)
            val review = pair(client, remote.copy(remoteId = "fallback"), next).row
            assertEquals("pending", review.reviewState)
            assertEquals("早餐", review.reviewData().str("sub_category"))
            assertEquals("fallback", links.activeForBill(next.id).single().remoteBillId)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun mergedParentDoesNotPromoteItsOnlyAiCategoryButARealRuleCanResolveIt() = runBlocking<Unit> {
        val parent = save(local.copy(cateName = "早点", ruleName = "由多个账单合并生成", state = BillState.Synced,
            syncError = "", channel = "短信"))
        val child = save(parent.copy(id = 0, groupId = parent.id, ruleName = "模型 生成", channel = "微信通知"))
        linkBill(parent.id, remote.remoteId, "link")
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "早点"; mapName = "餐饮 - 早餐" })
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val pending = pair(client, remote, parent).row
            assertEquals("pending", pending.reviewState)
            assertEquals(parent.id, pending.reviewData()["mergeAudit"].asJsonObject["localBillId"].asLong)
            assertEquals("其他", pending.category)
            assertEquals(pending, db.externalBillDao().pending().single())
            assertEquals(child, bills.queryId(child.id))
            assertTrue(server.calls.isEmpty())

            db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
                js = """if (window.channel.includes('微信通知')) return {category:'餐饮 - 正餐'};"""
            })
            server.serveBills(remote)
            val resolved = pair(client, pending, parent).row
            assertEquals("applied", resolved.reviewState)
            assertEquals("餐饮 - 正餐", resolved.path())
            assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
            assertEquals(remote.remoteId, links.activeForBill(parent.id).single().remoteBillId)
        }
    }

    @Test fun independentChildOutranksAiDetailCopiedOntoMergedParent() = runBlocking<Unit> {
        val parent = save(local.copy(cateName = "餐饮 - 早餐", ruleName = "由多个账单合并生成"))
        save(local.copy(groupId = parent.id, cateName = "餐饮-早餐", ruleName = "模型 生成"))
        save(local.copy(groupId = parent.id, cateName = "餐饮 - 午餐", ruleName = "通知·消费"))
        FakeYiMuMcpServer().use { server ->
            server.serveBills(remote.copy(category = "餐饮"))
            val saved = pair(YiMuMcpClient(server.config()), remote.copy(category = "餐饮"), parent).row
            assertEquals("餐饮 - 午餐", saved.path())
            assertEquals(setOf("id", "sub_category"), server.last("update_bill").keySet())
            assertEquals("午餐", server.last("update_bill").str("sub_category"))
        }
    }

    @Test fun laterChildCanRefineParentDespiteAnotherAiChannel() = runBlocking<Unit> {
        val parent = save(local.copy(cateName = "餐饮", channel = "短信"))
        save(local.copy(groupId = parent.id, cateName = "餐饮-午餐", channel = "通知"))
        save(local.copy(groupId = parent.id, cateName = "购物", ruleName = "模型 生成"))
        FakeYiMuMcpServer().use { server ->
            server.serveBills(remote.copy(category = "餐饮"))
            val result = pair(YiMuMcpClient(server.config()), remote.copy(category = "餐饮"), parent)
            assertEquals("餐饮 - 午餐", result.row.path())
            assertEquals(setOf("id", "sub_category"), server.last("update_bill").keySet())
        }
    }

    @Test fun anOldRuleTraceIsEvidenceOnTheOriginalButNotAnActiveRule() = runBlocking<Unit> {
        val historical = save(local.copy(cateName = "餐饮",
            categoryTrace = """{"method":"rule","result":"餐饮","mappedFrom":"早点","mappedTo":"餐饮"}"""))
        FakeYiMuMcpServer().use { server ->
            val row = pair(YiMuMcpClient(server.config()), remote.copy(category = "购物"), historical).row
            assertEquals("购物", row.path())
            assertEquals("餐饮", row.reviewTrace()?.localCategory)
            assertEquals("购物", row.reviewTrace()?.yimuCategory)
            assertEquals(historical.categoryTrace, bills.queryId(historical.id)?.categoryTrace)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun explicitBooksRequireAggressiveAndDefaultBookIsOnlyAPlaceholder() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val source = save(local.copy(bookName = "差旅"))
            val review = pair(client, remote, source)
            checkManual(review, source)
            assertEquals("家庭", pair(client, review.row, source, "aggressive").row.bookName)
            val placeholder = save(local.copy(bookName = "默认账本"))
            assertEquals("家庭", pair(client, remote.copy(remoteId = "R31"), placeholder).row.bookName)
            assertTrue(server.calls.isEmpty())
            val empty = remote.copy(remoteId = "R32", bookName = "")
            server.serveBills(empty)
            assertEquals("家庭", pair(client, empty, save(local)).row.bookName)
            assertEquals(setOf("id", "book"), server.last("update_bill").keySet())
        }
    }

    @Test fun knownAssetBeatsCreditAndEqualPriorityKeepsRemote() = runBlocking<Unit> {
        db.assetsDao().insert(AssetsModel().apply { name = "常用账户" })
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val credit = remote.copy(account = "信用卡1234")
            server.serveBills(credit)
            val saved = pair(client, credit, save(local.copy(accountNameFrom = "常用账户"))).row
            assertEquals("常用账户", saved.account)
            assertEquals(setOf("id", "account"), server.last("update_bill").keySet())
            val sameRank = remote.copy(remoteId = "R41", account = "余额宝")
            assertEquals("余额宝", pair(client, sameRank, save(local)).row.account)
            val card = remote.copy(remoteId = "R42", account = "工资卡(1234)")
            assertEquals(card.account, pair(client, card, save(local), "conservative").row.account)
            assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
        }
    }

    @Test fun rawChildAndOtherLinkedSourcesCannotHideDifferentCardNumbers() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val raw = save(local.copy(accountNameFrom = "常用卡", rawAccountNameFrom = "6222****9876"))
            checkManual(pair(client, remote, raw, "aggressive"), raw)

            val parent = save(local.copy(accountNameFrom = "常用卡", rawAccountNameFrom = "尾号1234"))
            val child = save(local.copy(groupId = parent.id, accountNameFrom = "常用卡", rawAccountNameFrom = "尾号6789"))
            val row = remote.copy(remoteId = "R51", account = "微信支付")
            checkManual(pair(client, row, parent, "aggressive"), parent)
            assertEquals(child, bills.queryId(child.id))

            val previous = save(local.copy(state = BillState.Synced, rawAccountNameFrom = "尾号1234"))
            linkBill(previous.id, "R52", "link")
            val newer = save(local.copy(accountNameFrom = "储蓄卡6789"))
            checkManual(pair(client, row.copy(remoteId = "R52"), newer, "aggressive"), newer)
            assertEquals(previous.id, links.activeForRemote("R52").single().localBillId)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun transferAndRepaymentOnlyLinkAndProtectBothCardSides() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val transfer = remote.copy(type = "transfer", toAccount = "信用卡9876")
            val bill = local.copy(type = BillType.Transfer, accountNameTo = "信用卡9876", tags = "不应写入")
            for ((index, level) in listOf("off", "conservative", "standard", "aggressive").withIndex()) {
                val repayment = index % 2 == 1
                val row = transfer.copy(remoteId = "T$index", type = if (repayment) "repayment" else "transfer")
                val source = save(bill.copy(type = if (repayment) BillType.ExpendRepayment else BillType.Transfer))
                val result = pair(client, row, source, level) { error("转账不运行收支分类") }
                assertEquals(row.type, result.row.type)
                assertEquals(row.remoteId, links.activeForBill(source.id).single().remoteBillId)
                assertEquals(BillState.Synced, bills.queryId(source.id)?.state)
            }
            val wrongTo = save(bill.copy(accountNameTo = "信用卡", rawAccountNameTo = "尾号4321"))
            checkManual(pair(client, transfer, wrongTo, "aggressive"), wrongTo)
            val wrongFrom = save(bill.copy(accountNameFrom = "尾号4321"))
            checkManual(pair(client, transfer.copy(remoteId = "T10"), wrongFrom, "standard"), wrongFrom)
            val different = save(bill.copy(accountNameTo = "另一账户"))
            checkManual(pair(client, transfer.copy(remoteId = "T11"), different, "conservative"), different)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun oldQueueMustStillMatchDirectionCurrencyBaseAmountAndOwnership() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val source = save(local.copy(currency = "CNY", cateName = "交通"))
            val queued = pair(client, remote, source, "off")
            checkManual(queued, source)
            val pending = queued.row
            for (changed in listOf(
                pending.copy(money = 15.0), pending.copy(type = "income"),
                pending.copy(type = "transfer"), pending.copy(currency = "USD"),
                pending.copy(time = remote.time + 86_400_000L),
            )) {
                checkManual(pair(client, changed, source, "aggressive"), source)
            }
            val foreign = source.copy(currency = "USD")
            bills.update(foreign)
            checkManual(pair(client, pending, foreign, "aggressive"), foreign)
            val converted = foreign.copy(currency = """{"code":"USD","baseCurrency":"CNY","rate":7}""")
            bills.update(converted)
            checkManual(pair(client, pending.copy(currency = "USD", money = converted.money * 7), converted, "aggressive"), converted)
            bills.update(source)
            linkBill(source.id, "other", "link")
            checkManual(pair(client, pending, source, "aggressive"), source)
            assertEquals("other", links.activeForBill(source.id).single().remoteBillId)
            assertEquals(1, db.externalBillDao().pending().size)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun refundAndActiveOriginalNeverWriteEvenBeforeBalanceChanges() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val refund = save(local.copy(type = BillType.IncomeRefund))
            checkManual(pair(client, remote.copy(type = "income"), refund, "aggressive"), refund)
            val purchase = save(local.copy(shopName = "示例商户"))
            val row = remote.copy(remoteId = "R61")
            db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = row.remoteId,
                localBillId = refund.id, status = "confirmed", refundAmount = 2.0))
            checkManual(pair(client, row, purchase, "aggressive"), purchase)
            val next = save(local.copy(cateName = "交通"))
            val other = remote.copy(remoteId = "R62")
            val result = pair(client, other, next, "standard") {
                db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = other.remoteId, status = "confirmed"))
                ReviewSuggestion("交通", fromRule = true)
            }
            checkManual(result, next)
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun processedRefundIsNotReopenedOrClaimedByALateNotification() = runBlocking<Unit> {
        val row = remote.copy(refundedAmount = 3.0, reviewState = "ignored")
        val id = db.externalBillDao().insert(row)
        val bill = save(local.copy(cateName = "交通"))
        FakeYiMuMcpServer().use { server ->
            val result = YiMuReviewPipeline(YiMuMcpClient(server.config()), mergeLevel = "aggressive").process(row)
            assertNull(result)
            assertEquals("ignored", db.externalBillDao().byId(id)?.reviewState)
            assertTrue(db.externalBillDao().pending().isEmpty())
            assertEquals(bill, bills.queryId(bill.id))
            assertTrue(links.activeForBill(bill.id).isEmpty())
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun amountAndTimeAloneAreInsufficientEvenWithDefaultBook() = runBlocking<Unit> {
        val bill = save(local.copy(accountNameFrom = "", bookName = "默认账本"))
        checkManual(pair(null, remote.copy(account = ""), bill, "aggressive"), bill)
    }

    @Test fun silentDisabledAndOfflineKeepRemoteMirrorAndSyncLocalGroup() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            for ((index, connected) in listOf(client, null).withIndex()) {
                val bill = save(local.copy(cateName = "餐饮", tags = "本地", shopName = "示例餐厅"))
                val child = save(local.copy(groupId = bill.id))
                val row = remote.copy(remoteId = "L$index")
                val result = pair(connected, row, bill, allowWrite = false)
                assertFalse(result.failed)
                assertEquals("reviewed", result.row.reviewState)
                assertEquals("external_auto", result.row.origin)
                assertEquals(row, result.row.copy(id = 0, origin = row.origin, reviewState = row.reviewState, suggestedPatchJson = ""))
                assertTrue(result.row.reviewData().has("mergeAudit"))
                assertEquals(row.remoteId, links.activeForBill(bill.id).single().remoteBillId)
                for (id in listOf(bill.id, child.id)) assertEquals(BillState.Synced, bills.queryId(id)?.state)
            }
            assertTrue(server.calls.isEmpty())
        }
    }

    @Test fun queuedTagFailureRetainsSuccessfulClassificationWithoutLosingOriginalReview() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val bill = save(local.copy(cateName = "餐饮", tags = "早餐"))
            val queued = pair(client, remote, bill, "off").row
            server.respond = { tool, _ -> when (tool) {
                "query_bills" -> remote.queryResponse()
                "set_bill_tags" -> """{"success":false}"""
                else -> null
            } }
            val result = pair(client, queued, bill)
            assertTrue(result.failed)
            assertEquals("duplicate_suspected", result.row.reviewState)
            assertEquals(queued.suggestedPatchJson, result.row.suggestedPatchJson)
            assertEquals("餐饮", result.row.category)
            assertTrue(result.row.tagNames().isEmpty())
            assertEquals(result.row, db.externalBillDao().pending().single())
            assertEquals(bill, bills.queryId(bill.id))
            assertTrue(links.activeForBill(bill.id).isEmpty())
            assertEquals(listOf("query_bills", "update_bill", "set_bill_tags"), server.calls.map { it.first })
        }
    }
}
