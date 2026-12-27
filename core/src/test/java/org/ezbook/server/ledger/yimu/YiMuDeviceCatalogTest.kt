/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.Setting
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class YiMuDeviceCatalogTest : CoreTestBase() {
    @Test fun currentBookAndMergedAccountTypesReachRoomWithoutOverwritingLocalChoice() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, _ ->
                when (tool) {
                    "list_books" -> """{"current_book":"账本乙","books":[{"id":1,"name":"账本甲"},{"id":2,"name":"账本乙"}]}"""
                    "list_accounts" -> """
                        {"accounts":[{"name":"账户甲","type":"现金"},{"name":"账户乙","type":"信贷","bill_day":12}],
                         "debt_accounts":[{"name":"账户甲","type":"贷款"},{"name":"账户丙","type":"报销"},{"name":"账户丁","type":"贷款"}]}
                    """
                    else -> null
                }
            }
            val syncer = YiMuCatalogSyncer(YiMuMcpClient(fake.config()))
            val result = syncer.sync()
            assertEquals("账本乙", result.defaultBook)
            assertEquals("账本乙", db.settingDao().query(Setting.DEFAULT_BOOK_NAME)!!.value)
            assertEquals(4, result.accounts)
            assertEquals(AssetsType.NORMAL, db.assetsDao().query("账户甲")!!.type)
            assertEquals(AssetsType.CREDIT, db.assetsDao().query("账户乙")!!.type)
            assertEquals(AssetsType.BORROWER, db.assetsDao().query("账户丙")!!.type)
            assertEquals(AssetsType.CREDITOR, db.assetsDao().query("账户丁")!!.type)
            db.settingDao().set(Setting.DEFAULT_BOOK_NAME, "账本甲")
            assertEquals("账本甲", syncer.sync().defaultBook)
        }
    }

    @Test fun currentFlagsAndLegacyArraysKeepTheirMeaning() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            for (key in listOf("current", "is_current", "isCurrent", "is_default")) {
                fake.respond = { _, _ -> """[{"name":"账本甲"},{"name":"账本乙","$key":true}]""" }
                assertEquals("账本乙", client.listBooks().single { it.isDefault }.name)
            }
            fake.respond = { _, _ -> """["账户甲",{"name":"账户乙","type":"credit_card"}]""" }
            val accounts = client.listAccounts()
            assertEquals(listOf("账户甲", "账户乙"), accounts.map { it.name })
            assertEquals("credit_card", accounts.last().type)
        }
    }
}
