/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OcrBillServiceTest : CoreTestBase() {
    @Test fun ocrUsesLocalRulesWithoutAiAndKeepsUnconvertedForeignMoney() = runBlocking<Unit> {
        db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "true")
        db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "false")
        db.settingDao().set(Setting.AI_BILL_RECOGNITION, "false")
        db.settingDao().set(Setting.SETTING_CURRENCY_MANAGER, "false")
        db.settingDao().set(Setting.SETTING_BASE_CURRENCY, "CNY")
        db.ruleDao().insert(RuleModel().apply {
            app = "test.pay"; type = "OCR"; name = "测试支付"; systemRuleName = "test_receipt"
            js = "/*RULE_MARK*/"; creator = "system"; enabled = true
        })
        val js = object : JsExecutor() {
            override suspend fun run(code: String, data: String) =
                if ("RULE_MARK" in code && "已支付" in data)
                    """{"type":"Expend","money":12,"currency":" usd ","time":${System.currentTimeMillis()}}"""
                else ""
        }
        BillService(db, jsExecutor = js).use { service ->
            val input = AnalysisParams("test.pay", "OCR", false, "已支付 12")
            val recognized = service.analyze(input, app).data!!.billInfoModel
            val money = JsonParser.parseString(recognized.currency).asJsonObject
            assertEquals("USD", money["code"].asString)
            assertEquals(0.0, money["rate"].asDouble, 0.0)
            val missed = service.analyze(input.copy(data = "未匹配", manual = true), app)
            assertNull(missed.data)
            assertEquals("未分析到有效账单。", missed.msg)
        }
    }
}
