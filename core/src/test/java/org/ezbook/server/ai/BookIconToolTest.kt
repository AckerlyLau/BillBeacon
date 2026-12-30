/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import org.ezbook.server.ai.tools.BookIconTool
import org.ezbook.server.constant.BookIconCatalog
import org.junit.Assert.*
import org.junit.Test

class BookIconToolTest {
    @Test fun catalogIsUniqueAndOnlyAcceptsExactKeys() {
        val entries = BookIconCatalog.entries
        assertEquals(28, entries.distinctBy { it.key }.size)
        assertEquals(entries.size, entries.distinctBy { it.value }.size)
        entries.forEach {
            assertSame(it, BookIconCatalog.byKey(it.key))
            assertEquals("builtin:book_icon_${it.key}", it.value)
            assertTrue(it.enName.isNotBlank() && it.zhName.isNotBlank() && it.keywords.isNotBlank())
        }
        for (key in listOf("builtin:book_icon_food", "https://example.invalid", "🎁", "coffee", "food ")) {
            assertNull(BookIconCatalog.byKey(key))
        }
    }

    @Test fun recommendationsAreOrderedDistinctAndCappedAtFive() {
        val result = BookIconTool.parse("""["🍴","food","food",null,"work","data:image/png;base64,AA","travel",
            "https://example.invalid","home",{"key":"pet"},"savings","daily"]""")
        assertEquals(listOf("food", "work", "travel", "home", "savings"), result.map { it.key })
        for (bad in listOf("[]", "[food]", "['food']", "[\"food\"] text", """{"key":"food"}""", "oops")) {
            assertTrue(bad, BookIconTool.parse(bad).isEmpty())
        }
    }
}
