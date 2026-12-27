package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.BillService
import org.ezbook.server.analysis.CategoryProcessor
import org.ezbook.server.analysis.resolveBookByNameOrDefault
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.settings.SettingUtils

data class ReviewSuggestion(
    val category: String = "", val subCategory: String = "", val account: String = "",
    val book: String = "", val tags: List<String> = emptyList(), val type: String = "",
    val confidence: Double = 1.0, val remark: String = "",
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

/** 复用原分类脚本的六参数入口。没有明确规则的账本、无效分类和兜底 AI 分类不覆盖原单。 */
internal suspend fun reviewRules(row: ExternalBillModel, local: BillInfoModel? = null): ReviewSuggestion {
    if (row.type !in listOf("expense", "income")) return ReviewSuggestion()
    val original = listOf(row.category, row.subCategory).filter(String::isNotBlank).joinToString(" - ")
    val bill = BillInfoModel(
        type = if (row.type == "expense") BillType.Expend else BillType.Income, money = row.money,
        time = row.time, bookName = row.bookName, cateName = original,
        accountNameFrom = local?.accountNameFrom.orEmpty().ifBlank { local?.accountNameTo.orEmpty() }.ifBlank { row.account },
        shopName = local?.shopName.orEmpty().ifBlank { row.remark },
        shopItem = local?.shopItem.orEmpty().ifBlank { row.remark }, remark = row.remark,
        channel = local?.channel.orEmpty(), ruleName = local?.ruleName.orEmpty(),
        app = local?.app.orEmpty().ifBlank { "com.wangc.bill" },
    )
    val (input, raw) = BillService().use { it.categoryRule(bill) }
    val rule = raw ?: JsonObject()
    val book = rule.str("book").takeIf { name ->
        name.isNotBlank() && Db.get().bookNameDao().load().any { it.name == name }
    }.orEmpty()
    val target = resolveBookByNameOrDefault(book.ifBlank { row.bookName })
    val tool = CategoryTool()
    val categories = tool.loadCategories(target.remoteId, bill.type)
    val processor = CategoryProcessor()
    val fromRule = rule.str("category").takeUnless { it in listOf("其他", "其它", "未分类") }.orEmpty()
    bill.cateName = fromRule.ifBlank { local?.takeIf { it.hasValidCategory() }?.cateName ?: original }
    val mapped = processor.setCategoryMap(bill, categories)
    if (local != null && categories.isNotEmpty() && mapped == null &&
        bill.hasValidCategory() && bill.cateName != original) {
        // 真实目录无法确认目标时留给用户复核，不自动写入另一个账本或收支方向的类别。
        return ReviewSuggestion(confidence = 0.0)
    }
    var proposed = mapped ?: bill.cateName.takeIf { categories.isEmpty() && it != original }.orEmpty()
    // 本地识别时已经允许过 AI 兜底；跨渠道自动补全不再把本地商户等发给模型。
    val ai = local == null && SettingUtils.featureAiAvailable()
    var inferred = false
    if (ai && SettingUtils.aiCategoryRecognition() && fromRule.isBlank() && (proposed.isBlank() || proposed == original)) {
        val selected = tool.execute(input.toString(), bill.app, DataType.DATA, categories)
        if (!selected.isNullOrBlank() && selected != CategoryTool.fallbackCategory(CategoryTool.categoryPaths(categories))) {
            proposed = selected
            inferred = selected != original
        }
    }
    bill.cateName = proposed
    val (parent, child) = if (proposed == original) row.category to row.subCategory else bill.categoryPair()
    AssetsMap().setAssetsMap(bill, useAi = false, createPlaceholders = false)
    if (bill.accountNameFrom == row.account && ai && SettingUtils.aiAssetMapping()) {
        AssetsMap().setAssetsMap(bill, useAi = true)
        inferred = inferred || bill.accountNameFrom != row.account
    }
    val tags = rule.field("tags")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }
        ?: rule.str("tags", "tag").split(',', '，').map(String::trim)
    // 当前 AI 分类/资产工具不返回置信度，因此只允许确定性规则自动写回。
    return ReviewSuggestion(parent, child, bill.accountNameFrom, book, tags, confidence = if (inferred) 0.7 else 1.0,
        remark = rule.str("remark"))
}
