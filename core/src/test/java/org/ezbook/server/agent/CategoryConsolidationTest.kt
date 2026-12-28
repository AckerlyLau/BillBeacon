package org.ezbook.server.agent

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class CategoryConsolidationTest : CoreTestBase() {
    @Test fun previewIncludesDisabledAndRememberedRulesAndOnlyConfirmedActionsAreReversible() = runBlocking<Unit> {
        db.seedDirectory()
        val validator = RuleChangeValidator(db, DryRunEvaluator(hostJs))
        val executor = RuleChangeExecutor(db, validator)
        val tools = AgentToolRegistry(db, validator)
        val seed = listOf("咖啡", "奶茶", "茶饮", "早餐").mapIndexed { index, name ->
            createRule(name).apply {
                addProperty("enabled", index != 1)
                addProperty("sort", -index)
            }
        }
        executor.apply(validator.propose("初始规则", seed), setOf(1,2,3,4))
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = System.currentTimeMillis() - 1000,
            bookName = "日常", shopName = "咖啡店", cateName = "其他", money = 12.0))
        val rows = db.ruleRows()
        val listing = JsonParser.parseString(tools.call("search_category_rules", obj("enabledOnly" to false)).content)
            .asJsonObject.getAsJsonArray("items")
        assertEquals(4, listing.size())
        assertTrue(listing.any { !it.asJsonObject["enabled"].asBoolean })
        assertEquals(-3, listing[0].asJsonObject["sort"].asInt)
        val ids = rows.associate { it.sort to it.id }
        val actions = listOf(
            obj("type" to "UPDATE_CATEGORY_RULE", "id" to ids[0], "category" to "餐饮", "sort" to -5),
            obj("type" to "TOGGLE_CATEGORY_RULE", "id" to ids[-1], "enabled" to true),
            obj("type" to "DELETE_CATEGORY_RULE", "id" to ids[-2]),
            obj("type" to "TOGGLE_CATEGORY_RULE", "id" to ids[-3], "enabled" to false),
            createRule("水果"),
        )
        val preview = tools.call(PROPOSE, obj("summary" to "整理重复规则", "operations" to actions))
        val plan = requireNotNull(preview.plan) { preview.content }
        assertEquals(5, plan.changes.size)
        assertEquals(1, plan.changes.first().impact.hits)
        assertEquals(rows, db.ruleRows())
        val applied = executor.apply(plan, setOf(1,2,3,5))
        val result = db.ruleRows()
        assertEquals(4, result.size)
        assertTrue(result.all { it.enabled })
        assertEquals(-5, result.first().sort)
        assertFalse(result.any { it.id == ids[-2] })
        executor.rollback(applied.auditId)
        assertEquals(rows, db.ruleRows())
    }
}
