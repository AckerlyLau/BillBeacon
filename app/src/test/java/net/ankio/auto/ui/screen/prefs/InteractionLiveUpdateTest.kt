package net.ankio.auto.ui.screen.prefs

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import net.ankio.auto.R
import net.ankio.auto.service.PromotionManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.page.settings.InteractionPreferencePage
import net.ankio.auto.ui.page.settings.openLiveUpdateSettings
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class, shadows = [PromotionManager::class])
class InteractionLiveUpdateTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
        click("billLiveTest")
        assertEquals("-¥18", manager.activeNotifications.single().notification.shortCriticalText)
        click("billLivePermission")
        assertEquals(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, shadowOf(app).nextStartedActivity.action)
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
