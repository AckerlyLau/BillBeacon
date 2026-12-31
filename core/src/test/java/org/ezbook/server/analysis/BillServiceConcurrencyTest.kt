/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BillServiceConcurrencyTest : CoreTestBase() {
    private val time = System.currentTimeMillis()
    private val original = BillInfoModel(
        type = BillType.Expend, money = 18.0, time = time, bookName = "日常",
        app = "sample.bank", channel = "银行", shopName = "微信支付", remark = "首条通知",
    )

    @Before fun setup() = runBlocking<Unit> {
        db.seedExpenseBook("日常", "早餐", "购物", "其他")
        db.settingDao().set(Setting.AUTO_GROUP, "true")
        db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "false")
        db.ruleDao().insert(RuleModel().apply {
            app = "sample.notice"
            type = "NOTICE"
            creator = "system"
            name = "合成通知"
            enabled = true
            autoRecord = true
            systemRuleName = "sample_rule"
            js = "var sample_rule = {get: function(data) { return JSON.parse(data); }};"
        })
        // 单侧直接命中。拼接了两个渠道的父单没有分类规则，才进入 AI 兜底。
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """if (!window.channel.includes(' ')) return {category:'早餐'};"""
        })
    }

    private suspend fun record(channel: String, money: Int = 18): BillResultModel {
        val raw = """{"money":$money,"time":$time,"type":"Expend","channel":"$channel","shopName":"合成食堂"}"""
        return BillService(db).use { service ->
            service.analyze(AnalysisParams("sample.notice", "NOTICE", false, raw), app).data!!
        }
    }

    /** 在真实分类请求抵达回环服务后暂停响应，观测另一条识账及数据库读写能否完成。 */
    private suspend fun whileClassifying(changeParent: suspend (BillInfoModel) -> Unit) = coroutineScope {
        val dao = db.billInfoDao()
        original.id = dao.insert(original)
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        MockWebServer().use { ai ->
            ai.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.complete(Unit)
                    check(release.await(20, TimeUnit.SECONDS))
                    return MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"choices":[{"message":{"role":"assistant","content":"购物"}}]}""")
                }
            }
            ai.start()
            db.settingDao().apply {
                set(Setting.FEATURE_AI_AVAILABLE, "true")
                set(Setting.AI_CATEGORY_RECOGNITION, "true")
                set(Setting.API_PROVIDER, "ChatGPT")
                set(Setting.API_URI, ai.url("/v1").toString())
                set(Setting.API_MODEL, "test")
            }
            val merging = async(Dispatchers.IO) { record("微信") }
            try {
                withTimeout(10_000) {
                    arrived.await()
                    assertEquals(original, dao.queryId(original.id))
                    assertTrue(dao.queryGroup(original.id).isEmpty())
                    assertEquals(listOf(original), dao.getBillsByTimeRange(0, Long.MAX_VALUE))
                    changeParent(original)
                }
            } finally {
                release.countDown()
            }
            val result = merging.await()
            assertNull(result.parentInfoModel)
            val independent = result.billInfoModel
            assertEquals(-1L, independent.groupId)
            assertEquals(BillState.Wait2Edit, independent.state)
            assertFalse(independent.auto)
            assertEquals("早餐", independent.cateName)
            assertEquals("微信", independent.channel)
            assertEquals("通知·合成通知", independent.ruleName)
            assertEquals(independent, dao.queryId(independent.id))
            assertTrue(dao.queryGroup(original.id).isEmpty())
            assertTrue(db.dataDao().byId(independent.appDataId)!!.match)
            assertEquals(1, ai.requestCount)
        }
    }

    @Test fun lateAiDoesNotBlockUnrelatedPaymentsOrOverwriteAnEditedParent() = runBlocking {
        val dao = db.billInfoDao()
        whileClassifying { parent ->
            val other = record("钱包", 32)
            assertNull(other.parentInfoModel)
            assertEquals(other.billInfoModel, dao.queryId(other.billInfoModel.id))
            dao.update(parent.copy(state = BillState.Edited, remark = "手动保留"))
        }
        assertEquals(original.copy(state = BillState.Edited, remark = "手动保留"), dao.queryId(original.id))
        assertEquals(3, dao.getBillsByTimeRange(0, Long.MAX_VALUE).size)
    }

    @Test fun deletingParentWhileAiIsPendingLeavesAnIndependentBill() = runBlocking {
        whileClassifying { db.billInfoDao().deleteId(it.id) }
        assertNull(db.billInfoDao().queryId(original.id))
        assertEquals(1, db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).size)
    }

    @Test fun simultaneouslyArrivingChannelsFormOneGroup() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val tasks = listOf("支付", "银行").map { channel ->
            async(Dispatchers.IO) {
                start.await()
                record(channel)
            }
        }
        start.complete(Unit)
        val results = tasks.awaitAll()
        val parent = db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).single()
        val child = db.billInfoDao().queryGroup(parent.id).single()
        assertEquals(setOf("支付", "银行"), parent.channel.split(" ").toSet())
        assertEquals(parent.id, results.single { it.parentInfoModel == null }.billInfoModel.id)
        assertEquals(parent, results.single { it.parentInfoModel != null }.parentInfoModel)
        assertEquals(child, results.single { it.parentInfoModel != null }.billInfoModel)
        assertEquals(BillState.Edited, child.state)
        assertEquals(2, setOf(parent.appDataId, child.appDataId).size)
    }

    @Test fun transferCommitsNormalizedAccountsWithoutChangingTheChildDirection() = runBlocking {
        db.settingDao().set(Setting.SETTING_ASSET_MANAGER, "true")
        db.settingDao().set(Setting.AUTO_TRANSFER_RECOGNITION, "true")
        original.accountNameFrom = "储蓄卡"
        original.id = db.billInfoDao().insert(original)
        val raw = """{"money":18,"time":$time,"type":"Income","channel":"钱包","accountNameFrom":"零钱"}"""
        val result = BillService(db).use {
            it.analyze(AnalysisParams("sample.notice", "NOTICE", false, raw), app).data!!
        }
        val parent = db.billInfoDao().queryId(original.id)!!
        val child = db.billInfoDao().queryGroup(original.id).single()
        assertEquals(result.parentInfoModel, parent)
        assertEquals(result.billInfoModel, child)
        assertEquals(BillType.Transfer, parent.type)
        assertEquals("储蓄卡", parent.accountNameFrom)
        assertEquals("零钱", parent.accountNameTo)
        assertEquals("", parent.cateName)
        assertEquals(BillType.Income, child.type)
        assertEquals("", child.accountNameFrom)
        assertEquals("零钱", child.rawAccountNameTo)
    }

    @Test fun failedChildInsertRollsBackParentAndSourceMatchAtomically() = runBlocking {
        val dao = db.billInfoDao()
        original.id = dao.insert(original)
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_child BEFORE INSERT ON BillInfoModel
            WHEN NEW.groupId > 0 BEGIN SELECT RAISE(ABORT, 'reject child'); END
        """.trimIndent())
        assertTrue(runCatching { record("支付") }.isFailure)
        assertEquals(original, dao.queryId(original.id))
        assertTrue(dao.queryGroup(original.id).isEmpty())
        assertFalse(db.dataDao().load(1, 0, "", null, null, null).single().match)
    }
}
