/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.analysis.CategoryTrace
import org.ezbook.server.analysis.recordDecision
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.Db
import org.ezbook.server.db.dao.BillContext
import org.ezbook.server.db.dao.LedgerLink
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal

internal fun changedBill(): Nothing =
    throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")

internal fun ExternalBillModel.asInput() =
    BillInput(
        type, money, time, category, subCategory, account, bookName, remark, tagNames(), isExcluded,
        notBudget = isNotBudget, location = location, currency = currency,
    )

internal data class FusionResult(val row: ExternalBillModel, val failed: Boolean = false, val linked: Boolean = false)

internal suspend fun sourcesFor(local: BillInfoModel, linked: List<BillContext>): List<BillInfoModel> {
    val db = Db.get()
    val children = mutableListOf<BillInfoModel>()
    val parents = (listOf(local) + linked.map { it.local }).distinctBy { it.id }.map { parent ->
        val group = db.billInfoDao().queryGroup(parent.id)
        // 已确认父单从存疑子单取得的有效卡号已在本地合并。不能再拿子单的猜测方向、备注和标签写回。
        children.addAll(if (parent.isUncertain()) group else group.filterNot { it.isUncertain() })
        // 首笔识别结果原地变为父单，展示名已无法区分 AI 与规则。使用保留的原始来源重建分析上下文。
        if (group.isEmpty() || parent.appDataId <= 0) return@map parent
        val rule = db.dataDao().ruleById(parent.appDataId)
        if (rule.isNullOrBlank()) parent else parent.copy(ruleName = rule)
    }
    return parents + children
}

/** 方向和分类由一木确认。保留本地原始金额、币种快照、来源和其它标志。 */
private fun BillInfoModel.confirmedBy(row: ExternalBillModel): BillInfoModel = alignTo(row).copy().apply {
    setFlag(BillInfoModel.FLAG_UNCERTAIN, false)
    bookName = row.bookName.ifBlank { bookName }
    cateName = row.path()
    if (rawAccountNameFrom.isBlank()) rawAccountNameFrom = accountNameFrom
    if (rawAccountNameTo.isBlank()) rawAccountNameTo = accountNameTo
    accountNameFrom = row.account.ifBlank { accountNameFrom }
    accountNameTo = row.toAccount.ifBlank { accountNameTo }
    recordDecision(CategoryTrace(result = cateName, yimuCategory = cateName))
}

private data class FusionSnapshot(
    val mirror: ExternalBillModel?,
    val sources: List<BillInfoModel>,
    val links: Set<LedgerLink>,
    val protected: Boolean,
)

/** 固定分析时真正要补的字段。回读后只把这些差量施加到新原单，不能用旧输入覆盖其它手改。 */
private class Enrichment(before: ExternalBillModel, input: BillInput) {
    val fields = ReviewFields(
        category = input.category.takeIf { it.isNotBlank() && it != before.category },
        subCategory = input.subCategory.takeIf { input.category.isNotBlank() && it != before.subCategory },
        book = input.book.takeIf { it.isNotBlank() && it != before.bookName },
        account = input.account.takeIf { it.isNotBlank() && it != before.account },
    )
    val remark = input.remark.takeIf { it != before.remark }
    val tags = input.tags.cleanTags() - before.tagNames().toSet()

    fun conflicts(before: ExternalBillModel, now: ExternalBillModel, base: String) =
        now.money != before.money || now.type != before.type || now.refundedAmount != before.refundedAmount ||
            !now.currency.ifBlank { base }.equals(before.currency.ifBlank { base }, ignoreCase = true) ||
            fields.conflicts(before.reviewFields(), now.reviewFields()) ||
            remark != null && now.remark != before.remark && now.remark != remark
}

