/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal

/** 写前查重、哨兵认领、用户复核使用同一入口。只在落地时开 Room 事务。 */
internal val reviewGate = Mutex()

internal fun changedBill(): Nothing =
    throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")

internal fun ExternalBillModel.asInput() =
    BillInput(
        type, money, time, category, subCategory, account, bookName, remark, tagNames(), isExcluded,
        notBudget = isNotBudget, location = location, currency = currency,
    )

internal data class FusionResult(val row: ExternalBillModel, val failed: Boolean = false)

private suspend fun sourcesFor(remoteId: String, local: BillInfoModel, endpointChangedAt: Long): List<BillInfoModel> {
    val db = Db.get()
    val linked = db.mcpWriteAuditDao().contexts(listOf(remoteId), endpointChangedAt).map { it.local }
    val children = mutableListOf<BillInfoModel>()
    val parents = (listOf(local) + linked).distinctBy { it.id }.map { parent ->
        val group = db.billInfoDao().queryGroup(parent.id)
        children.addAll(group)
        // 首笔识别结果原地变为父单，展示名已无法区分 AI 与规则。使用保留的原始来源重建分析上下文。
        if (group.isEmpty() || parent.appDataId <= 0) return@map parent
        val rule = db.dataDao().ruleById(parent.appDataId)
        if (rule.isNullOrBlank()) parent else parent.copy(ruleName = rule)
    }
    return parents + children
}

/** 调用者持有 reviewGate。自动合并只做差量补全，不删除、不新增、不切换到 URI。 */
internal suspend fun reconcilePair(
    client: YiMuMcpClient?, remote: ExternalBillModel, local: BillInfoModel, origin: String,
    mergeLevel: String, allowWrite: Boolean,
    analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
    mode: String = "suggest", endpointChangedAt: Long = client?.endpointChangedAt ?: 0L,
): FusionResult {
    val db = Db.get()
    val bills = db.billInfoDao()
    val dao = db.externalBillDao()
    val expected = dao.find(remote.source, remote.remoteId)
    if (local.isChild() || bills.queryId(local.id) != local || remote.remoteId.isBlank()) changedBill()
    val prior = expected?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
    if (!remote.belongsToEndpoint(endpointChangedAt) || prior != null && prior.reviewState != remote.reviewState) changedBill()
    val closed = remote.reviewState in setOf("applied", "ignored")
    val pending = remote.reviewState == "duplicate_suspected"
    if (pending && remote.duplicateLocalId() != local.id) changedBill()
    val base = SettingUtils.baseCurrency()

    suspend fun queue(trace: CategoryTrace? = null, failed: Boolean = false): FusionResult {
        // 人工已处理的远端单不能翻案；不相容的新来源也不能被标作已提交。
        if (closed) {
            // 哨兵跳过即可，写前查重则必须明确中止，不能向提交方返回成功。
            if (origin == "pre_insert") changedBill()
            return FusionResult(remote)
        }
        val review = db.withTransaction {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            if (bills.queryId(local.id) != local) changedBill()
            // update_bill 已经成功而标签失败时，以获确认的镜像为准。
            val latest = dao.find(remote.source, remote.remoteId)
            if (latest != expected && latest?.reviewState != remote.reviewState) changedBill()
            val row = if (latest == expected) remote else requireNotNull(latest)
            when {
                pending -> {
                    // 再次分析只更新分类证据，不能覆盖人工确认依赖的两份原始快照。
                    val updated = if (trace == null || trace == row.reviewTrace()) row else {
                        val data = row.reviewData()
                        data.add("categoryTrace", McpJsonRpc.gson.toJsonTree(trace))
                        row.copy(suggestedPatchJson = data.toString())
                    }
                    updated.copy(id = dao.upsert(updated))
                }
                // 已挂靠的来源后来缺少汇率或方向变化时，不为推荐算法虚构本币金额。
                local.toDedupCandidate(base) == null || row.toDedupCandidate(base) == null ->
                    saveReview(row, "duplicate_suspected", args("localBillId" to local.id, "origin" to origin))
                else -> saveDuplicate(row, local, origin, trace)
            }
        }
        if (!pending) notifyReview(review)
        return FusionResult(review, failed)
    }

    val sources = sourcesFor(remote.remoteId, local, endpointChangedAt)
    val policy = YiMuFusionPolicy(remote, sources, YiMuMergeLevel.parse(mergeLevel), SettingUtils.bookName())
    suspend fun isProtected() = remote.refundedAmount > 0 || (prior?.refundedAmount ?: 0.0) > 0 ||
        db.refundMatchDao().hasActiveLink(local.id, remote.remoteId, endpointChangedAt) ||
        db.mcpWriteAuditDao().ledgerLinks(sources.map { it.id }, emptyList(), endpointChangedAt).any { it.remoteBillId != remote.remoteId }

    if (isProtected() || !policy.isCandidate(base, duplicateWindow()) ||
        closed && !policy.compatibleSources()) return queue()
    val plan = when {
        !closed -> policy.plan(db.assetsDao().load(), analyze, mode) ?: return queue()
        // 已修正分类的自动合并单仍可用迟到的短信补全账户，不能重做分类或翻案。
        remote.reviewState == "applied" && remote.reviewData()["mergeAudit"]?.asJsonObject?.str("mergeMode") == "auto" ->
            policy.plan(db.assetsDao().load(), {
                ReviewSuggestion(remote.category, remote.subCategory, trace = remote.reviewTrace())
            }, mode) ?: return queue()
        else -> FusionPlan()
    }

    // 规则和 AI 分析期间允许编辑、退款或切换账本。仅挂靠来源时也要复核端点。
    YiMuEndpoint.checkCurrent(endpointChangedAt)
    if (bills.queryId(local.id) != local || dao.find(remote.source, remote.remoteId) != expected ||
        sourcesFor(remote.remoteId, local, endpointChangedAt) != sources) changedBill()
    val trace = plan.classification.trace
    if (isProtected() || plan.reviewOnly) return queue(trace)
    val update = plan.update.takeIf { allowWrite }
    var written = false
    if (client != null && update != null) {
        try {
            client.updateLinkedBill(remote.remoteId, 0, update, true, remote)
            written = true
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { queue(trace) } }
            throw e
        } catch (e: McpException) {
            // 仅分类写回被拒时，来源仍可挂靠。原单缺失、目标不符及其他补全失败仍保留人工核对。
            if (e.toolFailure != McpException.ToolFailure.OTHER ||
                !(plan.classification.fromRule || plan.classification.fromAi) ||
                update.copy(category = remote.category, subCategory = remote.subCategory) != remote.asInput()
            ) return queue(trace, failed = true)
        }
    }
    val result = withContext(NonCancellable) {
        db.withTransaction {
            YiMuEndpoint.checkCurrent(endpointChangedAt, written)
            if (bills.queryId(local.id) != local) changedBill()
            val latest = dao.find(remote.source, remote.remoteId)
            if (!written && expected != latest) changedBill()
            val row = if (written) requireNotNull(latest) else remote
            val saved = row.recordFusion(remote, local, plan.classification)
            val id = dao.upsert(saved)
            linkBill(local.id, remote.remoteId, "link", endpointChangedAt)
            bills.updateStatus(local.id, BillState.Synced)
            YiMuSyncBatch.mirrorChanged(remote.remoteId)
            saved.copy(id = id)
        }
    }
    BillExportSignal.notifyCommitted()
    if (remote.reviewState != "pending") notifyReview(result)
    return FusionResult(result)
}
