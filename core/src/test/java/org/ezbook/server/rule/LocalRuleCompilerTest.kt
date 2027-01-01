/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.rule

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.engine.JsExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalRuleCompilerTest : org.ezbook.server.testing.CoreTestBase() {
    @Test fun editorRoundTripAndRealExtractionTreatTemplatesAsData() = runBlocking {
        val spec = LocalRuleSpec(
            name = "门店消费", app = "example.demo", regex = """消费 ([\d.]+) (.+)""",
            money = "$1", shopName = "$2", shopItem = "a'\"\\$2", testData = "消费 8.50 O'Neil",
        )
        val row = RuleModel().apply {
            name = spec.name
            app = spec.app
            type = spec.type
            creator = "user"
            struct = LocalRuleCompiler.toStruct(spec, "r")
        }
        assertEquals(spec, LocalRuleCompiler.fromRule(row))
        val code = LocalRuleCompiler.compile(spec, "r") + "\nJSON.stringify(r.get(data))"
        val result = JsonParser.parseString(JsExecutor().use { it.evaluateIsolated(code, spec.testData) }).asJsonObject
        assertEquals("8.5", result["money"].asString)
        assertEquals("O'Neil", result["shopName"].asString)
        assertEquals("a'\"\\O'Neil", result["shopItem"].asString)
    }

    @Test fun negativeExpenseKeepsItsSignedFeeAndIdentifiesTheSource() = runBlocking {
        val spec = LocalRuleSpec(name = "扣款", app = "example.demo", regex = """扣款 ([-\d.]+) 费用 ([-\d.]+)""",
            money = "$1", fee = "$2")
        val code = LocalRuleCompiler.compile(spec, "r") + "\nJSON.stringify(r.get(data))"
        val result = JsonParser.parseString(JsExecutor().use { it.evaluateIsolated(code, "扣款 -8.50 费用 -0.50") }).asJsonObject
        assertEquals(8.5, result["money"].asDouble, 0.0)
        assertEquals(-0.5, result["fee"].asDouble, 0.0)
        assertEquals("example.demo:NOTICE", result["channel"].asString)
    }

    @Test fun uncertainUsesNormalExtractionAndRejectsMissingAmountOrUnknownDirection() = runBlocking {
        val spec = LocalRuleSpec(action = "uncertain", app = "example.wallet", autoRecord = true,
            regex = """(.+) (\d+:\d+) (\w+) (-[\d.]+) (\w+)""", money = "$4", accountNameFrom = "$3",
            accountNameTo = "收款账户", shopName = "$1", shopItem = "午餐", time = "$2", currency = "$5")
        val compiled = LocalRuleCompiler.compile(spec, "local")
        val output = JsExecutor().use { it.evaluateIsolated(
            "$compiled\nJSON.stringify(local.get(data))", "小店 12:30 wallet -12.80 USD") }
        val result = JsonParser.parseString(output).asJsonObject
        assertTrue(result["uncertain"].asBoolean)
        assertEquals("Expend", result["type"].asString)
        assertEquals("12.8", result["money"].asString)
        assertEquals("wallet", result["accountNameFrom"].asString)
        assertEquals("收款账户", result["accountNameTo"].asString)
        assertEquals("小店", result["shopName"].asString)
        assertEquals("午餐", result["shopItem"].asString)
        assertEquals("12:30", result["timeText"].asString)
        assertEquals("USD", result["currency"].asString)
        val form = JsonParser.parseString(LocalRuleCompiler.toStruct(spec, "local")).asJsonObject
        assertEquals(spec.copy(autoRecord = false), LocalRuleCompiler.fromForm(form))
        for (bad in listOf(spec.copy(money = ""), spec.copy(billType = "invalid"))) {
            assertTrue(runCatching { LocalRuleCompiler.compile(bad, "local") }.isFailure)
        }
    }

    @Test fun malformedOrUnconditionalRulesAreRejected() {
        for (pattern in listOf("", "(", ".*", "(a+)+")) {
            assertTrue(runCatching { LocalRuleCompiler.compile(LocalRuleSpec(action = "ignore", regex = pattern), "r") }.isFailure)
        }
    }
}
