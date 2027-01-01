/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.gson.JsonObject
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import net.ankio.auto.R
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import org.ezbook.server.agent.AppliedChanges
import org.ezbook.server.agent.ConversationPair
import org.ezbook.server.agent.LedgerWritePlan
import org.ezbook.server.agent.LedgerWriteStatus
import org.ezbook.server.agent.PlanSnapshots
import org.ezbook.server.agent.RuleChangePlan

/** 同一轮可同时出现两种提案。各自的选择、回执和可用操作随卡片整体替换。 */
internal data class RuleCardState(
    val plan: RuleChangePlan,
    val selected: Set<Int> = plan.changes.mapTo(linkedSetOf()) { it.id },
    val applied: AppliedChanges? = null,
    val undone: Boolean = false,
    val expired: Boolean = false,
    val appliedSummary: String = "",
    val corrected: Int? = null,
    val skipped: Int = 0,
    val failed: Int = 0,
) {
    val editable get() = !expired && applied == null && !undone
}

internal data class WriteCardState(
    val plan: LedgerWritePlan,
    val selected: Set<Int> = plan.items.filterNot { it.action == "delete_bill" || it.action == "undo_write" }
        .mapTo(linkedSetOf()) { it.id },
    val states: Map<Int, LedgerWriteStatus> = emptyMap(),
) {
    private val LedgerWriteStatus.mayRetry get() = retryable && !done && !undone

    fun selectable(id: Int) = states[id]?.mayRetry != false

    fun withReceipt(id: Int, status: LedgerWriteStatus) = copy(
        states = states + (id to status),
        selected = if (status.mayRetry) selected else selected - id,
    )
}

internal class ChatTurn(val question: String, refs: List<ContextRef> = emptyList()) {
    var references by mutableStateOf(refs)
        private set

    fun releaseImages() {
        if (references.any { it.jpeg != null }) references = references.map(ContextRef::metadataOnly)
    }

    private companion object { val ids = AtomicLong() }
    val id = ids.incrementAndGet()
    var text by mutableStateOf("")
    private val steps = mutableStateListOf<TraceStep>()
    val trace: List<TraceStep> get() = steps.toList()
    val thinking: String get() = trace.thinkingText()
    var error by mutableStateOf<AiNotice?>(null)
    var errorCode by mutableStateOf<String?>(null)
    var ruleCard by mutableStateOf<RuleCardState?>(null)
    var writeCard by mutableStateOf<WriteCardState?>(null)

    // 只有完整结束的回答进入下轮历史。停止或失败时，部分正文仍可在屏幕上回看。
    var pair by mutableStateOf<ConversationPair?>(null)
        private set

    fun appendThinking(delta: String) {
        if (delta.isEmpty()) return
        val last = steps.lastOrNull()
        if (last is TraceStep.Thought) {
            steps[steps.lastIndex] = TraceStep.Thought(last.text + delta)
        } else if (delta.isNotBlank()) {
            steps.add(TraceStep.Thought(delta))
        }
    }

    // 生成提案后才知道这段话是最终说明还是中间步骤，后者放回该步第一个工具之前。
    fun moveIntermediate(body: String, beforeCallId: Int) {
        text = text.removeSuffix(body)
        if (body.isBlank()) return
        val index = steps.indexOfFirst { it is TraceStep.Tool && it.callId == beforeCallId }
        steps.add(if (index < 0) steps.size else index, TraceStep.Thought(body))
    }

    fun startTool(callId: Int, name: String) {
        steps.add(TraceStep.Tool(callId, TraceTool.fromFunction(name), ToolStatus.RUNNING))
    }

    fun finishTool(callId: Int, failed: Boolean) {
        val index = steps.indexOfLast { it is TraceStep.Tool && it.callId == callId }
        if (index < 0) return
        val step = steps[index] as TraceStep.Tool
        if (step.status == ToolStatus.RUNNING) {
            steps[index] = step.copy(status = if (failed) ToolStatus.FAILED else ToolStatus.DONE)
        }
    }

    fun endPendingTools(status: ToolStatus) {
        steps.forEachIndexed { i, step ->
            if (step is TraceStep.Tool && step.status == ToolStatus.RUNNING) steps[i] = step.copy(status = status)
        }
    }

    fun finish() {
        // 上下文只含最终正文和摘要，不把审核细节或思考当成已经执行的事实。
        val answer = listOfNotNull(text, ruleCard?.plan?.summary,
            writeCard?.let { "已生成账单变更提案，执行状态请核对账本。" })
            .filter(String::isNotBlank).distinct().joinToString("\n")
        if (error == null && answer.isNotBlank()) pair = ConversationPair(historyQuestion(), LogPrivacy.sessionText(answer))
    }

    // 追问保留本轮的文字范围，不重新附加图片。
    private fun historyQuestion() = references.withQuestion(question)

    fun resetForRetry() {
        text = ""
        steps.clear()
        error = null
        errorCode = null
    }

    suspend fun restore(message: Exchange) {
        references = message.references
        text = message.body ?: message.answer.orEmpty()
        if (message.trace.isEmpty()) appendThinking(message.thinking)
        else steps.addAll(message.trace)
        pair = message.answer?.let { ConversationPair(historyQuestion(), it) }
        errorCode = if (pair == null) message.errorCode else null
        error = if (pair == null) {
            message.errorCode?.let { AiNotice.from(it, R.string.agent_connection_error) }
                ?: AiNotice(R.string.agent_interrupted)
        } else null
        ruleCard = restoreCard(message.ruleCard) { raw ->
            val saved = PlanSnapshots.restoreRule(raw)
            RuleCardState(saved.plan, saved.selected, saved.applied, saved.undone, saved.expired, saved.appliedSummary)
        }
        writeCard = restoreCard(message.writeCard) { raw ->
            val saved = PlanSnapshots.restoreWrites(raw)
            WriteCardState(saved.plan, saved.selected, saved.states)
        }
    }

    // 单张卡片无法解析时仍保留本轮正文、另一张卡和其他历史。
    private suspend fun <T> restoreCard(raw: JsonObject?, restore: suspend (JsonObject) -> T): T? {
        if (raw == null) return null
        return try {
            restore(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = AiNotice(R.string.agent_card_unavailable)
            null
        }
    }
}
