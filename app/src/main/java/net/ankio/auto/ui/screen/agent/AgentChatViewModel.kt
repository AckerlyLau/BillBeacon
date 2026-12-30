package net.ankio.auto.ui.screen.agent

import java.util.concurrent.atomic.AtomicLong

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.utils.PrefManager
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.adapter.AppAdapterManager
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.agent.LedgerWriteExecutor
import org.ezbook.server.agent.LedgerWritePlan
import org.ezbook.server.agent.LedgerWriteStatus
import org.ezbook.server.agent.AgentContextManager
import org.ezbook.server.agent.AgentEvent
import org.ezbook.server.agent.AgentLoop
import org.ezbook.server.agent.AgentToolRegistry
import org.ezbook.server.agent.AppliedChanges
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.ConversationPair
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.agent.RuleChangePlan
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.model.RuleChangeAuditModel

internal typealias WriteItemState = LedgerWriteStatus

internal class ChatTurn(val question: String) {
    private companion object { val ids = AtomicLong() }
    val id = ids.incrementAndGet()
    var text by mutableStateOf("")
    var thinking by mutableStateOf("")
    var tool by mutableStateOf("")
    var error by mutableStateOf<AiNotice?>(null)
    var plan by mutableStateOf<RuleChangePlan?>(null)
    var writePlan by mutableStateOf<LedgerWritePlan?>(null)
    var writeStates by mutableStateOf<Map<Int, WriteItemState>>(emptyMap())
    var selected by mutableStateOf(emptySet<Int>())
    var applied by mutableStateOf<AppliedChanges?>(null)
    var undone by mutableStateOf(false)
    var corrected by mutableStateOf<Int?>(null)
    var skipped by mutableStateOf(0)
    var failed by mutableStateOf(0)

    // 只有完整结束的回答进入下轮历史。停止或失败时，部分正文仍可在屏幕上回看。
    var pair by mutableStateOf<ConversationPair?>(null)
        private set

    fun finish() {
        // 写入明细、回执和撤销快照仅存在于本次会话卡片，恢复历史不会重建执行入口。
        val summary = if (writePlan != null) "已生成账单变更提案，执行状态请核对账本。" else plan?.summary.orEmpty()
        val answer = when {
            summary.isBlank() || summary == text -> text
            text.isBlank() -> summary
            else -> "$text\n$summary"
        }
        if (error == null && answer.isNotBlank()) pair = ConversationPair(question, LogPrivacy.sessionText(answer))
    }
}

internal class AgentChatViewModel : ViewModel() {
    val turns = mutableStateListOf<ChatTurn>()
    val draft = mutableStateOf("")
    // 当前图标任务的浮层和全屏页共用追问草稿，不占用底栏输入框。
    val iconDraft = mutableStateOf("")
    var input by draft
    var active by mutableStateOf(SessionInfo())
        private set
    var analysis by mutableStateOf("")
        private set
    private var sessionTasks by mutableIntStateOf(0)
    private var pendingSaves by mutableIntStateOf(0)
    val loadingSession get() = sessionTasks > 0
    val ready get() = !running && !saving && !loadingSession
    private val sessionIdle get() = !saving && !loadingSession && pendingSaves == 0
    val canManageSessions get() = !running && sessionIdle
    // 保留清空时取消正在进行的手动压缩；正常回答和写入期间不可清空。
    val canClear get() = (!running || compacting) && sessionIdle
    var sessionError by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var model by mutableStateOf("")
        private set
    var modelProtocol by mutableStateOf<AiProtocol?>(null)
        private set
    var custom by mutableStateOf(false)
        private set
    var audits by mutableStateOf<List<RuleChangeAuditModel>?>(null)
        private set
    var hasMore by mutableStateOf(false)
        private set
    var conversationSummary by mutableStateOf("")
        private set
    var compactedCount by mutableStateOf(0)
        private set
    var usedTokens by mutableStateOf(0)
        private set
    var contextLength by mutableStateOf(DefaultData.AGENT_CONTEXT_LENGTH)
        private set
    var usageMeasured by mutableStateOf(false)
        private set
    var compacting by mutableStateOf(false)
        private set
    var compactError by mutableStateOf<AiNotice?>(null)
        private set
    val canCompact: Boolean
        get() = !loadingSession && !running && !saving && turns.count { it.pair != null } - compactedCount >= 2

