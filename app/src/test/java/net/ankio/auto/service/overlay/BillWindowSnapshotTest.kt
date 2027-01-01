/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.service.overlay

import android.os.CountDownTimer
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.ui.dialog.BottomSheetDialogBuilder
import net.ankio.auto.ui.screen.sheet.SheetButton
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.intent.BillInfoIntent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillWindowSnapshotTest : AppServerTestBase() {
    private lateinit var manager: BillWindowManager
    private val parent = BillInfoModel(money = 15.0, remark = "before")
    private val child = BillInfoModel(money = 15.0, state = BillState.Edited)

    @Before fun start() {
        ToastUtils.init(app)
        ShadowSettings.setCanDrawOverlays(true)
        PrefManager.floatTimeoutOff = 0
        PrefManager.floatTimeoutAction = "NO_ACCOUNT"
        PrefManager.confirmDeleteBill = true
        PrefManager.showDuplicatedPopup = false
        manager = BillWindowManager(InProcessBillOverlayHost)
        drive {
            parent.id = BillAPI.put(parent)
            child.groupId = parent.id
            child.id = BillAPI.put(child)
        }
    }

    @After fun stop() {
        manager.destroy()
        InProcessBillOverlayHost.destroy()
        ShadowSettings.setCanDrawOverlays(false)
    }

    private fun await(condition: () -> Boolean) = drive {
        withTimeout(5000) { while (!condition()) delay(10) }
    }

    private fun finished() = await { !ReflectionHelpers.getField<Boolean>(manager, "processing") }

    private val tip: FloatingTip
        get() = ReflectionHelpers.getField<Lazy<FloatingTip>>(manager, "floatingTip\$delegate").value

    private fun showUncertain(seconds: Int = 0) {
        PrefManager.manualSync = true
        PrefManager.showSuccessPopup = false
        PrefManager.floatTimeoutOff = seconds
        parent.setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
        drive { BillAPI.put(parent) }
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
    }

    private fun resolve(auto: Boolean): BillInfoIntent {
        val confirmed = parent.copy(flag = 0, auto = auto, shopName = "咖啡馆", cateName = "餐饮", remark = "confirmed")
        val source = child.copy(flag = BillInfoModel.FLAG_UNCERTAIN)
        drive {
            BillAPI.put(confirmed)
            db.billInfoDao().update(source)
        }
        return BillInfoIntent(source, "JsAPI", confirmed, resolvedUncertain = true)
    }

    private fun assertAutoSaved() {
        drive {
            withTimeout(5000) {
                while (BillAPI.get(parent.id)?.state != BillState.Edited) delay(10)
            }
        }
        finished()
        val saved = drive { BillAPI.get(parent.id)!! }
        assertTrue(saved.auto)
        assertFalse(saved.isUncertain())
        assertEquals("confirmed", saved.remark)
        assertEquals(listOf(child.id), drive { BillAPI.getBillByGroup(parent.id) }.map { it.id })
        assertNull(ReflectionHelpers.getField<Any?>(manager, "displayed"))
        assertNull(ReflectionHelpers.getField<Any?>(manager, "resolutionWatcher"))
    }

    private fun requestDeletion(): SheetButton {
        manager.handleBillIntent(BillInfoIntent(parent.copy(remark = "outdated"), "JsAPI"))
        await { ReflectionHelpers.getField<Any?>(manager, "deleteDialog") != null }
        val dialog = ReflectionHelpers.getField<BottomSheetDialogBuilder>(manager, "deleteDialog")
        return ReflectionHelpers.callInstanceMethod(dialog, "getPositive")
    }

    @Test fun uncertainBillSurvivesAutoRecordAndInstantTimeoutEvenWithAStaleAutoFlag() {
        PrefManager.floatTimeoutAction = "AUTO_ACCOUNT"
        PrefManager.manualSync = true
        parent.setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
        parent.auto = true
        drive { BillAPI.put(parent) }
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
        finished()
        assertEquals(parent, drive { BillAPI.get(parent.id) })
    }

    @Test fun resolutionAfterTimeoutSavesTheLatestAutomaticDraft() {
        showUncertain()
        finished()
        assertEquals(parent, drive { BillAPI.get(parent.id) })
        val event = resolve(auto = true)
        manager.handleBillIntent(event.copy(parent = event.parent!!.copy(remark = "stale")))
        manager.handleBillIntent(event)
        assertAutoSaved()
    }

    @Test fun resolutionAfterTimeoutShowsManualDraftOnce() {
        showUncertain()
        finished()
        PrefManager.floatTimeoutOff = 30
        val event = resolve(auto = false)
        manager.handleBillIntent(event)
        await { tip.isVisible() }
        val state = ReflectionHelpers.getField<FloatTipState>(tip, "state")
        assertFalse(state.model.uncertain)
        assertEquals("confirmed", state.model.remark)
        manager.handleBillIntent(event)
        assertSame(state, ReflectionHelpers.getField<FloatTipState>(tip, "state"))
        assertEquals(event.parent, drive { BillAPI.get(parent.id) })
    }

    @Test fun resolutionDuringTipSavesImmediatelyAndOldNoAccountTimerCannotDelete() {
        PrefManager.confirmDeleteBill = false
        PrefManager.keepAliveOverlay = true
        showUncertain(seconds = 30)
        await { tip.isVisible() }
        val timer = ReflectionHelpers.getField<CountDownTimer>(tip, "countDownTimer")
        val event = resolve(auto = true)
        manager.handleBillIntent(event.copy(parent = event.parent!!.copy(remark = "stale")))
        assertFalse(tip.isVisible())
        timer.onFinish()
        assertAutoSaved()
    }

    @Test fun manualResolutionDuringTipRestartsTimerAndRespectsTheStoredAutoSwitch() {
        PrefManager.confirmDeleteBill = false
        showUncertain(seconds = 30)
        await { tip.isVisible() }
        val timer = ReflectionHelpers.getField<CountDownTimer>(tip, "countDownTimer")
        val event = resolve(auto = false)
        manager.handleBillIntent(event.copy(parent = event.parent!!.copy(auto = true)))
        await { tip.isVisible() && !ReflectionHelpers.getField<FloatTipState>(tip, "state").model.uncertain }
        timer.onFinish()
        assertTrue(tip.isVisible())
        assertNull(ReflectionHelpers.getField<Any?>(manager, "resolutionWatcher"))
        assertEquals(event.parent, drive { BillAPI.get(parent.id) })
    }

    @Test fun resolutionQueuedBehindAnEditorUsesTheMergedParent() {
        PrefManager.floatTimeoutAction = "POP_EDIT_WINDOW"
        val first = BillInfoModel(money = 2.0, flag = BillInfoModel.FLAG_UNCERTAIN)
        first.id = drive { BillAPI.put(first) }
        manager.handleBillIntent(BillInfoIntent(first, "JsAPI"))
        await { ReflectionHelpers.getField<Any?>(manager, "currentDialog") != null }
        val dialog = ReflectionHelpers.getField<BillEditorDialog>(manager, "currentDialog")
        showUncertain()
        manager.handleBillIntent(resolve(auto = true))
        dialog.cancel()
        assertAutoSaved()
        assertEquals(first, drive { BillAPI.get(first.id) })
    }

    @Test fun queuedUncertainIntentCannotDeleteAConfirmationThatCommittedBeforeDequeue() {
        PrefManager.manualSync = true
        PrefManager.showSuccessPopup = false
        PrefManager.confirmDeleteBill = false
        val old = BillInfoIntent(parent.copy(flag = BillInfoModel.FLAG_UNCERTAIN), "JsAPI")
        val event = resolve(auto = true)
        // 合并事务已经完成，主线程先收到旧通知。旧 NO_ACCOUNT 超时不能作用到新快照。
        manager.handleBillIntent(old)
        finished()
        assertEquals(event.parent, drive { BillAPI.get(parent.id) })
        manager.handleBillIntent(event)
        assertAutoSaved()
    }

    @Test fun confirmedLocalSourceRefreshesTheOpenUncertainEditorInPlace() {
        PrefManager.floatTimeoutAction = "POP_EDIT_WINDOW"
        parent.setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
        drive { BillAPI.put(parent) }
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
        await { ReflectionHelpers.getField<Any?>(manager, "currentDialog") != null }
        val dialog = ReflectionHelpers.getField<BillEditorDialog>(manager, "currentDialog")
        val event = resolve(auto = true)
        val confirmed = requireNotNull(event.parent)
        manager.handleBillIntent(event)
        await { ReflectionHelpers.getField<BillInfoModel?>(dialog, "original") == confirmed }
        assertEquals(dialog, ReflectionHelpers.getField<BillEditorDialog>(manager, "currentDialog"))
        assertNull(ReflectionHelpers.getField<Any?>(manager, "resolutionWatcher"))
        assertEquals(confirmed, drive { BillAPI.get(parent.id) })
    }

    @Test fun uncertainEditorDismissesWhenAnIncomingMirrorResolvesTheParent() {
        PrefManager.floatTimeoutAction = "POP_EDIT_WINDOW"
        parent.setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
        drive { BillAPI.put(parent) }
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
        await { ReflectionHelpers.getField<Any?>(manager, "currentDialog") != null }
        val resolved = parent.copy(state = BillState.Synced, flag = 0)
        drive { BillAPI.put(resolved) }
        finished()
        assertNull(ReflectionHelpers.getField<Any?>(manager, "currentDialog"))
        assertEquals(resolved, drive { BillAPI.get(parent.id) })
    }

    @Test fun refreshedRoomGroupDeletesOnlyWhenUnchanged() {
        requestDeletion().onClick()
        finished()
        assertNull(drive { BillAPI.get(parent.id) })
        assertNull(drive { BillAPI.get(child.id) })
    }

    @Test fun confirmingAnOldWindowCannotDeleteASyncedGroup() {
        val confirm = requestDeletion()
        drive { db.billInfoDao().updateStatus(parent.id, BillState.Synced) }
        confirm.onClick()
        finished()
        assertEquals(BillState.Synced, drive { BillAPI.get(parent.id) }?.state)
        assertEquals(BillState.Synced, drive { BillAPI.get(child.id) }?.state)
        assertEquals(app.getString(R.string.bill_window_changed), ShadowToast.getTextOfLatestToast())
    }

    @Test fun lateMergeDoesNotEnlargeAnOpenConfirmation() {
        val confirm = requestDeletion()
        val added = child.copy(id = 0, channel = "new")
        added.id = drive { BillAPI.put(added) }
        manager.handleBillIntent(BillInfoIntent(added, "JsAPI", parent))
        confirm.onClick()
        finished()
        assertEquals(listOf(child.id, added.id), drive { BillAPI.getBillByGroup(parent.id) }.map { it.id }.sorted())
        assertEquals(parent, drive { BillAPI.get(parent.id) })
    }

    @Test fun editorCancelAlsoChecksExistingChildContentsWithoutExtraConfirmation() {
        PrefManager.confirmDeleteBill = false
        PrefManager.floatTimeoutAction = "POP_EDIT_WINDOW"
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
        await { ReflectionHelpers.getField<Any?>(manager, "currentDialog") != null }
        val editor = ReflectionHelpers.getField<BillEditorDialog>(manager, "currentDialog")
        drive { BillAPI.put(child.copy(remark = "after")) }
        editor.cancel()
        finished()
        assertEquals(parent, drive { BillAPI.get(parent.id) })
        assertEquals("after", drive { BillAPI.get(child.id) }?.remark)
    }

    @Test fun failedAttachmentNeverTriggersTheNoAccountTimeout() {
        PrefManager.floatTimeoutOff = 3
        PrefManager.confirmDeleteBill = false
        val windows = requireNotNull(app.getSystemService(WindowManager::class.java))
        val denied = object : WindowManager by windows {
            override fun addView(view: View, params: ViewGroup.LayoutParams) {
                throw WindowManager.BadTokenException()
            }
        }
        val tip = FloatingTip(app, denied)
        val events = mutableListOf<FloatingTip.Event>()
        tip.show(parent, events::add)
        assertEquals(listOf(FloatingTip.Event.Failed), events)
        assertFalse(tip.isVisible())
        ReflectionHelpers.setField(manager, "floatingTip\$delegate", lazyOf(tip))
        manager.handleBillIntent(BillInfoIntent(parent, "JsAPI"))
        finished()
        assertEquals(parent, drive { BillAPI.get(parent.id) })
        assertEquals(child, drive { BillAPI.get(child.id) })
    }
}
