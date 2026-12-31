/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Test

class CategoryEngineTest : CoreTestBase() {
    private suspend fun analyze(type: DataType): BillInfoModel {
        db.ruleDao().insert(RuleModel().apply {
            app = "sample.pay"
            this.type = type.name
            systemRuleName = "sample_${type.name}"
            creator = "system"
            enabled = true
            name = "合成付款"
            js = """var $systemRuleName={get:function(){
                return {money:18,type:'Expend',shopName:'巷口食堂',shopItem:'午餐',remark:'原备注',cateName:'交通'};
            }};"""
        })
        return BillService(db).use { service ->
            service.analyze(AnalysisParams("sample.pay", type.name, true, """{"text":"示例付款"}"""), app)
                .data!!.billInfoModel
        }
    }

    @Test fun allLocalSourcesContinuePastAnInvalidMappedRuleAndKeepRememberedDetails() = runBlocking {
        db.seedExpenseBook("日常", "交通", "其他")
        db.seedExpenseBook("工作", "餐饮 - 午餐", "其他")
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply {
            js = """return {book:'工作',category:'打车',remark:'工作餐',tags:['公司','午间']};"""
        })
        db.settingDao().set(Setting.JS_CATEGORY, """var category={get:function(m,t,shop,item){
            if(shop==='巷口食堂' && item==='午餐') return {category:'工作餐'};
        }};""")
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "打车"; mapName = "交通" })
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "工作餐"; mapName = "餐饮 - 午餐" })
        for (type in DataType.entries) {
            val bill = analyze(type)
            assertEquals("工作", bill.bookName)
            assertEquals("餐饮 - 午餐", bill.cateName)
            assertEquals("工作餐", bill.remark)
            assertEquals(listOf("公司", "午间"), bill.getTagList())
            val trace = bill.decisionTrace()
            assertEquals("cloud_rule", trace.method)
            assertEquals("工作餐", trace.mappedFrom)
            assertEquals(bill.cateName, trace.mappedTo)
        }
    }

    @Test fun validUserRuleBeatsCloudAndInvalidCandidatesDoNotEscapeTheCatalog() = runBlocking {
        db.seedExpenseBook("日常", "餐饮", "交通", "其他")
        db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "false")
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply { js = "return {category:'餐饮'};" })
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'交通'};}};")
        val ruled = analyze(DataType.NOTICE)
        assertEquals("餐饮", ruled.cateName)
        assertEquals("rule", ruled.decisionTrace().method)
        db.categoryRuleDao().insertExact(CategoryRuleModel().apply { sort = -1; js = "return {category:'其它'};" })
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'已删除'};}};")
        val fallback = analyze(DataType.DATA)
        assertEquals("其他", fallback.cateName)
        assertEquals("fallback", fallback.decisionTrace().method)
    }

    @Test fun oldTraceReadsWithoutInventingAnArbitration() {
        val old = BillInfoModel(categoryTrace = """{"method":"mapping","mappedFrom":"早饭","result":"早餐"}""")
        val trace = old.decisionTrace()
        assertEquals("mapping", trace.method)
        assertEquals("早饭", trace.mappedFrom)
        assertEquals("早餐", trace.result)
        assertEquals("", trace.localCategory)
        assertEquals("", trace.yimuCategory)
    }
}