    private var contextManager = AgentContextManager()
    private val executor by lazy { RuleChangeExecutor() }
    private val writer by lazy { LedgerWriteExecutor(current = AppAdapterManager::agentLedger) }
    private var generation: Job? = null
    private var estimateJob: Job? = null
    private var profileId = ""
    private var endpoint = ""
    private var extraInstructions = ""
    private var initialized = false
    private var handoff: Job? = null

    suspend fun refresh(initial: String) {
        if (!initialized) {
            sessionAction {
                val saved = AgentSessions.access { list().firstOrNull()?.let(::read) }
                if (saved != null && !initialized) restore(saved, keepDraft = true)
                if (input.isEmpty()) input = initial
                initialized = true
            }
        }
        refreshModel()
    }

    fun selectModel(id: String) {
        if (!ready) return
        PrefManager.selectAgentAiProfile(id)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { refreshModel() }
    }

    private suspend fun refreshModel() {
        val client = AgentSettings.client()
        val profile = client.profile
        val protocol = profile.protocol.takeIf { profile.model.isNotBlank() }
        if (profileId == profile.profileId && endpoint == profile.endpoint && custom == profile.custom &&
            model == profile.model && modelProtocol == protocol && contextLength == profile.contextLength &&
            extraInstructions == profile.extraInstructions) return
        profileId = profile.profileId
        endpoint = profile.endpoint
        extraInstructions = profile.extraInstructions
        custom = profile.custom
        model = profile.model
        modelProtocol = protocol
        contextLength = profile.contextLength
        contextManager = AgentContextManager()
        usageMeasured = false
        usedTokens = 0
        estimateJob?.cancel()
        if (model.isBlank() || endpoint.isBlank() || running) return
        val history = remainingHistory()
        val summary = conversationSummary
        val period = analysis
        estimateJob = viewModelScope.launch {
            usedTokens = withContext(Dispatchers.Default) {
                try {
                    AgentLoop(client).estimateContext(history, summary, period)
                } catch (_: IllegalArgumentException) {
                    // 旧档案的地址可能不完整，等用户补全配置后再估算。
                    0
                }
            }
        }
    }

    fun stop() {
        // 上游流关闭并完成取消后，才允许新一轮发送。
        generation?.cancel()
    }

    private suspend fun sessionAction(block: suspend () -> Unit) {
        sessionTasks++
        try {
            block()
            sessionError = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            sessionError = true
        } finally {
            sessionTasks--
        }
    }

    /** 抽屉只读索引。由当前页面控制读取的生命周期，不占用聊天切换或生成状态。 */
    suspend fun sessionList() = AgentSessions.access { list() }

    private fun editSessions(block: suspend () -> Unit) {
        if (!canManageSessions) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { sessionAction(block) }
    }

    private fun restore(session: ChatSession, keepDraft: Boolean = false) {
        estimateJob?.cancel()
        if (!keepDraft && session.info.id != active.id) input = ""
        iconDraft.value = ""
        active = session.info
        turns.clear()
        for (message in session.messages) {
            turns += ChatTurn(message.question).apply {
                text = message.answer.orEmpty()
                finish()
                if (pair == null) error = AiNotice(R.string.agent_interrupted)
            }
        }
        conversationSummary = session.summary
        compactedCount = session.compacted
        analysis = session.analysis
        usedTokens = session.tokens
        usageMeasured = false
        compactError = null
        contextManager = AgentContextManager()
    }

