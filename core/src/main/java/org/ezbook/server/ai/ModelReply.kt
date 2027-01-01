/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.JsonElement
import com.google.gson.JsonObject

internal sealed interface ModelDelta {
    data class Thinking(val text: String) : ModelDelta
    data class Text(val text: String) : ModelDelta
    data object Finished : ModelDelta
}

internal const val MAX_MODEL_CALLS = 16

private fun JsonElement?.objectOrNull() = this?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(field: String) = get(field)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
private fun JsonObject.list(field: String) = get(field)?.takeIf { it.isJsonArray }?.asJsonArray ?: com.google.gson.JsonArray()

/** 各帧上报的是累计量。分字段收集，避免重复计算或被末帧省略的输入项覆盖。 */
private class ReplyUsage {
    private var input: Long? = null
    private var cached = 0L
    private var cacheRead = 0L
    private var cacheCreated = 0L
    private var output: Long? = null
    private var thoughts = 0L

    fun read(value: JsonObject?) {
        if (value == null) return
        fun JsonObject.count(field: String) = str(field).toIntOrNull()?.takeIf { it >= 0 }?.toLong()
        val prompt = value.count("prompt_tokens") ?: value.count("promptTokenCount") ?: value.count("input_tokens")
        val completion = value.count("completion_tokens") ?: value.count("candidatesTokenCount") ?: value.count("output_tokens")
        prompt?.let { input = maxOf(input ?: 0L, it) }
        completion?.let { output = maxOf(output ?: 0L, it) }
        val hit = value["prompt_tokens_details"].objectOrNull()?.count("cached_tokens")
            ?: value.count("prompt_cache_hit_tokens")
            ?: value["input_tokens_details"].objectOrNull()?.count("cached_tokens")
            ?: value.count("cachedContentTokenCount")
        cached = maxOf(cached, hit ?: 0L)
        thoughts = maxOf(thoughts, value.count("thoughtsTokenCount") ?: 0L)
        // Anthropic 的缓存读写均在 input_tokens 之外；写入按普通输入计价。
        cacheRead = maxOf(cacheRead, value.count("cache_read_input_tokens") ?: 0L)
        cacheCreated = maxOf(cacheCreated, value.count("cache_creation_input_tokens") ?: 0L)
    }

    val promptTokens: Int? get() = ((input ?: 0L) + cacheRead + cacheCreated)
        .takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    private val generated get() = (output ?: 0L) + thoughts
    val completionTokens: Int? get() = generated.takeIf { output != null || thoughts > 0 }
        ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    val usage: TokenUsage? get() {
        if (input == null && output == null && cached + cacheCreated + cacheRead + thoughts == 0L) return null
        return TokenUsage(((input ?: 0L) - cached).coerceAtLeast(0L) + cacheCreated, cached + cacheRead, generated)
    }
}

/** 单次请求的解码器。工具参数可能跨多个 SSE 块，按 index 拼齐后才交给调度器。 */
internal class ModelReply(private val thinking: Boolean) {
    private class Function {
        var id = ""
        var name = ""
        var signature: String? = null
        val args = StringBuilder()
    }
    private val functions = sortedMapOf<Int, Function>()
    val calls get() = functions.values.mapIndexed { i, f ->
        ToolRequest(f.id.ifBlank { "call_$i" }, f.name, f.args.toString().ifBlank { "{}" }, f.signature, f.id.isNotBlank())
    }
    private val counts = ReplyUsage()
    val usage get() = counts.usage
    val promptTokens get() = counts.promptTokens
    val completionTokens get() = counts.completionTokens
    val body = StringBuilder()
    val thought = StringBuilder()
    val hasOutput get() = body.isNotEmpty() || thought.isNotEmpty() || functions.isNotEmpty() || pending.isNotEmpty()
    private var truncated = false
    private var thinkingTag = false
    private var pending = ""

    private val blocks = sortedMapOf<Int, JsonObject>()
    private val thoughts = mutableMapOf<Int, StringBuilder>()
    val reasoningBlocks get() = blocks.map { (index, block) ->
        thoughts[index]?.let { block.addProperty("thinking", it.toString()) }
        block
    }
    private val outputIndices = mutableMapOf<String, Int>()
    private val textsSeen = mutableSetOf<Int>()
    private val thoughtsSeen = mutableSetOf<Int>()

    fun frame(frame: JsonObject, emit: (ModelDelta) -> Unit) {
        val type = frame.str("type")
        if (frame["error"]?.isJsonNull == false || type == "error") throw AiFailure("response")
        counts.read(frame["usage"].objectOrNull() ?: frame["usageMetadata"].objectOrNull())
        when {
            type.startsWith("response.") -> responseEvent(frame, type, emit)
            frame.has("output") || frame.has("output_text") || frame.has("incomplete_details") -> response(frame, emit)
            frame.has("choices") -> chat(frame, emit)
            frame.has("candidates") -> gemini(frame, emit)
            else -> anthropic(frame, type, emit)
        }
        if (functions.size > MAX_MODEL_CALLS || body.length + thought.length > 256_000) throw AiFailure("limit")
    }

