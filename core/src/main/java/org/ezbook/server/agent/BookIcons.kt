/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase

internal const val BUILTIN_BOOK_ICONS = "list_builtin_book_icons"
internal const val BOOK_ICONS = "list_book_icons"

private val imageOrUrl = Regex("""(?i)(?:(?:https?|content|file)://|data:image/|base64,)[^\s，。；]*|[a-z0-9+/]{80,}""")
private val privateNumber = Regex("""(?<!\d)(?:1[3-9]\d{9}|(?:\d[ -]?){11,}\d)(?!\d)""")
internal fun String.iconDisplayName() = privateNumber.replace(imageOrUrl.replace(this, "***"), "***")

internal suspend fun AgentPrivacy.bookIcons(db: AppDatabase, args: JsonObject): String {
    args.fields("missingOnly", "limit", "offset")
    val missingOnly = args.flag("missingOnly") ?: true
    val books = db.bookNameDao().load().filter { it.id > 0 && (!missingOnly || it.icon.isBlank()) }
    return iconPage(args, books) {
        obj("id" to it.id, "name" to it.name.iconDisplayName(), "currentIcon" to IconTask.BOOK.publicValue(it.icon))
    }
}

internal data class BookIconState(val name: String, val remoteId: String, val icon: String) {
    fun description() = "${name.iconDisplayName()} → ${IconTask.BOOK.publicValue(icon).removePrefix("builtin:book_icon_").ifBlank { "∅" }}"
    override fun toString() = "BookIconState(icon=${IconTask.BOOK.publicValue(icon)})"
}

internal fun Mutation.bookIconPreview(privacy: AgentPrivacy): BookIconPreview? {
    val old = before?.bookIcon ?: return null
    // 带凭据的地址不可复制进审计；用脱敏值替代原值则无法可靠回滚。
    if (listOf(old.name, old.remoteId, old.icon).any { privacy.redact(it) != it }) invalid("private_icon")
    return BookIconPreview(privacy.captureText(old.name.iconDisplayName(), 80),
        IconTask.BOOK.publicValue(old.icon), IconTask.BOOK.publicValue(requireNotNull(after?.bookIcon).icon))
}
