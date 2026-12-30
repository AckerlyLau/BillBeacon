/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import org.ezbook.server.ai.tools.AssetIconTool
import org.ezbook.server.constant.AssetIconCatalog
import org.junit.Assert.*
import org.junit.Test

class AssetIconToolTest {
    @Test fun catalogIsUniqueAndOnlyAcceptsExactKeys() {
        val entries = AssetIconCatalog.entries
        assertEquals(26, entries.distinctBy { it.key }.size)
        assertEquals(entries.size, entries.distinctBy { it.value }.size)
        entries.forEach {
            assertSame(it, AssetIconCatalog.byKey(it.key))
            assertEquals("builtin:asset_icon_${it.key}", it.value)
            assertTrue(it.enName.isNotBlank() && it.zhName.isNotBlank() && it.keywords.isNotBlank())
        }
        for (key in listOf("builtin:asset_icon_cash", "https://example.invalid", "🎁", "coffee", "wallet ")) {
            assertNull(AssetIconCatalog.byKey(key))
        }
    }

    @Test fun recommendationsAreOrderedDistinctAndCappedAtFive() {
        val result = AssetIconTool.parse("""["🍴","wallet","wallet",null,"cash","data:image/png;base64,AA","gold",
            "https://example.invalid","fund",{"key":"pet"},"bank_card","gift_card"]""")
        assertEquals(listOf("wallet", "cash", "gold", "fund", "bank_card"), result.map { it.key })
        for (bad in listOf("[]", "[wallet]", "['wallet']", "[\"wallet\"] text", """{"key":"wallet"}""", "oops")) {
            assertTrue(bad, AssetIconTool.parse(bad).isEmpty())
        }
    }

    @Test fun inputHidesAccountNumbersAndImagePayloads() {
        assertEquals("工资卡 ***", AssetIconTool.safeName("工资卡 1234 5678 9012 3456"))
        assertEquals("***", AssetIconTool.safeName("https://example.invalid/icon"))
        assertEquals("***", AssetIconTool.safeName("data:image/png;base64,AA"))
        assertFalse(AssetIconTool.safeName("token=example-secret").contains("example-secret"))
    }
}
