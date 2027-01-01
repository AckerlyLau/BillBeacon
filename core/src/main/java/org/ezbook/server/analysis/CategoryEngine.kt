/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.analysis

import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.CategoryPath
import org.ezbook.server.tools.safeGetString

/** 分类必须通过目标目录校验。即使没有有效分类，记忆规则也可能指定了账本、备注或标签。 */
internal data class CategoryChoice(
    val trace: CategoryTrace,
    val book: String,
    val requestedBook: String,
    val remark: String,
    val tags: List<String>,
) {
    val category get() = trace.result
    val fromRule get() = trace.method == "rule" || trace.method == "cloud_rule"
}

/** 一次识账或双侧复核共用同一套目录、映射与 AI 开关。 */
internal class CategoryEngine private constructor(
    private val evaluator: CategoryRuleEvaluator,
    private val books: Map<String, BookNameModel>,
    private val directory: CategoryBooks,
    private val processor: CategoryProcessor,
    val aiEnabled: Boolean,
) {
    companion object {
        suspend fun load(evaluator: CategoryRuleEvaluator, allowAi: Boolean = true): CategoryEngine {
            val db = evaluator.db
            val mappings = db.categoryMapDao().loadWithoutLimit()
            val books = db.bookNameDao().load().associateBy { it.name }
            return CategoryEngine(evaluator, books, CategoryBooks(books.keys, SettingUtils.bookName()),
                CategoryProcessor { mappings }, allowAi && SettingUtils.featureAiAvailable() && SettingUtils.aiCategoryRecognition())
        }
    }

    private val tool = CategoryTool(evaluator.db)
    private val catalogs = mutableMapOf<Pair<String, BillType>, List<CategoryModel>>()

    suspend fun catalog(book: String, bill: BillInfoModel): List<CategoryModel> {
        val id = books[book]?.remoteId ?: return emptyList()
        val type = CategoryTool.categoryType(bill.type) ?: return emptyList()
        return catalogs.getOrPut(id to type) { tool.loadCategories(id, type) }
    }

    suspend fun classify(
        bill: BillInfoModel, dataType: DataType, original: ExternalBillModel? = null,
        fixedBook: String = "", localId: Long = bill.id, remoteId: String = original?.remoteId.orEmpty(),
        localAi: Boolean = false, localCategory: String = "",
    ): CategoryChoice {
        val trial = bill.copy()
        var ruleBook = ""
        var remark = ""
        val tags = mutableSetOf<String>()
        fun target() = directory.target(bill.bookName, ruleBook, fixedBook, remote = original != null)
        fun choice(trace: CategoryTrace) = CategoryChoice(trace, target(), ruleBook, remark, tags.toList())

        val input = categoryRuleInput(bill.takeIf { original == null }, original)
        for (cloud in listOf(false, true)) {
            val rule = evaluator.evaluate(trial, cloudOnly = cloud, input = input) ?: continue
            if (ruleBook.isBlank()) ruleBook = directory.requested(rule.safeGetString("book"), bill.bookName)
            if (remark.isBlank()) remark = rule.safeGetString("remark")
            val rawTags = rule["tags"] ?: rule["tag"]
            val names = if (rawTags != null && rawTags.isJsonArray) {
                rawTags.asJsonArray.filter { it.isJsonPrimitive }.map { it.asString }
            } else rule.safeGetString("tags", rule.safeGetString("tag")).split(',', '，')
            tags += names.map(String::trim).filter(String::isNotEmpty)
            val candidate = rule.safeGetString("category")
            val resolved = processor.resolve(candidate, catalog(target(), bill), trial.decisionTrace())
            if (resolved != null) return choice(resolved)
        }

        val categories = catalog(target(), bill)
        // 只有双边复核会传入已完成的本地分类。新单忽略识别器附带的 cateName，按规则、云端、AI 依次判定。
        if (original == null && !localCategory.isUnclassified()) {
            // 原单的规则可能已停用。旧分类可以作候选，但不能拿旧命中记录作为当前自动改写授权。
            val prior = bill.decisionTrace().takeIf { it.result == localCategory && it.method == "ai" } ?: CategoryTrace()
            val recognized = processor.resolve(localCategory, categories, prior)
            if (recognized != null) return choice(when {
                localAi || prior.method == "ai" -> recognized.copy(method = "ai")
                recognized.mappedFrom.isNotEmpty() -> recognized.copy(method = "rule")
                else -> recognized
            })
        }

        // 原分类不参加规则或映射。两侧已有相同有效结果时，也无需再请 AI 复核一次。
        if (original != null && localCategory.isNotEmpty() &&
            CategoryTool.resolveCategoryPath(original.categoryPath(), categories) == localCategory
        ) return choice(CategoryTrace(result = localCategory))
        if (!aiEnabled) return choice(CategoryTrace())

        return choice(classifyWithHistory(evaluator.db, tool, processor, bill.copy(bookName = target()), dataType, categories,
            original, localId, remoteId))
    }

    suspend fun arbitrate(
        merged: BillInfoModel, row: ExternalBillModel, localCategory: String, yimuCategory: String, extra: List<String>,
    ) = classifyWithHistory(evaluator.db, tool, processor, merged, DataType.DATA, catalog(merged.bookName, merged), row,
        localCategory = localCategory, yimuCategory = yimuCategory, extra = extra)
}

private fun ExternalBillModel.categoryPath() = CategoryPath.join(category, subCategory)
