/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.storage.LogPrivacy

/** 活动级的当前会话。切换要等正在写入的回执，所有快照始终绑定操作发起时的会话。 */
internal class SessionCoordinator(
    private val scope: CoroutineScope,
    private val resetContext: () -> Unit,
) {
    val turns = mutableStateListOf<ChatTurn>()
    val draft = mutableStateOf("")
    // 浮层与展开后的全屏共用追问草稿，不占用底栏输入框。
    val iconDraft = mutableStateOf("")
    var active by mutableStateOf(SessionInfo())
        private set
    var analysis by mutableStateOf("")
        private set
    var summary by mutableStateOf("")
        private set
    var compacted by mutableIntStateOf(0)
        private set
    var tokens by mutableIntStateOf(0)
    var error by mutableStateOf(false)
        private set
    var receiptPending by mutableStateOf(false)
        private set

    var initialized = false
        private set
    private var handoff: Job? = null
    private val switching = Mutex()
    private var tasks by mutableIntStateOf(0)
    private var pendingSaves by mutableIntStateOf(0)
    val loading get() = tasks > 0
    val idle get() = !loading && pendingSaves == 0

    suspend fun initialize(initial: String) {
        if (initialized) return
        action {
            // Tab 和独立入口可能同时恢复同一活动。只有首次读取可以替换当前会话。
            if (initialized) return@action
            val saved = AgentSessions.access { list().firstOrNull()?.let(::read) }
            if (saved != null) restore(saved, keepDraft = true)
            if (draft.value.isEmpty()) draft.value = initial
            initialized = true
        }
    }

    suspend fun list() = AgentSessions.access { list() }

    private suspend fun action(block: suspend () -> Unit) {
        tasks++
        try {
            switching.withLock {
                block()
                error = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true
        } finally {
            tasks--
        }
    }

    private suspend fun restore(session: ChatSession, keepDraft: Boolean = false) {
        val restored = withContext(Dispatchers.IO) {
            session.messages.map { message -> ChatTurn(message.question).apply { restore(message) } }
        }
        display(session, restored, keepDraft)
    }

    private fun display(session: ChatSession, restored: List<ChatTurn>, keepDraft: Boolean = false) {
        resetContext()
        if (!keepDraft && session.info.id != active.id) draft.value = ""
        iconDraft.value = ""
        active = session.info
        turns.clear()
        turns.addAll(restored)
        summary = session.summary
        compacted = session.compacted
        analysis = session.analysis
        tokens = session.tokens
    }

    fun beginTurn(question: String): ChatTurn {
        initialized = true
        val turn = ChatTurn(LogPrivacy.sessionText(question.trim()))
        if (active.title.isBlank()) active = active.copy(title = safeTitle(turn.question))
        turns += turn
        queueSave()
        return turn
    }

    // 只在完整问答上计数，未完成的气泡不占摘要轮次，也不重复发送已压缩原文。
    fun remainingHistory() = turns.asSequence().mapNotNull { it.pair }.drop(compacted).toList()

    fun compact(text: String, count: Int, estimatedTokens: Int) {
        summary = LogPrivacy.sessionText(text)
        compacted += count
        tokens = estimatedTokens
    }

    fun queueSave(selectionOnly: Boolean = false) {
        val source = active
        scope.launch(start = CoroutineStart.UNDISPATCHED) { persist(source, selectionOnly) }
    }

    suspend fun persist(source: SessionInfo, selectionOnly: Boolean = false): Boolean {
        if (active.id != source.id) return false
        val messages = turns.map { it.snapshot() }
        val snapshot = ChatSession(source, emptyList(), summary, compacted, analysis, tokens)
        // 勾选已在内存生效；串行存储保证紧接着的读取排在原子替换之后。
        if (!selectionOnly) pendingSaves++
        return withContext(NonCancellable) {
            try {
                AgentSessions.access { save(snapshot.copy(messages = messages.map { it() })) }
                if (active.id == source.id) {
                    error = false
                    receiptPending = false
                }
                true
            } catch (_: Exception) {
                if (active.id == source.id) error = true
                false
            } finally {
                if (!selectionOnly) pendingSaves--
            }
        }
    }

    class ReceiptNotSaved : Exception()

    suspend fun saveReceipt(source: SessionInfo) {
        if (!persist(source)) {
            receiptPending = true
            throw ReceiptNotSaved()
        }
    }

    fun edit(block: suspend () -> Unit) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            action {
                if (receiptPending) saveReceipt(active)
                block()
            }
        }
    }

    suspend fun newSession() {
        val fresh = ChatSession()
        AgentSessions.access { save(fresh) }
        display(fresh, emptyList())
    }

    suspend fun selectSession(row: SessionInfo) {
        if (row.id != active.id) restore(AgentSessions.access { select(row) })
    }

    suspend fun renameSession(row: SessionInfo, title: String) {
        val name = safeTitle(title)
        if (name.isEmpty()) return
        val renamed = row.copy(title = name)
        AgentSessions.access { rename(renamed) }
        if (active.id == row.id) active = renamed
    }

    suspend fun deleteSession(row: SessionInfo) {
        val current = active.id == row.id
        val next = AgentSessions.access {
            val remaining = delete(row.id)
            if (current) remaining.firstOrNull()?.let(::read) else null
        }
        if (current) restore(next ?: ChatSession())
    }

    fun openAnalysis(request: AnalysisRequest, beforeSwitch: suspend () -> Unit) {
        initialized = true
        handoff?.cancel()
        handoff = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            action {
                beforeSwitch()
                if (receiptPending) saveReceipt(active)
                val context = request.context()
                val session = AgentSessions.access {
                    val previous = list().firstOrNull { it.period == request.key }?.let(::read)
                    val target = previous ?: ChatSession(SessionInfo(title = request.title, period = request.key))
                    target.copy(analysis = context).also(::save)
                }
                restore(session)
            }
        }
    }

    suspend fun prepareIconTask(): Boolean {
        if (!initialized || !idle) return false
        if (receiptPending && !persist(active)) return false
        if (turns.isNotEmpty() || analysis.isNotEmpty() || active.period.isNotEmpty()) {
            // 首个问题与新会话一起保存，无需先发布空会话。
            display(ChatSession(), emptyList(), keepDraft = true)
        }
        return true
    }

    fun clear() {
        display(ChatSession(SessionInfo(id = active.id)), emptyList())
        queueSave()
    }

    private fun safeTitle(value: String) = LogPrivacy.sessionText(value).trim().lineSequence().first()
        .take(48).trimEnd { it.isHighSurrogate() }
}
