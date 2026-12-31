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

/** 图标提案的目标身份与原值。排序等无关属性既不参与冲突判断，也不会在撤销时被覆盖。 */
data class CategoryIconRow(
    val id: Long, val name: String, val parent: String, val book: String, val billType: String,
    val remoteBookId: String, val remoteId: String, val remoteParentId: String, val icon: String?,
)

private const val ICON_TARGETS = """
    c.id, c.name, c.type AS billType, c.remoteBookId, c.remoteId, c.remoteParentId,
    COALESCE((SELECT b.name FROM BookNameModel b WHERE b.remoteId = c.remoteBookId
              ORDER BY b.id DESC LIMIT 1), '') AS book,
    COALESCE((SELECT p.name FROM CategoryModel p WHERE p.remoteBookId = c.remoteBookId
              AND p.type = c.type AND p.remoteId = c.remoteParentId
              AND p.remoteId NOT IN ('', '-1', '-9998', '-9999') ORDER BY p.id DESC LIMIT 1), '') AS parent
    FROM CategoryModel c
    WHERE c.id > 0 AND c.remoteId NOT IN ('-9998', '-9999') AND c.type IN ('Expend', 'Income')
      AND TRIM(c.name) <> ''
"""

@Dao
interface CategoryDao {
    // 列目录时不加载完整图片或远端地址。确认和回滚按 ID 读取完整原值。
    @Query("SELECT SUBSTR(c.icon, 1, 80) AS icon, " + ICON_TARGETS + " ORDER BY c.id")
    suspend fun iconDirectory(): List<CategoryIconRow>

    @Query("SELECT c.icon, " + ICON_TARGETS + " AND c.id IN (:ids) ORDER BY c.id")
    suspend fun iconTargets(ids: List<Long>): List<CategoryIconRow>

    @Query("UPDATE CategoryModel SET icon = :icon WHERE id = :id")
    suspend fun updateIcon(id: Long, icon: String?): Int

    // 一木与本地已关联的同一笔以远端分类为准，保留本地商户、商品帮助匹配。
    @Query("""
        WITH linked AS (
            SELECT a.id, a.localBillId, a.remoteBillId FROM mcp_write_audit a
            WHERE :includeYiMu AND $ACTIVE_LINK AND (:endpointChangedAt=0 OR a.createdAt>:endpointChangedAt)
        ), latest AS (
            SELECT remoteBillId, MAX(id) AS auditId FROM linked GROUP BY remoteBillId
        )
        SELECT e.time, e.money, e.bookName AS book,
               CASE WHEN e.subCategory='' THEN e.category ELSE e.category || ' - ' || e.subCategory END AS category,
               COALESCE(b.shopName,'') AS merchant, COALESCE(b.shopItem,'') AS item,
               e.remark, e.location, COALESCE(NULLIF(b.channel,''),'MCP') AS channel
        FROM external_bill e LEFT JOIN latest t ON t.remoteBillId=e.remoteId
        LEFT JOIN linked l ON l.id=t.auditId
        LEFT JOIN BillInfoModel b ON b.id=l.localBillId
        WHERE :includeYiMu AND e.source='yimu_mcp' AND (:endpointChangedAt=0 OR e.syncedAt>:endpointChangedAt)
          AND e.type=:direction AND e.time<=:before
          AND e.remoteId!=:remoteId AND NOT EXISTS (SELECT 1 FROM linked WHERE remoteBillId=e.remoteId AND localBillId=:localId)
          AND e.reviewState NOT IN ('duplicate_suspected','pending')
        UNION ALL
        SELECT time, money, bookName, cateName, shopName, shopItem, remark, '', COALESCE(NULLIF(channel,''),app)
        FROM BillInfoModel
        WHERE groupId=-1 AND state IN ('Edited','Synced') AND time<=:before AND id!=:localId
          AND type LIKE :billType || '%'
          AND id NOT IN (SELECT l.localBillId FROM linked l JOIN external_bill e
                         ON e.remoteId=l.remoteBillId AND e.source='yimu_mcp'
                         WHERE :endpointChangedAt=0 OR e.syncedAt>:endpointChangedAt)
    """)
    suspend fun samples(
        direction: String, billType: String, before: Long, remoteId: String, localId: Long,
        includeYiMu: Boolean, endpointChangedAt: Long,
    ): List<CategorySample>


    //根据条件查询
    @Query("SELECT * FROM CategoryModel WHERE remoteBookId=:book AND type = :type AND remoteParentId=:parent ORDER BY sort ASC, id ASC")
    suspend fun load(book: String, type: String, parent: String): List<CategoryModel>

    @Query("SELECT * FROM CategoryModel WHERE remoteBookId=:book AND type = :type ORDER BY sort ASC, id ASC")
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
    suspend fun deleteRow(id: Long): Int

    @Query("DELETE FROM CategoryModel WHERE remoteBookId=:book AND type=:type AND remoteParentId=:parent")
    suspend fun deleteChildren(book: String, type: String, parent: String)

    @Transaction
    suspend fun delete(id: Long): Int {
        val row = getById(id) ?: return 0
        if (row.remoteId.isNotBlank() && row.remoteId != "-1") {
            deleteChildren(row.remoteBookId, row.type.name, row.remoteId)
        }
        return deleteRow(id)
    }

    @Query("DELETE FROM CategoryModel WHERE remoteBookId=:book")
    suspend fun clearBook(book: String)

    @Transaction
    suspend fun replaceBook(remoteBookId: String, data: List<CategoryModel>) {
        require(data.all { it.remoteBookId == remoteBookId })
        clearBook(remoteBookId)
        data.forEach { insert(it) }
    }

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
