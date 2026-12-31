/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.decisionTrace
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.tools.CategoryPath

private val json get() = McpJsonRpc.gson

internal fun ExternalBillModel.reviewTrace() = reviewPayload().categoryTrace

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
internal fun ExternalBillModel.withReviewData(data: ExternalReviewPayload, state: ReviewState): ExternalBillModel {
    val audit = data.mergeAudit
    val updated = if (audit?.winnerSide == "remote") {
        val trace = data.categoryTrace ?: CategoryTrace(result = path())
        data.copy(mergeAudit = audit.copy(winnerSnapshot = remoteSnapshot(trace, data.appDataId ?: 0L)))
    } else data
    return copy(reviewState = state.value, suggestedPatchJson = updated.encode())
}

internal fun ReviewSuggestion.decision(row: ExternalBillModel): CategoryTrace {
    val result = CategoryPath.join(category, subCategory).ifEmpty { row.path() }
    return trace?.copy(result = result) ?: CategoryTrace(
        method = when { fromRule -> "rule"; fromAi -> "ai"; else -> "fallback" },
        originalCategory = row.path(), result = result,
    )
}

/** 原单与本地来源已确认是同一笔。只把仍未写回的分类差异留作建议。 */
internal suspend fun ExternalBillModel.recordFusion(
    before: ExternalBillModel, local: BillInfoModel, decision: ReviewSuggestion,
): ExternalBillModel {
    val closed = before.reviewStatus?.closed == true
    val previous = before.reviewPayload()
    if (closed && previous.mergeAudit?.mergeMode == "manual") return this

    val classified = decision.fromRule || decision.fromAi
    val keepSuggestion = before.reviewStatus == ReviewState.PENDING && !classified && before.path() == path()
    val data = when {
        keepSuggestion -> previous
        !closed && classified -> decision.changes(this)
        else -> ExternalReviewPayload()
    }
    val state = when {
        closed -> requireNotNull(before.reviewStatus)
        data.hasChanges -> ReviewState.PENDING
        before.reviewStatus == ReviewState.DUPLICATE || before.path() != path() -> ReviewState.APPLIED
        else -> ReviewState.REVIEWED
    }
    val trace = when {
        closed || keepSuggestion -> previous.categoryTrace ?: CategoryTrace(originalCategory = before.path(), result = path())
        classified -> decision.decision(before)
        else -> decision.decision(before).copy(result = path())
    }
    val sourceId = reviewSource(before, state)
    val audit = MergeAudit("merged", "auto", "remote", local.id,
        remoteSnapshot(trace, sourceId), local.localSnapshot())
    val payload = data.copy(
        appDataId = sourceId, categoryTrace = trace, mergeAudit = audit,
        baseline = if (state == ReviewState.PENDING && !keepSuggestion) reviewFields() else data.baseline,
    )
    return copy(origin = ExternalBillOrigin.EXTERNAL_AUTO.value, reviewState = state.value,
        suggestedPatchJson = payload.encode())
}

/** 人工决议的彩色一侧取已确认的最终值，保留被替代的原始一侧。双远端去重时写在保留的镜像上。 */
internal suspend fun ExternalBillModel.archiveResolution(
    review: ExternalBillModel, local: BillInfoModel?, selected: BillInfoModel?, resolution: DuplicateResolution,
): ExternalBillModel {
    val data = review.reviewPayload()
    val source = data.appDataId ?: reviewSource(review, ReviewState.DUPLICATE)
    val original = data.categoryTrace ?: CategoryTrace(originalCategory = review.path(), result = review.path())
    val remoteBefore = data.originalRemote
        ?: review.remoteSnapshot(original, source)
    val localWins = resolution == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
    val both = resolution == DuplicateResolution.KEEP_BOTH
    val state = if (localWins) ReviewState.APPLIED else ReviewState.IGNORED
    val trace = original.copy(method = "manual", result = path())
    val remoteAfter = remoteSnapshot(trace, source)
    val localBefore = local?.localSnapshot() ?: data.originalLocal
    var evidence = ExternalReviewPayload(appDataId = source, categoryTrace = trace)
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
        evidence = evidence.copy(mergeAudit = audit)
    }
    return copy(reviewState = state.value, suggestedPatchJson = evidence.encode())
}
