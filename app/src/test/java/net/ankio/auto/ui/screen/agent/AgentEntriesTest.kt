/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import java.time.YearMonth
import net.ankio.auto.R
import net.ankio.auto.http.api.AppDataAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.bill.BufferEntry
import net.ankio.auto.ui.screen.bill.BufferFilter
import net.ankio.auto.ui.screen.bill.ReviewPatch
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.IconDomain
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.MergeAudit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class, qualifiers = "en-rUS")
class AgentEntriesTest : AppServerTestBase() {
    @Test fun scenesRetainPeriodsAndIconRoutingEvenWithAnEnglishQuestion() {
        val scenes = sceneReferences(app)
        val month = YearMonth.now()
        for ((key, period) in listOf(R.string.entry_ref_month to month, R.string.entry_ref_last_month to month.minusMonths(1))) {
            val ref = scenes.single { it.title == app.getString(key) }
            assertTrue(period.atDay(1).toString() in ref.text && period.atEndOfMonth().toString() in ref.text)
        }
        for ((skill, domain) in listOf(
            AgentSkill.ASSIGN_BOOK_ICONS to IconDomain.BOOK, AgentSkill.ASSIGN_CATEGORY_ICONS to IconDomain.CATEGORY,
            AgentSkill.ASSIGN_ASSET_ICONS to IconDomain.ASSET,
        )) {
            val ref = scenes.single { it.title == app.getString(skill.title) }
            assertEquals(domain, ref.iconDomain)
            assertEquals(domain, ContextRef.read(ref.toJson())?.iconDomain)
            assertTrue(app.getString(R.string.entry_ref_icons) in ref.text)
            assertFalse("配图标" in ref.text || "配图标" in skill.shortPrompt(app))
            assertEquals(RefKind.SCENE, ref.kind)
        }
        assertEquals(scenes.size, scenes.distinctBy { it.title }.size)
        assertTrue(app.getString(BufferFilter.COMMITTED.label) in app.bufferScope(BufferFilter.COMMITTED, 7))
    }

    @Test fun matchingSamplesKeepTheExactIdsButNeverExposeImageBytesCredentialsOrPhoneNumbers() {
        val sample = AppDataModel().apply {
            id = 12345678
            app = "example.capture"
            data = "Cafe 12.00 13812345678 token=synthetic-secret"
            image = "not-part-of-this-sample"
        }
        val textOnly = drive {
            db.dataDao().insert(sample)
            AppDataAPI.referenceSamples(id = sample.id).single()
        }
        val raw = app.rawEntry(sample.id, textOnly)
        val bill = BillInfoModel(appDataId = sample.id, money = 12.0, remark = sample.data, shopName = "Cafe")
            .apply { id = 87654321 }
        val local = app.billEntry(BufferEntry.Local(bill))
        for (entry in listOf(raw, local)) {
            val request = entry.references.withQuestion(entry.prompt)
            assertTrue("appDataId=12345678" in request)
            assertTrue("Cafe" in request)
            assertFalse("13812345678" in request || "synthetic-secret" in request || sample.image in request)
            assertFalse("Cafe" in entry.prompt)
        }
        assertTrue("localBillId=87654321" in local.references.single().source)
        assertFalse("Cafe" in app.rawEntry(1L, textOnly).references.single().text)
        assertEquals(0, license.requestCount)
    }

    @Test fun resolvedConflictUsesEachHistoricalSideAndKeepsItsOwnSource() {
        val local = BillInfoModel(remark = "Local coffee", appDataId = 15L)
        val external = BillInfoModel(remark = "Original coffee", appDataId = 19L)
        val audit = MergeAudit("merged", "manual", "local", 27L, local, external)
        val row = BufferEntry.Merged(ExternalBillModel(id = 29L, remoteId = "R1"),
            ReviewPatch(appDataId = 20L), audit)
        val (kept, replaced) = app.billEntry(row).references
        assertTrue("Local coffee" in kept.text && "Original coffee" !in kept.text)
        assertTrue("appDataId=15" in kept.source && "localBillId=27" in kept.source)
        assertTrue("appDataId=19" in replaced.source && "remoteBillId=R1" in replaced.source)
        assertTrue("Original coffee" in replaced.text && app.getString(R.string.buffer_replaced) in replaced.text)
    }

    @Test fun draftsReferenceTheCurrentConfigurationWithoutMutatingIt() {
        val original = PrefManager.noteFormat
        val scope = app.getString(R.string.entry_ref_template, "Coffee %amount%")
        val entry = AgentSkill.TUNE_REMARK_TEMPLATE.entry(app, scope)
        assertTrue("Coffee" in entry.references.single().text)
        assertFalse("Coffee" in entry.prompt)
        assertEquals(original, PrefManager.noteFormat)
    }
}
