package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.bill.LedgerTestServer
import net.ankio.auto.ui.screen.bill.loadBuffer
import net.ankio.auto.ui.screen.common.CategoryIconResolver
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.TokenUsage
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.ezbook.server.runtime.CoreRuntime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillNotificationTest : AppServerTestBase() {
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val bill = BillInfoModel(type = BillType.Expend, money = 25.0, cateName = "餐饮",
        shopName = "私密商户", shopItem = "私密商品", accountNameFrom = "付款账户", accountNameTo = "收款账户",
        remark = "私密备注", tags = "私密标签")
    private fun ids() = manager.activeNotifications.map { it.id }.toSet()
    private fun notice(id: Int) = manager.activeNotifications.single { it.id == id }.notification
    private fun text(id: Int) = notice(id).extras.getString(Notification.EXTRA_TEXT)
    private fun title(id: Int) = notice(id).extras.getString(Notification.EXTRA_TITLE)
    private fun subText() = notice(7201).extras.getString(Notification.EXTRA_SUB_TEXT)

    @Test fun aiFailuresUpdateOnlyTheirProfileAndCategoryWithPrivateImmutableClicks() {
        PrefManager.billAttentionNotification = false
        PrefManager.billLiveUpdate = true
        for (id in listOf("first", "second")) {
            PrefManager.saveAiProfile(AiModelProfile(id, id, AiProtocol.OPENAI_CHAT, "https://example.org", "demo"), "")
        }
        BillNotification.showAiNotice(app, "first", "http_401")
        val authId = ids().single()
        BillNotification.showAiNotice(app, "first", "http_403")
        assertEquals(setOf(authId), ids())
        assertEquals(AiNotice.from("http_403").text(app), text(authId))
        BillNotification.showAiNotice(app, "second", "http_401")
        BillNotification.showAiNotice(app, "first", "http_500")
        BillNotification.showAiNotice(app, "first", "http_503")
        BillNotification.showAiNotice(app, "first", "quota_exceeded")
        assertEquals(4, ids().size)
        assertEquals(4, ids().map { notice(it).contentIntent }.distinct().size)
        assertTrue(ids().map { text(it) }.containsAll(listOf(
            AiNotice.from("http_503").text(app), AiNotice.from("quota_exceeded").text(app))))
        for (id in ids()) {
            val n = notice(id)
            assertEquals("ai-alerts", n.channelId)
            assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
            assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertFalse(NotificationCompat.isRequestPromotedOngoing(n))
            assertTrue(n.contentIntent.isImmutable)
            val click = shadowOf(n.contentIntent).savedIntent
            assertEquals(HomeActivity::class.java.name, click.component!!.className)
            assertEquals(BillNotification.ACTION_AI_CONFIG, click.action)
            assertNull(click.data)
            assertEquals(1, click.extras!!.size())
            assertEquals(id, click.getIntExtra("notification_id", -1))
        }
        BillNotification.cancelAiNotice(app, shadowOf(notice(authId).contentIntent).savedIntent)
        assertFalse(authId in ids())
        assertEquals(3, ids().size)
        PrefManager.deleteAiProfile("first")
        BillNotification.showAiNotice(app, "first", "http_404")
        BillNotification.showAiNotice(app, "first", "budget_limit")
        assertEquals(3, ids().size)
    }

    @Test fun sharedLedgerPostsEachThresholdOnceEvenWhenTheUserDismissesTheFirstAlert() {
        val profile = AiModelProfile("demo", "日常助手", AiProtocol.OPENAI_CHAT, "https://example.org", "model",
            AiBudgetConfig(inputPricePerMillion = 10.0, period = AiBudgetPeriod.MONTHLY, limitAmount = 1.0,
                warningPercent = 70, pauseBackgroundOnLimit = true))
        PrefManager.saveAiProfile(profile, "")
        app.registerBillNotifications()
        try {
            AiUsageLedger.record(profile, TokenUsage(70_000))
            val warning = ids().single()
            assertEquals(app.getString(R.string.ai_alert_warning_body, 70), text(warning))
            assertEquals(profile.name, notice(warning).extras.getString(Notification.EXTRA_SUB_TEXT))
            manager.cancel(warning)
            AiUsageLedger.record(profile, TokenUsage(10_000))
            assertTrue(ids().isEmpty())
            AiUsageLedger.record(profile, TokenUsage(20_000))
            val limit = ids().single()
            assertNotEquals(warning, limit)
            assertEquals(app.getString(R.string.ai_alert_paused_body), text(limit))
            manager.cancel(limit)
            AiUsageLedger.record(profile, TokenUsage(1))
            assertTrue(ids().isEmpty())
        } finally {
            CoreRuntime.setAiNoticeHandler(null)
            AiUsageLedger.remove(profile.id)
        }
    }

    private fun attention() {
        BillNotification.showReview(app, duplicate = false)
        BillNotification.showPendingUriSync(app)
        BillNotification.showSyncFailed(app, "一木本地 MCP 连接失败或超时")
    }

    @Test fun fourIndependentNotificationsHavePrivateBodiesAndDataFreeClicks() {
        // 在 Android 15 上恢复了 Android 16 的设置也必须使用原通道。
        PrefManager.billLiveUpdate = true
        attention()
        BillNotification.showResult(app, bill)
        val actions = mapOf(
            7201 to "${app.packageName}.BILL_RESULT",
            7203 to "${app.packageName}.BILL_REVIEW",
            7204 to "${app.packageName}.SYNC_PENDING_BILLS",
            7205 to "${app.packageName}.BILL_UNCOMMITTED",
        )
        assertEquals(actions.keys, ids())
        assertNull(manager.getNotificationChannel("bill-live"))
        assertEquals(app.getString(R.string.bill_result_channel), manager.getNotificationChannel("bill-result").name)
        assertEquals(app.getString(R.string.bill_attention_channel), manager.getNotificationChannel("bill-attention").name)
        assertEquals("餐饮 · -¥25.00", title(7201))
        assertEquals("付款账户 · 私密商户", text(7201))
        assertEquals(CategoryIconResolver.resolveByName("餐饮", BillType.Expend), notice(7201).getLargeIcon().resId)
        assertEquals(app.getString(R.string.bill_review_title), title(7203))
        assertEquals(app.getString(R.string.yimu_notice_body), text(7203))
        assertEquals(app.getString(R.string.pending_sync_body), text(7204))
        assertEquals(app.getString(R.string.bill_sync_failed_title), title(7205))
        assertEquals("一木本地 MCP 连接失败或超时", text(7205))
        assertEquals(4, actions.keys.map { notice(it).contentIntent }.distinct().size)
        for ((id, action) in actions) {
            val n = notice(id)
            assertEquals(if (id == 7201) "bill-result" else "bill-attention", n.channelId)
            assertEquals(if (id == 7204) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE, n.visibility)
            assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertEquals(0xFF50559E.toInt(), n.color)
            assertFalse(n.extras.getBoolean(Notification.EXTRA_COLORIZED))
            assertEquals(0, n.flags and Notification.FLAG_ONGOING_EVENT)
            assertFalse(NotificationCompat.isRequestPromotedOngoing(n))
            assertEquals(0L, n.timeoutAfter)
            assertTrue(n.actions.isNullOrEmpty())
            assertTrue(n.contentIntent.isImmutable)
            val click = shadowOf(n.contentIntent).savedIntent
            assertEquals(HomeActivity::class.java.name, click.component!!.className)
            assertEquals(action, click.action)
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(flags, click.flags and flags)
            assertNull(click.data)
            assertNull(click.extras)
            assertNull(click.clipData)
        }
        BillNotification.cancelReview(app)
        assertEquals(setOf(7201, 7204, 7205), ids())
        BillNotification.cancelPendingSync(app)
        assertEquals(setOf(7201), ids())
    }

    @Test fun resultTitleShowsCategoryAndSignedOriginalCurrencyAmount() {
        fun result(row: BillInfoModel, expected: String) {
            BillNotification.showResult(app, row)
            assertEquals(expected, title(7201))
        }
        result(bill, "餐饮 · -¥25.00")
        val usd = CurrencyModel(code = "USD", rate = 7.0).toJson()
        val dollar = BillTool.currencySymbol("USD")
        result(bill.copy(type = BillType.Income, currency = usd, cateName = "工资"), "工资 · +${dollar}25.00")
        result(bill.copy(type = BillType.Transfer), "${app.getString(R.string.bill_result_transfer)} · ¥25.00")
        assertEquals("付款账户 → 收款账户", text(7201))
        assertEquals(R.drawable.cate_icon_transfer, notice(7201).getLargeIcon().resId)
        result(bill.copy(type = BillType.IncomeRefund, cateName = ""), "${app.getString(R.string.type_for_income)} · +¥25.00")
        PrefManager.baseCurrency = "USD"
        result(bill.copy(cateName = ""), "${app.getString(R.string.type_for_pay)} · -${dollar}25.00")
        result(bill.copy(currency = "CNY", money = -5.5), "餐饮 · -¥5.50")
    }

    @Test fun resultUsesLocalBillTimeAndOmitsMissingFieldsWithoutDanglingSeparators() {
        val time = LocalDateTime.of(2026, 3, 16, 12, 30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val row = bill.copy(bookName = "日常账本", time = time, accountNameFrom = "")
        BillNotification.showResult(app, row)
        assertEquals("日常账本 · 12:30", subText())
        assertEquals("私密商户", text(7201))
        PrefManager.defaultBook = "备用账本"
        BillNotification.showResult(app, row.copy(bookName = "  ", type = BillType.Transfer))
        assertEquals("备用账本 · 12:30", subText())
        assertEquals("收款账户", text(7201))
        PrefManager.defaultBook = ""
        BillNotification.showResult(app, bill.copy(bookName = "", time = time, shopName = ""))
        assertEquals("12:30", subText())
        assertEquals("付款账户", text(7201))
        val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
        val before = LocalDateTime.now().format(clock)
        BillNotification.showResult(app, row.copy(bookName = "", time = 0, shopName = ""))
        assertTrue(subText() in setOf(before, LocalDateTime.now().format(clock)))
        assertEquals(app.getString(R.string.bill_result_title), text(7201))
    }

    @Test fun confidentialFieldsAreDiscardedBeforeShorteningInEachResultSlot() {
        PrefManager.yimuMcpToken = "sample-credential-839"
        PrefManager.defaultBook = "https://example.org/ledger"
        for (unsafe in listOf("安全".repeat(30) + "sample-credential-839", "Bearer example",
            "api_key=sample", "https://example.org/path", "https%3A%2F%2Fexample.org", """{"account":"示例"}""", "[1,2]",
            "账户\n备注", "示例银行 0000 0000 0000 0000", "a".repeat(50))) {
            val row = bill.copy(accountNameFrom = unsafe, accountNameTo = unsafe, shopName = unsafe,
                bookName = unsafe, cateName = unsafe)
            BillNotification.showResult(app, row)
            assertEquals("${app.getString(R.string.type_for_pay)} · -¥25.00", title(7201))
            assertEquals(app.getString(R.string.bill_result_title), text(7201))
            assertTrue(subText().orEmpty().matches(Regex("""\d{2}:\d{2}""")))
            BillNotification.showResult(app, row.copy(type = BillType.Transfer, accountNameFrom = "钱包"))
            assertEquals("钱包", text(7201))
        }
    }

    @Test fun slashCategoriesAndLongSafeMessagesStayReadable() {
        for (category in listOf("餐饮/外卖", "水/电/煤")) {
            BillNotification.showResult(app, bill.copy(cateName = category))
            assertEquals("$category · -¥25.00", title(7201))
        }
        for (reason in listOf("HTTP/1.1 503", "I/O 错误")) {
            BillNotification.showSyncFailed(app, reason)
            assertEquals(reason, text(7205))
        }
        BillNotification.showResult(app, bill.copy(cateName = "水".repeat(30) + "🍵/电"))
        assertEquals("水".repeat(30) + "… · -¥25.00", title(7201))
        BillNotification.showSyncFailed(app, "失败".repeat(60))
        assertEquals("失败".repeat(60).take(79) + "…", text(7205))
    }

    @Test fun unsafeDetailsAndLongResponsesAreReplacedWithReadableFallbacks() {
        val fallback = app.getString(R.string.buffer_submit_failed)
        PrefManager.yimuMcpToken = "sample-credential-839"
        for (reason in listOf("", "Authorization: Bearer hidden", "失败 sample-credential-839",
            "连接失败 http://localhost/private", "remark=私密正文", """{"message":"原始响应"}""", "失败".repeat(60) + " sk-synthetic")) {
            BillNotification.showSyncFailed(app, reason)
            assertEquals(fallback, text(7205))
        }
        BillNotification.showResult(app, bill.copy(cateName = "sample-credential-839"))
        assertEquals("${app.getString(R.string.type_for_pay)} · -¥25.00", title(7201))
    }

    @Test fun notificationSwitchesAndSystemPermissionAreIndependent() {
        PrefManager.billResultNotification = false
        BillNotification.showResult(app, bill)
        attention()
        assertEquals(setOf(7203, 7204, 7205), ids())
        PrefManager.billAttentionNotification = false
        BillNotification.cancelPendingSync(app)
        BillNotification.cancelReview(app)
        PrefManager.billResultNotification = true
        attention()
        BillNotification.showResult(app, bill)
        assertEquals(setOf(7201), ids())
        manager.cancelAll()
        PrefManager.billAttentionNotification = true
        shadowOf(manager).setNotificationsEnabled(false)
        attention()
        BillNotification.showResult(app, bill)
        assertTrue(ids().isEmpty())
    }

    @Test fun revokedAccessDoesNotBreakPostingCancellationOrStartup() {
        val denied = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? {
                if (name == NOTIFICATION_SERVICE) throw SecurityException()
                return super.getSystemService(name)
            }
        }
        BillNotification.showResult(denied, bill)
        BillNotification.showSyncFailed(denied, "MCP HTTP 401")
        BillNotification.cancelPendingSync(denied)
        BillNotification.cancelReview(denied)
        BillNotification.cleanupLegacyChannels(denied)
        assertTrue(ids().isEmpty())
    }

    @Test fun startupRemovesOnlyOldChannelsAndRoutesBothReviewKinds() {
        for (id in listOf("yimu-review", "pending-sync", "foreground")) {
            manager.createNotificationChannel(NotificationChannel(id, id, NotificationManager.IMPORTANCE_LOW))
        }
        app.registerBillNotifications()
        assertNull(manager.getNotificationChannel("yimu-review"))
        assertNull(manager.getNotificationChannel("pending-sync"))
        assertNotNull(manager.getNotificationChannel("foreground"))
        val publish = checkNotNull(YiMuReviewPipeline.onPending)
        publish(ExternalBillModel(reviewState = "pending"))
        assertEquals(app.getString(R.string.bill_review_title), title(7203))
        publish(ExternalBillModel(reviewState = "duplicate_suspected"))
        assertEquals(app.getString(R.string.bill_duplicate_review_title), title(7203))
        assertEquals(setOf(7203), ids())
        assertEquals(app.getString(R.string.yimu_notice_body), text(7203))
    }

    @Test fun autoAppliedCategoryLeavesNoReviewNotification() = checkCategoryReview("auto_apply", "applied")

    @Test fun deterministicMappingInSuggestionModeNotifiesWithoutWriting() = checkCategoryReview("suggest", "pending")

    @Test fun failedAutoApplyStillNeedsReview() = checkCategoryReview("auto_apply", "pending", refused = true)

    private fun checkCategoryReview(mode: String, expectedState: String, refused: Boolean = false) {
        val server = LedgerTestServer(license)
        val time = System.currentTimeMillis() - 60_000
        server.rows = """[{"bill_id":"R18","type":"expense","amount":21,"time":$time,"category":"餐饮","book":"日常","remark":"清晨食堂"}]"""
        server.refuseWrite = refused
        server.reply = """{"success":true,"bill_id":"R18"}"""
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuReviewMode = mode
        app.registerBillNotifications()
        val result = drive {
            db.bookNameDao().insertOrReplace(BookNameModel().apply { name = "日常"; remoteId = "day" })
            db.categoryDao().insert(CategoryModel().apply {
                remoteBookId = "day"; remoteId = "breakfast"; name = "早餐"; type = BillType.Expend
            })
            db.settingDao().set(Setting.JS_CATEGORY, """var category={get:function(m,t,shop){
                if (shop === "清晨食堂") return {category:"早饭"};
            }};""")
            db.categoryMapDao().insert(CategoryMapModel().apply { name = "早饭"; mapName = "早餐" })
            YiMuMcpAPI.pullAndReview(PrefManager.yimuConfig(), days = 7)
        }
        val row = result.newBills.single()
        val expectedCalls = if (mode == "suggest") listOf("query_bills") else listOf("query_bills", "query_bills", "update_bill")
        assertEquals(expectedCalls, server.tools)
        assertEquals(expectedState, row.reviewState)
        val pending = if (expectedState == "pending") 1 else 0
        assertEquals(if (pending == 1) "餐饮" else "早餐", row.category)
        assertEquals(pending, result.pending)
        assertEquals(pending, drive { YiMuMcpAPI.pendingReviews().size })
        assertEquals(pending, drive { loadBuffer(0L).count { it.filter == BufferFilter.PENDING_REVIEW } })
        assertEquals(if (pending == 1) setOf(7203) else emptySet<Int>(), ids())
    }

    @Test fun automaticLinkNotifiesWithFinalRemoteCategoryInsteadOfDraft() {
        val server = LedgerTestServer(license)
        val now = System.currentTimeMillis()
        val row = bill.copy(time = now, cateName = "旧分类", shopName = "示例餐厅", accountNameFrom = "",
            accountNameTo = "", tags = "", remark = "示例餐厅")
        server.rows = """[{"bill_id":"F1","type":"expense","amount":25,"time":$now,"category":"餐饮-午餐","remark":"示例餐厅"}]"""
        PrefManager.yimuMcpSilentWrite = true
        PrefManager.yimuReviewMode = "suggest"
        PrefManager.delayedSyncThreshold = 0
        PrefManager.manualSync = false
        PrefManager.showSuccessPopup = false
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        BillTool.saveAutomatically(row) { done.complete(Unit) }
        drive { done.await() }
        assertEquals(BillState.Synced, row.state)
        assertEquals(listOf("query_bills"), server.tools)
        assertTrue(title(7201).orEmpty().startsWith("餐饮 - 午餐"))
        assertEquals("旧分类", row.cateName)
    }

    @Test fun onlyAnEmptyEditedParentQueueClearsSyncNotices() = drive {
        attention()
        val pending = bill.copy(state = BillState.Edited)
        pending.id = BillAPI.put(pending)
        assertTrue(BillAPI.put(bill.copy(state = BillState.Wait2Edit)) > 0)
        assertTrue(BillAPI.put(bill.copy(state = BillState.Edited, groupId = pending.id)) > 0)
        BillNotification.cancelPendingSyncIfEmpty(app)
        assertEquals(setOf(7203, 7204, 7205), ids())
        assertTrue(BillAPI.confirmSync(pending))
        coroutineScope {
            launch {
                cancel()
                BillNotification.cancelPendingSyncIfEmpty(app)
            }
        }
        assertEquals(setOf(7203, 7204, 7205), ids())
        BillNotification.cancelPendingSyncIfEmpty(app)
        assertEquals(setOf(7203), ids())
    }

    @Test fun failedQueueReadLeavesNotificationsAlone() = drive {
        attention()
        // 模拟暂时无法打开数据库。直接 close 会取消 Room 协程，无法覆盖 Result.failure。
        val unreadable = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) = error("database unavailable")
            }).build()
        Db.useForTest(unreadable)
        try {
            assertTrue(BillAPI.syncResult().isFailure)
            BillNotification.cancelPendingSyncIfEmpty(app)
            assertEquals(setOf(7203, 7204, 7205), ids())
        } finally {
            Db.useForTest(db)
            unreadable.close()
        }
    }
}
