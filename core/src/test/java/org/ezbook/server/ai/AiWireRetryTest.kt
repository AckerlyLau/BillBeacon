/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.AiAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.shadows.ShadowLog

class AiWireRetryTest : CoreTestBase() {
    private val server = MockWebServer()
    private val notices = mutableListOf<Pair<String, String>>()
    private val saved by lazy { AiModelProfile("retry", "测试", AiProtocol.OPENAI_CHAT, server.url("/v1").toString(), "demo") }
    private val target by lazy { AiTarget(saved, "synthetic-retry-secret") }
    private val ai = AiManager.getInstance()

    @Before fun start() {
        (server.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(true)
        server.start()
        CoreRuntime.setAiProfileProvider { saved to target.key }
        CoreRuntime.setAiNoticeHandler { id, code -> notices.add(id to code) }
    }

    @After fun stop() {
        CoreRuntime.setAiProfileProvider(null)
        CoreRuntime.setAiNoticeHandler(null)
        server.shutdown()
    }

    private fun limited(header: String? = null) = server.enqueue(MockResponse().setResponseCode(429).apply {
        if (header != null) setHeader("Retry-After", header)
        setBody("""{"error":{"message":"rate limit per minute"}}""")
    })

    private fun ok() = server.enqueue(MockResponse().setBody(
        """{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":7,"completion_tokens":3}}"""))

    private fun exchange(reply: ModelReply = ModelReply(true), pause: suspend (Long) -> Unit) =
        AiWire.exchange(target, modelObject("model" to "demo"), reply, streaming = true,
            now = { 1_609_459_200_000L }, pause = pause)

    @Test fun retryAfterSecondsAndDateAreCappedAndOnlyTheSuccessfulRequestIsCounted() = runBlocking {
        limited("2")
        limited("Fri, 01 Jan 2021 00:00:07 GMT")
        limited("600")
        ok()
        val waits = mutableListOf<Long>()
        val result = exchange { waits.add(it) }.toList()
        assertEquals(listOf(2_000L, 7_000L, 15_000L), waits)
        assertEquals(listOf(ModelDelta.Text("ok"), ModelDelta.Finished), result)
        assertEquals(4, server.requestCount)
        assertEquals(AiUsageSnapshot(1L, TokenUsage(7, 0, 3)), AiUsageLedger.snapshot(saved))
    }

    @Test fun missingOrInvalidRetryAfterUsesThreeCancellableExponentialDelays() = runBlocking {
        limited()
        limited("later")
        limited()
        limited()
        val waits = mutableListOf<Long>()
        val error = runCatching { exchange { waits.add(it) }.toList() }.exceptionOrNull()
        assertEquals("http_429", (error as AiFailure).code)
        assertEquals(3, waits.size)
        waits.forEachIndexed { index, ms ->
            val base = 1_000L shl index
            assertTrue(ms in base..base + 250)
        }
        assertEquals(4, server.requestCount)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
    }

    @Test fun cancellingDuringBackoffNeverStartsAnotherRequest() = runBlocking {
        limited("9")
        val entered = CompletableDeferred<Long>()
        val job = launch {
            exchange { entered.complete(it); delay(it) }.toList()
        }
        withTimeout(3_000) {
            assertEquals(9_000L, entered.await())
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
        assertEquals(1, server.requestCount)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
        assertTrue(notices.isEmpty())
    }

    @Test fun partialStreamWithTextThoughtOrToolBeforeProviderErrorIsNeverReplayed() = runBlocking {
        val pieces = listOf(
            """{"content":"part"}""",
            """{"reasoning_content":"thought"}""",
            """{"tool_calls":[{"index":0,"function":{"name":"list_catalog","arguments":"{}"}}]}""",
        )
        for (piece in pieces) {
            val data = """data: {"choices":[{"delta":$piece}]}

data: {"error":{"code":429,"message":"too many requests"}}

"""
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(data))
            val reply = ModelReply(true)
            val error = runCatching { exchange(reply) { fail("partial replay") }.toList() }.exceptionOrNull()
            assertTrue(error is AiFailure)
            assertTrue(reply.hasOutput)
        }
        assertEquals(3, server.requestCount)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
    }

    @Test fun providerQuotaSuppressesRetriesAndDoesNotDiscloseTheErrorBody() = runBlocking {
        val reasons = listOf(
            402 to "payment required", 429 to "insufficient_quota", 429 to "You exceeded your current quota",
            429 to "credit balance is too low", 429 to "Balance is insufficient", 429 to "账户余额不足",
        )
        for ((status, reason) in reasons) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Retry-After", "0")
                .setBody("""{"error":{"message":"$reason private-gateway-marker"}}"""))
        }
        ok()
        for (index in reasons.indices) {
            val failure = ai.request("test", "question").exceptionOrNull() as AiFailure
            assertEquals("quota_exceeded", failure.code)
            assertFalse("private-gateway-marker" in failure.stackTraceToString())
            assertEquals(index + 1, server.requestCount)
        }
        assertEquals(List(reasons.size) { saved.id to "quota_exceeded" }, notices)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
        assertTrue(ShadowLog.getLogs().none { "private-gateway-marker" in it.msg })
    }

    @Test fun onlyFinalBackgroundErrorsNotifyAndSuccessfulRetryDoesNotNotify() = runBlocking {
        limited("0")
        ok()
        assertEquals("ok", ai.request("s", "u").getOrThrow())
        assertTrue(notices.isEmpty())
        repeat(4) { limited("0") }
        assertEquals("http_429", (ai.request("s", "u").exceptionOrNull() as AiFailure).code)
        assertEquals(listOf(saved.id to "http_429"), notices)
        for (status in listOf(400, 401, 403, 404, 503)) {
            server.enqueue(MockResponse().setResponseCode(status))
            assertTrue(ai.request("s", "u").isFailure)
            assertEquals(saved.id to "http_$status", notices.last())
        }
        server.enqueue(MockResponse().setResponseCode(400).setBody("context_length_exceeded"))
        assertTrue(ai.request("s", "u").isFailure)
        assertEquals(saved.id to "context_overflow", notices.last())
        assertEquals(7, notices.size)
        assertEquals(1L, AiUsageLedger.snapshot(saved).requests)
    }

    @Test fun manualSummaryChatAndProbeFailuresDoNotTriggerBackgroundNotices() = runBlocking {
        val client = AgentLlmClient(AgentProfileResolver.resolve())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(402))
        server.enqueue(MockResponse().setResponseCode(503))
        val summary = runCatching { AiAPI.requestStreamFlow("s", "u").toList() }.exceptionOrNull()
        val chat = runCatching { client.stream("test").toList() }.exceptionOrNull()
        val probe = runCatching { client.probe() }.exceptionOrNull()
        assertEquals("http_401", (summary as AiFailure).code)
        assertEquals("quota_exceeded", (chat as AiFailure).code)
        assertEquals("http_503", (probe as AiFailure).code)
        assertTrue(notices.isEmpty())
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
    }

    @Test fun backgroundConfigurationAndCrossOriginRedirectUseOnlyStableCodes() = runBlocking {
        CoreRuntime.setAiProfileProvider { saved.copy(model = "") to target.key }
        assertEquals("configuration", (ai.request("s", "u").exceptionOrNull() as AiFailure).code)
        assertEquals(0, server.requestCount)
        CoreRuntime.setAiProfileProvider { saved to target.key }
        MockWebServer().use { other ->
            other.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/v1")))
            assertEquals("redirect", (ai.request("s", "u").exceptionOrNull() as AiFailure).code)
            assertEquals(0, other.requestCount)
        }
        assertEquals(listOf(saved.id to "configuration", saved.id to "redirect"), notices)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
    }
}
