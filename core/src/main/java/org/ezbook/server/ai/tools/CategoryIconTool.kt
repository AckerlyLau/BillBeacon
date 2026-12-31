/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai.tools

import com.google.gson.JsonObject
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.constant.IconDomain

/** 单个分类的候选。只发送名称、父分类、收支类型和文字目录，不调用聊天工具或修改数据库。 */
object CategoryIconTool {
    private val icons = IconSuggestion(IconDomain.CATEGORY, CategoryIconCatalog::byKey)

    suspend fun suggest(name: String, parent: String, type: BillType): List<CategoryIconCatalog.Entry> {
        require(name.isNotBlank())
        val category = JsonObject().apply {
            addProperty("name", safeCategoryField(name, ""))
            addProperty("parent", safeCategoryField(parent, ""))
            addProperty("type", type.toChineseString())
        }
        return icons.request(category)
    }

    internal fun parse(text: String) = icons.parse(text)
}
