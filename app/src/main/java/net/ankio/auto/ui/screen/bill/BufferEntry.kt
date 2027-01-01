/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.bill

import net.ankio.auto.R
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.yimu.DuplicateSnapshot
import org.ezbook.server.ledger.yimu.ExternalReviewPayload
import org.ezbook.server.ledger.yimu.MergeAudit
import org.ezbook.server.ledger.yimu.ReviewState
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.ledger.yimu.toDisplayBill
import org.ezbook.server.refund.PendingRefund
import org.ezbook.server.tools.CategoryPath

enum class BufferFilter(val label: Int) {
    ALL(R.string.data_filter_all), PENDING_REVIEW(R.string.buffer_reviews),
    UNCOMMITTED(R.string.buffer_uncommitted), COMMITTED(R.string.buffer_committed),
}

enum class BufferStatus(val label: Int) {
    UNCOMMITTED(R.string.buffer_waiting), FAILED(R.string.buffer_retry_pending), COMMITTED(R.string.buffer_committed),
    REFUND(R.string.refund_verify_status),
    CATEGORY(R.string.buffer_category), DUPLICATE(R.string.buffer_duplicate),
    APPLIED(R.string.buffer_applied), IGNORED(R.string.buffer_ignored), REVIEWED(R.string.buffer_reviewed),
}

data class ReviewPatch(
    val localBillId: Long = 0,
    val appDataId: Long = 0,
    val recommended: String = "",
    val changes: List<String> = emptyList(),
    val suggestedBill: BillInfoModel? = null,
    val categoryTrace: CategoryTrace? = null,
    val mergeAudit: MergeAudit? = null,
)

/** 单条复核的修正与记忆选择。这里只存独立草稿，不改变列表投影或数据库记录。 */
class ReviewEdits(
    bill: BillInfoModel,
    val rememberCategory: Boolean,
    val rememberAsset: Boolean = false,
    val fieldsChanged: Boolean = true,
) {
    val bill = bill.copy()
}

internal fun ExternalBillModel.reviewPatch(): ReviewPatch? {
    val patch = ExternalReviewPayload.decode(suggestedPatchJson) ?: return null
    val fields = patch.fields
    return ReviewPatch(
        patch.localBillId ?: 0L, patch.appDataId ?: 0L, patch.recommended.orEmpty(),
        buildList {
            fun change(before: String, after: String?) {
                if (!after.isNullOrBlank() && before != after) add(if (before.isBlank()) after else "$before → $after")
            }
            change(bookName, fields.book)
            change(CategoryPath.join(category, subCategory), CategoryPath.join(fields.category ?: category, fields.subCategory ?: subCategory))
            change(account, fields.account)
            change(type, fields.type)
            patch.tags.forEach { add("+ $it") }
        },
        suggestedBill = if (reviewStatus == ReviewState.PENDING) copy(
            category = fields.category ?: category, subCategory = fields.subCategory ?: subCategory,
            bookName = fields.book ?: bookName, type = fields.type ?: type, account = fields.account ?: account,
        ).toDisplayBill() else null,
        categoryTrace = patch.categoryTrace,
        mergeAudit = patch.mergeAudit,
    )
}

sealed class BufferEntry(
    val key: String, val displayBill: BillInfoModel, val appDataId: Long, val status: BufferStatus,
) {
    val time get() = displayBill.time
    val filter get() = when (status) {
        BufferStatus.UNCOMMITTED, BufferStatus.FAILED, BufferStatus.REFUND -> BufferFilter.UNCOMMITTED
        BufferStatus.DUPLICATE, BufferStatus.CATEGORY -> BufferFilter.PENDING_REVIEW
        else -> BufferFilter.COMMITTED
    }
    val actionable get() = filter != BufferFilter.COMMITTED

    // 已有外部操作的退款必须逐笔处理，不能进入批量删除或提交。
    val batchable get() = actionable && (this !is Local || refund == null)

    // onResume 会重建投影，只有底层数据发生变化才需要用户重新确认。
    internal fun matches(current: BufferEntry?): Boolean {
        if (current == null || key != current.key || status != current.status) return false
        return when (this) {
            is Local -> current is Local && bill == current.bill && refund == current.refund
            is CategoryReview -> current is CategoryReview && external == current.external
            is DuplicateReview -> current is DuplicateReview && external == current.external &&
                local == current.local && linkedTargets == current.linkedTargets
        }
    }

    class Local(val bill: BillInfoModel, val refund: PendingRefund? = null) : BufferEntry(
        if (refund?.needsVerification == true) "refund:${refund.match.id}" else "local:${bill.id}",
        bill, bill.appDataId, when {
            refund?.needsVerification == true -> BufferStatus.REFUND
            bill.state == BillState.Synced -> BufferStatus.COMMITTED
            bill.state == BillState.Wait2Edit -> BufferStatus.UNCOMMITTED
            else -> BufferStatus.FAILED
        },
    )

    open class CategoryReview(val external: ExternalBillModel, val suggestedPatch: ReviewPatch) :
        BufferEntry("review:${external.id}", external.toDisplayBill(), suggestedPatch.appDataId, when (external.reviewStatus) {
            ReviewState.IGNORED -> BufferStatus.IGNORED
            ReviewState.APPLIED -> BufferStatus.APPLIED
            ReviewState.REVIEWED -> BufferStatus.REVIEWED
            else -> BufferStatus.CATEGORY
        })

    /** 合并解决的是重复问题，仍可能有一条独立的分类建议需要处理。 */
    class Merged(external: ExternalBillModel, patch: ReviewPatch, val audit: MergeAudit) :
        CategoryReview(external, patch)

    class DuplicateReview(
        val external: ExternalBillModel, val local: BillInfoModel?, val recommendedSide: String, sourceId: Long,
        val categoryTrace: CategoryTrace? = null, linkedRemoteIds: List<String> = emptyList(),
    ) : BufferEntry("review:${external.id}", external.toDisplayBill(), sourceId, BufferStatus.DUPLICATE) {
        internal val linkedTargets = linkedRemoteIds.toSet()
        val snapshot = DuplicateSnapshot(external, local, linkedRemoteIds)
        val recommendation get() = if (local != null && recommendedSide == "local")
            DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL else DuplicateResolution.KEEP_REMOTE
    }
}
