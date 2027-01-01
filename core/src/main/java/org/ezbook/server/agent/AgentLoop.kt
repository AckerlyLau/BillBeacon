package org.ezbook.server.agent

import org.ezbook.server.ai.AiFailure
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.ai.MAX_MODEL_CALLS
import org.ezbook.server.ai.ModelReply
import org.ezbook.server.ai.ToolRequest
import org.ezbook.server.ai.Turn
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

sealed interface AgentEvent {
    data class ContextUsage(val usedTokens: Int, val contextLength: Int, val measured: Boolean) : AgentEvent
    data class ContextCompacted(val compactedTurns: Int, val summary: String, val estimatedTokens: Int) : AgentEvent
    /** callId 只在本轮内递增，不使用模型提供的标识。 */
    data class ToolRunning(val name: String, val label: String, val callId: Int) : AgentEvent
    data class ToolFinished(val callId: Int, val failed: Boolean) : AgentEvent
    data class ThinkingDelta(val text: String) : AgentEvent
    /** ReAct 读到 final 前缀时的临时显示。整轮响应到齐后由正式 TextDelta 替换。 */
    data class PreviewDelta(val text: String) : AgentEvent
    data class TextDelta(val text: String) : AgentEvent
    /** 本步还需追问模型，将已展示的正文移到本步首个工具之前。 */
    data class IntermediateText(val text: String, val beforeCallId: Int) : AgentEvent
    data class PlanReady(val plan: RuleChangePlan) : AgentEvent
    data class WritePlanReady(val plan: LedgerWritePlan) : AgentEvent
    data object Finished : AgentEvent
    data class Failed(val safeMessage: String) : AgentEvent
}

data class ConversationPair(val question: String, val answer: String)

