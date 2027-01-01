/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.IconDomain
import org.junit.Assert.*
import org.junit.Test

class AgentToolContractTest {
    private fun JsonObject.field(key: String) = getAsJsonObject("properties").getAsJsonObject(key)
    private fun JsonObject.choices() = getAsJsonArray("enum").map { it.asString }
    private fun List<JsonObject>.parameters(name: String) =
        single { it.string("name") == name }.getAsJsonObject("parameters")

    @Test fun iconLookupUsesTheSameSeparatorsAsThePickerWithoutRelaxingProposalKeys() {
        val privacy = AgentPrivacy("", "")
        for ((domain, key) in listOf(IconDomain.ASSET to "bank_card", IconDomain.CATEGORY to "car_service",
            IconDomain.BOOK to "side_hustle")) {
            for (separator in listOf("-", "_", "  ", " - ")) {
                val query = "  ${key.uppercase().replace("_", separator)}  "
                val page = JsonParser.parseString(privacy.builtinIcons(obj("keyword" to query), domain)).asJsonObject
                val items = page.getAsJsonArray("items").map { it.asJsonObject.string("key") }
                assertTrue(query, key in items)
                assertEquals(domain.entriesList.filter { domain.matches(it.key, query) }.map { it.key }, items)
                assertNull(domain.byKey(query))
            }
        }
    }

    @Test fun nestedOperationsDeclareTheirOwnTypesWithoutLeakingAcrossTools() {
        val rules = declarations.parameters(PROPOSE).field("operations").getAsJsonObject("items")
        val form = rules.field("rule")
        assertEquals("integer", rules.field("id").string("type"))
        assertEquals("integer", rules.field("sort").string("type"))
        assertEquals("boolean", rules.field("regex").string("type"))
        assertEquals("string", form.field("regex").string("type"))
        assertEquals(DataType.entries.map { it.name }, form.field("type").choices())
        assertEquals(listOf("record", "uncertain", "ignore"), form.field("action").choices())
        val condition = rules.field("conditions").getAsJsonObject("items")
        assertFalse(condition.field("type").has("enum"))
        assertEquals("number", condition.field("minAmount").string("type"))
        assertEquals("boolean", condition.field("regex").string("type"))

        val write = declarations.parameters(PROPOSE_WRITES).field("operations").getAsJsonObject("items")
        assertEquals("string", write.field("id").string("type"))
        assertEquals(ledgerActions, write.field("action").choices())
        val bill = write.field("bills").getAsJsonObject("items")
        assertEquals(listOf("amount", "category", "type"), bill.getAsJsonArray("required").map { it.asString })
        assertEquals(listOf("expense", "income"), bill.field("type").choices())
        assertEquals(listOf("expense", "income", "all"), declarations.parameters(BILLS).field("type").choices())
        assertEquals(ledgerSorts, declarations.parameters(BILLS).field("sort").choices())
        assertTrue("sell" in declarations.parameters(STATS).field("type").choices())
        assertFalse("billType" in declarations.parameters(BILLS).getAsJsonObject("properties").keySet())
    }

    @Test fun commonToolsAndExactlyOneIconDomainShareTheSameProtocolAndExecutionScope() {
        val common = setOf("list_catalog", "search_category_rules", "search_category_maps", "search_asset_maps",
            "search_recent_bills", "search_raw_data", "search_recognition_rules", "get_capture_config",
            "search_buffer_pending", "query_yimu_stats", "query_yimu_bills", "reconcile_ledger",
            "propose_ledger_writes", "propose_rule_changes")
        val extra = mapOf(
            IconDomain.CATEGORY to setOf("list_builtin_icons", "list_category_icons"),
            IconDomain.BOOK to setOf("list_builtin_book_icons", "list_book_icons"),
            IconDomain.ASSET to setOf("list_builtin_asset_icons", "list_asset_icons"),
        )
        assertEquals(common + extra.values.flatten(), agentTools.keys)
        assertEquals(setOf(PROPOSE, PROPOSE_WRITES), agentTools.filterValues { it.proposal }.keys)
        for (domain in listOf(null) + IconDomain.entries) {
            val tools = domain?.tools ?: declarations
            val expected = common + extra[domain].orEmpty()
            assertEquals(expected, tools.map { it.string("name") }.toSet())
            assertEquals(expected, agentTools.filterValues { it.visibleTo(domain) }.keys)
            val op = tools.parameters(PROPOSE).field("operations").getAsJsonObject("items")
            assertEquals(domain != null, op.getAsJsonObject("properties").has("iconKey"))
            assertEquals(listOfNotNull(domain?.change?.name), op.field("type").choices().filter { it.endsWith("_ICON") })
        }
        val react = systemPrompt(native = false, icons = true).substringAfterLast("工具定义 ")
        assertEquals(IconDomain.CATEGORY.tools, JsonParser.parseString(react).asJsonArray.toList())
        assertEquals(listOf("Expend", "Income"), IconDomain.CATEGORY.tools.parameters(CATEGORY_ICONS).field("billType").choices())
    }
}
