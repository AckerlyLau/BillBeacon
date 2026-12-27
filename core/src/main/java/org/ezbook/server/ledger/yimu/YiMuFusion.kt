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
import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.tools.BillExportSignal

/** 写前查重、哨兵认领、用户复核使用同一入口。只在落地时开 Room 事务。 */
internal val reviewGate = Mutex()

internal fun changedBill(): Nothing =
    throw McpException(McpException.Kind.TOOL, "账单已变更，请刷新后重试")

private val fallbackCategories = setOf("", "其他", "其它", "未分类", "Other")
private val cardNumber = Regex("""\d{3,}""")

/** 仅融合识别上下文，金额、方向、账本、排除标记等仍以远端为准。 */
private suspend fun contextFor(row: ExternalBillModel, local: BillInfoModel): BillInfoModel {
    val db = Db.get()
    val linked = db.mcpWriteAuditDao().contexts(listOf(row.remoteId)).map { it.local }
    val parents = (listOf(local) + linked).distinctBy { it.id }
    val sources = parents + parents.flatMap { db.billInfoDao().queryGroup(it.id) }
    val context = local.copy()
    val known = db.assetsDao().load()
    for (source in sources.drop(1)) {
        BillMerger.mergeAccountInfo(source, context, known)
        BillMerger.mergeShopInfo(source, context)
        BillMerger.mergeChannelInfo(source, context)
        if (!context.hasValidCategory() && source.hasValidCategory()) context.cateName = source.cateName
    }
    // 银行通知常只有“财付通”，微信支付通知才有实际商家。精确规则也能命中。
    sources.firstOrNull { it.app == "com.tencent.mm" && it.shopName !in BillMerger.paymentChannels }?.let {
        context.shopName = it.shopName
        if (it.shopItem.isNotBlank()) context.shopItem = it.shopItem
        if (it.remark.isNotBlank()) context.remark = it.remark
    }
    return context
}

/** null 表示确有冲突、证据不足或仅建议模式。相同的输入表示无需写回。 */
private suspend fun ExternalBillModel.completeFrom(
    local: BillInfoModel, mode: String, analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)?,
): BillInput? {
    if (local.type !in listOf(BillType.Expend, BillType.Income) || type !in listOf("income", "expense")) return null
    val context = contextFor(this, local)
    val suggestion = analyze?.invoke(this) ?: reviewRules(this, context)
    if (suggestion.confidence < 0.85 || suggestion.type.isNotBlank() && suggestion.type != type) return null
    if (suggestion.book.isNotBlank() && bookName.isNotBlank() && suggestion.book != bookName) return null
    val old = asInput()
    val (parent, child) = if (suggestion.category !in fallbackCategories) {
        suggestion.category to suggestion.subCategory
    } else context.categoryPair()
    val hasCategory = parent !in fallbackCategories
    if (hasCategory && category !in fallbackCategories &&
        (parent != category || child.isNotEmpty() && subCategory.isNotEmpty() && child != subCategory)) return null
    val asset = suggestion.account.ifBlank { context.accountNameFrom.ifBlank { context.accountNameTo } }
    val oldCard = cardNumber.findAll(account).lastOrNull()?.value
    val newCard = cardNumber.findAll(asset).lastOrNull()?.value
    val preferred = when {
        asset in BillMerger.paymentChannels || asset == account -> account
        account in BillMerger.paymentChannels -> asset
        oldCard != null && newCard != null && oldCard.takeLast(4) == newCard.takeLast(4) -> account
        account.contains(asset) -> account
        asset.contains(account) && newCard != null -> asset
        else -> return null
    }
    val merchant = listOf(context.shopName, context.shopItem).filter { it.isNotBlank() && it !in BillMerger.paymentChannels }
        .distinct().joinToString(" ")
    val note = suggestion.remark.ifBlank { context.remark.takeUnless { it in BillMerger.paymentChannels } ?: merchant }
    val improved = old.copy(
        category = if (hasCategory) parent else category,
        subCategory = if (hasCategory && (parent != category || child.isNotBlank())) child else subCategory,
        account = preferred,
        remark = if (remark in BillMerger.paymentChannels && note.isNotBlank()) note else remark,
        tags = (old.tags + suggestion.tags + context.getTagList()).cleanTags(),
    )
    // 只有标签差异时不再打扰用户；有实质补全时才顺带合并标签。
    if (improved.copy(tags = old.tags) == old) {
        // 仅有时间和金额相同，两个渠道都没有任何实质信息时不能静默丢掉一笔。
        return old.takeIf { hasCategory || asset.isNotBlank() || note.isNotBlank() || account.isNotBlank() ||
            category !in fallbackCategories || remark.isNotBlank() }
    }
    if (mode != "auto_apply" || context.generateByAi() ||
        improved.remark != remark && merchant.isBlank() && suggestion.remark.isBlank() &&
        improved.copy(remark = remark, tags = old.tags) == old) return null
    return improved
}

