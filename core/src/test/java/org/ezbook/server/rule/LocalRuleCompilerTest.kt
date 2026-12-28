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

    @Test fun malformedOrUnconditionalRulesAreRejected() {
        for (pattern in listOf("", "(", ".*", "(a+)+")) {
            assertTrue(runCatching { LocalRuleCompiler.compile(LocalRuleSpec(action = "ignore", regex = pattern), "r") }.isFailure)
        }
    }
}
