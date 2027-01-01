/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.tools.roundAmount
import org.ezbook.server.tools.minute
import org.ezbook.server.tools.parseTime

internal suspend fun YiMuMcpClient.originalForUpdate(id: String): ExternalBillModel {
    mirrors.current(id)?.let { return it }
    // 只读查询失败不能代替 update_bill 对明确目标的缺单回执。
    val live = try {
        readOne(id)
    } catch (e: McpException) {
        if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) conflict() else throw e
    }
    return live.mergeRemote(null, endpointChangedAt = endpointChangedAt)?.copy(origin = ExternalBillOrigin.EXTERNAL_AUTO.value) ?: conflict()
}

/** 只将草稿与打开时不同的字段合入最新一木版本。同一字段已被改成另一值时交回用户。 */
internal suspend fun YiMuMcpClient.editorInput(
    initial: BillInput, draft: BillInput, current: ExternalBillModel, assetEnabled: Boolean,
): BillInput {
    val live = current.asInput().copy(amount = (current.money - current.appliedReduction(endpointChangedAt)).roundAmount())
    fun <T> merge(before: T, edit: T, now: T): T = when {
        edit == before -> now
        now == before || edit == now -> edit
        else -> conflict()
    }
    if (draft.amount != initial.amount && !initial.currency.equals(live.currency, ignoreCase = true)) conflict()
    val (type, parent, child) = merge(
        Triple(initial.type, initial.category, initial.subCategory),
        Triple(draft.type, draft.category, draft.subCategory),
        Triple(live.type, live.category, live.subCategory),
    )
    val editedMinute = merge(minute(initial.time), minute(draft.time), minute(live.time))
    return live.copy(
        type = type, category = parent, subCategory = child,
        amount = merge(initial.amount, draft.amount, live.amount),
        time = if (editedMinute == minute(live.time)) live.time else draft.time,
        account = if (assetEnabled) merge(initial.account, draft.account, live.account) else live.account,
        book = merge(initial.book, draft.book, live.book),
        remark = merge(initial.remark, draft.remark, live.remark),
        tags = merge(initial.tags.cleanTags().toSet(), draft.tags.cleanTags().toSet(), live.tags.toSet()).toList(),
    )
}

/** 只发送本次变化的字段。未知标签需在线读取，不能把丢失快照理解为没有标签。 */
internal suspend fun YiMuMcpClient.updateLinkedBill(
    remoteId: String, localId: Long, input: BillInput, assetEnabled: Boolean,
    original: ExternalBillModel? = null, amountIsNet: Boolean = false,
): WriteResult {
    val old = original ?: originalForUpdate(remoteId)
    // 账单页编辑一木净额，缓冲区重试和疑重决议传本地原额。两种写回共用原额镜像。
    val reduction = old.appliedReduction(endpointChangedAt)
    val oldNet = (old.money - reduction).roundAmount()
    val net = if (amountIsNet) input.amount else (input.amount - reduction).roundAmount()
    if (reduction > 0 && net <= 0) conflict()
    val previousTags = old.tagNames()
    val tags = input.tags.cleanTags().toSet()
    val add = tags - previousTags.toSet()
    val remove = previousTags.toSet() - tags
    val type = input.type.takeIf { it != old.type && input.category.isNotBlank() }
    val patch = BillPatch(
        type = type, category = input.category.takeIf { it.isNotBlank() && (type != null || it != old.category) },
        subCategory = input.subCategory.takeIf { input.category.isNotBlank() && it != old.subCategory },
        amount = net.takeIf { it != oldNet },
        time = input.time.takeIf { minute(it) != minute(old.time) },
        remark = input.remark.takeIf { it != old.remark },
        book = input.book.takeIf { it.isNotBlank() && it != old.bookName },
        account = input.account.takeIf { assetEnabled && it.isNotBlank() && it != old.account },
    )
    // 只应用实际写出的差量。收支、预算、报销标记及地点和币种沿用原单，不能被编辑器缺省值覆盖。
    // 未改动的原消费字段（含秒级时间、已退额）参与后续退款核对。
    val mirror = old.copy(
        type = patch.type ?: old.type, category = patch.category ?: old.category,
        subCategory = patch.subCategory ?: old.subCategory,
        money = patch.amount?.let { (it + reduction).roundAmount() } ?: old.money,
        time = patch.time?.let { parseTime(minute(it)) } ?: old.time,
        remark = patch.remark ?: old.remark, bookName = patch.book ?: old.bookName,
        account = patch.account ?: old.account,
        origin = if (localId > 0) ExternalBillOrigin.SELF_WRITTEN.value else old.origin, syncedAt = System.currentTimeMillis(),
    ).withFingerprint()
    val update = if (patch != BillPatch()) updateBill(remoteId, patch, localId, mirror) else null
    if (add.isEmpty() && remove.isEmpty()) {
        return update ?: WriteResult(listOf(remoteId))
    }
    // 标签或权限不存在不意味着原账单已删除，只有 update_bill 本身的 NOT_FOUND 才可解绑。
    return try {
        setBillTags(listOf(remoteId), add.toList(), remove.toList(), true, localId,
            mirror.copy(tagsJson = McpJsonRpc.gson.toJson(tags)).withFingerprint())
    } catch (e: McpException) {
        if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) throw e
        throw McpException(McpException.Kind.TOOL, "标签修改失败，请核对后重试")
    }
}

/** 与退款选择凭据一致。备注、账户、分类及标签等以写前重读值为准。 */
internal fun ExternalBillModel.sameVersion(other: ExternalBillModel, base: String = ""): Boolean =
    remoteId == other.remoteId && type == other.type && time == other.time &&
        money == other.money && refundedAmount == other.refundedAmount &&
        currency.trim().ifBlank { base }.equals(other.currency.trim().ifBlank { base }, true)

/** 只接受指向目标账单的明确缺单回执，查询失败或权限错误不会清理镜像。 */
internal suspend fun YiMuMcpClient.reviewWrite(remoteId: String, write: suspend () -> Unit) {
    try {
        write()
    } catch (e: McpException) {
        if (e.toolFailure == McpException.ToolFailure.NOT_FOUND) withContext(NonCancellable) {
            YiMuEndpoint.checkCurrent(endpointChangedAt)
            removeRemote(remoteId, endpointChangedAt)
        }
        throw e
    }
}
