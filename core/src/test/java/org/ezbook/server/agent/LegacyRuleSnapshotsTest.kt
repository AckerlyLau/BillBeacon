/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.RuleChangeAuditModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

/** 使用升级前的扁平 JSON 和固定的 v1 确认指纹，不通过当前实现生成输入。 */
class LegacyRuleSnapshotsTest : CoreTestBase() {
    private val executor by lazy { RuleChangeExecutor(db) }

    @Test fun pendingV1MappingRevalidatesAndWritesTheOriginalAuditShape() = runBlocking<Unit> {
        db.seedDirectory()
        val dao = db.categoryMapDao()
        dao.insert(CategoryMapModel().apply { id = 41; name = "早餐"; mapName = "餐饮" })
        val card = """
            {"version":1,"summary":"调整早餐","selected":[1],"undone":false,
             "changes":[{"id":1,"type":"UPSERT_CATEGORY_MAP","before":"早餐 → 餐饮","after":"早餐 → 餐饮 - 饮品",
             "destructive":false,"impact":{"hits":0,"changed":0,"samples":[],"categoryChanges":0}}],
             "operations":[{"type":"UPSERT_CATEGORY_MAP","id":41,"mapName":"餐饮 - 饮品"}],
             "original":"85be774206e614d4525136d5bbd7c9250565a03009b46715b8006ec9c4904787"}
        """.trimIndent()
        // 同一张旧卡，分别来自主机声明顺序和 1.3.8 发布包的 DEX 字段顺序。
        val androidCard = card.replace(
            "85be774206e614d4525136d5bbd7c9250565a03009b46715b8006ec9c4904787",
            "6b035ec036ddeb2d43fac3829a689f1eb1db0fe9ba2dc8982809d1966b02eb94",
        )
        assertFalse(PlanSnapshots.restoreRule(card).expired)
        val restored = PlanSnapshots.restoreRule(androidCard)
        assertFalse(restored.expired)
        assertEquals(setOf(1), restored.selected)
        assertEquals("餐饮", dao.query("早餐")!!.mapName)
        val applied = executor.apply(restored.plan, restored.selected)
        val audit = executor.history().single()
        val old = """[{"table":"CATEGORY","id":41,"name":"早餐","mapName":"餐饮","regex":false,"sort":0,"enabled":true,"creator":"user","js":"","element":"","missing":false}]"""
        assertEquals(old, audit.beforeJson)
        assertEquals(old.replace("餐饮", "餐饮 - 饮品"), audit.afterJson)
        assertEquals("餐饮 - 饮品", dao.query("早餐")!!.mapName)
        assertTrue(PlanSnapshots.restoreRule(card).expired)
        assertTrue(PlanSnapshots.restoreRule(androidCard).expired)
        executor.rollback(applied.auditId)
        assertEquals("餐饮", dao.query("早餐")!!.mapName)
        assertFalse(PlanSnapshots.restoreRule(card).expired)
        assertFalse(PlanSnapshots.restoreRule(androidCard).expired)
    }

    @Test fun legacyMixedAuditRestoresHiddenRecognitionFieldsAndMissingPreference() = runBlocking<Unit> {
        val rules = db.ruleDao()
        rules.insert(RuleModel().apply {
            id = 8; name = "支付"; creator = "system"; enabled = false; js = "original_script"
            app = "com.example.pay"; type = "NOTICE"; systemRuleName = "receipt"; autoRecord = false; updateAt = 42
        })
        db.settingDao().set(Setting.NOTE_FORMAT, "新备注")
        fun rows(enabled: Boolean, note: String, missing: Boolean) = """
            [{"table":"DATA_RULE","id":8,"name":"支付","mapName":"","regex":false,"sort":0,"enabled":$enabled,
              "creator":"system","js":"original_script","element":"","recognition":{"app":"com.example.pay",
              "type":"NOTICE","systemRuleName":"receipt","autoRecord":$enabled,"updateAt":42},"missing":false},
             {"table":"CAPTURE_CONFIG","id":4,"name":"noteFormat","mapName":"$note","regex":false,"sort":0,
              "enabled":true,"creator":"user","js":"","element":"","missing":$missing}]
        """.trimIndent()
        val audit = RuleChangeAuditModel(summary = "停用并调整备注", operationsJson = "[]",
            beforeJson = rows(true, "旧默认备注", true), afterJson = rows(false, "新备注", false))
        val id = db.ruleChangeAuditDao().insert(audit)
        for (snapshot in listOf(audit.beforeJson, audit.afterJson)) {
            assertEquals(JsonParser.parseString(snapshot).toString(), snapshotRows(readSnapshot(snapshot)))
        }
        val details = executor.details(audit)
        assertTrue(details.any { "autoRecord=false" in it })
        assertTrue(details.any { "新备注" in it })
        assertFalse(details.any { "original_script" in it })
        executor.rollback(id)
        val row = rules.byIds(listOf(8)).single()
        assertTrue(row.enabled && row.autoRecord)
        assertEquals(42L, row.updateAt)
        assertEquals("original_script", row.js)
        assertEquals("receipt", row.systemRuleName)
        assertNull(db.settingDao().query(Setting.NOTE_FORMAT))
        assertTrue(executor.history().single().undone)
    }

    @Test fun appliedIconV1CardRejectsConflictThenRestoresOldExternalValueOnce() = runBlocking<Unit> {
        val books = db.bookNameDao()
        val icon = "builtin:book_icon_food"
        val old = "https://example.invalid/old.png"
        books.insert(BookNameModel().apply { id = 6; name = "日常"; remoteId = "A"; this.icon = icon })
        fun snapshot(value: String) = """
            [{"table":"BOOK_ICON","id":6,"name":"","mapName":"","regex":false,"sort":0,"enabled":true,
              "creator":"user","js":"","element":"","missing":false,"bookIcon":{"name":"日常","remoteId":"A","icon":"$value"}}]
        """.trimIndent()
        val audit = RuleChangeAuditModel(summary = "账本配图", appliedAt = 42,
            operationsJson = """[{"type":"UPDATE_BOOK_ICON","id":6,"iconKey":"food"}]""",
            beforeJson = snapshot(old), afterJson = snapshot(icon))
        val id = db.ruleChangeAuditDao().insert(audit)
        val card = """
            {"version":1,"summary":"账本配图","selected":[1],"auditId":$id,"appliedAt":42,"undone":false,
             "appliedSummary":"账本配图","changes":[{"id":1,"type":"UPDATE_BOOK_ICON","destructive":false,
             "impact":{"hits":0,"changed":0,"samples":[],"categoryChanges":0},
             "bookIcon":{"book":"日常","before":"external","after":"$icon"}}]}
        """.trimIndent()
        val restored = PlanSnapshots.restoreRule(card)
        assertFalse(restored.expired)
        assertEquals(BookIconPreview("日常", "external", icon), restored.plan.changes.single().bookIcon)
        assertFalse(executor.details(audit).any { old in it })
        assertEquals(JsonParser.parseString(audit.beforeJson),
            JsonParser.parseString(snapshotRows(readSnapshot(audit.beforeJson))))
        books.updateIcon(6, "改动")
        assertEquals("stale", (runCatching { executor.rollback(id) }.exceptionOrNull() as RuleValidationError).field)
        assertEquals("改动", books.getById(6)!!.icon)
        books.updateIcon(6, icon)
        executor.rollback(requireNotNull(restored.applied).auditId)
        executor.rollback(id)
        assertEquals(old, books.getById(6)!!.icon)
        assertTrue(PlanSnapshots.restoreRule(card).undone)
    }
}
