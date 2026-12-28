package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.analysis.BillService
import org.ezbook.server.analysis.CategoryProcessor
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.classifyWithHistory
import org.ezbook.server.analysis.decisionTrace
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
    val trace: CategoryTrace? = null,
) {
    /** 单边新单必须明确授权且命中高置信规则；多来源融合另按合并档位裁决。 */
    internal fun canApplySingle(mode: String) =
        mode == "auto_apply" && fromRule && !fromAi && confidence >= 0.85

    internal fun autoCategory(level: YiMuMergeLevel, mode: String) = mode == "auto_apply" ||
        fromRule && (level == YiMuMergeLevel.STANDARD || level == YiMuMergeLevel.AGGRESSIVE)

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
internal fun BillInfoModel.hasAiCategory() =
    generateByAi() || categoryTrace.isNotBlank() && decisionTrace().method == "ai"

internal fun String.explicitBook(defaultBook: String = DefaultData.DEFAULT_BOOK_NAME) =
    trim().takeUnless { it == DefaultData.DEFAULT_BOOK_NAME || it == defaultBook.trim() }.orEmpty()

/** 分类脚本仍使用原入口。只有脚本或实际映射命中才是确定性来源，目录展开本身不算规则。 */
internal suspend fun reviewRules(
    row: ExternalBillModel, local: BillInfoModel? = null, allowAi: Boolean = true,
    localAi: Boolean = local?.hasAiCategory() == true && !local.cateName.isFallbackCategory(),
): ReviewSuggestion {
    if (row.type !in listOf("expense", "income")) return ReviewSuggestion()
    val original = row.path()
    val merchant = local?.shopName?.takeUnless { it.isBlank() || it.trim() in BillMerger.paymentChannels }
    val note = row.remark.takeUnless { it.trim() in BillMerger.paymentChannels }.orEmpty()
    val item = local?.shopItem.orEmpty()
    val bill = BillInfoModel(
        type = if (row.type == "expense") BillType.Expend else BillType.Income, money = row.money,
        time = row.time, bookName = row.bookName, cateName = original, fee = local?.fee ?: row.fee,
        accountNameFrom = local?.accountNameFrom.orEmpty().ifBlank { local?.accountNameTo.orEmpty() }.ifBlank { row.account },
        shopName = merchant ?: note.ifBlank { row.location },
        shopItem = when {
            local == null -> row.remark
            merchant != null -> item
            else -> listOf(item, row.location).filter(String::isNotBlank).distinct().joinToString(" ").ifBlank { note }
        },
        remark = listOf(row.remark, local?.remark.orEmpty()).filter(String::isNotBlank).distinct().joinToString(" "),
        channel = local?.channel.orEmpty(), ruleName = local?.ruleName.orEmpty(),
        app = local?.app.orEmpty().ifBlank { "com.wangc.bill" },
    )
    // 已下载的通用分类脚本可能总有猜测，不能用它代替用户规则或跳过独立的 AI 复核。
    val (_, raw) = BillService().use { it.categoryRule(bill, includeCloud = false) }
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
    val mappings = Db.get().categoryMapDao().loadWithoutLimit()
    fun mappingFor(value: String) = mappings.firstOrNull {
        value.isNotBlank() && it.name == value && it.mapName.isNotBlank() && it.mapName != value
    }
    // 一木原分类上的明确映射同样有效。目录展开、AI 来源上单纯的名称规范化不算规则命中。
    val localCategory = local?.cateName?.takeUnless { it.isFallbackCategory() }
    val source = when {
        scripted.isNotEmpty() -> scripted
        localCategory != null && !localAi && mappingFor(localCategory) != null -> localCategory
        mappingFor(original) != null -> original
        else -> localCategory ?: original
    }
    bill.cateName = source
    val mapping = mappingFor(source)
    val mapped = CategoryProcessor { mappings }.setCategoryMap(bill, categories)
    val valid = !bill.cateName.isFallbackCategory() && (mapped != null || categories.isEmpty())
    val fromRule = valid && (scripted.isNotBlank() || mapping != null && (!localAi || source == original))
    var proposed = if (valid) bill.cateName else original
    val ai = allowAi && SettingUtils.featureAiAvailable()
    var inferred = false
    val trace = when {
        fromRule -> bill.decisionTrace().copy(
            method = if (scripted.isNotBlank()) "rule" else "mapping",
            mappedFrom = if (mapping != null) source else "",
            mappedTo = if (mapping != null) proposed else "",
            originalCategory = original, result = proposed,
        )
        ai && SettingUtils.aiCategoryRecognition() -> {
            // 包括已有明确分类的一木单。原分类只是弱参考，不能阻断对合并后上下文的复核。
            bill.bookName = target.name
            val selected = classifyWithHistory(tool, bill, DataType.DATA, categories, row, local?.id ?: 0L)
            if (!selected.isNullOrBlank() && !selected.isFallbackCategory()) {
                proposed = selected
                inferred = true
            }
            bill.decisionTrace().copy(result = proposed)
        }
        local != null && valid && localCategory != null -> local.decisionTrace().copy(
            originalCategory = original, result = proposed,
        )
        else -> CategoryTrace(originalCategory = original, result = proposed)
    }
    bill.cateName = proposed
    val (parent, child) = when {
        proposed == original -> row.category to row.subCategory
        row.type == "income" -> proposed to ""
        else -> bill.categoryPair()
    }
    val categoryFromAi = inferred || localAi && !fromRule && valid
    AssetsMap().setAssetsMap(bill, useAi = false, createPlaceholders = false)
    if (local == null && bill.accountNameFrom == row.account && ai && SettingUtils.aiAssetMapping()) {
        AssetsMap().setAssetsMap(bill, useAi = true)
        inferred = inferred || bill.accountNameFrom != row.account
    }
    val tags = rule.field("tags")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }
        ?: rule.str("tags", "tag").split(',', '，').map(String::trim)
    return ReviewSuggestion(parent, child, bill.accountNameFrom, book, tags, confidence = if (inferred) 0.7 else 1.0,
        remark = rule.str("remark"), fromRule = fromRule, fromAi = categoryFromAi, trace = trace)
}
