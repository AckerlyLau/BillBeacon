package net.ankio.auto.ui.screen.intro.ai

import net.ankio.auto.utils.AiProfiles
import org.ezbook.server.ai.AiProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiCanTestTest {
    @Test
    fun tokenIsOptional() {
        assertTrue(canTestAi("ChatGPT", "qwen"))
        assertFalse(canTestAi("", "qwen"))
        assertFalse(canTestAi("ChatGPT", ""))
    }
}

class AiResolveFormValuesTest {
    @Test
    fun sameProviderKeepsSavedEndpoint() {
        val base = "http://127.0.0.1:8000/v1"
        assertEquals(base, AiProfiles.legacyBase("ChatGPT", base))
        assertEquals("https://open.bigmodel.cn/api/paas/v4",
            AiProfiles.legacyBase("智谱清言", "https://open.bigmodel.cn/api"))
    }

    @Test
    fun sameProviderFillsBlanksWithDefaults() {
        assertEquals("https://api.openai.com", AiProfiles.legacyBase("ChatGPT", ""))
        assertEquals("https://api.anthropic.com", AiProfiles.legacyBase("Claude", ""))
        assertEquals("https://generativelanguage.googleapis.com/v1beta", AiProfiles.legacyBase("Gemini", ""))
        assertEquals("https://api.moonshot.cn", AiProfiles.legacyBase("Kimi", ""))
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode", AiProfiles.legacyBase("通义千问", ""))
        assertEquals("https://api.xiaomimimo.com", AiProfiles.legacyBase("小米 MiMo", ""))
        assertEquals("", AiProfiles.legacyBase("Unknown", ""))
    }

    @Test
    fun changingProtocolKeepsExplicitGatewayAndKeyWithoutInjectingVendorDefaults() {
        val draft = AiSavedConfig("openai_chat", "k", "http://127.0.0.1:8080", "model")
        for (protocol in AiProtocol.entries) {
            val other = draft.copy(provider = protocol.id)
            assertEquals(protocol, other.profile().protocol)
            assertEquals(draft.apiUri, other.profile().baseUrl)
            assertEquals(draft.apiKey, other.apiKey)
        }
        assertFalse(AiSavedConfig().valid)
    }
}

class VisionReplyTest {
    @org.junit.Test fun redReplyPasses() {
        org.junit.Assert.assertTrue(visionReplyMatches("Red"))
        org.junit.Assert.assertTrue(visionReplyMatches("The image is red."))
        org.junit.Assert.assertTrue(visionReplyMatches("红色"))
    }

    @org.junit.Test fun refusalOrWrongColorFails() {
        org.junit.Assert.assertFalse(visionReplyMatches("I cannot see images that are sent to you"))
        org.junit.Assert.assertFalse(visionReplyMatches("Blue"))
        org.junit.Assert.assertFalse(visionReplyMatches("I'm unable to view the image, but red is a nice color"))
    }
}
