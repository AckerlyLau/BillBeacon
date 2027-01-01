/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.bill

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.App
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.ui.screen.billeditor.rememberBillSettings
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.ledger.LedgerSyncResult
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.ReviewState
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.reviewStatus
import org.ezbook.server.refund.PendingRefund
import org.ezbook.server.refund.RefundDecision
import org.ezbook.server.refund.RefundVerification
import org.ezbook.server.tools.runCatchingExceptCancel

/** 缓冲区的读取和写入边界。投影仅用于展示，确认后以当时的副本提交。 */
internal object BufferRepository {
    val retentionDays get() = PrefManager.localBillCacheDays
    val endpoint get() = PrefManager.yimuEndpointChangedAt
    val yiMuSelected get() = PrefManager.bookApp == YiMuSentinelCoordinator.PACKAGE

    fun setRetention(days: Int) {
        PrefManager.localBillCacheDays = days
        App.pruneBillCache()
    }

    suspend fun load(days: Int, endpoint: Long): List<BufferEntry> = withContext(Dispatchers.IO) {
        loadBuffer(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong()), endpoint)
    }

    suspend fun source(entry: BufferEntry) = if (entry.appDataId > 0L) AppDataAPI.get(entry.appDataId) else null

    suspend fun isCurrentDraft(bill: BillInfoModel): Boolean =
        bill.state != BillState.Synced && BillAPI.get(bill.id) == bill && !RefundVerification.protectedDraft(bill.id)

    suspend fun verify(refund: PendingRefund, decision: RefundDecision): Boolean =
        yiMuSelected && endpoint == refund.endpoint && RefundVerification.resolve(refund, decision)

    suspend fun merge() = withContext(Dispatchers.IO) {
        YiMuMcpAPI.autoMergeDuplicates(PrefManager.yimuConfig())
    }

    suspend fun process(
        entry: BufferEntry, reject: Boolean, resolution: DuplicateResolution?, edits: ReviewEdits?,
    ): LedgerSyncResult {
        val result = runCatchingExceptCancel { apply(entry, reject, resolution, edits) }.getOrElse {
            return LedgerSyncResult.failed((it as? McpException)?.message ?: autoApp.getString(R.string.buffer_unavailable))
        }
        if (result.success && edits != null) {
            rememberBillSettings(edits.bill, edits.rememberCategory, edits.rememberAsset && PrefManager.featureAssetManage)
        }
        return result
    }

    private suspend fun apply(
        entry: BufferEntry, reject: Boolean, resolution: DuplicateResolution?, edits: ReviewEdits?,
    ): LedgerSyncResult {
        return when (entry) {
            is BufferEntry.Local -> {
                val hold = entry.refund
                if (hold?.needsVerification == true || hold != null && (reject || !yiMuSelected || hold.endpoint != endpoint) ||
                    hold == null && RefundVerification.protectedDraft(entry.bill.id)) {
                    return LedgerSyncResult.failed(autoApp.getString(R.string.refund_verify_before_retry))
                }
                if (reject) LedgerSyncResult(BillAPI.removeIfCurrent(entry.bill)) else BillTool.syncBill(entry.bill.copy())
            }
            is BufferEntry.CategoryReview -> {
                val config = PrefManager.yimuConfig()
                if (!entry.external.belongsToEndpoint(config.endpointChangedAt)) {
                    return LedgerSyncResult.failed(autoApp.getString(R.string.yimu_edit_changed))
                }
                if (reject) YiMuMcpAPI.ignoreReview(entry.external.id)
                else {
                    if (!PrefManager.usesYiMuLedger()) return LedgerSyncResult.failed(autoApp.getString(R.string.buffer_unavailable))
                    YiMuMcpAPI.applyReview(config, entry.external.id,
                        categoryOverride = edits?.bill?.cateName)
                }
                LedgerSyncResult(true)
            }
            is BufferEntry.DuplicateReview -> if (reject) {
                AppAdapterManager.ignoreDuplicate(entry.external.id, entry.snapshot)
            } else AppAdapterManager.resolveDuplicate(
                entry.external.id, resolution ?: entry.recommendation,
                editedBill = edits?.takeIf { it.fieldsChanged }?.bill, snapshot = entry.snapshot,
            )
        }
    }
}

internal suspend fun loadBuffer(
    since: Long, endpoint: Long = PrefManager.yimuEndpointChangedAt,
): List<BufferEntry> {
    val locals = BillAPI.bufferBills(since).getOrThrow().associateBy { it.id }
    val base = PrefManager.baseCurrency
    val folded = mutableSetOf<Long>()
    val entries = mutableListOf<BufferEntry>()
    // 从退款记录出发，以便旧版已删除本地草稿时仍能核实，且不受保留天数限制。
    val refunds = RefundVerification.pending(endpoint)
    for (pending in refunds.filter { it.needsVerification }) {
        folded += pending.match.localBillId
        val display = pending.draft ?: BillInfoModel(
            type = BillType.IncomeRefund, state = BillState.Edited, money = pending.match.refundAmount,
            time = pending.match.createdAt, bookName = pending.original?.bookName.orEmpty(),
            currency = pending.original?.currency.orEmpty(),
        )
        entries += BufferEntry.Local(display, pending)
    }
    val refundsByDraft = refunds.associateBy { it.match.localBillId }
    val reviews = YiMuMcpAPI.bufferReviews(since, endpoint)
    val links = YiMuMcpAPI.duplicateLinks(reviews, endpoint)
    for (row in reviews) {
        val patch = row.reviewPatch() ?: ReviewPatch()
        if (row.reviewStatus == ReviewState.DUPLICATE) {
            val id = patch.localBillId
            val local = locals[id] ?: if (id > 0) BillAPI.bufferSource(id) else null
            if (local != null) folded += id
            val remoteInfo = row.toDedupCandidate(base)
            val localInfo = local?.toDedupCandidate(base)
            val side = when {
                local == null -> "remote"
                remoteInfo != null && localInfo != null -> DuplicateDetector.recommendSide(remoteInfo, localInfo)
                else -> patch.recommended
            }
            entries += BufferEntry.DuplicateReview(row, local, side, patch.appDataId, patch.categoryTrace, links[id].orEmpty())
        } else if (patch.mergeAudit != null) {
            folded += patch.mergeAudit.localBillId
            entries += BufferEntry.Merged(row, patch, patch.mergeAudit)
        } else entries += BufferEntry.CategoryReview(row, patch)
    }
    locals.values.filterNot { it.id in folded }.mapTo(entries) { BufferEntry.Local(it, refundsByDraft[it.id]) }
    return entries.sortedByDescending { it.time }
}
