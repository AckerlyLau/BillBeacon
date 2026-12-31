/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.YiMuBillType
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.ExternalLedger
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.UriLauncher
import org.ezbook.server.ledger.yimu.localRow
import org.ezbook.server.ledger.yimu.path
import org.ezbook.server.ledger.yimu.tags
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.BillExportSignal
import org.ezbook.server.tools.CategoryPath

private fun LedgerOperation.newBills(base: String): List<BillInfoModel> = when (this) {
    is LedgerOperation.Add -> bills.map { input ->
        BillInfoModel(
            type = requireNotNull(YiMuBillType.from(input.type)).local,
            money = input.amount, currency = base, time = input.time, accountNameFrom = input.account,
            cateName = CategoryPath.join(input.category, input.subCategory),
            remark = input.remark, state = BillState.Synced,
        ).apply {
            if (input.book.isNotBlank()) bookName = input.book
            setTagList(input.tags)
            setFlag(BillInfoModel.FLAG_NOT_COUNT, input.excluded)
        }
    }
    is LedgerOperation.Transfer -> listOf(BillInfoModel(
        type = BillType.Transfer, money = amount, currency = base, fee = -fee, time = time,
        accountNameFrom = from, accountNameTo = to, remark = remark, state = BillState.Synced,
    ))
    else -> invalid("action")
}

private fun BillInfoModel.displayRow() = localRow().copy(remoteId = id.toString())

private fun LedgerOperation.change(bill: BillInfoModel): BillInfoModel {
    val row = edited(bill.displayRow())
    return bill.copy().apply {
        if (this@change is LedgerOperation.Update) {
            type = if (row.type == "expense") BillType.Expend else BillType.Income
            money = row.money
            time = row.time
            if (patch.category != null || patch.subCategory != null) cateName = row.path()
            accountNameFrom = row.account
            remark = row.remark
            bookName = row.bookName
            setFlag(BillInfoModel.FLAG_NOT_COUNT, row.isExcluded)
        }
        if (this@change is LedgerOperation.Tags || this@change is LedgerOperation.Update && patch.tags != null)
            setTagList(row.tags())
    }
}

/** 只修改主账本中已提交的父单。快照与卡片同寿命，删除时连同合并来源一并保存。 */
class LocalLedgerMcpAdapter : McpLedgerAdapter {
    override val ledgerName = "仅烽火识账"
    override val target = "local"
    override val supportedWrites = ledgerActions.toSet() - "undo_write"

    private class Snapshot(val before: List<BillInfoModel>, val after: List<BillInfoModel>) : UndoToken

    override fun validate(op: LedgerOperation) {
        if (op is LedgerOperation.Update && op.patch.reimburse != null) invalid("is_reimburse")
    }

    private suspend fun AppDatabase.load(op: LedgerOperation) = op.ids.map { id ->
        val key = id.toLongOrNull()?.takeIf { it > 0 && it.toString() == id } ?: invalid("id")
        val bill = billInfoDao().queryId(key)?.takeIf { it.state == BillState.Synced && it.groupId == -1L }
            ?: invalid("id")
        if (refundMatchDao().hasActiveLink(key, "")) invalid("refund_link")
        bill
    }

    override suspend fun prepare(db: AppDatabase, op: LedgerOperation) =
        WritePreview(op, db.load(op).map { it.displayRow() })

    override suspend fun execute(confirmed: LedgerConfirmation, preview: WritePreview): WriteReceipt {
        val db = confirmed.db
        val snapshot = db.withTransaction {
            confirmed.ensureCurrent()
            val dao = db.billInfoDao()
            val op = preview.operation
            val before = db.load(op)
            if (before.map { it.displayRow() } != preview.before) changed()
            when (op) {
                is LedgerOperation.Add, is LedgerOperation.Transfer -> {
                    val inserted = op.newBills(SettingUtils.baseCurrency()).map { it.copy(id = dao.insert(it)) }
                    Snapshot(emptyList(), inserted)
                }
                is LedgerOperation.Delete -> {
                    val id = before.single().id
                    val children = dao.queryGroup(id)
                    dao.deleteGroup(id)
                    if (dao.deleteId(id) != 1) changed()
                    Snapshot(before + children, emptyList())
                }
                is LedgerOperation.Update, is LedgerOperation.Tags -> {
                    val after = before.map { op.change(it) }
                    after.forEach { if (dao.update(it) != 1) changed() }
                    Snapshot(before, after)
                }
                is LedgerOperation.Undo -> invalid("unsupported_by_ledger")
            }
        }
        BillExportSignal.notifyCommitted()
        return WriteReceipt(snapshot)
    }

    override suspend fun undo(confirmed: LedgerConfirmation, token: UndoToken) {
        val db = confirmed.db
        val snapshot = token as Snapshot
        db.withTransaction {
            confirmed.ensureCurrent()
            val dao = db.billInfoDao()
            for (row in snapshot.after) {
                if (dao.queryId(row.id) != row || db.refundMatchDao().hasActiveLink(row.id, "")) changed()
            }
            when {
                snapshot.before.isEmpty() -> snapshot.after.forEach {
                    if (dao.queryGroup(it.id).isNotEmpty() || dao.deleteId(it.id) != 1) changed()
                }
                snapshot.after.isEmpty() -> snapshot.before.forEach {
                    if (dao.queryId(it.id) != null) changed()
                    dao.insert(it)
                }
                else -> snapshot.before.forEach { if (dao.update(it) != 1) changed() }
            }
        }
        BillExportSignal.notifyCommitted()
    }
}

/** URI 无远端回执。按一条启动一个确认项，批量中途退到后台时不会重发已调起的部分。 */
class UriLedgerMcpAdapter(
    private val ledger: ExternalLedger,
    private val options: LedgerSyncOptions,
    private val launcher: UriLauncher,
) : McpLedgerAdapter {
    override val ledgerName = ledger.name
    override val target = ledger.pkg
    override val supportedWrites = setOf("add_bill", "add_bills", "add_transfer")

    override fun split(op: LedgerOperation) = if (op is LedgerOperation.Add && op.bills.size > 1)
        op.bills.map { LedgerOperation.Add(listOf(it), true) } else listOf(op)

    override suspend fun prepare(db: AppDatabase, op: LedgerOperation) = WritePreview(op)

    override suspend fun execute(confirmed: LedgerConfirmation, preview: WritePreview): WriteReceipt {
        val db = confirmed.db
        val bill = preview.operation.newBills(SettingUtils.baseCurrency()).single()
        val result = ledger.syncBill(bill, options) { uri ->
            confirmed.ensureCurrent()
            launcher.launch(uri)
        }
        if (!result.success) throw WriteFailure("无法调起$ledgerName，请返回前台并检查应用是否已安装")
        // 只记录已经交给外部应用的项。启动成功后即使用户退出页面也要完成本地提交。
        withContext(NonCancellable) {
            db.billInfoDao().insert(bill)
            BillExportSignal.notifyCommitted()
        }
        return WriteReceipt(message = "已调起$ledgerName，请在该应用中确认入账")
    }
}
