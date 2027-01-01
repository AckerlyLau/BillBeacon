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

package net.ankio.auto.utils

import androidx.core.content.edit
import net.ankio.auto.App
import net.ankio.auto.BuildConfig
import net.ankio.auto.autoApp
import net.ankio.auto.utils.PrefStoreBackend.key
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.runtime.CoreRuntime
import java.io.File

/** 备份、导出、系统更新、保活与内部捕获过滤偏好契约。 */
interface BackupAndSystemPrefDomain {
    var autoBackup: Boolean
    var backupKeepCount: Int
    var localBackupPath: String
    var useWebdav: Boolean
    var webdavUrl: String
    var webdavUser: String
    var webdavPassword: String
    var language: String
    var autoCheckRuleUpdate: Boolean
    var enableUpstreamRuleReport: Boolean
    var appChannel: String
    var debugMode: Boolean
    var keepAliveOverlay: Boolean
    var hideFromRecents: Boolean
    var noForegroundService: Boolean
    var pageSignatures: String
    var appWhiteList: MutableList<String>
    var dataFilter: String
    var dataFilterBlacklist: String
    var lastBackupTime: Long
    var introIndex: Int
    var localID: String
    var token: String
    var ruleVersion: String
    var ruleUpdate: String
    var lastCanaryWarningVersion: String
    var homePrivacyMode: Boolean
    var backupEncrypt: Boolean
    var backupIncludeCredentials: Boolean
    var billExportEnabled: Boolean
    var billExportUrl: String
    var billExportToken: String
    var helpDocumentationOpened: Boolean
}

internal object BackupAndSystemPrefStore : BackupAndSystemPrefDomain {
    private val pref get() = PrefStoreBackend.preferences

    override var autoBackup: Boolean by key(Setting.AUTO_BACKUP, DefaultData.AUTO_BACKUP)
    override var backupKeepCount: Int by key(Setting.BACKUP_KEEP_COUNT, DefaultData.BACKUP_KEEP_COUNT)
    override var localBackupPath: String by key(Setting.LOCAL_BACKUP_PATH, DefaultData.LOCAL_BACKUP_PATH)
    override var useWebdav: Boolean by key(Setting.USE_WEBDAV, DefaultData.USE_WEBDAV)

    private val webdavUrlKey = key(Setting.WEBDAV_URL, "")
    override var webdavUrl: String
        get() = synchronized(PrefManager) {
            val url = webdavUrlKey.get().trim()
            if (pref.contains(Setting.WEBDAV_URL)) return url

            val oldHost = runCatching { pref.getString("setting_webdav_host", null) }.getOrNull()
            val oldPath = runCatching { pref.getString("setting_webdav_path", null) }.getOrNull()
            if (!oldHost.isNullOrEmpty()) {
                val host = oldHost.trim().trim('/')
                val path = oldPath?.trim('/') ?: ""
                val migratedUrl = if (path.isNotEmpty()) "$host/$path" else host
                webdavUrlKey.set(migratedUrl)
                pref.edit {
                    remove("setting_webdav_host")
                    remove("setting_webdav_path")
                }
                return migratedUrl
            }
            DefaultData.WEBDAV_URL
        }
        set(value) = synchronized(PrefManager) {
            DeviceSecretVault.setDestination(webdavUrlKey, value.trim(), Setting.WEBDAV_PASSWORD)
        }

    private val webdavUserKey = key(Setting.WEBDAV_USER, DefaultData.WEBDAV_USER)
    override var webdavUser: String
        get() = webdavUserKey.get()
        set(value) = synchronized(PrefManager) {
            DeviceSecretVault.setDestination(webdavUserKey, value, Setting.WEBDAV_PASSWORD)
        }

