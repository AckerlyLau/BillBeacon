/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.yimu.fingerprint
import java.util.concurrent.ConcurrentHashMap

class LedgerWriteItem internal constructor(
    val id: Int, val action: String, val detail: String, internal val preview: WritePreview?,
    internal val saved: SavedWrite? = null,
)

internal class SavedWrite(val input: JsonObject, val original: String)

internal fun WritePreview.save(target: String): SavedWrite {
    val input = operation.sessionInput()
    return SavedWrite(input, fingerprint(target, input, before, log))
}

class LedgerWritePlan internal constructor(
    val summary: String, val ledgerName: String, val items: List<LedgerWriteItem>, internal val target: String,
) {
    internal val gate = Mutex()
    // 会话存储线程可在确认期间读取已完成回执，避免旧的界面选择把成功项存回待执行。
    internal val status = ConcurrentHashMap<Int, LedgerWriteStatus>()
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

    private suspend fun recheck(plan: LedgerWritePlan, item: LedgerWriteItem): WritePreview {
        fun checkTarget(adapter: McpLedgerAdapter) {
            if (adapter.target != plan.target) throw WriteFailure("目标账本已切换，请重新生成提案", false)
        }
        val adapter = current()
        checkTarget(adapter)
        val saved = item.saved ?: throw WriteFailure("原操作已脱敏，请重新生成提案", false)
        val args = obj("summary" to plan.summary, "operations" to listOf(saved.input))
        val privacy = adapter.privacy("")
        if (privacy.sensitive(args)) invalid("snapshot")
        val check = AgentLedger(db, DryRunEvaluator(), adapter, privacy).propose(args).items.single()
        checkTarget(current())
        val preview = requireNotNull(check.preview)
        if (check.action != item.action || check.detail != item.detail ||
            preview.save(plan.target).original != saved.original) changed()
        return preview
    }

    suspend fun execute(
        plan: LedgerWritePlan, selected: Set<Int>,
        onChange: suspend (Int, LedgerWriteStatus) -> Unit = { _, _ -> },
    ): Map<Int, LedgerWriteStatus> = plan.gate.withLock {
        val pending = plan.items.filter { it.id in selected && plan.status[it.id]?.retryable != false }
        // 先复核全部选中项，避免后项已失效却先写入前项。复核结果只供本次确认使用。
        val verified = mutableMapOf<Int, WritePreview>()
        for (item in pending) {
            if (item.preview != null) continue
            currentCoroutineContext().ensureActive()
            try {
                verified[item.id] = recheck(plan, item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val status = when {
                    e is WriteFailure -> LedgerWriteStatus(e.hint)
                    e is McpException && e.kind == McpException.Kind.CONNECTION ->
                        LedgerWriteStatus("无法核对最新账单，请检查连接后重试", retryable = true)
                    else -> LedgerWriteStatus("原提案已失效，请重新查询账本并生成提案")
                }
                plan.status[item.id] = status
                onChange(item.id, status)
                return@withLock plan.status.toMap()
            }
        }
        for (item in pending) {
            currentCoroutineContext().ensureActive()
            val id = item.id
            val status = try {
                val adapter = current()
                val result = adapter.execute(confirm(plan, adapter), item.preview ?: verified.getValue(id))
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
