package net.ankio.auto.ai

import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** AI 正则规则生成：经进程内核心 → AI 提供商（桩），验证提示词拼装与代码块清理 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class RegexRuleToolTest : AppServerTestBase() {
    private fun ai(content: String) = license.enqueue(MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${com.google.gson.Gson().toJson(content)}}}]}"""))

    private fun configure() {
        with(net.ankio.auto.utils.PrefManager) {
            apiProvider = "ChatGPT"
            apiUri = license.url("/").toString().trimEnd('/')
            apiKey = "k"
            apiModel = "m"
        }
    }

    @Test fun generatesRuleAndStripsMarkdownFence() {
        configure()
        ai("```json\n{\"name\":\"美团\",\"regex\":\"金额：(\\\\d+)\",\"money\":\"$1\"}\n```")
        val r = drive { RegexRuleTool.generateRegexRule("金额：12元，482915 是您的支付验证码", existingRegex = "old.*") }!!
        assertEquals("美团", r.get("name").asString)
        assertEquals("$1", r.get("money").asString)
        val body = license.takeRequest().body.readUtf8()
        assertTrue("482915" !in body)
        assertTrue(body, body.contains("金额：12元") && body.contains("现有正则") && body.contains("old.*"))
    }

    @Test fun usesAssistantProfileAndFallsBackToSharedModelWhenRequested() {
        for (id in listOf("shared", "assistant")) {
            PrefManager.saveAiProfile(AiModelProfile(id, id, AiProtocol.OPENAI_CHAT,
                license.url("/$id/v1").toString(), "$id-model"), "")
        }
        for (id in listOf("assistant", "shared")) {
            PrefManager.selectAgentAiProfile(if (id == "assistant") id else "")
            ai("""{"name":"付款"}""")
            assertEquals("付款", drive { RegexRuleTool.generateRegexRule("付款12元") }?.get("name")?.asString)
            val request = license.takeRequest()
            assertTrue(request.path.orEmpty().startsWith("/$id/v1/"))
            assertTrue("$id-model" in request.body.readUtf8())
            assertEquals("shared", PrefManager.activeAiProfileId)
        }
    }

    @Test fun rejectedRequestPropagatesSafeReasonToRuleEditor() {
        configure()
        license.enqueue(MockResponse().setResponseCode(401).setBody("private-response"))
        val error = drive { runCatching { RegexRuleTool.generateRegexRule("data") }.exceptionOrNull() }
        assertTrue(error is org.ezbook.server.ai.AiFailure)
        assertTrue("401" in error!!.message.orEmpty())
        assertTrue("private-response" !in error.stackTraceToString())
    }

    @Test fun blankInputAndGarbageReturnNull() {
        configure()
        assertNull(drive { RegexRuleTool.generateRegexRule("  ") })
        assertEquals("no AI call for blank input", 0, license.requestCount)
        ai("not json at all")
        assertNull(drive { RegexRuleTool.generateRegexRule("data") })
    }
}