    override var webdavPassword: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.WEBDAV_PASSWORD) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.WEBDAV_PASSWORD, value) }

    override var language: String by key(Setting.SYSTEM_LANGUAGE, DefaultData.SYSTEM_LANGUAGE)
    override var autoCheckRuleUpdate: Boolean by key(Setting.CHECK_RULE_UPDATE, DefaultData.CHECK_RULE_UPDATE)
    override var enableUpstreamRuleReport: Boolean by key(Setting.ENABLE_UPSTREAM_RULE_REPORT, DefaultData.ENABLE_UPSTREAM_RULE_REPORT)

    private val appChannelKey = key(Setting.UPDATE_CHANNEL, DefaultData.UPDATE_CHANNEL)
    override var appChannel: String
        get() = when (val channel = appChannelKey.get()) {
            "Stable", "Beta", "beta" -> PrefManager.CHANNEL_STABLE
            "Canary", "canary" -> PrefManager.CHANNEL_PREVIEW
            else -> channel
        }
        set(value) = appChannelKey.set(value)

    private val debugModeKey = key(Setting.DEBUG_MODE, BuildConfig.DEBUG)
    override var debugMode: Boolean
        get() = debugModeKey.get()
        set(value) {
            debugModeKey.set(value)
            CoreRuntime.setDebugMode(value)
            if (!value) App.launchIO { File(autoApp.cacheDir, "images_ocr").deleteRecursively() }
        }

    override var keepAliveOverlay: Boolean by key(Setting.KEEP_ALIVE_OVERLAY, DefaultData.KEEP_ALIVE_OVERLAY)
    override var hideFromRecents: Boolean by key(Setting.HIDE_FROM_RECENTS, DefaultData.HIDE_FROM_RECENTS)
    override var noForegroundService: Boolean by key(Setting.NO_FOREGROUND_SERVICE, DefaultData.NO_FOREGROUND_SERVICE)

    override var pageSignatures: String by key(Setting.PAGE_SIGNATURES, "[]")

    private val appWhiteListKey = key(Setting.LISTENER_APP_LIST, DefaultData.APP_FILTER)
    override var appWhiteList: MutableList<String>
        get() = appWhiteListKey.get().split(",").filter { it.isNotEmpty() }.toMutableList()
        set(value) = appWhiteListKey.set(value.joinToString(","))

    private val dataFilterKey = key(Setting.DATA_FILTER, DefaultData.DATA_FILTER)
    override var dataFilter: String
        get() = dataFilterKey.get().replace(",", "\n")
        set(value) = dataFilterKey.set(value.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))

    private val dataFilterBlacklistKey = key(Setting.DATA_FILTER_BLACKLIST, DefaultData.DATA_FILTER_BLACKLIST)
    override var dataFilterBlacklist: String
        get() = dataFilterBlacklistKey.get().replace(",", "\n")
        set(value) = dataFilterBlacklistKey.set(value.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","))

    override var lastBackupTime: Long by key(Setting.LAST_BACKUP_TIME, DefaultData.LAST_BACKUP_TIME)
    override var introIndex: Int by key(Setting.INTRO_INDEX, DefaultData.INTRO_INDEX)
    override var localID: String by key(Setting.LOCAL_ID, DefaultData.LOCAL_ID)

    override var token: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.TOKEN) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.TOKEN, value) }

    override var ruleVersion: String by key(Setting.RULE_VERSION, DefaultData.RULE_VERSION)
    override var ruleUpdate: String by key(Setting.RULE_UPDATE_TIME, DefaultData.RULE_UPDATE_TIME)
    override var lastCanaryWarningVersion: String by key("canary_warning_version", "")
    override var homePrivacyMode: Boolean by key("home_privacy_mode", false)
    override var backupEncrypt: Boolean by key("backup_encrypt", false)
    override var backupIncludeCredentials: Boolean by key(Setting.BACKUP_INCLUDE_CREDENTIALS, false)
    override var billExportEnabled: Boolean by key("bill_export_enabled", false)

    private val billExportUrlKey = key("bill_export_url", "")
    override var billExportUrl: String
        get() = billExportUrlKey.get()
        set(value) = synchronized(PrefManager) {
            DeviceSecretVault.setDestination(billExportUrlKey, value.trim(), Setting.BILL_EXPORT_TOKEN)
        }

    override var billExportToken: String
        get() = synchronized(PrefManager) { DeviceSecretVault.deviceSecret(Setting.BILL_EXPORT_TOKEN) }
        set(value) = synchronized(PrefManager) { DeviceSecretVault.putDeviceSecret(Setting.BILL_EXPORT_TOKEN, value.trim()) }

    override var helpDocumentationOpened: Boolean by key("help_documentation_opened", false)
}
