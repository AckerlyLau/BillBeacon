package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.service.overlay.InProcessBillOverlayHost
import net.ankio.auto.service.overlay.BillOverlayHost
import net.ankio.auto.service.overlay.BillWindowManager
import net.ankio.auto.service.overlay.OverlayHostContext
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.BillTool
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.analysis.BillMerger
import org.ezbook.server.analysis.BillService
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.intent.BillInfoIntent
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillDispatchTest : AppServerTestBase() {
    private val overlay = OverlayService()

    @Before fun setup() {
        PrefManager.manualSync = true
        PrefManager.showSuccessPopup = false
        app.registerBillDispatcher()
    }

    @After fun cleanup() {
        BillService.inProcessIntentHandler = null
        BillService.reconcileUncertain = null
        overlay.onDestroy()
        InProcessBillOverlayHost.destroy()
    }

    private fun startOverlay() {
        overlay.onCreate(Robolectric.buildService(CoreService::class.java).get())
    }

    private fun autoBill(): BillInfoIntent {
        val bill = BillInfoModel(auto = true, money = 9.5, state = BillState.Wait2Edit)
        bill.id = runBlocking { BillAPI.put(bill) }
        return BillInfoIntent(bill, "JsAPI")
    }

    private fun assertSaved(intent: BillInfoIntent, viaService: Boolean) {
        drive {
            withTimeout(5000) {
                while (BillAPI.get(intent.billInfoModel.id)?.state != BillState.Edited) delay(10)
            }
        }
        val manager = ReflectionHelpers.getField<Lazy<*>>(overlay, "billWindowManagerLazy")
        assertEquals(viaService, manager.isInitialized())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    private fun dispatch(viaService: Boolean) {
        val intent = autoBill()
        assertTrue(BillService.inProcessIntentHandler!!.invoke(intent))
        assertSaved(intent, viaService)
    }

    @Test fun backgroundAutoBillPostsResultAfterMcpReceiptWithPopupsOff() {
        PrefManager.manualSync = false
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.autoGroup = false
        val server = LedgerTestServer(license)
        server.reply = """{"success":true,"bill_id":"R80"}"""
        val manager = app.getSystemService(NotificationManager::class.java)
        BillNotification.showReview(app, duplicate = false)
        val intent = autoBill()
        assertTrue(BillService.inProcessIntentHandler!!.invoke(intent))
        drive {
            withTimeout(5000) {
                while (manager.activeNotifications.none { it.id == 7201 }) delay(10)
            }
            assertEquals(BillState.Synced, BillAPI.get(intent.billInfoModel.id)?.state)
        }
        assertEquals(listOf("add_bill"), server.tools)
        assertEquals(setOf(7201, 7203), manager.activeNotifications.map { it.id }.toSet())
        val result = manager.activeNotifications.single { it.id == 7201 }.notification
        assertEquals("${app.getString(R.string.type_for_income)} · +¥9.50", result.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(app.getString(R.string.bill_result_title), result.extras.getString(Notification.EXTRA_TEXT))
        assertNull(ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun failedAutomaticSubmissionCanMergeButManualSaveLocksTheSameBill() {
        PrefManager.manualSync = false
        val server = LedgerTestServer(license)
        server.reply = """{"success":false,"message":"拒绝操作"}"""
        val intent = autoBill()
        assertTrue(BillService.inProcessIntentHandler!!.invoke(intent))
        val id = intent.billInfoModel.id
        val failed = drive {
            withTimeout(5000) { while (BillAPI.get(id)?.syncError.isNullOrBlank()) delay(10) }
            BillAPI.get(id)!!
        }
        assertEquals(BillState.Edited, failed.state)
        assertFalse(BillMerger.isUserLocked(failed))
        PrefManager.manualSync = true
        val complete = kotlinx.coroutines.CompletableDeferred<Unit>()
        BillTool.saveBill(failed) { complete.complete(Unit) }
        drive {
            withTimeout(5000) { complete.await() }
            assertTrue(BillMerger.isUserLocked(BillAPI.get(id)!!))
        }
        assertEquals(listOf("add_bill"), server.tools)
    }

    @Test fun automaticSaveAndLaterMergedWechatUpdateOnlyTheExistingRemote() {
        PrefManager.manualSync = false
        PrefManager.showDuplicatedPopup = false
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuReviewMode = "suggest"
        assertEquals("standard", PrefManager.yimuAutoMergeLevel)
        val server = LedgerTestServer(license)
        val time = System.currentTimeMillis()
        fun rows(account: String) = """[{"bill_id":"R8","time":$time,"type":"expense","amount":8,"account":"$account"}]"""
        server.rows = rows("微信支付")
        server.reply = """{"success":true,"bill_id":"R8"}"""
        val sms = BillInfoModel(app = "com.android.phone", channel = "银行", time = time,
            money = 8.0, type = BillType.Expend, accountNameFrom = "银行(1234)", auto = true)
        sms.id = drive { BillAPI.put(sms) }
        val dispatch = BillService.inProcessIntentHandler!!
        assertTrue(dispatch(BillInfoIntent(sms, "JsAPI")))
        val parent = drive {
            withTimeout(5000) { while (BillAPI.get(sms.id)?.state != BillState.Synced) delay(10) }
            BillAPI.get(sms.id)!!
        }
        // 首次查重和迟到来源复核各自在真正写回前按 ID 复读一次原单。
        val guardedUpdate = listOf("query_bills", "query_bills", "update_bill")
        assertEquals(guardedUpdate, server.tools)
        server.rows = rows(parent.accountNameFrom)
        val child = parent.copy(id = 0, groupId = parent.id, app = "com.tencent.mm",
            shopName = "巷口豆浆", channel = "微信", accountNameFrom = "微信支付")
        child.id = drive { BillAPI.put(child) }
        assertTrue(dispatch(BillInfoIntent(child, "JsAPI", parent)))
        drive {
            withTimeout(5000) {
                while (db.externalBillDao().find("yimu_mcp", "R8")?.remark != child.shopName) delay(10)
            }
            assertEquals(listOf(parent.id), YiMuMcpAPI.linkedLocalBills("R8").map { it.id })
            assertTrue(YiMuMcpAPI.pendingReviews().isEmpty())
        }
        assertEquals(guardedUpdate + guardedUpdate, server.tools)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun foregroundServiceReceivesBillDirectly() {
        startOverlay()
        dispatch(viaService = true)
    }

    @Test fun coldOrDestroyedServiceFallsBackToProcessHost() {
        dispatch(viaService = false)
        startOverlay()
        overlay.onDestroy()
        dispatch(viaService = false)
    }

    @Test fun foregroundServiceDisabledBypassesEvenALiveService() {
        startOverlay()
        PrefManager.noForegroundService = true
        dispatch(viaService = false)
    }

    @Test fun queuedOffMainDispatchSurvivesServiceDestruction() {
        startOverlay()
        val intent = autoBill()
        val accepted = java.util.concurrent.FutureTask { OverlayService.dispatchInProcess(intent) }
        Thread(accepted).start()
        assertTrue(accepted.get())
        overlay.onDestroy()
        assertFalse(OverlayService.dispatchInProcess(intent))
        assertSaved(intent, viaService = false)
    }

    @Test fun destroyingServiceTransfersQueuedBillsAndMergedValues() {
        startOverlay()
        val first = autoBill()
        val second = autoBill()
        val send = BillService.inProcessIntentHandler!!
        assertTrue(send(first))
        assertTrue(send(second))
        assertTrue(send(BillInfoIntent(second.billInfoModel, "JsAPI", second.billInfoModel.copy(remark = "merged"))))
        PrefManager.noForegroundService = true
        overlay.onDestroy()
        drive {
            withTimeout(5000) {
                while (BillAPI.sync().size != 2) delay(10)
            }
            assertEquals("merged", BillAPI.get(second.billInfoModel.id)?.remark)
        }
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun serviceCommandUsesTheSameBillQueue() {
        startOverlay()
        val intent = autoBill()
        overlay.onStartCommand(intent.toIntent(), 0, 1)
        assertSaved(intent, viaService = true)
    }

    private fun resolvedEvent(parent: BillInfoModel): BillInfoIntent {
        val child = parent.copy(id = 0, groupId = parent.id, auto = false,
            flag = BillInfoModel.FLAG_UNCERTAIN, state = BillState.Edited)
        child.id = drive { db.billInfoDao().insert(child) }
        return BillInfoIntent(child, "JsAPI", parent, resolvedUncertain = true)
    }

    @Test fun resolutionSurvivesIntentRoundTripAndServiceDispatch() {
        startOverlay()
        val parent = autoBill()
        val event = resolvedEvent(parent.billInfoModel)
        assertEquals(event, BillInfoIntent.parse(event.toIntent()))
        val legacy = event.toIntent().apply { removeExtra("resolvedUncertain") }
        assertFalse(requireNotNull(BillInfoIntent.parse(legacy)).resolvedUncertain)
        overlay.onStartCommand(event.toIntent(), 0, 1)
        assertSaved(parent, viaService = true)
    }

    @Test fun startingOverlayTransfersResolutionBeforeItsSnapshotReturns() {
        PrefManager.noForegroundService = false
        val parent = autoBill()
        val event = resolvedEvent(parent.billInfoModel.copy(remark = "过期快照"))
        val service = Robolectric.buildService(CoreService::class.java).get()
        // 同一主线程轮次接管，旧进程宿主的 Room 回读尚未返回。
        assertTrue(BillService.inProcessIntentHandler!!.invoke(event))
        overlay.onCreate(service)
        assertSaved(parent, viaService = true)
        assertEquals(parent.billInfoModel.remark, drive { BillAPI.get(parent.billInfoModel.id) }?.remark)
    }

    @Test fun confirmedNoticeResolvesStoredDraftThroughTheInProcessPanelDispatcher() {
        PrefManager.autoGroup = true
        val draft = BillInfoModel(app = "sample.bank", money = 18.0, type = BillType.Expend,
            time = System.currentTimeMillis(), flag = BillInfoModel.FLAG_UNCERTAIN)
        val spec = LocalRuleSpec(name = "付款", app = "sample.pay", autoRecord = true, shopName = "早点铺",
            regex = "消费([0-9]+)", money = "$1")
        val result = drive {
            draft.id = BillAPI.put(draft)
            db.ruleDao().insert(RuleModel().apply {
                creator = "user"
                enabled = true
                autoRecord = spec.autoRecord
                app = spec.app
                type = spec.type
                name = spec.name
                systemRuleName = "local_payment"
                js = LocalRuleCompiler.compile(spec, systemRuleName)
                struct = LocalRuleCompiler.toStruct(spec, systemRuleName)
            })
            BillService(db).use {
                it.analyze(AnalysisParams(spec.app, spec.type, false, """{"text":"消费18"}"""), app).data!!
            }
        }
        assertTrue(result.resolvedUncertain)
        assertEquals(draft.id, result.parentInfoModel?.id)
        assertTrue(result.billInfoModel.isUncertain())
        assertSaved(BillInfoIntent(draft, "JsAPI"), viaService = false)
        assertEquals("早点铺", drive { BillAPI.get(draft.id) }?.shopName)
    }

    @Test fun uncertainSupplementDoesNotRequeueAnAlreadyConfirmedParent() {
        PrefManager.floatTimeoutOff = 0
        PrefManager.floatTimeoutAction = "NO_ACCOUNT"
        PrefManager.confirmDeleteBill = false
        val original = autoBill().billInfoModel
        val supplement = original.copy(id = 0, groupId = original.id, flag = BillInfoModel.FLAG_UNCERTAIN,
            state = BillState.Edited, auto = false)
        supplement.id = drive { db.billInfoDao().insert(supplement) }
        val event = BillInfoIntent(supplement, "JsAPI", original)
        assertTrue(BillService.inProcessIntentHandler!!.invoke(event))
        dispatch(viaService = false)
        assertEquals(original, drive { BillAPI.get(original.id) })
        assertEquals(supplement, drive { BillAPI.get(supplement.id) })
    }

    @Test fun failedEditorAndDeleteSheetsReleaseTheQueueForAutomaticBills() {
        PrefManager.floatTimeoutOff = 0
        PrefManager.confirmDeleteBill = true
        for (action in listOf("POP_EDIT_WINDOW", "NO_ACCOUNT")) {
            val host = object : BillOverlayHost {
                override val hostContext = OverlayHostContext(app).apply { markActive() }
                override fun launch(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
                    InProcessBillOverlayHost.launch(block)
            }
            val manager = BillWindowManager(host)
            host.hostContext.markDestroyed()
            PrefManager.floatTimeoutAction = action
            val first = autoBill().also { it.billInfoModel.auto = false }
            val second = autoBill()
            manager.handleBillIntent(first)
            manager.handleBillIntent(second)
            drive {
                withTimeout(5000) {
                    while (BillAPI.get(second.billInfoModel.id)?.state != BillState.Edited ||
                        ReflectionHelpers.getField<Boolean>(manager, "processing")) delay(10)
                }
                assertEquals(BillState.Wait2Edit, BillAPI.get(first.billInfoModel.id)?.state)
            }
            assertFalse(ReflectionHelpers.getField<Boolean>(manager, "processing"))
            manager.destroy()
        }
    }
}
