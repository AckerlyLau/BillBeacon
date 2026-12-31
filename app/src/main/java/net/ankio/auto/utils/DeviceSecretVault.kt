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

/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.utils

import android.content.Context.MODE_PRIVATE
import androidx.core.content.edit
import com.tencent.mmkv.MMKV
import net.ankio.auto.autoApp
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.backup.BackupGate
import net.ankio.auto.storage.backup.configuredHttpUrl
import org.ezbook.server.constant.Setting

/** 本机凭据及其目标指纹。由 PrefManager 在同一锁内访问，防止跨目标复用。 */
internal object DeviceSecretVault {
    private val pref get() = PrefStoreBackend.preferences
    private val testing get() = PrefStoreBackend.prefOverride != null

    // 独立 MMKV 命名空间，随设备保留。禁止写入设置表或 .pk 偏好快照。
    private val mcpSecrets by lazy {
        MMKV.nameSpace(autoApp.noBackupFilesDir.absolutePath).mmkvWithID("yimu_mcp")
    }

    private val testSecrets = mutableMapOf<String, String>()
    fun clearTestSecrets() = testSecrets.clear()
    fun testSecretKeys() = testSecrets.keys.toSet()

    // The binding lives beside the secret, never in a portable settings file. WebDAV uses
    // a directory, so /dav and /dav/ resolve to the same upload target. NAS uses the exact URL.
    private val transferKeys = setOf(Setting.WEBDAV_PASSWORD, Setting.BILL_EXPORT_TOKEN)

    private fun destination(key: String): String {
        val dav = key == Setting.WEBDAV_PASSWORD
        val raw = if (dav) PrefManager.webdavUrl else PrefManager.billExportUrl
        val url = configuredHttpUrl(raw)
        val target = if (dav) url?.newBuilder()?.addPathSegment("AutoAccounting")?.build() else url
        val identity = "${target ?: raw.trim()}\u0000${if (dav) PrefManager.webdavUser else ""}"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
        return java.util.Base64.getEncoder().encodeToString(digest)
    }

    private fun storedSecret(key: String): String? =
        if (!testing) mcpSecrets.getString(key, null) else testSecrets[key]

    private fun writeDeviceSlot(key: String, value: String) {
        check(!BackupGate.closed)
        if (!testing) check(mcpSecrets.encode(key, value))
        else testSecrets[key] = value
    }

    private fun pinDestination(key: String) {
        val binding = "$key.destination"
        if (storedSecret(binding) != null) return
        writeDeviceSlot(binding, destination(key))
        if (!testing) mcpSecrets.sync()
    }

    /** Pin even the anonymous case before replacing the live preferences with a .pk. */
    internal fun pinTransferDestinations() = transferKeys.forEach(::pinDestination)

    internal fun requiresRebind(key: String): Boolean {
        if (key !in transferKeys) return false
        val bound = storedSecret("$key.destination") ?: return false
        return bound != destination(key)
    }

    fun setDestination(field: PrefKey<String>, value: String, secret: String) {
        // First-time anonymous WebDAV setup is an explicit choice. Subsequent edits, including
        // changing just the account, must not inherit the old permission to send files.
        if (pref.contains(field.name) || storedSecret(secret) != null || pref.contains(secret)) pinDestination(secret)
        field.set(value)
        pinDestination(secret)
    }

    fun putDeviceSecret(key: String, value: String) {
        require(key in Setting.credentialKeys)
        writeDeviceSlot(key, value)
        if (key in transferKeys) writeDeviceSlot("$key.destination", destination(key))
        if (!testing) mcpSecrets.sync()
        if (key == Setting.AI_PROFILE_KEYS) LogPrivacy.protectProfiles(AiProfiles.keys(value).values)
        else LogPrivacy.protect(key, value)
        if (pref.contains(key)) {
            pref.edit(commit = true) { remove(key) }
            if (!testing) PrefStoreBackend.trim()
        }
    }

    fun deviceSecret(key: String): String {
        check(!BackupGate.closed)
        require(key in Setting.credentialKeys)
        val current = storedSecret(key)
        if (key != Setting.AI_PROFILE_KEYS) LogPrivacy.protect(key, current.orEmpty())
        if (requiresRebind(key)) return ""
        if (!pref.contains(key)) return current.orEmpty()
        val migrated = current ?: runCatching { pref.getString(key, null) }.getOrNull().orEmpty()
        putDeviceSecret(key, migrated)
        return migrated
    }

    /** 普通升级允许迁移历史设置；恢复时只接受独立加密条目，不从旧包的普通偏好取凭据。 */
    internal fun migrateCredentials(restored: Map<String, String>? = null) {
        val keys = Setting.credentialKeys
        if (restored != null) {
            if (keys.any(pref::contains)) pref.edit(commit = true) { keys.forEach(::remove) }
            restored.forEach { (key, value) ->
                if (key in keys && value.isNotEmpty()) putDeviceSecret(key, value)
            }
        }
        keys.forEach { key ->
            val secret = deviceSecret(key)
            // Upgrade existing installations, including WebDAV directories that never had a password.
            if (key in transferKeys && (secret.isNotEmpty() ||
                    key == Setting.WEBDAV_PASSWORD && pref.contains(Setting.WEBDAV_URL))) pinDestination(key)
        }
        val old = autoApp.getSharedPreferences(PrefStoreBackend.SETTINGS_STORE_ID, MODE_PRIVATE)
        if (keys.any(old::contains)) {
            val edit = old.edit()
            keys.forEach(edit::remove)
            check(edit.commit())
        }
    }

    internal fun credentialsForBackup() =
        Setting.credentialKeys.associateWith(::deviceSecret).filterValues { it.isNotEmpty() }
}
