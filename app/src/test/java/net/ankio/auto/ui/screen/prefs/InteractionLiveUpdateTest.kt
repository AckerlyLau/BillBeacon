package net.ankio.auto.ui.screen.prefs

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import net.ankio.auto.R
import net.ankio.auto.service.BillNotification
import net.ankio.auto.service.PromotionManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.InteractionPreferencePage
import net.ankio.auto.ui.page.settings.openLiveUpdateSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillResultClickAction
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.Setting
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class, shadows = [PromotionManager::class])
class InteractionLiveUpdateTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun cancelPreview() = BillNotification.cancelTestLiveUpdate()

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resultTapChoicesFitNarrowChineseScreen() = checkResultTapChoices()

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h680dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun resultTapChoicesFitNarrowEnglishScreen() = checkResultTapChoices()

    private fun checkResultTapChoices() {
        val page = InteractionPreferencePage()
        compose.setContent { page.Render(null) }
        val toggle = compose.onNodeWithTag(PrefsTags.item("billResultNotification"))
        val action = compose.onNodeWithTag(PrefsTags.item("billResultClickAction"))
        val prefs = app.getSharedPreferences("it", 0)
        fun checkLabel(label: Int) {
            val text = app.getString(label)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            assertEquals(text, 1, layout.lineCount)
            assertFalse(text, layout.isLineEllipsized(0))
            assertEquals(text, text.length, layout.getLineEnd(0))
        }
        fun choose(option: Int, label: Int, value: String) {
            action.performScrollTo().assertIsEnabled().performClick()
            compose.onNodeWithText(app.getString(option)).assertIsDisplayed().performClick()
            compose.waitForIdle()
            checkLabel(label)
            assertEquals(value, prefs.getString(Setting.BILL_RESULT_CLICK_ACTION, null))
            assertEquals(value, PrefManager.billResultClickAction)
        }

        action.performScrollTo().assertIsEnabled()
        checkLabel(R.string.bill_result_target_book_app)
        choose(R.string.bill_result_open_bills, R.string.bill_result_target_bills, BillResultClickAction.BILLS)
        choose(R.string.bill_result_open_buffer, R.string.bill_result_target_buffer, BillResultClickAction.BUFFER)
        toggle.performScrollTo().performClick()
        action.performScrollTo().assertIsNotEnabled().assertHasNoClickAction()
        checkLabel(R.string.bill_result_target_buffer)
        toggle.performScrollTo().performClick()
        action.performScrollTo().assertIsEnabled()
        checkLabel(R.string.bill_result_target_buffer)
        choose(R.string.bill_result_open_book_app, R.string.bill_result_target_book_app, BillResultClickAction.BOOK_APP)
    }

    @Test fun permissionRecheckedWhenReturningAndTestPostsOnlyWhenAllowed() {
        ToastUtils.init(app)
        PromotionManager.allowed = false
        val page = InteractionPreferencePage()
        compose.setContent { page.Render(null) }
        fun click(key: String) {
            compose.onNodeWithTag(PrefsTags.item(key)).performScrollTo().performClick()
            compose.waitForIdle()
        }
        click("billLiveUpdate")
        assertTrue(PrefManager.billLiveUpdate)
        val launched = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, launched.action)
        assertEquals(app.packageName, launched.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        compose.onNodeWithText(app.getString(R.string.bill_live_not_allowed)).assertExists()
        click("billLiveTest")
        assertEquals(app.getString(R.string.bill_live_permission_required), ShadowToast.getTextOfLatestToast())
        val manager = app.getSystemService(NotificationManager::class.java)
        assertTrue(manager.activeNotifications.isEmpty())
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        PromotionManager.allowed = true
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText(app.getString(R.string.bill_live_allowed)).assertExists()
        advance(3_000)
        assertTrue(manager.activeNotifications.isEmpty())
        click("billLiveTest")
        assertEquals(app.getString(R.string.bill_live_test_scheduled), ShadowToast.getTextOfLatestToast())
        assertTrue(manager.activeNotifications.isEmpty())
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        advance(3_000)
        assertEquals("-¥18", manager.activeNotifications.single().notification.shortCriticalText)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        click("billLivePermission")
        assertEquals(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test fun onlyLastTapSendsAfterThreeSecondsAndRechecksPermission() {
        PromotionManager.allowed = true
        PrefManager.billLiveUpdate = true
        val manager = app.getSystemService(NotificationManager::class.java)
        fun schedule() = BillNotification.scheduleTestLiveUpdate(compose.activity)
        assertEquals(R.string.bill_live_test_scheduled, schedule())
        advance(1_500)
        assertEquals(R.string.bill_live_test_scheduled, schedule())
        advance(2_999)
        assertTrue(manager.activeNotifications.isEmpty())
        advance(1)
        assertEquals("-¥18", manager.activeNotifications.single().notification.shortCriticalText)
        BillNotification.cancelResult(app)
        assertEquals(R.string.bill_live_test_scheduled, schedule())
        PromotionManager.allowed = false
        advance(3_000)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun failedPreflightDoesNotEnqueueEvenIfUserThenEnablesNotifications() {
        val manager = app.getSystemService(NotificationManager::class.java)
        PromotionManager.allowed = true
        PrefManager.billLiveUpdate = true
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(R.string.bill_live_notifications_disabled, BillNotification.scheduleTestLiveUpdate(app))
        shadowOf(manager).setNotificationsEnabled(true)
        PrefManager.billResultNotification = false
        assertEquals(R.string.bill_live_result_disabled, BillNotification.scheduleTestLiveUpdate(app))
        PrefManager.billResultNotification = true
        PrefManager.billLiveUpdate = false
        assertEquals(R.string.bill_live_enable_first, BillNotification.scheduleTestLiveUpdate(app))
        PrefManager.billLiveUpdate = true
        advance(3_000)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun devicesWithoutPromotionScreenFallBackToAppNotifications() {
        ToastUtils.init(app)
        val attempts = mutableListOf<String>()
        var noSettings = false
        val host = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                assertEquals(app.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
                attempts.add(requireNotNull(intent.action))
                if (noSettings || intent.action == Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS) {
                    throw ActivityNotFoundException()
                }
            }
        }
        openLiveUpdateSettings(host)
        assertEquals(listOf(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS,
            Settings.ACTION_APP_NOTIFICATION_SETTINGS), attempts)
        noSettings = true
        openLiveUpdateSettings(host)
        assertEquals(app.getString(R.string.bill_live_settings_unavailable), ShadowToast.getTextOfLatestToast())
    }
}
