package net.ankio.auto.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.ui.activity.HomeActivity
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import java.util.Locale
import kotlin.math.abs

/** 点击只带入口标识，具体账单由页面重新读取。四种通知分别更新、消除。 */
object BillNotification {
    const val ACTION_RESULT = "${BuildConfig.APPLICATION_ID}.BILL_RESULT"
    const val ACTION_REVIEW = "${BuildConfig.APPLICATION_ID}.BILL_REVIEW"
    const val ACTION_PENDING_SYNC = "${BuildConfig.APPLICATION_ID}.SYNC_PENDING_BILLS"
    const val ACTION_UNCOMMITTED = "${BuildConfig.APPLICATION_ID}.BILL_UNCOMMITTED"

    private const val RESULT = 7201
    private const val REVIEW = 7203
    private const val PENDING_SYNC = 7204
    private const val SYNC_FAILED = 7205

    private const val LIVE_CHANNEL = "bill-live"
    private const val ACTION_DISMISS = "${BuildConfig.APPLICATION_ID}.DISMISS_BILL_REMINDER"
    private const val EXTRA_ID = "notification_id"

    private data class Message(val body: String, val chip: String)

    fun showResult(context: Context, bill: BillInfoModel) {
        result(context, bill, test = false)
    }

    /** 只预览通知，不经过识账、入库或同步。不能提升时向设置页返回具体原因。 */
    @StringRes
    fun testLiveUpdate(context: Context): Int? = result(
        context, BillInfoModel(
            type = BillType.Expend, money = 18.0, currency = "CNY",
            cateName = context.getString(R.string.bill_live_sample_category),
        ), test = true,
    )

    private fun result(context: Context, bill: BillInfoModel, test: Boolean): Int? {
        val title = if (test) R.string.bill_live_test_title else R.string.bill_result_title
        return post(context, RESULT, ACTION_RESULT, title, test) {
            val type = BillTool.getType(bill.type)
            val category = when (type) {
                BillType.Transfer -> context.getString(R.string.bill_result_transfer)
                else -> summary(bill.cateName, 32) ?: context.getString(
                    if (type == BillType.Income) R.string.type_for_income else R.string.type_for_pay
                )
            }
            val sign = when (type) {
                BillType.Transfer -> ""
                BillType.Income -> "+"
                else -> "-"
            }
            val code = if (bill.currency.isBlank()) PrefManager.baseCurrency else bill.currencyCode()
            val symbol = if (code.length == 3 && code.all { it in 'A'..'Z' }) BillTool.currencySymbol(code) else ""
            val amount = abs(bill.money)
            val compact = String.format(Locale.ROOT, "%.2f", amount).removeSuffix(".00")
            Message("$category · $sign$symbol${BillTool.formatAmount(amount)}", "$sign$symbol$compact")
        }
    }

    fun showReview(context: Context, duplicate: Boolean) {
        val title = if (duplicate) R.string.bill_duplicate_review_title else R.string.bill_review_title
        post(context, REVIEW, ACTION_REVIEW, title) {
            val chip = if (duplicate) R.string.bill_live_duplicate else R.string.bill_live_review
            Message(context.getString(R.string.yimu_notice_body), context.getString(chip))
        }
    }

    fun showPendingUriSync(context: Context) {
        post(context, PENDING_SYNC, ACTION_PENDING_SYNC, R.string.pending_sync_title) {
            Message(context.getString(R.string.pending_sync_body), context.getString(R.string.bill_live_sync))
        }
    }

    fun showSyncFailed(context: Context, reason: String) {
        post(context, SYNC_FAILED, ACTION_UNCOMMITTED, R.string.bill_sync_failed_title) {
            val body = summary(reason, 80) ?: context.getString(R.string.buffer_submit_failed)
            Message(body, context.getString(R.string.bill_live_failed))
        }
    }

    // 先完整检测再截短，避免只露出密钥前缀。分类路径、I/O 和版本号中的斜杠是正常文字。
    private val unsafe = Regex("""(?i)https?://|[{\[]\s*["']|authorization|bearer\s|api[_ -]?key|token\s*[:=]""")

    private fun summary(value: String, limit: Int): String? {
        val text = value.trim()
        if (text.isEmpty() || text.any(Char::isISOControl) || unsafe.containsMatchIn(text) ||
            LogPrivacy.clean(text) != text) return null
        return if (text.length <= limit) text else text.take(limit - 1).trimEnd { it.isHighSurrogate() } + "…"
    }

    fun canPromote(context: Context): Boolean = try {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            context.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
    } catch (_: SecurityException) {
        false
    }

    private fun NotificationManager.ensureChannel(
        context: Context, channel: String, @StringRes name: Int, importance: Int,
    ): Int {
        getNotificationChannel(channel)?.let { return it.importance }
        createNotificationChannel(NotificationChannel(channel, context.getString(name), importance).apply {
            setSound(null, null)
            enableVibration(false)
        })
        // 系统可能恢复用户之前为此渠道设置的级别。
        return getNotificationChannel(channel)?.importance ?: NotificationManager.IMPORTANCE_NONE
    }

