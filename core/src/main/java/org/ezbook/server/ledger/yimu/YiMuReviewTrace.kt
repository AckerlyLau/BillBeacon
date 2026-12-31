/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.mcp.McpJsonRpc

private val json get() = McpJsonRpc.gson

internal fun ExternalBillModel.reviewData(): JsonObject =
    runCatching { JsonParser.parseString(suggestedPatchJson).asJsonObject }.getOrNull() ?: JsonObject()

/** 结案只留本地证据，不保留任何可执行字段。兼容旧版只有 appDataId 的建议。 */
internal fun JsonObject.evidence() = args(
    "appDataId" to get("appDataId"), "categoryTrace" to get("categoryTrace"), "mergeAudit" to get("mergeAudit"),
)

/** 只留下本次审阅会写入的字段基准，不复制备注或原始响应。 */
internal fun ExternalBillModel.reviewBaseline() = args(
    "type" to type, "category" to category, "sub_category" to subCategory,
    "book" to bookName, "account" to account,
)

internal fun ExternalBillModel.reviewTrace(): CategoryTrace? =
    reviewData()["categoryTrace"]?.let { json.fromJson(it, CategoryTrace::class.java) }

internal fun ExternalBillModel.remoteSnapshot(trace: CategoryTrace, sourceId: Long) =
    toDisplayBill().copy(app = "com.wangc.bill", channel = "一木 MCP", appDataId = sourceId,
        categoryTrace = json.toJson(trace))

internal fun BillInfoModel.localSnapshot(): BillInfoModel = copy(
    categoryTrace = categoryTrace.ifBlank {
        val model = if (generateByAi()) ruleName.removeSuffix(" 生成") else ""
        json.toJson(CategoryTrace(result = cateName, recognitionModel = model))
    },
    syncError = "",
)

/** 局部成功（例如仅标签待补）也要让缓冲区的胜出快照与一木已确认字段一致。 */
internal fun ExternalBillModel.withReviewData(data: JsonObject, state: String): ExternalBillModel {
    val audit = data["mergeAudit"]?.asJsonObject
    if (audit != null && audit.str("winnerSide") == "remote") {
        val trace = json.fromJson(data["categoryTrace"], CategoryTrace::class.java) ?: CategoryTrace(result = path())
        val sourceId = data["appDataId"]?.asLong ?: 0L
        audit.add("winnerSnapshot", json.toJsonTree(remoteSnapshot(trace, sourceId)))
    }
    return copy(reviewState = state, suggestedPatchJson = data.toString())
}

internal fun ReviewSuggestion.decision(row: ExternalBillModel): CategoryTrace {
    val result = listOf(category, subCategory).filter(String::isNotBlank).joinToString(" - ").ifEmpty { row.path() }
    return trace?.copy(result = result) ?: CategoryTrace(
        method = when { fromRule -> "rule"; fromAi -> "ai"; else -> "fallback" },
        originalCategory = row.path(), result = result,
    )
}

/** 原单与本地来源已确认是同一笔。只把仍未写回的分类差异留作建议。 */
internal suspend fun ExternalBillModel.recordFusion(
    before: ExternalBillModel, local: BillInfoModel, decision: ReviewSuggestion,
): ExternalBillModel {
    val closed = before.reviewState in setOf("applied", "ignored")
    val previous = before.reviewData()
    if (closed && previous["mergeAudit"]?.asJsonObject?.str("mergeMode") == "manual") return this

    val classified = decision.fromRule || decision.fromAi
    val keepSuggestion = before.reviewState == "pending" && !classified && before.path() == path()
    val data = when {
        keepSuggestion -> previous
        !closed && classified -> decision.changes(this)
        else -> JsonObject()
    }
    val state = when {
        closed -> before.reviewState
        data.size() != 0 -> "pending"
        before.reviewState == "duplicate_suspected" || before.path() != path() -> "applied"
        else -> "reviewed"
    }
    val trace = when {
        closed || keepSuggestion -> before.reviewTrace() ?: CategoryTrace(originalCategory = before.path(), result = path())
        classified -> decision.decision(before)
        else -> decision.decision(before).copy(result = path())
    }
    if (state == "pending" && !keepSuggestion) data.add("baseline", reviewBaseline())
    val sourceId = reviewSource(before, state)
    val audit = MergeAudit("merged", "auto", "remote", local.id,
        remoteSnapshot(trace, sourceId), local.localSnapshot())
    data.addProperty("appDataId", sourceId)
    data.add("categoryTrace", json.toJsonTree(trace))
    data.add("mergeAudit", json.toJsonTree(audit))
    return copy(origin = "external_auto", reviewState = state, suggestedPatchJson = data.toString())
}

/** 人工决议的彩色一侧取已确认的最终值，保留被替代的原始一侧。双远端去重时写在保留的镜像上。 */
internal suspend fun ExternalBillModel.archiveResolution(
    review: ExternalBillModel, local: BillInfoModel?, selected: BillInfoModel?, resolution: DuplicateResolution,
): ExternalBillModel {
    val data = review.reviewData()
    val source = review.reviewSourceId() ?: reviewSource(review, "duplicate_suspected")
    val original = review.reviewTrace() ?: CategoryTrace(originalCategory = review.path(), result = review.path())
    val remoteBefore = data["originalRemote"]?.let { json.fromJson(it, BillInfoModel::class.java) }
        ?: review.remoteSnapshot(original, source)
    val localWins = resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
    val both = resolution == DuplicateResolution.KEEP_BOTH
    val state = if (localWins) "applied" else "ignored"
    val trace = original.copy(method = "manual", result = path())
    val remoteAfter = remoteSnapshot(trace, source)
    val localBefore = local?.localSnapshot() ?: data["originalLocal"]?.let { json.fromJson(it, BillInfoModel::class.java) }
    val evidence = args("appDataId" to source, "categoryTrace" to trace)
    if (localBefore != null) {
        val localAfter = (selected ?: localBefore).localSnapshot().copy(state = BillState.Synced)
        if (localWins) {
            localAfter.cateName = path()
            localAfter.bookName = bookName
            localAfter.accountNameFrom = account
            localAfter.remark = remark
            localAfter.setTagList(tags())
        }
        if (localAfter.categoryPair() != localBefore.categoryPair()) {
            localAfter.categoryTrace = json.toJson(localBefore.decisionTrace().copy(
                method = "manual", originalCategory = localBefore.cateName, result = localAfter.cateName,
            ))
        }
        val audit = MergeAudit(
            kind = if (both) "kept_both" else "merged", mergeMode = "manual",
            winnerSide = if (localWins) "local" else "remote", localBillId = localBefore.id,
            winnerSnapshot = if (localWins) localAfter else remoteAfter,
            loserSnapshot = when {
                localWins -> remoteBefore
                both -> localAfter
                else -> localBefore
            },
        )
        evidence.add("mergeAudit", json.toJsonTree(audit))
    }
    return copy(reviewState = state, suggestedPatchJson = evidence.toString())
}
