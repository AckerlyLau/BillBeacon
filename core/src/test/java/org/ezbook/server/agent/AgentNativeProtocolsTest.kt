/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AgentNativeProtocolsTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "synthetic-client-key"
    private val protocols = listOf(AiProtocol.OPENAI_RESPONSES, AiProtocol.ANTHROPIC)

    @Before fun start() = runBlocking {
        server.start()
        db.seedDirectory()
    }

    @After fun stop() {
        CoreRuntime.setAiSecretProvider(null)
        server.shutdown()
    }

    private fun loop(protocol: AiProtocol) = AgentLoop(AgentLlmClient(AgentProfile(
        protocol.id, server.url("/").toString(), key, "demo", maxOutputTokens = 6000,
    )))

    private fun events(vararg frames: Pair<String, JsonObject>) {
        val sse = frames.joinToString("") { (type, json) -> "event: $type\ndata: $json\n\n" }
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 13))
    }

    private fun next(protocol: AiProtocol): JsonObject {
        val request = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        if (protocol == AiProtocol.ANTHROPIC) {
            assertEquals("/v1/messages", request.path)
            assertEquals(key, request.getHeader("x-api-key"))
            assertEquals("2023-06-01", request.getHeader("anthropic-version"))
        } else {
            assertEquals("/v1/responses", request.path)
            assertEquals("Bearer $key", request.getHeader("Authorization"))
        }
        val raw = request.body.readUtf8()
        assertFalse(key in raw)
        return JsonParser.parseString(raw).asJsonObject
    }

    private fun List<AgentEvent>.checkTurn() {
        assertEquals(AgentEvent.Finished, last())
        assertEquals("查目录", filterIsInstance<AgentEvent.ThinkingDelta>().joinToString("") { it.text })
        assertEquals("list_catalog", filterIsInstance<AgentEvent.ToolRunning>().single().name)
        assertEquals("完成", filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        assertEquals(listOf(1234, 1586), filterIsInstance<AgentEvent.ContextUsage>().filter { it.measured }.map { it.usedTokens })
    }

    @Test fun responsesAggregateDeltasAndCompletedOutputIntoOneCallAndReplayByCallId() = runBlocking<Unit> {
        val protocol = AiProtocol.OPENAI_RESPONSES
        val summary = obj("id" to "rs", "type" to "reasoning", "encrypted_content" to "opaque",
            "summary" to listOf(obj("type" to "summary_text", "text" to "查目录")))
        val call = obj("type" to "function_call", "call_id" to "call-A", "id" to "item-A",
            "name" to "list_catalog", "arguments" to "")
        events(
            "response.reasoning_summary_text.delta" to obj("output_index" to 0, "delta" to "查目录"),
            "response.output_item.done" to obj("output_index" to 0, "item" to summary),
            "response.output_item.added" to obj("output_index" to 1, "item" to call),
            "response.function_call_arguments.delta" to obj("item_id" to "item-A", "delta" to "{\"keyword\":"),
            "response.function_call_arguments.delta" to obj("output_index" to 1, "delta" to "\"饮品\"}"),
            "response.output_item.done" to obj("output_index" to 1, "item" to call),
            "response.completed" to obj("response" to obj("output" to listOf(summary, call),
                "usage" to obj("input_tokens" to 1234, "output_tokens" to 18))),
        )
        val text = obj("type" to "message", "content" to listOf(obj("type" to "output_text", "text" to "完成")))
        events(
            "response.output_text.delta" to obj("delta" to "完", "output_index" to 0),
            "response.output_text.delta" to obj("delta" to "成", "output_index" to 0),
            "response.output_item.done" to obj("output_index" to 0, "item" to text),
            "response.completed" to obj("response" to obj("output" to listOf(text),
                "usage" to obj("input_tokens" to 1586))),
        )
        loop(protocol).run("看看", listOf(ConversationPair("上次", "收到"))).toList().checkTurn()
        val first = next(protocol)
        assertEquals(6000, first["max_output_tokens"].asInt)
        assertEquals("auto", first["reasoning"].asJsonObject["summary"].asString)
        assertEquals(toolLabels.keys, first["tools"].asJsonArray.map { it.asJsonObject["name"].asString }.toSet())
        assertTrue(first["tools"].asJsonArray.all {
            it.asJsonObject["parameters"].isJsonObject && !it.asJsonObject["strict"].asBoolean
        })
        assertEquals(listOf("上次", "收到", "看看"), first["input"].asJsonArray.map { it.asJsonObject["content"].asString })
        val input = next(protocol)["input"].asJsonArray.map { it.asJsonObject }
        assertEquals("opaque", input[3]["encrypted_content"].asString)
        assertEquals("function_call", input[4]["type"].asString)
        assertEquals("call-A", input[4]["call_id"].asString)
        assertEquals("饮品", JsonParser.parseString(input[4]["arguments"].asString).asJsonObject["keyword"].asString)
        assertEquals("function_call_output", input[5]["type"].asString)
        assertEquals("call-A", input[5]["call_id"].asString)
        assertTrue("books" in input[5]["output"].asString)
        assertEquals(6, input.size)
    }

    @Test fun anthropicCombinesSignedThinkingAndToolInputBeforeReturningResult() = runBlocking<Unit> {
        val protocol = AiProtocol.ANTHROPIC
        fun start(index: Int, block: JsonObject) = "content_block_start" to obj("index" to index, "content_block" to block)
        fun delta(index: Int, data: JsonObject) = "content_block_delta" to obj("index" to index, "delta" to data)
        fun usage(count: Int) = "message_start" to obj("message" to obj("usage" to obj("input_tokens" to count)))
        events(
            usage(1234),
            start(0, obj("type" to "thinking", "thinking" to "")),
            delta(0, obj("type" to "thinking_delta", "thinking" to "查")),
            delta(0, obj("type" to "thinking_delta", "thinking" to "目录")),
            delta(0, obj("type" to "signature_delta", "signature" to "signed")),
            start(1, obj("type" to "tool_use", "id" to "tool-id", "name" to "list_catalog", "input" to obj())),
            delta(1, obj("type" to "input_json_delta", "partial_json" to "{\"keyword\":")),
            delta(1, obj("type" to "input_json_delta", "partial_json" to "\"饮品\"}")),
            "message_delta" to obj("usage" to obj("output_tokens" to 19), "delta" to obj("stop_reason" to "tool_use")),
            "message_stop" to obj(),
        )
        events(usage(1586), start(0, obj("type" to "text", "text" to "完")),
            delta(0, obj("type" to "text_delta", "text" to "成")), "message_stop" to obj())
        loop(protocol).run("看看").toList().checkTurn()
        val first = next(protocol)
        assertEquals(6000, first["max_tokens"].asInt)
        assertTrue(first["thinking"].asJsonObject["budget_tokens"].asInt in 1024 until 6000)
        assertFalse(first.has("temperature"))
        assertEquals(toolLabels.keys, first["tools"].asJsonArray.map { it.asJsonObject["name"].asString }.toSet())
        assertTrue(first["tools"].asJsonArray.all { it.asJsonObject["input_schema"].isJsonObject })
        val messages = next(protocol)["messages"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"].asString })
        val response = messages[1]["content"].asJsonArray
        assertEquals("signed", response[0].asJsonObject["signature"].asString)
        assertEquals("查目录", response[0].asJsonObject["thinking"].asString)
        assertEquals("tool_use", response[1].asJsonObject["type"].asString)
        assertEquals("饮品", response[1].asJsonObject["input"].asJsonObject["keyword"].asString)
        val result = messages[2]["content"].asJsonArray.single().asJsonObject
        assertEquals("tool_result", result["type"].asString)
        assertEquals("tool-id", result["tool_use_id"].asString)
        assertTrue("books" in result["content"].asString)
    }

    private fun answer(protocol: AiProtocol, text: String) {
        val reply = if (protocol == AiProtocol.ANTHROPIC) obj("type" to "message",
            "content" to listOf(obj("type" to "text", "text" to text))) else obj("output_text" to text)
        server.enqueue(MockResponse().setBody(reply.toString()))
    }

    @Test fun rejectedNativeToolFallsBackWithoutLosingResultsOrExistingPairs() = runBlocking<Unit> {
        for (protocol in protocols) {
            val call = if (protocol == AiProtocol.ANTHROPIC) obj("content" to listOf(
                obj("type" to "tool_use", "id" to "a", "name" to "list_catalog", "input" to obj())))
            else obj("output" to listOf(obj("type" to "function_call", "call_id" to "a",
                "name" to "list_catalog", "arguments" to "{}")))
            server.enqueue(MockResponse().setBody(call.toString()))
            server.enqueue(MockResponse().setResponseCode(422).setBody("tools unsupported"))
            answer(protocol, """{"action":"final","answer":"已核对"}""")
            val result = loop(protocol).run("查询", listOf(ConversationPair("上轮", "已答"))).toList()
            assertEquals(AgentEvent.Finished, result.last())
            assertEquals(1, result.filterIsInstance<AgentEvent.ToolRunning>().size)
            assertEquals("已核对", result.filterIsInstance<AgentEvent.TextDelta>().single().text)
            repeat(2) { assertTrue(next(protocol).has("tools")) }
            val fallback = next(protocol)
            assertFalse(fallback.has("tools"))
            val history = (fallback["input"] ?: fallback["messages"]).toString()
            assertTrue("上轮" in history && "books" in history && "Tool result" in history)
            assertFalse("function_call" in history || "tool_use" in history)
        }
    }

    @Test fun allProfileKeysAreFilteredFromQuestionsHistoryToolReplayAndSummaries() = runBlocking<Unit> {
        val inactive = "secondary+synthetic"
        CoreRuntime.setAiSecretProvider { listOf(key, inactive) }
        val old = ConversationPair("地址 https://demo.invalid/path 或 issue@example.invalid $inactive", key)
        for (protocol in protocols) {
            val agent = loop(protocol)
            val args = obj("keyword" to inactive)
            val call = if (protocol == AiProtocol.ANTHROPIC) obj("content" to listOf(
                obj("type" to "tool_use", "id" to "request", "name" to "list_catalog", "input" to args)))
            else obj("output" to listOf(obj("type" to "function_call", "call_id" to "request",
                "name" to "list_catalog", "arguments" to args.toString())))
            server.enqueue(MockResponse().setBody(call.toString()))
            answer(protocol, "完成")
            val result = agent.run("问 secondary%2Bsynthetic", listOf(old)).toList()
            assertEquals(AgentEvent.Finished, result.last())
            repeat(2) { index ->
                val request = next(protocol).toString()
                assertTrue("https://demo.invalid/path" in request && "issue@example.invalid" in request)
                assertFalse("secondary" in request)
                if (index == 1) assertTrue("invalid_arguments" in request)
            }
            answer(protocol, "摘要 $inactive")
            val compact = agent.compact(listOf(old, ConversationPair("保留", "回答"))).toList()
                .filterIsInstance<AgentEvent.ContextCompacted>().single()
            assertEquals(1, compact.compactedTurns)
            assertFalse(inactive in compact.summary)
            val payload = next(protocol)
            assertFalse(payload.has("tools") || payload.has("reasoning") || payload.has("thinking"))
            assertTrue("地址" in payload.toString() && "secondary" !in payload.toString())
        }
    }
}
