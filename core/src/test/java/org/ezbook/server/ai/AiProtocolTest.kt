/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.AiAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentProfile
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.agent.LimitsSource
import org.ezbook.server.agent.ModelLimitsResult
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AiProtocolTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "synthetic-protocol-key"
    private val uri get() = server.url("/proxy").toString()

    @Before fun start() = server.start()
    @After fun stop() {
        CoreRuntime.setAiProfileProvider(null)
        CoreRuntime.setAiSecretProvider(null)
        server.shutdown()
    }

    private fun next() = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))

    private fun RecordedRequest.assertAuth(protocol: AiProtocol) {
        val chat = protocol == AiProtocol.OPENAI_CHAT || protocol == AiProtocol.OPENAI_RESPONSES
        assertEquals(if (chat) "Bearer $key" else null, getHeader("Authorization"))
        assertEquals(if (protocol == AiProtocol.GEMINI) key else null, getHeader("x-goog-api-key"))
        assertEquals(if (protocol == AiProtocol.ANTHROPIC) key else null, getHeader("x-api-key"))
        assertEquals(if (protocol == AiProtocol.ANTHROPIC) "2023-06-01" else null, getHeader("anthropic-version"))
        assertFalse(path.orEmpty().contains(key))
    }

    @Test fun directoryAndLimitsUseConfiguredProtocolEvenWithAFullEndpoint() = runBlocking<Unit> {
        val routes = mapOf(
            AiProtocol.OPENAI_CHAT to ("/v4/chat/completions" to "/v4"),
            AiProtocol.OPENAI_RESPONSES to ("/v1/responses" to "/v1"),
            AiProtocol.GEMINI to ("/v1beta/models/old:streamGenerateContent" to "/v1beta"),
            AiProtocol.ANTHROPIC to ("/v1/messages" to "/v1"),
        )
        for ((protocol, paths) in routes) {
            val url = uri + paths.first + "?region=local"
            val gemini = protocol == AiProtocol.GEMINI
            val model = if (gemini) "models/test" else "test"
            val folder = "/proxy" + paths.second + "/models"
            val listing = if (gemini) """{"models":[{"name":"models/test"}]}""" else """{"data":[{"id":"test"}]}"""
            server.enqueue(MockResponse().setBody(listing))
            assertEquals(listOf(model), AiAPI.getModels(protocol.id, key, url))
            next().also {
                it.assertAuth(protocol)
                assertEquals("GET", it.method)
                assertEquals("$folder?region=local", it.path)
            }
            server.enqueue(MockResponse().setBody("""{"max_input_tokens":64000,"max_output_tokens":8192}"""))
            val client = AgentLlmClient(AgentProfile(protocol.id, url, key, model))
            assertEquals(ModelLimitsResult(64000, 8192, LimitsSource.API), client.fetchModelLimits())
            next().also {
                it.assertAuth(protocol)
                assertEquals("GET", it.method)
                assertEquals("$folder/test?region=local", it.path)
            }
        }
    }

    @Test fun responsesAndMessagesPreserveVisualPayloadWithoutInvokingAgentTools() = runBlocking<Unit> {
        val image = "data:image/png;base64,QUJD"
        server.enqueue(MockResponse().setBody("""{"output":[
            {"type":"reasoning","summary":[{"text":"hidden"}]},
            {"type":"message","content":[{"type":"output_text","text":"one"},{"type":"output_text","text":"two"}]}]}"""))
        val result = AiAPI.request("instructions", "question", "openai_responses", key, uri, "demo", image)
        assertEquals("onetwo", result.getOrThrow())
        next().also {
            it.assertAuth(AiProtocol.OPENAI_RESPONSES)
            assertEquals("/proxy/v1/responses", it.path)
            val body = JsonParser.parseString(it.body.readUtf8()).asJsonObject
            assertFalse(body.has("tools") || body.has("messages") || body["stream"].asBoolean || body["store"].asBoolean)
            assertEquals("instructions", body["instructions"].asString)
            val parts = body["input"].asJsonArray.single().asJsonObject["content"].asJsonArray
            assertEquals("input_text", parts[0].asJsonObject["type"].asString)
            assertEquals("question", parts[0].asJsonObject["text"].asString)
            assertEquals("input_image", parts[1].asJsonObject["type"].asString)
            assertEquals(image, parts[1].asJsonObject["image_url"].asString)
        }

        server.enqueue(MockResponse().setBody("""{"type":"message","content":[
            {"type":"thinking","thinking":"hidden"},{"type":"text","text":"answer"}]}"""))
        val answer = AiAPI.request("instructions", "question", "anthropic", key, "$uri/v1/", "demo", image)
        assertEquals("answer", answer.getOrThrow())
        next().also {
            it.assertAuth(AiProtocol.ANTHROPIC)
            assertEquals("/proxy/v1/messages", it.path)
            val body = JsonParser.parseString(it.body.readUtf8()).asJsonObject
            assertFalse(body.has("tools") || body.has("thinking") || body["stream"].asBoolean)
            assertEquals("instructions", body["system"].asString)
            assertEquals(4096, body["max_tokens"].asInt)
            val parts = body["messages"].asJsonArray.single().asJsonObject["content"].asJsonArray
            assertEquals("question", parts[0].asJsonObject["text"].asString)
            val source = parts[1].asJsonObject["source"].asJsonObject
            assertEquals("base64", source["type"].asString)
            assertEquals("image/png", source["media_type"].asString)
            assertEquals("QUJD", source["data"].asString)
        }
    }

    @Test fun imageOnlyRequestsDoNotDependOnAUserCaption() = runBlocking<Unit> {
        val replies = mapOf(
            AiProtocol.OPENAI_CHAT to """{"choices":[{"message":{"content":"ok"}}]}""",
            AiProtocol.OPENAI_RESPONSES to """{"output_text":"ok"}""",
            AiProtocol.GEMINI to """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}""",
            AiProtocol.ANTHROPIC to """{"content":[{"type":"text","text":"ok"}]}""",
        )
        for ((protocol, json) in replies) {
            server.enqueue(MockResponse().setBody(json))
            assertEquals("ok", AiAPI.request("read", "", protocol.id, key, uri, "demo", "QUJD").getOrThrow())
            val request = next()
            request.assertAuth(protocol)
            val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
            when (protocol) {
                AiProtocol.GEMINI -> {
                    assertEquals("/proxy/v1beta/models/demo:generateContent", request.path)
                    val parts = body["contents"].asJsonArray.single().asJsonObject["parts"].asJsonArray
                    val image = parts.single().asJsonObject["inline_data"].asJsonObject
                    assertEquals("image/jpeg", image["mime_type"].asString)
                    assertEquals("QUJD", image["data"].asString)
                }
                AiProtocol.ANTHROPIC -> {
                    val content = body["messages"].asJsonArray.single().asJsonObject["content"].asJsonArray
                    assertEquals("QUJD", content.single().asJsonObject["source"].asJsonObject["data"].asString)
                }
                else -> {
                    val turn = (body["messages"] ?: body["input"]).asJsonArray.last().asJsonObject
                    val image = turn["content"].asJsonArray.single().asJsonObject["image_url"]
                    val url = if (image.isJsonObject) image.asJsonObject["url"] else image
                    assertEquals("data:image/jpeg;base64,QUJD", url.asString)
                }
            }
        }
    }

    @Test fun activeProfileChangesAtomicallyAndDraftDoesNotInheritSavedCredentials() = runBlocking<Unit> {
        val old = AiModelProfile("1", "first", AiProtocol.OPENAI_RESPONSES, "$uri/responses", "first")
        val new = AiModelProfile("2", "second", AiProtocol.ANTHROPIC, "$uri/v1", "second")
        val other = "inactive-example-key"
        var active = old to key
        CoreRuntime.setAiProfileProvider { active }
        CoreRuntime.setAiSecretProvider { listOf(key, other) }
        val first = AgentProfileResolver.resolve()
        active = new to other
        val second = AgentProfileResolver.resolve()
        assertEquals("first", first.model)
        assertEquals(key, first.key)
        assertEquals("/proxy/responses", first.url().encodedPath)
        assertEquals("second", second.model)
        assertEquals(other, second.key)
        assertEquals("/proxy/v1/messages", second.url().encodedPath)
        server.enqueue(MockResponse().setBody("""{"content":[{"type":"text","text":"done"}]}"""))
        assertEquals("done", AiAPI.request("prompt", "q $key $other").getOrThrow())
        next().also {
            assertEquals(other, it.getHeader("x-api-key"))
            val body = it.body.readUtf8()
            assertTrue("second" in body && key !in body && other !in body)
        }
        server.enqueue(MockResponse().setBody("""{"output_text":"ok"}"""))
        assertEquals("ok", AiAPI.request("s", "q", old.protocol.id, "", old.baseUrl, old.model).getOrThrow())
        next().also {
            assertNull(it.getHeader("Authorization"))
            assertNull(it.getHeader("x-api-key"))
        }
        assertEquals(new to other, active)
    }

    @Test fun newStreamingFormatsHideThinkingAndRejectErrorsWithoutRawContent() = runBlocking<Unit> {
        fun events(vararg frames: String) = server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frames.joinToString("") { "data: $it\n\n" }))
        events(
            """{"type":"response.reasoning_summary_text.delta","delta":"hidden"}""",
            """{"type":"response.output_text.delta","delta":"A"}""",
            """{"type":"response.output_text.delta","delta":"B"}""",
            """{"type":"response.completed","response":{"output_text":"AB"}}""",
        )
        assertEquals(listOf("A", "B"), AiAPI.requestStreamFlow("s", "u", "openai_responses", key, uri, "demo").toList())
        events(
            """{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"hidden"}}""",
            """{"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals(listOf("ok"), AiAPI.requestStreamFlow("s", "u", "anthropic", key, uri, "demo").toList())
        for (protocol in AiProtocol.entries) {
            server.enqueue(MockResponse().setResponseCode(401).setBody("private-reply $key"))
            val failure = AiAPI.request("s", "u", protocol.id, key, uri, "demo").exceptionOrNull()
            assertEquals("http_401", (failure as AiFailure).code)
            assertFalse(failure.stackTraceToString().contains("private-reply"))
            assertFalse(failure.stackTraceToString().contains(key))
        }
        events("""{"type":"error","error":{"message":"private-reply"}}""")
        val error = runCatching { AiAPI.requestStreamFlow("s", "u", "anthropic", key, uri, "demo").toList() }.exceptionOrNull()
        assertEquals("response", (error as AiFailure).code)
        assertFalse(error.stackTraceToString().contains("private-reply"))
    }

    @Test fun gatewayDeploymentAndQueryCredentialsHaveDistinctHandling() = runBlocking<Unit> {
        val deployment = "$uri/openai/deployments/test?api-version=2025-01-01"
        server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
        assertEquals("ok", AiAPI.request("s", "u", "openai_chat", key, deployment, "demo").getOrThrow())
        assertEquals("/proxy/openai/deployments/test/chat/completions?api-version=2025-01-01", next().path)
        for (protocol in AiProtocol.entries) {
            val failure = AiAPI.request("s", "u", protocol.id, key, "$uri?key=$key", "demo").exceptionOrNull()
            assertEquals("configuration", (failure as AiFailure).code)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun reasoningOnlyUnclosedThinkAndWhitespaceDeltasProduceAccurateDiagnostics() = runBlocking<Unit> {
        fun events(vararg frames: String) = server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frames.joinToString("") { "data: $it\n\n" }))
        val client = AgentLlmClient(AgentProfile(AiProtocol.OPENAI_CHAT.id, uri, key, "demo", thinking = true))

        // 仅输出思考过程（含纯换行/空白增量）且未返回正文或工具调用 -> empty_reasoning，不吞空白。
        events(
            "null",
            """{"choices":[{"delta":{"reasoning_content":"步骤一"}}]}""",
            """{"choices":[{"delta":{"reasoning_content":"\n"}}]}""",
            """{"choices":[{"delta":{"reasoning_content":"  步骤二"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        val reasoning = StringBuilder()
        val reasoningOnly = runCatching {
            client.stream("排查", native = true).collect {
                if (it is org.ezbook.server.agent.AgentDelta.Thinking) reasoning.append(it.text)
            }
        }.exceptionOrNull()
        assertEquals("步骤一\n  步骤二", reasoning.toString())
        assertEquals("empty_reasoning", (reasoningOnly as AiFailure).code)

        // finish_reason=max_tokens -> output_truncated。
        events(
            """{"choices":[{"delta":{"content":"半截"},"finish_reason":"max_tokens"}]}""",
            "[DONE]",
        )
        val maxTokens = runCatching { client.stream("继续", native = true).toList() }.exceptionOrNull()
        assertEquals("output_truncated", (maxTokens as AiFailure).code)

        // 未闭合的 <think> 标签即使 finish_reason=stop 也按截断处理。
        events(
            """{"choices":[{"delta":{"content":"<think>一直在思考"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        val unclosed = runCatching { client.stream("再试", native = true).toList() }.exceptionOrNull()
        assertEquals("output_truncated", (unclosed as AiFailure).code)

        // 非对象 JSON 帧被安全跳过，不影响后续有效正文帧。
        events(
            "null",
            "123",
            """{"choices":[{"delta":{"content":"正常回复"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        assertEquals(listOf("正常回复"), AiAPI.requestStreamFlow("s", "u", "openai_chat", key, uri, "demo").toList())
    }
}
