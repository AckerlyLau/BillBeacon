package net.ankio.auto.ui.screen.prefs

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import net.ankio.auto.R
import net.ankio.auto.service.PromotionManager
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.page.settings.AIAssistantPreferencePage
import net.ankio.auto.ui.page.settings.InteractionPreferencePage
import net.ankio.auto.ui.page.settings.RecordingPreferencePage
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillResultClickAction
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.db.model.RuleModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "zh-rCN-w320dp-h720dp")
class SettingPresetScreenTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun click(tag: String) {
        val node = compose.onNodeWithTag(tag)
        if (tag != "preset:apply" && tag != "preset:cancel") node.performScrollTo()
        node.assertIsDisplayed().performClick()
        compose.waitForIdle()
    }

    private fun select(key: String, option: String) {
        click(PrefsTags.item(key))
        click("preset:$option")
    }

    @Test fun previewListsOnlyChangesAndCancelLeavesServicesAlone() {
        ToastUtils.init(app)
        val effects = mutableListOf<String>()
        val controller = SystemPrefs.controller(SystemPrefs.store(), object : SystemPrefs.Effects {
            override fun clearDatabase() = error("unexpected clear")
            override fun applyNoForegroundService(enabled: Boolean) { effects += "stop:$enabled" }
            override fun applyKeepAliveOverlay(enabled: Boolean) { effects += "overlay:$enabled" }
            override fun configureSync() { effects += "sync" }
        })
        PrefManager.noForegroundService = true
        PrefManager.keepAliveOverlay = false
        PrefManager.ocrAccessibilityKeepAlive = true
        PrefManager.yimuMcpEnabled = false
        compose.setContent { TestTheme { PrefsScreen("系统设置", controller, {}) } }
        select("backgroundPreset", "maximum")
        compose.onNodeWithTag("preset:diff:noForegroundService").assertIsDisplayed()
        compose.onNodeWithTag("preset:diff:keepAliveOverlay").assertIsDisplayed()
        compose.onNodeWithTag("preset:diff:ocrAccessibilityKeepAlive").assertDoesNotExist()
        compose.onNodeWithTag("preset:diff:yimuSyncWorkEnabled").assertDoesNotExist()
        click("preset:cancel")
        assertTrue(PrefManager.noForegroundService)
        assertFalse(PrefManager.keepAliveOverlay)
        assertTrue(effects.isEmpty())
        select("backgroundPreset", "maximum")
        click("preset:apply")
        assertEquals(listOf("stop:false", "overlay:true", "sync"), effects)
        click(PrefsTags.item("backgroundPreset"))
        compose.onNodeWithTag("preset:maximum").assertIsSelected().performClick()
        compose.onNodeWithTag("preset:apply").assertDoesNotExist()
        assertEquals(app.getString(R.string.preset_already), ShadowToast.getTextOfLatestToast())
        click(PrefsTags.item("keepAliveOverlay"))
        compose.onNodeWithText(app.getString(R.string.preset_custom)).assertExists()
    }

    @Test fun recordingSyncsRuleFlagsOnlyAfterApproval() {
        PrefManager.bookApp = YiMuSentinelCoordinator.PACKAGE
        PrefManager.yimuMcpEnabled = true
        PrefManager.autoRecordBill = false
        PrefManager.yimuMcpSilentWrite = false
        val id = drive { db.ruleDao().insert(RuleModel().apply { name = "sample"; autoRecord = false }).toInt() }
        fun autoRecord() = drive { db.ruleDao().byIds(listOf(id)).single().autoRecord }
        val page = RecordingPreferencePage()
        compose.setContent { page.Render(null) }
        select("recordingPreset", "auto")
        click("preset:cancel")
        assertFalse(autoRecord())
        assertFalse(PrefManager.yimuMcpSilentWrite)
        select("recordingPreset", "auto")
        click("preset:apply")
        assertTrue(PrefManager.yimuMcpSilentWrite)
        assertEquals("auto_apply", PrefManager.yimuReviewMode)
        assertEquals("aggressive", PrefManager.yimuAutoMergeLevel)
        compose.waitUntil(5000) { autoRecord() }
    }

    @Test fun android15SkipsLiveUpdatesEvenWhenRestoredFromNewerDevice() {
        PrefManager.billLiveUpdate = true
        PrefManager.billResultNotification = true
        val page = InteractionPreferencePage()
        compose.setContent { page.Render(null) }
        click(PrefsTags.item("notificationPreset"))
        compose.onNodeWithTag("preset:live").assertDoesNotExist()
        click("preset:quiet")
        compose.onNodeWithTag("preset:diff:billLiveUpdate").assertDoesNotExist()
        click("preset:apply")
        assertTrue(PrefManager.billLiveUpdate)
        assertFalse(PrefManager.billResultNotification)
        assertTrue(PrefManager.landscapeDnd)
    }

    @Config(sdk = [36], shadows = [PromotionManager::class])
    @Test fun resultDestinationIsIndependentOfNotificationPresets() {
        PromotionManager.allowed = true
        PrefManager.billLiveUpdate = false
        PrefManager.billResultClickAction = BillResultClickAction.BILLS
        val page = InteractionPreferencePage()
        compose.setContent { page.Render(null) }
        val action = PrefsTags.item("billResultClickAction")
        fun applyPreset(id: String) {
            select("notificationPreset", id)
            compose.onNodeWithTag("preset:diff:billResultClickAction").assertDoesNotExist()
            click("preset:apply")
        }

        applyPreset("live")
        assertEquals(BillResultClickAction.BILLS, PrefManager.billResultClickAction)
        click(action)
        compose.onNodeWithText(app.getString(R.string.bill_result_open_buffer)).performClick()
        compose.onNodeWithTag(PrefsTags.item("notificationPreset")).performScrollTo()
            .assertTextContains(app.getString(R.string.preset_live))
        applyPreset("quiet")
        compose.onNodeWithTag(action).assertIsNotEnabled()
        assertEquals(BillResultClickAction.BUFFER, PrefManager.billResultClickAction)
        applyPreset("full")
        compose.onNodeWithTag(action).performScrollTo().assertTextContains(app.getString(R.string.bill_result_target_buffer))
        assertEquals(BillResultClickAction.BUFFER, PrefManager.billResultClickAction)
    }

    @Config(sdk = [36], shadows = [PromotionManager::class])
    @Test fun liveUpdatePermissionIsRequestedOnlyAfterApproval() {
        PromotionManager.allowed = false
        PrefManager.billLiveUpdate = false
        val page = InteractionPreferencePage()
        compose.setContent { page.Render(null) }
        select("notificationPreset", "live")
        click("preset:cancel")
        assertNull(shadowOf(app).nextStartedActivity)
        assertFalse(PrefManager.billLiveUpdate)
        select("notificationPreset", "live")
        click("preset:apply")
        assertTrue(PrefManager.billLiveUpdate)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test fun aiPresetEnablesAssistanceAndManualEditsRecomputeSelection() {
        PrefManager.yimuMcpEnabled = true
        PrefManager.yimuRefundAiEnabled = false
        PrefManager.featureAiAvailable = false
        val page = AIAssistantPreferencePage()
        compose.setContent { page.Render(null) }
        select("aiPreset", "assist")
        compose.onNodeWithTag("preset:diff:yimuRefundAiEnabled").assertExists()
        assertFalse(PrefManager.featureAiAvailable)
        click("preset:apply")
        assertTrue(PrefManager.yimuRefundAiEnabled)
        assertTrue(PrefManager.aiAssetMapping)
        assertFalse(PrefManager.aiBillRecognition)
        compose.onNodeWithText(app.getString(R.string.preset_assist)).assertExists()
        click(PrefsTags.item("aiAssetMapping"))
        compose.onNodeWithText(app.getString(R.string.preset_custom)).assertExists()
        click(PrefsTags.item("ruleMatchIncludeDisabled"))
        select("aiPreset", "off")
        click("preset:apply")
        assertFalse(PrefManager.featureAiAvailable)
        assertFalse(PrefManager.yimuRefundAiEnabled)
    }
}
