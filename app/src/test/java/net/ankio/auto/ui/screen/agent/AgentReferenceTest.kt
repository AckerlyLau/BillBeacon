/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.graphics.Bitmap
import android.os.Looper
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "zh-rCN-w320dp-h640dp")
class AgentReferenceTest : AppServerTestBase() {
    @get:Rule val ui = createComposeRule()
    private val secret = "synthetic-credential-vault"
    private val chat = AgentChatViewModel()

    @Before fun prepare() {
        PrefManager.saveAiProfile(AiModelProfile("assistant", "测试档案", AiProtocol.OPENAI_CHAT,
            license.url("/v1").toString(), "mock-chat"), secret)
        drive { chat.refresh("") }
    }

    private fun waitFor(condition: () -> Boolean) = ui.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun open() = ui.setContent { TestTheme { AgentChatScreen(chat, null) {} } }

    private fun expectReply() {
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"已核对"}}]}"""))
    }

    private fun lastContent(): String {
        val payload = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertFalse(secret in payload)
        return JsonParser.parseString(payload).asJsonObject["messages"].asJsonArray.last().asJsonObject["content"].asString
    }

    @Test fun editableTaskAndReadOnlyChipsAreIndependentAndOnlySelectedReferencesReachTheModel() {
        val ref = ContextRef.text(RefKind.RAW, "支付提醒", "appDataId=32\n咖啡 12.50 元\n$secret", "通知 · $secret")
        val other = ContextRef.text(RefKind.FILE, "周报.txt", "不应发送的周报")
        assertFalse(secret in ref.text || secret in ref.source)
        val initial = chat.active
        drive { assertTrue(chat.openContext("sample", "检查这条通知", listOf(ref, other))) }
        val task = chat.active
        assertNotEquals(initial.id, task.id)
        open()
        ui.onNodeWithTag("agent:ref:0").assertIsDisplayed().performClick()
        ui.onNodeWithTag("agent:ref:preview").assertIsDisplayed()
        ui.onNodeWithText("咖啡 12.50", substring = true).assertIsDisplayed()
        ui.onNodeWithText(secret, substring = true).assertDoesNotExist()
        ui.onNodeWithTag("agent:ref:close").performClick()
        ui.onNodeWithTag("agent:ref:remove:1").performScrollTo().performClick()
        ui.field("agent:input").performTextReplacement("只看金额")
        ui.waitForIdle()
        drive { assertTrue(chat.openContext("sample", "重复进入", listOf(other))) }
        assertEquals(task, chat.active)
        assertEquals(listOf(ref), chat.references)
        assertEquals(0, license.requestCount)
        expectReply()
        ui.onNodeWithTag("agent:send").performClick()
        waitFor { chat.canManageSessions && chat.turns.singleOrNull()?.pair != null }
        val message = lastContent()
        assertTrue("只看金额" in message && "appDataId=32" in message && "咖啡 12.50" in message)
        assertFalse("不应发送的周报" in message)
        assertEquals("只看金额", chat.turns.single().question)
        ui.onNodeWithTag("agent:ref:0").assertDoesNotExist()
        ui.onNodeWithText("咖啡 12.50", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("agent:sent-ref:0").performClick()
        ui.onNodeWithText("咖啡 12.50", substring = true).assertIsDisplayed()
        val cold = AgentChatViewModel()
        drive { cold.refresh("") }
        assertEquals(ref.text, cold.turns.single().references.single().text)
        assertTrue(cold.references.isEmpty())
        assertFalse(app.filesDir.resolve("agent_sessions").listFiles()!!.any { secret in it.readText() })
    }

    @Test fun referenceOnlyQuestionGetsDefaultTextAndRemovedPeriodNeverReachesTheModel() {
        val month = AnalysisRequest.month(income = 781.05, expense = 184.35)
        open()
        ui.runOnIdle { chat.openAnalysis(month) }
        waitFor { chat.ready && chat.references.isNotEmpty() }
        ui.onNodeWithTag("agent:ref:remove:0").performClick()
        ui.field("agent:input").performTextClearance()
        ui.onNodeWithTag("agent:send").assertIsNotEnabled()
        ui.runOnIdle { chat.addReferences(listOf(ContextRef.text(RefKind.SMS, "银行卡提醒", "本次消费 32.60 元，卡尾 9456。482915 是您的支付验证码。"))) }
        assertFalse("482915" in chat.references.single().text)
        expectReply()
        ui.onNodeWithTag("agent:send").assertIsEnabled().performClick()
        waitFor { chat.canManageSessions && chat.turns.singleOrNull()?.pair != null }
        val text = lastContent()
        assertTrue(app.getString(R.string.agent_ref_default_prompt) in text && "32.60" in text)
        assertTrue("9456" in text)
        assertFalse("781.05" in text || "184.35" in text || "482915" in text)
        assertFalse(app.filesDir.resolve("agent_sessions").listFiles()!!.any { "482915" in it.readText() })
    }

    @Test fun addSceneFromComposerPreservesInputAndWaitsForSend() {
        chat.input = "看看收支"
        open()
        ui.onNodeWithTag("agent:attach").performClick()
        ui.onNodeWithTag("agent:picker:scene:0").performScrollTo().performClick()
        ui.onNodeWithTag("agent:ref:0").assertIsDisplayed()
        val ref = chat.references.single()
        assertEquals(RefKind.SCENE, ref.kind)
        assertEquals("看看收支", chat.input)
        assertEquals(0, license.requestCount)
        expectReply()
        ui.onNodeWithTag("agent:send").performClick()
        waitFor { chat.canManageSessions && chat.turns.singleOrNull()?.pair != null }
        assertTrue(ref.text in lastContent())
    }

    @Test fun multiImageFailureKeepsOnlyImageMetadataOnDiskAndColdRetryNeverSendsWithoutImages() {
        val bytes = ByteArrayOutputStream().also {
            val image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            image.compress(Bitmap.CompressFormat.JPEG, 85, it)
            image.recycle()
        }.toByteArray()
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val first = ContextRef.image("收据", bytes)
        val second = ContextRef.image("小票", bytes)
        chat.addReferences(listOf(first, second))
        val text = ContextRef.text(RefKind.FILE, "明细", "仅比较餐饮")
        chat.addReferences(listOf(text))
        chat.input = "对比两张图"
        open()
        license.enqueue(MockResponse().setResponseCode(403))
        ui.onNodeWithTag("agent:send").performClick()
        waitFor { chat.canManageSessions && chat.turns.singleOrNull()?.error != null }
        val actual = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        val parts = JsonParser.parseString(actual).asJsonObject["messages"].asJsonArray.last().asJsonObject["content"].asJsonArray
        assertEquals(3, parts.size())
        assertTrue("仅比较餐饮" in parts[0].asJsonObject["text"].asString)
        for (i in 1..2) assertEquals("data:image/jpeg;base64,$encoded",
            parts[i].asJsonObject["image_url"].asJsonObject["url"].asString)
        license.enqueue(MockResponse().setResponseCode(403))
        ui.runOnIdle { chat.retry(chat.turns.single()) }
        waitFor { chat.canManageSessions && chat.turns.singleOrNull()?.error != null }
        val replay = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
        assertEquals(parts, JsonParser.parseString(replay).asJsonObject["messages"].asJsonArray.last().asJsonObject["content"])
        val saved = app.filesDir.resolve("agent_sessions").listFiles()!!.joinToString { it.readText() }
        assertFalse("base64" in saved || encoded in saved || secret in saved)
        val cold = AgentChatViewModel()
        drive { cold.refresh("") }
        val turn = cold.turns.single()
        assertEquals(listOf("收据", "小票", "明细"), turn.references.map { it.title })
        assertEquals(2, turn.references.count { it.missingImage })
        ui.runOnIdle { cold.retry(turn) }
        assertEquals("对比两张图", cold.input)
        assertEquals("仅比较餐饮", cold.references.single().text)
        assertFalse(cold.running)
        assertEquals(2, license.requestCount)
    }
}
