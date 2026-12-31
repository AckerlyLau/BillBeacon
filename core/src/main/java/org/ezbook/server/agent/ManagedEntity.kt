/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.annotations.SerializedName
import org.ezbook.server.db.AppDatabase
import org.ezbook.server.db.dao.CategoryIconRow
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.rule.CategoryRuleSpec

/** 预览、复验与撤销使用相同的值对象。负 ID 只在预览期间标识新记录。 */
internal sealed interface ManagedEntity {
    val id: Long
    val table: RuleTable
    val key get() = table to id
    fun description(other: ManagedEntity? = null): String
    suspend fun remove(db: AppDatabase)
    suspend fun save(db: AppDatabase, previous: ManagedEntity?): ManagedEntity
}

internal sealed interface BillEntity : ManagedEntity {
    val sort: Int get() = 0
    val enabled: Boolean get() = true
}

internal data class CategoryRule(
    override val id: Long, override val sort: Int, override val enabled: Boolean = true,
    val creator: String = "user", val js: String, val element: String,
) : BillEntity {
    override val table get() = RuleTable.RULE

    override fun description(other: ManagedEntity?) = with(CategoryRuleSpec.parse(element)) {
        val criteria = conditions.mapIndexed { i, c ->
            (if (i == 0) "" else if (isAnd(i)) " ∧ " else " ∨ ") + c["text"]?.toString().orEmpty()
        }.joinToString("")
        "$criteria → $book / $category" + (if (remark.isBlank()) "" else " · $remark") +
            "  #$sort " + if (enabled) "✓" else "⊘"
    }

    override suspend fun remove(db: AppDatabase) { db.categoryRuleDao().delete(id) }
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?) =
        copy(id = db.categoryRuleDao().insertExact(CategoryRuleModel().also {
            it.id = id.coerceAtLeast(0); it.enabled = enabled; it.sort = sort
            it.creator = creator; it.js = js; it.element = element
        }))
}

internal sealed interface Mapping : BillEntity {
    val name: String
    val mapName: String
}

internal data class CategoryMapping(
    override val id: Long, override val name: String, override val mapName: String,
) : Mapping {
    override val table get() = RuleTable.CATEGORY
    override fun description(other: ManagedEntity?) = "$name → $mapName"
    override suspend fun remove(db: AppDatabase) { db.categoryMapDao().delete(id) }
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?) =
        copy(id = db.categoryMapDao().insert(CategoryMapModel().also {
            it.id = id.coerceAtLeast(0); it.name = name; it.mapName = mapName
        }))
}

internal data class AssetMapping(
    override val id: Long, override val name: String, override val mapName: String,
    val regex: Boolean, override val sort: Int,
) : Mapping {
    override val table get() = RuleTable.ASSET
    override fun description(other: ManagedEntity?) = (if (regex) "ƒ " else "") + "$name → $mapName  #$sort"

    fun assetMapping(rowId: Long = id) = AssetsMapModel().also {
        it.id = rowId; it.name = name; it.mapName = mapName
        it.regex = regex; it.sort = sort
    }

    override suspend fun remove(db: AppDatabase) { db.assetsMapDao().delete(id) }
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?) =
        copy(id = db.assetsMapDao().insert(assetMapping(id.coerceAtLeast(0))))
}

internal data class RecognitionRule(
    override val id: Long, val name: String, val enabled: Boolean, val creator: String = "user",
    val js: String, val element: String, val recognition: RecognitionState,
) : ManagedEntity {
    override val table get() = RuleTable.DATA_RULE
    override fun description(other: ManagedEntity?) = recognitionDescription()
    override suspend fun remove(db: AppDatabase) { db.ruleDao().delete(id.toInt()) }
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?): RecognitionRule {
        val dao = db.ruleDao()
        if (previous is RecognitionRule && previous.copy(enabled = enabled,
                recognition = previous.recognition.copy(autoRecord = recognition.autoRecord)) == this) {
            check(dao.updateFlags(id.toInt(), enabled, recognition.autoRecord) == 1)
            return this
        }
        // 云端规则仅可更改开关。事务内复核同一应用、来源与名称是否已被另一条本地规则占用。
        if (creator != "user") invalid("creator")
        val same = dao.query(recognition.type, recognition.app, name, "user")
        if (same != null && same.id.toLong() != id) invalid("duplicate")
        if (previous == null) return copy(id = dao.insert(recognitionModel()))
        check(dao.update(recognitionModel()) == 1)
        return this
    }
}

/** 审计完成后由执行器批量发布偏好。missing 区分恢复默认和显式空值。 */
internal data class CaptureConfig(
    override val id: Long,
    @SerializedName("name") val field: String,
    @SerializedName("mapName") val value: String,
    val missing: Boolean,
) : ManagedEntity {
    override val table get() = RuleTable.CAPTURE_CONFIG
    override suspend fun remove(db: AppDatabase) = Unit
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?) = this
    override fun description(other: ManagedEntity?): String {
        if (field == CaptureKey.NOTE.field || other !is CaptureConfig) return "$field → $value"
        // 监听名单可能很长，确认卡片的 −/+ 行只列出本次增删。
        val entries = value.csvEntries()
        val diff = entries - other.value.csvEntries().toSet()
        return "$field (${entries.size})" + if (diff.isEmpty()) "" else " · ${diff.joinToString(", ")}"
    }
}

internal sealed interface IconEntity : ManagedEntity {
    val icon: String?
    fun withIcon(value: String): IconEntity
    override suspend fun remove(db: AppDatabase) = Unit // 仅就地更新，绝不删除原记录。
    override suspend fun save(db: AppDatabase, previous: ManagedEntity?): IconEntity {
        val count = when (this) {
            is CategoryIcon -> db.categoryDao().updateIcon(id, icon)
            is BookIcon -> db.bookNameDao().updateIcon(id, icon)
            is AssetIcon -> db.assetsDao().updateIcon(id, icon)
        }
        check(count == 1)
        return this
    }
}

internal data class CategoryIcon(override val id: Long, val categoryIcon: CategoryIconRow) : IconEntity {
    override val table get() = RuleTable.CATEGORY_ICON
    override val icon get() = categoryIcon.icon
    override fun withIcon(value: String) = copy(categoryIcon = categoryIcon.copy(icon = value))
    override fun description(other: ManagedEntity?) = categoryIcon.description()
}

internal data class BookIcon(override val id: Long, val bookIcon: BookIconState) : IconEntity {
    override val table get() = RuleTable.BOOK_ICON
    override val icon get() = bookIcon.icon
    override fun withIcon(value: String) = copy(bookIcon = bookIcon.copy(icon = value))
    override fun description(other: ManagedEntity?) = bookIcon.description()
}

internal data class AssetIcon(override val id: Long, val assetIcon: AssetIconState) : IconEntity {
    override val table get() = RuleTable.ASSET_ICON
    override val icon get() = assetIcon.icon
    override fun withIcon(value: String) = copy(assetIcon = assetIcon.copy(icon = value))
    override fun description(other: ManagedEntity?) = assetIcon.description()
}