    @StringRes
    private fun liveBlocker(context: Context, manager: NotificationManager): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return R.string.bill_live_requires_android_16
        if (!PrefManager.billLiveUpdate) return R.string.bill_live_enable_first
        if (!canPromote(context)) return R.string.bill_live_permission_required
        val importance = try {
            manager.ensureChannel(context, LIVE_CHANNEL, R.string.bill_live_channel, NotificationManager.IMPORTANCE_DEFAULT)
        } catch (_: SecurityException) {
            return R.string.bill_live_permission_required
        }
        return if (importance <= NotificationManager.IMPORTANCE_MIN) R.string.bill_live_channel_blocked else null
    }

    @StringRes
    private inline fun post(
        context: Context, id: Int, action: String, @StringRes title: Int,
        test: Boolean = false, message: () -> Message,
    ): Int? {
        val result = id == RESULT
        val enabled = if (result) PrefManager.billResultNotification else PrefManager.billAttentionNotification
        if (!enabled) return R.string.bill_live_result_disabled
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return R.string.bill_live_notifications_disabled
            val blocker = liveBlocker(context, manager)
            if (test && blocker != null) return blocker
            val live = blocker == null
            val channel = when {
                live -> LIVE_CHANNEL
                result -> "bill-result"
                else -> "bill-attention"
            }
            if (!live) {
                val name = if (result) R.string.bill_result_channel else R.string.bill_attention_channel
                if (manager.ensureChannel(context, channel, name, NotificationManager.IMPORTANCE_LOW) ==
                    NotificationManager.IMPORTANCE_NONE) return R.string.bill_live_notifications_disabled
            }

            val intent = Intent(context, HomeActivity::class.java).setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val open = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE)
            val visibility = if (id == PENDING_SYNC) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE
            val content = message()
            val builder = Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.icon_auto)
                .setContentTitle(context.getString(title))
                .setContentText(content.body)
                .setVisibility(visibility)
                .setContentIntent(open)
                .setOnlyAlertOnce(live || id == PENDING_SYNC)
                .setAutoCancel(true)
            if (live && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                builder.setOngoing(true).setShortCriticalText(content.chip)
                // 36.1 起有原生 Builder 方法。36.0 通过 AndroidX 的兼容键传递同一请求。
                if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                    builder.setRequestPromotedOngoing(true)
                } else {
                    builder.extras.putBoolean(NotificationCompat.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                }
                if (result) builder.setTimeoutAfter(10_000L)
                else builder.addAction(dismissAction(context, id))
            }
            manager.notify(id, builder.build())
            return null
        } catch (_: SecurityException) {
            return R.string.bill_live_notifications_disabled
        }
    }

    private fun dismissAction(context: Context, id: Int): Notification.Action {
        val intent = Intent(context, BillReminderDismissReceiver::class.java)
            .setAction(ACTION_DISMISS).putExtra(EXTRA_ID, id)
        val dismiss = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, context.getString(R.string.bill_live_dismiss), dismiss).build()
    }

    internal fun dismissReminder(context: Context, intent: Intent) {
        if (intent.action != ACTION_DISMISS) return
        val id = intent.getIntExtra(EXTRA_ID, -1)
        if (id == REVIEW || id == PENDING_SYNC || id == SYNC_FAILED) cancel(context, id)
    }

    private fun cancel(context: Context, id: Int) = withManager(context) { it.cancel(id) }
    fun cancelResult(context: Context) = cancel(context, RESULT)
    fun cancelSyncFailed(context: Context) = cancel(context, SYNC_FAILED)

    suspend fun cancelPendingSyncIfEmpty(context: Context) {
        if (BillAPI.syncResult().getOrNull()?.isEmpty() == true) {
            currentCoroutineContext().ensureActive()
            cancelPendingSync(context)
        }
    }

    fun cancelPendingSync(context: Context) = withManager(context) {
        it.cancel(PENDING_SYNC)
        it.cancel(SYNC_FAILED)
    }

    fun cancelReview(context: Context) = cancel(context, REVIEW)

    fun cleanupLegacyChannels(context: Context) = withManager(context) {
        it.deleteNotificationChannel("yimu-review")
        it.deleteNotificationChannel("pending-sync")
    }

    private inline fun withManager(context: Context, action: (NotificationManager) -> Unit) {
        try {
            action(context.getSystemService(NotificationManager::class.java))
        } catch (_: SecurityException) {
            // 权限可在检查后撤销。系统通知不可用时，仍可在缓冲区处理账单。
        }
    }
}

/** 只收起指定提醒，保留缓冲区中的待办。 */
class BillReminderDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = BillNotification.dismissReminder(context, intent)
}
