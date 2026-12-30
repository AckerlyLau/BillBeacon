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

import androidx.room.withTransaction

import org.ezbook.server.constant.Setting
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.AssetsModel

object AssetsAPI {
    suspend fun swapOrder(firstId: Long, secondId: Long): Boolean = coreCall(false) {
        Db.get().assetsDao().swapOrder(firstId, secondId)
    }

    suspend fun list(): List<AssetsModel> = coreCall(emptyList()) { Db.get().assetsDao().load() }

    suspend fun put(data: ArrayList<AssetsModel>, md5: String) = coreCall(Unit) {
        Db.get().assetsDao().put(data.toTypedArray())
        SettingAPI.set(Setting.HASH_ASSET, md5)
    }

    suspend fun getByName(name: String): AssetsModel? = coreCall(null) { Db.get().assetsDao().query(name) }

    class DuplicateName : IllegalArgumentException()

    suspend fun save(asset: AssetsModel, keepOrder: Boolean = false): Long = coreCall(0L) {
        saveChecked(asset, keepOrder)
    }

    /** 编辑器需要区分重名和保存失败。旧库中已有的同名账户仍允许只调整图标等其他字段。 */
    suspend fun saveChecked(asset: AssetsModel, keepOrder: Boolean = true): Long {
        val db = Db.get()
        return db.withTransaction {
            val dao = db.assetsDao()
            val name = asset.name.trim()
            val current = if (asset.id > 0) dao.getById(asset.id) ?: return@withTransaction 0L else null
            if (current?.name != name && dao.nameExists(name, asset.id)) throw DuplicateName()
            asset.name = name
            dao.save(asset, keepOrder)
        }
    }

    suspend fun getByIds(ids: List<Long>): List<AssetsModel> = coreCall(emptyList()) {
        Db.get().assetsDao().getByIds(ids)
    }

    suspend fun updateIcon(id: Long, icon: String): Boolean = coreCall(false) {
        Db.get().assetsDao().updateIcon(id, icon) == 1
    }

    suspend fun delete(assetId: Long): Long = coreCall(0L) {
        if (assetId > 0 && Db.get().assetsDao().delete(assetId) > 0) assetId else 0L
    }

    suspend fun getById(assetId: Long): AssetsModel? = coreCall(null) { Db.get().assetsDao().getById(assetId) }

    suspend fun updateSort(rows: List<AssetsModel>): Boolean = coreCall(false) {
        val db = Db.get()
        db.withTransaction {
            rows.forEach { check(db.assetsDao().updateSort(it.id, it.sort) == 1) }
        }
        true
    }
}
