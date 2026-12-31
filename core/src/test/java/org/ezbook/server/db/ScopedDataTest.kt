/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.db

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.CategoryAPI
import net.ankio.auto.http.api.RuleManageAPI
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.refund.RefundExecutor
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.ledger.yimu.YiMuSyncBatch
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.tools.BillExportSignal
import org.junit.Assert.*
import org.junit.Test

class ScopedDataTest : CoreTestBase() {
    private fun category(book: String, key: String, parent: String = "-1", kind: BillType = BillType.Expend) =
        CategoryModel().apply {
            name = key
            remoteBookId = book
            remoteId = key
            remoteParentId = parent
            type = kind
            icon = "builtin:cate_icon_food"
        }

    @Test fun deletingAParentAndRestoringABookRespectBookDirectionAndRemoteIds() = runBlocking<Unit> {
        val dao = db.categoryDao()
        val root = CategoryAPI.save(category("a", "root"))
        assertEquals("root", dao.getById(root)?.remoteId)
        val child = CategoryAPI.save(category("a", "child", "root"))
        val income = CategoryAPI.save(category("a", "child", "root", BillType.Income))
        val sibling = CategoryAPI.save(category("b", "child", "root"))
        assertEquals(root, CategoryAPI.delete(root))
        assertNull(dao.getById(child))
        assertNotNull(dao.getById(income))
        val invalid = runCatching { CategoryAPI.replaceBook("a", listOf(category("b", "foreign"))) }
        assertTrue(invalid.isFailure)
        assertNotNull(dao.getById(income))
        val defaults = listOf(category("a", "first").apply { sort = 2 }, category("a", "second"))
        CategoryAPI.replaceBook("a", defaults)
        assertNull(dao.getById(income))
        assertEquals("builtin:cate_icon_food", dao.getById(sibling)?.icon)
        assertEquals(listOf("second", "first"), dao.load("a", "Expend", "-1").map { it.name })
        assertEquals(listOf("second", "first"), dao.loadByBookAndType("a", "Expend").map { it.name })
        assertEquals(3, dao.all().size)
    }

    @Test fun everyDeviceSecretIsRejectedEvenOnBatchAndReplacement() = runBlocking<Unit> {
        val settings = db.settingDao()
        assertEquals(8, Setting.credentialKeys.size)
        for (secret in Setting.credentialKeys) {
            val row = SettingModel().apply { key = secret; value = "fixture" }
            assertTrue(runCatching { settings.set(secret, row.value) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { settings.insertAll(listOf(row)) }.exceptionOrNull() is IllegalArgumentException)
            assertNull(settings.query(secret))
        }
        settings.set(Setting.NOTE_FORMAT, "one")
        settings.set(Setting.NOTE_FORMAT, "two")
        assertEquals("two", settings.load().single().value)
    }

    @Test fun removeChecksTheEntireVisibleGroupAndNotifiesOnlyOnce() = runBlocking<Unit> {
        val row = BillInfoModel(money = 12.0).apply { id = BillAPI.put(this) }
        val child = row.copy(id = 0, groupId = row.id).apply { id = BillAPI.put(this) }
        var changes = 0
        BillExportSignal.register { changes++ }
        try {
            YiMuSyncBatch.run {
                assertFalse(BillAPI.removeIfCurrent(row, emptyList()))
                assertFalse(BillAPI.removeIfCurrent(row, listOf(child.copy(money = 10.0))))
                assertFalse(YiMuSyncBatch.detached(row.id))
                assertEquals(0, changes)
                assertTrue(BillAPI.removeIfCurrent(row, listOf(child)))
                assertTrue(YiMuSyncBatch.detached(row.id))
                assertTrue(YiMuSyncBatch.detached(child.id))
                assertNull(BillAPI.get(child.id))
                assertEquals(1, changes)
            }
        } finally {
            BillExportSignal.register(null)
        }
    }

    @Test fun anOldLedgerLinkCannotPromoteADetachedChildToSynced() = runBlocking<Unit> {
        val dao = db.billInfoDao()
        val id = dao.insert(BillInfoModel(groupId = 55, state = BillState.Synced))
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, remoteBillId = "x", createdAt = 20))
        dao.unGroup(id, 20)
        assertEquals(BillState.Wait2Edit, dao.queryId(id)?.state)
    }

    @Test fun anUnverifiedRefundRemainsVisibleButCannotBeResubmittedAsPartOfABatch() = runBlocking<Unit> {
        val bill = BillInfoModel(type = BillType.IncomeRefund, state = BillState.Edited, money = 18.0)
        bill.id = BillAPI.put(bill)
        val link = RefundMatchModel(localBillId = bill.id, status = "confirmed", errorMessage = RefundExecutor.UNVERIFIED_INCOME)
        val linkId = db.refundMatchDao().insert(link)
        assertTrue(BillAPI.sync().isEmpty())
        assertEquals(bill, BillAPI.uncommitted().single())
        db.refundMatchDao().update(link.copy(id = linkId, errorMessage = "连接被拒绝"))
        assertEquals(bill, BillAPI.sync().single())
    }

    @Test fun disablingUsesTheExactAppNameAndCaptureType() = runBlocking<Unit> {
        val dao = db.ruleDao()
        val originals = listOf("a" to "付款", "a" to "快捷付款", "b" to "付款")
        for ((pkg, label) in originals) {
            dao.insert(RuleModel().apply { app = pkg; name = label; type = "NOTICE"; enabled = true })
        }
        dao.insert(RuleModel().apply { app = "a"; name = "付款"; type = "OCR"; enabled = true })
        assertFalse(RuleManageAPI.disableExact("a", "%", "NOTICE"))
        assertTrue(RuleManageAPI.disableExact("a", "付款", "NOTICE"))
        assertEquals("快捷付款", dao.loadAllEnabled("a", "NOTICE").single().name)
        assertEquals("付款", dao.loadAllEnabled("b", "NOTICE").single().name)
        assertEquals("付款", dao.loadAllEnabled("a", "OCR").single().name)
    }
}
