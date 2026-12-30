/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.BookIconCatalog
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.CategoryIconRow

internal const val BUILTIN_ICONS = "list_builtin_icons"
internal const val CATEGORY_ICONS = "list_category_icons"

internal fun AgentPrivacy.builtinIcons(args: JsonObject, task: IconTask): String {
    args.fields("keyword")
    val keyword = args.string("keyword").orEmpty().trim()
    fun match(key: String, name: String, english: String, keywords: String): JsonObject? {
        if (listOf(key, name, english, keywords).none { it.contains(keyword, ignoreCase = true) }) return null
        return obj("key" to key, "name" to name, "keywords" to keywords)
    }
    val items = when (task) {
        IconTask.BOOK -> BookIconCatalog.entries.mapNotNull { match(it.key, it.zhName, it.enName, it.keywords) }
        IconTask.ASSET -> AssetIconCatalog.entries.mapNotNull { match(it.key, it.zhName, it.enName, it.keywords) }
        IconTask.CATEGORY -> CategoryIconCatalog.entries.mapNotNull { match(it.key, it.zhName, it.enName, it.keywords) }
    }
    return result(obj("total" to items.size), mapOf("items" to items))
}

private val CategoryIconRow.path: String
    get() = if (parent.isBlank()) name.trim() else "${parent.trim()} - ${name.trim()}"

// 工具只输出经过目录核对的内置标识或第三方占位，不把地址、图片数据带入模型和历史摘要。
internal fun IconTask.publicValue(raw: String?): String {
    val value = raw.orEmpty().trim()
    if (value.isEmpty()) return ""
    val builtin = when (this) {
        IconTask.BOOK -> BookIconCatalog.entries.any { it.value == value }
        IconTask.ASSET -> AssetIconCatalog.entries.any { it.value == value }
        IconTask.CATEGORY -> CategoryIconCatalog.entries.any { it.value == value }
    }
    return if (builtin) value else "external"
}

internal suspend fun AgentPrivacy.categoryIcons(db: AppDatabase, args: JsonObject): String {
    args.fields("book", "billType", "missingOnly", "offset", "limit")
    val book = args.string("book")
    val type = args.string("billType")
    if (type != null && type != "Expend" && type != "Income") invalid("billType")
    val missingOnly = args.flag("missingOnly") ?: true
    val rows = db.categoryDao().iconDirectory().filter {
        (book == null || it.book == book) && (type == null || it.billType == type) &&
            (!missingOnly || it.icon.isNullOrBlank())
    }
    return iconPage(args, rows) {
        obj("id" to it.id, "book" to it.book, "billType" to it.billType,
            "path" to it.path, "currentIcon" to IconTask.CATEGORY.publicValue(it.icon))
    }
}

internal fun <T> AgentPrivacy.iconPage(args: JsonObject, rows: List<T>, item: (T) -> JsonObject): String {
    val offset = (args.integer("offset") ?: 0).coerceIn(0, rows.size.toLong()).toInt()
    val limit = (args.integer("limit") ?: 50).coerceIn(1, 50).toInt()
    val items = rows.asSequence().drop(offset).take(limit).map(item).toList()
    return result(obj("total" to rows.size), mapOf("items" to items)) { sent ->
        (offset + sent).takeIf { it < rows.size }
    }
}

internal fun CategoryIconRow.description() =
    "$book / $path → ${IconTask.CATEGORY.publicValue(icon).removePrefix("builtin:cate_icon_").ifBlank { "∅" }}"

internal fun Mutation.iconPreview(privacy: AgentPrivacy): CategoryIconPreview? {
    val old = before?.categoryIcon ?: return null
    val next = requireNotNull(after?.categoryIcon)
    // 回滚必须保留完整原值。带凭据的旧地址不能进入审计，也不能用脱敏占位符覆盖原值。
    if (listOf(old.icon.orEmpty(), old.name, old.parent, old.book, old.remoteId, old.remoteBookId,
            old.remoteParentId).any { privacy.redact(it) != it }) invalid("private_icon")
    return CategoryIconPreview(privacy.captureText(old.path), privacy.captureText(old.book),
        old.icon.orEmpty().ifBlank { "" }, requireNotNull(next.icon))
}
