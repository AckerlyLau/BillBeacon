/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.http.api

import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.CategoryModel

/** 选择器按账本和方向读取一份完整目录，搜索及切换父类无需逐项查库。 */
suspend fun CategoryAPI.selectorRows(bookId: String, type: BillType): List<CategoryModel> =
    coreCall(emptyList()) { Db.get().categoryDao().loadByBookAndType(bookId, type.name) }
