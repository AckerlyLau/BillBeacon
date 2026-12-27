package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.analysis.BillService
import org.ezbook.server.analysis.CategoryProcessor
import org.ezbook.server.analysis.resolveBookByNameOrDefault
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.settings.SettingUtils

data class ReviewSuggestion(
    val category: String = "", val subCategory: String = "", val account: String = "",
    val book: String = "", val tags: List<String> = emptyList(), val type: String = "",
    val confidence: Double = 1.0, val remark: String = "",
    val fromRule: Boolean = false, val fromAi: Boolean = false,
) {
    internal fun changes(row: ExternalBillModel): JsonObject {
        val direction = type.takeIf { it in listOf("expense", "income") && it != row.type && category.isNotBlank() }
        val parent = category.takeIf { it.isNotBlank() && (it != row.category || direction != null) }
        val child = subCategory.takeIf {
            it != row.subCategory && (it.isNotBlank() || parent != null || category.isNotBlank() && category == row.category)
        }
        return args(
            "type" to direction, "category" to parent, "sub_category" to child,
            "book" to book.takeIf { it.isNotBlank() && it != row.bookName },
            "account" to account.takeIf { it.isNotBlank() && it != row.account },
            "tags" to (tags.cleanTags() - row.tagNames().toSet()).ifEmpty { null },
        )
    }
}

internal fun List<String>.cleanTags() = map(String::trim).filter(String::isNotEmpty).distinct()
internal fun ExternalBillModel.tagNames() = JsonParser.parseString(tagsJson).asJsonArray.map { it.asString }.cleanTags()

private val fallbackCategories = setOf("", "其他", "其它", "未分类", "Other")
internal fun String.isFallbackCategory() = substringBefore('-').trim() in fallbackCategories
internal fun String.explicitBook(defaultBook: String = DefaultData.DEFAULT_BOOK_NAME) =
    trim().takeUnless { it == DefaultData.DEFAULT_BOOK_NAME || it == defaultBook.trim() }.orEmpty()

/** 分类脚本仍使用原入口。只有脚本或实际映射命中才是确定性来源，目录展开本身不算规则。 */
internal suspend fun reviewRules(
    row: ExternalBillModel, local: BillInfoModel? = null, allowAi: Boolean = local == null,
    localAi: Boolean = local?.generateByAi() == true && !local.cateName.isFallbackCategory(),
): ReviewSuggestion {
    if (row.type !in listOf("expense", "income")) return ReviewSuggestion()
    val original = listOf(row.category, row.subCategory).filter(String::isNotBlank).joinToString(" - ")
    val merchant = local?.shopName.orEmpty().takeUnless { it.trim() in BillMerger.paymentChannels }
    val note = row.remark.takeUnless { it.trim() in BillMerger.paymentChannels }.orEmpty()
    val item = local?.shopItem.orEmpty()
    val bill = BillInfoModel(
        type = if (row.type == "expense") BillType.Expend else BillType.Income, money = row.money,
        time = row.time, bookName = row.bookName, cateName = original, fee = local?.fee ?: row.fee,
        accountNameFrom = local?.accountNameFrom.orEmpty().ifBlank { local?.accountNameTo.orEmpty() }.ifBlank { row.account },
        shopName = if (local == null) row.remark else merchant ?: note.ifBlank { row.location },
        shopItem = when {
            local == null -> row.remark
            merchant != null -> item
            else -> listOf(item, row.location).filter(String::isNotBlank).distinct().joinToString(" ").ifBlank { note }
        },
        remark = row.remark, channel = local?.channel.orEmpty(), ruleName = local?.ruleName.orEmpty(),
        app = local?.app.orEmpty().ifBlank { "com.wangc.bill" },
    )
    val (input, raw) = BillService().use { it.categoryRule(bill) }
    val rule = raw ?: JsonObject()
    val book = rule.str("book").takeIf { name ->
        name.isNotBlank() && Db.get().bookNameDao().load().any { it.name == name }
    }.orEmpty()
    // 多渠道不把一木的明确账本改成另一账本；要用实际保留的目录校验分类。
    val targetBook = if (local == null) book.ifBlank { row.bookName } else
        row.bookName.explicitBook().ifBlank { book.explicitBook() }.ifBlank { local.bookName }
    val target = resolveBookByNameOrDefault(targetBook)
    val tool = CategoryTool()
    val categories = tool.loadCategories(target.remoteId, bill.type)
    val scripted = rule.str("category").trim().takeUnless { it.isFallbackCategory() }.orEmpty()
    val source = scripted.ifBlank { local?.cateName?.takeUnless { it.isFallbackCategory() } ?: original }
    bill.cateName = source
    val mappings = Db.get().categoryMapDao().loadWithoutLimit()
    val mapping = mappings.firstOrNull { it.name == source && it.name.isNotEmpty() && it.mapName.isNotEmpty() }
    val mapped = CategoryProcessor { mappings }.setCategoryMap(bill, categories)
    // 映射只统一目录名，不会把 AI 识别升级成确定性分类。脚本直接命中则按规则裁决。
    val fromRule = (scripted.isNotBlank() || !localAi && mapping != null && mapping.mapName != source) &&
        !bill.cateName.isFallbackCategory()
    if (local != null && categories.isNotEmpty() && mapped == null && !bill.cateName.isFallbackCategory() &&
        bill.cateName != original && (fromRule || original.isFallbackCategory())) {
        return ReviewSuggestion(confidence = 0.0)
    }
    var proposed = mapped ?: if (categories.isEmpty()) bill.cateName else original
    val ai = allowAi && SettingUtils.featureAiAvailable()
    var inferred = false
    val needsCategory = if (local == null) proposed.isBlank() || proposed == original
        else original.isFallbackCategory() && proposed.isFallbackCategory()
    if (ai && !fromRule && needsCategory && SettingUtils.aiCategoryRecognition()) {
        val selected = tool.execute(input.toString(), bill.app, DataType.DATA, categories)
        if (!selected.isNullOrBlank() && !selected.isFallbackCategory() &&
            selected != CategoryTool.fallbackCategory(CategoryTool.categoryPaths(categories))) {
            proposed = selected
            inferred = selected != original
        }
    }
    bill.cateName = proposed
    val (parent, child) = when {
        proposed == original -> row.category to row.subCategory
        row.type == "income" -> proposed to ""
        else -> bill.categoryPair()
    }
    AssetsMap().setAssetsMap(bill, useAi = false, createPlaceholders = false)
    if (local == null && bill.accountNameFrom == row.account && ai && SettingUtils.aiAssetMapping()) {
        AssetsMap().setAssetsMap(bill, useAi = true)
        inferred = inferred || bill.accountNameFrom != row.account
    }
    val tags = rule.field("tags")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }
        ?: rule.str("tags", "tag").split(',', '，').map(String::trim)
    return ReviewSuggestion(parent, child, bill.accountNameFrom, book, tags, confidence = if (inferred) 0.7 else 1.0,
        remark = rule.str("remark"), fromRule = fromRule, fromAi = inferred || localAi && !fromRule)
}
