/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.refund

import androidx.room.withTransaction
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RefundMatchMetadata.Income
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.metadata
import org.ezbook.server.ledger.yimu.YiMuBillLocks
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.consumptionDigest
import org.ezbook.server.ledger.yimu.linkBill
import org.ezbook.server.ledger.yimu.originDigest
import org.ezbook.server.ledger.yimu.sameVersion
import org.ezbook.server.ledger.yimu.withFingerprint
import org.ezbook.server.ledger.yimu.withOrigin
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.tools.roundAmount

internal fun RefundMatchModel.withIncome(step: Income?) = copy(reason = metadata.copy(income = step).encode())

/** v1.3.6 在新增收入前只写 confirmed。断连、进程退出都可能没有收入关联，不能据此自动重发。 */
internal fun RefundMatchModel.needsIncomeCheck(linked: Boolean): Boolean {
    if (status != "confirmed") return false
    metadata.income?.let { return it == Income.VERIFY }
    if (errorMessage == RefundExecutor.UNVERIFIED_INCOME) return true
    return strategy == RefundExecutor.B && !linked
}

/** 队列和直接执行使用同一阶段判断。只有同台一木的未决项才占用原单。 */
internal suspend fun AppDatabase.syncableDrafts(endpoint: Long): List<BillInfoModel> {
    val drafts = billInfoDao().queryNoSync()
    if (drafts.isEmpty()) return drafts
    val holds = refundMatchDao().unfinished(endpoint)
    if (holds.isEmpty()) return drafts
    val blocked = holds.filter {
        it.needsIncomeCheck(mcpWriteAuditDao().activeForBill(it.localBillId, endpoint).isNotEmpty())
    }
    val ids = blocked.mapTo(hashSetOf()) { it.localBillId }
    val targets = blocked.mapTo(hashSetOf()) { it.targetRemoteId }.apply { remove("") }
    return drafts.filterNot { it.id in ids || it.extendData in targets && RefundDetector.isRefundSignal(it) }
}

/** 已退余额包括一木原有退款，绝不能小于本地已核销金额。 */
internal fun ExternalBillModel.covers(amount: Double, applied: List<RefundMatchModel>): Boolean =
    amount.isFinite() && amount > 0 && money.isFinite() && refundedAmount >= 0 &&
        applied.none { it.matchType == "full" } && applied.sumOf { it.refundAmount }.roundAmount() <= refundedAmount &&
        amount <= RefundEligibility.remaining(this)

/** 只供缓冲区确认。保留原单和草稿的确认快照，已删除草稿的旧记录也能独立核实。 */
@ConsistentCopyVisibility
data class PendingRefund internal constructor(
    val match: RefundMatchModel,
    val draft: BillInfoModel?,
    val original: ExternalBillModel?,
    val endpoint: Long,
    internal val incomeId: String?,
) {
    // 老版本可能在冲减成功、补标签失败后删除草稿。此时应核对原消费净额，不是查找退款收入。
    val adjustment = draft == null && match.strategy == RefundExecutor.A && match.matchType == "partial"
    val needsVerification = match.needsIncomeCheck(incomeId != null) ||
        (draft == null && match.status == "confirmed" && (match.strategy == RefundExecutor.B || adjustment))
    val canRelease = needsVerification && incomeId == null
}

enum class RefundDecision { POSTED, NOT_POSTED }

/** 核实只处理本地收尾，不调用一木写接口。锁顺序与正常提交一致。 */
object RefundVerification {
    suspend fun pending(endpoint: Long): List<PendingRefund> {
        val db = Db.get()
        return db.withTransaction {
            db.refundMatchDao().unfinished(endpoint).map { db.snapshot(it, endpoint) }
        }
    }

    suspend fun protectedDraft(id: Long) = Db.get().refundMatchDao().unfinishedForBill(id)

    private suspend fun AppDatabase.snapshot(match: RefundMatchModel, endpoint: Long): PendingRefund {
        val draft = billInfoDao().queryId(match.localBillId)
        val origin = externalBillDao().find("yimu_mcp", match.targetRemoteId)?.takeIf { it.belongsToEndpoint(endpoint) }
        val link = mcpWriteAuditDao().activeForBill(match.localBillId, endpoint).firstOrNull()
        return PendingRefund(match, draft, origin, endpoint, link?.remoteBillId)
    }

