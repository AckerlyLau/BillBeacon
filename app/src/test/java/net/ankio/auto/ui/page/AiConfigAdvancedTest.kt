package net.ankio.auto.ui.page

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.google.gson.JsonParser
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ai.AgentSettings
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.ui.screen.intro.ai.AiTestResult
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AiConfigAdvancedTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    @Before fun configure() {
        ToastUtils.init(app)
        PrefManager.saveAiProfile(AiModelProfile("base", "Base", AiProtocol.OPENAI_CHAT,
            license.url("/base/v1").toString(), "base-model"), "base-fixture")
        PrefManager.saveAiProfile(AiModelProfile("second", "Secondary", AiProtocol.GEMINI,
            license.url("/independent/v1beta").toString(), "current-model"), "independent-fixture")
    }

    private fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

    private fun assertRoles(recognition: String, assistant: String) {
        for (profile in PrefManager.aiProfiles) {
            val id = profile.id
            compose.onNodeWithTag("ai_profile:$id")
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            for ((role, assigned) in listOf("recognition" to recognition, "assistant" to assistant)) {
                val badge = compose.onNodeWithTag("ai:badge:$role:$id", useUnmergedTree = true)
                if (id == assigned) badge.assertExists() else badge.assertDoesNotExist()
            }
        }
        assertEquals(recognition, PrefManager.activeAiProfileId)
        assertEquals(assistant, PrefManager.effectiveAgentAiProfile()?.first?.id)
    }

    private fun assertDraftOnly() {
        for (name in listOf("agentTemp", "agentThinking", "agentMode", "agentAdvanced", "agentFetchLimits",
            "agentProbe", "agentResult")) row(name).assertDoesNotExist()
        compose.onNodeWithTag("ai:probe-target").assertDoesNotExist()
        for (tag in listOf(AiFormTags.TEXT, AiFormTags.VISION, AiFormTags.TOOLS)) {
            compose.onNodeWithTag(tag).assertIsEnabled()
        }
    }

    private fun row(name: String) = compose.onNodeWithTag(PrefsTags.item(name))
    private fun click(name: String) = row(name).performScrollTo().performClick()
    private fun field(tag: String) = compose.onNode(
        hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true,
    )
    private fun edit(tag: String, value: String) = field(tag).performScrollTo().performTextReplacement(value)

    private fun open() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        row("agentContextLength").assertDoesNotExist()
        row("agentAdvanced").assertTextContains(app.getString(R.string.agent_advanced_summary, "128K", 8192, 85))
        click("agentAdvanced")
        row("agentFetchLimits").performScrollTo().assertIsDisplayed()
            .assertContentDescriptionEquals(app.getString(R.string.agent_limits_fetch))
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 101836))
        assertEquals(0, license.requestCount)
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun request() = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun helpExplainsTheTwoRolesWithoutChangingSelectionOrStartingATest() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        compose.onNodeWithTag("ai:usage-help")
            .assertContentDescriptionEquals(app.getString(R.string.ai_profile_usage)).performClick()
        compose.onNodeWithTag("ai:usage-sheet").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.ai_profile_automatic)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.ai_profile_manual)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("ai:usage-close").performClick()
        compose.onNodeWithTag("ai:usage-sheet").assertDoesNotExist()
        assertEquals("base", PrefManager.activeAiProfileId)
        assertEquals("", PrefManager.agentAiProfileId)
        assertEquals(0, license.requestCount)
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun profileCardsEditWithoutSwitchingAndDeletionRequiresConfirmation() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        row("agentCustom").assertDoesNotExist()
        assertRoles("base", "base")
        tap("ai_profile_new")
        assertDraftOnly()
        tap(AiFormTags.PROVIDER)
        for (protocol in listOf("OpenAI Responses", "Google Gemini", "Anthropic Claude")) {
            compose.onNodeWithText(protocol).assertExists()
        }
        compose.onNodeWithText("OpenAI Responses").performClick()
        edit(AiFormTags.NAME, "Third")
        edit(AiFormTags.URI, license.url("/third/v1").toString())
        edit(AiFormTags.MODEL, "model-three")
        edit(AiFormTags.TOKEN, "private-fixture-three")
        compose.onNodeWithText("private-fixture", substring = true, useUnmergedTree = true).assertDoesNotExist()
        assertEquals(2, PrefManager.aiProfiles.size)
        tap("ai_profile_save")
        compose.waitForIdle()
        val third = PrefManager.aiProfiles.single { it.name == "Third" }
        assertEquals(AiProtocol.OPENAI_RESPONSES, third.protocol)
        assertEquals("base", PrefManager.activeAiProfileId)
        assertRoles("base", "base")
        tap("ai_profile:" + third.id)
        assertDraftOnly()
        field(AiFormTags.MODEL).assertTextContains("model-three")
        assertEquals("base", PrefManager.activeAiProfileId)
        assertEquals("base-fixture", PrefManager.apiKey)
        tap("ai_profile_cancel")
        tap("ai:slot:recognition")
        compose.onNodeWithTag("ai:choice:base").assertIsSelected()
        compose.onNodeWithTag("ai:choice:" + third.id).performScrollTo().performClick()
        assertRoles(third.id, third.id)
        assertEquals("private-fixture-three", PrefManager.apiKey)
        assertEquals(AiProtocol.OPENAI_RESPONSES, drive { AgentSettings.client().profile.protocol })
        tap("ai_profile_edit:" + third.id)
        edit(AiFormTags.TOKEN, "discard-this")
        edit(AiFormTags.MODEL, "discarded")
        tap("ai_profile_cancel")
        assertEquals(third, PrefManager.activeAiProfile()?.first)
        assertEquals("private-fixture-three", PrefManager.apiKey)
        tap("ai_profile_edit:" + third.id)
        edit(AiFormTags.MODEL, "model-updated")
        tap("ai_profile_save")
        compose.waitForIdle()
        assertEquals("model-updated", PrefManager.apiModel)
        assertEquals("private-fixture-three", PrefManager.apiKey)
        tap("ai_profile_delete:" + third.id)
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        assertEquals(3, PrefManager.aiProfiles.size)
        tap("ai_profile_delete:" + third.id)
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        compose.onNodeWithTag("ai_profile:" + third.id).assertDoesNotExist()
        assertRoles("base", "base")
        assertEquals("base-fixture", PrefManager.apiKey)
        assertTrue(PrefManager.aiProfileKey(third.id).isEmpty())
        assertEquals(0, license.requestCount)
    }

    @Test fun deletingPinnedAssistantRestoresFollowingAndFirstSaveAssignsRecognition() {
        PrefManager.selectAgentAiProfile("second")
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        tap("ai_profile_delete:second")
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        assertRoles("base", "base")
        assertEquals("", PrefManager.agentAiProfileId)
        tap("ai_profile_delete:base")
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        row("agentProbe").assertIsNotEnabled()
        assertTrue(PrefManager.aiProfiles.isEmpty())
        tap("ai_profile_new")
        tap(AiFormTags.TOOLS)
        compose.onNodeWithText(app.getString(R.string.ai_test_no_config)).assertExists()
        edit(AiFormTags.URI, license.url("/first/v1").toString())
        edit(AiFormTags.MODEL, "first-model")
        compose.onNodeWithTag(AiFormTags.RESULT).assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        tap(AiFormTags.TOOLS)
        waitFor { compose.onAllNodesWithText(app.getString(R.string.agent_react_ok)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("/first/v1/chat/completions", request().path)
        assertTrue(PrefManager.aiProfiles.isEmpty())
        assertEquals("", PrefManager.activeAiProfileId)
        tap("ai_profile_save")
        compose.waitForIdle()
        val first = PrefManager.aiProfiles.single()
        assertEquals("first-model", first.name)
        assertRoles(first.id, first.id)
        assertEquals("", PrefManager.agentAiProfileId)
        assertEquals(1, license.requestCount)
    }

    @Test fun changedServerKeepsExistingKeyWithReminderAndSavesItUntouched() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        MockWebServer().use { other ->
            other.start()
            tap("ai_profile_edit:base")
            val endpoint = other.url("/model/v1").toString()
            edit(AiFormTags.URI, endpoint)
            compose.onNodeWithText(app.getString(R.string.ai_key_target_changed)).assertExists()
            other.enqueue(MockResponse().setBody("""{"data":[]}"""))
            tap(AiFormTags.FETCH)
            waitFor { compose.onAllNodesWithText(app.getString(R.string.ai_models_unavailable)).fetchSemanticsNodes().isNotEmpty() }
            for ((action, reply) in listOf(R.string.pref_ai_test_text to "hello", R.string.pref_ai_test_vision to "red")) {
                other.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"$reply"}}]}"""))
                compose.onNodeWithText(app.getString(action)).performScrollTo().performClick()
                val success = app.getString(R.string.ai_test_success_message) + "\n\n" + reply
                waitFor { compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty() }
            }
            other.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
            tap(AiFormTags.TOOLS)
            waitFor { compose.onAllNodesWithText(app.getString(R.string.agent_react_ok)).fetchSemanticsNodes().isNotEmpty() }
            repeat(4) {
                val request = requireNotNull(other.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("Bearer base-fixture", request.getHeader("Authorization"))
                assertFalse("base-fixture" in request.body.readUtf8())
            }
            assertEquals("base-fixture", PrefManager.apiKey)
            tap("ai_profile_save")
            compose.waitForIdle()
            assertEquals(endpoint, PrefManager.apiUri)
            assertEquals("base-fixture", PrefManager.apiKey)
            assertEquals("base-fixture", PrefManager.aiProfileKey("base"))
            assertEquals("independent-fixture", PrefManager.aiProfileKey("second"))
        }
    }

    @Test fun changedProtocolKeepsKeyUntilManuallyEditedAndCancellingKeepsSavedProfile() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        tap("ai_profile_edit:base")
        tap(AiFormTags.PROVIDER)
        compose.onNodeWithText("Anthropic Claude").performClick()
        compose.onNodeWithText(app.getString(R.string.ai_key_target_changed)).assertExists()
        license.enqueue(MockResponse().setBody("""{"data":[]}"""))
        tap(AiFormTags.FETCH)
        waitFor { compose.onAllNodesWithText(app.getString(R.string.ai_models_unavailable)).fetchSemanticsNodes().isNotEmpty() }
        val first = request()
        assertEquals("base-fixture", first.getHeader("x-api-key"))
        edit(AiFormTags.TOKEN, "explicit-draft-key")
        compose.onNodeWithText(app.getString(R.string.ai_key_target_changed)).assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"data":[]}"""))
        tap(AiFormTags.FETCH)
        waitFor { compose.onAllNodesWithText(app.getString(R.string.ai_models_unavailable)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("explicit-draft-key", request().getHeader("x-api-key"))
        tap("ai_profile_cancel")
        assertEquals("base-fixture", PrefManager.apiKey)
        assertEquals(AiProtocol.OPENAI_CHAT.id, PrefManager.apiProvider)
    }

    @Test fun blankBaseUrlUsesProtocolDefaultAndInvalidUrlsShowSpecificErrors() {
        val vm = AiViewModel()
        vm.beginNew()
        // 留空基础地址时，按协议自动解析官方默认地址，不再误报未填写 URL。
        assertEquals("https://api.openai.com/v1", vm.draft.effectiveApiUri)
        vm.updateProvider(AiProtocol.GEMINI.id)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", vm.draft.effectiveApiUri)
        vm.updateProvider(AiProtocol.ANTHROPIC.id)
        assertEquals("https://api.anthropic.com", vm.draft.effectiveApiUri)
        vm.updateProvider(AiProtocol.OPENAI_RESPONSES.id)
        assertEquals("https://api.openai.com/v1", vm.draft.effectiveApiUri)

        // 未填模型名时仅提示填写模型名。
        assertFalse(vm.save())
        assertEquals(R.string.ai_model_required, vm.fetchError?.message)
        vm.testTextAi()
        assertEquals(AiTestResult.NoConfig, vm.testResult)

        // 填错 URL 格式时明确报格式错误（而不是“未填写”）。
        vm.updateModel("gpt-5")
        vm.updateApiUri("api.openai.com/v1")
        vm.fetchModels()
        assertEquals(R.string.ai_endpoint_invalid_format, vm.fetchError?.message)
        vm.testTextAi()
        assertEquals(AiTestResult.Failed(AiNotice(R.string.ai_endpoint_invalid_format)), vm.testResult)
        assertFalse(vm.save())
        assertEquals(R.string.ai_endpoint_invalid_format, vm.fetchError?.message)

        // URL 中夹带密钥参数时明确报包含密钥，而不是“未填写”。
        vm.updateApiUri("https://api.openai.com/v1?key=sk-secret")
        vm.fetchModels()
        assertEquals(R.string.ai_endpoint_contains_secret, vm.fetchError?.message)
        vm.testTextAi()
        assertEquals(AiTestResult.Failed(AiNotice(R.string.ai_endpoint_contains_secret)), vm.testResult)
        assertFalse(vm.save())
        assertEquals(R.string.ai_endpoint_contains_secret, vm.fetchError?.message)

        // 清空基础地址并填写模型与密钥即可直接保存为官方默认地址。
        vm.updateApiUri("")
        vm.updateToken("official-key")
        assertTrue(vm.save())
        val saved = PrefManager.aiProfiles.last()
        assertEquals(AiProtocol.OPENAI_RESPONSES, saved.protocol)
        assertEquals("https://api.openai.com/v1", saved.baseUrl)
        assertEquals("official-key", PrefManager.aiProfileKey(saved.id))
    }

    @Test fun textAndVisionUseOnlyActiveCredentialsAndSendAnImageOnlyForVision() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        assertRecognitionRequests()
        assertEquals(2, license.requestCount)
    }

    private fun assertRecognitionRequests() {
        for (tag in listOf(AiFormTags.TEXT, AiFormTags.VISION, AiFormTags.TOOLS, AiFormTags.RESULT)) {
            compose.onNodeWithTag(tag).assertDoesNotExist()
        }
        PrefManager.featureAiAvailable = false
        tap("ai_profile:base")
        assertDraftOnly()
        for ((button, reply) in listOf(R.string.pref_ai_test_text to "hello", R.string.pref_ai_test_vision to "red")) {
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"$reply"}}]}"""))
            compose.onNodeWithText(app.getString(button)).performScrollTo().performClick()
            val success = app.getString(R.string.ai_test_success_message) + "\n\n" + reply
            waitFor { compose.onAllNodesWithText(success).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(AiFormTags.RESULT).performScrollTo().assertIsDisplayed()
            val req = request()
            assertEquals("/base/v1/chat/completions", req.path)
            assertEquals("Bearer base-fixture", req.getHeader("Authorization"))
            assertNull(req.getHeader("x-goog-api-key"))
            val body = req.body.readUtf8()
            assertEquals("base-model", JsonParser.parseString(body).asJsonObject["model"].asString)
            assertEquals(button == R.string.pref_ai_test_vision, "data:image/png;base64," in body)
            assertFalse("fixture" in body)
        }
        assertFalse(PrefManager.featureAiAvailable)
        tap("ai_profile_save")
        compose.waitForIdle()
        assertTrue(PrefManager.featureAiAvailable)
    }

    private fun fetch(feedback: String) {
        click("agentFetchLimits")
        waitFor { ShadowToast.getTextOfLatestToast() == feedback }
        row("agentFetchLimits").assertIsEnabled()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    @Test fun invalidDraftNeverPartlySavesAndBlankOutputUsesTheCoreReserve() {
        open()
        edit(PrefsTags.item("agentContextLength"), "4095")
        compose.onNodeWithText(app.getString(R.string.agent_context_invalid)).assertExists()
        edit(PrefsTags.item("agentContextLength"), "4096")
        compose.onNodeWithText(app.getString(R.string.agent_output_invalid)).assertExists()
        edit(PrefsTags.item("agentCompactThreshold"), "49")
        edit(PrefsTags.item("agentMaxOutputTokens"), "")
        compose.onNodeWithText(app.getString(R.string.agent_threshold_invalid)).assertExists()
        row("agentTrigger").assertDoesNotExist()
        row("agentProbe").assertIsNotEnabled()
        assertEquals(128000, PrefManager.agentContextLength)
        assertEquals(8192, PrefManager.agentMaxOutputTokens)
        assertEquals(85, PrefManager.agentCompactThreshold)

        edit(PrefsTags.item("agentCompactThreshold"), "50")
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 1536))
        row("agentProbe").assertIsEnabled()
        click("agentAdvanced")
        row("agentMaxOutputTokens").assertDoesNotExist()
        row("agentAdvanced").assertTextContains(app.getString(R.string.agent_advanced_summary, "4096", 0, 50))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click("agentProbe")
        waitFor { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_react_ok) }
        assertFalse(JsonParser.parseString(request().body.readUtf8()).asJsonObject.has("max_tokens"))
        val profile = drive {
            AgentSettings.client().profile
        }
        assertEquals("base-model", profile.model)
        assertEquals(4096, profile.contextLength)
        assertEquals(0, profile.maxOutputTokens)
        assertEquals(1024, profile.maxOutputReserve)
        assertEquals(50, profile.compactThreshold)
        assertEquals(1536, profile.compactTriggerTokens)
    }

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @Test fun slotsCanBePinnedTogetherOrFollowAndUseExactProductNames() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
        val recognition = compose.onNodeWithTag("ai:slot:recognition")
        val agent = compose.onNodeWithTag("ai:slot:assistant")
        recognition.assertTextContains("识别模型").assertTextContains("Base")
        agent.assertTextContains("AI 助手模型").assertTextContains("跟随识别模型")
        compose.onNodeWithText("默认模型", substring = true).assertDoesNotExist()
        agent.performClick()
        compose.onNodeWithTag("ai:follow").assertIsSelected().assertTextContains("Base")
        compose.onNodeWithTag("ai:choice:base").performClick()
        agent.assertTextContains("Base")
        assertRoles("base", "base")
        recognition.performClick()
        compose.onNodeWithTag("ai:follow").assertDoesNotExist()
        compose.onNodeWithTag("ai:choice:second").performClick()
        recognition.assertTextContains("Secondary")
        agent.assertTextContains("Base")
        assertRoles("second", "base")
        compose.onNodeWithTag("ai_profile:base").assertTextContains(app.getString(R.string.ai_profile_assistant))
        compose.onNodeWithTag("ai_profile:second").assertTextContains(app.getString(R.string.ai_profile_active))
        assertEquals("base", PrefManager.agentAiProfileId)
        assertEquals("second", PrefManager.activeAiProfileId)
        agent.performClick()
        compose.onNodeWithTag("ai:follow").assertTextContains("Secondary").performClick()
        assertEquals("", PrefManager.agentAiProfileId)
        assertRoles("second", "second")
        compose.onNodeWithTag("ai:probe-target").assertTextContains("Secondary", substring = true)
        assertEquals("second", PrefManager.effectiveAgentAiProfile()?.first?.id)
        assertEquals(0, license.requestCount)
    }

    @Config(qualifiers = "en-rUS")
    @Test fun assistantChecksUsePinnedGeminiWhileBothRecognitionTestsKeepChatCredentials() {
        open()
        compose.onNodeWithTag("ai:slot:recognition").assertTextContains("Recognition model")
        compose.onNodeWithText("Default model", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("ai:slot:assistant").performScrollTo()
            .assertTextContains("AI assistant model").assertTextContains("Follow recognition model").performClick()
        compose.onNodeWithTag("ai:choice:second").performClick()
        compose.onNodeWithTag("ai:probe-target").assertTextContains("Secondary", substring = true)
        license.enqueue(MockResponse().setBody("""{"inputTokenLimit":64000,"outputTokenLimit":2048}"""))
        fetch(app.getString(R.string.agent_limits_api, 64000))
        license.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"OK"}]},"finishReason":"STOP"}]}"""))
        click("agentProbe")
        waitFor { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_react_ok) }
        val limits = request()
        val probe = request()
        assertEquals("/independent/v1beta/models/current-model", limits.path)
        assertEquals("/independent/v1beta/models/current-model:streamGenerateContent?alt=sse", probe.path)
        for (req in listOf(limits, probe)) {
            assertEquals("independent-fixture", req.getHeader("x-goog-api-key"))
            assertNull(req.getHeader("Authorization"))
            assertFalse("fixture" in req.body.readUtf8())
        }
        assertRecognitionRequests()
        assertEquals(4, license.requestCount)
        assertTrue(drive { AgentSettings.client().profile.custom })
        assertEquals("base-model", PrefManager.apiModel)
    }

    @Test fun assistantMetadataFallsBackToListAndProbeHonorsManualOverride() {
        open()
        license.enqueue(MockResponse().setResponseCode(404))
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"base-model","context_length":32000,"max_output_tokens":12000}]}"""))
        fetch(app.getString(R.string.agent_limits_api, 32000))
        for (path in listOf("/base/v1/models/base-model", "/base/v1/models")) {
            val req = request()
            assertEquals("GET", req.method)
            assertEquals(path, req.path)
            assertEquals("Bearer base-fixture", req.getHeader("Authorization"))
            assertNull(req.getHeader("x-goog-api-key"))
        }
        assertEquals(32000, PrefManager.agentContextLength)
        assertEquals(8000, PrefManager.agentMaxOutputTokens)
        edit(PrefsTags.item("agentMaxOutputTokens"), "1000")
        row("agentTrigger").assertTextContains(app.getString(R.string.agent_trigger_tokens, 26350))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        click("agentProbe")
        waitFor { ShadowToast.getTextOfLatestToast() == app.getString(R.string.agent_react_ok) }
        val probe = request()
        assertEquals("/base/v1/chat/completions", probe.path)
        val payload = JsonParser.parseString(probe.body.readUtf8()).asJsonObject
        assertEquals("base-model", payload["model"].asString)
        assertEquals(1000, payload["max_tokens"].asInt)
        assertTrue(PrefManager.agentToolsCapabilityCache.contains("false"))
    }

    @Config(qualifiers = "en-rUS-w320dp-h640dp-night")
    @Test fun allChecksUseOneUnsavedDraftWithoutPublishingItsSettingsOrResults() {
        PrefManager.selectAgentAiProfile("second")
        val before = PrefManager.aiProfiles
        val cache = PrefManager.agentToolsCapabilityCache
        open()
        tap("ai_profile:base")
        assertDraftOnly()
        edit(AiFormTags.URI, license.url("/draft/v1").toString())
        edit(AiFormTags.TOKEN, "draft-fixture")
        edit(AiFormTags.MODEL, "draft-model")
        for ((tag, message) in listOf(AiFormTags.TEXT to "hello", AiFormTags.VISION to "red",
            AiFormTags.TOOLS to app.getString(R.string.agent_native_ok))) {
            val response = if (tag == AiFormTags.TOOLS) {
                """{"tool_calls":[{"id":"t","function":{"name":"list_catalog","arguments":"{}"}}]}"""
            } else """{"content":"$message"}"""
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":$response}]}"""))
            tap(tag)
            waitFor { compose.onAllNodesWithText(message, substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag(AiFormTags.RESULT).assertCountEquals(1)
            compose.onNodeWithTag(AiFormTags.RESULT).performScrollTo().assertIsDisplayed()
            val req = request()
            assertEquals("/draft/v1/chat/completions", req.path)
            assertEquals("Bearer draft-fixture", req.getHeader("Authorization"))
            assertNull(req.getHeader("x-goog-api-key"))
            val body = req.body.readUtf8()
            val json = JsonParser.parseString(body).asJsonObject
            assertEquals("draft-model", json["model"].asString)
            assertEquals(tag == AiFormTags.TOOLS, json.has("tools"))
            assertEquals(tag == AiFormTags.VISION, "data:image/png;base64," in body)
            assertFalse("fixture" in body)
        }
        assertEquals(cache, PrefManager.agentToolsCapabilityCache)
        assertEquals(128000, PrefManager.agentContextLength)
        assertEquals(8192, PrefManager.agentMaxOutputTokens)
        assertEquals(before, PrefManager.aiProfiles)
        assertEquals("base-model", PrefManager.apiModel)
        assertEquals(license.url("/base/v1").toString(), PrefManager.apiUri)
        assertEquals("base-fixture", PrefManager.apiKey)
        assertEquals("independent-fixture", PrefManager.aiProfileKey("second"))
        tap("ai_profile_cancel")
        assertRoles("base", "second")
        row("agentResult").assertExists()
        compose.onNodeWithText(app.getString(R.string.agent_probe_note)).assertExists()
        compose.onNodeWithTag(AiFormTags.RESULT).assertDoesNotExist()
        tap("ai_profile_edit:second")
        compose.onNodeWithTag(AiFormTags.RESULT).assertDoesNotExist()
        assertEquals(3, license.requestCount)
    }

    @Test fun cancelledDraftProbeCannotReplaceResultsInTheNextEditor() {
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/base/v1/chat/completions") {
                    release.await(10, TimeUnit.SECONDS)
                    returned.countDown()
                    return MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}""")
                }
                return MockResponse().setResponseCode(401)
            }
        }
        open()
        try {
            tap("ai_profile:base")
            tap(AiFormTags.TOOLS)
            waitFor { license.requestCount == 1 }
            compose.onNodeWithTag(AiFormTags.TEXT).assertIsNotEnabled()
            compose.onNodeWithTag("ai_profile_save").assertIsNotEnabled()
            tap("ai_profile_cancel")
            tap("ai_profile:second")
            compose.onNodeWithTag(AiFormTags.RESULT).assertDoesNotExist()
            tap(AiFormTags.TOOLS)
            waitFor { compose.onAllNodesWithText("HTTP 401", substring = true).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            release.countDown()
        }
        waitFor { returned.count == 0L }
        compose.onNodeWithText("HTTP 401 · " + app.getString(R.string.ai_failure_auth)).assertExists()
        compose.onNodeWithText(app.getString(R.string.agent_react_ok)).assertDoesNotExist()
        assertEquals(2, license.requestCount)
        assertEquals("base", PrefManager.activeAiProfileId)
        assertEquals("", PrefManager.agentAiProfileId)
    }

    @Test fun activeIndependentModelWinsEvenWhenSharedMetadataIsDelayed() {
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/base/v1/models/base-model") {
                    release.await(10, TimeUnit.SECONDS)
                    completed.countDown()
                    return MockResponse().setBody("""{"context_length":12345}""")
                }
                return MockResponse().setBody("""{"inputTokenLimit":64000,"outputTokenLimit":2048}""")
            }
        }
        open()
        try {
            click("agentFetchLimits")
            waitFor { license.requestCount == 1 }
            row("agentFetchLimits").assertIsNotEnabled()
            tap("ai:slot:recognition")
            compose.onNodeWithTag("ai:choice:second").performClick()
            fetch(app.getString(R.string.agent_limits_api, 64000))
        } finally {
            release.countDown()
        }
        waitFor { completed.count == 0L }
        val shared = request()
        assertEquals("/base/v1/models/base-model", shared.path)
        assertTrue(shared.getHeader("Authorization") == "Bearer base-fixture")
        val gemini = request()
        assertEquals("/independent/v1beta/models/current-model", gemini.path)
        assertTrue(gemini.getHeader("x-goog-api-key") == "independent-fixture")
        assertNull(gemini.getHeader("Authorization"))
        assertEquals(2, license.requestCount)
        val profile = drive { AgentSettings.client().profile }
        assertFalse(profile.custom)
        assertEquals("current-model", profile.model)
        assertEquals(64000, profile.contextLength)
        assertEquals(2048, profile.maxOutputTokens)
        assertEquals("current-model", PrefManager.apiModel)
        assertEquals("base-model", PrefManager.aiProfiles.first().model)
        assertEquals(app.getString(R.string.agent_limits_api, 64000), ShadowToast.getTextOfLatestToast())
    }

    @Test fun unavailableMetadataKeepsCurrentValuesAndIdentifiesSpecificationFallback() {
        open()
        edit(PrefsTags.item("agentContextLength"), "50000")
        edit(PrefsTags.item("agentMaxOutputTokens"), "0")
        repeat(4) { license.enqueue(MockResponse().setResponseCode(404)) }
        fetch(app.getString(R.string.agent_limits_none))
        assertEquals(50000, PrefManager.agentContextLength)
        assertEquals(0, PrefManager.agentMaxOutputTokens)
        compose.onNodeWithTag("ai_profile_edit:base").performScrollTo().performClick()
        edit(AiFormTags.MODEL, "gpt-4o")
        row("agentFetchLimits").assertDoesNotExist()
        tap("ai_profile_save")
        click("agentAdvanced")
        fetch(app.getString(R.string.agent_limits_spec, 128000))
        assertEquals(128000, PrefManager.agentContextLength)
        assertEquals(0, PrefManager.agentMaxOutputTokens)
        assertEquals(4, license.requestCount)
    }
}
