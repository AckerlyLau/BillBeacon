package net.ankio.auto.service

import android.content.Intent
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import net.ankio.auto.R
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.ui.page.ruleTestInput
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.TokenUsage
import org.ezbook.server.analysis.BillService
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.constant.DataType
import org.ezbook.server.models.BillResultModel
import org.ezbook.server.models.ResultModel
import net.ankio.auto.service.ocr.OcrTools
import net.ankio.auto.service.ocr.PageSignature
import net.ankio.auto.service.ocr.PageSignatureManager
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import android.os.Looper
import android.provider.Settings
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import android.view.WindowManager
import android.view.inspector.WindowInspector
import kotlin.concurrent.thread
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import net.ankio.ocr.OcrProcessor
import net.ankio.tap.TapBackDetector
import org.ezbook.server.intent.IntentType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, shadows = [
    CoreServiceRefreshTest.NoNativeOcr::class, CoreServiceRefreshTest.Sensors::class,
])
class CoreServiceRefreshTest : AppServerTestBase() {
    // 只隔离主机 JVM 无法加载的 ARM 模型与传感器，实际创建服务、浮窗并投递 Intent。
    @Implements(value = OcrProcessor::class, isInAndroidSdk = false)
    class NoNativeOcr {
        var text = "模拟支付成功 28.00"
        @Implementation fun loadEngine(requested: Long) = Unit
        @Implementation fun startProcess(bitmap: Bitmap, continuation: Continuation<String>): Any = text
    }

    @Implements(value = TapBackDetector::class, isInAndroidSdk = false)
    class Sensors {
        var starts = 0
        var stops = 0
        @Implementation fun start() { starts++ }
        @Implementation fun stop() { stops++ }
        @Implementation fun isStarted() = starts > stops
    }

    @Implements(value = OcrTools::class, isInAndroidSdk = false)
    class Capture {
        var allowed = true
        lateinit var lastScreenshot: File
        var shots = 0
        var duringCapture: (() -> Unit)? = null
        @Implementation fun takeScreenshot(outFile: File, continuation: Continuation<Boolean>): Any {
            lastScreenshot = outFile
            shots++
            duringCapture?.invoke()
            if (!allowed) return false
            val image = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
            return outFile.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test @Config(shadows = [Capture::class, NoNativeOcr::class, Sensors::class])
    fun rememberedPageAndBackTapReachLocalRecognitionWithAiOff() {
        val pkg = "test.local.pay"
        PrefManager.apply {
            aiBillRecognition = false
            aiVisionRecognition = true
            featureAiAvailable = false
            ocrAccessibilityAutoTrigger = true
            ocrAccessibilityKeepAlive = true
            ocrBackTapTrigger = true
            appWhiteList = mutableListOf(pkg)
            dataFilter = "支付成功"
            dataFilterBlacklist = ""
        }
        PageSignatureManager.add(PageSignature(pkg, "PayPage"))
        val core = Robolectric.buildService(CoreService::class.java).create()
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = access.get()
            ReflectionHelpers.setStaticField(SelectToSpeakService::class.java, "instance", service)
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${app.packageName}/${SelectToSpeakService::class.java.name}")
            shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply {
                text = "页面支付成功"; packageName = pkg
            })
            for (type in listOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
                service.onAccessibilityEvent(AccessibilityEvent(type).apply { packageName = pkg; className = "PayPage" })
            }
            shadowOf(Looper.getMainLooper()).idleFor(550, TimeUnit.MILLISECONDS)
            val children = getField<List<Any>>(core.get(), "services")
            val processor = children.filterIsInstance<OcrService>().single()
            fun recognize(previous: Long): Long {
                val request = requireNotNull(shadowOf(app).nextStartedService)
                assertFalse(request.getBooleanExtra("manual", true))
                core.get().onStartCommand(request, 0, 1)
                val stored = requireNotNull(waitForData(previous))
                assertEquals(pkg, stored.app)
                assertEquals("模拟支付成功 28.00", stored.data)
                assertTrue(stored.image.isBlank())
                drive {
                    kotlinx.coroutines.withTimeout(4000) {
                        while (getField<Boolean>(processor, "ocrDoing")) kotlinx.coroutines.delay(10)
                    }
                }
                return stored.id
            }
            val id = recognize(0L)
            val trigger = children.filterIsInstance<BackTapOcrTriggerService>().single()
            val detector = getField<TapBackDetector>(trigger, "detector")
            getField<() -> Unit>(detector, "onDoubleBackTap").invoke()
            assertTrue(recognize(id) > id)
        } finally {
            core.destroy()
            access.destroy()
        }
    }

