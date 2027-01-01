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
import androidx.room.Update
import org.ezbook.server.db.model.RuleModel

// 全局自动记账开关和单条切换都不能放行存疑、忽略规则。兼容无表单的旧规则。
private const val AUTO_RECORD = """CASE WHEN creator = 'user'
    AND json_extract(CASE WHEN json_valid(struct) THEN struct END, '$.action') IN ('uncertain','ignore')
    THEN 0 ELSE :autoRecord END"""

/** 云规则重排和保留开关只需读取这些字段，事务内无需再读全部脚本。 */
data class SystemRuleSlot(
    val id: Int, val systemRuleName: String, val name: String, val app: String, val type: String, val enabled: Boolean,
)

@Dao
interface RuleDao {
    @Query("SELECT * FROM RuleModel WHERE id IN (:ids) ORDER BY id")
    suspend fun byIds(ids: List<Int>): List<RuleModel>

    // 助手检索只投影表单和元数据，既不加载脚本，也不向助手提供云规则的内部结构。
    @Query("""
        SELECT id, app, type, name, creator, enabled, autoRecord, updateAt,
               '' AS js, '' AS systemRuleName, CASE WHEN creator='user' THEN struct ELSE '' END AS struct
        FROM RuleModel WHERE (:creator IS NULL OR creator=:creator) AND (:app IS NULL OR app=:app)
          AND (:type IS NULL OR type=:type) AND (:enabledOnly=0 OR enabled=1)
          AND (instr(lower(name),lower(:keyword))>0 OR instr(lower(app),lower(:keyword))>0)
        ORDER BY enabled DESC,id DESC LIMIT :limit OFFSET :offset
    """)
    suspend fun searchForms(
        creator: String?, app: String?, type: String?, enabledOnly: Boolean,
        keyword: String, limit: Int, offset: Int,
    ): List<RuleModel>

    @Query("SELECT id,systemRuleName,name,app,type,enabled FROM RuleModel WHERE creator='system' ORDER BY id DESC")
    suspend fun systemSlots(): List<SystemRuleSlot>


    @Query(
        """
    SELECT * FROM RuleModel 
    WHERE (:app IS NULL OR app = :app )
    AND (:type IS NULL OR type = :type)
    AND (:searchTerm IS NULL OR name LIKE '%' || :searchTerm || '%')
    AND (:creator IS NULL OR :creator = '' OR creator = :creator)
    ORDER BY enabled DESC,id DESC 
    LIMIT :limit 
    OFFSET :offset
"""
    )
    suspend fun loadByAppAndFilters(
        limit: Int,
        offset: Int,
        app: String? = null,
        type: String? = null,
        searchTerm: String? = null,
        creator: String? = null
    ): List<RuleModel>

    //查询所有启用的规则，用于JS执行
    @Query("SELECT * FROM RuleModel WHERE app = :app AND type = :type AND enabled = 1 ORDER BY id DESC")
    suspend fun loadAllEnabled(app: String, type: String): List<RuleModel>

    //查询所有禁用的规则，用于命中即丢弃的场景
    @Query("SELECT * FROM RuleModel WHERE app = :app AND type = :type AND enabled = 0 ORDER BY id DESC")
    suspend fun loadAllDisabled(app: String, type: String): List<RuleModel>

    //按创建者查询所有启用的规则（系统/用户），用于JS执行
    @Query("SELECT * FROM RuleModel WHERE app = :app AND type = :type AND enabled = 1 AND creator = :creator ORDER BY id DESC")
    suspend fun loadAllEnabledByCreator(app: String, type: String, creator: String): List<RuleModel>

    //按创建者查询所有禁用的规则（系统/用户），用于命中即丢弃的场景
    @Query("SELECT * FROM RuleModel WHERE app = :app AND type = :type AND enabled = 0 AND creator = :creator ORDER BY id DESC")
    suspend fun loadAllDisabledByCreator(
        app: String,
        type: String,
        creator: String
    ): List<RuleModel>


    @Insert
    suspend fun insert(rule: RuleModel): Long

    @Update
    suspend fun update(rule: RuleModel): Int

    // 助手切换识别开关时不重写云脚本、历史表单和版本信息。
    @Query("UPDATE RuleModel SET enabled=:enabled, autoRecord=$AUTO_RECORD WHERE id=:id")
    suspend fun updateFlags(id: Int, enabled: Boolean, autoRecord: Boolean): Int

    @Query("""
        UPDATE RuleModel SET enabled=0 WHERE id=(
            SELECT id FROM RuleModel WHERE app=:app AND name=:name AND (:type='' OR type=:type)
            ORDER BY enabled DESC, creator='user' DESC, id DESC LIMIT 1
        )
    """)
    suspend fun disableExact(app: String, name: String, type: String): Int

    @Query("UPDATE RuleModel SET autoRecord = $AUTO_RECORD")
    suspend fun updateAllAutoRecord(autoRecord: Boolean)

    @Query("DELETE FROM RuleModel WHERE id = :id")
    suspend fun delete(id: Int): Int

    @Query("SELECT app FROM RuleModel")
    suspend fun queryApps(): List<String>

    @Query("SELECT app FROM RuleModel WHERE (:creator IS NULL OR :creator = '' OR creator = :creator)")
    suspend fun queryAppsByCreator(creator: String? = null): List<String>

    @Query("SELECT * FROM RuleModel WHERE creator = 'system' ORDER BY id DESC")
    suspend fun loadAllSystem(): List<RuleModel>


    @Query("SELECT * FROM RuleModel WHERE app = :app AND type = :type AND name = :name AND creator=:creator ORDER BY id DESC limit 1")
    suspend fun query(type: String, app: String, name: String, creator: String): RuleModel?

    @Query("SELECT * FROM RuleModel WHERE name = :name AND creator = 'system' ORDER BY id DESC limit 1")
    suspend fun loadSystemRule(name: String): RuleModel?

}
