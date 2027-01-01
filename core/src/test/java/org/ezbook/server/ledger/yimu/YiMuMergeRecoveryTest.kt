/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuMergeRecoveryTest : CoreTestBase() {
    @Test fun bufferRetryAfterTagFailureOnlySendsTheOutstandingDelta() = runBlocking<Unit> {
        db.seedExpenseBook("家庭", "餐饮 - 早餐", "其他")
        val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "801", type = "expense",
            time = parseTime("2026-06-02 08:30")!!, money = 10.0, account = "示例银行(1234)",
            bookName = "家庭", category = "其他", tagsJson = """["原单"]""", remark = "保留原备注")
        val bills = db.billInfoDao()
        val sms = BillInfoModel(type = BillType.Expend, money = remote.money, time = remote.time,
            app = "com.android.phone", channel = "短信", accountNameFrom = remote.account,
            auto = true, state = BillState.Edited, shopName = "财付通", bookName = remote.bookName, tags = "本地")
        val parent = sms.copy(id = bills.insert(sms))
        val child = bills.insert(sms.copy(groupId = parent.id, app = "com.tencent.mm", channel = "微信",
            shopName = "示例餐厅", accountNameFrom = "微信支付"))
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """if (window.channel.includes('短信') && shopName === '示例餐厅')
                return {category:'餐饮 - 早餐', tags:['早餐','原单'], remark:'规则备注'};"""
        })

        FakeYiMuMcpServer().use { server ->
            val config = server.config()
            server.respond = { tool, _ ->
                when (tool) {
                    "query_bills" -> remote.queryResponse()
                    "set_bill_tags" -> """{"success":false,"message":"尚未开启标签写入"}"""
                    else -> null
                }
            }
            val first = YiMuAdapter { config }.syncBill(parent, LedgerSyncOptions()) { error("unexpected URI") }
            assertTrue(first.duplicateSuspected)
            val pending = YiMuMcpAPI.pendingReviews().single()
            assertEquals("duplicate_suspected", pending.reviewState)
            assertEquals("餐饮 - 早餐", pending.path())
            assertEquals(setOf("id", "category", "sub_category"), server.last("update_bill").keySet())
            assertEquals(listOf("原单"), pending.tagNames())
            assertEquals(BillState.Edited, bills.queryId(parent.id)!!.state)
            assertTrue(db.mcpWriteAuditDao().activeForBill(parent.id).isEmpty())

            // 用户在一木新增了标签。重试必须回读，不能用过期镜像覆盖，也不能重复写分类。
            server.respond = { tool, _ -> if (tool == "query_bills")
                pending.copy(tagsJson = """["原单","手动"]""").queryResponse() else null }
            assertEquals(AutoMergeSummary(1, 0), YiMuMcpAPI.autoMergeDuplicates(config))
            assertEquals(listOf("query_bills", "query_bills", "update_bill", "set_bill_tags", "query_bills", "query_bills", "set_bill_tags"),
                server.calls.map { it.first })
            val tags = server.last("set_bill_tags")
            assertEquals(setOf("本地", "早餐"), tags["add"].asJsonArray.map { it.asString }.toSet())
            assertTrue(tags["remove"].asJsonArray.none())
            val done = db.externalBillDao().byId(pending.id)!!
            assertEquals(setOf("原单", "手动", "本地", "早餐"), done.tagNames().toSet())
            assertEquals(remote.remark, done.remark)
            assertEquals("applied", done.reviewState)
            assertEquals(setOf("appDataId", "categoryTrace", "mergeAudit"), done.reviewData().keySet())
            assertEquals(pending.reviewSourceId(), done.reviewSourceId())
            assertEquals("rule", done.reviewTrace()?.method)
            val winner = done.reviewData()["mergeAudit"].asJsonObject["winnerSnapshot"].asJsonObject
            assertEquals(done.path(), winner.str("cateName"))
            assertEquals("link", db.mcpWriteAuditDao().activeForBill(parent.id).single().action)
            for (id in listOf(parent.id, child)) assertEquals(BillState.Synced, bills.queryId(id)!!.state)
        }
    }
}
