/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.billeditor

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.dialog.BillEditorDialog
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BillEditorCurrencyTest : AppServerTestBase() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun openingALocalBillRefreshesTheDraftAndCancelLeavesTheStoredBillAlone() {
        PrefManager.featureMultiCurrency = true
        val bill = BillInfoModel(type = BillType.Expend, money = 10.0, currency = CurrencyModel("USD", "CNY", 0.0).toJson())
        bill.id = drive {
            db.settingDao().set("currency_rates_CNY",
                """{"baseCurrency":"CNY","day":"${LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"USD":7.25}}""")
            BillAPI.put(bill)
        }
        compose.runOnUiThread {
            BillEditorDialog.showLedgerBill(compose.activity, bill, null) { error("cancel must not save") }
        }
        val conversion = "≈ ${BillTool.formatAmount(72.5)} CNY"
        compose.waitUntil(6000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(conversion, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(BillEditorTags.CANCEL).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(bill, drive { BillAPI.get(bill.id) })
        assertEquals(0.0, bill.currencyModel().rate, 0.0)
    }

    @Test fun noSecondConversionForRemoteCodesAndNoOverwriteAfterManualCurrencyChange() = runBlocking<Unit> {
        PrefManager.featureMultiCurrency = true
        val original = BillInfoModel(money = 12.0, currency = "USD")
        fun editor(enabled: Boolean = true, remote: Boolean = false) = BillEditorState(
            original, BillEditorFeatures(multiCurrency = enabled, remoteEdit = remote), false, false,
        )
        assertNull(BillTool.getConversionText(original))
        editor(remote = true).fillMissingRate("CNY") { error("already converted by the ledger") }
        editor(enabled = false).fillMissingRate("CNY") { error("currency disabled") }
        val state = editor()
        state.fillMissingRate("CNY") { draft ->
            state.edit { currency = "JPY" }
            draft.currency = CurrencyModel("USD", "CNY", 7.0).toJson()
            true
        }
        assertEquals("JPY", state.bill.currency)
        state.fillMissingRate("CNY") { draft ->
            state.edit { remark = "已核对" }
            draft.currency = CurrencyModel("JPY", "CNY", 0.05).toJson()
            true
        }
        assertEquals("已核对", state.bill.remark)
        assertEquals("≈ ${BillTool.formatAmount(0.6)} CNY", BillTool.getConversionText(state.bill))
        assertEquals("USD", original.currency)
    }
}
