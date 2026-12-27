/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.model.ExternalBillModel

/** 一轮对话固定一个账本。工具只能读或准备预览，写入与撤销需要执行器交付的确认。 */
sealed interface McpLedgerAdapter {
    val ledgerName: String
    val target: String
    val supportedWrites: Set<String>

    fun privacy(key: String) = AgentPrivacy(key, "")
    suspend fun read(db: AppDatabase, evaluator: DryRunEvaluator, privacy: AgentPrivacy, name: String, args: JsonObject) =
        LedgerReads(db, evaluator, null, privacy).read(name, args)

    fun split(op: LedgerOperation): List<LedgerOperation> = listOf(op)
    fun validate(op: LedgerOperation) {}
    suspend fun prepare(db: AppDatabase, op: LedgerOperation): WritePreview
    suspend fun execute(confirmed: LedgerConfirmation, preview: WritePreview): WriteReceipt
    suspend fun undo(confirmed: LedgerConfirmation, token: UndoToken): Unit = invalid("unsupported_by_ledger")

    val supportsHistoryCorrection get() = false
    suspend fun correctHistory(executor: RuleChangeExecutor, applied: AppliedChanges): HistoryResult =
        invalid("unsupported_by_ledger")
}

/** 不可从模型参数或会话存档重建。每次发送前检查设置，避免等待握手或事务时切换目标。 */
class LedgerConfirmation internal constructor(
    internal val db: AppDatabase, private val current: () -> Boolean,
) {
    internal fun ensureCurrent() {
        if (!current()) throw WriteFailure("目标账本已切换，请切回原账本或重新生成提案")
    }
}

class WritePreview internal constructor(
    internal val operation: LedgerOperation,
    internal val before: List<ExternalBillModel> = emptyList(),
    internal val log: String = "",
)

sealed interface UndoToken
class WriteReceipt internal constructor(internal val undo: UndoToken? = null, internal val message: String = "已执行")
internal class WriteFailure(val hint: String, val retry: Boolean = true) : Exception(hint)
internal fun changed(): Nothing = throw WriteFailure("账单已变动，请重新查询并生成提案", false)

internal class AgentLedger(
    private val db: AppDatabase,
    private val evaluator: DryRunEvaluator,
    private val adapter: McpLedgerAdapter,
    private val privacy: AgentPrivacy,
) {
    suspend fun read(name: String, args: JsonObject) = adapter.read(db, evaluator, privacy, name, args)

    suspend fun propose(args: JsonObject): LedgerWritePlan {
        val summary = args.string("summary")?.trim()?.takeIf { it.length in 1..500 } ?: invalid("summary")
        val operations = args.operations()
        // 一次校验全部能力，再回读目标。混合不支持的操作时不能只确认其中一部分。
        if (operations.any { it.action !in adapter.supportedWrites }) invalid("unsupported_by_ledger")
        operations.forEach(adapter::validate)
        val items = operations.flatMap(adapter::split).mapIndexed { id, op ->
            val snapshot = adapter.prepare(db, op)
            val detail = op.preview(snapshot.before, snapshot.log)
            LedgerWriteItem(id, op.action, privacy.conversation(detail), snapshot)
        }
        return LedgerWritePlan(privacy.conversation(summary), adapter.ledgerName, items, adapter.target)
    }
}
