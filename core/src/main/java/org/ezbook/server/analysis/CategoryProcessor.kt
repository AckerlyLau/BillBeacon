/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package org.ezbook.server.analysis

import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.tools.runCatchingExceptCancel

private val placeholders = setOf("", "其他", "其它", "未分类", "other", "uncategorized")
internal fun String.isUnclassified() = substringBefore('-').trim().lowercase() in placeholders

/** 正式识账、复核与试跑共用。仅接受当前目录中明确且唯一的非兜底分类。 */
internal fun validCategoryPath(target: String, categories: List<CategoryModel>): String? {
    if (target.isUnclassified()) return null
    return CategoryTool.resolveCategoryPath(target, categories)?.takeUnless { it.isUnclassified() }
}

/** 各分类来源只做一次精确映射，再在本账本、当前收支方向下解析唯一的完整路径。 */
class CategoryProcessor(
    private val loadMappings: suspend () -> List<CategoryMapModel> = {
        Db.get().categoryMapDao().loadWithoutLimit()
    }
) {
    internal suspend fun resolve(
        candidate: String, categories: List<CategoryModel>, trace: CategoryTrace,
    ): CategoryTrace? {
        val raw = candidate.trim()
        if (raw.isEmpty() || categories.isEmpty()) return null
        val mappings = runCatchingExceptCancel { loadMappings() }.getOrNull().orEmpty()
        val target = mappings.firstOrNull { it.name == raw && it.mapName.isNotBlank() }?.mapName?.trim() ?: raw
        val path = validCategoryPath(target, categories) ?: return null
        return if (raw == target) trace.copy(result = path)
            else trace.copy(mappedFrom = raw, mappedTo = path, result = path)
    }

    suspend fun setCategoryMap(billInfoModel: BillInfoModel, categories: List<CategoryModel>): String? {
        val trace = resolve(billInfoModel.cateName, categories, billInfoModel.decisionTrace()) ?: return null
        billInfoModel.cateName = trace.result
        billInfoModel.recordDecision(trace)
        return trace.result
    }
}

internal suspend fun resolveMappedCategory(
    bill: BillInfoModel,
    categories: List<CategoryModel>,
    processor: CategoryProcessor = CategoryProcessor()
): String? = processor.setCategoryMap(bill, categories)
