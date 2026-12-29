package org.ezbook.server.settings

import kotlinx.coroutines.runBlocking
import org.ezbook.server.analysis.PromptExamples
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiPromptTest : CoreTestBase() {
    @Test fun absentBlankAndCustomSettingsResolveAcrossAllPromptSlots() = runBlocking {
        val readers = mapOf(
            AiPrompt.BILL to SettingUtils::aiBillRecognitionPrompt,
            AiPrompt.ASSET to SettingUtils::aiAssetMappingPrompt,
            AiPrompt.CATEGORY to SettingUtils::aiCategoryRecognitionPrompt,
            AiPrompt.SUMMARY to SettingUtils::aiSummaryPrompt,
            AiPrompt.AGENT to SettingUtils::aiAgentExtraPrompt,
        )
        assertEquals(AiPrompt.entries.toSet(), readers.keys)
        for ((prompt, read) in readers) {
            assertEquals(prompt.defaultText, read())
            for (saved in listOf("", "  \t\n　", prompt.defaultText)) {
                db.settingDao().set(prompt.key, saved)
                assertEquals(prompt.defaultText, read())
            }
            val custom = "  自定义 ${prompt.name}\n"
            db.settingDao().set(prompt.key, custom)
            assertEquals(custom, read())
        }
    }

    @Test fun agentPreferencesHaveAnIndependentAppendOnlySlot() = runBlocking {
        val agent = AiPrompt.AGENT
        assertEquals("ai_agent_extra_prompt", agent.key)
        assertEquals("", agent.defaultText)
        assertEquals(listOf(agent), AiPrompt.entries.filter { it.appendOnly })
        val preference = "  先列结论\n    再列明细\n"
        SettingUtils.setAiAgentExtraPrompt(preference)
        assertEquals(preference, db.settingDao().query(agent.key)?.value)
        assertEquals(preference, SettingUtils.aiAgentExtraPrompt())
        SettingUtils.setAiAgentExtraPrompt(" \t　\n")
        assertEquals("", db.settingDao().query(agent.key)?.value)
        assertEquals("", SettingUtils.aiAgentExtraPrompt())
    }

    @Test fun samplesUseRealInputSectionsAndOnlySyntheticData() {
        val bill = PromptExamples.userInput(AiPrompt.BILL)
        assertTrue(listOf("Received At:", "Data Type: NOTICE", "Raw Data:", "Category Data:", "晴川咖啡").all { it in bill })
        val image = PromptExamples.userInput(AiPrompt.BILL, withImage = true)
        assertTrue("Data Type: OCR" in image && "OCR 辅助文本" in image)
        assertEquals(bill.substringAfter("Category Data:"), image.substringAfter("Category Data:"))
        val asset = PromptExamples.userInput(AiPrompt.ASSET)
        assertTrue(listOf("asset1", "asset2", "Assets Data:", "示例储蓄").all { it in asset })
        val category = PromptExamples.userInput(AiPrompt.CATEGORY)
        assertTrue(listOf("Top 10", "Current Order Details", "External Ledger Original Category", "Category Data").all { it in category })
        val history = category.substringAfter("highest confidence)\n").substringBefore("\nCurrent Order Details").lines()
        assertEquals(10, history.distinct().size)
        assertTrue(history.all { it.endsWith(" | 餐饮 - 咖啡") })
        assertTrue("\n餐饮 - 其他\nCategory Data\n" in category)
        val summary = PromptExamples.userInput(AiPrompt.SUMMARY)
        val data = com.google.gson.JsonParser.parseString(summary.substringAfter("结构化数据JSON：")).asJsonObject
        assertEquals(18.0, data["basicStats"].asJsonObject["totalExpense"].asDouble, 0.0)
        assertEquals("咖啡", data["expenseByCategory"].asJsonArray.single().asJsonObject["category"].asString)
        assertEquals("餐饮 - 咖啡", data["bills"].asJsonArray.single().asJsonObject["category"].asString)
        assertEquals("晴川咖啡", data["bills"].asJsonArray.single().asJsonObject["merchant"].asString)
        val agent = PromptExamples.userInput(AiPrompt.AGENT)
        assertTrue("本月" in agent && "上月" in agent && "支出" in agent)
    }
}
