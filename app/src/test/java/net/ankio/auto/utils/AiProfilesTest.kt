/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.utils

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AiAPI
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.AgentSettings
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.agent.systemPrompt
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.constant.Setting
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AiProfilesTest : AppServerTestBase() {
    private val prefs get() = app.getSharedPreferences("it", 0)

    @Test fun freshInstallAndClearedSelectionStayEmptyAcrossStartups() {
        PrefManager.useForTest(prefs)
        assertTrue(PrefManager.aiProfiles.isEmpty())
        assertNull(PrefManager.activeAiProfile())
        val first = AiModelProfile("one", "Example", AiProtocol.OPENAI_CHAT, license.url("/v1").toString(), "chat")
        PrefManager.saveAiProfile(first, "demo-value")
        PrefManager.deleteAiProfile(first.id)
        assertTrue(PrefManager.apiKey.isEmpty())
        assertTrue(PrefManager.apiModel.isEmpty())
        assertTrue(PrefManager.apiUri.isEmpty())
        assertFalse(PrefManager.credentialsForBackup().containsKey(Setting.AI_PROFILE_KEYS))
        PrefManager.useForTest(prefs)
        assertTrue(PrefManager.aiProfiles.isEmpty())
        assertTrue(drive { AgentSettings.client().profile.model }.isEmpty())
    }

    @Test fun oldInstallMigratesOnlyOnceAndPreservesEverySecretWithoutPlaintextMirrors() {
        prefs.edit().putString(Setting.API_PROVIDER, "Gemini").putString(Setting.API_MODEL, "g1")
            .putString(Setting.API_KEY, "old-accounting")
            .putBoolean(Setting.AGENT_USE_CUSTOM_MODEL, true)
            .putString(Setting.AGENT_API_PROVIDER, "Claude")
            .putString(Setting.AGENT_API_MODEL, "a2").putString(Setting.AGENT_API_KEY, "old-assistant").commit()
        PrefManager.useForTest(prefs)
        val original = PrefManager.aiProfiles
        assertEquals(listOf(AiProtocol.GEMINI, AiProtocol.ANTHROPIC), original.map { it.protocol })
        assertEquals(autoApp.getString(R.string.ai_profile_previous_assistant), original.last().name)
        assertEquals("https://api.anthropic.com", original.last().baseUrl)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", PrefManager.apiUri)
        assertEquals("old-accounting", PrefManager.apiKey)
        assertEquals("old-assistant", PrefManager.aiProfileKey(original.last().id))
        assertFalse(PrefManager.agentUseCustomModel)
        assertTrue(Setting.credentialKeys.none(prefs::contains))
        PrefManager.useForTest(prefs)
        assertEquals(original, PrefManager.aiProfiles)
        assertEquals(original.last().id, PrefManager.agentAiProfileId)
        assertEquals("a2", drive { AgentSettings.client().profile.model })
        assertEquals("g1", PrefManager.apiModel)
        assertEquals("*** ***", LogPrivacy.sessionText("old-accounting old-assistant"))
        PrefManager.activateAiProfile(original.last().id)
        assertEquals("old-assistant", PrefManager.apiKey)
        assertEquals(AiProtocol.ANTHROPIC.id, PrefManager.apiProvider)
        assertEquals("", PrefManager.boundApiKey(AiProtocol.GEMINI.id, original.first().baseUrl))
        assertEquals("*** ***", LogPrivacy.clean("old-accounting old-assistant"))
        drive { PrefManager.syncAllToBackend() }
        val rows = drive { db.settingDao().load().associate { it.key to it.value } }
        assertEquals(original, AiProfiles.decode(rows.getValue(Setting.AI_PROFILES)))
        assertEquals("anthropic", JsonParser.parseString(rows.getValue(Setting.AI_PROFILES)).asJsonArray[1]
            .asJsonObject["protocol"].asString)
        assertEquals(original.last().id, rows[Setting.AI_ACTIVE_PROFILE_ID])
        assertEquals(original.last().id, rows[Setting.AI_AGENT_PROFILE_ID])
        assertEquals("a2", rows[Setting.API_MODEL])
        assertFalse(rows.keys.any { it in Setting.credentialKeys })
        assertFalse(rows.values.any { "old-assistant" in it || "old-accounting" in it })
        PrefManager.deleteAiProfile(original.last().id)
        PrefManager.useForTest(prefs)
        assertEquals(listOf(original.first()), PrefManager.aiProfiles)
        assertEquals("old-accounting", PrefManager.apiKey)
        assertTrue(PrefManager.aiProfileKey(original.last().id).isEmpty())
        assertEquals("", PrefManager.agentAiProfileId)
        assertEquals("g1", drive { AgentSettings.client().profile.model })
    }

    @Test fun assistantOnlyUpgradeNeedsExplicitActivation() {
        prefs.edit().putBoolean(Setting.AGENT_USE_CUSTOM_MODEL, true)
            .putString(Setting.AGENT_API_URI, license.url("/custom").toString())
            .putString(Setting.AGENT_API_MODEL, "old").putString(Setting.AGENT_API_KEY, "assistant-only").commit()
        repeat(2) {
            PrefManager.useForTest(prefs)
            assertNull(PrefManager.activeAiProfile())
            assertEquals("old", PrefManager.aiProfiles.single().model)
            assertEquals("old", drive { AgentSettings.client().profile.model })
        }
        PrefManager.activateAiProfile(PrefManager.aiProfiles.single().id)
        assertEquals("assistant-only", PrefManager.apiKey)
        assertEquals("old", drive { AgentSettings.client().profile.model })
    }

    @Test fun credentialsInUrlsAreRemovedOnUpgradeAndRejectedInNewMetadata() {
        val origin = license.url("/v1").toString()
        val unsafe = "$origin?key=legacy-query-value&lang=en"
        prefs.edit().putString(Setting.API_PROVIDER, "ChatGPT").putString(Setting.API_URI, unsafe)
            .putString(Setting.API_MODEL, "test").commit()
        PrefManager.useForTest(prefs)
        assertEquals("legacy-query-value", PrefManager.apiKey)
        assertEquals("$origin?lang=en", PrefManager.apiUri)
        val clean = PrefManager.aiProfiles.single()
        assertEquals(PrefManager.apiUri, clean.baseUrl)
        assertTrue(runCatching { PrefManager.saveAiProfile(clean.copy(baseUrl = unsafe), "new-value") }.isFailure)
        assertTrue(runCatching { PrefManager.saveAiProfile(clean.copy(model = "legacy-query-value"), "") }.isFailure)
        assertEquals(clean, PrefManager.aiProfiles.single())
        assertFalse(PrefManager.settingsForBackup().values.any { "legacy-query-value" in it.toString() })
        drive {
            PrefManager.syncAllToBackend()
            assertTrue(runCatching { db.settingDao().set(Setting.AI_PROFILE_KEYS, "{}") }.isFailure)
            assertTrue(runCatching { db.settingDao().set(Setting.API_URI, unsafe) }.isFailure)
            assertFalse(db.settingDao().load().any { "legacy-query-value" in it.value })
        }
    }

    @Test fun pinnedSlotSurvivesRecognitionSwitchAndDeletionAndCanFollowAgain() {
        fun row(id: String) = AiModelProfile(id, id, AiProtocol.OPENAI_CHAT, license.url("/$id").toString(), "m$id")
        val a = row("a")
        val b = row("b")
        val c = row("c")
        listOf(a, b, c).forEach { PrefManager.saveAiProfile(it, "fixture-key-${it.id}") }
        assertNull(PrefManager.agentAiProfile())
        assertEquals(a, PrefManager.effectiveAgentAiProfile()?.first)
        PrefManager.selectAgentAiProfile("a")
        PrefManager.activateAiProfile("b")
        PrefManager.selectAgentAiProfile("unknown")
        assertEquals("a", PrefManager.agentAiProfileId)
        assertEquals("fixture-key-b", PrefManager.apiKey)
        PrefManager.selectAgentAiProfile("c")
        PrefManager.deleteAiProfile("b")
        assertEquals(a, PrefManager.activeAiProfile()?.first)
        assertEquals(c, PrefManager.agentAiProfile()?.first)
        drive { PrefManager.syncAiSettings() }
        val rows = drive { db.settingDao().load().associate { it.key to it.value } }
        assertEquals("a", rows[Setting.AI_ACTIVE_PROFILE_ID])
        assertEquals("c", rows[Setting.AI_AGENT_PROFILE_ID])
        assertFalse(rows.values.any { "fixture-key-" in it })
        assertEquals("*** ***", LogPrivacy.clean("fixture-key-a fixture-key-c"))
        assertEquals("*** ***", LogPrivacy.sessionText("fixture-key-a fixture-key-c"))
        PrefManager.selectAgentAiProfile("")
        assertNull(PrefManager.agentAiProfile())
        assertFalse(drive { AgentSettings.client().profile.custom })
        assertEquals("ma", drive { AgentSettings.client().profile.model })
        PrefManager.selectAgentAiProfile("c")
        PrefManager.deleteAiProfile("c")
        assertEquals("", PrefManager.agentAiProfileId)
        assertEquals(a, PrefManager.effectiveAgentAiProfile()?.first)
        assertEquals("", PrefManager.aiProfileKey("c"))
    }

    @Test fun aPinnedAgentAndFollowingClientKeepTheirOwnTargetsAndMaskBothSecrets() {
        val base = AiModelProfile("receipt", "Receipt", AiProtocol.OPENAI_CHAT, license.url("/read/v1").toString(), "quick")
        val agent = AiModelProfile("agent", "Assistant", AiProtocol.GEMINI, license.url("/ask/v1beta").toString(), "deep")
        PrefManager.saveAiProfile(base, "fixture-read-key")
        PrefManager.saveAiProfile(agent, "fixture-ask-key")
        PrefManager.selectAgentAiProfile(agent.id)
        val pinned = drive { AgentSettings.client() }
        PrefManager.selectAgentAiProfile("")
        val following = drive { AgentSettings.client() }
        assertTrue(pinned.profile.custom)
        assertFalse(following.profile.custom)
        assertEquals(AiProtocol.GEMINI, pinned.profile.protocol)
        assertEquals(AiProtocol.OPENAI_CHAT, following.profile.protocol)
        val prompt = "mask fixture-read-key and fixture-ask-key"
        license.enqueue(MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}"""))
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
        drive {
            pinned.stream(prompt).toList()
            following.stream(prompt).toList()
        }
        val first = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        val second = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/ask/v1beta/models/deep:streamGenerateContent?alt=sse", first.path)
        assertEquals("fixture-ask-key", first.getHeader("x-goog-api-key"))
        assertNull(first.getHeader("Authorization"))
        assertEquals("/read/v1/chat/completions", second.path)
        assertEquals("Bearer fixture-read-key", second.getHeader("Authorization"))
        assertNull(second.getHeader("x-goog-api-key"))
        for (request in listOf(first, second)) {
            val body = request.body.readUtf8()
            assertTrue("mask *** and ***" in body)
            assertFalse("fixture-" in body)
        }
    }

    @Test fun chatInstructionsReachBothToolModesImmediatelyAndStayOutOfRecognition() {
        val active = AiModelProfile("book", "Receipt", AiProtocol.OPENAI_CHAT, license.url("/book").toString(), "small")
        val pinned = active.copy(id = "chat", name = "Chat", baseUrl = license.url("/chat").toString(), model = "large")
        PrefManager.saveAiProfile(active, "fixture-read-key")
        PrefManager.saveAiProfile(pinned, "fixture-chat-key")
        fun enqueue() = license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
        fun systemMessage(): String {
            val request = requireNotNull(license.takeRequest(2, TimeUnit.SECONDS))
            val messages = JsonParser.parseString(request.body.readUtf8()).asJsonObject["messages"].asJsonArray
            return messages.single { it.asJsonObject["role"].asString == "system" }.asJsonObject["content"].asString
        }

        assertEquals("", drive { AgentSettings.client().profile.extraInstructions })
        for (native in listOf(true, false)) {
            PrefManager.selectAgentAiProfile(if (native) "" else pinned.id)
            val extra = if (native) "  先给结论\n    金额保留两位  " else "按周比较支出"
            PrefManager.aiAgentExtraPrompt = extra
            val client = drive { AgentSettings.client() }
            assertEquals(if (native) active.id else pinned.id, client.profile.profileId)
            assertEquals(extra, client.profile.extraInstructions)
            enqueue()
            drive { client.stream("对比收支", native).toList() }
            assertEquals(systemPrompt(native, extra), systemMessage())
        }
        enqueue()
        drive { AiAPI.request("识账专用", "合成通知").getOrThrow() }
        assertEquals("识账专用", systemMessage())

        PrefManager.aiAgentExtraPrompt = " \t\n　"
        assertEquals("", drive { AgentSettings.client().profile.extraInstructions })
    }

    @Test fun agentAndRecognitionUseTheSameSnapshotIncludingEditsWithoutWaitingForRoom() {
        val chat = AiModelProfile("a", "First", AiProtocol.OPENAI_CHAT, license.url("/chat/v1").toString(), "chat")
        val second = chat.copy(id = "b", name = "Second", baseUrl = license.url("/second/v1").toString(), model = "mini")
        val current = second.copy(baseUrl = license.url("/latest/v1").toString(), model = "latest")
        PrefManager.saveAiProfile(chat, "fixture-first")
        PrefManager.saveAiProfile(second, "fixture-second")
        PrefManager.saveAiProfile(current, "fixture-current")
        assertEquals(chat, PrefManager.activeAiProfile()?.first)
        for ((row, secret) in listOf(current to "fixture-current", chat to "fixture-first")) {
            PrefManager.activateAiProfile(row.id)
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            drive {
                assertEquals("ok", AiAPI.request("system", "mask fixture-first fixture-current").getOrThrow())
                val client = AgentSettings.client()
                assertFalse(client.profile.custom)
                assertEquals(row.model, client.profile.model)
                assertEquals(row.protocol.id, client.profile.provider)
                client.probe()
            }
            repeat(2) {
                val sent = requireNotNull(license.takeRequest(3, TimeUnit.SECONDS))
                assertEquals(row.baseUrl + "/chat/completions", sent.requestUrl.toString())
                assertEquals("Bearer $secret", sent.getHeader("Authorization"))
                val body = sent.body.readUtf8()
                assertEquals(row.model, JsonParser.parseString(body).asJsonObject["model"].asString)
                assertFalse("fixture-" in body)
            }
        }
    }
}
