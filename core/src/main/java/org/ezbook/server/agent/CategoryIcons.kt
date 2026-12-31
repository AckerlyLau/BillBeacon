/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.CategoryIconRow

internal fun AgentPrivacy.builtinIcons(args: JsonObject, domain: IconDomain): String {
    args.fields("keyword")
    val keyword = args.string("keyword").orEmpty().trim()
    val items = domain.entriesList.mapNotNull { icon ->
        val terms = listOf(icon.key, icon.zhName, icon.enName, icon.keywords)
        if (terms.none { it.contains(keyword, ignoreCase = true) }) return@mapNotNull null
        obj("key" to icon.key, "name" to icon.zhName, "keywords" to icon.keywords)
    }
    return result(obj("total" to items.size), mapOf("items" to items))
}

private val CategoryIconRow.path: String
    get() = if (parent.isBlank()) name.trim() else "${parent.trim()} - ${name.trim()}"

// 工具只输出经过目录核对的内置标识或第三方占位，不把地址、图片数据带入模型和历史摘要。
internal fun IconDomain.publicValue(raw: String?): String =
    if (raw.isNullOrBlank()) "" else fromValue(raw.trim())?.value ?: "external"

internal fun IconDomain.description(raw: String?) = publicValue(raw).removePrefix(prefix).ifBlank { "∅" }

internal fun ChangeRequest.iconChange(table: List<ManagedEntity>): Mutation {
    input.fields("type", "id", "iconKey")
    val row = find(table) as? IconEntity ?: invalid("id")
    val domain = requireNotNull(type.table.iconDomain)
    val value = domain.byKey(input.string("iconKey").orEmpty())?.value ?: invalid("iconKey")
    if (value == row.icon?.trim()) invalid("iconKey")
    return build(row, row.withIcon(value))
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
            "path" to it.path, "currentIcon" to IconDomain.CATEGORY.publicValue(it.icon))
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
    "$book / $path → ${IconDomain.CATEGORY.description(icon)}"

internal fun Mutation.iconPreview(privacy: AgentPrivacy): CategoryIconPreview? {
    val old = (before as? CategoryIcon)?.categoryIcon ?: return null
    val next = (after as CategoryIcon).categoryIcon
    // 回滚必须保留完整原值。带凭据的旧地址不能进入审计，也不能用脱敏占位符覆盖原值。
    if (listOf(old.icon.orEmpty(), old.name, old.parent, old.book, old.remoteId, old.remoteBookId,
            old.remoteParentId).any { privacy.redact(it) != it }) invalid("private_icon")
    return CategoryIconPreview(privacy.captureText(old.path), privacy.captureText(old.book),
        IconDomain.CATEGORY.publicValue(old.icon), IconDomain.CATEGORY.publicValue(next.icon))
}
