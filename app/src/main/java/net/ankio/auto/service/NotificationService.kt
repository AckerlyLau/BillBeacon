/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.google.gson.Gson
import com.google.gson.JsonObject
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.service.api.IService
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.agent.AgentPrivacy
import org.ezbook.server.constant.DataType

/** 仅供用户主动挑选引用。系统通知对象、PendingIntent 和原始 extras 不进入缓存。 */
internal class RecentNotification(
    val key: Int, val time: Long, val app: String, val title: String, val body: String
)

class NotificationService : NotificationListenerService() {

    private val recent = ArrayDeque<RecentNotification>()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        //获取用户通知
        runCatching {
            if (sbn == null) return
            val (title, text) = sbn.content()
            runCatching { sbn.preview(title, text) }.getOrNull()?.let { row ->
                synchronized(recent) {
                    recent.removeAll { it.key == row.key && it.time == row.time }
                    recent.addFirst(row)
                    if (recent.size > RECENT_LIMIT) recent.removeLast()
                }
            }
            checkNotification(sbn.packageName, title, text, sbn.key, sbn.notification.`when`)
        }.onFailure {
            Logger.e("Notification processing failed")
        }
    }

    private fun StatusBarNotification.content(): Pair<String, String> {
        fun field(key: String) = runCatching {
            notification.extras.getCharSequence(key)?.toString().orEmpty()
        }.getOrDefault("")
        return field(Notification.EXTRA_TITLE) to field(Notification.EXTRA_BIG_TEXT).ifBlank {
            field(Notification.EXTRA_TEXT)
        }
    }

    private fun StatusBarNotification.preview(title: String, body: String): RecentNotification? {
        if (packageName == BuildConfig.APPLICATION_ID || (title.isBlank() && body.isBlank())) return null
        fun safe(text: String) = AgentPrivacy.referenceText(LogPrivacy.sessionText(text))
        return RecentNotification(key.hashCode(), postTime, packageName, safe(title).take(160), safe(body).take(4096))
    }

    internal fun recentNotifications(): List<RecentNotification> {
        val active = activeNotifications.orEmpty().mapNotNull {
            val (title, body) = it.content()
            it.preview(title, body)
        }
        return (active + synchronized(recent) { recent.toList() })
            .distinctBy { it.key to it.time }
            .sortedByDescending { it.time }
    }

    private fun detach() {
        if (connected === this) connected = null
        synchronized(recent) { recent.clear() }
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    /** 系统绑定通知监听（如开机后）时按保活设置初始化核心 */
    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        CoreService.startFromBackground(this, "listener connected")
    }

    /**
     * 监听断开
     */
    override fun onListenerDisconnected() {
        detach()
        // 通知侦听器断开连接 - 请求重新绑定本服务实现类
        super.onListenerDisconnected()
        runCatching { requestRebind(ComponentName(this, NotificationService::class.java)) }
            .onFailure { Logger.w("Notification listener rebind unavailable") }
    }

    private fun checkNotification(
        pkg: String,
        title: String,
        text: String,
        sbnKey: String? = null,
        whenMs: Long = 0L,
    ) {
        if (pkg == YiMuSentinelCoordinator.PACKAGE && PrefManager.yimuMcpEnabled && PrefManager.yimuSentinelNotify) {
            YiMuSentinelCoordinator.shared.onYiMuNotification()
            return
        }
        val apps = PrefManager.appWhiteList

        if (title.isEmpty() && text.isEmpty()) {
            Logger.d("Notification skipped: title and text empty")
            return
        }

        // 短信应用的通知与短信广播共享同一身份（按正文），避免同一条短信被识别两次
        if (!apps.contains(pkg)) {
            Logger.d("Notification skipped: app not in whitelist")
            return
        }
        val content = "$title $text".trim()
        if (!AnalysisUtils.inWhitelist(content)) {
            Logger.d("Notification skipped: no keyword matched")
            return
        }
        if (AnalysisUtils.inBlackList(content)) {
            Logger.d("Notification skipped: blacklist matched")
            return
        }

        // 只有确定接收的通知才占用与 SmsReceiver 共用的正文指纹。
        val sms = pkg in smsPackages
        if (sms && text.isBlank()) return
        val ticket = IntakeDedup.shared.notice(pkg, sbnKey, whenMs, title, text, sms) ?: return
        YiMuSentinelCoordinator.shared.onPaymentNotification(pkg, content)
        App.launch {
            var success = false
            try {
                val json = JsonObject().apply {
                    addProperty(if (sms) "sender" else "title", if (sms) "" else title)
                    addProperty(if (sms) "body" else "text", text)
                    addProperty("t", System.currentTimeMillis())
                }
                val result = JsAPI.analysis(if (sms) DataType.DATA else DataType.NOTICE,
                    Gson().toJson(json), if (sms) "com.android.phone" else pkg)
                val id = result.data?.billInfoModel?.id
                success = id != null
                if (sms) Logger.d("SMS analysis result: billId=$id")
                else Logger.d("Notice analysis result: pkg=$pkg, billId=$id")
            } finally {
                if (!success) IntakeDedup.shared.release(ticket)
            }
        }
    }

    companion object : IService {
        private const val RECENT_LIMIT = 64
        @Volatile private var connected: NotificationService? = null

        internal fun pickerNotifications(): List<RecentNotification>? =
            if (hasPermission()) connected?.recentNotifications() else null

        private val smsPackages = setOf(
            "com.android.mms", "com.google.android.apps.messaging", "com.samsung.android.messaging"
        )

        /**
         * 是否启用通知监听服务
         * @return
         */
        override fun hasPermission(): Boolean {
            val packageNames = NotificationManagerCompat.getEnabledListenerPackages(autoApp)
            return packageNames.contains(BuildConfig.APPLICATION_ID)
        }

        override fun startPermissionActivity(context: Context) {
            val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }


    }
}