    private fun persist(): Job {
        val snapshot = ChatSession(active, turns.map { Exchange(it.question, it.pair?.answer) },
            conversationSummary, compactedCount, analysis, usedTokens)
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // 页面退出时也完成已排队的原子替换，后续读取排在写入之后。
            pendingSaves++
            withContext(NonCancellable) {
                sessionError = try {
                    AgentSessions.access { save(snapshot) }
                    false
                } catch (_: Exception) {
                    true
                } finally {
                    pendingSaves--
                }
            }
        }
    }

    fun newSession() = editSessions {
        val fresh = ChatSession()
        AgentSessions.access { save(fresh) }
        restore(fresh)
    }

    /** 仅由明确点击触发。重开尚未确认的同一任务时保留选择，不重复请求模型。 */
    suspend fun startIconTask(prompt: String): Boolean {
        if (!canManageSessions) return false
        refresh("")
        if (!initialized || !canManageSessions) return false
        closeHistory()
        val sameTask = turns.firstOrNull()?.question == LogPrivacy.sessionText(prompt.trim())
        if (sameTask) {
            val pending = turns.any { turn ->
                turn.applied == null && turn.plan?.changes?.any {
                    it.type == ChangeType.UPDATE_CATEGORY_ICON || it.type == ChangeType.UPDATE_BOOK_ICON ||
                        it.type == ChangeType.UPDATE_ASSET_ICON
                } == true
            }
            if (pending || iconDraft.value.isNotBlank()) return true
        } else if (turns.isNotEmpty() || analysis.isNotEmpty() || active.period.isNotEmpty()) {
            // send 将新会话连同首个问题一次持久化，无需先发布空会话。
            restore(ChatSession(), keepDraft = true)
        }
        send(mutableStateOf(prompt))
        return true
    }

    fun selectSession(row: SessionInfo) = editSessions {
        if (row.id != active.id) restore(AgentSessions.access { select(row) })
    }

    fun renameSession(row: SessionInfo, title: String) = editSessions {
        val name = safeTitle(title)
        if (name.isEmpty()) return@editSessions
        val renamed = row.copy(title = name)
        AgentSessions.access { rename(renamed) }
        if (active.id == row.id) active = renamed
    }

    fun deleteSession(row: SessionInfo) = editSessions {
        val current = active.id == row.id
        val next = AgentSessions.access {
            val remaining = delete(row.id)
            if (current) remaining.firstOrNull()?.let(::read) else null
        }
        if (current) restore(next ?: ChatSession())
    }

    fun openAnalysis(request: AnalysisRequest) {
        initialized = true
        closeHistory()
        handoff?.cancel()
        handoff = viewModelScope.launch {
            sessionAction {
                generation?.cancelAndJoin()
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

    private fun safeTitle(value: String) = LogPrivacy.sessionText(value).trim().lineSequence().first()
        .take(48).trimEnd { it.isHighSurrogate() }

    fun clear(editor: MutableState<String> = draft) {
        if (!canClear) return
        stop()
        editor.value = ""
        restore(ChatSession(SessionInfo(id = active.id)))
        persist()
    }

    fun send(editor: MutableState<String> = draft) {
        if (editor.value.isBlank() || running || saving || loadingSession) return
        val turn = ChatTurn(LogPrivacy.sessionText(editor.value.trim()))
        editor.value = ""
        if (active.title.isBlank()) active = active.copy(title = safeTitle(turn.question))
        turns += turn
        persist()
        generate(turn)
    }

    fun compactNow() {
        if (canCompact) generate(null)
    }

    // 只在完整问答序列上计数，未完成的气泡不占摘要的轮次，也不重复发送已压缩原文。
    private fun remainingHistory() = turns.asSequence().mapNotNull { it.pair }.drop(compactedCount).toList()

    private fun generate(turn: ChatTurn?) {
        estimateJob?.cancel()
        val history = remainingHistory()
        compactError = null
        compacting = turn == null
        running = true
        generation = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val loop = AgentLoop(AgentSettings.client(), AgentToolRegistry(ledger = AppAdapterManager::agentLedger), contextManager)
                val events = if (turn == null) loop.compact(history, conversationSummary)
                    else loop.run(if (analysis.isEmpty()) turn.question else "$analysis\n${turn.question}",
                        history, conversationSummary)
                var previewStart: Int? = null
                events.flowOn(Dispatchers.IO).collect { event ->
                    ensureActive()
                    when (event) {
                        is AgentEvent.ContextUsage -> {
                            usedTokens = event.usedTokens
                            contextLength = event.contextLength
                            usageMeasured = event.measured
                        }
                        is AgentEvent.ContextCompacted -> {
                            conversationSummary = LogPrivacy.sessionText(event.summary)
                            compactedCount += event.compactedTurns
                            usedTokens = event.estimatedTokens
                            usageMeasured = false
                            persist().join()
                        }
                        is AgentEvent.PreviewDelta -> if (turn != null) {
                            turn.tool = ""
                            if (previewStart == null) previewStart = turn.text.length
                            turn.text += event.text
                        }
                        is AgentEvent.TextDelta -> if (turn != null) {
                            turn.tool = ""
                            val prefix = previewStart?.let { turn.text.take(it) } ?: turn.text
                            turn.text = prefix + event.text
                            previewStart = null
                        }
                        is AgentEvent.ThinkingDelta -> if (turn != null) turn.thinking += event.text
                        is AgentEvent.ToolRunning -> turn?.tool = event.name
                        is AgentEvent.WritePlanReady -> if (turn != null) {
                            turn.writePlan = event.plan
                            turn.selected = event.plan.items.filterNot {
                                it.action == "delete_bill" || it.action == "undo_write"
                            }.mapTo(mutableSetOf()) { it.id }
                        }
                        is AgentEvent.PlanReady -> if (turn != null) {
                            turn.plan = event.plan
                            turn.selected = event.plan.changes.map { it.id }.toSet()
                        }
                        is AgentEvent.Failed -> fail(turn, event.safeMessage)
                        AgentEvent.Finished -> if (turn != null) {
                            turn.finish()
                            persist().join()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                fail(turn)
            } finally {
                turn?.tool = ""
                generation = null
                compacting = false
                running = false
            }
        }
        generation?.start()
    }

    private fun fail(turn: ChatTurn?, code: String = "") {
        val fallback = if (turn == null) R.string.agent_compact_failed else R.string.agent_connection_error
        val error = AiNotice.from(code, fallback)
        if (turn == null) compactError = error else turn.error = error
    }

    private fun transaction(block: suspend () -> Unit) {
        if (loadingSession || saving || running) return
        saving = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { ToastUtils.warn(R.string.agent_conflict) }
            finally { saving = false }
        }
    }

    fun executeWrites(turn: ChatTurn) {
        val plan = turn.writePlan ?: return
        val selected = turn.selected
        if (turn !in turns || selected.isEmpty()) return
        transaction {
            withContext(Dispatchers.IO) {
                writer.execute(plan, selected) { id, status ->
                    withContext(Dispatchers.Main.immediate) {
                        turn.writeStates = turn.writeStates + (id to status)
                        if (!status.retryable) turn.selected = turn.selected - id
                    }
                }
            }
        }
    }

    fun undoWrite(turn: ChatTurn, id: Int) {
        val plan = turn.writePlan ?: return
        if (turn !in turns || turn.writeStates[id]?.canUndo != true) return
        transaction {
            val status = withContext(Dispatchers.IO) { writer.undo(plan, id) }
            turn.writeStates = turn.writeStates + (id to status)
        }
    }

    fun apply(turn: ChatTurn) {
        val plan = turn.plan ?: return
        if (turn.applied != null || turn.selected.isEmpty()) return
        val chosen = turn.selected
        transaction {
            turn.applied = withContext(Dispatchers.IO) { executor.apply(plan, chosen) }
        }
    }

    fun rollback(id: Long) = transaction {
        executor.rollback(id)
        turns.filter { it.applied?.auditId == id }.forEach { it.undone = true }
        audits = audits?.map { if (it.id == id) it.copy(undone = true) else it }
    }

    fun history(more: Boolean = false) = transaction {
        val existing = if (more) audits.orEmpty() else emptyList()
        val page = executor.history(existing.size, 51)
        hasMore = page.size > 50
        audits = existing + page.take(50)
    }

    fun details(row: RuleChangeAuditModel) = runCatching { executor.details(row) }.getOrDefault(emptyList())

    fun closeHistory() { audits = null }

    fun correct(turn: ChatTurn) {
        val applied = turn.applied ?: return
        if (!AppAdapterManager.agentLedger().supportsHistoryCorrection || turn.undone || applied.corrections.isEmpty()) return
        transaction {
            try {
                val result = withContext(Dispatchers.IO) { AppAdapterManager.agentLedger().correctHistory(executor, applied) }
                turn.corrected = (turn.corrected ?: 0) + result.updated
                turn.skipped += result.skipped
                turn.failed = result.failed
                turn.applied = result.remaining
                if (result.remaining.corrections.isNotEmpty()) ToastUtils.warn(R.string.agent_history_failure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ToastUtils.warn(R.string.agent_history_failure)
            }
        }
    }
}