class AgentLoop(
    private val client: AgentLlmClient,
    private val tools: AgentToolRegistry = AgentToolRegistry(),
    private val contextManager: AgentContextManager = AgentContextManager(),
) {
    internal companion object { const val maxSteps = MAX_MODEL_CALLS }

    private fun nativeTools() = when (client.profile.mode) {
        "native" -> true
        "react" -> false
        else -> client.capabilities.supports(client.profile) != false
    }

    /** 切换模型后用新协议的请求结构重新估算，不发请求，也不复用上个模型的实测值。 */
    fun estimateContext(history: List<ConversationPair>, summary: String, analysis: String): Int {
        if (history.isEmpty() && summary.isBlank() && analysis.isBlank() &&
            client.profile.extraInstructions.isBlank()) return 0
        val privacy = AgentPrivacy(client.profile.key, "")
        val context = ConversationContext(client, privacy, history, summary, analysis.ifBlank { null })
        return context.payload(nativeTools()).promptEstimate()
    }

    fun compact(history: List<ConversationPair>, existingSummary: String = ""): Flow<AgentEvent> = flow<AgentEvent> {
        val context = ConversationContext(client, tools.adapter().privacy(client.profile.key), history, existingSummary)
        context.compact(nativeTools(), manual = true)?.let {
            contextManager.reset()
            emit(it)
            emit(AgentEvent.ContextUsage(it.estimatedTokens, client.profile.contextLength, false))
        }
        emit(AgentEvent.Finished)
    }.safeFailures()

    fun run(
        question: String,
        history: List<ConversationPair> = emptyList(),
        summary: String = "",
        images: List<String> = emptyList(),
    ): Flow<AgentEvent> = flow<AgentEvent> {
        val profile = client.profile
        var native = nativeTools()
        val adapter = tools.adapter()
        val privacy = adapter.privacy(profile.key)
        val context = ConversationContext(client, privacy, history, summary, question, images.toList())
        var used = 0
        var step = 0
        var recovered = false
        var emergency = false
        var ruleReady = false
        var writeReady = false
        suspend fun execute(request: ToolRequest, tool: AgentToolDef?, historyCalls: MutableList<ToolRequest>): AgentToolResult {
            // 工具历史只保留经校验的参数。未知工具不回显模型给出的名称。
            val call = request.copy(id = privacy.redact(request.id), name = tool?.name ?: "unknown",
                args = "{}", signature = request.signature?.let(privacy::redact))
            historyCalls += call
            if (tool == null) return AgentToolResult("""{"error":"unknown_tool"}""")
            val args = request.args.takeIf { it.length <= 32_000 }?.let {
                runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
            }
            if (args == null || privacy.sensitive(args)) return AgentToolResult("""{"error":"invalid_arguments"}""")
            // 配图校验失败时不把模型误填的图片或账户原文再送回上下文。
            if (context.icons != IconDomain.ASSET || tool.name != PROPOSE) {
                historyCalls[historyCalls.lastIndex] = call.copy(args = privacy.samples(args).toString())
            }
            val result = tools.call(tool.name, args, adapter, profile.key)
            if (result.plan?.changes?.any { it.type.isIcon && it.type != context.icons?.change } == true) {
                return AgentToolResult("""{"error":"validation","field":"type","retry":true}""")
            }
            return result
        }

        while (step < maxSteps) {
            var body = context.payload(native)
            var estimate = body.promptEstimate()
            if (emergency || contextManager.calibrated(profile, estimate) >= profile.compactTriggerTokens) {
                val previousEstimate = estimate
                context.foldTools(emergency)
                context.compact(native)?.let {
                    contextManager.reset()
                    emit(it)
                }
                body = context.payload(native)
                estimate = body.promptEstimate()
                if (emergency && estimate >= previousEstimate) throw AiFailure("context_overflow")
                emergency = false
            }
            emit(AgentEvent.ContextUsage(contextManager.calibrated(profile, estimate), profile.contextLength, false))
            val reply = ModelReply(profile.thinking)
            val answer = ReactAnswer()
            try {
                client.stream(body, native, reply).collect { delta ->
                    when (delta) {
                        is AgentDelta.Thinking -> emit(AgentEvent.ThinkingDelta(delta.text))
                        is AgentDelta.Text -> {
                            if (native) emit(AgentEvent.TextDelta(delta.text))
                            else {
                                val piece = answer.delta(delta.text)
                                if (piece.isNotEmpty()) emit(AgentEvent.PreviewDelta(piece))
                            }
                        }
                        AgentDelta.Finished -> Unit
                    }
                }
            } catch (e: AiFailure) {
                if (e.code == "context_overflow" && !recovered) {
                    recovered = true
                    emergency = true
                    continue
                }
                if (!native || e.code != "tools_unsupported") throw e
                step++
                client.capabilities.record(profile, false)
                native = false
                continue
            }
            step++
            reply.promptTokens?.let {
                contextManager.record(profile, estimate, it)
                emit(AgentEvent.ContextUsage(it, profile.contextLength, true))
            }
            val text = reply.body.toString()
            val requests = if (native) {
                if (reply.calls.isNotEmpty()) client.capabilities.record(profile, true)
                reply.calls
            } else {
                val action = parseAction(text)
                when (action?.textField("action")) {
                    "tool" -> listOf(ToolRequest("", action.textField("name") ?: throw AiFailure("response"), action["args"]?.toString() ?: "{}"))
                    "final" -> {
                        val final = action.textField("answer")?.takeIf { it.isNotBlank() } ?: throw AiFailure("response")
                        emit(AgentEvent.TextDelta(final))
                        emptyList()
                    }
                    else -> {
                        if (text.isBlank()) throw AiFailure("response")
                        emit(AgentEvent.TextDelta(answer.recoveredFinal() ?: text))
                        emptyList()
                    }
                }
            }
            // 普通查询的念白先归入思考；有提案时要等结果，最终确认卡的说明保留在正文。
            val preface = if (native && text.isNotEmpty() && requests.isNotEmpty() &&
                step < maxSteps && used + requests.size <= maxSteps
            ) AgentEvent.IntermediateText(text, used + 1) else null
            val mayPropose = requests.any { agentTools[it.name]?.proposal == true }
            if (preface != null && !mayPropose) emit(preface)

            val results = mutableListOf<String>()
            val historyCalls = mutableListOf<ToolRequest>()
            var rulePlan: RuleChangePlan? = null
            var writePlan: LedgerWritePlan? = null
            var hadError = false
            for (request in requests) {
                val tool = agentTools[request.name]?.takeIf { it.visibleTo(context.icons) }
                // 最后一次模型回复后没有机会再使用查询结果，提案仍可直接生成卡片。
                if (step == maxSteps && tool?.proposal != true) continue
                if (++used > maxSteps) throw AiFailure("limit")
                emit(AgentEvent.ToolRunning(tool?.name ?: "unknown", tool?.label ?: "未知工具", used))
                val result: AgentToolResult
                val failed = try {
                    result = execute(request, tool, historyCalls)
                    val value = JsonParser.parseString(result.content)
                    value.isJsonObject && value.asJsonObject.has("error")
                } catch (e: Throwable) {
                    if (e !is CancellationException) emit(AgentEvent.ToolFinished(used, failed = true))
                    throw e
                }
                emit(AgentEvent.ToolFinished(used, failed))
                if (failed) hadError = true
                if (!ruleReady) rulePlan = rulePlan ?: result.plan
                if (!writeReady) writePlan = writePlan ?: result.writePlan
                results.add(result.content)
            }
            // 先交付每类首份有效预览。并行调用的错误仍传回模型，不让重试吞掉或覆盖已有卡片。
            rulePlan?.let {
                emit(AgentEvent.PlanReady(it))
                ruleReady = true
            }
            writePlan?.let {
                emit(AgentEvent.WritePlanReady(it))
                writeReady = true
            }
            val delivered = rulePlan != null || writePlan != null
            val retry = delivered && results.size > 1 && hadError
            val finalCard = (delivered && !retry) || (step == maxSteps && (ruleReady || writeReady))
            if (requests.isEmpty() || finalCard) {
                emit(AgentEvent.Finished)
                return@flow
            }
            if (preface != null && mayPropose) emit(preface)
            context.steps += Turn("assistant", if (native) privacy.conversation(text) else "",
                historyCalls, results, privacy.conversation(reply.thought.toString()),
                reasoningBlocks = reply.reasoningBlocks.filterNot { privacy.sensitive(it) })
        }
        throw AiFailure("limit")
    }.safeFailures()

    private fun Flow<AgentEvent>.safeFailures() = catch { error ->
        if (error is CancellationException) throw error
        emit(AgentEvent.Failed((error as? AiFailure)?.code ?: "unavailable"))
    }

    private fun JsonObject.textField(name: String) = get(name)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun parseAction(text: String): JsonObject? {
        val envelope = text.trim()
        // 允许模型先用一两句说明下一步。只接受单一完整对象，示例后的说明或并列指令仍按正文展示。
        val start = envelope.indexOf('{')
        if (start !in 0..256) return null
        val prefix = envelope.take(start)
        val body = if ("```" in prefix) {
            val language = prefix.substringAfter("```").trim()
            if (!envelope.endsWith("```") || language.isNotEmpty() && !language.equals("json", true)) return null
            envelope.substring(start, envelope.length - 3).trimEnd()
        } else envelope.substring(start)
        if (!body.endsWith('}')) return null
        // 禁止宽松解析把未加引号的 tool 变为指令。重复协议字段也不接受。
        return runCatching {
            JsonReader(body.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                val action = JsonObject()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (action.has(key)) return null
                    action.add(key, JsonParser.parseReader(reader))
                }
                reader.endObject()
                action.takeIf {
                    reader.peek() == JsonToken.END_DOCUMENT && it.textField("action") in setOf("tool", "final")
                }
            }
        }.getOrNull()
    }
}
