package net.ankio.auto.ui.screen.agent

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.ai.AgentSettings
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentContextManager
import org.ezbook.server.agent.AgentEvent
import org.ezbook.server.agent.AgentLoop
import org.ezbook.server.agent.AgentToolRegistry
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.model.RuleChangeAuditModel

internal data class ChatModelChoices(
    val profiles: List<AiModelProfile>,
    val recognitionId: String,
    val assistantId: String,
)

/** 活动级共享聊天。模型、流式输出和上下文估算随当前会话切换。 */
internal class AgentChatViewModel : ViewModel() {
    private val sessions = SessionCoordinator(viewModelScope, ::resetContext)
    private val plans: PlanExecutionController = PlanExecutionController(viewModelScope, sessions) { ready }

    val turns get() = sessions.turns
    val draft get() = sessions.draft
    val iconDraft get() = sessions.iconDraft
    var input by draft
    val active get() = sessions.active
    val analysis get() = sessions.analysis
    val loadingSession get() = sessions.loading
    val sessionError get() = sessions.error
    val saving get() = plans.saving
    val ready get() = !running && !saving && !loadingSession
    val canManageSessions get() = !running && !saving && sessions.idle
    // 保留清空时取消正在进行的手动压缩；正常回答和写入期间不可清空。
    val canClear get() = (!running || compacting) && !saving && sessions.idle && !sessions.receiptPending
    val audits get() = plans.audits
    val hasMore get() = plans.hasMore
    val supportsHistoryCorrection get() = plans.supportsHistoryCorrection
    val conversationSummary get() = sessions.summary
    val compactedCount get() = sessions.compacted
    val usedTokens get() = sessions.tokens

    var running by mutableStateOf(false)
        private set
    var model by mutableStateOf("")
        private set
    var modelProtocol by mutableStateOf<AiProtocol?>(null)
        private set
    var custom by mutableStateOf(false)
        private set
    var contextLength by mutableIntStateOf(DefaultData.AGENT_CONTEXT_LENGTH)
        private set
    var usageMeasured by mutableStateOf(false)
        private set
    var compacting by mutableStateOf(false)
        private set
    var compactError by mutableStateOf<AiNotice?>(null)
        private set
    val canCompact get() = ready && turns.count { it.pair != null } - compactedCount >= 2

    private var contextManager = AgentContextManager()
    private var generation: Job? = null
    private var estimateJob: Job? = null
    private var profileId = ""
    private var endpoint = ""
    private var extraInstructions = ""
    private var refreshAfterGeneration = false

    private fun resetContext() {
        estimateJob?.cancel()
        contextManager = AgentContextManager()
        usageMeasured = false
        compactError = null
    }

    suspend fun refresh(initial: String) {
        sessions.initialize(initial)
        refreshModel()
    }

    fun modelChoices() = synchronized(PrefManager) {
        ChatModelChoices(PrefManager.aiProfiles, PrefManager.activeAiProfileId, PrefManager.agentAiProfileId)
    }

    fun selectModel(id: String) {
        if (!ready) return
        PrefManager.selectAgentAiProfile(id)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { refreshModel() }
    }

