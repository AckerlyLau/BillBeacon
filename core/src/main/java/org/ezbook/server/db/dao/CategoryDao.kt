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
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import org.ezbook.server.db.model.CategoryModel


/** 历史分类只需这些列，不加载账户、原始报文、合并快照或上次 AI 提示。 */
data class CategorySample(
    val time: Long, val money: Double, val book: String, val category: String,
    val merchant: String, val item: String, val remark: String, val location: String, val channel: String,
)

@Dao
interface CategoryDao {
    // 一木与本地已关联的同一笔以远端分类为准，保留本地商户、商品帮助匹配。
    @Query("""
        WITH linked AS (
            SELECT a.localBillId, a.remoteBillId FROM mcp_write_audit a WHERE $ACTIVE_LINK
        )
        SELECT e.time, e.money, e.bookName AS book,
               CASE WHEN e.subCategory='' THEN e.category ELSE e.category || ' - ' || e.subCategory END AS category,
               COALESCE(b.shopName,'') AS merchant, COALESCE(b.shopItem,'') AS item,
               e.remark, e.location, COALESCE(NULLIF(b.channel,''),'MCP') AS channel
        FROM external_bill e LEFT JOIN linked l ON l.remoteBillId=e.remoteId
        LEFT JOIN BillInfoModel b ON b.id=l.localBillId
        WHERE e.source='yimu_mcp' AND e.type=:direction AND e.time<=:before
          AND e.remoteId!=:remoteId AND (l.localBillId IS NULL OR l.localBillId!=:localId)
          AND e.reviewState NOT IN ('duplicate_suspected','pending')
        UNION ALL
        SELECT time, money, bookName, cateName, shopName, shopItem, remark, '', COALESCE(NULLIF(channel,''),app)
        FROM BillInfoModel
        WHERE groupId=-1 AND state IN ('Edited','Synced') AND time<=:before AND id!=:localId
          AND type LIKE :billType || '%'
          AND id NOT IN (SELECT l.localBillId FROM linked l JOIN external_bill e
                         ON e.remoteId=l.remoteBillId AND e.source='yimu_mcp')
    """)
    suspend fun samples(direction: String, billType: String, before: Long, remoteId: String, localId: Long): List<CategorySample>


    //根据条件查询
    @Query("SELECT * FROM CategoryModel WHERE remoteBookId=:book AND type = :type AND remoteParentId=:parent ORDER BY id ")
    suspend fun load(book: String, type: String, parent: String): List<CategoryModel>

    @Query("SELECT * FROM CategoryModel WHERE remoteBookId=:book AND type = :type ORDER BY id")
    suspend fun loadByBookAndType(book: String, type: String): List<CategoryModel>

    @Query("SELECT * FROM CategoryModel WHERE name =:name AND (:book IS NULL OR  remoteBookId = :book) AND (:type IS NULL OR  type = :type) ORDER BY id DESC LIMIT 1")
    suspend fun getByName(book: String?, type: String?, name: String): CategoryModel?

    @Query("SELECT * FROM CategoryModel WHERE id = :id")
    suspend fun getById(id: Long): CategoryModel?

    @Insert
    suspend fun insert(log: CategoryModel): Long

    @Update
    suspend fun update(category: CategoryModel): Int

    @Query("DELETE FROM CategoryModel WHERE id = :id")
    suspend fun delete(id: Long): Int

    @Query("DELETE FROM CategoryModel")
    suspend fun clear()

    @Transaction
    suspend fun put(data: Array<CategoryModel>) {
        clear()
        data.forEach {
            insert(it)
        }
    }

    @Query("SELECT * FROM CategoryModel")
    suspend fun all(): List<CategoryModel>
}
