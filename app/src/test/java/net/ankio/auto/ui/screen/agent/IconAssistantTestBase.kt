/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.google.gson.Gson
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.api.LocalAppNavigator
import net.ankio.auto.ui.nav.ComposeNavigator
import net.ankio.auto.ui.screen.home.HomeScreen
import net.ankio.auto.ui.screen.home.HomeTabs
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.robolectric.Shadows.shadowOf

/** 分类与账本使用同一个活动级助手，测试也走真实底栏、导航和回环模型。 */
abstract class IconAssistantTestBase : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    protected lateinit var nav: NavHostController
    private val navigator = ComposeNavigator { nav }
    internal val chat get() = ViewModelProvider(compose.activity)["ai_tab", AgentChatViewModel::class.java]

    @Before fun configure() {
        ToastUtils.init(app)
        PrefManager.helpDocumentationOpened = true
        PrefManager.saveAiProfile(AiModelProfile("demo", "Demo", AiProtocol.OPENAI_CHAT,
            license.url("/v1").toString(), "demo-model"), "")
    }

    protected fun await(test: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        test()
    }

    protected fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    protected fun tap(tag: String) {
        await { exists(tag) }
        compose.onNodeWithTag(tag).performClick()
    }

    protected fun sendIcons(tag: String, skill: AgentSkill) {
        val requests = license.requestCount
        val previous = chat.active.id
        tap(tag)
        await { exists("agent:icons:sheet") && exists("agent:ref:0") && chat.ready }
        assertNotEquals(previous, chat.active.id)
        assertTrue(chat.turns.isEmpty())
        assertEquals(RefKind.SCENE, chat.references.single().kind)
        compose.field("agent:input").assertTextContains(skill.shortPrompt(app))
        compose.onNodeWithTag("agent:ref:0").assertTextContains(app.getString(skill.title), substring = true)
        assertEquals(requests, license.requestCount)
        tap("agent:send")
    }

    internal fun restoreDraft(previous: SessionInfo, draft: String) {
        await { chat.canManageSessions }
        compose.runOnIdle { chat.selectSession(previous) }
        await { chat.active.id == previous.id }
        compose.field("agent:input").assertTextContains(draft)
    }

    protected fun <T : ViewModel> openPage(
        destination: Int, tag: String, model: Class<T>, tabDraft: String, args: Bundle? = null,
    ): T {
        compose.setContent {
            TestTheme {
                nav = rememberNavController()
                CompositionLocalProvider(LocalAppNavigator provides navigator) { HomeScreen(nav) }
            }
        }
        if (tabDraft.isNotEmpty()) {
            compose.onNode(hasText(app.getString(HomeTabs.AI.titleResId)) and hasAnyAncestor(hasTestTag("home:tabs")))
                .performClick()
            await { exists("agent:input") }
            compose.field("agent:input").performTextInput(tabDraft)
        }
        compose.runOnIdle { navigator.navigate(destination, args) }
        await { compose.onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        return compose.runOnIdle { ViewModelProvider(requireNotNull(nav.currentBackStackEntry))[model] }
    }

    protected fun tool(name: String, args: String) {
        val call = """{"id":"t","type":"function","function":{"name":"$name","arguments":${Gson().toJson(args)}}}"""
        license.enqueue(MockResponse().setBody("""{"choices":[{"message":{"tool_calls":[$call]}}]}"""))
    }

    protected fun awaitPlan() = await {
        compose.onAllNodes(hasTestTag("agent:apply") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }
}
