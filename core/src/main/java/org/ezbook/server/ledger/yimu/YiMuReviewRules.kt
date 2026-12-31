package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import org.ezbook.server.analysis.AssetsMap
import org.ezbook.server.analysis.CategoryChoice
import org.ezbook.server.analysis.CategoryEngine
import org.ezbook.server.analysis.CategoryRuleEvaluator
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.analysis.isUnclassified
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.engine.JsExecutor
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

    internal fun changes(row: ExternalBillModel): ExternalReviewPayload {
        val direction = type.takeIf { it in listOf("expense", "income") && it != row.type && category.isNotBlank() }
        val parent = category.takeIf { it.isNotBlank() && (it != row.category || direction != null) }
        val child = subCategory.takeIf {
            it != row.subCategory && (it.isNotBlank() || parent != null || category.isNotBlank() && category == row.category)
        }
        return ExternalReviewPayload(
            fields = ReviewFields(
                type = direction, category = parent, subCategory = child,
                book = book.takeIf { it.isNotBlank() && it != row.bookName },
                account = account.takeIf { it.isNotBlank() && it != row.account },
            ),
            tags = tags.cleanTags() - row.tagNames().toSet(),
        )
    }
}

internal fun List<String>.cleanTags() = map(String::trim).filter(String::isNotEmpty).distinct()
internal fun ExternalBillModel.tagNames() = JsonParser.parseString(tagsJson).asJsonArray.map { it.asString }.cleanTags()

internal fun String.isFallbackCategory() = isUnclassified()
internal fun BillInfoModel.hasAiCategory() =
    generateByAi() || categoryTrace.isNotBlank() && decisionTrace().method == "ai"

internal fun String.explicitBook(defaultBook: String = DefaultData.DEFAULT_BOOK_NAME) =
    trim().takeUnless { it == DefaultData.DEFAULT_BOOK_NAME || it == defaultBook.trim() }.orEmpty()

/** 一木只有备注。独立一木侧沿用双字段约定，不能把备注补进已有识别上下文的空字段。 */
internal fun ExternalBillModel.ruleInput(): BillInfoModel {
    val note = remark.trim()
    return BillInfoModel(
        type = YiMuBillType.from(this.type)?.local ?: BillType.Transfer,
        money = money, time = time, bookName = bookName, fee = fee,
        accountNameFrom = account, accountNameTo = toAccount,
        shopName = note, shopItem = note, remark = note, app = "com.wangc.bill",
    )
}

/** 双侧规则相互隔离。一木没有商户/商品字段，只把同一份备注分别代入。 */
internal suspend fun reviewRules(
    row: ExternalBillModel, local: BillInfoModel? = null, allowAi: Boolean = true,
    localAi: Boolean = local?.hasAiCategory() == true && !local.cateName.isFallbackCategory(),
    sources: List<BillInfoModel> = emptyList(),
): ReviewSuggestion {
    if (row.type !in listOf("expense", "income")) return ReviewSuggestion()
    val original = row.path()
    val db = Db.get()
    val remote = row.ruleInput()
    // 融合时以最终保留的账本为准；规则指定的不同账本仍交给合并强度判断。
    val fixedBook = if (local == null) "" else row.bookName.explicitBook().ifBlank { local.bookName.explicitBook() }
    val ai = allowAi && SettingUtils.featureAiAvailable()
    val (left, right, trace) = JsExecutor().use { js ->
        val engine = CategoryEngine.load(CategoryRuleEvaluator(db, js), ai)
        val left = local?.let {
            engine.classify(it, DataType.DATA, fixedBook = fixedBook, remoteId = row.remoteId,
                localAi = localAi, localCategory = it.cateName)
        }
        val right = engine.classify(remote, DataType.DATA, original = row,
            fixedBook = fixedBook.ifBlank { left?.requestedBook.orEmpty() }, localId = local?.id ?: 0L,
            localCategory = left?.category.orEmpty())
        val trace = if (local != null && left != null) {
            engine.combine(row, local, left, right, sources)
        } else right.trace.copy(result = right.category.ifBlank { original }, originalCategory = original)
        Triple(left, right, trace)
    }
    val bill = (local ?: remote).copy(cateName = trace.result,
        accountNameFrom = local?.accountNameFrom.orEmpty().ifBlank { local?.accountNameTo.orEmpty() }.ifBlank { row.account })
    val (parent, child) = when {
        trace.result == original -> row.category to row.subCategory
        row.type == "income" -> trace.result to ""
        else -> bill.categoryPair()
    }
    val fromAi = trace.method == "ai"
    var inferred = fromAi
    val assets = AssetsMap(db)
    assets.setAssetsMap(bill, useAi = false, createPlaceholders = false)
    if (local == null && bill.accountNameFrom == row.account && ai && SettingUtils.aiAssetMapping()) {
        assets.setAssetsMap(bill, useAi = true)
        inferred = inferred || bill.accountNameFrom != row.account
    }
    return ReviewSuggestion(parent, child, bill.accountNameFrom,
        book = left?.requestedBook.orEmpty().ifBlank { right.requestedBook },
        tags = (left?.tags.orEmpty() + right.tags).distinct(), confidence = if (inferred) 0.7 else 1.0,
        remark = left?.remark.orEmpty().ifBlank { right.remark },
        fromRule = trace.method == "rule" || trace.method == "cloud_rule", fromAi = fromAi, trace = trace)
}

private suspend fun CategoryEngine.combine(
    row: ExternalBillModel, local: BillInfoModel, left: CategoryChoice, right: CategoryChoice,
    sources: List<BillInfoModel>,
): CategoryTrace {
    val original = row.path()
    val localCat = left.category
    val yimuCat = right.category.ifBlank { original }
    val disagreement = when {
        localCat == yimuCat -> false
        localCat.isNotBlank() && !yimuCat.isFallbackCategory() -> true
        else -> !original.isFallbackCategory() && (localCat.ifBlank { yimuCat } != original)
    }
    if (aiEnabled && disagreement) {
        // 精确规则匹配需要单个真实商户名。仅仲裁时才拼入其它渠道的细节，保留每个词干独立参与相似度计算。
        val extra = listOf(row.remark) + sources.flatMap { listOf(it.shopName, it.shopItem, it.remark) }
        val merged = local.copy(bookName = right.book, money = row.money, time = row.time)
        val decision = arbitrate(merged, row, localCat, yimuCat, extra)
        // 仲裁失败时不依据某一侧的猜测静默改写一木。
        return decision.copy(result = decision.result.ifBlank { original })
    }
    val best = when {
        left.fromRule -> left
        right.fromRule -> right
        localCat.isNotEmpty() -> left
        else -> right
    }
    return best.trace.copy(originalCategory = original, localCategory = localCat,
        yimuCategory = yimuCat, result = best.category.ifBlank { original })
}
