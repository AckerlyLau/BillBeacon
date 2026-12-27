/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db

class LedgerWriteItem internal constructor(
    val id: Int, val action: String, val detail: String, internal val preview: WritePreview,
)

class LedgerWritePlan internal constructor(
    val summary: String, val ledgerName: String, val items: List<LedgerWriteItem>, internal val target: String,
) {
    internal val gate = Mutex()
    internal val status = mutableMapOf<Int, LedgerWriteStatus>()
    internal val undo = mutableMapOf<Int, UndoToken>()
}

data class LedgerWriteStatus(
    val message: String, val done: Boolean = false, val canUndo: Boolean = false,
    val undone: Boolean = false, val retryable: Boolean = false,
)

/** 只在界面确认后调用。成功项不会重放，中途失败时保留尚未执行的选择。 */
class LedgerWriteExecutor(
    private val db: AppDatabase = Db.get(),
    private val current: () -> McpLedgerAdapter,
) {
    private fun confirm(plan: LedgerWritePlan, adapter: McpLedgerAdapter): LedgerConfirmation {
        val approval = LedgerConfirmation(db) { adapter.target == plan.target && current().target == plan.target }
        approval.ensureCurrent()
        return approval
    }

    suspend fun execute(
        plan: LedgerWritePlan, selected: Set<Int>,
        onChange: suspend (Int, LedgerWriteStatus) -> Unit = { _, _ -> },
    ): Map<Int, LedgerWriteStatus> = plan.gate.withLock {
        for (item in plan.items) {
            currentCoroutineContext().ensureActive()
            val id = item.id
            if (id !in selected || plan.status[id]?.retryable == false) continue
            val status = try {
                val adapter = current()
                val result = adapter.execute(confirm(plan, adapter), item.preview)
                result.undo?.let { plan.undo[id] = it }
                LedgerWriteStatus(result.message, done = true, canUndo = result.undo != null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: WriteFailure) {
                LedgerWriteStatus(e.hint, retryable = e.retry)
            } catch (_: Exception) {
                LedgerWriteStatus("执行结果未确认，请先核对账本")
            }
            plan.status[id] = status
            onChange(id, status)
            if (!status.done) break
        }
        plan.status.toMap()
    }

    suspend fun undo(plan: LedgerWritePlan, id: Int): LedgerWriteStatus = plan.gate.withLock {
        val token = plan.undo[id] ?: return@withLock plan.status[id] ?: invalid("undo")
        val status = try {
            val adapter = current()
            adapter.undo(confirm(plan, adapter), token)
            plan.undo.remove(id)
            LedgerWriteStatus("已撤销", done = true, undone = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WriteFailure) {
            LedgerWriteStatus(e.hint, done = true, canUndo = e.retry)
        } catch (_: Exception) {
            LedgerWriteStatus("撤销结果未确认，请先核对账本", done = true)
        }
        if (!status.canUndo) plan.undo.remove(id)
        plan.status[id] = status
        status
    }
}
