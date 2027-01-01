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
import android.content.SharedPreferences
import androidx.core.content.edit
import com.tencent.mmkv.MMKV
import net.ankio.auto.autoApp
import net.ankio.auto.storage.backup.BackupGate
import org.ezbook.server.constant.Setting
import org.ezbook.server.settings.AiPrompt
import org.ezbook.server.preferences.SettingsProvider
import kotlin.reflect.KProperty

/** 一处声明键、默认值和类型。门面、核心读写和备份都使用同一份类型信息。 */
internal class PrefKey<T : Any>(
    val name: String,
    private val default: T,
    private val read: SharedPreferences.(String, T) -> T,
    private val write: SharedPreferences.Editor.(String, T) -> Unit,
    private val parse: (String) -> T?,
) {
    // 页面工厂可能在存储初始化前访问偏好。取得存储与读取类型都在同一缺省值保护内。
    fun get(store: SharedPreferences? = null): T =
        runCatching { (store ?: PrefStoreBackend.preferences).read(name, default) }.getOrDefault(default)

    fun set(value: T) = PrefStoreBackend.preferences.edit { write(name, value) }

    operator fun getValue(owner: Any, property: KProperty<*>) = get()
    operator fun setValue(owner: Any, property: KProperty<*>, value: T) = set(value)

    fun prepare(raw: String?): SharedPreferences.Editor.() -> Unit {
        if (raw == null) return { remove(name) }
        val value = requireNotNull(parse(raw))
        return { write(name, value) }
    }
}

/** MMKV 没有 getAll()，因此在创建 PrefKey 时同时登记其备份读法。 */
internal object PrefStoreBackend : SettingsProvider {
    const val SETTINGS_STORE_ID = "settings"
    private const val MMKV_MIGRATED_FLAG = "_mmkv_migrated_v1"
    private val registered = mutableMapOf<String, PrefKey<*>>()
    private val mmkv by lazy { createMmkvPreferences() }
    @Volatile var prefOverride: SharedPreferences? = null

    val preferences: SharedPreferences
        get() {
            check(!BackupGate.closed)
            return prefOverride ?: mmkv
        }

    private fun <T : Any> register(key: PrefKey<T>): PrefKey<T> {
        require(key.name !in Setting.credentialKeys && key.name !in registered)
        registered[key.name] = key
        return key
    }

    fun key(name: String, default: Boolean) = register(
        PrefKey(name, default, SharedPreferences::getBoolean, { k, v -> putBoolean(k, v) }) {
            when (it.trim().lowercase()) {
                "true", "1", "yes", "y", "on" -> true
                "false", "0", "no", "n", "off" -> false
                else -> null
            }
        }
    )

    fun key(name: String, default: Int) = register(
        PrefKey(name, default, SharedPreferences::getInt, { k, v -> putInt(k, v) }, String::toIntOrNull)
    )

    fun key(name: String, default: Long) = register(
        PrefKey(name, default, SharedPreferences::getLong, { k, v -> putLong(k, v) }, String::toLongOrNull)
    )

    fun key(name: String, default: String) = register(
        PrefKey(name, default, { k, v -> getString(k, v) ?: v }, { k, v -> putString(k, v) }) { it }
    )

    override fun get(key: String): String? {
        val entry = registered[key] ?: return null
        val store = preferences
        // 未设置与显式空值必须区分，助手回滚要能删除新增项。
        return if (store.contains(key)) entry.get(store).toString() else null
    }

    override fun update(values: Map<String, String?>) = synchronized(PrefManager) {
        // MMKV 的 Editor 立即生效。所有键和值先校验通过，再进行第一笔写入。
        val changes = values.map { (name, raw) -> requireNotNull(registered[name]).prepare(raw) }
        preferences.edit { changes.forEach { it() } }
    }

    fun settingsForBackup(): Map<String, Any> {
        val store = preferences
        val keys = if (store is MMKV) store.allKeys().orEmpty().asList() else store.all.keys
        return buildMap {
            for (key in keys) {
                if (key == MMKV_MIGRATED_FLAG || key in Setting.credentialKeys) continue
                val value = when (key) {
                    Setting.BILL_RESULT_CLICK_ACTION -> PrefManager.billResultClickAction
                    Setting.AI_PROFILES -> AiProfiles.encode(PrefManager.aiProfiles)
                    // v203 还可能残留布尔或数值型废弃设置。MMKV 不能把未知键一律按字符串读。
                    "setting_webdav_host", "setting_webdav_path" -> store.getString(key, null) ?: continue
                    else -> registered[key]?.get(store) ?: continue
                }
                val prompt = AiPrompt.entries.firstOrNull { it.key == key }
                put(key, if (prompt != null && value is String) prompt.stored(value) else value)
            }
        }
    }

    fun trim() = mmkv.trim()

    /** 备份前刷盘，确保 MMKV 内存修改全部落入 files/mmkv */
    fun flushForBackup() {
        if (prefOverride != null) return
        mmkv.sync()
    }

    /** 恢复并即将重启前同步并关闭 MMKV，避免文件替换期间产生写入竞态 */
    @Synchronized
    fun closeForRestore() {
        if (prefOverride != null) return
        mmkv.sync()
        BackupGate.closed = true
        MMKV.onExit()
    }

    private fun createMmkvPreferences(): MMKV {
        val mmkv = MMKV.mmkvWithID(SETTINGS_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        migrateLegacySharedPreferences(mmkv)
        return mmkv
    }

    /** 首次启动时把旧 settings.xml 一次性迁移到 MMKV */
    private fun migrateLegacySharedPreferences(mmkvPreferences: MMKV) {
        if (mmkvPreferences.getBoolean(MMKV_MIGRATED_FLAG, false)) return

        val legacyPreferences = autoApp.getSharedPreferences(SETTINGS_STORE_ID, MODE_PRIVATE)
        if (legacyPreferences.all.isNotEmpty()) {
            mmkvPreferences.importFromSharedPreferences(legacyPreferences)
        }

        mmkvPreferences.edit { putBoolean(MMKV_MIGRATED_FLAG, true) }
    }
}
