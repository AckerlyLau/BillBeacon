/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel

/** remaining 包含本轮失败后仍需处理的条目。 */
data class AutoMergeSummary(val merged: Int, val remaining: Int, val failed: Int = 0)

internal suspend fun mergePendingDuplicates(config: YiMuMcpConfig): AutoMergeSummary {
    val db = Db.get()
    val dao = db.externalBillDao()
    val client by lazy {
        if (config.enabled && config.silentWrite) YiMuConnection.client(config) else null
    }
    var merged = 0
    var failed = 0
    for (old in dao.pending()) {
        if (!old.belongsToEndpoint(config.endpointChangedAt) || old.reviewStatus != ReviewState.DUPLICATE) continue
        currentCoroutineContext().ensureActive()
        try {
            val id = old.duplicateLocalId() ?: continue
            val local = db.billInfoDao().queryId(id) ?: continue
            val result = recheckPair(old, local, "buffer", config.mergeLevel, client,
                mode = config.reviewMode, endpointChangedAt = config.endpointChangedAt) ?: continue
            if (result.failed) failed++ else if (result.row.reviewStatus != ReviewState.DUPLICATE) merged++
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 单条回读或处理失败保留原待办，不重放写请求。
            failed++
        }
    }
    return AutoMergeSummary(merged, dao.pending().count {
        it.belongsToEndpoint(config.endpointChangedAt) && it.reviewStatus == ReviewState.DUPLICATE
    }, failed)
}

internal suspend fun reviewMergedSources(
    id: Long, mergeLevel: String, client: YiMuMcpClient?,
    analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
    mode: String = "suggest", endpointChangedAt: Long = client?.endpointChangedAt ?: 0L,
) {
    if (YiMuMergeLevel.parse(mergeLevel) == YiMuMergeLevel.OFF) return
    val db = Db.get()
    val local = db.billInfoDao().queryId(id)?.takeIf { it.auto } ?: return
    val dao = db.externalBillDao()
    val link = db.mcpWriteAuditDao().activeForBill(id, endpointChangedAt).firstOrNull()
    val old = if (link != null) dao.find("yimu_mcp", link.remoteBillId)
        else dao.pending().firstOrNull { it.belongsToEndpoint(endpointChangedAt) && it.duplicateLocalId() == id }
    if (old == null || !old.belongsToEndpoint(endpointChangedAt) || old.billOrigin == ExternalBillOrigin.SELF_WRITTEN || old.reviewStatus?.closed == true) return
    if (old.reviewStatus == ReviewState.DUPLICATE && old.duplicateLocalId() != id) return
    recheckPair(old, local, "merged", mergeLevel, client, analyze, mode, endpointChangedAt)
}

/** 只认领本次复核的一对，排队后先确认仍是原来的待办，避免重复回读或补发。 */
private suspend fun recheckPair(
    old: ExternalBillModel, local: BillInfoModel, origin: String, mergeLevel: String, client: YiMuMcpClient?,
    analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
    mode: String = "suggest", endpointChangedAt: Long = client?.endpointChangedAt ?: 0L,
): FusionResult? = YiMuBillLocks.run(local.id, listOf(old.remoteId)) {
    val db = Db.get()
    if (local.isChild() || old.remoteId.isBlank() || db.externalBillDao().byId(old.id) != old ||
        db.billInfoDao().queryId(local.id) != local || YiMuSyncBatch.detached(local.id)) return@run null
    val start = System.currentTimeMillis()
    val remote = if (client == null) old else client.readOne(old.remoteId).mergeRemote(old, start, endpointChangedAt) ?: return@run null
    if (YiMuSyncBatch.stale(old.remoteId) || YiMuSyncBatch.detached(local.id) ||
        db.externalBillDao().byId(old.id) != old || db.billInfoDao().queryId(local.id) != local) return@run null
    // 融合策略先按最新原额、币种、时间窗及方向校验。冲突也要保留最新镜像，避免离线重跑又认领旧额。
    reconcilePair(client, remote, local, origin, mergeLevel, client != null, analyze, mode, endpointChangedAt)
}