    @Implements(value = JsAPI::class, isInAndroidSdk = false)
    class AiLimit {
        var requests = 0
        @Implementation fun analysis(
            type: DataType, data: String, appPackage: String, fromAppData: Boolean, manual: Boolean,
            continuation: Continuation<ResultModel<BillResultModel>>,
        ): Any {
            requests++
            return ResultModel<BillResultModel>(404, "AI HTTP 429 触发限流或配额不足")
        }
    }

    @Test fun activeRootWinsOverStaleEventsAndLauncherClearsTheCache() {
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val service = access.get()
        try {
            ReflectionHelpers.setStaticField(SelectToSpeakService::class.java, "instance", service)
            fun state(pkg: String) {
                service.onAccessibilityEvent(AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = pkg; className = "Before"
                })
            }
            state("test.local.before")
            shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply { packageName = "test.local.now" })
            assertEquals("test.local.now", drive { service.getTopPackage() })
            assertNull(SelectToSpeakService.topActivity)
            shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply { packageName = "com.android.systemui" })
            assertNull(drive { service.getTopPackage() })
            assertNull(SelectToSpeakService.topPackage)
            state("test.local.now")
            state("com.miui.home")
            assertNull(SelectToSpeakService.topPackage)
            assertNull(SelectToSpeakService.topActivity)
        } finally {
            access.destroy()
        }
    }

    @Test @Config(shadows = [Capture::class, NoNativeOcr::class, Sensors::class, AiLimit::class])
    fun automaticOcrDropsExpiredOrChangedWindowsBeforeRecognition() {
        val pkg = "test.local.pay"
        val another = "test.local.bank"
        PrefManager.apply {
            aiBillRecognition = true
            aiVisionRecognition = true
            featureAiAvailable = true
            ocrAccessibilityAutoTrigger = true
            ocrAccessibilityKeepAlive = true
            appWhiteList = mutableListOf(pkg, another)
            dataFilter = "支付成功"
            dataFilterBlacklist = ""
        }
        PageSignatureManager.add(PageSignature(pkg, "PayPage"))
        val core = Robolectric.buildService(CoreService::class.java).create()
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            val service = access.get()
            ReflectionHelpers.setStaticField(SelectToSpeakService::class.java, "instance", service)
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${app.packageName}/${SelectToSpeakService::class.java.name}")
            val ocr = getField<List<Any>>(core.get(), "services").filterIsInstance<OcrService>().single()
            val capture = Shadow.extract<Capture>(OcrTools)
            val engine = Shadow.extract<AiLimit>(JsAPI)
            val loop = shadowOf(Looper.getMainLooper())
            fun page(source: String = pkg, id: Int = 7, body: String = "支付成功 18") {
                val window = AccessibilityWindowInfo()
                shadowOf(window).setId(id)
                val node = AccessibilityNodeInfo().apply { text = body; packageName = source }
                shadowOf(node).setAccessibilityWindowInfo(window)
                shadowOf(service).setRootInActiveWindow(node)
            }
            fun reserve(): Intent {
                page()
                for (type in listOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)) {
                    service.onAccessibilityEvent(AccessibilityEvent(type).apply { packageName = pkg; className = "PayPage" })
                }
                loop.idleFor(550, TimeUnit.MILLISECONDS)
                return requireNotNull(shadowOf(app).nextStartedService)
            }
            fun process(intent: Intent) {
                core.get().onStartCommand(intent, 0, 1)
                loop.idle()
                drive {
                    kotlinx.coroutines.withTimeout(4000) {
                        while (getField<Boolean>(ocr, "ocrDoing")) kotlinx.coroutines.delay(10)
                    }
                }
            }
            val stale = reserve()
            loop.idleFor(6, TimeUnit.SECONDS)
            process(stale)
            val switched = reserve()
            page(source = another)
            process(switched)
            val popup = reserve()
            page(id = 8)
            process(popup)
            assertEquals(0, capture.shots)
            capture.duringCapture = { page(body = "其他页面") }
            process(reserve())
            assertEquals(1, capture.shots)
            assertFalse(capture.lastScreenshot.exists())
            assertEquals(0, engine.requests)
            assertTrue(drive { db.dataDao().load(1, 0, "", null, null, null) }.isEmpty())
            // 正常预约仍走原有视觉流程，失败也释放票据，允许再次识别。
            capture.duringCapture = null
            process(reserve())
            assertEquals(2, capture.shots)
            assertFalse(capture.lastScreenshot.exists())
            assertEquals(1, engine.requests)
        } finally {
            core.destroy()
            access.destroy()
        }
    }

    @Test fun successBannerUsesBillCurrencyOrConfiguredBase() {
        PrefManager.baseCurrency = "EUR"
        val bill = org.ezbook.server.db.model.BillInfoModel(money = 12.5)
        for ((currency, code) in listOf("" to "EUR", "USD" to "USD", """{"code":"JPY","rate":0.05}""" to "JPY")) {
            val actual = OcrService.successAmount(bill.copy(currency = currency))
            assertEquals(net.ankio.auto.utils.BillTool.currencySymbol(code) + String.format("%.2f", bill.money), actual)
        }
    }

    @Test @Config(shadows = [Capture::class, NoNativeOcr::class, Sensors::class, AiLimit::class])
    fun manualCaptureFailuresUseSystemToastAndReleaseTheLock() {
        PrefManager.ocrShowAnimation = false
        PrefManager.ocrAccessibilityKeepAlive = true
        val core = Robolectric.buildService(CoreService::class.java).create()
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        try {
            ReflectionHelpers.setStaticField(SelectToSpeakService::class.java, "instance", access.get())
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${app.packageName}/${SelectToSpeakService::class.java.name}")
            access.get().onAccessibilityEvent(AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "test.local.pay"; className = "PayPage"
            })
            val ocr = getField<List<Any>>(core.get(), "services").filterIsInstance<OcrService>().single()
            val capture = Shadow.extract<Capture>(OcrTools)
            val detector = Shadow.extract<NoNativeOcr>(getField<Lazy<OcrProcessor>>(ocr, "processor").value)
            PrefManager.dataFilter = "支付成功"
            PrefManager.dataFilterBlacklist = ""
            PrefManager.featureAiAvailable = true
            PrefManager.aiVisionRecognition = false
            val errors = listOf(app.getString(R.string.ocr_screenshot_failed), app.getString(R.string.ocr_error_empty_result),
                "AI HTTP 429 触发限流或配额不足")
            for ((step, expected) in errors.withIndex()) {
                PrefManager.aiBillRecognition = step == 2
                capture.allowed = step != 0
                detector.text = if (step == 1) "" else "模拟支付成功"
                val intent = Intent().putExtra("intentType", IntentType.OCR.name).putExtra("manual", true)
                core.get().onStartCommand(intent, 0, 1)
                shadowOf(Looper.getMainLooper()).idleFor(550, TimeUnit.MILLISECONDS)
                drive {
                    kotlinx.coroutines.withTimeout(4000) {
                        while (getField<Boolean>(ocr, "ocrDoing")) kotlinx.coroutines.delay(10)
                    }
                }
                assertEquals(expected, ShadowToast.getTextOfLatestToast())
            }
        } finally {
            core.destroy()
            access.destroy()
        }
    }

    private fun overlays() = WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type == WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    @Test fun refreshFromWorkerAndCommandReplacesOnlyTheKeepAliveWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        PrefManager.keepAliveOverlay = true
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            val first = overlays().single()
            assertEquals(1, first.layoutParams.width)
            CoreService.refreshChildServices(app)
            assertSame(first, overlays().single())
            PrefManager.keepAliveOverlay = false
            thread { CoreService.refreshChildServices(app) }.join()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(overlays().isEmpty())
            PrefManager.keepAliveOverlay = true
            controller.get().onStartCommand(Intent(CoreService.ACTION_REFRESH_SETTINGS), 0, 2)
            assertNotSame(first, overlays().single())
            assertNull(shadowOf(app).nextStartedService)
            assertNull(shadowOf(app).nextStoppedService)
        } finally {
            controller.destroy()
        }
        CoreService.refreshChildServices(app)
        assertTrue(overlays().isEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun fastOffBeforeFirstLayoutDoesNotLeaveAnExtraWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            repeat(12) {
                PrefManager.keepAliveOverlay = true
                CoreService.refreshChildServices(app)
                assertEquals(1, overlays().size)
                PrefManager.keepAliveOverlay = false
                CoreService.refreshChildServices(app)
                assertTrue(overlays().isEmpty())
            }
        } finally {
            controller.destroy()
        }
    }

    @Test fun backTapIsOptInAndStaleCallbacksCannotStartOcr() {
        assertFalse(PrefManager.ocrBackTapTrigger)
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val service = children.filterIsInstance<BackTapOcrTriggerService>().single()
        fun detector() = getField<TapBackDetector?>(service, "detector")
        try {
            assertNull(detector())
            PrefManager.ocrBackTapTrigger = true
            CoreService.refreshChildServices(app)
            val active = requireNotNull(detector())
            val sensors = Shadow.extract<Sensors>(active)
            CoreService.refreshChildServices(app)
            assertSame(active, detector())
            assertEquals(1, sensors.starts)
            val trigger = getField<() -> Unit>(active, "onDoubleBackTap")
            trigger()
            val intent = requireNotNull(shadowOf(app).nextStartedService)
            assertEquals(IntentType.OCR.name, intent.getStringExtra("intentType"))
            assertFalse(intent.getBooleanExtra("manual", true))
            controller.get().onStartCommand(intent, 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(overlays().isEmpty())
            PrefManager.ocrBackTapTrigger = false
            repeat(2) { CoreService.refreshChildServices(app) }
            assertEquals(1, sensors.stops)
            assertNull(detector())
            trigger()
            assertNull(shadowOf(app).nextStartedService)
        } finally {
            controller.destroy()
        }
    }

    @Test fun screenOffSuspendsSensorsAndWakeRespectsChanges() {
        PrefManager.ocrBackTapTrigger = true
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val service = children.filterIsInstance<BackTapOcrTriggerService>().single()
        fun detector() = getField<TapBackDetector?>(service, "detector")
        fun screen(action: String) {
            app.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            val old = requireNotNull(detector())
            screen(Intent.ACTION_SCREEN_OFF)
            assertNull(detector())
            service.refreshTrigger()
            assertNull(detector())
            assertFalse(old.isStarted())
            screen(Intent.ACTION_SCREEN_ON)
            assertNotSame(old, requireNotNull(detector()))
            screen(Intent.ACTION_SCREEN_OFF)
            PrefManager.ocrBackTapTrigger = false
            screen(Intent.ACTION_SCREEN_ON)
            assertNull(detector())
        } finally {
            controller.destroy()
        }
    }

    @Test fun manualOcrExplainsDiscardedRulesButAutomaticCaptureStaysSilent() {
        val service = OcrService()
        PrefManager.ocrShowAnimation = false
        for ((code, label) in listOf(
            BillService.CODE_RULE_IGNORED to R.string.rule_test_ignored_named,
            BillService.CODE_RULE_DISABLED to R.string.rule_test_disabled_named,
        )) {
            val result = ResultModel<BillResultModel>(code, "示例规则")
            val before = ShadowToast.shownToastCount()
            service.showNoBillResult(app, result, manual = false)
            assertEquals(before, ShadowToast.shownToastCount())
            service.showNoBillResult(app, result, manual = true)
            assertEquals(app.getString(label, result.msg), ShadowToast.getTextOfLatestToast())
        }
        service.showNoBillResult(app, ResultModel.error(404, "arbitrary body"), manual = true)
        assertEquals(app.getString(R.string.ocr_no_bill), ShadowToast.getTextOfLatestToast())
    }

    @Test fun ruleTrialUsesPlainDataWhenTheApplicableVisionSwitchIsOff() {
        val item = AppDataModel().apply { type = DataType.OCR; data = "test text"; image = "test image" }
        PrefManager.aiBillRecognition = true
        PrefManager.aiVisionRecognition = true
        PrefManager.featureAiAvailable = false
        assertEquals(item.data, item.ruleTestInput())
        PrefManager.featureAiAvailable = true
        assertEquals(item.image, item.ruleTestInput())
        PrefManager.aiBillRecognition = false
        assertEquals(item.data, item.ruleTestInput())
        item.type = DataType.NOTICE
        assertEquals(item.image, item.ruleTestInput())
        PrefManager.aiVisionRecognition = false
        assertEquals(item.data, item.ruleTestInput())
    }

    @Test fun disabledAiCannotSwitchOcrToVision() {
        PrefManager.aiVisionRecognition = true
        PrefManager.aiBillRecognition = true
        PrefManager.featureAiAvailable = false
        assertFalse(OcrService.visionEnabled())
        PrefManager.featureAiAvailable = true
        PrefManager.aiBillRecognition = false
        assertFalse(OcrService.visionEnabled())
        PrefManager.aiBillRecognition = true
        assertTrue(OcrService.visionEnabled())
    }

    @Test fun exhaustedRecognitionBudgetSelectsLocalOcrUntilReset() {
        PrefManager.featureAiAvailable = true
        PrefManager.aiBillRecognition = true
        PrefManager.aiVisionRecognition = true
        val profile = AiModelProfile("ocr", "识图", AiProtocol.OPENAI_CHAT, "https://example.org", "model",
            AiBudgetConfig(inputPricePerMillion = 10.0, period = AiBudgetPeriod.WEEKLY, limitAmount = 1.0,
                pauseBackgroundOnLimit = true))
        PrefManager.saveAiProfile(profile, "")
        assertTrue(OcrService.visionEnabled())
        AiUsageLedger.record(profile, TokenUsage(100_000))
        assertFalse(OcrService.visionEnabled())
        assertTrue(PrefManager.aiVisionRecognition)
        AiUsageLedger.reset(profile)
        assertTrue(OcrService.visionEnabled())
    }

    @Test fun permissionFailureDoesNotLatchCaptureAndHiddenSuccessStillCompletes() {
        val controller = Robolectric.buildService(CoreService::class.java).create()
        try {
            val children = getField<List<Any>>(controller.get(), "services")
            val ocr = children.filterIsInstance<OcrService>().single()
            repeat(2) {
                val request = Intent().putExtra("intentType", IntentType.OCR.name).putExtra("manual", true)
                ocr.onStartCommand(request, 0, 1)
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(getField<Boolean>(ocr, "ocrDoing"))
                assertNull(shadowOf(app).nextStartedActivity)
                assertEquals(app.getString(R.string.ocr_error_accessibility_not_ready), ShadowToast.getTextOfLatestToast())
            }
            val views = net.ankio.auto.service.ocr.OcrViews()
            var count = 0
            for (allowed in listOf(false, true)) {
                ShadowSettings.setCanDrawOverlays(allowed)
                PrefManager.ocrShowAnimation = !allowed
                views.showError(app, "automatic failure")
                assertNotEquals("automatic failure", ShadowToast.getTextOfLatestToast())
                views.showError(app, "manual failure $allowed", manual = true)
                assertEquals("manual failure $allowed", ShadowToast.getTextOfLatestToast())
                views.showSuccess(app, "success") { count++ }
                assertNull(getField<Any?>(views, "host"))
            }
            assertEquals(2, count)
            views.destroy()
        } finally {
            controller.destroy()
        }
    }

    @Test fun resultAnimationIsReplacedOnReentryAndDestroyDetachesWindow() {
        ShadowSettings.setCanDrawOverlays(true)
        PrefManager.ocrShowAnimation = true
        val views = net.ankio.auto.service.ocr.OcrViews()
        views.showError(app, "first")
        views.dismiss()
        views.show(app, "next")
        assertFalse(getField<Boolean>(views, "dismissing"))
        assertNull(getField<Any?>(views, "timeoutJob"))
        assertNotNull(getField<Any?>(views, "host"))
        views.destroy()
        assertNull(getField<Any?>(views, "host"))
        assertTrue(overlays().isEmpty())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun topPackageTimeoutAndServiceCancellationBothUnlockOcr() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = Robolectric.buildService(CoreService::class.java).create()
        val access = Robolectric.buildService(SelectToSpeakService::class.java).create()
        val children = getField<List<Any>>(controller.get(), "services")
        val ocr = children.filterIsInstance<OcrService>().single()
        var destroyed = false
        try {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                SelectToSpeakService::class.java, "instance", access.get()
            )
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                "${app.packageName}/${SelectToSpeakService::class.java.name}")
            val request = Intent().putExtra("intentType", IntentType.OCR.name)
            PrefManager.aiBillRecognition = false
            ocr.onStartCommand(request, 0, 0)
            runCurrent()
            assertTrue(getField<Boolean>(ocr, "ocrDoing"))
            advanceTimeBy(11_000)
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
            PrefManager.aiBillRecognition = true
            PrefManager.ocrShowAnimation = false
            ocr.onStartCommand(Intent(request).putExtra("manual", true), 0, 1)
            advanceTimeBy(1000)
            assertTrue(getField<Boolean>(ocr, "ocrDoing"))
            advanceTimeBy(10_000)
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
            assertEquals(app.getString(R.string.ocr_error_no_foreground_app), ShadowToast.getTextOfLatestToast())
            ocr.onStartCommand(request, 0, 2)
            advanceTimeBy(1000)
            assertTrue(getField<Boolean>(ocr, "ocrDoing"))
            controller.destroy()
            destroyed = true
            runCurrent()
            assertFalse(getField<Boolean>(ocr, "ocrDoing"))
        } finally {
            if (!destroyed) controller.destroy()
            access.destroy()
            Dispatchers.resetMain()
        }
    }
}
