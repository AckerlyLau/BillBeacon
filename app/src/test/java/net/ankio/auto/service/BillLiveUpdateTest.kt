package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Looper
import androidx.core.app.NotificationCompat
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.screen.common.CategoryIconResolver
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager

/** Robolectric 4.16 未提供提升授权开关。仅替换系统授权查询，通知由 Android 框架构建。 */
@Implements(NotificationManager::class, minSdk = 36)
class PromotionManager : ShadowNotificationManager() {
    companion object {
        var allowed = true
    }
    @Implementation fun canPostPromotedNotifications(): Boolean = allowed
}

@RunWith(RobolectricTestRunner::class)
// 同时保留 Android 16 基线和测试运行器支持的最新框架，覆盖两代提升请求接口。
@Config(sdk = [36, Config.NEWEST_SDK], application = TestApp::class, qualifiers = "zh-rCN", shadows = [PromotionManager::class])
class BillLiveUpdateTest : AppServerTestBase() {
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val bill = BillInfoModel(type = BillType.Expend, money = 25.0, cateName = "餐饮",
        shopName = "示例商户", remark = "私密备注", accountNameFrom = "私密账户")

    @Before fun enable() {
        PromotionManager.allowed = true
        PrefManager.billLiveUpdate = true
    }

    private fun notice(id: Int) = manager.activeNotifications.single { it.id == id }.notification
    private fun ids() = manager.activeNotifications.map { it.id }.toSet()

