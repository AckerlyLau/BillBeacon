/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.AiAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.agent.AgentDelta
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.ai.tools.AssetTool
import org.ezbook.server.ai.tools.BillTool
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.analysis.BillService
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.refund.RefundMatchTool
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AiUsagePipelineTest : CoreTestBase() {
    private val server = MockWebServer()
    private val notices = mutableListOf<Pair<String, String>>()
    private val prices = AiBudgetConfig(1.0, 2.0, 0.1, period = AiBudgetPeriod.MONTHLY)
    private val key = "synthetic-meter-test"
    private val chat = """{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":100,
        "prompt_tokens_details":{"cached_tokens":60},"completion_tokens":15}}"""
    private val plain = """{"choices":[{"message":{"content":"ok"}}]}"""

    @Before fun start() {
        (server.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(true)
        server.start()
        CoreRuntime.setAiNoticeHandler { id, code -> notices.add(id to code) }
    }

    @After fun stop() {
        CoreRuntime.setAiProfileProvider(null)
        CoreRuntime.setAiNoticeHandler(null)
        server.shutdown()
    }

    private fun profile(protocol: AiProtocol = AiProtocol.OPENAI_CHAT) =
        AiModelProfile("meter-" + protocol.id, "测试", protocol, server.url("/v1").toString(), "demo", prices)

    private fun events(vararg frames: String) {
        val body = frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(body, 17))
    }

    private fun checkCharge(target: AiModelProfile) {
        val snapshot = AiUsageLedger.snapshot(target)
        assertEquals(1L, snapshot.requests)
        assertEquals(TokenUsage(40, 60, 15), snapshot.tokens)
        assertEquals(0.000076, snapshot.cost, 1e-12)
    }

    @Test fun oneShotUsageSeparatesCachedInputAndIncludesGeneratedThoughts() = runBlocking {
        val replies = mapOf(
            AiProtocol.OPENAI_CHAT to chat,
            AiProtocol.OPENAI_RESPONSES to """{"output_text":"ok","usage":{"input_tokens":100,
                "input_tokens_details":{"cached_tokens":60},"output_tokens":15,"output_tokens_details":{"reasoning_tokens":4}}}""",
            AiProtocol.GEMINI to """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}],
                "usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":60,"candidatesTokenCount":11,"thoughtsTokenCount":4}}""",
            AiProtocol.ANTHROPIC to """{"type":"message","content":[{"type":"text","text":"ok"}],
                "usage":{"input_tokens":32,"cache_creation_input_tokens":8,"cache_read_input_tokens":60,"output_tokens":15}}""",
        )
        for ((protocol, response) in replies) {
            val saved = profile(protocol)
            CoreRuntime.setAiProfileProvider { saved to key }
            server.enqueue(MockResponse().setBody(response))
            assertEquals("ok", AiManager.getInstance().request("test", "question").getOrThrow())
            checkCharge(saved)
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun streamingSnapshotsPreserveContextAndChargeOnlyTheSelectedAgentProfileOnce() = runBlocking {
        CoreRuntime.setAiProfileProvider { profile().copy(id = "background") to key }
        for (protocol in AiProtocol.entries) {
            val saved = profile(protocol)
            val resolved = AgentProfileResolver.resolve(selected = saved to key)
            assertSame(saved, resolved.target.profile)
            when (protocol) {
                AiProtocol.OPENAI_CHAT -> events(
                    """{"choices":[{"delta":{"content":"ok"}}],"usage":{"prompt_tokens":100,"prompt_cache_hit_tokens":60}}""",
                    """{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":15}}""",
                )
                AiProtocol.OPENAI_RESPONSES -> events(
                    """{"type":"response.output_text.delta","delta":"ok"}""",
                    """{"type":"response.completed","response":{"usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":60},"output_tokens":15}}}""",
                )
                AiProtocol.GEMINI -> events(
                    """{"usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":60,"thoughtsTokenCount":4}}""",
                    """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}],"usageMetadata":{"candidatesTokenCount":11}}""",
                )
                AiProtocol.ANTHROPIC -> events(
                    """{"type":"message_start","message":{"usage":{"input_tokens":32,"cache_creation_input_tokens":8,"cache_read_input_tokens":60,"output_tokens":1}}}""",
                    """{"type":"content_block_delta","delta":{"type":"text_delta","text":"ok"}}""",
                    """{"type":"message_delta","usage":{"output_tokens":15}}""",
                    """{"type":"message_stop"}""",
                )
            }
            val reply = ModelReply(false)
            val deltas = AgentLlmClient(resolved).stream(listOf(Turn("user", "test")), false, reply).toList()
            assertEquals(listOf(AgentDelta.Text("ok"), AgentDelta.Finished), deltas)
            assertEquals(100, reply.promptTokens)
            assertEquals(15, reply.completionTokens)
            checkCharge(saved)
        }
        assertEquals(0L, AiUsageLedger.snapshot(profile().copy(id = "background")).requests)
    }

    @Test fun truncatedOutputWithUsageIsChargedButCannotBeDeliveredAsComplete() = runBlocking {
        val saved = profile(AiProtocol.OPENAI_RESPONSES)
        val agent = AgentLlmClient(AgentProfileResolver.resolve(selected = saved to key))
        events(
            """{"type":"response.output_text.delta","delta":"partial"}""",
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"},"usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":60},"output_tokens":15}}}""",
        )
        val error = runCatching { agent.stream("test").toList() }.exceptionOrNull()
        assertEquals("output_truncated", (error as AiFailure).code)
        checkCharge(saved)

        val active = profile()
        CoreRuntime.setAiProfileProvider { active to key }
        val partial = """{"choices":[{"finish_reason":"length","delta":{"content":"partial"}}]}"""
        events(partial, """{"choices":[],"usage":{"prompt_tokens":100,"prompt_cache_hit_tokens":60,"completion_tokens":15}}""")
        val truncated = runCatching { AiAPI.requestStreamFlow("s", "u").toList() }.exceptionOrNull()
        assertEquals("output_truncated", (truncated as AiFailure).code)
        checkCharge(active)
        server.enqueue(MockResponse().setBody(partial))
        assertEquals("output_truncated", (AiAPI.request("s", "u").exceptionOrNull() as AiFailure).code)
        checkCharge(active)
        assertTrue(notices.isEmpty())
    }

    @Test fun temporaryDraftAndFailedRequestsDoNotAffectSavedUsage() = runBlocking {
        val saved = profile()
        CoreRuntime.setAiProfileProvider { saved to key }
        server.enqueue(MockResponse().setBody(chat))
        assertEquals("ok", AiAPI.request("s", "u", saved.protocol.id, key, saved.baseUrl, "draft").getOrThrow())
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(AiAPI.request("s", "u").isFailure)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(saved))
        assertTrue(notices.isEmpty())
        server.enqueue(MockResponse().setBody(plain))
        assertEquals("ok", AiAPI.request("s", "u").getOrThrow())
        assertEquals(AiUsageSnapshot(requests = 1), AiUsageLedger.snapshot(saved))
    }

    @Test fun previewOfAnotherProfileOnSameGatewayCannotInheritTheActiveKeyOrChargeIt() = runBlocking {
        val active = profile()
        val other = active.copy(id = "local-gateway")
        CoreRuntime.setAiProfileProvider { active to key }
        server.enqueue(MockResponse().setBody(chat))
        assertEquals("ok", AiAPI.request("s", "u", profile = other).getOrThrow())
        assertNull(server.takeRequest().getHeader("Authorization"))
        checkCharge(other)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(active))
    }

    @Test fun pausedBudgetKeepsLocalOcrRulesAndManualRefundCandidatesAvailable() = runBlocking {
        val saved = profile().copy(budget = prices.copy(limitAmount = 0.0001, pauseBackgroundOnLimit = true))
        CoreRuntime.setAiProfileProvider { saved to key }
        AiUsageLedger.record(saved, TokenUsage(100))
        db.settingDao().set(Setting.FEATURE_AI_AVAILABLE, "true")
        db.settingDao().set(Setting.AI_BILL_RECOGNITION, "true")
        val rule = LocalRuleSpec(name = "测试收据", type = "OCR", regex = """已付 (\d+)""", money = "$1")
        db.ruleDao().insert(RuleModel().apply {
            app = "test.pay"
            creator = "user"
            type = rule.type
            name = rule.name
            systemRuleName = "test_receipt"
            js = LocalRuleCompiler.compile(rule, systemRuleName)
        })
        BillService(db).use { service ->
            val input = AnalysisParams("test.pay", "OCR", true, "已付 12")
            assertEquals(12.0, service.analyze(input, app).data!!.billInfoModel.money, 0.0)
            val missed = service.analyze(input.copy(data = "未匹配"), app)
            assertNull(missed.data)
            assertTrue("预算" in missed.msg)
        }
        val now = System.currentTimeMillis()
        val rows = listOf(ExternalBillModel(source = "yimu_mcp", remoteId = "test", type = "expense",
            money = 12.0, time = now - 60_000))
        val refund = BillInfoModel(type = BillType.IncomeRefund, time = now, money = 5.0)
        val decision = RefundMatchTool().match(refund, rows, YiMuMcpConfig())
        assertNull(decision.matchedCandidate)
        assertEquals(rows, decision.candidates)
        assertEquals(0, server.requestCount)
        assertEquals(listOf(saved.id to "budget_warning", saved.id to "budget_limit"), notices)
    }

    @Test fun budgetPausesBackgroundOnlyAndAllowsPreviewManualStreamChatAndProbe() = runBlocking {
        val saved = profile().copy(budget = prices.copy(limitAmount = 0.000076, pauseBackgroundOnLimit = true))
        CoreRuntime.setAiProfileProvider { saved to key }
        server.enqueue(MockResponse().setBody(chat))
        assertEquals("ok", AiAPI.request("s", "u", saved.protocol.id, key, saved.baseUrl, saved.model,
            image = "QUJD", profile = saved).getOrThrow())
        checkCharge(saved)
        assertTrue(server.takeRequest().body.readUtf8().contains("image_url"))
        val failure = BillTool().execute("test", "app", DataType.NOTICE).exceptionOrNull()
        assertEquals("budget_exceeded", (failure as AiFailure).code)
        val categories = listOf(CategoryModel().apply { name = "分类" })
        val result = CategoryTool().classify("test", "app", DataType.NOTICE, categories, emptyList(), "")
        assertEquals("budget_exceeded", result.reason)
        assertNull(AssetTool().execute("a", "b", "app", BillType.Expend))
        assertEquals(1, server.requestCount)
        assertEquals(listOf(saved.id to "budget_warning", saved.id to "budget_limit"), notices)

        server.enqueue(MockResponse().setResponseCode(400).setBody("stream_options unsupported"))
        server.enqueue(MockResponse().setBody(plain))
        assertEquals(listOf("ok"), AiAPI.requestStreamFlow("s", "u").toList())
        assertTrue("include_usage" in server.takeRequest().body.readUtf8())
        assertFalse("stream_options" in server.takeRequest().body.readUtf8())
        val client = AgentLlmClient(AgentProfileResolver.resolve())
        server.enqueue(MockResponse().setBody(chat))
        assertEquals(AgentDelta.Finished, client.stream("test").toList().last())
        server.enqueue(MockResponse().setBody(plain))
        assertFalse(client.probe())
        val usage = AiUsageLedger.snapshot(saved)
        assertEquals(4L, usage.requests)
        assertEquals(TokenUsage(80, 120, 30), usage.tokens)
        assertEquals(listOf(saved.id to "budget_warning", saved.id to "budget_limit"), notices)
    }
}
