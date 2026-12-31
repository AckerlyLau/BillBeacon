package org.ezbook.server.analysis

import com.google.gson.Gson
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.rule.CategoryRuleSpec

/** 只记录实际参与这次分类的依据。规则变更或历史清理不应改变旧单的解释。 */
data class CategoryTrace(
    val method: String = "fallback",
    val rule: String = "",
    val mappedFrom: String = "",
    val mappedTo: String = "",
    val aiModel: String = "",
    val similar: List<SimilarBill> = emptyList(),
    val originalCategory: String = "",
    val result: String = "",
    val reason: String = "",
    val recognitionModel: String = "",
    val localCategory: String = "",
    val yimuCategory: String = "",
    val arbitration: Boolean = false,
)

data class SimilarBill(
    val dateTime: String,
    val amount: Double,
    val book: String,
    val detail: String,
    val channel: String,
    val category: String,
    val similarity: Double,
)

private val gson = Gson()

fun BillInfoModel.decisionTrace(): CategoryTrace =
    runCatching { gson.fromJson(categoryTrace, CategoryTrace::class.java) }.getOrNull()
        ?: CategoryTrace(result = cateName)

internal fun BillInfoModel.recordDecision(trace: CategoryTrace) {
    val recognition = if (generateByAi()) ruleName.removeSuffix(" 生成") else trace.recognitionModel
    categoryTrace = gson.toJson(trace.copy(recognitionModel = recognition))
}

internal fun CategoryRuleModel.conditionSummary(): String {
    val spec = CategoryRuleSpec.parse(element)
    return buildString {
        spec.conditions.forEachIndexed { i, condition ->
            if (i > 0) append(if (spec.isAnd(i)) " && " else " || ")
            append(condition["text"]?.toString()?.ifBlank { null } ?: condition["content"] ?: condition["type"])
        }
    }
}
