/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai.tools

import com.google.gson.JsonObject
import org.ezbook.server.constant.BookIconCatalog
import org.ezbook.server.constant.IconDomain

/** 手动建议只传账本名称和文本目录。候选不包含原图、URL 或账单，用户保存后才落库。 */
object BookIconTool {
    private val icons = IconSuggestion(IconDomain.BOOK, BookIconCatalog::byKey)

    suspend fun suggest(name: String): List<BookIconCatalog.Entry> {
        require(name.isNotBlank())
        val book = JsonObject().apply { addProperty("name", safeCategoryField(name, "")) }
        return icons.request(book)
    }

    internal fun parse(text: String) = icons.parse(text)
}
