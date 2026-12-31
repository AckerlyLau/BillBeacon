/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel

/** 真实复核只能选用当前账本中已有的分类，按完整路径建测试目录。 */
internal suspend fun AppDatabase.seedExpenseBook(book: String, vararg paths: String) {
    val bookId = "book-$book"
    bookNameDao().insertOrReplace(BookNameModel().apply { remoteId = bookId; name = book })
    val all = paths.flatMap { listOf(it.substringBefore(" - "), it) }.distinct()
    all.forEachIndexed { index, path ->
        categoryDao().insert(CategoryModel().apply {
            name = path.substringAfter(" - ")
            remoteId = "$bookId-$index"
            remoteBookId = bookId
            remoteParentId = if (" - " in path) "$bookId-${all.indexOf(path.substringBefore(" - "))}" else "-1"
            type = BillType.Expend
        })
    }
}
