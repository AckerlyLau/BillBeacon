/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import kotlinx.coroutines.runBlocking
import org.ezbook.server.analysis.CategoryEngine
import org.ezbook.server.analysis.CategoryRuleEvaluator
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.ledger.yimu.reviewRules
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 用同一份目录和 QuickJS 规则对比真实识账、单侧复核和助手试跑。 */
class DryRunAlignmentTest : CoreTestBase() {
    private val evaluator = DryRunEvaluator()
    private val now = System.currentTimeMillis()
    private val bill = BillInfoModel(
        bookName = "日常", shopName = "园区-咖啡 18元", type = BillType.Expend,
        channel = "支付通知", time = now, money = 18.0, cateName = "其他",
    )
    private val mirror = ExternalBillModel(
        source = "yimu_mcp", remoteId = "sample", type = "expense", time = now,
        bookName = "日常", category = "其他", money = 18.0, remark = "  园区-咖啡 18元  ",
    )

    @Before fun seed() = runBlocking {
        db.seedDirectory()
        db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "家庭")
    }

    private suspend fun addRule(text: String) {
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply { js = text })
    }

    private suspend fun classify(row: BillInfoModel) = JsExecutor().use { js ->
        CategoryEngine.load(CategoryRuleEvaluator(db, js), allowAi = false)
            .classify(row, DataType.NOTICE)
    }

    @Test fun mirrorUsesTrimmedVerbatimNoteAndLinkedSourcesKeepTheirEmptyItem() = runBlocking {
        addRule("""
            if (shopName === '园区-咖啡 18元' && !window.channel) return {category:'餐饮'};
            if (shopItem) return {category:'餐饮 - 饮品'};
        """.trimIndent())
        val remote = reviewRules(mirror, allowAi = false)
        assertEquals("餐饮", remote.category)
        val linked = mirror.sample(bill.copy(id = 1, shopName = "合成商户"))
        assertEquals("", linked.bill.shopItem)
        assertEquals(listOf(remote.category, null, null),
            evaluator.predictions(db, listOf(mirror.sample(), Sample(bill), linked)))
    }

    @Test fun linkedMerchantAndItemUseLocalNormalizationWhileRemoteNoteStaysVerbatim() = runBlocking {
        val local = bill.copy(id = 7, shopName = "美团-外卖", shopItem = "园区-咖啡 18元")
        val row = mirror.copy(remark = " 美团-外卖 ")
        addRule("""
            if (shopName === '美团-外卖') return {category:'餐饮'};
            if (shopName === '美团 外卖' && shopItem === '园区 咖啡') return {category:'餐饮 - 饮品'};
        """.trimIndent())
        val actual = classify(local)
        assertEquals("餐饮 - 饮品", actual.category)
        assertEquals("餐饮", reviewRules(row, allowAi = false).category)
        assertEquals(listOf(actual.category, actual.category, "餐饮"),
            evaluator.predictions(db, listOf(Sample(local), row.sample(local), row.sample())))
    }

    @Test fun localInputAndOriginalBookMatchProductionDespiteAnImplicitRuleBook() = runBlocking {
        db.seedExpenseBook("默认账本", "交通")
        addRule("""
            if (shopName === '园区 咖啡' && window.channel === '支付通知' && !shopItem)
                return {book:'默认账本', category:'饮品'};
        """.trimIndent())
        val actual = classify(bill)
        assertEquals("日常", actual.book)
        assertEquals("餐饮 - 饮品", actual.category)
        assertEquals(listOf(actual.category), evaluator.predictions(db, listOf(Sample(bill))))
    }

    @Test fun cloudReceivesRawNameAfterInvalidLocalMatchAndWorksWithoutLocalRules() = runBlocking {
        db.seedExpenseBook("工作", "交通")
        db.settingDao().set(Setting.JS_CATEGORY, """
            var category = {get:function(money,type,name,item) {
                if (name === '园区-咖啡 18元' && !item) return {category:'餐费'};
            }};
        """.trimIndent())
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "餐费"; mapName = "餐饮" })
        val samples = listOf(Sample(bill))
        assertEquals(listOf("餐饮"), evaluator.predictions(db, samples))
        addRule("return {category:'交通'};")
        val actual = classify(bill)
        assertEquals("cloud_rule", actual.trace.method)
        assertEquals("餐饮", actual.category)
        assertEquals(listOf(actual.category), evaluator.predictions(db, samples))
        db.billInfoDao().insert(bill)
        val plan = RuleChangeValidator(db, evaluator).propose("午餐细分", listOf(
            mapOp("餐费").apply { addProperty("mapName", "餐饮 - 饮品") },
        ))
        val sample = plan.changes.single().impact.samples.single()
        assertEquals("日常 / 餐饮", sample.before)
        assertEquals("日常 / 餐饮 - 饮品", sample.after)
        db.settingDao().set(Setting.JS_CATEGORY, "")
        assertEquals(listOf<String?>(null), evaluator.predictions(db, samples))
    }

    @Test fun aCloudFallbackCannotMaskNewMappingsAgainstTheWrongDirectory() = runBlocking {
        db.billInfoDao().insert(bill)
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'餐饮'};}};")
        addRule("return {category:'餐费'};")
        val wrong = mapOp("餐费").apply { addProperty("mapName", "工资") }
        val failure = runCatching { RuleChangeValidator(db, evaluator).propose("映射", listOf(wrong)) }
        assertEquals("mapName", (failure.exceptionOrNull() as RuleValidationError).field)
        assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
    }

    @Test fun transferSkipsCategoriesButHonorsAssetManagementOnBothSides() = runBlocking {
        val transfer = bill.copy(type = BillType.Transfer, accountNameFrom = "尾号", cateName = "原分类")
        db.billInfoDao().insert(transfer)
        addRule("return {category:'餐饮'};")
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'餐饮'};}};")
        assertEquals(listOf<String?>(null), evaluator.predictions(db, listOf(Sample(transfer))))
        val validator = RuleChangeValidator(db, evaluator)
        db.settingDao().set(Setting.SETTING_ASSET_MANAGER, "false")
        val disabled = validator.propose("分类和账户", listOf(mapOp(), assetOp()))
        assertTrue(disabled.changes.all { it.impact.hits == 0 && it.impact.changed == 0 })
        db.settingDao().set(Setting.SETTING_ASSET_MANAGER, "true")
        val enabled = validator.propose("账户", listOf(assetOp())).changes.single().impact
        assertEquals(1, enabled.hits)
        assertEquals("现金", enabled.samples.single().after)
        assertEquals(0, enabled.categoryChanges)
        assertTrue(db.assetsMapDao().list().isEmpty())
    }
}
