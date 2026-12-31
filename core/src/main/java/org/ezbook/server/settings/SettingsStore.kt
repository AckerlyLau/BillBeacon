/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.settings

import androidx.room.withTransaction
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.preferences.SettingsProvider

internal object SettingsStore {
    suspend fun read(key: String, db: AppDatabase? = null): String? {
        if (key in Setting.reservedKeys) return null
        val source = SettingsProvider.current
        if (source != null && !Setting.isCoreState(key)) return source.get(key)
        return (db ?: Db.get()).settingDao().query(key)?.value
    }

    suspend fun write(key: String, value: String, db: AppDatabase? = null) = write(mapOf(key to value), db)

    suspend fun write(values: Map<String, String?>, db: AppDatabase? = null) {
        if (values.isEmpty()) return
        val source = SettingsProvider.current
        val preferences = mutableMapOf<String, String?>()
        val rows = mutableListOf<SettingModel>()
        val removals = mutableListOf<String>()
        for ((name, raw) in values) {
            require(name.isNotBlank() && name !in Setting.reservedKeys)
            if (source != null && !Setting.isCoreState(name)) {
                if (raw != null) Setting.checkValue(name, raw)
                preferences[name] = raw
            } else if (raw == null) removals += name
            else rows += SettingModel().apply { key = name; value = raw }
        }
        // 无宿主的独立核心沿用本地设置表。仅操作用户偏好时不依赖 Room 启动。
        if (rows.isEmpty() && removals.isEmpty()) {
            checkNotNull(source).update(preferences)
            return
        }
        val database = db ?: Db.get()
        database.withTransaction {
            val dao = database.settingDao()
            if (removals.isNotEmpty()) dao.deleteKeys(removals)
            if (rows.isNotEmpty()) dao.insertAll(rows)
            if (preferences.isNotEmpty()) checkNotNull(source).update(preferences)
        }
    }
}