    suspend fun resolve(review: PendingRefund, decision: RefundDecision): Boolean {
        val row = review.match
        val db = Db.get()
        return YiMuBillLocks.run(row.localBillId, listOfNotNull(row.targetRemoteId, review.incomeId)) {
            val changed = db.withTransaction {
                val boundary = review.endpoint
                if (boundary < YiMuEndpoint.lastChange() || boundary > 0 && row.createdAt <= boundary ||
                    db.refundMatchDao().byId(row.id) != row) return@withTransaction false
                val now = db.snapshot(row, boundary)
                if (!now.needsVerification || now.draft != review.draft || now.incomeId != review.incomeId) {
                    return@withTransaction false
                }
                val draft = now.draft
                if (draft != null && (draft.groupId != -1L || draft.extendData != row.targetRemoteId ||
                        draft.money != row.refundAmount || !RefundDetector.isRefundSignal(draft))) return@withTransaction false
                when (decision) {
                    RefundDecision.NOT_POSTED -> {
                        if (!now.canRelease || draft?.state == BillState.Synced) return@withTransaction false
                        // 未入账只解除拦截。草稿仍保留原选择和打标进度，孤儿不补建账单。
                        val retry = row.withIncome(if (draft == null) null else Income.READY).copy(
                            status = if (draft == null) "superseded" else "failed",
                            errorMessage = "", updatedAt = System.currentTimeMillis(),
                        )
                        check(db.refundMatchDao().update(retry) == 1)
                        if (draft != null) db.billInfoDao().updateSyncError(draft.id, "")
                    }
                    RefundDecision.POSTED -> {
                        val target = now.original ?: return@withTransaction false
                        if (review.original?.sameVersion(target) != true || !db.settle(now, target)) return@withTransaction false
                    }
                }
                true
            }
            if (changed) {
                YiMuSyncBatch.invalidate(row.localBillId)
                YiMuSyncBatch.mirrorChanged(row.targetRemoteId)
                BillExportSignal.notifyCommitted()
            }
            changed
        }
    }

    private suspend fun AppDatabase.settle(review: PendingRefund, target: ExternalBillModel): Boolean {
        val row = review.match
        val draft = review.draft
        val base = SettingUtils.baseCurrency()
        val applied = refundMatchDao().activeForTargets(listOf(target.remoteId), review.endpoint)
            .filter { it.status == "applied" }
        if (target.type != "expense" || target.isExcluded || !target.covers(row.refundAmount, applied) ||
            row.hasSelection && !row.matchesProof(target) || draft != null && !target.eligible(draft, base)) return false
        val balance = (target.refundedAmount + row.refundAmount).roundAmount()
        val digest = applied.firstNotNullOfOrNull { it.originDigest } ?: target.consumptionDigest()
        val settled = row.withIncome(null).withOrigin(digest, target.money, balance).copy(
            status = "applied", matchType = if (balance == target.money) "full" else "partial",
            errorMessage = "", updatedAt = System.currentTimeMillis(),
        )
        check(externalBillDao().update(target.copy(refundedAmount = balance).withFingerprint()) == 1)
        check(refundMatchDao().update(settled) == 1)
        if (draft != null) {
            // 只关联当前端点中可唯一印证的真实退款收入，绝不把原消费 ID 伪装成收入回执。
            if (review.incomeId == null) {
                val minute = draft.time / 60_000 * 60_000
                val income = externalBillDao().ledgerRange(minute, minute + 59_999).singleOrNull {
                    it.belongsToEndpoint(review.endpoint) && it.type == "income" && it.money == row.refundAmount &&
                        it.bookName == target.bookName && it.remark.endsWith("(#${target.remoteId})") &&
                        RefundEligibility.acceptsCurrency(draft, it, base)
                }
                if (income != null && !mcpWriteAuditDao().wasAdded(income.remoteId, review.endpoint)) {
                    linkBill(draft.id, income.remoteId, "link", review.endpoint, this)
                }
            }
            billInfoDao().updateStatus(draft.id, BillState.Synced)
        }
        return true
    }
}
