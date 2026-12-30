/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.page

import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.page.settings.AgentSettings
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.intro.IntroViewModel
import net.ankio.auto.ui.screen.intro.ai.AiBillingDraft
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiScreen
import net.ankio.auto.ui.screen.intro.ai.AiTestResult
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.TokenUsage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AiBillingTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private val monthly = AiBudgetConfig(
        inputPricePerMillion = 2.0, outputPricePerMillion = 4.0,
        period = AiBudgetPeriod.MONTHLY, limitAmount = 10.0,
    )

    private fun save(id: String, budget: AiBudgetConfig? = null): AiModelProfile {
        val profile = AiModelProfile(id, id, AiProtocol.OPENAI_CHAT, license.url("/$id/v1").toString(), "sample", budget)
        PrefManager.saveAiProfile(profile, "")
        return profile
    }

    private fun open() {
        val page = AiConfigPage()
        compose.setContent { page.Render(null) }
    }

    private fun tap(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()
    private fun enter(tag: String, value: String) {
        compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            .performScrollTo().performTextReplacement(value)
    }

    private fun choose(tag: String, option: String) {
        tap(tag)
        compose.onNodeWithText(option).performClick()
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp-night")
    fun narrowEditorValidatesAndPreservesPricesWhenRenamingAPinnedProfile() {
        val first = save("first", monthly)
        val second = save("second")
        PrefManager.selectAgentAiProfile(second.id)
        open()
        tap("ai_profile_edit:second")
        compose.onNodeWithTag("ai_billing_input").assertDoesNotExist()
        tap("ai_billing")
        compose.onNodeWithTag("ai_billing_currency").assertTextContains("CNY")
        compose.onNodeWithTag("ai_billing_warning").assertTextContains("80%")
        compose.onNodeWithTag("ai_billing_pause").assertIsOff()
        enter("ai_billing_input", "-1")
        compose.onNodeWithTag("ai_billing_input:error").assertExists()
        tap("ai_billing")
        compose.onNodeWithTag("ai_profile_save").assertIsNotEnabled()
        assertEquals(second, PrefManager.agentAiProfile()?.first)
        tap("ai_billing")
        enter("ai_billing_input", "0.15")
        enter("ai_billing_output", "1.25")
        enter("ai_billing_cached", "0")
        choose("ai_billing_currency", "USD")
        choose("ai_billing_period", app.getString(R.string.ai_billing_quarterly))
        enter("ai_billing_limit", "12")
        choose("ai_billing_warning", "90%")
        tap("ai_billing_pause")
        compose.onNodeWithTag("ai_billing_pause").assertIsOn()
        tap("ai_profile_save")
        val expected = AiBudgetConfig(0.15, 1.25, 0.0, "USD", AiBudgetPeriod.QUARTERLY, 12.0, 90, true)
        assertEquals(second.copy(budget = expected), PrefManager.agentAiProfile()?.first)
        await { compose.onAllNodesWithTag("ai_usage_progress:second").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("ai_usage:second").assertTextContains(app.getString(R.string.ai_usage_cost, "USD", "0 / 12"))
        tap("ai_profile_edit:second")
        compose.onNodeWithTag("ai_billing_input").assertDoesNotExist()
        enter(AiFormTags.NAME, "renamed")
        tap("ai_profile_save")
        assertEquals(expected, PrefManager.agentAiProfile()?.first?.budget)
        assertEquals(first, PrefManager.activeAiProfile()?.first)
        assertEquals(0, license.requestCount)
    }

    @Test
    fun anInactiveLimitShowsNoProgressAndAnUnpricedRequestStillCounts() {
        save("no-period", monthly.copy(period = AiBudgetPeriod.NONE))
        save("no-price", AiBudgetConfig(period = AiBudgetPeriod.WEEKLY, limitAmount = 8.0))
        save("no-limit", monthly.copy(limitAmount = 0.0))
        val free = save("free")
        AiUsageLedger.record(free, null)
        open()
        await { compose.onAllNodesWithTag("ai_usage:free").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("ai_usage:free")
            .assertTextContains(app.getString(R.string.ai_usage_requests, app.getString(R.string.ai_usage_total), 1))
        compose.onNodeWithTag("ai_usage_progress:no-price").assertRangeInfoEquals(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(0f, 0f..1f))
        for (id in listOf("no-period", "no-limit", "free")) {
            compose.onNodeWithTag("ai_usage_progress:$id").assertDoesNotExist()
        }
    }

    @Test
    fun onboardingSharesValidationAndSavesOnlyOnNext() {
        val intro = IntroViewModel()
        val vm = AiViewModel()
        var next = 0
        compose.setContent { TestTheme { AiScreen(intro, {}, { next++ }, vm) } }
        compose.onNodeWithTag(AiFormTags.TEXT).assertExists()
        compose.onNodeWithTag(AiFormTags.VISION).assertExists()
        compose.onNodeWithTag(AiFormTags.TOOLS).assertDoesNotExist()
        compose.onNodeWithTag(PrefsTags.item("agentProbe")).assertDoesNotExist()
        enter(AiFormTags.URI, license.url("/first/v1").toString())
        enter(AiFormTags.MODEL, "initial-model")
        tap("ai_billing")
        enter("ai_billing_limit", "Infinity")
        val button = compose.onNodeWithText(app.getString(R.string.action_next))
        button.assertIsNotEnabled()
        enter("ai_billing_limit", "5")
        choose("ai_billing_period", app.getString(R.string.ai_billing_weekly))
        enter("ai_billing_input", "2")
        assertTrue(PrefManager.aiProfiles.isEmpty())
        button.assertIsEnabled().performClick()
        assertEquals(1, next)
        assertEquals(AiBudgetConfig(inputPricePerMillion = 2.0, period = AiBudgetPeriod.WEEKLY, limitAmount = 5.0),
            PrefManager.aiProfiles.single().budget)
        assertEquals(0, license.requestCount)
    }

    @Test
    fun invalidNumbersCannotReplaceASavedBudgetAndBlankPricesStayOptional() {
        val profile = save("draft", monthly)
        val vm = AiViewModel()
        vm.edit(profile.id)
        val original = vm.draft.billing
        for (bad in listOf(original.copy(output = "NaN"), original.copy(limit = "Infinity"),
            original.copy(input = "-0.01"), original.copy(cached = "1e400"))) {
            vm.updateBilling(bad)
            assertFalse(vm.save())
            assertTrue(vm.editing)
            assertEquals(profile, PrefManager.activeAiProfile()?.first)
        }
        vm.updateBilling(AiBillingDraft(input = "  "))
        assertTrue(vm.save())
        assertNull(PrefManager.activeAiProfile()?.first?.budget)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun progressAndConfirmedResetUseOnlyTheSelectedProfileAndCurrentPeriod() {
        val first = save("first", monthly)
        val second = save("second", monthly)
        val yearly = second.copy(budget = monthly.copy(period = AiBudgetPeriod.YEARLY))
        PrefManager.selectAgentAiProfile(second.id)
        AiUsageLedger.record(first, null)
        AiUsageLedger.record(yearly, null)
        AiUsageLedger.record(second, TokenUsage(500_000, 1_000_000, 500_000))
        open()
        await { compose.onAllNodesWithTag("ai_usage:second").fetchSemanticsNodes().isNotEmpty() }
        val usage = compose.onNodeWithTag("ai_usage:second")
        usage.assertTextContains(app.getString(R.string.ai_usage_cost, "CNY", "5 / 10"))
        compose.onNodeWithTag("ai_usage_progress:second").assertRangeInfoEquals(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(0.5f, 0f..1f))
        tap("ai_usage:second")
        compose.onNodeWithText(app.getString(R.string.ai_usage_input, 500_000)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.ai_usage_cached, 1_000_000)).assertExists()
        compose.onNodeWithText(app.getString(R.string.ai_usage_output, 500_000)).assertExists()
        tap("ai_usage_reset:second")
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        assertEquals(5.0, AiUsageLedger.snapshot(second).cost, 0.0)
        tap("ai_usage_reset:second")
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        val cleared = app.getString(R.string.ai_usage_requests, app.getString(R.string.ai_usage_month), 0)
        await { compose.onAllNodesWithText(cleared).fetchSemanticsNodes().isNotEmpty() }
        usage.assertTextContains(cleared)
        compose.onNodeWithTag("ai_usage_reset:second").assertIsNotEnabled()
        assertEquals(TokenUsage(), AiUsageLedger.snapshot(second).tokens)
        assertEquals(1L, AiUsageLedger.snapshot(first).requests)
        assertEquals(1L, AiUsageLedger.snapshot(yearly).requests)
        assertEquals(first, PrefManager.activeAiProfile()?.first)
        assertEquals(second, PrefManager.agentAiProfile()?.first)
    }

    private fun reply() = license.enqueue(MockResponse().setBody("""
        {"choices":[{"message":{"content":"red"}}],
         "usage":{"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":30}}}
    """.trimIndent()))

    @Test
    fun manualTextVisionAndAssistantProbeRefreshTheirOwnCardsEvenAtTheLimit() {
        val first = save("recognition", monthly.copy(limitAmount = 0.0001, pauseBackgroundOnLimit = true))
        val second = save("assistant", monthly.copy(inputPricePerMillion = 10.0))
        PrefManager.selectAgentAiProfile(second.id)
        ToastUtils.init(app)
        open()
        for ((index, label) in listOf(R.string.pref_ai_test_text, R.string.pref_ai_test_vision).withIndex()) {
            tap("ai_profile:recognition")
            reply()
            compose.onNodeWithText(app.getString(label)).performScrollTo().performClick()
            await { compose.onAllNodesWithTag(AiFormTags.RESULT).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(index + 1L, AiUsageLedger.snapshot(first).requests)
            tap("ai_profile_cancel")
            val text = app.getString(R.string.ai_usage_requests, app.getString(R.string.ai_usage_month), index + 1)
            await { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("ai_usage:recognition").assertTextContains(text)
        }
        assertEquals(TokenUsage(140, 60, 40), AiUsageLedger.snapshot(first).tokens)
        assertEquals(0.00056, AiUsageLedger.snapshot(first).cost, 1e-9)
        assertEquals(0L, AiUsageLedger.snapshot(second).requests)
        reply()
        tap(PrefsTags.item("agentProbe"))
        await { AiUsageLedger.snapshot(second).requests == 1L }
        val amount = app.getString(R.string.ai_usage_cost, "CNY", "0.00108 / 10")
        await { compose.onAllNodesWithText(amount).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("ai_usage:assistant").assertTextContains(amount)
        assertEquals(3, license.requestCount)
    }

    @Test
    fun testsOfUnsavedModelsAndKeysDoNotChargeTheOriginalProfile() {
        val profile = save("actual", monthly)
        val vm = AiViewModel()
        vm.edit(profile.id)
        vm.updateBilling(vm.draft.billing.copy(input = "900"))
        assertEquals(profile, vm.draft.savedProfile())
        reply()
        drive { AgentSettings.client(vm.draft).probe() }
        assertEquals(0.00028, AiUsageLedger.snapshot(profile).cost, 1e-9)
        vm.updateModel("other")
        assertNull(vm.draft.savedProfile())
        reply()
        vm.testTextAi()
        await { vm.testResult is AiTestResult.Success }
        vm.updateModel(profile.model)
        vm.updateToken("synthetic-fixture")
        assertNull(vm.draft.savedProfile())
        reply()
        vm.testVisionAi()
        await { vm.testResult is AiTestResult.Success }
        reply()
        drive { AgentSettings.client(vm.draft).probe() }
        assertEquals(4, license.requestCount)
        assertEquals(1L, AiUsageLedger.snapshot(profile).requests)
        assertEquals(profile, PrefManager.activeAiProfile()?.first)
    }
}
