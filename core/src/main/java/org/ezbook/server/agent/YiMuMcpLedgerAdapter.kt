/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import androidx.room.withTransaction
import com.google.gson.JsonObject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.YiMuBillLocks
import org.ezbook.server.ledger.yimu.YiMuConnection
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.ledger.yimu.belongsToEndpoint
import org.ezbook.server.ledger.yimu.fingerprint
import org.ezbook.server.ledger.yimu.mergeRemote
import org.ezbook.server.ledger.yimu.removeRemote

class YiMuMcpLedgerAdapter(private val config: YiMuMcpConfig) : McpLedgerAdapter {
    override val ledgerName = "一木记账"
    override val target = fingerprint(config.endpoint, config.token, config.loopbackOnly, config.enabled, config.endpointChangedAt)
    override val supportedWrites = ledgerActions.toSet()
    override val supportsHistoryCorrection = config.enabled

    override suspend fun correctHistory(executor: RuleChangeExecutor, applied: AppliedChanges) =
        executor.correctHistory(applied, config)

    override fun privacy(key: String) = AgentPrivacy(key, config.token)
    override suspend fun read(
        db: AppDatabase, evaluator: DryRunEvaluator, privacy: AgentPrivacy, name: String, args: JsonObject,
    ) = LedgerReads(db, evaluator, config, privacy).read(name, args)

    private class Receipt(
        val logId: String,
        val created: List<String>,
        val before: List<ExternalBillModel>,
        val links: List<McpWriteAuditModel>,
        val deleted: Boolean,
    ) : UndoToken

    override fun validate(op: LedgerOperation) {
        if (!config.enabled) invalid("yimu_mcp_unavailable")
        // 一木只读标记不能作为执行承诺。拒绝此类提案，也避免本地镜像出现虚假的变更。
        if (op is LedgerOperation.Add && op.bills.any { it.excluded }) invalid("is_excluded")
        if (op is LedgerOperation.Update) {
            if (op.patch.excluded != null) invalid("is_excluded")
            if (op.patch.reimburse != null) invalid("is_reimburse")
        }
    }

    // 提案与执行都取实时目标。展示确认不使用可能过时的本地镜像，不触发哨兵、复核或入库。
    private suspend fun currentRows(db: AppDatabase, client: YiMuMcpClient, op: LedgerOperation) =
        op.ids.map { id ->
            val row = client.readOne(id)
            if (row.refundedAmount > 0 || db.refundMatchDao().hasActiveLink(0, id, config.endpointChangedAt)) invalid("refund_link")
            row.copy(syncedAt = 0)
        }

    override suspend fun prepare(db: AppDatabase, op: LedgerOperation): WritePreview {
        val client = YiMuConnection.client(config)
        if (op is LedgerOperation.Undo) {
            val log = try {
                client.listWriteLog(50).find { it.id == op.logId }
            } catch (_: McpException) { null }
            if (log?.undone == true) invalid("already_undone")
            return WritePreview(op, log = log?.summary.orEmpty())
        }
        return WritePreview(op, currentRows(db, client, op))
    }

    private suspend fun <T> checked(
        confirmed: LedgerConfirmation, ids: List<String>, action: suspend (YiMuMcpClient) -> T,
    ): T = YiMuBillLocks.run(remoteIds = ids) {
        try {
            action(YiMuConnection.client(config).forSync {
                confirmed.ensureCurrent()
                true
            })
        } catch (e: McpException) {
            when {
                e.kind == McpException.Kind.AUTH -> throw WriteFailure("请检查一木 MCP 令牌及「允许 AI 记账」权限")
                e.toolFailure == McpException.ToolFailure.TARGET_MISMATCH ->
                    throw WriteFailure("一木回执与目标不一致，请先核对账本", false)
                e.kind == McpException.Kind.TOOL -> throw WriteFailure(
                    e.message?.takeIf { it.isNotBlank() } ?: "一木拒绝操作，请检查「允许 AI 记账」及账单参数"
                )
                e.safeToFallback -> throw WriteFailure(e.message ?: "一木 MCP 未连接，请检查服务后重试")
                else -> throw WriteFailure("一木未确认写入结果，请先核对账本，避免重复记账", false)
            }
        } catch (_: SecurityException) {
            throw WriteFailure("请检查一木 MCP 地址及回环设置")
        } catch (_: RuleValidationError) {
            changed()
        }
    }

