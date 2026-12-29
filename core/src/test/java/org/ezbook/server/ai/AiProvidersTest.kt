package org.ezbook.server.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 兼容旧档案的协议的请求构造、非流式/流式解析与错误映射（MockWebServer 模拟） */
class AiProvidersTest : CoreTestBase() {
    private val mock = MockWebServer()
    private val ai get() = AiManager.getInstance()

    private fun set(key: String, v: String) = runBlocking {
        db.settingDao().insert(SettingModel().apply { this.key = key; value = v })
    }

    @Before fun startMock() {
        mock.start()
        set(Setting.API_URI, mock.url("/").toString().trimEnd('/'))
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "sk-test" }
        set(Setting.API_MODEL, "m1")
    }

    @After fun stopMock() = mock.shutdown()

    private fun openAiOk(content: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${com.google.gson.Gson().toJson(content)}}}]}""")

    private fun sse(vararg chunks: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(chunks.joinToString("") { "data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n" } + "data: [DONE]\n\n")

    @Test fun openAiCompatibleProvidersRequestAndStripThink() = runBlocking {
        for (name in listOf("ChatGPT", "DeepSeek", "智谱清言", "通义千问", "Kimi", "MiMo", "兼容网关")) {
            db.settingDao().set(Setting.API_PROVIDER, name)
            mock.enqueue(openAiOk("<think>推理</think>\n结果:$name"))
            val r = ai.request("sys", "user")
            assertEquals("结果:$name", r.getOrThrow())
            val req = mock.takeRequest()
            assertTrue(req.path!!.endsWith("/chat/completions"))
            assertEquals("Bearer sk-test", req.getHeader("Authorization"))
            val body = req.body.readUtf8()
            assertTrue(body, body.contains("\"m1\"") && body.contains("sys") && body.contains("user"))
        }
        assertEquals(7, mock.requestCount)
    }

    @Test fun openAiStreamAndImageAndErrors() = runBlocking {
        db.settingDao().set(Setting.API_PROVIDER, AiProtocol.OPENAI_CHAT.id)
        mock.enqueue(sse("你", "好"))
        val chunks = mutableListOf<String>()
        ai.requestStream("s", "u") { chunks.add(it) }
        assertEquals("你好", chunks.joinToString(""))
        assertTrue(mock.takeRequest().body.readUtf8().contains("\"stream\":true"))

        mock.enqueue(openAiOk("ok"))
        assertEquals("ok", ai.request("s", "u", image = "data:image/png;base64,AAAA").getOrThrow())
        assertTrue(mock.takeRequest().body.readUtf8().contains("image_url"))

        mock.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad key"}}"""))
        val err = ai.request("s", "u").exceptionOrNull()!!.message!!
        assertTrue("HTTP 401" in err && "bad key" !in err)

        mock.enqueue(MockResponse().setBody("""{"choices":[]}"""))
        assertTrue(ai.request("s", "u").isFailure)
    }

    @Test fun openAiModelsList() = runBlocking {
        mock.enqueue(MockResponse().setBody("""{"data":[{"id":"gpt-a"},{"id":"gpt-b"}]}"""))
        assertEquals(listOf("gpt-a", "gpt-b"), ai.models())
        assertTrue(mock.takeRequest().path!!.endsWith("/v1/models"))
        mock.enqueue(MockResponse().setResponseCode(500))
        val error = runCatching { ai.models() }.exceptionOrNull()
        assertTrue(error is AiFailure && error.code == "http_500")
        assertEquals("GET", mock.takeRequest().method)
    }

    @Test fun gemini() = runBlocking {
        db.settingDao().set(Setting.API_PROVIDER, AiProtocol.GEMINI.id)
        mock.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"答案"}]}}]}"""))
        assertEquals("答案", ai.request("s", "u", image = "data:image/jpeg;base64,QUJD").getOrThrow())
        val req = mock.takeRequest()
        assertTrue(req.path!!, req.path!!.contains(":generateContent"))
        assertTrue(req.body.readUtf8().contains("QUJD"))

        mock.enqueue(MockResponse().setBody(
            "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"A\"}]}}]}\n\n" +
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"B\"}]}}]}\n\n"
        ))
        val out = StringBuilder()
        ai.requestStream("s", "u") { out.append(it) }
        assertEquals("AB", out.toString())
        assertTrue(mock.takeRequest().path!!.contains("alt=sse"))

        mock.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"quota"}}"""))
        assertTrue(ai.request("s", "u").isFailure)

        mock.enqueue(MockResponse().setBody("""{"models":[{"name":"models/g1"},{"name":"models/g2"}]}"""))
        assertEquals(listOf("models/g1", "models/g2"), ai.models())
        mock.enqueue(MockResponse().setResponseCode(403))
        assertEquals("http_403", (runCatching { ai.models() }.exceptionOrNull() as AiFailure).code)
    }

    @Test fun migratedProviderKeepsExplicitGatewayVersion() = runBlocking {
        db.settingDao().set(Setting.API_PROVIDER, "智谱清言")
        db.settingDao().set(Setting.API_URI, mock.url("/paas/v4").toString())
        mock.enqueue(MockResponse().setBody("""{"data":[{"id":"m1"}]}"""))
        assertEquals(listOf("m1"), ai.models())
        assertEquals("/paas/v4/models", mock.takeRequest().path)
        mock.enqueue(openAiOk("智谱"))
        assertEquals("智谱", ai.request("s", "u", image = "AAAA").getOrThrow())
        assertTrue(mock.takeRequest().path!!.endsWith("/paas/v4/chat/completions"))
        mock.enqueue(sse("a", "b"))
        val out = StringBuilder()
        ai.requestStream("s", "u") { out.append(it) }
        assertEquals("ab", out.toString())
        repeat(4) {
            mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                .setBody("""{"error":{"code":"1302","message":"限流"}}"""))
        }
        val e = ai.request("s", "u").exceptionOrNull()
        assertTrue(e is AiFailure && e.code == "http_429" && "1302" !in e.message.orEmpty())
        assertEquals(7, mock.requestCount)
    }

    @Test fun foreignCurrencyDoesNotAssumeParityWhenExchangeLookupIsDisabled() = runBlocking<Unit> {
        set(Setting.SETTING_CURRENCY_MANAGER, "false")
        set(Setting.SETTING_BASE_CURRENCY, "USD")
        for (code in listOf("EUR", "USD")) {
            val parsed = org.ezbook.server.ai.tools.parseAiBill("""{"currency":"$code","money":7}""", 123) { _, _ ->
                error("unexpected exchange lookup")
            }!!
            val currency = parsed.currencyModel()
            assertEquals(code, currency.code)
            assertEquals("USD", currency.baseCurrency)
            assertEquals(if (code == "USD") 1.0 else 0.0, currency.rate, 0.0)
        }
    }

    @Test fun safeFailuresSeparateParsingNetworkAndTimeout() = runBlocking<Unit> {
        mock.enqueue(MockResponse().setBody("sensitive-body"))
        val error = ai.request("s", "u").exceptionOrNull()
        assertTrue(error is AiFailure && error.code == "response")
        assertFalse("sensitive-body" in error!!.stackTraceToString())
        assertEquals("timeout", AiFailure.from(java.net.SocketTimeoutException("private")).code)
        assertEquals("network", AiFailure.from(java.net.ConnectException("private")).code)
        assertEquals("dns", AiFailure.from(java.net.UnknownHostException("private")).code)
    }

    @Test fun recognitionMustNeverForwardProviderBodiesOrKeysToLogcat() = runBlocking<Unit> {
        set(Setting.API_PROVIDER, "ChatGPT")
        val key = "mock-key-not-for-logs"
        val name = "private-vendor-qq"
        val input = "private-input-qq"
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { key }
        val tool = org.ezbook.server.ai.tools.BillTool()
        suspend fun analyze() = tool.execute(input, "test", org.ezbook.server.constant.DataType.NOTICE)
        mock.enqueue(openAiOk("""{"shopName":"$name","money":5,"type":"Expend"}"""))
        assertEquals(name, analyze().getOrThrow()?.shopName)
        mock.enqueue(MockResponse().setResponseCode(403)
            .setBody("""{"error":{"message":"Authorization: Bearer $key $name"}}"""))
        val failure = requireNotNull(analyze().exceptionOrNull())
        assertTrue(failure is AiFailure && failure.code == "http_403")
        val logs = org.robolectric.shadows.ShadowLog.getLogs().joinToString { it.msg + it.throwable } +
            db.logDao().loadPage(500, 0).joinToString { it.message } + failure.stackTraceToString()
        for (text in listOf(key, name, input, "Authorization: Bearer")) assertFalse(text in logs)
    }
}
