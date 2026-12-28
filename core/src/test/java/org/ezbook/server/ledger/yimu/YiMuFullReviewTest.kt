/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class YiMuFullReviewTest : CoreTestBase() {
    private val dao get() = db.externalBillDao()
    private val now = parseTime("2026-06-02 00:03")!!
    private val original = ExternalBillModel(
        source = "yimu_mcp", remoteId = "E1", type = "expense", money = 15.0, time = now, bookName = "日常",
        category = "购物", account = "示例卡1234", remark = "示例食堂", location = "园区",
    )

    @Test fun initialHistoryAndBrowsingAreNotReviewsButManualBackfillIsExplicit() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val seen = mutableListOf<String>()
            val client = YiMuMcpClient(server.config())
            val pipe = YiMuReviewPipeline(client) {
                seen += it.remoteId
                ReviewSuggestion(category = it.category)
            }
            var clock = now
            val puller = YiMuBillPuller(client, pipe) { clock }
            val rows = mutableListOf(original, original.copy(remoteId = "past", time = now - 86_400_000L))
            server.respond = { _, _ ->
                args("bills" to rows.map { JsonParser.parseString(it.queryResponse()).field("bills")!!.asJsonArray.single() }).toString()
            }
            val initial = puller.pullAndReview()
            assertEquals(2, initial.processed)
            assertTrue(initial.newBills.isEmpty())
            assertEquals(now, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
            assertEquals(2, dao.count())
            assertTrue(dao.list().all { it.origin == "history" && it.reviewState == "none" })
            assertTrue(dao.bufferReviews(0).isEmpty())
            assertTrue(seen.isEmpty())

            // 回看五分钟，刚接入前已存在的 E1 不应再触发；迟到的新 ID 即使先在账单页缓存也要复核。
            clock += 60_000
            val delayed = original.copy(remoteId = "late", time = now - 300_000)
            rows += delayed
            dao.insert(delayed)
            val own = original.copy(remoteId = "own", time = clock)
            rows += own
            dao.insert(own.copy(origin = "self_written"))
            rows += original.copy(remoteId = "earlier", time = delayed.time - 60_000)
            val fresh = puller.pullAndReview()
            assertEquals("late", fresh.newBills.single().remoteId)
            assertEquals(0, fresh.pending)
            assertEquals("reviewed", dao.bufferReviews(delayed.time).single().reviewState)
            assertTrue(dao.bufferReviews(delayed.time + 1).isEmpty())
            assertEquals("self_written", dao.find(own.source, own.remoteId)?.origin)
            assertTrue(puller.pullAndReview().newBills.isEmpty())
            assertEquals(listOf("late"), seen)

            val manual = puller.pullAndReview(7)
            assertEquals(setOf("E1", "earlier", "past"), manual.newBills.map { it.remoteId }.toSet())
            assertEquals(4, seen.size)
            assertTrue(puller.pullAndReview(7).newBills.isEmpty())
            assertEquals(4, dao.bufferReviews(0).size)
            assertTrue(dao.pending().isEmpty())
            assertEquals(listOf("2026-05-26", "2026-06-01", "2026-06-01", "2026-05-26", "2026-05-26"),
                server.calls.map { it.second.str("start_date") })
        }
    }

    private suspend fun configure(ai: MockWebServer) {
        (ai.dispatcher as QueueDispatcher).setFailFast(true)
        ai.start()
        with(db.settingDao()) {
            set(Setting.FEATURE_AI_AVAILABLE, "true")
            set(Setting.AI_CATEGORY_RECOGNITION, "true")
            set(Setting.AI_ASSET_MAPPING, "false")
            set(Setting.JS_CATEGORY, "var category={get:function(){ return {category:'购物'} }};")
            set(Setting.API_PROVIDER, "ChatGPT")
            set(Setting.API_URI, ai.url("/v1").toString())
            set(Setting.API_MODEL, "fixture-model")
        }
        CoreRuntime.setApiKeyProvider { "" }
        db.bookNameDao().insertOrReplace(BookNameModel().apply { name = "日常"; remoteId = "10" })
        for ((index, label) in listOf("餐饮", "购物", "其他").withIndex()) {
            db.categoryDao().insert(CategoryModel().apply {
                name = label
                remoteBookId = "10"
                remoteId = (index + 1).toString()
                type = BillType.Expend
            })
        }
        dao.insert(original.copy(remoteId = "history", time = now - 86_400_000L, category = "餐饮", remark = "微信支付-示例食堂"))
    }

    private fun MockWebServer.reply(category: String) = enqueue(MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":"$category"}}]}"""))

    @Test fun skippedFailedAndInvalidReviewsPreserveCategoryWithoutClaimingAiApproval() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            FakeYiMuMcpServer().use { server ->
                val pipeline = YiMuReviewPipeline(YiMuMcpClient(server.config()), "auto_apply")
                suspend fun checkFallback(reason: String) {
                    val row = pipeline.process(original.copy(remoteId = reason))!!
                    val saved = dao.byId(row.id)!!
                    assertEquals("购物", saved.category)
                    val trace = saved.reviewTrace()!!
                    assertEquals("fallback", trace.method)
                    assertEquals(reason, trace.reason)
                    assertEquals("购物", trace.result)
                    assertTrue(trace.aiModel.isEmpty() && trace.similar.isEmpty())
                }
                val catalog = db.categoryDao().all()
                db.categoryDao().clear()
                checkFallback("empty_catalog")
                assertEquals(0, ai.requestCount)
                for (category in catalog) db.categoryDao().insert(category)
                ai.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"unauthorized"}}"""))
                checkFallback("http_401")
                ai.reply("不在目录中")
                checkFallback("invalid_category")
                assertEquals(2, ai.requestCount)
                assertTrue(server.calls.isEmpty())
            }
        }
    }

    @Test fun explicitRemoteCategoryIsOnlyAReferenceAndValidRuleSkipsAi() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            FakeYiMuMcpServer().use { server ->
                val client = YiMuMcpClient(server.config())
                ai.reply("购物")
                val reviewed = YiMuReviewPipeline(client).process(original)!!
                assertEquals("reviewed", reviewed.reviewState)
                val trace = reviewed.reviewTrace()!!
                assertEquals("ai", trace.method)
                assertEquals("购物", trace.originalCategory)
                assertEquals("购物", trace.result)
                assertEquals("fixture-model", trace.aiModel)
                assertEquals("餐饮", trace.similar.single().category)
                assertTrue(dao.pending().isEmpty())
                assertTrue(server.calls.isEmpty())

                db.categoryRuleDao().insertExact(CategoryRuleModel().apply { js = """return {category:"其他"};""" })
                ai.reply("餐饮")
                val auto = YiMuReviewPipeline(client, "auto_apply")
                val corrected = auto.process(original.copy(remoteId = "second"))!!
                assertEquals("pending", corrected.reviewState)
                assertEquals("购物", corrected.category)
                assertEquals("餐饮", corrected.reviewData().str("category"))
                assertTrue(server.calls.isEmpty())
                auto.applyReviewSuggestion(corrected.id)
                assertEquals("applied", dao.byId(corrected.id)?.reviewState)
                assertEquals("餐饮", dao.byId(corrected.id)?.category)
                assertEquals("购物", corrected.reviewTrace()?.originalCategory)
                assertEquals("ai", corrected.reviewTrace()?.method)
                assertEquals(setOf("id", "category"), server.last("update_bill").keySet())

                db.categoryRuleDao().insertExact(CategoryRuleModel().apply { js = """return {category:"餐饮"};"""; sort = -1 })
                val ruled = auto.process(original.copy(remoteId = "third"))!!
                assertEquals("rule", ruled.reviewTrace()?.method)
                assertEquals("餐饮", ruled.category)
                assertEquals(2, ai.requestCount)
                assertEquals(listOf("update_bill", "update_bill"), server.calls.map { it.first })
            }
        }
    }

    private suspend fun saveSource(row: ExternalBillModel): Long = db.billInfoDao().insert(BillInfoModel(
        type = BillType.Expend, state = BillState.Edited, money = row.money, time = row.time, bookName = row.bookName,
        accountNameFrom = original.account, channel = "银行短信", shopName = "示例食堂", shopItem = "工作午餐",
        cateName = "购物", ruleName = "示例消费通知",
    ))

    private fun ExternalBillModel.audit() = McpJsonRpc.gson.fromJson(reviewData()["mergeAudit"], MergeAudit::class.java)

    @Test fun linkedAiSuggestionKeepsBothSourcesAndOnlyWritesCategoryOnApproval() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            ai.reply("餐饮")
            FakeYiMuMcpServer().use { server ->
                val remote = original.copy(account = "")
                val localId = saveSource(remote)
                val config = server.config()
                val pipeline = YiMuReviewPipeline(YiMuMcpClient(config), mode = "suggest")
                val pending = pipeline.process(remote)!!
                assertEquals("pending", pending.reviewState)
                assertEquals("购物", pending.category)
                assertEquals("餐饮", pending.reviewData().str("category"))
                assertEquals(BillState.Synced, db.billInfoDao().queryId(localId)?.state)
                assertEquals(remote.remoteId, db.mcpWriteAuditDao().activeForBill(localId).single().remoteBillId)
                assertEquals(1, ai.requestCount)
                val request = ai.takeRequest().body.readUtf8()
                assertTrue(request.contains("示例食堂") && request.contains("工作午餐") && request.contains("园区"))
                assertEquals(setOf("id", "account"), server.last("update_bill").keySet())
                val audit = pending.audit()
                assertEquals("merged", audit.kind)
                assertEquals("auto", audit.mergeMode)
                assertEquals("remote", audit.winnerSide)
                assertEquals(localId, audit.localBillId)
                assertEquals(original.account, audit.winnerSnapshot.accountNameFrom)
                assertEquals("购物", audit.winnerSnapshot.cateName)
                assertEquals("工作午餐", audit.loserSnapshot.shopItem)
                assertEquals("银行短信", audit.loserSnapshot.channel)
                assertEquals(pending.reviewTrace(), audit.winnerSnapshot.decisionTrace())
                assertEquals("餐饮", pending.reviewTrace()!!.similar.single().category)
                assertEquals(pending.reviewSourceId(), audit.winnerSnapshot.appDataId)

                YiMuMcpAPI.applyReview(config, pending.id)
                val applied = dao.byId(pending.id)!!
                assertEquals("applied", applied.reviewState)
                assertEquals("餐饮", applied.audit().winnerSnapshot.cateName)
                assertEquals(audit.loserSnapshot, applied.audit().loserSnapshot)
                assertEquals(pending.reviewTrace(), applied.reviewTrace())
                assertEquals(listOf("update_bill", "update_bill"), server.calls.map { it.first })
                assertEquals(setOf("id", "category"), server.last("update_bill").keySet())
                assertTrue(dao.pending().isEmpty())
            }
        }
    }

    @Test fun disabledWriteAndRejectedCorrectionPreserveActionableReviewAndIgnoreRetainsTrace() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            server.respond = { _, _ -> """{"success":false}""" }
            for ((index, enabled) in listOf(false, true).withIndex()) {
                val row = original.copy(remoteId = "silent$index", money = original.money + index)
                val localId = saveSource(row)
                val pipe = YiMuReviewPipeline(client, mode = "auto_apply", allowWrite = enabled) {
                    ReviewSuggestion("餐饮", confidence = 0.7, fromAi = true)
                }
                val pending = pipe.process(row)!!
                assertEquals("pending", pending.reviewState)
                assertEquals(index, server.calls.size)
                assertEquals(localId, pending.audit().localBillId)
                assertEquals(row.category, pending.category)
                assertEquals(BillState.Synced, db.billInfoDao().queryId(localId)?.state)
                YiMuMcpAPI.ignoreReview(pending.id)
                val ignored = dao.byId(pending.id)!!
                assertEquals("ignored", ignored.reviewState)
                assertEquals(pending.audit(), ignored.audit())
                assertEquals(pending.reviewTrace(), ignored.reviewTrace())
                assertEquals(setOf("appDataId", "categoryTrace", "mergeAudit"), ignored.reviewData().keySet())
                assertNull(pipe.process(row))
            }
            assertTrue(dao.pending().isEmpty())
            assertEquals(listOf("update_bill"), server.calls.map { it.first })
        }
    }
}