    override suspend fun execute(
        confirmed: LedgerConfirmation, preview: WritePreview,
    ): WriteReceipt = checked(confirmed, preview.operation.ids) { client ->
        val db = confirmed.db
        val op = preview.operation
        val rows = try {
            currentRows(db, client, op)
        } catch (e: McpException) {
            if (e.kind == McpException.Kind.AUTH || e.kind == McpException.Kind.TOOL) throw e
            throw WriteFailure("未读取到最新账单，请检查一木连接后重试")
        }
        if (rows != preview.before) changed()
        val before = rows.map { live ->
            val old = db.externalBillDao().find(YIMU, live.remoteId)?.takeIf { it.belongsToEndpoint(config.endpointChangedAt) }
            live.copy(syncedAt = System.currentTimeMillis()).mergeRemote(old, endpointChangedAt = config.endpointChangedAt)?.takeIf { it.refundedAmount == 0.0 }
                ?: changed()
        }
        val links = if (op is LedgerOperation.Delete) db.mcpWriteAuditDao().activeForRemote(op.ids.single(), config.endpointChangedAt) else emptyList()
        val result = when (op) {
            is LedgerOperation.Add -> if (op.action == "add_bill") client.addBill(op.bills.single()) else client.addBills(op.bills)
            is LedgerOperation.Transfer -> client.addTransfer(op.from, op.to, op.amount, op.fee, op.time, op.remark)
            is LedgerOperation.Update -> client.updateBill(op.ids.single(), op.patch, 0, op.edited(before.single()))
            is LedgerOperation.Delete -> client.deleteBill(op.ids.single())
            is LedgerOperation.Tags -> client.setBillTags(op.ids, op.add, op.remove, op.create).also {
                withContext(NonCancellable) {
                    db.withTransaction { before.forEach { db.externalBillDao().upsert(op.edited(it)) } }
                }
            }
            is LedgerOperation.Undo -> {
                // 独立日志提案没有本机快照，只按明确返回的账单号回读。日志号绝不当作账单号。
                val ids = client.undoWrite(op.logId).remoteIds
                val refreshed = YiMuBillLocks.run(remoteIds = ids) {
                    ids.count { refreshAfterUndo(db, client, it) }
                }
                return@checked WriteReceipt(message = if (refreshed > 0 && refreshed == ids.size) {
                    "已撤销写入"
                } else "已撤销写入，离线缓存待刷新")
            }
        }
        val created = if (op is LedgerOperation.Add || op is LedgerOperation.Transfer) result.remoteIds else emptyList()
        WriteReceipt(result.writeLogId.takeIf { it.isNotBlank() }?.let { Receipt(it, created, before, links, op is LedgerOperation.Delete) })
    }

    private suspend fun refreshAfterUndo(db: AppDatabase, client: YiMuMcpClient, id: String): Boolean {
        YiMuSyncBatch.mirrorChanged(id)
        val live = try {
            client.readOneOrNull(id)
        } catch (e: McpException) {
            if (e.toolFailure != McpException.ToolFailure.NOT_FOUND) return false
            null
        }
        if (live == null) {
            removeRemote(id, config.endpointChangedAt)
        } else {
            val dao = db.externalBillDao()
            val fresh = live.mergeRemote(dao.find(YIMU, id), endpointChangedAt = config.endpointChangedAt) ?: return false
            dao.upsert(fresh)
        }
        return true
    }

    override suspend fun undo(confirmed: LedgerConfirmation, token: UndoToken) {
        val receipt = token as Receipt
        val ids = receipt.created + receipt.before.map { it.remoteId }
        checked(confirmed, ids) { client ->
            val db = confirmed.db
            if (ids.any { db.refundMatchDao().hasActiveLink(0, it, config.endpointChangedAt) }) changed()
            val result = client.undoWrite(receipt.logId)
            if (receipt.deleted) {
                // 一木恢复删单会重新分配编号。没有明确新号时等待下次拉取，绝不复活旧号。
                val id = result.remoteIds.filterNot { it in ids }.singleOrNull() ?: return@checked
                val restored = receipt.before.single().copy(id = 0, remoteId = id, syncedAt = System.currentTimeMillis())
                withContext(NonCancellable) {
                    db.withTransaction {
                        db.externalBillDao().upsert(restored)
                        receipt.links.forEach {
                            db.mcpWriteAuditDao().insert(it.copy(id = 0, remoteBillId = id))
                        }
                        YiMuSyncBatch.mirrorChanged(id)
                    }
                }
                return@checked
            }
            withContext(NonCancellable) {
                db.withTransaction {
                    receipt.created.forEach { removeRemote(it, config.endpointChangedAt) }
                    receipt.before.forEach {
                        db.externalBillDao().upsert(it.copy(id = 0, syncedAt = System.currentTimeMillis()))
                        YiMuSyncBatch.mirrorChanged(it.remoteId)
                    }
                }
            }
        }
    }
}
