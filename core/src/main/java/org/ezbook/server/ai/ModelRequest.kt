/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject

private val json = Gson()
internal fun modelObject(vararg fields: Pair<String, Any?>): JsonObject = json.toJsonTree(mapOf(*fields)).asJsonObject

internal data class ToolRequest(
    val id: String, val name: String, val args: String,
    val signature: String? = null, val hasId: Boolean = true,
)

internal data class Turn(
    val role: String, val text: String,
    val calls: List<ToolRequest> = emptyList(), val results: List<String> = emptyList(), val reasoning: String = "",
    val reasoningBlocks: List<JsonObject> = emptyList(),
    val images: List<String> = emptyList(),
) {
    /** 图片只属于提问所在的消息，不能附到历史或 ReAct 工具结果生成的 user 消息上。 */
    val userImages: List<String> get() = if (role == "user") images else emptyList()

    override fun toString() = "Turn(role=$role, images=${images.size}, calls=${calls.size})"
}

/** 单轮识账和多轮助手都在此编码。单轮不注入助手提示词、工具或历史。 */
internal class ModelRequest(
    private val model: String,
    private val prompt: String,
    private val turns: List<Turn>,
    private val stream: Boolean,
    private val tools: List<JsonObject>? = null,
    private val temperature: Double? = null,
    private val outputLimit: Int? = null,
    private val thinking: Boolean = false,
    private val includeUsage: Boolean = false,
) {
    fun encode(protocol: AiProtocol) = when (protocol) {
        AiProtocol.OPENAI_CHAT -> chat()
        AiProtocol.OPENAI_RESPONSES -> responses()
        AiProtocol.GEMINI -> gemini()
        AiProtocol.ANTHROPIC -> anthropic()
    }

    private fun openAiContent(turn: Turn, responses: Boolean): Any {
        if (turn.userImages.isEmpty()) return turn.text
        return buildList {
            if (turn.text.isNotEmpty()) {
                add(modelObject("type" to if (responses) "input_text" else "text", "text" to turn.text))
            }
            for (url in turn.userImages) {
                add(if (responses) modelObject("type" to "input_image", "image_url" to url)
                    else modelObject("type" to "image_url", "image_url" to modelObject("url" to url)))
            }
        }
    }

    private fun chat(): JsonObject {
        val messages = JsonArray()
        messages.add(modelObject("role" to "system", "content" to prompt))
        for (turn in turns) {
            val message = modelObject("role" to turn.role, "content" to openAiContent(turn, responses = false))
            if (turn.calls.isNotEmpty()) {
                if (turn.reasoning.isNotBlank()) message.addProperty("reasoning_content", turn.reasoning)
                message.add("tool_calls", json.toJsonTree(turn.calls.map {
                    modelObject("id" to it.id, "type" to "function", "function" to modelObject("name" to it.name, "arguments" to it.args))
                }))
            }
            messages.add(message)
            for ((call, result) in turn.calls.zip(turn.results)) {
                messages.add(modelObject("role" to "tool", "tool_call_id" to call.id, "content" to result))
            }
        }
        return modelObject("model" to model, "messages" to messages, "temperature" to temperature, "stream" to stream,
            "max_tokens" to outputLimit,
            "stream_options" to if (stream && includeUsage) modelObject("include_usage" to true) else null,
            "tools" to tools?.map { modelObject("type" to "function", "function" to it) })
    }

    private fun responses(): JsonObject {
        val input = JsonArray()
        for (turn in turns) {
            turn.reasoningBlocks.forEach(input::add)
            if (turn.text.isNotEmpty() || turn.userImages.isNotEmpty()) {
                input.add(modelObject("role" to turn.role, "content" to openAiContent(turn, responses = true)))
            }
            for (call in turn.calls) {
                input.add(modelObject("type" to "function_call", "call_id" to call.id,
                    "name" to call.name, "arguments" to call.args))
            }
            for ((call, result) in turn.calls.zip(turn.results)) {
                input.add(modelObject("type" to "function_call_output", "call_id" to call.id, "output" to result))
            }
        }
        return modelObject("model" to model, "instructions" to prompt, "input" to input, "stream" to stream,
            "store" to false, "max_output_tokens" to outputLimit,
            "temperature" to temperature.takeUnless { thinking },
            "reasoning" to if (thinking) modelObject("summary" to "auto") else null,
            "include" to if (thinking) listOf("reasoning.encrypted_content") else null,
            "tools" to tools?.map { fn ->
                // Responses 缺省启用严格参数模式；账单筛选字段绝大多数是可选的。
                modelObject("type" to "function", "name" to fn["name"], "description" to fn["description"],
                    "parameters" to fn["parameters"], "strict" to false)
            })
    }

    private inline fun Turn.inlineImages(add: (String, String) -> Unit) {
        for (url in userImages) add(url.substringBefore(';').removePrefix("data:"), url.substringAfter("base64,"))
    }

    private fun gemini(): JsonObject {
        val contents = JsonArray()
        for (turn in turns) {
            val parts = JsonArray()
            if (turn.text.isNotEmpty()) parts.add(modelObject("text" to turn.text))
            turn.inlineImages { media, data ->
                parts.add(modelObject("inline_data" to modelObject("mime_type" to media, "data" to data)))
            }
            for (call in turn.calls) parts.add(modelObject("functionCall" to modelObject(
                "id" to call.id.takeIf { call.hasId }, "name" to call.name, "args" to json.fromJson(call.args, JsonObject::class.java)
            ), "thoughtSignature" to call.signature))
            contents.add(modelObject("role" to if (turn.role == "assistant") "model" else "user", "parts" to parts))
            if (turn.results.isNotEmpty()) {
                contents.add(modelObject("role" to "user", "parts" to turn.calls.zip(turn.results).map { (call, result) ->
                    modelObject("functionResponse" to modelObject("id" to call.id.takeIf { call.hasId },
                        "name" to call.name, "response" to modelObject("result" to result)))
                }))
            }
        }
        val name = model.substringAfterLast('/').lowercase()
        val v25 = name == "gemini-2.5" || name.startsWith("gemini-2.5-")
        val v3 = Regex("""gemini-3(?:\.\d+)?(?:-.*)?""").matches(name)
        val thinkingConfig = when {
            !v25 && !v3 -> null
            thinking -> modelObject("includeThoughts" to true)
            v3 -> modelObject("thinkingLevel" to "low")
            name.startsWith("gemini-2.5-pro") -> null
            else -> modelObject("thinkingBudget" to 0)
        }
        return modelObject("contents" to contents, "systemInstruction" to modelObject("parts" to listOf(modelObject("text" to prompt))),
            "generationConfig" to modelObject("temperature" to temperature, "thinkingConfig" to thinkingConfig,
                "maxOutputTokens" to outputLimit),
            "tools" to tools?.let { listOf(modelObject("functionDeclarations" to it)) })
    }

    private fun anthropic(): JsonObject {
        val messages = JsonArray()
        for (turn in turns) {
            val content = JsonArray()
            turn.reasoningBlocks.forEach(content::add)
            if (turn.text.isNotEmpty()) content.add(modelObject("type" to "text", "text" to turn.text))
            turn.inlineImages { media, data ->
                content.add(modelObject("type" to "image", "source" to modelObject(
                    "type" to "base64", "media_type" to media, "data" to data)))
            }
            for (call in turn.calls) {
                content.add(modelObject("type" to "tool_use", "id" to call.id, "name" to call.name,
                    "input" to json.fromJson(call.args, JsonObject::class.java)))
            }
            messages.add(modelObject("role" to turn.role, "content" to content))
            if (turn.results.isNotEmpty()) {
                messages.add(modelObject("role" to "user", "content" to turn.calls.zip(turn.results).map { (call, result) ->
                    modelObject("type" to "tool_result", "tool_use_id" to call.id, "content" to result)
                }))
            }
        }
        val max = outputLimit ?: 4096
        val budget = if (thinking && max > 1024) (max / 2).coerceIn(1024, 4096) else null
        return modelObject("model" to model, "system" to prompt, "messages" to messages, "stream" to stream,
            "temperature" to if (budget == null) temperature?.coerceIn(0.0, 1.0) else null,
            "thinking" to budget?.let { modelObject("type" to "enabled", "budget_tokens" to it) },
            "max_tokens" to max, "tools" to tools?.map { fn ->
                modelObject("name" to fn["name"], "description" to fn["description"], "input_schema" to fn["parameters"])
            })
    }
}