    private fun chat(frame: JsonObject, emit: (ModelDelta) -> Unit) {
        frame.list("choices").firstOrNull().objectOrNull()?.let { choice ->
            if (choice.str("finish_reason") in setOf("length", "max_tokens")) truncated = true
            val row = choice["delta"].objectOrNull()?.takeIf { it.size() > 0 }
                ?: choice["message"].objectOrNull()
                ?: return@let
            reasoning(row.str("reasoning_content").ifEmpty { row.str("reasoning") }, emit)
            accept(row.str("content"), emit)
            row.list("tool_calls").forEachIndexed { index, element ->
                val call = element.objectOrNull() ?: return@forEachIndexed
                val fn = functions.getOrPut(call.str("index").toIntOrNull() ?: index) { Function() }
                call.str("id").takeIf { it.isNotEmpty() }?.let { fn.id = it }
                call["function"].objectOrNull()?.let {
                    fn.name += it.str("name")
                    it["arguments"]?.takeUnless(JsonElement::isJsonNull)?.let { value ->
                        fn.args.append(if (value.isJsonPrimitive) value.asString else value.toString())
                    }
                }
            }
        }
    }

    private fun gemini(frame: JsonObject, emit: (ModelDelta) -> Unit) {
        val candidate = frame.list("candidates").firstOrNull().objectOrNull() ?: return
        if (candidate.str("finishReason") == "MAX_TOKENS") truncated = true
        candidate["content"].objectOrNull()?.list("parts")?.forEach {
            val part = it.objectOrNull() ?: return@forEach
            if (part.str("thought") == "true") reasoning(part.str("text"), emit) else accept(part.str("text"), emit)
            part["functionCall"].objectOrNull()?.let { call ->
                functions[functions.size] = Function().apply {
                    id = call.str("id")
                    name = call.str("name")
                    args.append(call["args"].objectOrNull()?.toString() ?: "{}")
                    signature = part.str("thoughtSignature").ifBlank { null }
                }
            }
        }
    }

    /** Responses 可能连续发增量、item.done 和带完整 output 的 completed。按输出位置归并一次。 */
    private fun responseEvent(frame: JsonObject, type: String, emit: (ModelDelta) -> Unit) {
        val item = frame["item"].objectOrNull()
        val itemId = item?.str("id").orEmpty().ifBlank { frame.str("item_id") }
        val index = frame.str("output_index").toIntOrNull() ?: outputIndices[itemId] ?: 0
        if (itemId.isNotEmpty()) outputIndices[itemId] = index
        when (type) {
            "response.output_text.delta" -> {
                textsSeen += index
                accept(frame.str("delta"), emit)
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                thoughtsSeen += index
                reasoning(frame.str("delta"), emit)
            }
            "response.output_item.added", "response.output_item.done" ->
                item?.let { output(it, index, emit) }
            "response.function_call_arguments.delta" ->
                functions.getOrPut(index) { Function() }.args.append(frame.str("delta"))
            "response.function_call_arguments.done" ->
                functions.getOrPut(index) { Function() }.replaceArgs(frame.str("arguments"))
            "response.completed" -> frame["response"].objectOrNull()?.let { response(it, emit) }
            "response.failed" -> throw AiFailure("response")
            "response.incomplete" -> incomplete(frame["response"].objectOrNull())
        }
    }

    private fun incomplete(row: JsonObject?): Nothing {
        counts.read(row?.get("usage").objectOrNull())
        val reason = row?.get("incomplete_details").objectOrNull()?.str("reason")
        throw AiFailure(if (reason == "max_output_tokens") "output_truncated" else "response")
    }

    private fun response(row: JsonObject, emit: (ModelDelta) -> Unit) {
        if (row.str("status") == "incomplete") incomplete(row)
        if (row.str("status") == "failed" || row["error"]?.isJsonNull == false) {
            throw AiFailure("response")
        }
        counts.read(row["usage"].objectOrNull())
        row.list("output").forEachIndexed { position, value ->
            val item = value.objectOrNull() ?: return@forEachIndexed
            output(item, outputIndices[item.str("id")] ?: position, emit)
        }
        if (textsSeen.isEmpty()) accept(row.str("output_text"), emit)
    }

    private fun Function.replaceArgs(value: String) {
        if (value.isNotBlank()) {
            args.clear()
            args.append(value)
        }
    }

