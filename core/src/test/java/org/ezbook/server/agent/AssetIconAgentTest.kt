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
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.Currency
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class AssetIconAgentTest : CoreTestBase() {
    private val assets get() = db.assetsDao()
    private val tools by lazy { AgentToolRegistry(db) }
    private val executor by lazy { RuleChangeExecutor(db) }

    private suspend fun add(label: String, image: String = "", kind: AssetsType = AssetsType.NORMAL) =
        assets.insert(AssetsModel().apply {
            name = label
            icon = image
            type = kind
            extras = "private-asset-data"
            currency = Currency.USD
            sort = 3
        })

    private fun icon(id: Long, key: String = "cash") =
        obj("type" to "UPDATE_ASSET_ICON", "id" to id, "iconKey" to key)

    private suspend fun read(name: String, args: JsonObject = obj()): JsonObject {
        val result = tools.call(name, args)
        assertNull(result.plan)
        assertNull(result.writePlan)
        assertTrue(result.content.toByteArray().size <= MAX_TOOL_BYTES)
        return JsonParser.parseString(result.content).asJsonObject
    }

    private suspend fun propose(vararg ops: JsonObject) = tools.call(PROPOSE,
        obj("summary" to "为资产选图标", "operations" to ops.toList()))

    private suspend fun reject(vararg ops: JsonObject) {
        val result = propose(*ops)
        assertNull(result.plan)
        assertEquals("validation", JsonParser.parseString(result.content).asJsonObject["error"].asString)
    }

    @Test fun catalogSupportsKeywordAndListsOnlyAssetIcons() = runBlocking {
        val result = read(BUILTIN_ASSET_ICONS)
        assertEquals(26, result["total"].asInt)
        assertFalse(result["truncated"].asBoolean)
        assertEquals(AssetIconCatalog.entries.map { obj("key" to it.key, "name" to it.zhName, "keywords" to it.keywords) },
            result.getAsJsonArray("items").toList())
        for (query in listOf("现金", "CASH", "banknotes")) {
            val hits = read(BUILTIN_ASSET_ICONS, obj("keyword" to query)).getAsJsonArray("items")
            assertTrue(hits.size() in 1..25)
            assertTrue(hits.any { it.asJsonObject["key"].asString == "cash" })
        }
        assertEquals(0, read(BUILTIN_ASSET_ICONS, obj("keyword" to "无匹配内容"))["total"].asInt)
    }

    @Test fun directoryPaginatesMissingAssetsAndNeverReturnsImagesCardNumbersOrExtras() = runBlocking {
        val first = add("现金")
        val card = add("信用卡 6222 0000 1111 2222", " ", AssetsType.CREDIT)
        val builtIn = add("工资卡", "builtin:asset_icon_salary")
        val signed = add("借记卡 6222000011112222", "https://icons.example.invalid/bank?token=mock-secret")
        add("电子钱包", "data:image/png;base64,c3ludGhldGlj")
        add("旅行", "builtin:book_icon_travel")
        val page = read(ASSET_ICONS, obj("limit" to 1))
        assertTrue(page["truncated"].asBoolean)
        assertEquals(2, page["total"].asInt)
        val next = read(ASSET_ICONS, obj("offset" to page["nextOffset"].asInt))
        assertFalse(next["truncated"].asBoolean)
        val missing = listOf(page, next).map { it.getAsJsonArray("items").single().asJsonObject }
        assertEquals(setOf(first, card), missing.map { it["id"].asLong }.toSet())
        assertTrue(missing.all { it["currentIcon"].asString.isEmpty() })
        val all = read(ASSET_ICONS, obj("missingOnly" to false))
        val rows = all.getAsJsonArray("items").map { it.asJsonObject }.associateBy { it["id"].asLong }
        assertEquals(6, rows.size)
        assertTrue(rows.values.all { it.keySet() == setOf("name", "type", "id", "currentIcon") })
        assertEquals("CREDIT", rows.getValue(card)["type"].asString)
        assertEquals("信用卡 ***", rows.getValue(card)["name"].asString)
        assertEquals("builtin:asset_icon_salary", rows.getValue(builtIn)["currentIcon"].asString)
        assertEquals(3, rows.values.count { it["currentIcon"].asString == "external" })
        assertTrue(listOf("6222", "mock-secret", "example.invalid", "base64", "travel", "private-asset-data")
            .none { it in all.toString() })
        reject(icon(signed))
        assertTrue(executor.history().isEmpty())
    }

    @Test fun proposalOnlyAcceptsAnExistingAssetAndOneNewExactCatalogKeyPerId() = runBlocking {
        db.seedDirectory()
        val id = assets.load().single().id
        for (bad in listOf(" cash ", "CASH", "coffee", "builtin:asset_icon_cash", "💵", "https://icons.example.invalid/a")) {
            reject(icon(id, bad))
        }
        for (other in listOf(0L, -1L, 1000L)) reject(icon(other))
        for (field in listOf("name", "icon", "sort", "currency", "extras")) {
            reject(icon(id).apply { addProperty(field, "override") })
        }
        reject(icon(id).apply { remove("id") })
        reject(icon(id).apply { remove("iconKey") })
        reject(icon(id), icon(id, "wallet"))
        reject(icon(id), assetOp())
        reject(icon(id), obj("type" to "UPDATE_BOOK_ICON", "id" to db.bookNameDao().load().first().id, "iconKey" to "food"))
        assets.updateIcon(id, "builtin:asset_icon_cash")
        reject(icon(id))
        assertTrue(executor.history().isEmpty())
        assertTrue(db.assetsMapDao().list().isEmpty())
    }

    @Test fun selectedBatchRestoresOriginalImagesButNeverOverwritesOtherFields() = runBlocking {
        val url = "https://icons.example.invalid/card.png"
        val data = "data:image/png;base64,c3ludGhldGlj"
        val first = add("信用卡 6222000011112222", url, AssetsType.CREDIT)
        val second = add("购物卡", data)
        val third = add("现金", "builtin:asset_icon_wallet")
        val skipped = add("外币")
        val plan = requireNotNull(propose(icon(first, "credit_card"), icon(second, "gift_card"),
            icon(third), icon(skipped, "foreign_currency")).plan)
        assertEquals(AssetIconPreview("信用卡 ***", "external", "builtin:asset_icon_credit_card"),
            plan.changes.first().assetIcon)
        assertEquals(listOf("external", "external", "builtin:asset_icon_wallet", ""),
            plan.changes.map { it.assetIcon!!.before })
        assertTrue(plan.changes.all { it.categoryIcon == null && it.bookIcon == null && it.impact.changed == 0 })
        assertEquals(url, assets.getById(first)!!.icon)
        assertTrue(executor.history().isEmpty())
        assets.updateSort(first, 12)
        val applied = executor.apply(plan, setOf(1, 2, 3))
        assertTrue(applied.corrections.isEmpty())
        val card = requireNotNull(assets.getById(first))
        assertEquals("builtin:asset_icon_credit_card", card.icon)
        assertEquals(AssetsType.CREDIT, card.type)
        assertEquals(Currency.USD, card.currency)
        assertEquals(12, card.sort)
        assertEquals("private-asset-data", card.extras)
        assertEquals("builtin:asset_icon_gift_card", assets.getById(second)!!.icon)
        assertEquals("builtin:asset_icon_cash", assets.getById(third)!!.icon)
        assertEquals("", assets.getById(skipped)!!.icon)
        val audit = executor.history().single()
        assertTrue(audit.summary.startsWith("3/4") && "外币" !in audit.summary)
        assertEquals(3, JsonParser.parseString(audit.operationsJson).asJsonArray.size())
        val visible = listOf(plan.changes, plan.summary, audit.summary, audit.operationsJson, executor.details(audit)).toString()
        assertTrue(listOf(url, data, "6222", "private-asset-data").none { it in visible })
        assertTrue("external" in visible)
        assertTrue(listOf("6222", "private-asset-data").none { it in audit.beforeJson || it in audit.afterJson })
        assets.update(card.apply { extras = "new-local-data"; currency = Currency.EUR })
        RuleChangeExecutor(db).rollback(applied.auditId)
        executor.rollback(applied.auditId)
        val restored = requireNotNull(assets.getById(first))
        assertEquals(url, restored.icon)
        assertEquals("信用卡 6222000011112222", restored.name)
        assertEquals("new-local-data", restored.extras)
        assertEquals(Currency.EUR, restored.currency)
        assertEquals(12, restored.sort)
        assertEquals(data, assets.getById(second)!!.icon)
        assertEquals("builtin:asset_icon_wallet", assets.getById(third)!!.icon)
        assertTrue(executor.history().single().undone)
    }

    @Test fun maskedRenameAndManualIconChangesBlockStaleApplyAndUndoForTheWholeBatch() = runBlocking {
        val one = add("零钱")
        val two = add("工资卡 6222000011112222")
        suspend fun plan() = requireNotNull(propose(icon(one), icon(two, "salary")).plan)
        val stale = plan()
        assets.update(assets.getById(two)!!.apply { name = "工资卡 6222000033334444" })
        assertTrue(runCatching { executor.apply(stale, setOf(1, 2)) }.exceptionOrNull() is RuleValidationError)
        val changed = plan()
        assets.updateIcon(two, "builtin:asset_icon_bank_card")
        assertTrue(runCatching { executor.apply(changed, setOf(1, 2)) }.exceptionOrNull() is RuleValidationError)
        assertTrue(executor.history().isEmpty())
        assertEquals("", assets.getById(one)!!.icon)
        val applied = executor.apply(plan(), setOf(1, 2))
        assets.updateIcon(two, "builtin:asset_icon_wallet")
        assertTrue(runCatching { executor.rollback(applied.auditId) }.exceptionOrNull() is RuleValidationError)
        assertFalse(executor.history().single().undone)
        assertEquals("builtin:asset_icon_cash", assets.getById(one)!!.icon)
        assertEquals("builtin:asset_icon_wallet", assets.getById(two)!!.icon)
    }

    @Test fun fiftyTargetsCommitOnlyOnceUnderConcurrentConfirmationAndRollbackTogether() = runBlocking {
        val ops = (1..51).map { icon(add("现金账户$it")) }
        reject(*ops.toTypedArray())
        val plan = requireNotNull(propose(*ops.take(50).toTypedArray()).plan)
        val selected = plan.changes.map { it.id }.toSet()
        val results = List(2) { async { runCatching { executor.apply(plan, selected) } } }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is RuleValidationError)
        assertEquals(50, assets.load().count { it.icon == "builtin:asset_icon_cash" })
        executor.rollback(executor.history().single().id)
        assertTrue(assets.load().all { it.icon.isEmpty() })
    }
}
