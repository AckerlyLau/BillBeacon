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
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuFullReviewTest : CoreTestBase() {
    @org.junit.Before fun enableCurrentMirror() {
        org.ezbook.server.analysis.SimilarBillMatcher.historyEndpoint = { 0L }
    }

    @org.junit.After fun detachMirror() {
        org.ezbook.server.analysis.SimilarBillMatcher.historyEndpoint = { null }
    }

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
            set(Setting.JS_CATEGORY, "var category={get:function(){ return {category:'未分类'} }};")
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

    @Test fun onlyTrimmedYiMuRemarkFeedsBothRuleStagesAndOriginalMappingNeverRunsFirst() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            db.categoryMapDao().insert(CategoryMapModel().apply { name = "购物"; mapName = "餐饮" })
            db.categoryMapDao().insert(CategoryMapModel().apply { name = "午餐"; mapName = "餐饮" })
            db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
                js = """if (shopName === '园区' || shopItem === '园区') return {category:'餐饮'};
                    if (shopName === '示例食堂' && shopItem === '示例食堂') return {category:'已删除'};"""
            })
            db.settingDao().set(Setting.JS_CATEGORY, """var category={get:function(m,t,shop,item){
                if(shop==='示例食堂' && item==='示例食堂') return {category:'午餐'};
            }};""")
            val trace = reviewRules(original.copy(remark = "  示例食堂  ")).trace!!
            assertEquals("cloud_rule", trace.method)
            assertEquals("午餐", trace.mappedFrom)
            assertEquals("餐饮", trace.mappedTo)
            assertEquals("购物", trace.originalCategory)
            val blank = original.copy(remark = " ")
            db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "false")
            assertEquals("购物", reviewRules(blank).category)
            assertEquals(0, ai.requestCount)
            db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "true")
            ai.reply("午餐")
            val fallback = reviewRules(blank).trace!!
            assertEquals("ai", fallback.method)
            assertEquals("午餐", fallback.mappedFrom)
            assertEquals("餐饮", fallback.result)
            assertEquals(1, ai.requestCount)
            val prompt = ai.takeRequest().body.readUtf8()
            assertTrue(prompt.contains("园区") && prompt.contains("External Ledger Original Category"))
        }
    }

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
                server.refundOrigin = corrected
                auto.applyReviewSuggestion(corrected.id)
                assertEquals("applied", dao.byId(corrected.id)?.reviewState)
                assertEquals("餐饮", dao.byId(corrected.id)?.category)
                assertEquals("购物", corrected.reviewTrace()?.originalCategory)
                assertEquals("ai", corrected.reviewTrace()?.method)
                assertEquals(setOf("id", "category"), server.last("update_bill").keySet())

                db.categoryRuleDao().insertExact(CategoryRuleModel().apply { js = """return {category:"餐饮"};"""; sort = -1 })
                server.refundOrigin = original.copy(remoteId = "third")
                val ruled = auto.process(original.copy(remoteId = "third"))!!
                assertEquals("rule", ruled.reviewTrace()?.method)
                assertEquals("餐饮", ruled.category)
                assertEquals(2, ai.requestCount)
                assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), server.calls.map { it.first })
            }
        }
    }

    private suspend fun saveSource(row: ExternalBillModel): Long = db.billInfoDao().insert(BillInfoModel(
        type = BillType.Expend, state = BillState.Edited, money = row.money, time = row.time, bookName = row.bookName,
        accountNameFrom = original.account, channel = "银行短信", shopName = "示例食堂", shopItem = "工作午餐",
        cateName = "购物", ruleName = "示例消费通知",
    ))

    private fun ExternalBillModel.audit() = McpJsonRpc.gson.fromJson(reviewData()["mergeAudit"], MergeAudit::class.java)

    @Test fun alreadyMatchingAndIndependentlyConvergingSourcesNeverNeedAnArbitrator() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            FakeYiMuMcpServer().use { server ->
                val client = YiMuMcpClient(server.config())
                val pipe = YiMuReviewPipeline(client, mode = "auto_apply")
                saveSource(original)
                val same = pipe.process(original)!!.reviewTrace()!!
                assertFalse(same.arbitration)
                assertEquals("购物", same.localCategory)
                assertEquals("购物", same.yimuCategory)
                assertTrue(server.calls.isEmpty())

                db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
                    js = """if (shopItem === '工作午餐') return {category:'餐饮'};"""
                })
                db.settingDao().set(Setting.JS_CATEGORY, """var category={get:function(m,t,shop,item){
                    if(shop==='示例食堂' && item==='示例食堂') return {category:'餐饮'};
                }};""")
                val next = original.copy(remoteId = "next", money = 18.0)
                saveSource(next)
                server.serveBills(next)
                val merged = pipe.process(next)!!
                assertEquals("餐饮", merged.category)
                assertEquals("餐饮", merged.reviewTrace()!!.localCategory)
                assertEquals("餐饮", merged.reviewTrace()!!.yimuCategory)
                assertEquals("rule", merged.reviewTrace()!!.method)
                assertEquals(0, ai.requestCount)
                assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
            }
        }
    }

    private suspend fun conflictingRules() {
        db.categoryDao().insert(CategoryModel().apply {
            name = "交通"; remoteId = "4"; remoteBookId = "10"; type = BillType.Expend
        })
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """if (shopItem === '工作午餐') return {category:'餐饮'};
                if (shopName === '站点付款' && shopItem === '站点付款' && !ruleName && !window.channel)
                    return {category:'交通'};"""
        })
    }

    @Test fun autoFusionUsesMergedTopTenAndWritesOnlyTheArbitratedCategory() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            conflictingRules()
            // 两侧分别只有一部分历史命中。取合并后的最高十条，不包括当前账单自己。
            for (day in 2..13) dao.insert(original.copy(
                remoteId = "earlier$day", time = now - day * 86_400_000L, location = "",
                remark = if (day % 2 == 0) "站点付款" else "工作午餐", category = "交通",
            ))
            val remote = original.copy(remark = "站点付款")
            val localId = saveSource(remote)
            val local = db.billInfoDao().queryId(localId)!!
            db.billInfoDao().update(local.copy(remark = "午休记录"))
            ai.reply("交通")
            FakeYiMuMcpServer().use { server ->
                val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config()), mode = "auto_apply")
                server.serveBills(remote)
                val saved = pipe.process(remote)!!
                assertEquals("applied", saved.reviewState)
                assertEquals("交通", saved.category)
                val trace = saved.reviewTrace()!!
                assertEquals("餐饮", trace.localCategory)
                assertEquals("交通", trace.yimuCategory)
                assertEquals("购物", trace.originalCategory)
                assertEquals("ai", trace.method)
                assertEquals("fixture-model", trace.aiModel)
                assertEquals(10, trace.similar.size)
                assertEquals(5, trace.similar.count { "站点付款" in it.detail })
                assertEquals(4, trace.similar.count { "工作午餐" in it.detail })
                assertTrue(trace.arbitration)
                assertEquals("购物", saved.audit().loserSnapshot.cateName)
                assertEquals(trace, saved.audit().winnerSnapshot.decisionTrace())
                assertEquals(1, ai.requestCount)
                val prompt = ai.takeRequest().body.readUtf8()
                listOf("Top 10", "本地方向分类：餐饮", "一木方向分类：交通", "购物", "示例食堂", "工作午餐",
                    "午休记录", "站点付款", "园区").forEach { assertTrue(it, it in prompt) }
                assertFalse(prompt.contains(original.account))
                assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
                assertEquals(setOf("id", "category"), server.last("update_bill").keySet())
                assertEquals("交通", server.last("update_bill").str("category"))
            }
        }
    }

    @Test fun cardConflictQueuesEvidenceSeparatelyFromBothUnmodifiedSnapshots() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            conflictingRules()
            val remote = original.copy(remark = "站点付款", account = "示例卡8765")
            val localId = saveSource(remote)
            val before = db.billInfoDao().queryId(localId)!!
            ai.reply("餐饮")
            FakeYiMuMcpServer().use { server ->
                val saved = YiMuReviewPipeline(YiMuMcpClient(server.config()), mode = "auto_apply").process(remote)!!
                assertEquals("duplicate_suspected", saved.reviewState)
                val data = saved.reviewData()
                val trace = saved.reviewTrace()!!
                assertEquals("餐饮", trace.localCategory)
                assertEquals("交通", trace.yimuCategory)
                assertEquals("餐饮", trace.result)
                assertEquals("ai", trace.method)
                assertEquals(1, trace.similar.size)
                assertEquals(1, ai.requestCount)
                assertEquals("购物", saved.category)
                assertEquals(localId, saved.duplicateLocalId())
                assertTrue(saved.reviewSourceId()!! > 0)
                assertTrue(data.str("recommended") in listOf("local", "remote"))
                val local = McpJsonRpc.gson.fromJson(data["originalLocal"], BillInfoModel::class.java)
                val originalRemote = McpJsonRpc.gson.fromJson(data["originalRemote"], BillInfoModel::class.java)
                assertEquals(before.localSnapshot(), local)
                assertEquals(remote.path(), originalRemote.cateName)
                assertEquals(remote.remark, originalRemote.remark)
                assertEquals(remote.path(), originalRemote.decisionTrace().result)
                assertEquals(before, db.billInfoDao().queryId(localId))
                assertTrue(db.mcpWriteAuditDao().activeForBill(localId).isEmpty())
                assertTrue(server.calls.isEmpty())
            }
        }
    }

    @Test fun retiredLocalCategoryDoesNotMaskOneSidedDisagreement() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            conflictingRules()
            val remote = original.copy(remark = "站点付款")
            val local = BillInfoModel(type = BillType.Expend, bookName = remote.bookName, money = remote.money,
                time = remote.time, shopName = "街角小店", cateName = "旧目录分类")
            ai.reply("未分类")
            ai.reply("餐饮")
            val trace = reviewRules(remote, local).trace!!
            assertEquals("", trace.localCategory)
            assertEquals("交通", trace.yimuCategory)
            assertEquals("购物", trace.originalCategory)
            assertEquals("餐饮", trace.result)
            assertEquals(2, ai.requestCount)
            val first = ai.takeRequest().body.readUtf8()
            assertTrue("街角小店" in first && "站点付款" !in first)
            val second = ai.takeRequest().body.readUtf8()
            assertTrue("本地方向分类：未分类" in second && "一木方向分类：交通" in second)
        }
    }

    @Test fun invalidArbitrationCannotSilentlyCommitEitherRuleOverTheOriginal() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            conflictingRules()
            val remote = original.copy(remark = "站点付款")
            saveSource(remote)
            ai.reply("目录外")
            FakeYiMuMcpServer().use { server ->
                val result = YiMuReviewPipeline(YiMuMcpClient(server.config()), mode = "auto_apply").process(remote)!!
                val trace = result.reviewTrace()!!
                assertEquals("购物", result.category)
                assertEquals("购物", trace.result)
                assertEquals("fallback", trace.method)
                assertEquals("invalid_category", trace.reason)
                assertEquals("餐饮", trace.localCategory)
                assertEquals("交通", trace.yimuCategory)
                assertEquals("餐饮", trace.similar.single().category)
                assertEquals(1, ai.requestCount)
                assertTrue(server.calls.isEmpty())
            }
        }
    }

    @Test fun linkedAiSuggestionKeepsBothSourcesAndOnlyWritesCategoryOnApproval() = runBlocking<Unit> {
        MockWebServer().use { ai ->
            configure(ai)
            // 两侧相同已不再请求 AI。让一木备注命中另一条有效规则，实测建议模式的仲裁与人工写回。
            db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
                js = """if (shopItem === '示例食堂') return {category:'餐饮'};"""
            })
            ai.reply("餐饮")
            FakeYiMuMcpServer().use { server ->
                val remote = original.copy(account = "")
                val localId = saveSource(remote)
                val config = server.config()
                val pipeline = YiMuReviewPipeline(YiMuMcpClient(config), mode = "suggest")
                server.serveBills(remote)
                val pending = pipeline.process(remote)!!
                assertEquals("pending", pending.reviewState)
                assertEquals("购物", pending.category)
                assertEquals("餐饮", pending.reviewData().str("category"))
                assertEquals("购物", pending.reviewTrace()?.localCategory)
                assertEquals("餐饮", pending.reviewTrace()?.yimuCategory)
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

                server.refundOrigin = pending
                YiMuMcpAPI.applyReview(config, pending.id)
                val applied = dao.byId(pending.id)!!
                assertEquals("applied", applied.reviewState)
                assertEquals("餐饮", applied.audit().winnerSnapshot.cateName)
                assertEquals(audit.loserSnapshot, applied.audit().loserSnapshot)
                assertEquals(pending.reviewTrace(), applied.reviewTrace())
                assertEquals(listOf("query_bills", "update_bill", "query_bills", "update_bill"), server.calls.map { it.first })
                assertEquals(setOf("id", "category"), server.last("update_bill").keySet())
                assertTrue(dao.pending().isEmpty())
            }
        }
    }

    @Test fun disabledWriteAndRejectedCorrectionPreserveActionableReviewAndIgnoreRetainsTrace() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())

            for ((index, enabled) in listOf(false, true).withIndex()) {
                val row = original.copy(remoteId = "silent$index", money = original.money + index)
                server.respond = { name, _ ->
                    if (name == "query_bills") row.queryResponse() else """{"success":false}"""
                }
                val localId = saveSource(row)
                val pipe = YiMuReviewPipeline(client, mode = "auto_apply", allowWrite = enabled) {
                    ReviewSuggestion("餐饮", confidence = 0.7, fromAi = true)
                }
                val pending = pipe.process(row)!!
                assertEquals("pending", pending.reviewState)
                assertEquals(index * 2, server.calls.size)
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
            assertEquals(listOf("query_bills", "update_bill"), server.calls.map { it.first })
        }
    }
}