/** 融合只能补资料和追加标签。远端分步确认，镜像与来源关联留给同一次本地提交。 */
private suspend fun YiMuMcpClient.enrich(
    row: ExternalBillModel, changes: Enrichment, confirmed: (ExternalBillModel) -> Unit,
) {
    val patch = changes.fields.pendingPatch(row.reviewFields(), row.type == "income").copy(
        remark = changes.remark?.takeUnless { it == row.remark },
    )
    var current = row
    if (patch != BillPatch()) {
        updateBill(row.remoteId, patch)
        current = row.copy(
            category = patch.category ?: row.category, subCategory = patch.subCategory ?: row.subCategory,
            remark = patch.remark ?: row.remark, bookName = patch.book ?: row.bookName,
            account = patch.account ?: row.account, syncedAt = System.currentTimeMillis(),
        ).withFingerprint()
        confirmed(current)
    }
    val additions = changes.tags - row.tagNames().toSet()
    if (additions.isNotEmpty()) {
        setBillTags(listOf(row.remoteId), add = additions)
        confirmed(current.copy(
            tagsJson = McpJsonRpc.gson.toJson(row.tagNames() + additions), syncedAt = System.currentTimeMillis(),
        ).withFingerprint())
    }
}

/** 先固定来源，规则和 AI 不占事务；仅同笔写回互斥，落库前再核对完整来源与镜像。 */
internal suspend fun reconcilePair(
    client: YiMuMcpClient?, remote: ExternalBillModel, local: BillInfoModel, origin: String,
    mergeLevel: String, allowWrite: Boolean,
    analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
    mode: String = "suggest", endpointChangedAt: Long = client?.endpointChangedAt ?: 0L,
): FusionResult = YiMuSyncBatch.run {
    val db = Db.get()
    val bills = db.billInfoDao()
    val dao = db.externalBillDao()
    val id = remote.remoteId
    val closed = remote.reviewStatus?.closed == true
    val pending = remote.reviewStatus == ReviewState.DUPLICATE
    val uncertain = local.isUncertain()
    if (local.isChild() || id.isBlank() || !remote.belongsToEndpoint(endpointChangedAt) ||
        pending && remote.duplicateLocalId() != local.id) changedBill()

    suspend fun snapshot(): FusionSnapshot {
        if (db !== Db.get() || bills.queryId(local.id) != local || YiMuSyncBatch.detached(local.id)) changedBill()
        val mirror = dao.find(remote.source, id)
        val prior = mirror?.takeIf { it.belongsToEndpoint(endpointChangedAt) }
        if (prior != null && prior.reviewState != remote.reviewState) changedBill()
        val audit = db.mcpWriteAuditDao()
        val linked = audit.contexts(listOf(id), endpointChangedAt)
        val sources = sourcesFor(local, linked)
        val links = audit.ledgerLinks(sources.map { it.id }, listOf(id), endpointChangedAt).toSet()
        val protected = remote.refundedAmount > 0 || (prior?.refundedAmount ?: 0.0) > 0 ||
            db.refundMatchDao().hasActiveLink(local.id, id, endpointChangedAt) ||
            links.any { it.remoteBillId != id } ||
            uncertain && (origin == "mirror" && prior != remote ||
                !linked.acceptsDraft(local, sources, endpointChangedAt))
        return FusionSnapshot(mirror, sources, links, protected)
    }

    val before = db.withTransaction { snapshot() }
    val base = SettingUtils.baseCurrency()
    val policy = YiMuFusionPolicy(remote, before.sources, YiMuMergeLevel.parse(mergeLevel), SettingUtils.bookName())
    val plan = when {
        before.protected || !policy.isCandidate(base, duplicateWindow()) || closed && !policy.compatibleSources() -> null
        uncertain -> policy.plan(emptyList(), null)
        !closed -> policy.plan(db.assetsDao().load(), analyze, mode)
        // 已修正分类的自动合并单仍可用迟到的短信补全账户，不能重做分类或翻案。
        remote.reviewStatus == ReviewState.APPLIED && remote.reviewPayload().mergeAudit?.mergeMode == "auto" ->
            policy.plan(db.assetsDao().load(), {
                ReviewSuggestion(remote.category, remote.subCategory, trace = remote.reviewTrace())
            }, mode)
        else -> FusionPlan()
    }

    var latest = remote
    var confirmed: ExternalBillModel? = null
    suspend fun verify(): Boolean {
        YiMuEndpoint.checkCurrent(endpointChangedAt, written = confirmed != null)
        val current = snapshot()
        if ((confirmed == null && YiMuSyncBatch.stale(id)) || current.mirror != before.mirror ||
            current.sources != before.sources || current.links != before.links || SettingUtils.baseCurrency() != base) changedBill()
        return !current.protected
    }

    suspend fun queue(trace: CategoryTrace?, failed: Boolean): FusionResult {
        // 来源已被用户更改或与原单冲突时，保持原草稿；不把存疑出口升级成疑重待办。
        if (uncertain || closed) {
            if (origin == "pre_insert") changedBill()
            return FusionResult(remote)
        }
        val review = db.withTransaction {
            verify()
            // update_bill 已成功而标签失败，不能退回原镜像。
            val row = confirmed ?: latest
            when {
                pending -> {
                    val updated = if (trace == null || trace == row.reviewTrace()) row else {
                        row.copy(suggestedPatchJson = row.reviewPayload().copy(categoryTrace = trace).encode())
                    }
                    updated.copy(id = dao.upsert(updated))
                }
                local.toDedupCandidate(base) == null || row.toDedupCandidate(base) == null ->
                    saveReview(row, ReviewState.DUPLICATE, ExternalReviewPayload(localBillId = local.id, matchingSource = origin))
                else -> saveDuplicate(row, local, origin, trace)
            }.also {
                if (latest.changesMirror(remote, endpointChangedAt)) YiMuSyncBatch.mirrorChanged(id)
            }
        }
        if (!pending) notifyReview(review)
        return FusionResult(review, failed)
    }

    YiMuBillLocks.run(local.id, listOf(id)) commit@{
        if (plan == null || plan.reviewOnly) return@commit queue(plan?.classification?.trace, false)
        val trace = plan.classification.trace
        val update = plan.update.takeIf { allowWrite }
        if (!db.withTransaction { verify() }) return@commit queue(trace, false)
        if (client != null && update != null) {
            val changes = Enrichment(remote, update)
            // 精确回读失败不能按照「仅分类写回被拒」降级挂靠。网络等待不占 Room 事务。
            latest = try {
                client.readOne(id).mergeRemote(remote, endpointChangedAt = endpointChangedAt) ?: changedBill()
            } catch (_: McpException) {
                return@commit queue(trace, true)
            }
            if (!db.withTransaction { verify() } || changes.conflicts(remote, latest, base)) {
                return@commit queue(trace, false)
            }
            try {
                client.enrich(latest, changes) { confirmed = it }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { runCatching { queue(trace, true) } }
                throw e
            } catch (e: McpException) {
                // 仅分类写回被拒时仍可挂靠来源；其他补全失败保留人工核对。
                if (e.toolFailure != McpException.ToolFailure.OTHER ||
                    !(plan.classification.fromRule || plan.classification.fromAi) ||
                    update.copy(category = remote.category, subCategory = remote.subCategory) != remote.asInput()
                ) return@commit queue(trace, true)
            }
        }
        val result = withContext(NonCancellable) {
            db.withTransaction {
                if (!verify()) changedBill()
                // 后续存疑来源只新增关联，不改写已归档的决议或本机写入的归属。
                val keepReview = uncertain && (closed || remote.billOrigin == ExternalBillOrigin.SELF_WRITTEN ||
                    remote.reviewPayload().mergeAudit != null)
                val saved = if (keepReview) remote else (confirmed ?: latest).recordFusion(remote, local, plan.classification)
                val key = dao.upsert(saved)
                linkBill(local.id, id, "link", endpointChangedAt)
                if (uncertain) {
                    check(bills.update(local.confirmedBy(saved)) == 1)
                    for (child in before.sources.filter { it.groupId == local.id }) {
                        check(bills.update(child.confirmedBy(saved)) == 1)
                    }
                }
                bills.updateStatus(local.id, BillState.Synced)
                YiMuSyncBatch.mirrorChanged(id)
                saved.copy(id = key)
            }
        }
        BillExportSignal.notifyCommitted()
        if (remote.reviewStatus != ReviewState.PENDING) notifyReview(result)
        FusionResult(result, linked = true)
    }
}