    private fun checkLive(id: Int, chip: String): Notification {
        val n = notice(id)
        assertEquals("bill-live", n.channelId)
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(0, n.flags and Notification.FLAG_AUTO_CANCEL)
        assertEquals(0xFF50559E.toInt(), n.color)
        // 36.0 的系统镜像按旧版彩色通知判断资格，36.1 起可直接核对实时更新契约。
        assertTrue(NotificationCompat.isRequestPromotedOngoing(n))
        assertFalse(n.extras.getBoolean(Notification.EXTRA_COLORIZED))
        assertEquals(0, n.flags and Notification.FLAG_GROUP_SUMMARY)
        assertFalse(n.extras.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank())
        assertFalse(n.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank())
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            assertTrue(n.isRequestPromotedOngoing)
            assertTrue(n.hasPromotableCharacteristics())
        }
        assertEquals(chip, n.shortCriticalText)
        assertEquals(if (id == 7204) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE, n.visibility)
        assertTrue(n.contentIntent.isImmutable)
        val open = shadowOf(n.contentIntent).savedIntent
        assertNull(open.extras)
        assertNull(open.data)
        assertEquals(HomeActivity::class.java.name, open.component!!.className)
        assertEquals(if (id == 7201) 10_000L else 0L, n.timeoutAfter)
        return n
    }

    @Test fun silentChannelAndMinimalSignedAmounts() {
        BillNotification.showResult(app, bill)
        val first = checkLive(7201, "-¥25")
        assertEquals("餐饮 · -¥25.00", first.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("私密账户 · 示例商户", first.extras.getString(Notification.EXTRA_TEXT))
        val channel = manager.getNotificationChannel("bill-live")
        assertEquals("记账实时更新", channel.name)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        for ((type, value, expected) in listOf(
            Triple(BillType.Expend, 25.50, "-¥25.50"),
            Triple(BillType.Income, 680.0, "+¥680"),
            Triple(BillType.IncomeRefund, 0.01, "+¥0.01"),
            Triple(BillType.Transfer, 100.0, "¥100"),
        )) {
            BillNotification.showResult(app, bill.copy(type = type, money = value))
            checkLive(7201, expected)
        }
        PrefManager.yimuMcpToken = "synthetic-test-marker"
        BillNotification.showResult(app, bill.copy(currency = "USD", money = 12.5, cateName = "synthetic-test-marker"))
        val foreign = checkLive(7201, "-$12.50")
        assertFalse(foreign.extras.getString(Notification.EXTRA_TITLE).orEmpty().contains("synthetic-test-marker"))
        assertFalse(foreign.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("synthetic-test-marker"))
    }

    @Test fun debtResultsUseTheAccountAndNeverFallBackToTheCounterparty() {
        fun body(type: BillType, from: String, to: String, chip: String): String? {
            BillNotification.showResult(app, bill.copy(
                type = type, accountNameFrom = from, accountNameTo = to, shopName = "",
            ))
            return checkLive(7201, chip).extras.getString(Notification.EXTRA_TEXT)
        }
        assertEquals("收款钱包", body(BillType.Income, "收款钱包", "", "+¥25"))
        for (type in listOf(BillType.IncomeLending, BillType.IncomeRepayment)) {
            assertEquals("收款钱包", body(type, "示例甲", "收款钱包", "+¥25"))
            assertEquals(app.getString(R.string.bill_result_title), body(type, "示例甲", "", "+¥25"))
            assertEquals(app.getString(R.string.bill_result_title), body(type, "示例甲", "Bearer sample", "+¥25"))
        }
        for (type in listOf(BillType.ExpendLending, BillType.ExpendRepayment)) {
            assertEquals("付款钱包", body(type, "付款钱包", "示例乙", "-¥25"))
        }
    }

    @Test fun onlyAuthorizedReminderActionsDismissTheirOwnNotification() {
        BillNotification.showReview(app, duplicate = true)
        checkLive(7203, "疑重复")
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "Bearer synthetic-test-marker")
        BillNotification.showResult(app, bill)
        val blocked = checkLive(7205, "同步失败")
        assertEquals(app.getString(R.string.buffer_submit_failed), blocked.extras.getString(Notification.EXTRA_TEXT))
        val actions = listOf(checkLive(7203, "待复核"), checkLive(7204, "待同步"), blocked)
            .map { it.actions.single().actionIntent }
        assertEquals(3, actions.distinct().size)
        val receiver = ComponentName(app, BillReminderDismissReceiver::class.java)
        assertFalse(app.packageManager.getReceiverInfo(receiver, 0).exported)
        for (action in actions) {
            assertTrue(action.isImmutable)
            val intent = shadowOf(action).savedIntent
            assertEquals(receiver, intent.component)
            assertEquals(setOf("notification_id"), intent.extras!!.keySet())
        }
        val valid = shadowOf(actions[0]).savedIntent
        BillReminderDismissReceiver().apply {
            onReceive(app, Intent(valid).setAction("invalid"))
            onReceive(app, Intent(valid).putExtra("notification_id", 7201))
            onReceive(app, Intent(valid).putExtra("notification_id", -1))
        }
        assertEquals(setOf(7201, 7203, 7204, 7205), ids())
        actions[1].send()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(setOf(7201, 7203, 7205), ids())
        actions[0].send()
        actions[2].send()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(setOf(7201), ids())
    }

    @Test @Config(qualifiers = "en-rUS")
    fun localizedReminderChips() {
        BillNotification.showReview(app, duplicate = true)
        checkLive(7203, "Duplicate")
        BillNotification.showReview(app, duplicate = false)
        checkLive(7203, "Review")
        BillNotification.showPendingUriSync(app)
        checkLive(7204, "Sync")
        BillNotification.showSyncFailed(app, "Offline")
        checkLive(7205, "Failed")
    }

    private fun checkFallback() {
        BillNotification.showResult(app, bill)
        BillNotification.showReview(app, duplicate = true)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "Offline")
        for (id in listOf(7201, 7203, 7204, 7205)) {
            val n = notice(id)
            assertEquals(if (id == 7201) "bill-result" else "bill-attention", n.channelId)
            assertEquals(0, n.flags and Notification.FLAG_ONGOING_EVENT)
            assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertEquals(0xFF50559E.toInt(), n.color)
            assertFalse(n.extras.getBoolean(Notification.EXTRA_COLORIZED))
            assertFalse(NotificationCompat.isRequestPromotedOngoing(n))
            assertEquals(0L, n.timeoutAfter)
            assertNull(n.shortCriticalText)
            assertTrue(n.actions.isNullOrEmpty())
        }
    }

    @Test fun noPromotionWithoutBothOptInAndSystemGrant() {
        PrefManager.billLiveUpdate = false
        checkFallback()
        assertEquals(R.string.bill_live_enable_first, BillNotification.testLiveUpdate(app))
        PrefManager.billLiveUpdate = true
        PromotionManager.allowed = false
        checkFallback()
        assertEquals(R.string.bill_live_permission_required, BillNotification.testLiveUpdate(app))
        assertNull(manager.getNotificationChannel("bill-live"))
    }

    private fun checkDisabledChannel(importance: Int) {
        manager.createNotificationChannel(NotificationChannel("bill-live", "live", importance))
        checkFallback()
        assertEquals(importance, manager.getNotificationChannel("bill-live").importance)
        assertEquals(R.string.bill_live_channel_blocked, BillNotification.scheduleTestLiveUpdate(app))
        assertEquals(R.string.bill_live_channel_blocked, BillNotification.testLiveUpdate(app))
    }

    @Test fun blockedChannelFallsBack() = checkDisabledChannel(NotificationManager.IMPORTANCE_NONE)
    @Test fun minimizedChannelFallsBack() = checkDisabledChannel(NotificationManager.IMPORTANCE_MIN)

    @Test fun previewUsesResultPathAndRespectsNotificationSwitches() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertEquals(R.string.bill_live_notifications_disabled, BillNotification.testLiveUpdate(app))
        shadowOf(manager).setNotificationsEnabled(true)
        PrefManager.billResultNotification = false
        assertEquals(R.string.bill_live_result_disabled, BillNotification.testLiveUpdate(app))
        assertTrue(ids().isEmpty())
        PrefManager.billResultNotification = true
        PrefManager.baseCurrency = "USD"
        assertNull(BillNotification.testLiveUpdate(app))
        val n = checkLive(7201, "-¥18")
        assertEquals("餐饮 - 午餐 · -¥18.00", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("招商银行 · 北岸咖啡", n.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(n.extras.getString(Notification.EXTRA_SUB_TEXT).orEmpty().matches(Regex("""日常账本 · \d{2}:\d{2}""")))
        assertEquals(CategoryIconResolver.resolveByName("餐饮 - 午餐", BillType.Expend), n.getLargeIcon().resId)
    }

    @Test fun homeConsumesResultAndFailureWithoutDismissingPendingUriWork() {
        BillNotification.showResult(app, bill)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "离线")
        fun tap(id: Int) = Intent(shadowOf(notice(id).contentIntent).savedIntent)
        val home = Robolectric.buildActivity(HomeActivity::class.java)
        home.newIntent(tap(7201).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertEquals(setOf(7201, 7204, 7205), ids())
        home.newIntent(tap(7201))
        assertEquals(setOf(7204, 7205), ids())
        home.newIntent(tap(7205))
        assertEquals(setOf(7204), ids())
    }
}