internal fun ExternalBillModel.asInput() =
    BillInput(
        type, money, time, category, subCategory, account, bookName, remark, tagNames(), isExcluded,
        notBudget = isNotBudget, location = location, currency = currency,
    )

/** 调用者持有 reviewGate。自动合并只做差量补全，不删除、不新增、不切换到 URI。 */
internal suspend fun reconcilePair(
    client: YiMuMcpClient, remote: ExternalBillModel, local: BillInfoModel, origin: String, mode: String,
    analyze: (suspend (ExternalBillModel) -> ReviewSuggestion)? = null,
): ExternalBillModel {
    val db = Db.get()
    val bills = db.billInfoDao()
    val dao = db.externalBillDao()
    val linked = db.mcpWriteAuditDao().activeForBill(local.id)
    val different = linked.any { it.remoteBillId != remote.remoteId }
    val closed = remote.reviewState in setOf("applied", "ignored")
    val expected = dao.find(remote.source, remote.remoteId)
    suspend fun current() = bills.queryId(local.id) == local && dao.find(remote.source, remote.remoteId) == expected
    suspend fun queue(): ExternalBillModel {
        if (remote.reviewState == "duplicate_suspected") return remote
        val review = db.withTransaction {
            if (bills.queryId(local.id) != local) changedBill()
            // 部分成功（如仅补标签失败）必须使用已确认的最新镜像。
            val latest = dao.find(remote.source, remote.remoteId)
            if (latest != expected && latest?.reviewState != remote.reviewState) changedBill()
            saveDuplicate(if (latest != expected) requireNotNull(latest) else remote, local, origin)
        }
        notifyReview(review)
        return review
    }
    if (different) return if (closed) remote else queue()
    if (!closed && local.type == BillType.IncomeRefund) return queue()
    val protected = remote.refundedAmount > 0 || db.refundMatchDao().hasActiveLink(local.id, remote.remoteId)
    val target = if (closed || protected) null else remote.completeFrom(local, mode, analyze) ?: return queue()
    if (!current()) changedBill()
    val changed = target != null && target != remote.asInput()
    if (changed) {
        try {
            client.updateLinkedBill(remote.remoteId, 0, target, true, remote)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { queue() } }
            throw e
        } catch (_: McpException) {
            return queue()
        }
    }
    val result = withContext(NonCancellable) {
        db.withTransaction {
            if (bills.queryId(local.id) != local) changedBill()
            val latest = dao.find(remote.source, remote.remoteId)
            if (!changed && expected != latest) changedBill()
            val row = if (changed) requireNotNull(latest) else remote
            // 保持人工终态。自动补齐后的普通关联仍可由下一条互补通知填充剩余空字段。
            val saved = when (row.reviewState) {
                "duplicate_suspected" -> row.copy(reviewState = "applied", suggestedPatchJson = "")
                "pending" -> if (changed) row.copy(reviewState = "applied",
                    suggestedPatchJson = YiMuReviewPipeline.sourceOnly(row.reviewSourceId())) else row
                else -> row
            }
            val id = dao.upsert(saved)
            linkBill(local.id, remote.remoteId, "link")
            bills.updateStatus(local.id, BillState.Synced)
            YiMuSyncBatch.mirrorChanged(remote.remoteId)
            saved.copy(id = id)
        }
    }
    BillExportSignal.notifyCommitted()
    return result
}
