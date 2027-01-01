/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.content.ComponentName
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import net.ankio.auto.service.NotificationService
import net.ankio.auto.service.YiMuSentinelCoordinator
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AppSettings
import net.ankio.theme.AutoTheme
import net.ankio.theme.ThemeMode
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "zh-rCN-w320dp-h680dp")
class AgentAttachmentPickerTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()
    private var added = emptyList<ContextRef>()
    private var dismissed = false
    private val launches = mutableListOf<ActivityResultContract<*, *>>()
    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                launches.add(contract)
                if (contract is ActivityResultContracts.RequestPermission) {
                    assertEquals(Manifest.permission.READ_SMS, input)
                }
                dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
            }
        }
    }

    private fun show(slots: Int = 2, images: Int = 2, mode: ThemeMode = ThemeMode.LIGHT) {
        val scenes = listOf(ContextRef.text(RefKind.SCENE, "本月收支", "合成场景"))
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                AutoTheme(appSettings = AppSettings(mode, keyColor = 0)) {
                    AgentAttachmentPicker(scenes, slots, images, { added = it }, { dismissed = true })
                }
            }
        }
    }

    private fun node(tag: String) = compose.onNodeWithTag("agent:picker:$tag")
    private fun await(tag: String) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithTag("agent:picker:$tag").fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun narrowSheetUsesSystemContractsAndOnlyRequestsSmsAccessAfterTap() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_SMS)
        show()
        assertTrue(launches.isEmpty())
        node("image").performClick()
        node("file").performClick()
        assertTrue(launches[0] is ActivityResultContracts.PickMultipleVisualMedia)
        assertTrue(launches[1] is ActivityResultContracts.OpenDocument)
        node("notification").performScrollTo().performClick()
        node("permission").assertIsDisplayed()
        node("back").performClick()
        assertEquals(2, launches.size)
        node("sms").performScrollTo().performClick()
        assertTrue(launches.last() is ActivityResultContracts.RequestPermission)
        node("permission").assertIsDisplayed()
        node("settings").assertHasClickAction()
        node("back").performClick()
        assertTrue(added.isEmpty())
        node("scene:0").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(RefKind.SCENE, added.single().kind)
        assertEquals("合成场景", added.single().text)
    }

    @Test @Config(qualifiers = "en-w390dp-h800dp")
    fun singleRemainingSlotUsesSinglePhotoContractAndCancelDoesNotAdd() {
        show(slots = 1, images = 4, mode = ThemeMode.DARK)
        node("image").performClick()
        assertTrue(launches.single() is ActivityResultContracts.PickVisualMedia)
        node("close").performClick()
        assertTrue(dismissed && added.isEmpty())
    }

    @Test fun inboxReadIsOptInAndSearchOnlyUsesMaskedDeviceRows() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        val provider = PickerProvider("sms", listOf(
            arrayOf<Any>(42L, "13812345678", 50L, "车票 8 元 验证码 685312"),
            arrayOf<Any>(43L, "10086", 20L, "余额提醒"),
        ))
        show()
        assertEquals(null, provider.requested)
        node("sms").performClick()
        await("row:sms:42")
        assertTrue(launches.isEmpty())
        assertEquals(Telephony.Sms.Inbox.CONTENT_URI, provider.requested)
        assertEquals("date DESC", provider.sort)
        assertTrue(provider.cursor.isClosed)
        compose.onAllNodesWithText("685312", substring = true).assertCountEquals(0)
        node("row:sms:42").performClick()
        compose.field("agent:picker:search").performTextReplacement("余额")
        node("row:sms:42").assertDoesNotExist()
        node("row:sms:43").performClick()
        node("add").performClick()
        assertEquals(2, added.size)
        assertTrue(added.all { it.kind == RefKind.SMS })
        assertTrue("车票" in added[0].text && "685312" !in added[0].text && "13812345678" !in added[0].title)
    }

    @Test fun notificationSearchPicksBothDismissedAndActiveRecords() {
        PrefManager.noForegroundService = true
        PrefManager.appWhiteList = mutableListOf()
        val service = Robolectric.buildService(NotificationService::class.java).create()
        val listener = service.get()
        val setting = "enabled_notification_listeners"
        val component = ComponentName(app, NotificationService::class.java)
        Settings.Secure.putString(app.contentResolver, setting, component.flattenToString())
        try {
            listener.onListenerConnected()
            fun notice(id: Int, title: String) = shadowOf(listener).addActiveNotification(
                "sample.pay", id, Notification.Builder(app, "demo").setContentTitle(title)
                    .setContentText("付款 $id 元").build()
            )
            val key = notice(1, "茶楼通知")
            listener.onNotificationPosted(listener.getActiveNotifications(arrayOf(key)).single())
            listener.cancelNotification(key)
            notice(2, "车票通知")
            show()
            node("notification").performClick()
            compose.waitUntil(8000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText("茶楼通知").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("茶楼通知").performClick()
            compose.field("agent:picker:search").performTextReplacement("车票")
            compose.onNodeWithText("茶楼通知").assertDoesNotExist()
            compose.onNodeWithText("车票通知").performClick()
            node("add").performClick()
            assertEquals(listOf("付款 1 元", "付款 2 元"), added.map { it.text })
            assertTrue(added.all { it.kind == RefKind.NOTIFICATION })
        } finally {
            service.destroy()
            Settings.Secure.putString(app.contentResolver, setting, "")
        }
    }

    @Test fun rawSearchAndFiltersPreserveOrderedSelectionAndExactAppDataIds() {
        val ids = drive {
            listOf("午餐 12 元 13812345678", "地铁 3 元", "午餐 25 元").mapIndexed { i, body ->
                db.dataDao().insert(AppDataModel().apply {
                    data = body
                    app = "test.source"
                    type = if (i == 1) DataType.OCR else DataType.NOTICE
                    match = i == 1
                    image = "not-for-the-assistant"
                })
            }
        }
        show(images = 0)
        node("image").assertIsNotEnabled()
        node("raw").performScrollTo().performClick()
        node("add").assertIsNotEnabled()
        await("row:raw:${ids[2]}")
        node("row:raw:${ids[2]}").performClick()
        node("filter:matched").assertIsDisplayed().performClick()
        await("row:raw:${ids[1]}")
        node("row:raw:${ids[2]}").assertDoesNotExist()
        node("row:raw:${ids[1]}").performClick()
        node("filter:all").assertIsDisplayed().performClick()
        compose.field("agent:picker:search").performTextReplacement("12 元")
        await("row:raw:${ids[0]}")
        compose.onAllNodesWithText("13812345678", substring = true).assertCountEquals(0)
        node("row:raw:${ids[0]}").assertIsNotEnabled()
        compose.field("agent:picker:search").performTextReplacement("地铁")
        await("row:raw:${ids[1]}")
        node("row:raw:${ids[1]}").assertIsOn().performClick()
        compose.field("agent:picker:search").performTextReplacement("12 元")
        await("row:raw:${ids[0]}")
        node("row:raw:${ids[0]}").performClick()
        assertTrue(added.isEmpty())
        node("add").performClick()
        assertEquals(listOf(ids[2], ids[0]), added.map { it.source.substringAfter("appDataId=").substringBefore(' ').toLong() })
        assertTrue(added.all { it.kind == RefKind.RAW && "午餐" in it.text && "13812345678" !in it.text &&
            "not-for-the-assistant" !in it.text })
    }

    @Test fun billPickerCombinesPendingLocalAndCurrentYiMuReviewWithoutWriting() {
        PrefManager.bookApp = YiMuSentinelCoordinator.PACKAGE
        drive {
            db.billInfoDao().insert(BillInfoModel(id = 51, appDataId = 15, state = BillState.Wait2Edit,
                money = 17.0, shopName = "茶楼", time = 500L))
            db.externalBillDao().insert(ExternalBillModel(id = 19, source = "yimu_mcp", remoteId = "Y-22",
                time = 400L, money = 12.0, type = "expense", remark = "交通", reviewState = "pending",
                syncedAt = PrefManager.yimuEndpointChangedAt + 1))
        }
        show()
        node("bill").performScrollTo().performClick()
        node("filter:waiting").assertIsDisplayed().performClick()
        await("row:bill:51")
        node("row:bill:51").performClick()
        node("filter:review").assertIsDisplayed().performClick()
        await("row:yimu:19")
        node("row:bill:51").assertDoesNotExist()
        node("row:yimu:19").performClick()
        node("add").assertIsDisplayed().performClick()
        assertEquals(2, added.size)
        assertTrue("localBillId=51" in added[0].source && "appDataId=15" in added[0].source)
        assertTrue("remoteBillId=Y-22" in added[1].source && "交通" in added[1].text)
        drive {
            assertEquals(BillState.Wait2Edit, db.billInfoDao().queryId(51)?.state)
            assertEquals("pending", db.externalBillDao().byId(19)?.reviewState)
        }
    }
}
