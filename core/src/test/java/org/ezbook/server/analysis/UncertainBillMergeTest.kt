/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.SettingAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UncertainBillMergeTest : CoreTestBase() {
    private val pending = BillInfoModel(
        type = BillType.Income, time = 900_000, money = 25.0, app = "com.android.phone", channel = "短信",
        shopName = "银行提示", cateName = "其他", remark = "待确认", ruleName = "入账短信",
        accountNameFrom = "储蓄卡(5678)", flag = BillInfoModel.FLAG_UNCERTAIN or BillInfoModel.FLAG_NOT_BUDGET,
        categoryTrace = "uncertain",
    )
    private val payment = BillInfoModel(
        type = BillType.Transfer, time = 900_100, money = 25.0, app = "sample.pay", channel = "钱包",
        shopName = "示例钱包", shopItem = "提现", remark = "转到常用卡", bookName = "家庭",
        accountNameFrom = "余额(1234)", accountNameTo = "银行卡", auto = true, ruleName = "提现成功",
        tags = "日常", flag = BillInfoModel.FLAG_NOT_COUNT, categoryTrace = "transfer",
    )

    @Before fun configureDedup() = runBlocking<Unit> {
        SettingAPI.setBatch(mapOf(
            Setting.AUTO_GROUP to "true", Setting.AUTO_GROUP_TIME_THRESHOLD to "12",
            Setting.SETTING_ASSET_MANAGER to "true", Setting.AUTO_TRANSFER_RECOGNITION to "true",
            Setting.AUTO_TRANSFER_TIME_THRESHOLD to "120",
        ))
    }

    private suspend fun save(bill: BillInfoModel, categorize: suspend (BillInfoModel) -> Unit = {
        error("不应重跑分类")
    }) = BillManager(db).save(bill, AppDataModel().apply {
        app = bill.app
        data = bill.channel
        id = db.dataDao().insert(this)
        bill.appDataId = id
        match = true
    }, categorize)

    @Test fun compiledNoticesRerunRulesOnlyWhenTheDefinitiveSourceArrivesLast() = runBlocking {
        db.seedExpenseBook("家庭", "早餐", "购物", "其他")
        db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "false")
        suspend fun add(key: String, spec: LocalRuleSpec) {
            db.ruleDao().insert(RuleModel().apply {
                creator = "user"; enabled = true; autoRecord = spec.autoRecord
                app = spec.app; type = spec.type; name = spec.name; systemRuleName = key
                struct = LocalRuleCompiler.toStruct(spec, key)
                js = LocalRuleCompiler.compile(spec, key)
            })
        }
        add("bank_move", LocalRuleSpec(
            name = "银行动账", app = "sample.bank", action = "uncertain", billType = "Transfer",
            regex = "转出([0-9]+)", money = "$1", accountNameFrom = "借记卡5678",
        ))
        add("shop_pay", LocalRuleSpec(
            name = "付款", app = "sample.pay", autoRecord = true, shopName = "早点铺", shopItem = "豆浆",
            regex = "消费([0-9]+)", money = "$1", accountNameFrom = "银行卡",
        ))
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """
                if (window.channel.includes('sample.bank')) return {category:'早餐',remark:'双渠道核对'};
                return {category:'购物',remark:'支付通知'};
            """.trimIndent()
        })
        BillService(db).use { service ->
            suspend fun receive(pkg: String, notice: String) = service.analyze(
                AnalysisParams(pkg, "NOTICE", false, """{"text":"$notice"}"""), app,
            ).data!!
            val draft = receive("sample.bank", "转出18").billInfoModel
            assertTrue(draft.isUncertain())
            val confirmation = receive("sample.pay", "消费18")
            assertTrue(confirmation.resolvedUncertain)
            val resolved = confirmation.parentInfoModel!!
            assertEquals(draft.id, resolved.id)
            assertEquals(BillType.Expend, resolved.type)
            assertTrue(resolved.auto)
            assertFalse(resolved.isUncertain())
            assertEquals("早点铺", resolved.shopName)
            assertEquals("借记卡5678", resolved.accountNameFrom)
            assertEquals("早餐", resolved.cateName)
            assertEquals("双渠道核对", resolved.remark)
            assertEquals("rule", resolved.decisionTrace().method)

            val original = receive("sample.pay", "消费19").billInfoModel
            val supplement = receive("sample.bank", "转出19")
            assertFalse(supplement.resolvedUncertain)
            val late = supplement.parentInfoModel!!
            assertEquals(original.id, late.id)
            assertEquals("借记卡5678", late.accountNameFrom)
            assertEquals("购物", late.cateName)
            assertEquals("支付通知", late.remark)
            assertEquals(original.categoryTrace, late.categoryTrace)
        }
    }

    @Test fun incomingConfirmedPromotesItsOwnSourceAndTransfersOnlyTheIncomingCard() = runBlocking {
        val first = save(pending).billInfoModel
        var calls = 0
        val result = save(payment) {
            calls++
            assertFalse(it.isUncertain())
            assertEquals(payment.appDataId, it.appDataId)
            assertEquals(payment.remark, it.remark)
            assertEquals(payment.type, it.type)
            assertEquals(payment.shopName, it.shopName)
            assertEquals(payment.ruleName, it.ruleName)
            it.categoryTrace = "reclassified"
        }
        val parent = result.parentInfoModel!!
        assertEquals(1, calls)
        assertEquals(first.id, parent.id)
        assertEquals(payment.copy(
            id = first.id, channel = "钱包 短信", accountNameTo = "储蓄卡(5678)",
            rawAccountNameTo = "储蓄卡(5678)", flag = BillInfoModel.FLAG_NOT_COUNT or BillInfoModel.FLAG_NOT_BUDGET,
            categoryTrace = "reclassified",
        ), parent)
        assertEquals(parent, db.billInfoDao().queryId(first.id))
        val child = db.billInfoDao().queryGroup(first.id).single()
        assertEquals(result.billInfoModel, child)
        assertEquals(first.appDataId, child.appDataId)
        assertTrue(child.isUncertain())
        assertEquals("短信", db.dataDao().byId(child.appDataId)!!.data)
        assertEquals("钱包", db.dataDao().byId(parent.appDataId)!!.data)
        assertNull(DuplicateDetector.detect(child))
        assertNull(TransferRecognizer.recognize(child))
    }

    @Test fun sameDirectionDefinitiveFieldsReachClassificationWithoutSmsPlaceholders() = runBlocking {
        val first = save(pending.copy(type = BillType.Expend)).billInfoModel
        val original = payment.copy(
            type = BillType.Expend, shopItem = "午餐", cateName = "餐饮", remark = "交易备注",
            accountNameFrom = "银行卡", accountNameTo = "", fee = 0.5,
        )
        val result = save(original) {
            assertFalse(it.isUncertain())
            assertTrue(it.auto)
            assertEquals("家庭", it.bookName)
            assertEquals("餐饮", it.cateName)
            assertEquals("交易备注", it.remark)
            assertEquals("储蓄卡(5678)", it.accountNameFrom)
            it.cateName = "餐饮 - 午餐"
        }
        assertEquals(first.id, result.parentInfoModel!!.id)
        assertEquals("餐饮 - 午餐", db.billInfoDao().queryId(first.id)!!.cateName)
        assertEquals(0.5, db.billInfoDao().queryId(first.id)!!.fee, 0.0)
    }

    @Test fun laterUncertainOnlySuppliesMissingCardEvenAfterEditOrSync() = runBlocking {
        for ((index, state) in listOf(BillState.Wait2Edit, BillState.Edited, BillState.Synced).withIndex()) {
            val original = payment.copy(
                state = state, money = 30.0 + index, auto = false, accountNameTo = "储蓄卡",
                appDataId = 100L + index, syncError = "待核对",
            )
            original.id = db.billInfoDao().insert(original)
            val merged = save(pending.copy(money = original.money)).parentInfoModel!!
            assertEquals(original.copy(channel = "钱包 短信", rawAccountNameTo = "储蓄卡(5678)"), merged)
            assertEquals(merged, db.billInfoDao().queryId(original.id))
            assertTrue(db.billInfoDao().queryGroup(original.id).single().isUncertain())
        }
    }

    @Test fun uncertainTransferOnlyAddsCardEvidenceOnCorrectSideAndKeepsKnownAssets() = runBlocking {
        val unsureTransfer = payment.copy(
            auto = false, accountNameTo = "储蓄卡(5678)", flag = BillInfoModel.FLAG_UNCERTAIN,
        )
        val known = AssetsModel().apply { name = "日用账户" }
        for ((type, card) in listOf(BillType.Income to "储蓄卡(5678)", BillType.Expend to "余额(1234)")) {
            val parent = BillInfoModel(
                type = type, channel = "支付", accountNameFrom = known.name, shopName = "原商户",
                cateName = "原分类", remark = "原备注", ruleName = "原规则", appDataId = 88L,
            )
            val expected = parent.copy(channel = "支付 钱包", rawAccountNameFrom = card)
            BillMerger.mergeBillData(unsureTransfer, parent, listOf(known))
            assertEquals(expected, parent)
        }
        val split = unsureTransfer.copy(accountNameFrom = "", rawAccountNameFrom = "尾号1234")
        val incoming = BillInfoModel(type = BillType.Income)
        val outgoing = BillInfoModel(type = BillType.Expend)
        BillMerger.mergeBillData(split, incoming, emptyList())
        BillMerger.mergeBillData(split, outgoing, emptyList())
        assertEquals("储蓄卡(5678)", incoming.rawAccountNameFrom)
        assertEquals("", outgoing.accountNameFrom)
        assertEquals("尾号1234", outgoing.rawAccountNameFrom)
    }

    @Test fun singleCardTransferRejectsOtherCardsAndKeepsItsRawTailInEitherArrivalOrder() = runBlocking {
        val fromOnly = pending.copy(type = BillType.Transfer, accountNameFrom = "工资卡", rawAccountNameFrom = "尾号5678")
        val income = payment.copy(type = BillType.Income, accountNameFrom = "到账卡5678", accountNameTo = "")
        val draft = save(fromOnly).billInfoModel
        assertNull(DuplicateDetector.find(income.copy(accountNameFrom = "到账卡9999"), db))
        val received = save(income) {}.parentInfoModel!!
        assertEquals(draft.id, received.id)
        assertEquals(BillType.Income, received.type)
        assertFalse(received.isUncertain())
        assertEquals("尾号5678", received.rawAccountNameFrom)
        assertEquals("", received.rawAccountNameTo)

        val expense = payment.copy(type = BillType.Expend, money = 32.0, accountNameFrom = "消费卡1234", accountNameTo = "")
        val toOnly = pending.copy(type = BillType.Transfer, money = expense.money, accountNameFrom = "",
            accountNameTo = "日用卡", rawAccountNameTo = "尾号1234")
        val original = save(expense).billInfoModel
        assertNull(DuplicateDetector.find(toOnly.copy(rawAccountNameTo = "尾号9999"), db))
        val spent = save(toOnly).parentInfoModel!!
        assertEquals(original.id, spent.id)
        assertEquals(BillType.Expend, spent.type)
        assertFalse(spent.isUncertain())
        assertEquals("尾号1234", spent.rawAccountNameFrom)
        assertEquals("", spent.rawAccountNameTo)
    }

    @Test fun unresolvedReceiptsNeverBecomeATransferAndOnlyGroupInTheSameDirection() = runBlocking {
        val first = save(pending).billInfoModel
        val second = pending.copy(id = 0, app = "sample.other", channel = "通知", time = first.time + 10)
        val merged = save(second).parentInfoModel!!
        assertTrue(merged.isUncertain())
        assertFalse(merged.auto)
        assertEquals(BillType.Income, merged.type)
        val opposite = pending.copy(
            id = 0, app = "sample.out", type = BillType.Expend, channel = "支出", accountNameFrom = "另一卡(1234)",
        )
        assertNull(TransferRecognizer.recognize(opposite))
        val out = save(opposite)
        assertNull(out.parentInfoModel)
        TransferRecognizer.process(out.billInfoModel, merged)
        assertEquals(merged, db.billInfoDao().queryId(merged.id))
        assertEquals(-1L, db.billInfoDao().queryId(out.billInfoModel.id)!!.groupId)
        assertNull(TransferRecognizer.recognize(opposite.copy(flag = 0, id = 0)))
    }

    @Test fun smsWindowWorksInBothOrdersWithoutRelaxingNormalWindows() = runBlocking {
        val dao = db.billInfoDao()
        val threshold = DuplicateDetector.SMS_WINDOW
        val first = dao.insert(pending)
        assertEquals(first, DuplicateDetector.find(payment.copy(time = pending.time + threshold), db)!!.id)
        assertNull(DuplicateDetector.find(payment.copy(time = pending.time + threshold + 1), db))
        val second = dao.insert(payment.copy(money = 60.0))
        val late = pending.copy(money = 60.0, time = payment.time + threshold)
        assertEquals(second, DuplicateDetector.find(late, db)!!.id)
        val normal = late.copy(app = "sample.bank", channel = "通知")
        assertNull(DuplicateDetector.find(normal.copy(time = payment.time + 12_001), db))
        assertEquals(second, DuplicateDetector.find(normal.copy(time = payment.time + 12_000), db)!!.id)
    }

    @Test fun explicitGroupingCannotReuseAChildOrDisplaceLockedOrRefundLinkedParents() = runBlocking {
        val dao = db.billInfoDao()
        pending.id = dao.insert(pending)
        payment.id = dao.insert(payment)
        val before = payment.copy()
        assertEquals(pending.id, DuplicateDetector.detect(payment)!!.id)
        assertTrue(dao.queryId(payment.id)!!.isChild())
        assertNull(DuplicateDetector.detect(before))
        assertFalse(dao.queryId(pending.id)!!.isUncertain())
        val unrelated = before.copy(id = 0, type = BillType.Expend, channel = "其他支付", accountNameTo = "")
        unrelated.id = dao.insert(unrelated)
        TransferRecognizer.process(before, unrelated)
        assertEquals(unrelated, dao.queryId(unrelated.id))
        assertEquals(pending.id, dao.queryId(before.id)!!.groupId)

        dao.insert(pending.copy(id = 0, money = 40.0, state = BillState.Synced))
        assertNull(DuplicateDetector.find(before.copy(id = 0, money = 40.0), db))
        val refund = before.copy(id = 0, money = 50.0, type = BillType.IncomeRefund, accountNameFrom = "卡5678")
        refund.id = dao.insert(refund)
        val late = pending.copy(id = 0, money = refund.money)
        assertEquals(refund.id, DuplicateDetector.find(late, db)!!.id)
        db.refundMatchDao().insert(RefundMatchModel(localBillId = refund.id, status = "confirmed"))
        assertNull(DuplicateDetector.find(late, db))
        assertEquals(refund, dao.queryId(refund.id))
    }
}
