package org.ezbook.server.analysis

import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.settings.SettingUtils

/** 识账与试跑共用同一解析顺序。账本目录按 DAO 顺序传入，真实同名账本优先于默认设置。 */
internal fun resolveBookName(name: String, books: Set<String>, defaultName: String): String = when {
    name.isNotEmpty() && name in books -> name
    defaultName in books -> defaultName
    else -> books.firstOrNull() ?: defaultName
}

suspend fun resolveBookByNameOrDefault(name: String, db: AppDatabase = Db.get()): BookNameModel {
    val books = db.bookNameDao().load().associateBy { it.name }
    val resolved = resolveBookName(name, books.keys, SettingUtils.bookName())
    return books[resolved] ?: BookNameModel().apply { this.name = resolved }
}

/** 规则的目标必须在目录内。缺省指针或失效名称不能覆盖单据原有的有效账本。 */
internal class CategoryBooks(private val names: Set<String>, private val defaultName: String) {
    fun requested(name: String, original: String): String {
        val requested = name.trim()
        if (requested == DefaultData.DEFAULT_BOOK_NAME && original.isNotBlank() && original != requested) return ""
        return requested.takeIf { it in names }.orEmpty()
    }

    fun target(original: String, requested: String = "", fixed: String = "", remote: Boolean = false): String {
        val name = fixed.ifBlank { requested }.ifBlank { original }
        // 一木账本可能尚未同步，不能拿其他账本的目录替它作出决策。
        if ((remote || fixed.isNotBlank()) && name.isNotBlank() && name != DefaultData.DEFAULT_BOOK_NAME) return name
        return resolveBookName(name, names, defaultName)
    }
}
