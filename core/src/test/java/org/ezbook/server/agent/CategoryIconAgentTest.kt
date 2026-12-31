/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.CategoryIconCatalog
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CategoryIconAgentTest : CoreTestBase() {
    private lateinit var registry: AgentToolRegistry
    private lateinit var executor: RuleChangeExecutor
    private val dao get() = db.categoryDao()

    @Before fun directory() = runBlocking {
        db.seedDirectory()
        registry = AgentToolRegistry(db)
        executor = RuleChangeExecutor(db)
    }

    private suspend fun read(name: String, args: JsonObject = obj()): JsonObject {
        val result = registry.call(name, args)
        assertNull(result.plan)
        assertNull(result.writePlan)
        assertTrue(result.content.toByteArray().size <= 16 * 1024)
        return JsonParser.parseString(result.content).asJsonObject
    }

    private suspend fun add(remote: String, label: String, book: String = "A", parent: String = "-1") =
        dao.insert(CategoryModel().apply {
            remoteBookId = book
            remoteParentId = parent
            remoteId = remote
            type = BillType.Expend
            name = label
        })

    private fun change(id: Long, key: String = "coffee") =
        obj("type" to "UPDATE_CATEGORY_ICON", "id" to id, "iconKey" to key)

    private suspend fun propose(ops: List<JsonObject>) =
        registry.call(PROPOSE, obj("summary" to "匹配分类图标", "operations" to ops))

    private suspend fun plan(vararg ops: JsonObject) = requireNotNull(propose(ops.toList()).plan)

    private suspend fun rejected(vararg ops: JsonObject) {
        val result = propose(ops.toList())
        assertNull(result.plan)
        assertEquals("validation", JsonParser.parseString(result.content).asJsonObject["error"].asString)
    }

    @Test fun fullDirectoryFitsInOneResultAndMatchesNamesKeysAndKeywords() = runBlocking {
        val result = read(BUILTIN_ICONS)
        assertEquals(97, result["total"].asInt)
        assertFalse(result["truncated"].asBoolean)
        val items = result.getAsJsonArray("items").map { it.asJsonObject }
        assertEquals(CategoryIconCatalog.entries.map { it.key }, items.map { it["key"].asString })
        for ((entry, item) in CategoryIconCatalog.entries.zip(items)) {
            assertEquals(entry.zhName, item["name"].asString)
            assertEquals(entry.keywords, item["keywords"].asString)
        }
        for (text in listOf("COFFEE", "Drinks", "饮品", "咖啡")) {
            val matches = read(BUILTIN_ICONS, obj("keyword" to text)).getAsJsonArray("items")
            assertTrue(matches.any { it.asJsonObject["key"].asString == "coffee" })
            assertTrue(matches.size() < 97)
        }
        assertEquals(0, read(BUILTIN_ICONS, obj("keyword" to "不存在的内置图标"))["total"].asInt)
    }

    @Test fun directoryUsesBookAndDirectionSkipsVirtualRowsAndConcealsExternalUrls() = runBlocking {
        val drinks = dao.all().single { it.name == "饮品" }
        dao.updateIcon(drinks.id, " \t")
        val salary = dao.all().single { it.name == "工资" }
        dao.updateIcon(salary.id, "builtin:cate_icon_gold")
        val trip = dao.all().single { it.name == "旅行" }
        val privateUrl = "https://icons.example.invalid/trip?token=synthetic-private"
        dao.updateIcon(trip.id, privateUrl)
        add("-9998", "添加")
        add("-9999", "面板")
        add("1", "家庭餐费", book = "B")
        add("2", "饮品", book = "B", parent = "1")
        val missing = read(CATEGORY_ICONS)
        assertEquals(4, missing["total"].asInt)
        assertTrue(missing.getAsJsonArray("items").all { it.asJsonObject["currentIcon"].asString.isEmpty() })
        val first = read(CATEGORY_ICONS, obj("book" to "日常", "limit" to 1))
        assertTrue(first["truncated"].asBoolean)
        val next = read(CATEGORY_ICONS, obj("book" to "日常", "offset" to first["nextOffset"].asInt))
        val item = next.getAsJsonArray("items").single().asJsonObject
        assertEquals(drinks.id, item["id"].asLong)
        assertEquals("餐饮 - 饮品", item["path"].asString)
        assertEquals("日常", item["book"].asString)
        assertEquals("Expend", item["billType"].asString)
        assertFalse(next["truncated"].asBoolean)
        assertTrue(missing.toString().contains("家庭餐费 - 饮品"))
        val income = read(CATEGORY_ICONS, obj("billType" to "Income", "missingOnly" to false))
        assertEquals("builtin:cate_icon_gold", income.getAsJsonArray("items").single().asJsonObject["currentIcon"].asString)
        val all = read(CATEGORY_ICONS, obj("missingOnly" to false))
        assertEquals(6, all["total"].asInt)
        assertFalse(all.toString().contains("icons.example"))
        assertFalse(all.toString().contains("synthetic-private"))
        assertEquals("validation", read(CATEGORY_ICONS, obj("billType" to "expense"))["error"].asString)
        rejected(change(trip.id))
        assertEquals(privateUrl, dao.getById(trip.id)!!.icon)
        assertTrue(executor.history().isEmpty())
    }

    @Test fun proposalsOnlyAcceptAnExactKeyAndOneExistingRealTargetPerOperation() = runBlocking {
        val id = dao.all().first().id
        val plus = add("-9998", "添加")
        val panel = add("-9999", "面板")
        val unknown = listOf("", " Coffee ", "COFFEE", "unknown", "☕", "builtin:cate_icon_coffee",
            "https://icons.example.invalid/coffee.png")
        for (key in unknown) rejected(change(id, key))
        for (other in listOf(0L, -1L, plus, panel, 999L)) rejected(change(other))
        for (field in listOf("book", "name", "icon", "category", "remoteBookId", "js")) {
            rejected(change(id).apply { addProperty(field, "修改") })
        }
        rejected(change(id).apply { remove("iconKey") })
        rejected(change(id).apply { addProperty("id", id.toString()) })
        rejected(change(id), change(id, "dining"))
        rejected(change(id), assetOp())
        rejected(mapOp(), change(id))
        rejected(*Array(21) { assetOp("账户$it") })
        rejected()
        dao.updateIcon(id, "builtin:cate_icon_coffee")
        rejected(change(id))
        assertTrue(executor.history().isEmpty())
    }

    @Test fun selectionUpdatesOnlyIconsAndUndoRestoresNullEmptyExternalAndBuiltinValues() = runBlocking {
        val ids = dao.all().sortedBy { it.id }.map { it.id } + add("5", "购书")
        val link = "https://icons.example.invalid/salary.png"
        val old = listOf(null, "", link, "builtin:cate_icon_gold", null)
        ids.zip(old).forEach { (id, value) -> dao.updateIcon(id, value) }
        val billId = db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, money = 31.0,
            bookName = "日常", cateName = "餐饮 - 饮品", time = System.currentTimeMillis()))
        suspend fun icons() = ids.map { dao.getById(it)!!.icon }
        val preview = plan(*ids.map { change(it) }.toTypedArray())
        assertEquals(old, icons())
        assertTrue(executor.history().isEmpty())
        assertTrue(preview.corrections.isEmpty())
        assertTrue(preview.changes.all { it.impact.changed == 0 && !it.destructive })
        assertEquals(CategoryIconPreview("餐饮 - 饮品", "日常", "", "builtin:cate_icon_coffee"),
            preview.changes[1].categoryIcon)
        assertEquals("external", preview.changes[2].categoryIcon!!.before)
        assertEquals(link, (preview.mutations[2].before as CategoryIcon).icon)
        assertFalse(preview.changes[2].before!!.contains(link))
        val applied = executor.apply(preview, setOf(1, 2, 3, 4))
        assertTrue(applied.corrections.isEmpty())
        assertEquals(List(4) { "builtin:cate_icon_coffee" } + listOf(null), icons())
        val audit = executor.history().single()
        assertTrue(audit.summary.startsWith("4/5 · "))
        assertFalse("购书" in audit.summary)
        for (data in listOf(audit.operationsJson, audit.beforeJson, audit.afterJson)) {
            assertEquals(4, JsonParser.parseString(data).asJsonArray.size())
        }
        assertFalse(executor.details(audit).any { link in it })
        assertTrue(executor.details(audit).any { "餐饮 - 饮品" in it })
        assertEquals("餐饮 - 饮品", db.billInfoDao().queryId(billId)!!.cateName)
        assertTrue(db.ruleRows().isEmpty())
        val changedSort = dao.getById(ids.first())!!.apply { sort = 12 }
        dao.update(changedSort)
        RuleChangeExecutor(db).rollback(applied.auditId)
        executor.rollback(applied.auditId)
        assertEquals(old, icons())
        assertEquals(12, dao.getById(ids.first())!!.sort)
        assertTrue(executor.history().single().undone)
    }

    @Test fun fiftyRealTargetsApplyAndUndoTogetherAndLongPageResumesAtFirstUnseenId() = runBlocking {
        db.bookNameDao().insertOrReplace(BookNameModel().apply {
            remoteId = "C"
            name = "家庭专项支出与日常预算共同管理的年度分类账本"
        })
        val ids = (1..51).map { add("bulk$it", "家庭生活消费".repeat(13) + it, book = "C") }
        val ops = ids.map { change(it) }
        rejected(*ops.toTypedArray())
        val first = read(CATEGORY_ICONS, obj("limit" to 50))
        val pageSize = first.getAsJsonArray("items").size()
        assertTrue(pageSize in 1..49)
        assertEquals(pageSize, first["nextOffset"].asInt)
        val second = read(CATEGORY_ICONS, obj("offset" to pageSize))
        val seen = listOf(first, second).flatMap { it.getAsJsonArray("items").map { item -> item.asJsonObject["id"].asLong } }
        assertEquals(dao.all().map { it.id }.sorted(), seen)
        val preview = requireNotNull(propose(ops.take(50)).plan)
        assertEquals(50, preview.changes.size)
        val applied = executor.apply(preview, preview.changes.map { it.id }.toSet())
        assertEquals(50, dao.all().count { it.icon == "builtin:cate_icon_coffee" })
        assertNull(dao.getById(ids.last())!!.icon)
        executor.rollback(applied.auditId)
        assertTrue(dao.all().all { it.icon == null })
    }

    @Test fun changedParentOrIconBlocksStaleApplicationAndLaterEditBlocksWholeRollback() = runBlocking {
        val parent = dao.all().single { it.name == "餐饮" }
        val drinks = dao.all().single { it.name == "饮品" }
        val trip = dao.all().single { it.name == "旅行" }
        val ops = arrayOf(change(trip.id), change(drinks.id))
        val preview = plan(*ops)
        dao.update(parent.apply { name = "外食" })
        assertTrue(runCatching { executor.apply(preview, setOf(1, 2)) }.exceptionOrNull() is RuleValidationError)
        assertNull(dao.getById(trip.id)!!.icon)
        assertTrue(executor.history().isEmpty())
        val revised = plan(*ops)
        dao.updateIcon(drinks.id, "builtin:cate_icon_meal")
        assertTrue(runCatching { executor.apply(revised, setOf(1, 2)) }.exceptionOrNull() is RuleValidationError)
        val applied = executor.apply(plan(*ops), setOf(1, 2))
        dao.updateIcon(drinks.id, "builtin:cate_icon_fruit")
        assertTrue(runCatching { executor.rollback(applied.auditId) }.exceptionOrNull() is RuleValidationError)
        assertEquals("builtin:cate_icon_fruit", dao.getById(drinks.id)!!.icon)
        assertEquals("builtin:cate_icon_coffee", dao.getById(trip.id)!!.icon)
        assertFalse(executor.history().single().undone)
    }

    @Test fun racingConfirmationsHaveOneWinnerAndOnlyOneAudit() = runBlocking {
        val id = dao.all().first().id
        val a = plan(change(id))
        val b = plan(change(id, "dining"))
        val results = listOf(a, b).map { candidate ->
            async { runCatching { executor.apply(candidate, setOf(1)) } }
        }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is RuleValidationError)
        val audit = executor.history().single()
        assertEquals(results.single { it.isSuccess }.getOrThrow().auditId, audit.id)
        executor.rollback(audit.id)
        assertNull(dao.getById(id)!!.icon)
    }

    @Test fun failureOnSecondIconLeavesNoPartialUpdatesOrAudit() = runBlocking {
        val ids = dao.all().sortedBy { it.id }.map { it.id }
        val preview = plan(change(ids[0]), change(ids[1]))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER deny_icon BEFORE UPDATE OF icon ON CategoryModel " +
                "WHEN OLD.id = ${ids[1]} BEGIN SELECT RAISE(ABORT,'deny'); END"
        )
        assertTrue(runCatching { executor.apply(preview, setOf(1, 2)) }.isFailure)
        assertTrue(dao.all().all { it.icon == null })
        assertTrue(executor.history().isEmpty())
    }
}
