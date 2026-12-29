/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.CategoryIconRow

internal const val BUILTIN_ICONS = "list_builtin_icons"
internal const val CATEGORY_ICONS = "list_category_icons"

internal fun AgentPrivacy.builtinIcons(args: JsonObject): String {
    args.fields("keyword")
    val keyword = args.string("keyword").orEmpty().trim()
    val items = CategoryIconCatalog.entries.filter { icon ->
        listOf(icon.key, icon.zhName, icon.enName, icon.keywords).any { it.contains(keyword, ignoreCase = true) }
    }.map { obj("key" to it.key, "name" to it.zhName, "keywords" to it.keywords) }
    return result(obj("total" to items.size), mapOf("items" to items))
}

private val CategoryIconRow.path: String
    get() = if (parent.isBlank()) name.trim() else "${parent.trim()} - ${name.trim()}"

// 工具只输出经过目录核对的内置标识或第三方占位，不把地址、图片数据带入模型和历史摘要。
private val CategoryIconRow.currentIcon: String
    get() {
        val value = icon.orEmpty().trim()
        if (value.isEmpty()) return ""
        return CategoryIconCatalog.byKey(value.removePrefix("builtin:cate_icon_"))?.value
            ?.takeIf { it == value } ?: "external"
    }

internal suspend fun AgentPrivacy.categoryIcons(db: AppDatabase, args: JsonObject): String {
    args.fields("book", "billType", "missingOnly", "offset", "limit")
    val book = args.string("book")
    val type = args.string("billType")
    if (type != null && type != "Expend" && type != "Income") invalid("billType")
    val missingOnly = args.flag("missingOnly") ?: true
    val offset = (args.integer("offset") ?: 0).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    val limit = (args.integer("limit") ?: 50).coerceIn(1, 50).toInt()
    val rows = db.categoryDao().iconDirectory().filter {
        (book == null || it.book == book) && (type == null || it.billType == type) &&
            (!missingOnly || it.icon.isNullOrBlank())
    }
    val items = rows.asSequence().drop(offset).take(limit).map {
        obj("id" to it.id, "book" to it.book, "billType" to it.billType,
            "path" to it.path, "currentIcon" to it.currentIcon)
    }.toList()
    return result(obj("total" to rows.size), mapOf("items" to items)) { sent ->
        (offset + sent).takeIf { it < rows.size }
    }
}

internal fun CategoryIconRow.description() =
    "$book / $path → ${currentIcon.removePrefix("builtin:cate_icon_").ifBlank { "∅" }}"

internal fun Mutation.iconPreview(privacy: AgentPrivacy): CategoryIconPreview? {
    val old = before?.categoryIcon ?: return null
    val next = requireNotNull(after?.categoryIcon)
    // 回滚必须保留完整原值。带凭据的旧地址不能进入审计，也不能用脱敏占位符覆盖原值。
    if (listOf(old.icon.orEmpty(), old.name, old.parent, old.book, old.remoteId, old.remoteBookId,
            old.remoteParentId).any { privacy.redact(it) != it }) invalid("private_icon")
    return CategoryIconPreview(privacy.captureText(old.path), privacy.captureText(old.book),
        old.icon.orEmpty().ifBlank { "" }, requireNotNull(next.icon))
}
