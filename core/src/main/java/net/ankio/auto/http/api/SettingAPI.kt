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

package net.ankio.auto.http.api

import org.ezbook.server.preferences.SettingsProvider
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.settings.SettingsStore

object SettingAPI {
    private val deviceKeys = Setting.localOnlyKeys
    private val reserved = Setting.reservedKeys

    suspend fun clearLocalSecrets() = coreCall(Unit) {
        val dao = Db.get().settingDao()
        val obsolete = if (SettingsProvider.current == null) deviceKeys else dao.keys().filterNot(Setting::isCoreState)
        if (obsolete.isNotEmpty()) dao.deleteKeys(obsolete)
    }

    suspend fun get(key: String, default: String): String = coreCall(default) {
        SettingsStore.read(key) ?: default
    }

    suspend fun set(key: String, value: String) = coreCall(Unit) {
        SettingsStore.write(key, value)
        if (key == Setting.DEBUG_MODE) SettingUtils.refreshDebugMode()
    }

    suspend fun setBatch(settings: Map<String, String>): Boolean = coreCall(false) {
        // 先校验整个快照，兼容来自 Java 或反序列化的非类型安全 Map。
        val raw: Map<*, *> = settings
        val values = raw.entries.associate { (name, item) ->
            require(name is String && name.isNotBlank() && name !in reserved && item is String)
            name to item
        }
        SettingsStore.write(values)
        if (Setting.DEBUG_MODE in settings) SettingUtils.refreshDebugMode()
        true
    }

    suspend fun clearDatabase() = DatabaseAPI.clear()

    suspend fun list(): List<SettingModel> = coreCall(emptyList()) {
        Db.get().settingDao().load().filter {
            it.key !in reserved && (SettingsProvider.current == null || Setting.isCoreState(it.key))
        }
    }
}
