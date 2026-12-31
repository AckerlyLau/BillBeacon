/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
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
import org.ezbook.server.db.model.TagModel

object TagAPI {
    private val dao get() = Db.get().tagDao()

    suspend fun list(page: Int, pageSize: Int, searchKeyword: String = ""): List<TagModel> =
        coreCall(emptyList()) {
            val offset = (page - 1) * pageSize
            when {
                pageSize == 0 -> dao.list()
                searchKeyword.isNotEmpty() -> dao.search(searchKeyword, pageSize, offset)
                else -> dao.load(pageSize, offset)
            }
        }

    suspend fun all(): List<TagModel> = list(1, 0)

    sealed interface SaveResult {
        data class Saved(val id: Long) : SaveResult
        data object NameTaken : SaveResult
        data object Failed : SaveResult
    }

    suspend fun put(model: TagModel): SaveResult = coreCall(SaveResult.Failed) {
        val db = Db.get()
        db.withTransaction {
            val tags = db.tagDao()
            val existing = tags.queryByName(model.name)
            when {
                existing != null && existing.id != model.id -> SaveResult.NameTaken
                model.id == 0L -> SaveResult.Saved(tags.insert(model))
                tags.update(model) == 1 -> SaveResult.Saved(model.id)
                else -> SaveResult.Failed
            }
        }
    }

    suspend fun remove(id: Long) = coreCall(Unit) { dao.delete(id) }
    suspend fun getById(id: Long): TagModel? = coreCall(null) { dao.query(id) }
    suspend fun count(): Int = coreCall(0) { dao.count() }

    suspend fun checkNameAvailable(name: String, excludeId: Long = 0): Boolean = coreCall(false) {
        val existing = dao.queryByName(name)
        existing == null || existing.id == excludeId
    }

    suspend fun getGroups(): List<String> = all().map { it.group.ifEmpty { "其他" } }
        .distinct().sortedBy { it != "其他" }

    /** 返回本次新增的主键。全部重名是成功的空列表；空输入或数据库失败返回 null。 */
    suspend fun batchInsert(tags: List<TagModel>, md5: String = ""): List<Long>? = coreCall(null) {
        if (tags.isEmpty()) return@coreCall null
        val db = Db.get()
        db.withTransaction {
            val table = db.tagDao()
            val names = table.list().mapTo(mutableSetOf()) { it.name }
            val rows = tags.filter { names.add(it.name) }.map { tag ->
                TagModel().apply { name = tag.name; group = tag.group }
            }
            val inserted = table.batchInsert(rows)
            if (md5.isNotEmpty()) db.settingDao().set(Setting.HASH_TAG, md5)
            inserted
        }
    }
}
