/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import androidx.room.withTransaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.LedgerCapabilities
import org.ezbook.server.ledger.mcp.McpJsonRpc

/** 只接收已核对的回执。原消费镜像、关联、失效标志在短事务内一起提交。 */
internal class YiMuMirrorUpdater(
    private val endpointChangedAt: Long,
    private val database: () -> AppDatabase = Db::get,
) {
    suspend fun current(id: String) = database().externalBillDao().find("yimu_mcp", id)
        ?.takeIf { it.belongsToEndpoint(endpointChangedAt) }

    suspend fun saveCapabilities(caps: LedgerCapabilities) =
        database().ledgerSyncStateDao().saveCapabilities(McpJsonRpc.gson.toJson(caps), System.currentTimeMillis())

    suspend fun record(
        write: ConfirmedWrite, localBillId: Long, mirror: ExternalBillModel?, submission: Boolean = false,
    ) {
        val ids = write.result.remoteIds
        // 撤销、退款、融合等多步写的最终镜像由上层与业务记录原子提交。
        if (mirror == null && write.created.isEmpty() && write.action != "delete_bill") {
            YiMuEndpoint.checkCurrent(endpointChangedAt, written = true)
            if (ids.isEmpty()) YiMuLedgerReader.resetReports() else ids.forEach(YiMuSyncBatch::mirrorChanged)
            return
        }
        val db = database()
        withContext(NonCancellable) {
            db.withTransaction {
                val boundary = YiMuEndpoint.lastChange()
                if (submission && boundary > endpointChangedAt) {
                    // 旧端点已明确回执。保留历史关联以阻止再次新增，绝不覆盖新端点同号镜像。
                    // 原位修改已有旧关联，只有新增账单才需补记。当前连接只读 createdAt > boundary。
                    for (row in write.created) {
                        db.mcpWriteAuditDao().insert(McpWriteAuditModel(
                            localBillId = localBillId, remoteBillId = row.remoteId, action = write.action,
                            createdAt = boundary,
                        ))
                    }
                    return@withTransaction
                }
                YiMuEndpoint.checkCurrent(endpointChangedAt, written = true)
                val dao = db.externalBillDao()
                if (mirror != null) dao.upsert(mirror)
                for (row in write.created) {
                    dao.upsert(row)
                    linkBill(localBillId, row.remoteId, write.action, endpointChangedAt, db)
                }
                for (id in ids) {
                    if (write.action == "delete_bill") removeRemote(id, endpointChangedAt, db)
                    else YiMuSyncBatch.mirrorChanged(id)
                }
            }
        }
    }
}

/** 兼容旧表结构，只记录真实的本地与远端账单关联。调用方在短事务内执行。 */
internal suspend fun linkBill(
    localId: Long, remoteId: String, action: String = "add_bill", endpointChangedAt: Long = 0L, db: AppDatabase = Db.get(),
) {
    if (localId <= 0 || remoteId.isBlank()) return
    val dao = db.mcpWriteAuditDao()
    if (dao.activeForBill(localId, endpointChangedAt).any { it.remoteBillId == remoteId }) return
    dao.insert(McpWriteAuditModel(
        localBillId = localId, remoteBillId = remoteId, action = action, createdAt = System.currentTimeMillis(),
    ))
}

internal suspend fun removeRemote(remoteId: String, endpointChangedAt: Long = 0L, db: AppDatabase = Db.get()) {
    db.withTransaction {
        val links = db.mcpWriteAuditDao()
        val active = links.activeForRemote(remoteId, endpointChangedAt)
        active.forEach { YiMuSyncBatch.invalidate(it.localBillId) }
        // 不同端点可能分配同一编号，旧关联仍要阻止原账单在新端点被当作新增。
        links.deleteForRemote(remoteId, endpointChangedAt)
        val mirrors = db.externalBillDao()
        if (endpointChangedAt == 0L || mirrors.find("yimu_mcp", remoteId)?.belongsToEndpoint(endpointChangedAt) == true) {
            mirrors.delete("yimu_mcp", remoteId)
        }
        YiMuSyncBatch.mirrorChanged(remoteId)
    }
}
