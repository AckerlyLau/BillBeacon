/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.ui.utils.ToastUtils
import org.ezbook.server.agent.LedgerWriteExecutor
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.db.model.RuleChangeAuditModel

/** 两类确认卡共用提交门禁，但选项、重试和撤销均以各自的计划和回执为准。 */
internal class PlanExecutionController(
    private val scope: CoroutineScope,
    private val sessions: SessionCoordinator,
    private val ready: () -> Boolean,
) {
    private val executor by lazy { RuleChangeExecutor() }
    private val writer by lazy { LedgerWriteExecutor(current = AppAdapterManager::agentLedger) }
    private var savingJob: Job? = null
    var saving by mutableStateOf(false)
        private set
    var audits by mutableStateOf<List<RuleChangeAuditModel>?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set
    val supportsHistoryCorrection get() = AppAdapterManager.agentLedger().supportsHistoryCorrection

    suspend fun awaitSave() {
        savingJob?.join()
    }

    private fun transaction(block: suspend (SessionInfo) -> Unit) {
        if (!ready()) return
        val source = sessions.active
        saving = true
        savingJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (sessions.receiptPending) sessions.saveReceipt(source)
                block(source)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SessionCoordinator.ReceiptNotSaved) {
                ToastUtils.warn(R.string.agent_receipt_save_failed)
            } catch (_: Exception) {
                ToastUtils.warn(R.string.agent_conflict)
            } finally {
                saving = false
            }
        }
        savingJob?.start()
    }

    fun selectRule(turn: ChatTurn, id: Int, on: Boolean) {
        val card = turn.ruleCard ?: return
        if (!ready() || turn !in sessions.turns || !card.editable || card.plan.changes.none { it.id == id }) return
        turn.ruleCard = card.copy(selected = if (on) card.selected + id else card.selected - id)
        sessions.queueSave(selectionOnly = true)
    }

    fun selectWrites(turn: ChatTurn, ids: Set<Int>) {
        val card = turn.writeCard ?: return
        if (!ready() || turn !in sessions.turns) return
        val selected = card.plan.items.mapNotNullTo(linkedSetOf()) { item ->
            item.id.takeIf { it in ids && card.selectable(it) }
        }
        if (card.selected == selected) return
        turn.writeCard = card.copy(selected = selected)
        sessions.queueSave(selectionOnly = true)
    }

    fun executeWrites(turn: ChatTurn) {
        val card = turn.writeCard ?: return
        if (turn !in sessions.turns || card.selected.isEmpty()) return
        transaction { source ->
            withContext(Dispatchers.IO) {
                writer.execute(card.plan, card.selected) { id, status ->
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        turn.writeCard = checkNotNull(turn.writeCard).withReceipt(id, status)
                        // 每项完成就先落盘。写盘失败时抛出 ReceiptNotSaved 阻断本批下一项。
                        sessions.saveReceipt(source)
                    }
                }
            }
        }
    }

    fun undoWrite(turn: ChatTurn, id: Int) {
        val card = turn.writeCard ?: return
        if (turn !in sessions.turns || card.states[id]?.canUndo != true) return
        transaction { source ->
            val status = withContext(Dispatchers.IO) { writer.undo(card.plan, id) }
            turn.writeCard = card.withReceipt(id, status)
            sessions.saveReceipt(source)
        }
    }

    fun apply(turn: ChatTurn) {
        val card = turn.ruleCard ?: return
        if (turn !in sessions.turns || !card.editable || card.selected.isEmpty()) return
        transaction { source ->
            val applied = withContext(Dispatchers.IO) { executor.apply(card.plan, card.selected) }
            turn.ruleCard = card.copy(applied = applied)
            sessions.saveReceipt(source)
        }
    }

    fun rollback(id: Long) = transaction { source ->
        executor.rollback(id)
        for (turn in sessions.turns) {
            val card = turn.ruleCard ?: continue
            if (card.applied?.auditId == id) turn.ruleCard = card.copy(undone = true)
        }
        audits = audits?.map { if (it.id == id) it.copy(undone = true) else it }
        sessions.saveReceipt(source)
    }

    fun history(more: Boolean) = transaction {
        val existing = if (more) audits.orEmpty() else emptyList()
        val page = executor.history(existing.size, 51)
        hasMore = page.size > 50
        audits = existing + page.take(50)
    }

    fun details(row: RuleChangeAuditModel) = runCatching { executor.details(row) }.getOrDefault(emptyList())

    fun closeHistory() { audits = null }

    fun correct(turn: ChatTurn) {
        val card = turn.ruleCard ?: return
        val applied = card.applied ?: return
        if (turn !in sessions.turns || card.undone || applied.corrections.isEmpty() || !supportsHistoryCorrection) return
        transaction {
            try {
                val result = withContext(Dispatchers.IO) { AppAdapterManager.agentLedger().correctHistory(executor, applied) }
                turn.ruleCard = card.copy(
                    corrected = (card.corrected ?: 0) + result.updated,
                    skipped = card.skipped + result.skipped,
                    failed = result.failed,
                    applied = result.remaining,
                )
                if (result.remaining.corrections.isNotEmpty()) ToastUtils.warn(R.string.agent_history_failure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ToastUtils.warn(R.string.agent_history_failure)
            }
        }
    }
}
