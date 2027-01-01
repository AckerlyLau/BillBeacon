/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleManageApiTest : CoreTestBase() {
    private val wallet = "example.wallet"
    private val bank = "example.bank"

    @Test fun uncertainCannotAutoRecordOnAddEditToggleOrBulkEnable() = runBlocking<Unit> {
        val row = RuleModel().apply {
            creator = "user"
            struct = """{"action": "uncertain"}"""
            autoRecord = true
        }
        row.id = RuleManageAPI.put(row)
        assertTrue(row.id > 0)
        val dao = db.ruleDao()
        suspend fun current() = dao.byIds(listOf(row.id)).single().autoRecord
        assertEquals(false, current())
        row.autoRecord = true
        assertEquals(row.id, RuleManageAPI.put(row))
        assertEquals(false, current())
        dao.updateFlags(row.id, enabled = false, autoRecord = true)
        assertEquals(false, current())
        val cloud = insert(wallet, "system", "NOTICE", "云端")
        val legacy = insert(bank, "user", "NOTICE", "旧版")
        RuleManageAPI.updateAllAutoRecord(true)
        assertEquals(false, current())
        assertTrue(dao.byIds(listOf(cloud, legacy)).all { it.autoRecord })
        RuleManageAPI.updateAllAutoRecord(false)
        assertTrue(dao.byIds(listOf(row.id, cloud, legacy)).none { it.autoRecord })
    }

    private suspend fun insert(
        pkg: String, creator: String, type: String, name: String, enabled: Boolean = true,
    ): Int = db.ruleDao().insert(RuleModel().apply {
        app = pkg
        this.creator = creator
        this.type = type
        this.name = name
        this.enabled = enabled
    }).toInt()

    @Test fun daoKeepsOnePackagePerRuleForEachCreatorAndAllDefaults() = runBlocking<Unit> {
        val dao = db.ruleDao()
        insert(wallet, "system", "NOTICE", "通知支付")
        insert(wallet, "system", "OCR", "截图支付", enabled = false)
        insert(bank, "system", "DATA", "应用转账")
        insert(bank, "user", "NOTICE", "本地转账", enabled = false)

        val all = listOf(bank, bank, wallet, wallet)
        assertEquals(all, dao.queryApps().sorted())
        assertEquals(all, dao.queryAppsByCreator().sorted())
        assertEquals(all, dao.queryAppsByCreator(null).sorted())
        assertEquals(all, dao.queryAppsByCreator("").sorted())
        assertEquals(listOf(bank, wallet, wallet), dao.queryAppsByCreator("system").sorted())
        assertEquals(listOf(bank), dao.queryAppsByCreator("user"))
        assertTrue(dao.queryAppsByCreator("unknown").isEmpty())
    }

    @Test fun appCountsIncludeDisabledRulesBeyondFirstPageAndRefreshAfterDeletion() = runBlocking<Unit> {
        suspend fun counts(creator: String) =
            RuleManageAPI.apps(creator).entrySet().associate { it.key to it.value.asInt }

        assertTrue(counts("system").isEmpty())
        repeat(10) { insert(wallet, "system", "NOTICE", "支付$it") }
        insert(bank, "system", "DATA", "转账", enabled = false)
        insert(wallet, "user", "NOTICE", "本地支付", enabled = false)
        val local = insert(bank, "user", "OCR", "本地截图")

        assertEquals(RuleManageAPI.apps(), RuleManageAPI.apps(""))
        assertEquals(mapOf(wallet to 11, bank to 2), counts(""))
        assertEquals(mapOf(wallet to 10, bank to 1), counts("system"))
        assertEquals(mapOf(wallet to 1, bank to 1), counts("user"))
        assertTrue(counts("unknown").isEmpty())
        assertEquals(bank, RuleManageAPI.list("", "", "system", 2, 10).single().app)

        RuleManageAPI.delete(local)
        assertEquals(mapOf(wallet to 1), counts("user"))
        assertEquals(mapOf(wallet to 10, bank to 1), counts("system"))
    }

    @Test fun allAppsSearchCombinesCreatorSourceAndPackageFilters() = runBlocking<Unit> {
        val notice = insert(wallet, "system", "NOTICE", "通知支付")
        val data = insert(bank, "system", "DATA", "应用支付", enabled = false)
        val ocr = insert(bank, "system", "OCR", "截图支付")
        val user = insert(bank, "user", "DATA", "本地支付")
        insert(wallet, "system", "NOTICE", "转账")

        suspend fun search(app: String = "", type: String = "", creator: String = "system") =
            RuleManageAPI.list(app, type, creator, 1, 20, "支付").map { it.id }

        assertEquals(listOf(ocr, notice, data), search())
        assertEquals(listOf(notice), search(type = "NOTICE"))
        assertEquals(listOf(ocr), search(type = "OCR"))
        assertEquals(listOf(ocr, data), search(app = bank))
        assertEquals(listOf(data), search(bank, "DATA"))
        assertEquals(listOf(user), search(bank, "DATA", "user"))
        assertEquals(listOf(user, data), search(type = "DATA", creator = ""))
        assertTrue(search(wallet, "DATA").isEmpty())
        assertTrue(search(creator = "unknown").isEmpty())
    }
}