    private suspend fun refreshModel() {
        val client = AgentSettings.client()
        if (running) {
            refreshAfterGeneration = true
            return
        }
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
        resetContext()
        sessions.tokens = 0
        if (model.isBlank() || endpoint.isBlank()) return
        val history = sessions.remainingHistory()
        val summary = conversationSummary
        val period = analysis
        estimateJob = viewModelScope.launch {
            sessions.tokens = withContext(Dispatchers.Default) {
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

    suspend fun sessionList() = sessions.list()

    private fun editSession(block: suspend () -> Unit) {
        if (canManageSessions) sessions.edit(block)
    }

    fun newSession() = editSession { sessions.newSession() }
    fun selectSession(row: SessionInfo) = editSession { sessions.selectSession(row) }
    fun renameSession(row: SessionInfo, title: String) = editSession { sessions.renameSession(row, title) }
    fun deleteSession(row: SessionInfo) = editSession { sessions.deleteSession(row) }

    fun openAnalysis(request: AnalysisRequest) {
        closeHistory()
        sessions.openAnalysis(request) {
            plans.awaitSave()
            generation?.cancelAndJoin()
        }
    }

    /** 仅由明确点击触发。重开尚未确认的同一任务时保留选择，不重复请求模型。 */
    suspend fun startIconTask(prompt: String): Boolean {
        if (!canManageSessions) return false
        refresh("")
        if (!canManageSessions || !sessions.initialized) return false
        closeHistory()
        if (turns.firstOrNull()?.question == LogPrivacy.sessionText(prompt.trim())) {
            val pending = turns.any { turn ->
                val card = turn.ruleCard ?: return@any false
                card.editable && card.plan.changes.any {
                    it.type == ChangeType.UPDATE_CATEGORY_ICON || it.type == ChangeType.UPDATE_BOOK_ICON ||
                        it.type == ChangeType.UPDATE_ASSET_ICON
                }
            }
            if (pending || iconDraft.value.isNotBlank()) return true
        }
        if (!sessions.prepareIconTask()) return false
        send(mutableStateOf(prompt))
        return true
    }

    fun clear(editor: MutableState<String> = draft) {
        if (!canClear) return
        stop()
        editor.value = ""
        sessions.clear()
    }

    fun send(editor: MutableState<String> = draft) {
        if (editor.value.isBlank() || !ready) return
        val turn = sessions.beginTurn(editor.value)
        editor.value = ""
        generate(turn)
    }

    fun canRetry(turn: ChatTurn): Boolean =
        !running && turn === turns.lastOrNull() && turn.pair == null &&
            turn.ruleCard == null && turn.writeCard == null

    fun retry(turn: ChatTurn) {
        if (!ready || !canRetry(turn)) return
        turn.resetForRetry()
        sessions.queueSave()
        generate(turn)
    }

    fun compactNow() {
        if (canCompact) generate(null)
    }

    private fun generate(turn: ChatTurn?) {
        estimateJob?.cancel()
        val source = active
        val history = sessions.remainingHistory()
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
                            sessions.tokens = event.usedTokens
                            contextLength = event.contextLength
                            usageMeasured = event.measured
                        }
                        is AgentEvent.ContextCompacted -> {
                            sessions.compact(event.summary, event.compactedTurns, event.estimatedTokens)
                            usageMeasured = false
                            sessions.persist(source)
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
                        is AgentEvent.ThinkingDelta -> if (turn != null) {
                            if (turn.tool.isNotEmpty() && turn.thinking.isNotBlank()) turn.thinking += "\n\n"
                            turn.tool = ""
                            turn.thinking += event.text
                        }
                        is AgentEvent.IntermediateText -> if (turn != null) {
                            turn.text = turn.text.removeSuffix(event.text)
                            turn.thinking = listOf(turn.thinking, event.text).filter(String::isNotBlank)
                                .joinToString("\n\n")
                            previewStart = null
                        }
                        is AgentEvent.ToolRunning -> turn?.tool = event.name
                        is AgentEvent.WritePlanReady -> turn?.writeCard = WriteCardState(event.plan)
                        is AgentEvent.PlanReady -> turn?.ruleCard = RuleCardState(event.plan)
                        is AgentEvent.Failed -> {
                            fail(turn, event.safeMessage)
                            // 失败时也落盘思考过程、已流式展示的部分正文、已生成卡片与真实错误码，避免重开会话退化成“此轮未完成”。
                            if (turn != null) sessions.persist(source)
                        }
                        AgentEvent.Finished -> if (turn != null) {
                            turn.finish()
                            sessions.persist(source)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (turn != null && turn in sessions.turns && turn.pair == null &&
                    (turn.thinking.isNotBlank() || turn.text.isNotBlank() || turn.ruleCard != null || turn.writeCard != null)) {
                    sessions.persist(source)
                }
                throw e
            } catch (_: Exception) {
                ensureActive()
                fail(turn)
                if (turn != null) sessions.persist(source)
            } finally {
                turn?.tool = ""
                generation = null
                compacting = false
                running = false
                if (refreshAfterGeneration) {
                    refreshAfterGeneration = false
                    viewModelScope.launch { refreshModel() }
                }
            }
        }
        generation?.start()
    }

    private fun fail(turn: ChatTurn?, code: String = "") {
        val fallback = if (turn == null) R.string.agent_compact_failed else R.string.agent_connection_error
        val error = AiNotice.from(code, fallback)
        if (turn == null) {
            compactError = error
        } else {
            turn.errorCode = code.ifBlank { "unavailable" }
            turn.error = error
        }
    }

    fun selectRule(turn: ChatTurn, id: Int, on: Boolean) = plans.selectRule(turn, id, on)
    fun selectWrite(turn: ChatTurn, id: Int, on: Boolean) {
        val selected = turn.writeCard?.selected ?: return
        selectWrites(turn, if (on) selected + id else selected - id)
    }
    fun selectWrites(turn: ChatTurn, ids: Set<Int>) = plans.selectWrites(turn, ids)
    fun executeWrites(turn: ChatTurn) = plans.executeWrites(turn)
    fun undoWrite(turn: ChatTurn, id: Int) = plans.undoWrite(turn, id)
    fun apply(turn: ChatTurn) = plans.apply(turn)
    fun rollback(id: Long) = plans.rollback(id)
    fun history(more: Boolean = false) = plans.history(more)
    fun details(row: RuleChangeAuditModel) = plans.details(row)
    fun closeHistory() = plans.closeHistory()
    fun correct(turn: ChatTurn) = plans.correct(turn)
}
