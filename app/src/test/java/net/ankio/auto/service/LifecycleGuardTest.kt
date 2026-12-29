package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.NavHostController
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.FloatingWindowTriggerActivity
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.activity.MainActivity
import net.ankio.auto.ui.nav.NavRegistry
import net.ankio.auto.ui.page.launchExternalLedger
import net.ankio.auto.ui.screen.bill.BillTags
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.home.HomeTabs
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.BillResultClickAction
import net.ankio.auto.utils.PrefManager
import net.ankio.tap.TapBackDetector
import net.ankio.tap.TapBuiltinModel
import net.ankio.tap.TapTfClassifier
import net.ankio.tap.samsung.SamsungBackTapDetectionService
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LifecycleGuardTest : AppServerTestBase() {
    @get:Rule val compose = createEmptyComposeRule()

    @Implements(Service::class)
    class Denied : ShadowService() {
        companion object { var error: RuntimeException = SecurityException() }
        @Implementation override fun startForeground(id: Int, notification: Notification, type: Int) {
            throw error
        }
    }

    @Test @Config(shadows = [Denied::class])
    fun rejectedForegroundRequestsStopEvenForRefresh() {
        for (failure in listOf(SecurityException(), IllegalStateException())) {
            Denied.error = failure
            val controller = Robolectric.buildService(CoreService::class.java).create()
            try {
                val service = controller.get()
                assertTrue(shadowOf(service).isStoppedBySelf)
                val intent = Intent(CoreService.ACTION_REFRESH_SETTINGS)
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
                assertFalse(getField<Boolean>(service, "initialized"))
            } finally {
                controller.destroy()
            }
        }
    }

    @Implements(value = TapTfClassifier::class, isInAndroidSdk = false)
    class Interpreter {
        companion object { val events = mutableListOf<String>() }
        @Implementation fun __constructor__(assets: AssetManager, model: TapBuiltinModel) = Unit
        @Implementation fun getAvailable() = true
        @Implementation fun close() { events.add("close") }
    }

    @Implements(value = TapTfClassifier::class, isInAndroidSdk = false)
    class MissingModel {
        @Implementation fun __constructor__(assets: AssetManager, model: TapBuiltinModel) = Unit
        @Implementation fun getAvailable() = false
        @Implementation fun close() = Unit
    }

    @Test @Config(shadows = [MissingModel::class])
    fun noSensorRegistrationWhenInterpreterIsUnavailable() {
        val manager = shadowOf(app.getSystemService(SensorManager::class.java))
        manager.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        val detector = TapBackDetector(app, TapBuiltinModel.SAMSUNG_REGI, sensorLooper = Looper.getMainLooper()) {}
        detector.start()
        assertFalse(detector.isStarted())
        assertTrue(manager.listeners.isEmpty())
        detector.stop()
    }

    @Test @Config(shadows = [Interpreter::class])
    fun samsungRegistersOnlyAccelerometerAndClosesAfterQueuedInput() {
        val manager = shadowOf(app.getSystemService(SensorManager::class.java))
        val acc = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        val gyro = ShadowSensor.newInstance(Sensor.TYPE_GYROSCOPE)
        manager.addSensor(acc)
        manager.addSensor(gyro)
        val looper = Looper.getMainLooper()
        val detector = TapBackDetector(app, TapBuiltinModel.SAMSUNG_REGI, sensorLooper = looper) {}
        Interpreter.events.clear()
        detector.start()
        assertTrue(detector.isStarted())
        val listener = manager.listeners.single()
        assertTrue(manager.hasListener(listener, acc))
        assertFalse(manager.hasListener(listener, gyro))
        val runtime = getField<SamsungBackTapDetectionService>(detector, "tapRuntime")
        runtime.updateData(4, 1f, 1f, 1f, 1L, 1L, false)
        runtime.updateData(1, 0f, 0f, 0f, 2L, 1L, false)
        runtime.updateData(1, Float.NaN, 0f, 0f, 3L, 1L, false)
        assertEquals(0, getField<Int>(runtime, "mFlatIndex"))
        runtime.updateData(1, 0f, 0f, 9.8f, 4L, 1L, false)
        assertEquals(1, getField<Int>(runtime, "mFlatIndex"))
        Handler(looper).post { Interpreter.events.add("queued") }
        detector.stop()
        assertFalse(manager.hasListener(listener))
        shadowOf(looper).idle()
        assertEquals(listOf("queued", "close"), Interpreter.events)
        manager.setForceListenersToFail(true)
        detector.start()
        shadowOf(looper).idle()
        assertFalse(detector.isStarted())
        assertTrue(manager.listeners.isEmpty())
        assertEquals(2, Interpreter.events.count { it == "close" })
    }

    @Test fun externalTriggerIgnoresBillPayloadAndNoForegroundModeStaysInProcess() {
        val main = android.content.ComponentName(app, MainActivity::class.java)
        assertFalse(app.packageManager.getActivityInfo(main, 0).exported)
        PrefManager.noForegroundService = true
        val controller = Robolectric.buildActivity(FloatingWindowTriggerActivity::class.java,
            Intent().putExtra("intentType", "BILL").putExtra("bill", "ignored")).create()
        val next = Intent().putExtra("intentType", "OCR")
        controller.newIntent(next)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("OCR", controller.get().intent.getStringExtra("intentType"))
        assertNotEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, controller.get().window.attributes.type)
        assertNull(shadowOf(app).nextStartedService)
        assertNull(shadowOf(app).nextStartedActivity)
        controller.destroy()
    }

    @Test fun reviewTargetsTheExistingTaskAndDoesNotReplayInHistory() {
        PrefManager.yimuReviewMode = "suggest"
        val manager = app.getSystemService(NotificationManager::class.java)
        BillNotification.showReview(app, duplicate = false)
        val intent = shadowOf(shadowOf(manager).getNotification(7203).contentIntent).savedIntent
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(flags, intent.flags and flags)
        val home = Robolectric.buildActivity(HomeActivity::class.java)
        val history = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        home.newIntent(history)
        assertEquals(BillNotification.ACTION_REVIEW, home.get().intent.action)
        home.newIntent(intent)
        assertNull(home.get().intent.action)
    }

    private fun installLedger(pkg: String): ComponentName {
        val target = ComponentName(pkg, "$pkg.Main")
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(target)
        pm.addIntentFilterForActivity(target, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        return target
    }

    private fun resultClick(): Intent {
        val manager = app.getSystemService(NotificationManager::class.java)
        BillNotification.showResult(app, BillInfoModel(money = 18.0))
        return Intent(shadowOf(shadowOf(manager).getNotification(7201).contentIntent).savedIntent)
    }

    private fun startWithInternalResult(action: String): ActivityController<HomeActivity> {
        PrefManager.autoCheckRuleUpdate = false
        PrefManager.helpDocumentationOpened = true
        PrefManager.bookApp = "test.billbeacon.ledger"
        installLedger(PrefManager.bookApp)
        PrefManager.billResultClickAction = action
        ToastUtils.init(app)
        val home = Robolectric.buildActivity(HomeActivity::class.java, resultClick())
        shadowOf(home.get()).setIsTaskRoot(true)
        return home.setup()
    }

    private fun assertInternalResult(home: HomeActivity) {
        assertNull(shadowOf(app.getSystemService(NotificationManager::class.java)).getNotification(7201))
        assertNull(home.intent.action)
        assertFalse(home.isFinishing)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun billsResultReturnsToOneTabOnColdStartRepeatAndPausedNestedPages() {
        val home = startWithInternalResult(BillResultClickAction.BILLS)
        fun tab(tab: HomeTabs) = compose.onNode(
            hasText(app.getString(tab.titleResId)) and hasAnyAncestor(hasTestTag("home:tabs"))
        )
        fun expectBills() {
            tab(HomeTabs.ORDER).assertIsSelected()
            compose.onNodeWithTag(BillTags.SEARCH).assertIsDisplayed()
            assertInternalResult(home.get())
        }
        try {
            expectBills()
            val nav = getField<NavHostController>(home.get(), "navController")
            val tabs = compose.runOnIdle { nav.currentBackStackEntry!! }
            assertEquals(NavRegistry.TABS, tabs.destination.route)
            home.newIntent(resultClick())
            expectBills()
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }

            compose.onNodeWithTag(BillTags.BUFFER).performClick()
            compose.onNodeWithTag("buffer:filter:ALL").assertIsSelected()
            home.newIntent(resultClick())
            expectBills()
            compose.runOnIdle { assertSame(tabs, nav.currentBackStackEntry) }

            tab(HomeTabs.SETTING).performClick()
            compose.runOnIdle { home.get().navigator.navigate(R.id.interactionPreferencePage) }
            compose.runOnIdle { home.get().navigator.navigate(R.id.pageSignaturesPage) }
            val top = compose.runOnIdle { nav.currentBackStackEntry!! }
            assertEquals(NavRegistry.PAGE, top.destination.route)
            home.pause().newIntent(resultClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(top, nav.currentBackStackEntry)
            home.resume()
            expectBills()
            compose.runOnIdle {
                assertSame(tabs, nav.currentBackStackEntry)
                assertNull(nav.previousBackStackEntry)
            }

            tab(HomeTabs.SETTING).performClick()
            home.newIntent(resultClick().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
            tab(HomeTabs.SETTING).assertIsSelected()
            home.recreate()
            tab(HomeTabs.SETTING).assertIsSelected()
            home.newIntent(resultClick())
            expectBills()
        } finally {
            home.pause().stop().destroy()
        }
    }

    @Test fun bufferResultSkipsInstalledLedgerAndExternalSuccessSupersedesPausedNavigation() {
        val home = startWithInternalResult(BillResultClickAction.BUFFER)
        try {
            val committed = compose.onNodeWithTag("buffer:filter:COMMITTED")
            committed.assertIsSelected()
            assertInternalResult(home.get())
            compose.onNodeWithTag("buffer:filter:ALL").performScrollTo().performClick()
            home.newIntent(resultClick())
            committed.assertIsSelected()
            assertInternalResult(home.get())

            home.pause()
            PrefManager.billResultClickAction = BillResultClickAction.BILLS
            home.newIntent(resultClick())
            PrefManager.billResultClickAction = BillResultClickAction.BOOK_APP
            home.newIntent(resultClick())
            assertEquals(PrefManager.bookApp, shadowOf(app).nextStartedActivity.component?.packageName)
            home.resume()
            committed.assertIsSelected()
            assertInternalResult(home.get())
        } finally {
            home.pause().stop().destroy()
        }
    }

    @Test fun resultOpensExternalLedgerAndFinishesOnlyTheColdRoot() {
        PrefManager.autoCheckRuleUpdate = false
        PrefManager.bookApp = "test.billbeacon.ledger"
        val target = installLedger(PrefManager.bookApp)
        val manager = app.getSystemService(NotificationManager::class.java)
        for (isRoot in listOf(true, false)) {
            val home = Robolectric.buildActivity(HomeActivity::class.java, resultClick())
            shadowOf(home.get()).setIsTaskRoot(isRoot)
            home.create()
            try {
                assertEquals(target, shadowOf(app).nextStartedActivity.component)
                assertNull(shadowOf(manager).getNotification(7201))
                assertNull(home.get().intent.action)
                assertEquals(isRoot, home.get().isFinishing)
            } finally {
                home.destroy()
            }
        }
    }

    @Test fun externalLaunchFailureSignalsBufferFallback() {
        val target = installLedger("test.billbeacon.denied")
        for (failure in listOf(SecurityException(), ActivityNotFoundException())) {
            var attempted = false
            val blocked = object : ContextWrapper(app) {
                override fun startActivity(intent: Intent) {
                    assertEquals(target, intent.component)
                    attempted = true
                    throw failure
                }
            }
            assertFalse(launchExternalLedger(blocked, target.packageName))
            assertTrue(attempted)
        }
    }

    @Test fun aiAlertOpensConfigOnColdAndWarmTapsWithoutStackingOrCancellingOtherAlerts() {
        PrefManager.autoCheckRuleUpdate = false
        PrefManager.helpDocumentationOpened = true
        for (id in listOf("one", "two")) {
            PrefManager.saveAiProfile(AiModelProfile(id, id, AiProtocol.OPENAI_CHAT, "https://example.org", "demo"), "")
        }
        ToastUtils.init(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        fun click() = Intent(shadowOf(manager.activeNotifications.single {
            it.notification.channelId == "ai-alerts"
        }.notification.contentIntent).savedIntent)
        BillNotification.showResult(app, BillInfoModel(money = 2.0))
        BillNotification.showAiNotice(app, "one", "http_401")
        val home = Robolectric.buildActivity(HomeActivity::class.java, click()).setup()
        try {
            compose.waitForIdle()
            val nav = getField<NavHostController>(home.get(), "navController")
            fun expectConfig() = compose.runOnIdle {
                assertNull(home.get().intent.action)
                assertEquals(R.id.aiConfigPage, nav.currentBackStackEntry?.arguments?.getInt("dest"))
                assertEquals(listOf(7201), manager.activeNotifications.map { it.id })
                nav.currentBackStackEntry
            }
            val first = expectConfig()
            BillNotification.showAiNotice(app, "two", "http_429")
            home.newIntent(click())
            assertSame(first, expectConfig())
            compose.runOnIdle { home.get().navigator.back() }
            compose.runOnIdle { assertEquals(NavRegistry.TABS, nav.currentDestination?.route) }
            BillNotification.showAiNotice(app, "two", "budget_limit")
            home.pause().newIntent(click()).resume()
            assertNotSame(first, expectConfig())
        } finally {
            home.pause().stop().destroy()
        }
    }

    @Test fun notificationTapsReachTheRequestedBufferEvenOnReentry() {
        PrefManager.autoCheckRuleUpdate = false
        PrefManager.helpDocumentationOpened = true
        PrefManager.bookApp = BuildConfig.APPLICATION_ID
        ToastUtils.init(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        fun tap(id: Int) = Intent(shadowOf(shadowOf(manager).getNotification(id).contentIntent).savedIntent)
        val row = BillInfoModel(state = BillState.Synced, money = 12.0, time = System.currentTimeMillis())
        val saved = drive { BillAPI.put(row) }
        val draft = drive { BillAPI.put(row.copy(state = BillState.Edited)) }
        val review = drive {
            db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "review",
                origin = "external_auto", reviewState = "pending", time = row.time, type = "expense", money = 12.0))
        }
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "Offline")
        BillNotification.showResult(app, row)
        val result = tap(7201)
        val home = Robolectric.buildActivity(HomeActivity::class.java, Intent(result)).setup()
        fun expect(filter: BufferFilter, entry: String? = null) {
            compose.waitUntil(6000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasTestTag("buffer:filter:$filter") and isSelected()).fetchSemanticsNodes(false).size == 1 &&
                    (entry == null || compose.onAllNodesWithTag("buffer:$entry").fetchSemanticsNodes(false).size == 1)
            }
        }
        try {
            expect(BufferFilter.COMMITTED, "local:$saved")
            assertNull(shadowOf(manager).getNotification(7201))
            compose.onNodeWithTag("buffer:filter:ALL").performScrollTo().performClick()
            BillNotification.showResult(app, row)
            home.newIntent(tap(7201))
            expect(BufferFilter.COMMITTED, "local:$saved")
            PrefManager.billResultClickAction = BillResultClickAction.BILLS
            home.newIntent(tap(7203))
            expect(BufferFilter.PENDING_REVIEW, "review:$review")
            PrefManager.billResultClickAction = BillResultClickAction.BOOK_APP
            PrefManager.bookApp = "test.billbeacon.ledger"
            BillNotification.showResult(app, row)
            home.newIntent(tap(7201))
            expect(BufferFilter.COMMITTED, "local:$saved")
            assertNull(shadowOf(manager).getNotification(7201))
            home.newIntent(tap(7203))
            expect(BufferFilter.PENDING_REVIEW, "review:$review")
            val target = installLedger(PrefManager.bookApp)
            BillNotification.showResult(app, row)
            home.newIntent(tap(7201))
            assertEquals(target, shadowOf(app).nextStartedActivity.component)
            assertNull(shadowOf(manager).getNotification(7201))
            assertFalse(home.get().isFinishing)
            assertNull(home.get().intent.action)
            compose.waitForIdle()
            expect(BufferFilter.PENDING_REVIEW, "review:$review")
            PrefManager.billResultClickAction = BillResultClickAction.BILLS
            PrefManager.bookApp = BuildConfig.APPLICATION_ID
            val failure = tap(7205)
            home.newIntent(Intent(failure))
            expect(BufferFilter.UNCOMMITTED, "local:$draft")
            assertNull(shadowOf(manager).getNotification(7205))
            home.newIntent(result.addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
            expect(BufferFilter.UNCOMMITTED, "local:$draft")
            compose.onNodeWithTag("buffer:filter:ALL").performScrollTo().performClick()
            home.recreate()
            expect(BufferFilter.ALL)
            home.newIntent(failure)
            expect(BufferFilter.UNCOMMITTED, "local:$draft")
            home.pause().newIntent(tap(7204))
            assertEquals(BillState.Edited, drive { BillAPI.get(draft)?.state })
            home.resume()
            compose.waitUntil(6000) { drive { BillAPI.get(draft)?.state == BillState.Synced } }
            assertEquals(0, license.requestCount)
        } finally {
            home.pause().stop().destroy()
        }
    }
}
