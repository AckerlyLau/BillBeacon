/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.fingerprint

class YiMuDeviceBillsTest : CoreTestBase() {
    @Test fun envelopeIsReadOnceWithoutChangingTheWireObject() {
        val data = args("bills" to listOf(args("id" to 1)))
        val envelope = args("structuredContent" to args("data" to data, "book_name" to "日常", "matched_count" to 1))
        val original = envelope.deepCopy()
        val response = McpJsonRpc.unpack(envelope)
        assertEquals("日常", response.data.str("book_name"))
        assertEquals(1, response.data.items("bills").size)
        assertEquals(original, envelope)
    }

    @Test fun explicitPaginationWinsOverAmountTotals() = runBlocking {
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            for (metadata in listOf(""""matched_count":1,"total":660""", """"total_count":1,"total":8.50""",
                """"meta":{"pagination":{"total":1}},"total":660""",
                """"pagination":{"has_more":false},"total":660""", """"total":8.50""")) {
                server.nextToolResponse = """{$metadata,"bills":[{"id":12,"time":"2026-06-02 00:03","type":"expense","amount":8.50}]}"""
                val page = client.queryBills()
                assertEquals("12", page.bills.single().remoteId)
                assertFalse(page.truncated)
            }
        }
    }

    @Test fun matchedCountPagesAllRowsButOnlyNotIntoTotalExcludesMoney() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, params ->
                when {
                    tool != "query_bills" -> null
                    params["offset"].asInt == 0 -> """
                        {"book_name":"账本甲","matched_count":3,"matched_total":9,"bills":[
                          {"id":1,"amount":17,"type":"expense","time":"2026-06-02 00:03","category":"食品餐饮-午餐","not_into_total":true},
                          {"id":2,"amount":4,"type":"expense","time":"2026-06-02 00:04","category":"食品餐饮 - 午餐-套餐","book":"账本乙","not_into_budget":true}
                        ]}
                    """
                    else -> """
                        {"book":"账本甲","matched_count":3,"matched_total":9,"bills":[
                          {"id":3,"amount":5,"type":"expense","time":"2026-06-02 00:05","category":"其他"}
                        ]}
                    """
                }
            }
            val client = YiMuMcpClient(fake.config())
            val query = BillQuery(limit = 2, includeExcluded = true)
            val page = client.queryBills(query)
            assertEquals(3, page.total)
            assertTrue(page.truncated)
            assertEquals(2, page.nextOffset)
            val window = client.queryWindow(query)
            assertTrue(window.complete)
            assertEquals(listOf(0, 0, 2), fake.calls.map { it.second["offset"].asInt })
            assertEquals(listOf("1", "2", "3"), window.bills.map { it.remoteId })
            assertEquals(listOf("账本甲", "账本乙", "账本甲"), window.bills.map { it.bookName })
            assertEquals(listOf(true, false, false), window.bills.map { it.isExcluded })
            assertEquals(listOf(false, true, false), window.bills.map { it.isNotBudget })
            assertEquals(9.0, window.bills.filterNot { it.isExcluded }.sumOf { it.money }, 0.0)
            val first = window.bills.first()
            assertEquals("食品餐饮", first.category)
            assertEquals("午餐", first.subCategory)
            assertEquals("午餐-套餐", window.bills[1].subCategory)
            assertEquals(fingerprint("账本甲", "expense", 17.0, first.time / 60_000, "", "", ""), first.fingerprint)
        }
    }

    @Test fun ordinaryAndExactReadsKeepBudgetLocationAndOriginalCurrencySeparate() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { _, _ -> """
                {"bills":[
                  {"id":1,"time":"2026-06-01","amount":8,"type":"expense","not_into_budget":true,"location":"示例甲","currency":"USD"},
                  {"id":2,"time":"2026-06-01","amount":9,"type":"expense","is_not_budget":1,"address":"示例乙","not_into_total":true},
                  {"id":3,"time":"2026-06-01","amount":5,"type":"expense","isNotBudget":"是","place":"示例丙"},
                  {"id":4,"time":"2026-06-01","amount":6,"type":"income","notIntoBudget":true}
                ]}
            """ }
            val client = YiMuMcpClient(fake.config())
            val ids = listOf("1", "2", "3", "4")
            for (query in listOf(BillQuery(), BillQuery(ids = ids))) {
                val rows = client.queryBills(query).bills
                assertEquals(ids, rows.map { it.remoteId })
                assertTrue(rows.all { it.isNotBudget })
                assertEquals(listOf(false, true, false, false), rows.map { it.isExcluded })
                assertEquals(listOf("示例甲", "示例乙", "示例丙", ""), rows.map { it.location })
                assertEquals(listOf("USD", "", "", ""), rows.map { it.currency })
                val input = rows.first().asInput()
                assertTrue(input.notBudget)
                assertFalse(input.excluded)
                assertEquals("示例甲", input.location)
                assertEquals("USD", input.currency)
            }
        }
    }

    @Test fun explicitChildIncomeAndIncompletePathsStayIntact() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { _, _ -> """
                {"book_name":"账本甲","bills":[
                  {"id":"R1","amount":1,"type":"income","category":"工资-补贴","book_name":"账本乙"},
                  {"id":"R2","amount":1,"type":"expense","category":"食品-餐饮","sub_category":"午餐"},
                  {"id":"R3","amount":1,"type":"expense","category":"食品- "},
                  {"id":"R4","amount":1,"type":"expense","category":"-午餐"}
                ]}
            """ }
            val rows = YiMuMcpClient(fake.config()).queryBills().bills
            assertEquals("账本乙", rows.first().bookName)
            assertEquals(listOf("工资-补贴", "食品-餐饮", "食品-", "-午餐"), rows.map { it.category })
            assertEquals(listOf("", "午餐", "", ""), rows.map { it.subCategory })
        }
    }

    @Test fun exactReadAndWritesUseLongIdsButKeepLegacyStringsAndBothReceiptFormats() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val id = "4200000001"
            fake.respond = { tool, _ ->
                when (tool) {
                    "query_bills" -> """
                        {"book_name":"账本甲","matched_count":1,"bills":[
                          {"bill_id":4200000001,"amount":3,"type":"expense","time":"2026-06-02 00:03",
                           "category":"食品餐饮 - 午餐","not_into_total":1,"not_into_budget":false}
                        ]}
                    """
                    "update_bill" -> """{"success":true,"bill_id":4200000001}"""
                    "set_bill_tags" -> """{"success":true,"bill_ids":["4200000001","R1"]}"""
                    "delete_bill" -> """{"success":true,"bill_id":"4200000001"}"""
                    else -> null
                }
            }
            val client = YiMuMcpClient(fake.config())
            val ordinary = client.queryBills().bills.single()
            val exact = client.readOne(id)
            assertTrue(ordinary.sameVersion(exact))
            assertEquals(ordinary.fingerprint, exact.fingerprint)
            assertTrue(exact.isExcluded)
            assertFalse(exact.isNotBudget)
            assertEquals("账本甲", exact.bookName)
            assertEquals("食品餐饮", exact.category)
            assertEquals("午餐", exact.subCategory)
            val sentId = fake.last("query_bills")["ids"].asJsonArray.single().asJsonPrimitive
            assertTrue(sentId.isNumber)
            assertEquals(4_200_000_001L, sentId.asLong)
            assertEquals(id, client.updateBill(id, BillPatch(remark = "示例", excluded = false, reimburse = true)).remoteId)
            val patch = fake.last("update_bill")
            assertTrue(patch["id"].asJsonPrimitive.isNumber)
            assertEquals(4_200_000_001L, patch["id"].asLong)
            assertEquals(setOf("id", "remark"), patch.keySet())
            assertFalse(patch.has("is_excluded"))
            assertFalse(patch.has("is_reimburse"))
            assertFalse(patch.has("not_into_total"))
            val ids = listOf(id, "R1")
            assertEquals(ids, client.setBillTags(ids, add = listOf("示例")).remoteIds)
            val tags = fake.last("set_bill_tags")["ids"].asJsonArray
            assertTrue(tags[0].asJsonPrimitive.isNumber)
            assertEquals(4_200_000_001L, tags[0].asLong)
            assertTrue(tags[1].asJsonPrimitive.isString)
            assertEquals("R1", tags[1].asString)
            assertEquals(id, client.deleteBill(id).remoteId)
            assertTrue(fake.last("delete_bill")["id"].asJsonPrimitive.isNumber)
            assertEquals(4_200_000_001L, fake.last("delete_bill")["id"].asLong)

            fake.respond = { tool, _ ->
                if (tool == "query_bills") """{"bills":[{"id":"R1","time":"2026-06-02","amount":1,"type":"income"}]}"""
                else """{"success":true,"bill_id":"R1"}"""
            }
            assertEquals("R1", client.readOne("R1").remoteId)
            assertTrue(fake.last("query_bills")["ids"].asJsonArray.single().asJsonPrimitive.isString)
            client.updateBill("R1", BillPatch(amount = 2.0))
            client.deleteBill("R1")
            for (method in listOf("update_bill", "delete_bill")) {
                val legacyId = fake.last(method)["id"].asJsonPrimitive
                assertTrue(legacyId.isString)
                assertEquals("R1", legacyId.asString)
            }
        }
    }
}
