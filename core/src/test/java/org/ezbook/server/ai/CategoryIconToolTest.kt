/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import org.ezbook.server.ai.tools.CategoryIconTool
import org.ezbook.server.constant.CategoryIconCatalog
import org.junit.Assert.*
import org.junit.Test

class CategoryIconToolTest {
    @Test fun catalogKeysAreUniqueAndRequireAnExactMatch() {
        val entries = CategoryIconCatalog.entries
        assertEquals(97, entries.size)
        assertEquals(entries.size, entries.map { it.key }.distinct().size)
        for (entry in entries) {
            assertSame(entry, CategoryIconCatalog.byKey(entry.key))
            assertEquals("builtin:cate_icon_${entry.key}", entry.value)
            assertTrue(entry.zhName.isNotBlank() && entry.enName.isNotBlank() && entry.keywords.isNotBlank())
        }
        for (bad in listOf("?", "builtin:cate_icon_coffee", "https://example.invalid", "☕", "data:image/png;base64,aaaa")) {
            assertNull(CategoryIconCatalog.byKey(bad))
        }
    }

    @Test fun onlyRankedKeysFromAnArrayMayBeOffered() {
        val reply = """["☕","coffee",null,"coffee","https://example.invalid","data:image/png;base64,aaaa",
            "invented",{"key":"art"},"milktea","bakery","snack","dining","breakfast"]"""
        assertEquals(listOf("coffee", "milktea", "bakery", "snack", "dining"),
            CategoryIconTool.parse(reply).map { it.key })
        for (bad in listOf("[]", "[coffee]", "['coffee']", "[\"coffee\"] junk", """{"key":"coffee"}""", "oops")) {
            assertTrue(bad, CategoryIconTool.parse(bad).isEmpty())
        }
    }
}
