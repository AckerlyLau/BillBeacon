/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.utils

import android.app.NotificationManager
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.AiAPI
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.AgentSettings
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.agent.systemPrompt
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.AiUsageSnapshot
import org.ezbook.server.ai.TokenUsage
import org.ezbook.server.ai.tools.AssetIconTool
import org.ezbook.server.ai.tools.BookIconTool
import org.ezbook.server.ai.tools.CategoryIconTool
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.BookIconCatalog
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.constant.Setting
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AiProfilesTest : AppServerTestBase() {
    private fun liveProfileSettings() = drive {
        val keys = listOf(Setting.AI_PROFILES, Setting.AI_ACTIVE_PROFILE_ID, Setting.AI_AGENT_PROFILE_ID,
            Setting.API_PROVIDER, Setting.API_URI, Setting.API_MODEL)
        assertTrue(db.settingDao().load().none { it.key in keys || it.key in Setting.credentialKeys })
        (keys + Setting.credentialKeys).mapNotNull { key ->
            SettingUtils.getRawOrNull(key)?.let { key to it }
        }.toMap()
    }

    private val prefs get() = app.getSharedPreferences("it", 0)

    @Test fun iconRequestsUseTheEffectiveAssistantProfileAndMeterTheCorrectSlot() {
        val base = AiModelProfile("rec", "识账", AiProtocol.OPENAI_CHAT, license.url("/rec/v1").toString(), "rec-model")
        val chat = base.copy(id = "chat", model = "chat-model", baseUrl = license.url("/chat/v1").toString(),
            budget = AiBudgetConfig(1.0, period = AiBudgetPeriod.MONTHLY, limitAmount = 0.001, pauseBackgroundOnLimit = true))
        PrefManager.saveAiProfile(base, "recognition-fixture")
        PrefManager.saveAiProfile(chat, "assistant-fixture")
        PrefManager.selectAgentAiProfile(chat.id)
        AiUsageLedger.record(chat, TokenUsage(1000))
        assertTrue(AiUsageLedger.backgroundPaused(chat))
        fun pick() {
            license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"[\"milktea\"]"}}],
                "usage":{"prompt_tokens":55,"completion_tokens":2}}"""))
            val icons = drive { CategoryIconTool.suggest("茶铺", "饮料", BillType.Expend) }
            assertEquals("milktea", icons.single().key)
        }
        pick()
        val first = checkNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/chat/v1/chat/completions", first.path)
        assertEquals("Bearer assistant-fixture", first.getHeader("Authorization"))
        val payload = JsonParser.parseString(first.body.readUtf8()).asJsonObject
        val messages = payload["messages"].asJsonArray
        val catalog = messages[0].asJsonObject["content"].asString
        CategoryIconCatalog.entries.forEach { assertTrue("${it.key} | ${it.zhName} |" in catalog) }
        val user = messages[1].asJsonObject["content"].asString
        assertTrue("饮料" in user && "茶铺" in user && "支出" in user)
        assertEquals(TokenUsage(1055, 0, 2), AiUsageLedger.snapshot(chat).tokens)
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"[\"food\",\"daily\"]"}}],
            "usage":{"prompt_tokens":50,"completion_tokens":3}}"""))
        assertEquals(listOf("food", "daily"), drive { BookIconTool.suggest("吃喝拉撒").map { it.key } })
        val book = checkNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/chat/v1/chat/completions", book.path)
        val prompts = JsonParser.parseString(book.body.readUtf8()).asJsonObject["messages"].asJsonArray
        val choices = prompts[0].asJsonObject["content"].asString
        BookIconCatalog.entries.forEach { assertTrue("${it.key} | ${it.zhName} |" in choices) }
        assertEquals("""{"name":"吃喝拉撒"}""", prompts[1].asJsonObject["content"].asString)
        assertEquals(TokenUsage(1105, 0, 5), AiUsageLedger.snapshot(chat).tokens)
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"[\"credit_card\",\"bank_card\"]"}}],
            "usage":{"prompt_tokens":36,"completion_tokens":4}}"""))
        val picks = drive { AssetIconTool.suggest("日常卡 1234567890123456", AssetsType.CREDIT) }
        assertEquals(listOf("credit_card", "bank_card"), picks.map { it.key })
        val card = checkNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/chat/v1/chat/completions", card.path)
        val input = JsonParser.parseString(card.body.readUtf8()).asJsonObject["messages"].asJsonArray
        val assetCatalog = input[0].asJsonObject["content"].asString
        AssetIconCatalog.entries.forEach { assertTrue("${it.key} | ${it.zhName} |" in assetCatalog) }
        assertEquals("""{"name":"日常卡 ***","type":"信用账户"}""", input[1].asJsonObject["content"].asString)
        assertEquals(TokenUsage(1141, 0, 9), AiUsageLedger.snapshot(chat).tokens)
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
        assertEquals("ok", drive { AiManager.getInstance().request("分类", "茶铺").getOrThrow() })
        assertEquals("/rec/v1/chat/completions", license.takeRequest(2, TimeUnit.SECONDS)?.path)
        PrefManager.selectAgentAiProfile("")
        pick()
        val last = checkNotNull(license.takeRequest(2, TimeUnit.SECONDS))
        assertEquals("/rec/v1/chat/completions", last.path)
        assertEquals("Bearer recognition-fixture", last.getHeader("Authorization"))
        assertEquals(TokenUsage(55, 0, 2), AiUsageLedger.snapshot(base).tokens)
    }

    @Test fun inFlightReplyBelongsToItsOriginalProfileOnlyWhileItStillExists() {
        val first = AiModelProfile("metered", "识账", AiProtocol.OPENAI_CHAT, license.url("/v1").toString(), "demo",
            AiBudgetConfig(inputPricePerMillion = 10.0, period = AiBudgetPeriod.MONTHLY, limitAmount = 0.01))
        val second = first.copy(id = "other", name = "备用")
        PrefManager.saveAiProfile(first, "")
        PrefManager.saveAiProfile(second, "")
        app.registerBillNotifications()
        // 在服务端收到请求后、发送响应前分别切换和删除同一份档案。
        license.dispatcher = object : Dispatcher() {
            private val switching = AtomicBoolean(true)

            override fun dispatch(request: RecordedRequest): MockResponse {
                val tokens = if (switching.getAndSet(false)) {
                    PrefManager.activateAiProfile(second.id)
                    20
                } else {
                    PrefManager.deleteAiProfile(first.id)
                    1200
                }
                return MockResponse().setBody("""{"choices":[{"message":{"content":"ok"}}],
                    "usage":{"prompt_tokens":$tokens,"completion_tokens":5}}""")
            }
        }
        try {
            fun request() = drive { AiManager.getInstance().request("分类", "午餐").getOrThrow() }
            assertEquals("ok", request())
            assertEquals(second.id, PrefManager.activeAiProfileId)
            assertEquals(TokenUsage(20, 0, 5), AiUsageLedger.snapshot(first).tokens)
            PrefManager.activateAiProfile(first.id)
            assertEquals("ok", request())
            assertEquals(2, license.requestCount)
            assertEquals(listOf(second), PrefManager.aiProfiles)
            assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(first))
            assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(second))
            assertFalse(first.id in app.noBackupFilesDir.resolve("ai-usage.json").readText())
            val notifications = app.getSystemService(NotificationManager::class.java)
            assertTrue(notifications.activeNotifications.none { it.notification.channelId == "ai-alerts" })
        } finally {
            CoreRuntime.setAiNoticeHandler(null)
        }
    }

    @Test fun budgetDecodesOldAndPartiallyInvalidProfilesWithoutDroppingTheModel() {
        val old = AiModelProfile("old", "Older", AiProtocol.GEMINI, license.url("/v1beta").toString(), "model")
        val encoded = AiProfiles.encode(listOf(old))
        assertFalse("budget" in encoded)
        assertEquals(old, AiProfiles.decode(encoded).single())
        val rows = JsonParser.parseString(encoded).asJsonArray
        val row = rows[0].asJsonObject
        row.addProperty("budget", "bad-import")
        assertEquals(old, AiProfiles.decode(rows.toString()).single())
        row.add("budget", JsonParser.parseString("""
            {"inputPricePerMillion":-2,"outputPricePerMillion":2.5,"cachedInputPricePerMillion":"NaN",
             "limitAmount":"Infinity","currency":" usd ","period":"unknown","warningPercent":101}
        """.trimIndent()))
        val result = AiProfiles.decode(rows.toString()).single()
        assertEquals(old.copy(budget = AiBudgetConfig(outputPricePerMillion = 2.5, currency = "USD")), result)
        val invalid = AiBudgetConfig(
            inputPricePerMillion = Double.POSITIVE_INFINITY, cachedInputPricePerMillion = -0.1,
            outputPricePerMillion = Double.NaN, limitAmount = -1.0, warningPercent = -10,
        )
        assertEquals(AiBudgetConfig(), AiProfiles.decode(AiProfiles.encode(listOf(old.copy(budget = invalid)))).single().budget)
    }

    @Test fun priceAndBudgetMetadataRoundTripsWithStableKeysWhileUsageStaysLocal() {
        val periods = listOf("none", "weekly", "monthly", "quarterly", "yearly")
        val profiles = AiBudgetPeriod.entries.mapIndexed { index, period ->
            val budget = AiBudgetConfig(0.8, 2.0, 0.0, "CNY", period, 12.5, listOf(0, 50, 70, 80, 90)[index], true)
            AiModelProfile("p$index", "Demo", AiProtocol.OPENAI_CHAT, license.url("/v1").toString(), "model", budget)
        }
        val encoded = AiProfiles.encode(profiles)
        val rows = JsonParser.parseString(encoded).asJsonArray.map { it.asJsonObject["budget"].asJsonObject }
        assertEquals(periods, rows.map { it["period"].asString })
        assertEquals(setOf("inputPricePerMillion", "outputPricePerMillion", "cachedInputPricePerMillion",
            "currency", "period", "limitAmount", "warningPercent", "pauseBackgroundOnLimit"), rows.first().keySet())
        assertEquals(profiles, AiProfiles.decode(encoded))
        val saved = profiles.last()
        PrefManager.saveAiProfile(saved, "local-key-fixture")
        AiUsageLedger.record(saved, TokenUsage(42, 10, 8))
        assertEquals(1L, AiUsageLedger.snapshot(saved).requests)
        PrefManager.useForTest(prefs)
        assertEquals(saved, PrefManager.activeAiProfile()?.first)
        assertEquals("local-key-fixture", PrefManager.aiProfileKey(saved.id))
        val metadata = AiProfiles.encode(listOf(saved))
        assertEquals(metadata, PrefManager.settingsForBackup()[Setting.AI_PROFILES])
        assertEquals(metadata, drive { SettingUtils.getRawOrNull(Setting.AI_PROFILES) })
        assertEquals(null, drive { db.settingDao().query(Setting.AI_PROFILES) })
        PrefManager.deleteAiProfile(saved.id)
        assertEquals(0L, AiUsageLedger.snapshot(saved).requests)
        assertTrue(PrefManager.aiProfileKey(saved.id).isEmpty())
    }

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
        val rows = liveProfileSettings()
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
        val rows = liveProfileSettings()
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
