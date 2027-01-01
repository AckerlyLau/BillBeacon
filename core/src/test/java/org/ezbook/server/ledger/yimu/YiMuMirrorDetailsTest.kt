/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.currency.CurrencyService
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import org.ezbook.server.tools.parseTime

class YiMuMirrorDetailsTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 08:00")!!
    private val input = BillInput("expense", 12.0, time, "餐饮", notBudget = true, location = "示例甲", currency = "USD")

    private suspend fun mirror(id: String) = db.externalBillDao().find("yimu_mcp", id)!!

    @Test fun pullFollowsSparseRemoteOmissionsAndExplicitUpdates() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val pipeline = YiMuReviewPipeline(client) { ReviewSuggestion() }
            val puller = YiMuBillPuller(client, pipeline) { time + 60_000 }
            suspend fun pull(amount: Int, vararg details: Pair<String, Any?>): BillInput {
                val row = args("id" to 400, "type" to "expense", "time" to time, "amount" to amount,
                    "category" to "餐饮", *details)
                fake.nextToolResponse = args("bills" to listOf(row)).toString()
                assertEquals(1, puller.pullAndReview(days = 1).processed)
                return mirror("400").asInput()
            }
            val initial = pull(12, "not_into_budget" to true, "location" to "示例甲", "currency" to "USD")
            assertEquals(input, initial)
            // 真机一木在取消不计预算、清空地点或切回本位币时会直接省略对应键，拉取应同步清除旧值。
            assertEquals(initial.copy(amount = 13.0, notBudget = false, location = "", currency = ""), pull(13))
            val updated = pull(14, "not_into_budget" to true, "location" to "示例乙", "currency" to "EUR")
            assertEquals(initial.copy(amount = 14.0, notBudget = true, location = "示例乙", currency = "EUR"), updated)
            val cleared = pull(15, "not_into_budget" to false, "location" to "", "currency" to "")
            assertEquals(initial.copy(amount = 15.0, notBudget = false, location = "", currency = ""), cleared)
            assertEquals(listOf("query_bills"), fake.calls.map { it.first }.distinct())
        }
    }

    @Test fun addBatchUpdateAndTagKeepLocalDetailsOutOfWireArguments() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val local = input.copy(excluded = true)
            val sent = input.copy(notBudget = false, location = "", currency = "")
            val id = client.addBill(local).remoteId
            assertEquals(sent, mirror(id).asInput())
            val ids = client.addBills(listOf(local.copy(amount = 7.0), input)).remoteIds
            assertEquals(listOf(sent.copy(amount = 7.0), sent), ids.map { mirror(it).asInput() })

            // 实际拉到的只读状态不能随编辑器默认值清空。分类和标签先后单独确认。
            val known = mirror(id).copy(isExcluded = true, isNotBudget = true, isReimburse = true,
                location = input.location, currency = input.currency, refundedAmount = 1.25)
            db.externalBillDao().upsert(known)
            val edit = sent.copy(category = "交通", tags = listOf("示例"))
            client.updateLinkedBill(id, 0, edit, assetEnabled = true)
            assertEquals(local.copy(category = "交通", tags = edit.tags), mirror(id).asInput())
            client.updateLinkedBill(id, 0, edit.copy(tags = emptyList()), assetEnabled = true)
            assertEquals(local.copy(category = "交通"), mirror(id).asInput())
            assertTrue(mirror(id).isReimburse)
            assertEquals(1.25, mirror(id).refundedAmount, 0.0)
            assertEquals(setOf("id", "category"), fake.last("update_bill").keySet())
            assertEquals(2, fake.calls.count { it.first == "set_bill_tags" })
            val forbidden = setOf("is_excluded", "is_reimburse", "not_into_total", "not_into_budget", "is_not_budget", "isNotBudget", "notIntoBudget", "location", "currency")
            for ((tool, params) in fake.calls) {
                val requests = if (tool == "add_bills") params.items("bills") else listOf(params)
                for (request in requests) assertTrue(request.asJsonObject.keySet().none { it in forbidden })
            }
        }
    }

    @Test fun onlyReportedStatusIsStoredOnAddAndGenericPreviewCannotOverrideIt() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            fake.nextToolResponse = """
                {"bill_id":401,"after":{"not_into_total":true,"not_into_budget":true,
                    "is_reimburse":true,"location":"东区","refunded_amount":2.25}}
            """
            val id = client.addBill(input.copy(notBudget = false)).remoteId
            val row = mirror(id)
            assertTrue(row.isExcluded && row.isNotBudget && row.isReimburse)
            assertEquals("东区", row.location)
            assertEquals(2.25, row.refundedAmount, 0.0)
            val patch = BillPatch(remark = "已更正", excluded = false, reimburse = false)
            val edited = row.copy(remark = "已更正").withFingerprint()
            client.updateBill(id, patch, 0, edited.copy(isExcluded = false, isReimburse = false))
            assertEquals(setOf("id", "remark"), fake.last("update_bill").keySet())
            assertEquals(edited, mirror(id))
        }
    }

    @Test fun foreignCategoryEditNeverRequiresOrFabricatesAnExchangeRate() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            fake.nextToolResponse = """
                {"bills":[{"id":401,"time":"2026-06-02 08:00","amount":12,"type":"expense","category":"餐饮",
                "not_into_budget":true,"location":"示例甲","currency":"USD"}]}
            """
            val original = client.readOne("401")
            db.externalBillDao().insert(original)
            val edit = original.toDisplayBill().copy(cateName = "交通", tags = "示例")
            assertTrue(YiMuMcpAPI.updateRemoteBill(fake.config(), "401", edit, emptyList()).success)
            assertEquals(setOf("id", "category"), fake.last("update_bill").keySet())
            assertEquals(input.copy(category = "交通", tags = listOf("示例")), mirror("401").asInput())
            val changed = edit.copy(money = 15.0)
            db.settingDao().set(Setting.SETTING_CURRENCY_MANAGER, "true")
            db.settingDao().set("currency_rates_CNY",
                """{"baseCurrency":"CNY","day":"${LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"USD":7.2}}""")
            fake.refundOrigin = mirror("401")
            assertTrue(YiMuMcpAPI.updateRemoteBill(fake.config(), "401", changed, listOf("示例"), initialBill = edit).success)
            assertEquals(args("id" to 401, "amount" to 15.0), fake.last("update_bill"))
            assertEquals(15.0, mirror("401").money, 0.0)
            assertEquals("USD", mirror("401").currency)
            assertEquals(listOf("query_bills", "update_bill", "set_bill_tags", "query_bills", "update_bill"),
                fake.calls.map { it.first })
        }
    }

    @Test fun retryAfterEnablingCurrencyRepairsOnlyTheRateAndSendsTheConvertedAmountOnce() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        db.settingDao().set("currency_rates_CNY",
            """{"baseCurrency":"CNY","day":"${LocalDate.now()}","updatedAt":$now,"rates":{"USD":7.2}}""")
        val bill = BillInfoModel(type = BillType.Expend, money = 3.0, time = time, cateName = "餐饮",
            currency = CurrencyModel("USD", "CNY", 0.0).toJson(), categoryTrace = """{"method":"rule"}""")
        bill.id = db.billInfoDao().insert(bill)
        val initial = bill.copy()
        FakeYiMuMcpServer().use { fake ->
            val adapter = YiMuAdapter { fake.config() }
            val options = LedgerSyncOptions(skipDuplicateCheck = true)
            suspend fun sync() = adapter.syncBill(bill, options) { error("unexpected URI") }
            assertEquals(CurrencyService.MISSING_RATE, sync().reason)
            assertEquals(initial, db.billInfoDao().queryId(bill.id))
            assertTrue(fake.methods.isEmpty())
            db.settingDao().set(Setting.SETTING_CURRENCY_MANAGER, "true")
            assertTrue(sync().success)
            assertEquals(7.2, bill.currencyModel().rate, 0.0)
            assertEquals(initial.copy(currency = CurrencyModel("USD", "CNY", 7.2, now).toJson()),
                db.billInfoDao().queryId(bill.id))
            assertEquals(listOf("add_bill"), fake.calls.map { it.first })
            assertEquals(21.6, fake.last("add_bill").number("amount"), 0.0)
        }
    }

    @Test fun adapterKeepsBudgetFlagLocalAndRequiresRealRateForForeignAmount() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val adapter = YiMuAdapter { fake.config() }
            val bill = BillInfoModel(type = BillType.Expend, money = 3.0, time = time, currency = "USD",
                cateName = "餐饮", flag = BillInfoModel.FLAG_NOT_BUDGET)
            val options = LedgerSyncOptions(skipDuplicateCheck = true)
            assertFalse(adapter.syncBill(bill, options) { error("unexpected URI") }.success)
            assertTrue(fake.calls.isEmpty())
            val rated = bill.copy(currency = CurrencyModel("USD", "CNY", 7.0).toJson())
            assertEquals("USD", rated.asInput().currency)
            assertTrue(rated.asInput().notBudget)
            val result = adapter.syncBill(rated, options) { error("unexpected URI") }
            assertTrue(result.success)
            val row = mirror(result.remoteId)
            assertFalse(row.isNotBudget)
            assertTrue(rated.hasFlag(BillInfoModel.FLAG_NOT_BUDGET))
            assertFalse(row.isExcluded)
            assertEquals(21.0, row.money, 0.0)
            assertTrue(row.currency.isEmpty())
            assertEquals(21.0, fake.last("add_bill").number("amount"), 0.0)
            assertFalse(fake.last("add_bill").has("currency"))
            val transfer = bill.copy(type = BillType.Transfer, currency = "", accountNameFrom = "账户甲", accountNameTo = "账户乙")
            val sent = adapter.syncBill(transfer, options) { error("unexpected URI") }
            assertTrue(sent.success)
            assertFalse(mirror(sent.remoteId).isNotBudget)
            assertTrue(transfer.hasFlag(BillInfoModel.FLAG_NOT_BUDGET))
            assertFalse(fake.last("add_transfer").has("not_into_budget"))
        }
    }
}
