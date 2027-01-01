package net.ankio.auto.ui.page

import android.app.LocaleManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.license.ActivateAPI
import net.ankio.auto.storage.CacheManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.nav.AppNavigator
import net.ankio.auto.ui.nav.NavDest
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.settings.AIAssistantPreferencePage
import net.ankio.auto.ui.page.settings.AiConfigPage
import net.ankio.auto.ui.page.settings.DataManagementPreferencePage
import net.ankio.auto.ui.page.settings.saveBackupPath
import net.ankio.auto.ui.page.settings.RecordingPreferencePage
import net.ankio.auto.ui.page.settings.SystemPreferencePage
import net.ankio.auto.ui.page.settings.UiSettingsPage
import net.ankio.auto.ui.page.settings.YiMuMcpPage
import net.ankio.auto.ui.screen.bill.BillTags
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.intro.IntroViewModel
import net.ankio.auto.ui.screen.intro.ai.AiFormTags
import net.ankio.auto.ui.screen.intro.ai.AiScreen
import net.ankio.auto.ui.screen.intro.ai.AiTestResult
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.intro.sync.SyncScreenContent
import net.ankio.auto.ui.screen.intro.sync.SyncState
import net.ankio.auto.ui.screen.prefs.BackupStatusTags
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.screen.setting.SettingTags
import net.ankio.auto.ui.screen.setting.SettingViewModel
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class SettingsLifecycleTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private var destination = 0
    private var returned = false
    private val nav = object : AppNavigator {
        override fun navigate(dest: Int, args: Bundle?) { destination = dest }
        override fun back() { returned = true }
    }

    private fun item(key: String) = compose.onNodeWithTag(PrefsTags.item(key))

    @Test fun onlyPersistedDirectoryGrantsReplaceTheBackupFolder() {
        val old = "content://test/tree/old"
        val next = android.net.Uri.parse("content://test/tree/new")
        PrefManager.localBackupPath = old
        assertFalse(saveBackupPath(next) { _, _ -> throw SecurityException() })
        assertEquals(old, PrefManager.localBackupPath)
        assertTrue(saveBackupPath(next) { uri, flags ->
            assertEquals(next, uri)
            assertEquals(old, PrefManager.localBackupPath)
            assertEquals(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION, flags)
        })
        assertEquals(next.toString(), PrefManager.localBackupPath)
    }

    @Test fun assistantSettingsLinkToOneConfigAndChatEvenWhenAiIsOff() {
        PrefManager.featureAiAvailable = false
        val page = AIAssistantPreferencePage()
        compose.setContent { page.Render(nav) }
        item("agentConfig").assertDoesNotExist()
        item("aiConfig").performClick()
        assertEquals(R.id.aiConfigPage, destination)
        assertTrue((NavRegistry.destOf(destination) as NavDest.Page).create() is AiConfigPage)
        item("agentOpen").performClick()
        assertEquals(R.id.aiAssistantChatPage, destination)
    }

    @Test fun freshIntroCanSkipAiOrSaveTheFirstProfileWithoutSendingAnything() {
        val intro = IntroViewModel()
        val vm = AiViewModel()
        var next = 0
        compose.setContent {
            TestTheme { AiScreen(intro, onBack = {}, onNext = { next++ }, aiVm = vm) }
        }
        fun proceed() = compose.onNodeWithText(app.getString(R.string.action_next)).performClick()
        fun enter(tag: String, value: String) {
            compose.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                .performScrollTo().performTextReplacement(value)
        }
        proceed()
        assertEquals(1, next)
        assertTrue(PrefManager.aiProfiles.isEmpty())
        compose.onNodeWithTag(AiFormTags.PROVIDER).performScrollTo().performClick()
        compose.onNodeWithText("Anthropic Claude").performClick()
        enter(AiFormTags.MODEL, "first-model")
        enter(AiFormTags.URI, "not-a-valid-url")
        proceed()
        assertEquals(1, next)
        assertTrue(PrefManager.aiProfiles.isEmpty())
        assertEquals(R.string.ai_endpoint_invalid_format, vm.fetchError?.message)
        enter(AiFormTags.URI, license.url("/first").toString())
        enter(AiFormTags.TOKEN, "first-fixture")
        proceed()
        compose.waitForIdle()
        assertEquals(2, next)
        val first = PrefManager.aiProfiles.single()
        assertEquals(first.id, PrefManager.activeAiProfileId)
        assertEquals(AiProtocol.ANTHROPIC, first.protocol)
        assertEquals("first-model", PrefManager.apiModel)
        assertEquals("first-fixture", PrefManager.apiKey)
        assertEquals(0, license.requestCount)
    }

    @Test fun onboardingKeepsOnlyTheGeneralModelFormAndCanFetchModels() {
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "separate"
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/intro/v1").toString()
        PrefManager.apiModel = "current"
        PrefManager.migrateAiProfiles()
        val intro = IntroViewModel()
        val vm = AiViewModel()
        var next = false
        compose.setContent {
            TestTheme { AiScreen(intro, onBack = { returned = true }, onNext = { next = true }, aiVm = vm) }
        }
        item("agentCustom").assertDoesNotExist()
        item("agentFetch").assertDoesNotExist()
        license.enqueue(MockResponse().setBody("""{"data":[{"id":"from-list"}]}"""))
        compose.onNodeWithTag(AiFormTags.FETCH).performScrollTo().performClick()
        drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        compose.onNodeWithText("from-list").performClick()
        assertEquals("/intro/v1/models", license.takeRequest().path)
        assertEquals("from-list", vm.model)
        assertEquals("current", PrefManager.apiModel)
        assertEquals("separate", PrefManager.aiProfiles.last().model)
        compose.onNodeWithText(app.getString(R.string.action_back)).performClick()
        compose.onNodeWithText(app.getString(R.string.action_next)).performClick()
        assertTrue(returned && next)
        assertEquals("from-list", PrefManager.apiModel)
        assertEquals(2, PrefManager.aiProfiles.size)
        assertEquals("separate", PrefManager.aiProfiles.last().model)
    }

    @Test fun unifiedPageSavesOnlyTheBaseConfigurationThatPassedTesting() {
        PrefManager.agentUseCustomModel = true
        PrefManager.agentApiModel = "separate"
        PrefManager.apiProvider = "ChatGPT"
        PrefManager.apiUri = license.url("/").toString()
        PrefManager.apiModel = "previous"
        PrefManager.migrateAiProfiles()
        PrefManager.featureAiAvailable = false
        val page = AiConfigPage()
        compose.setContent { page.Render(nav) }
        val vm = compose.runOnIdle { ViewModelProvider(page.requireActivity())[AiViewModel::class.java] }
        fun awaitLoad() = drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        awaitLoad()
        assertEquals(license.url("/").toString(), vm.apiUri)
        val edit = "ai_profile_edit:${PrefManager.activeAiProfileId}"
        compose.onNodeWithTag(edit).performScrollTo().performClick()
        compose.runOnIdle { vm.updateModel("tested") }
        license.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"role":"assistant","content":"OK"}}]}"""))
        compose.onNodeWithText(app.getString(R.string.pref_ai_test_text)).performScrollTo().performClick()
        awaitLoad()
        assertTrue(vm.testResult is AiTestResult.Success)
        assertEquals("previous", PrefManager.apiModel)
        compose.onNodeWithTag("ai_profile_save").performScrollTo().performClick()
        compose.onNodeWithTag(edit).performScrollTo().performClick()
        compose.runOnIdle { vm.updateModel("untested") }
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        assertFalse(returned)
        compose.onNodeWithTag(BackTopBarTags.BACK).performClick()
        assertTrue(returned)
        assertTrue(PrefManager.featureAiAvailable)
        assertEquals("tested", PrefManager.apiModel)
        assertEquals("separate", PrefManager.aiProfiles.last().model)
    }

    @Test fun refundMatchingNeedsBothAiAndMcpAndKeepsTheStoredChoice() {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuRefundAiEnabled = true
        PrefManager.featureAiAvailable = false
        val page = YiMuMcpPage()
        compose.setContent { page.Render(nav) }
        item("refundAi").performScrollTo().assertIsNotEnabled().performClick()
        compose.onNodeWithText(app.getString(R.string.yimu_refund_ai_requires_ai)).assertExists()
        assertTrue(PrefManager.yimuRefundAiEnabled)
        compose.runOnIdle {
            PrefManager.featureAiAvailable = true
            page.onResume()
        }
        item("refundAi").assertIsEnabled().performClick()
        assertFalse(PrefManager.yimuRefundAiEnabled)
    }

    @Test fun recognitionUsesTheSameCapturePagesAsHome() {
        val page = RecognitionPage()
        compose.setContent { page.Render(nav) }
        compose.onNodeWithTag("recognition_Whitelist").performScrollTo().performClick()
        assertEquals(R.id.appWhiteListPage, destination)
        compose.onNodeWithTag("recognition_Filter").performScrollTo().performClick()
        assertEquals(R.id.dataFilterPage, destination)
    }

    @Test fun yimuGroupsAndAvailabilityFollowTheSwitchImmediately() {
        PrefManager.featureAiAvailable = true
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        PrefManager.yimuMcpEnabled = false
        PrefManager.yimuSyncWorkEnabled = false
        PrefManager.yimuMcpSilentWrite = false
        val page = YiMuMcpPage()
        compose.setContent { page.Render(nav) }
        val order = listOf("loopback", "probe", "silent", "fallback", "localBillCacheDays", "sentinel",
            "mode", "mergeLevel", "reviews")
        val positions = order.map { item(it).fetchSemanticsNode().positionInRoot.y }
        assertTrue(positions.zipWithNext().all { (first, second) -> first < second })
        val dependent = listOf("probe", "silent", "fallback", "localBillCacheDays", "sentinel", "pay",
            "open", "worker", "mode", "mergeLevel", "pull", "refundAi", "strategy", "done", "partial",
            "refundCategory", "refundTag", "sync")
        for (key in dependent) item(key).assertIsNotEnabled()
        for (key in listOf("enabled", "paste", "endpoint", "token", "loopback", "reviews")) {
            item(key).assertIsEnabled()
        }
        item("silent").performScrollTo().performClick()
        assertFalse(PrefManager.yimuMcpSilentWrite)
        item("enabled").performScrollTo().performClick()
        for (key in dependent) item(key).assertIsEnabled()
        item("hours").assertIsNotEnabled()
        item("worker").performScrollTo().performClick()
        item("hours").assertIsEnabled()
        item("silent").performScrollTo().performClick()
        assertTrue(PrefManager.yimuMcpSilentWrite)
        item("enabled").performScrollTo().performClick()
        item("hours").assertIsNotEnabled()
        item("probe").assertIsNotEnabled()
        item("reviews").performScrollTo().performClick()
        assertEquals(R.id.billBufferPage, destination)
    }

    @Config(qualifiers = "zh-rCN-w390dp-h850dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun mergeLevelPickerExplainsEachChoiceSeparatelyFromUnmatchedBills() = checkYiMuChoices()

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun narrowYiMuChoicesKeepShortLabelsAndCompleteMenuOptions() = checkYiMuChoices()

    private fun checkYiMuChoices() {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuMcpSilentWrite = false
        val page = YiMuMcpPage()
        compose.setContent { page.Render(nav) }
        compose.onNodeWithText(app.getString(R.string.yimu_mode_note)).assertExists()
        compose.onNodeWithText(app.getString(R.string.yimu_merge_standard_note)).assertExists()
        fun singleLine(key: String, value: String) {
            val lines = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(value) and hasAnyAncestor(hasTestTag(PrefsTags.item(key))), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(lines)) }
            val text = lines.single()
            assertEquals(value, 1, text.lineCount)
            assertEquals(value, value.length, text.getLineEnd(0))
            assertFalse(value, text.isLineEllipsized(0))
            assertTrue(value, text.getLineRight(0) - text.getLineLeft(0) <= text.size.width + 1f)
        }
        fun choose(label: Int, note: Int, level: String, short: String) {
            item("mergeLevel").performScrollTo().performTouchInput { click() }
            compose.onNodeWithText(app.getString(label)).performClick()
            compose.onNodeWithText(app.getString(note)).assertExists()
            singleLine("mergeLevel", short)
            assertEquals(level, PrefManager.yimuConfig().mergeLevel)
            assertEquals("suggest", PrefManager.yimuReviewMode)
        }
        choose(R.string.yimu_merge_off, R.string.yimu_merge_off_note, "off", "关闭")
        choose(R.string.yimu_merge_conservative, R.string.yimu_merge_conservative_note, "conservative", "保守")
        choose(R.string.yimu_merge_aggressive, R.string.yimu_merge_aggressive_note, "aggressive", "激进")
        choose(R.string.yimu_merge_standard, R.string.yimu_merge_standard_note, "standard", "标准")
        singleLine("mode", "仅建议")
        item("mode").performScrollTo().performTouchInput { click() }
        compose.onNodeWithText(app.getString(R.string.yimu_auto)).performClick()
        singleLine("mode", "自动修改")
        compose.onNodeWithText(app.getString(R.string.pref_review_auto_note)).assertExists()
        assertEquals("auto_apply", PrefManager.yimuConfig().reviewMode)
        assertEquals("standard", PrefManager.yimuAutoMergeLevel)
        assertFalse(PrefManager.yimuMcpSilentWrite)
        singleLine("strategy", "标记并记退款")
        item("strategy").performScrollTo().performTouchInput { click() }
        compose.onNodeWithText(app.getString(R.string.yimu_strategy_a)).performClick()
        singleLine("strategy", "冲减原单")
        assertEquals("strategy_a", PrefManager.yimuRefundStrategy)
        compose.onNodeWithText(app.getString(R.string.yimu_strategy_a)).assertExists()
    }

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @Test fun recordingTargetShowsLocalAndAdapterNamesAndFallsBackToUnknownPackage() {
        fun expectLabel(label: String) {
            compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(PrefsTags.item("bookApp"))),
                useUnmergedTree = true).assertExists()
        }
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = "demo.test.ledger"
            applicationInfo = ApplicationInfo().apply {
                packageName = "demo.test.ledger"
                nonLocalizedLabel = "示例账本"
            }
        })
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        val page = RecordingPreferencePage()
        compose.setContent { page.Render(nav) }
        expectLabel("仅烽火识账")
        compose.runOnIdle { PrefManager.bookApp = "com.wangc.bill"; page.onResume() }
        expectLabel("一木记账")
        compose.runOnIdle { PrefManager.bookApp = "demo.test.ledger"; page.onResume() }
        expectLabel("示例账本")
        compose.runOnIdle { PrefManager.bookApp = "unknown.test.book"; page.onResume() }
        expectLabel("unknown.test.book")
    }

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @Test fun dataManagementReflectsWebdavToggleWithoutDuplicateActions() {
        PrefManager.useWebdav = false
        val page = DataManagementPreferencePage()
        compose.setContent { page.Render(nav) }
        val dav = compose.onNodeWithTag(BackupStatusTags.NOW)
        dav.assertDoesNotExist()
        item("setting_use_webdav").performScrollTo().performClick()
        dav.performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(app.getString(R.string.pref_backup_local)).assertCountEquals(1)
        compose.onAllNodesWithText(app.getString(R.string.pref_backup_webdav)).assertCountEquals(1)
        item("setting_use_webdav").performScrollTo().performClick()
        dav.assertDoesNotExist()
        compose.onNodeWithTag(BackupStatusTags.LOCAL).performScrollTo().assertIsDisplayed()
    }

    @Test fun localSetupSkipsSyncWhileSupportedLedgersKeepTheirSyncAction() {
        val supported = mutableStateOf(false)
        val actions = mutableListOf<String>()
        compose.setContent {
            TestTheme {
                SyncScreenContent(supported.value, SyncState.NOT_SYNCED, onBack = {},
                    onNext = { actions += "next" }, onTriggerSync = { actions += "sync" })
            }
        }
        compose.onNodeWithText(app.getString(R.string.pref_sync_local_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.sync_subtitle)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.action_sync)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.action_next)).performClick()
        assertEquals(listOf("next"), actions)
        compose.runOnIdle { supported.value = true }
        compose.onNodeWithText(app.getString(R.string.pref_sync_local_title)).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.sync_subtitle)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.action_sync)).performScrollTo().performClick()
        assertEquals(listOf("next", "sync"), actions)
    }

    @Test fun bufferIsAlwaysAvailableAndClearFollowsLedgerCapabilities() {
        LedgerTestServer(license)
        PrefManager.yimuMcpEnabled = false
        val page = BillPage()
        compose.setContent { page.Render(nav) }
        val buffer = compose.onNodeWithTag(BillTags.BUFFER)
        buffer.assertIsDisplayed().assertContentDescriptionEquals(app.getString(R.string.buffer_title))
        compose.onNodeWithTag(BillTags.CLEAR).assertExists()
        compose.runOnIdle {
            PrefManager.yimuMcpEnabled = true
            page.onResume()
        }
        compose.onNodeWithTag(BillTags.CLEAR).assertDoesNotExist()
        buffer.performClick()
        assertEquals(R.id.billBufferPage, destination)
        compose.runOnIdle {
            PrefManager.bookApp = "other.test.book"
            page.onResume()
        }
        buffer.assertIsDisplayed()
        compose.onNodeWithTag(BillTags.CLEAR).assertExists()
    }

    @Test fun upstreamAttributionStaysVisibleWhenEnteringTheActivationCode() {
        val page = SettingPage()
        compose.setContent { page.Render(nav) }
        val provider = "AutoAccounting"
        val domain = "ez-book.org"
        for (id in listOf(R.string.pro_activate_click_to_enter, R.string.pro_rule_service_notice,
            R.string.setting_auto_check_rule_update_summary)) {
            val text = app.getString(id)
            assertTrue(provider in text && domain in text)
        }
        compose.onNodeWithText(app.getString(R.string.pro_activate_click_to_enter)).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.PRO).performClick()
        compose.onNodeWithText(app.getString(R.string.pro_rule_service_notice)).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.CODE).assertIsDisplayed()
        compose.onNodeWithTag(SettingTags.ACTIVATE).assertIsDisplayed().assertHasClickAction()
        assertEquals(0, license.requestCount)
    }

    @Test fun detachedSettingsStillReportsActivationFailure() {
        val visible = mutableStateOf(true)
        val page = SettingPage()
        compose.setContent { if (visible.value) page.Render(null) }
        val vm = compose.runOnIdle { getField<SettingViewModel>(page, "vm") }
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertTrue(runCatching { page.requireActivity() }.isFailure)
            vm.openActivate()
            vm.activate("invalid")
        }
        compose.waitUntil(5000) { !vm.activating }
        assertTrue(vm.showActivate)
        assertTrue(PrefManager.token.isBlank())
    }

    @Test fun emptyOrMalformedRepliesNeverImplyActivation() {
        val code = "ak-00000000-0000-0000-0000-000000000000"
        for (response in listOf(MockResponse().setResponseCode(503), MockResponse().setBody("{"),
                MockResponse().setBody("""{"code":200,"data":null}"""))) {
            license.enqueue(response)
            assertFalse(drive { ActivateAPI.active(code) }.isNullOrBlank())
            assertTrue(PrefManager.token.isEmpty())
        }
    }

    @Test fun failedDraftIsIsolatedFromTheActiveAiProfile() {
        PrefManager.saveAiProfile(AiModelProfile("base", "Test", AiProtocol.OPENAI_CHAT,
            license.url("/stable/v1").toString(), "active"), "saved")
        PrefManager.featureAiAvailable = true
        val vm = AiViewModel()
        drive { withTimeout(5000) { while (vm.isLoading) delay(10) } }
        assertEquals(AiProtocol.OPENAI_CHAT.id, vm.provider)
        license.enqueue(MockResponse().setResponseCode(401))
        vm.updateApiUri(license.url("/").toString())
        vm.updateToken("draft")
        vm.updateModel("draft-model")
        vm.testTextAi()
        drive { withTimeout(5000) { while (vm.testResult == null) delay(10) } }
        assertTrue(vm.testResult is AiTestResult.Failed)
        assertTrue(PrefManager.featureAiAvailable)
        assertEquals("active", PrefManager.apiModel)
        assertNull(drive { db.settingDao().query(Setting.API_KEY) })
        assertEquals("saved", PrefManager.apiKey)
    }

    @Test fun clearRestartsRuleDiscoveryWithAnEmptyVersion() {
        PrefManager.ruleVersion = "v1.2.3"
        PrefManager.ruleUpdate = "date"
        assertEquals("v1.2.3", drive { SettingUtils.ruleVersion() })
        assertNull(drive { db.settingDao().query(Setting.RULE_VERSION) })
        val keys = listOf("throttle:pref_sync", "rule_version")
        keys.forEach { CacheManager.putStringForever(it, "cached") }
        val page = SystemPreferencePage()
        drive { page.resetLocalDatabase() }
        keys.forEach { assertNull(CacheManager.getString(it)) }
        assertEquals("", PrefManager.ruleVersion)
        assertEquals("", PrefManager.ruleUpdate)
        assertEquals("", drive { SettingUtils.getRawOrNull(Setting.RULE_VERSION) })
        assertEquals(DefaultData.RULE_VERSION,
            drive { SettingUtils.ruleVersion() })
        assertNull(drive { Db.get().settingDao().query(Setting.RULE_VERSION) })
    }

    @Test fun languageFollowsSystemAfterExplicitSelection() {
        val manager = app.getSystemService(LocaleManager::class.java)
        app.applyLocale("en")
        assertEquals("en", manager.applicationLocales.toLanguageTags())
        app.applyLocale("SYSTEM")
        assertTrue(manager.applicationLocales.isEmpty)
    }

    @Test fun appearancePageCanScroll() {
        val page = UiSettingsPage()
        compose.setContent { page.Render(null) }
        compose.onNode(hasScrollAction()).assertExists()
        item("language").performScrollTo().assertIsDisplayed()
        for ((key, read) in listOf(
            "roundStyle" to { PrefManager.uiRoundStyle },
            "isExpenseRed" to { PrefManager.isExpenseRed },
            "isIncomeUp" to { PrefManager.isIncomeUp },
        )) {
            val before = read()
            item(key).performScrollTo().performClick()
            assertEquals(!before, read())
        }
    }
}