    private fun output(item: JsonObject, index: Int, emit: (ModelDelta) -> Unit) {
        when (item.str("type")) {
            "message" -> if (index !in textsSeen) {
                item.list("content").forEach { part ->
                    val block = part.objectOrNull() ?: return@forEach
                    if (block.str("type") == "output_text" && block.str("text").isNotEmpty()) {
                        textsSeen += index
                        accept(block.str("text"), emit)
                    }
                }
            }
            "reasoning" -> {
                val summary = item.list("summary").mapNotNull { it.objectOrNull()?.str("text") }
                if (summary.isNotEmpty() && thoughtsSeen.add(index)) reasoning(summary.joinToString("\n"), emit)
                // store=false 时使用返回的加密推理项，避免引用服务端未保存的会话。
                if (item.str("encrypted_content").isNotBlank()) {
                    blocks[index] = modelObject("type" to "reasoning", "id" to item["id"],
                        "encrypted_content" to item.str("encrypted_content"),
                        "summary" to summary.map { modelObject("type" to "summary_text", "text" to it) })
                }
            }
            "function_call" -> {
                val call = functions.getOrPut(index) { Function() }
                item.str("call_id").takeIf { it.isNotBlank() }?.let { call.id = it }
                item.str("name").takeIf { it.isNotBlank() }?.let { call.name = it }
                call.replaceArgs(item.str("arguments"))
            }
        }
    }

    private fun anthropic(frame: JsonObject, type: String, emit: (ModelDelta) -> Unit) {
        val stop = if (type == "message_delta") frame["delta"].objectOrNull() else frame
        if (stop?.str("stop_reason") == "max_tokens") truncated = true
        val index = frame.str("index").toIntOrNull() ?: 0
        when (type) {
            "message_start" -> counts.read(frame["message"].objectOrNull()?.get("usage").objectOrNull())
            "content_block_start" -> frame["content_block"].objectOrNull()?.let { block(it, index, emit) }
            "content_block_delta" -> {
                val delta = frame["delta"].objectOrNull() ?: return
                when (delta.str("type")) {
                    "text_delta" -> accept(delta.str("text"), emit)
                    "thinking_delta" -> {
                        val text = delta.str("thinking")
                        reasoning(text, emit)
                        thoughts[index]?.append(text)
                    }
                    "signature_delta" -> blocks[index]?.let {
                        it.addProperty("signature", it.str("signature") + delta.str("signature"))
                    }
                    "input_json_delta" -> functions[index]?.args?.append(delta.str("partial_json"))
                }
            }
            else -> frame.list("content").forEachIndexed { i, element ->
                element.objectOrNull()?.let { block(it, i, emit) }
            }
        }
    }

    private fun block(item: JsonObject, index: Int, emit: (ModelDelta) -> Unit) {
        when (item.str("type")) {
            "text" -> accept(item.str("text"), emit)
            "thinking" -> {
                reasoning(item.str("thinking"), emit)
                thoughts[index] = StringBuilder(item.str("thinking"))
                blocks[index] = modelObject("type" to "thinking", "signature" to item.str("signature"))
            }
            "redacted_thinking" -> blocks[index] = modelObject("type" to "redacted_thinking", "data" to item.str("data"))
            "tool_use" -> functions[index] = Function().apply {
                id = item.str("id")
                name = item.str("name")
                item["input"].objectOrNull()?.takeIf { it.size() > 0 }?.let { args.append(it) }
            }
        }
    }

    private fun reasoning(piece: String, emit: (ModelDelta) -> Unit) {
        if (piece.isEmpty()) return
        thought.append(piece)
        if (thinking) emit(ModelDelta.Thinking(piece))
    }

    private fun accept(piece: String, emit: (ModelDelta) -> Unit, end: Boolean = false) {
        var text = pending + piece
        pending = ""
        while (text.isNotEmpty()) {
            val tag = if (thinkingTag) "</think>" else "<think>"
            val index = text.indexOf(tag, ignoreCase = true)
            val tail = if (index >= 0 || end) 0 else (1 until tag.length).lastOrNull {
                text.endsWith(tag.take(it), true)
            } ?: 0
            val chunk = text.take(if (index >= 0) index else text.length - tail)
            if (thinkingTag) reasoning(chunk, emit) else if (chunk.isNotEmpty()) {
                body.append(chunk)
                emit(ModelDelta.Text(chunk))
            }
            if (index < 0) {
                pending = text.takeLast(tail)
                break
            }
            thinkingTag = !thinkingTag
            text = text.drop(index + tag.length)
        }
    }

    fun finish(emit: (ModelDelta) -> Unit) {
        accept("", emit, end = true)
        // 文本可流式展示，但截断的正文、未闭合的思考标签、工具和摘要都不得作为完整结果交付。
        if (truncated || thinkingTag) throw AiFailure("output_truncated")
        if (body.isBlank() && functions.isEmpty()) {
            throw AiFailure(if (thought.isNotBlank()) "empty_reasoning" else "empty")
        }
        emit(ModelDelta.Finished)
    }
}
