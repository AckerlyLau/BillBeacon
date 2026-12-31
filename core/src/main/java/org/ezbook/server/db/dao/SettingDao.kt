/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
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

package org.ezbook.server.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.preferences.SettingsProvider

@Dao
abstract class SettingDao {
    private fun checkSetting(row: SettingModel) {
        Setting.checkValue(row.key, row.value)
        require(SettingsProvider.current == null || Setting.isCoreState(row.key))
    }

    suspend fun insert(setting: SettingModel) {
        checkSetting(setting)
        check(putRow(setting) > 0)
    }

    suspend fun insertAll(list: List<SettingModel>) {
        list.forEach(::checkSetting)
        putRows(list)
    }

    suspend fun update(setting: SettingModel) {
        checkSetting(setting)
        check(updateRow(setting) == 1)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putRow(setting: SettingModel): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putRows(list: List<SettingModel>)

    @Query("DELETE FROM SettingModel WHERE `key` IN (:keys)")
    abstract suspend fun deleteKeys(keys: List<String>)

    @Update
    protected abstract suspend fun updateRow(setting: SettingModel): Int

    @Query("SELECT * FROM SettingModel WHERE `key` = :key limit 1")
    abstract suspend fun query(key: String): SettingModel?

    @Query("SELECT `key` FROM SettingModel")
    abstract suspend fun keys(): List<String>

    @Query("SELECT * FROM SettingModel")
    abstract suspend fun load(): List<SettingModel>


    suspend fun set(key: String, value: String) {
        insert(SettingModel().apply {
            this.key = key
            this.value = value
        })
    }
}
