/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPrefsTest {
    private val log = mutableListOf<String>()
    private val fx = object : RecordingPrefs.Effects {
        override fun openYiMuMcp() { log += "mcp" }
        override fun pickBookApp() { log += "app" }
        override fun pickDefaultBook() { log += "book" }
        override fun pickBaseCurrency() { log += "base" }
        override fun pickCurrencies() { log += "currencies" }
        override fun updateRates() { log += "rates" }
        override fun openRemarkFormat() { log += "remark" }
        override fun onAutoRecordBillChanged(enabled: Boolean) { log += "auto:$enabled" }
    }
    private val store = MapPrefStore(mutableMapOf("delayedSyncThreshold" to 30, "autoGroupTimeThreshold" to 5))
    private val c = RecordingPrefs.controller(store, fx)

    @Test fun badgeVisibilitySwitchesBelongToBillManagement() {
        assertTrue(c.sections.none { it.title == net.ankio.auto.R.string.setting_category_bill_mark })
        val group = c.sections.single { it.title == net.ankio.auto.R.string.setting_category_bill_management }
        for (key in listOf("billFlagNotCount", "billFlagNotBudget")) {
            c.click(group.items.single { it.key == key })
            assertTrue(store.bool(key))
        }
        assertTrue(c.sections.flatMap { it.items }.none { it.key in setOf("landscapeDnd", "ruleMatchIncludeDisabled") })
    }

    @Test fun backgroundUriLaunchRequiresOptIn() {
        val option = c.find("allowBackgroundUriLaunch") as SwitchPref
        assertFalse(store.bool(option.key))
        c.toggle(option, true)
        assertTrue(store.bool(option.key))
    }

    @Test fun manualSyncResetsAndDisablesDelay() {
        val delay = c.find("delayedSyncThreshold")
        assertTrue(delay.enabled())
        c.toggle(c.find("manualSync") as SwitchPref, true)
        assertEquals(0, store.int("delayedSyncThreshold"))
        assertFalse(delay.enabled())
    }

    @Test fun groupThresholdMustBePositive() {
        store.setBool("autoGroup", true)
        val p = c.find("autoGroupTimeThreshold") as TextPref
        c.click(p); c.submitEdit("0")
        assertNotNull(c.editing)
        c.submitEdit("10")
        assertEquals(10, store.int("autoGroupTimeThreshold"))
    }

    @Test fun assetDependencies() {
        val currency = c.find("featureMultiCurrency") as SwitchPref
        val base = c.find("baseCurrency")
        val selected = c.find("selectedCurrencies")
        val reimburse = c.find("featureReimbursement")
        // 多币种与资产管理解绑：关闭资产管理纯记账时仍可配置多币种与本位币
        assertTrue(currency.enabled())
        assertFalse(base.enabled())
        assertFalse(selected.enabled())
        assertFalse(reimburse.enabled())
        c.toggle(currency, true)
        assertTrue(base.enabled())
        assertTrue(selected.enabled())
        c.toggle(c.find("featureAssetManage") as SwitchPref, true)
        assertTrue(reimburse.enabled())
        c.toggle(c.find("autoAssetMapping") as SwitchPref, true)
        c.toggle(c.find("featureAssetManage") as SwitchPref, false)
        assertFalse(store.bool("autoAssetMapping"))
        assertFalse(reimburse.enabled())
        assertTrue(currency.enabled())
        assertTrue(base.enabled())
        assertTrue(selected.enabled())
    }

    @Test fun exchangeRateUpdateFollowsCurrencySwitch() {
        val rates = c.find("updateRates")
        // 即使未开启资产管理，手动更新汇率也只跟随多币种开关
        assertFalse(store.bool("featureAssetManage"))
        c.click(rates)
        assertTrue(log.isEmpty())
        val multi = c.find("featureMultiCurrency") as SwitchPref
        c.toggle(multi, true)
        c.click(rates)
        c.toggle(multi, false)
        c.click(rates)
        assertEquals(listOf("rates"), log)
    }

    @Test fun opensYiMuMcpSettings() {
        c.click(c.find("yimuMcp"))
        assertEquals(listOf("mcp"), log)
    }

    @Test fun clicksDispatch() {
        c.click(c.find("bookApp")); c.click(c.find("remarkFormat"))
        c.click(c.find("defaultBook")) // 多账本未开启，不可点
        store.setBool("featureMultiBook", true)
        c.click(c.find("defaultBook"))
        assertEquals(listOf("app", "remark", "book"), log)
    }

    @Test fun autoRecordBillToggleDispatchesBatchEffect() {
        c.toggle(c.find("autoRecordBill") as SwitchPref, true)
        c.toggle(c.find("autoRecordBill") as SwitchPref, false)
        assertEquals(listOf("auto:true", "auto:false"), log)
    }

    @Test fun transferRecognitionFollowsAssetManagement() {
        val assets = c.find("featureAssetManage") as SwitchPref
        val transfer = c.find("autoTransferRecognition") as SwitchPref
        val threshold = c.find("autoTransferTimeThreshold")
        assertFalse(transfer.enabled())
        c.toggle(assets, true)
        c.toggle(transfer, true)
        assertTrue(threshold.enabled())
        c.toggle(assets, false)
        assertFalse(transfer.enabled())
        assertFalse(threshold.enabled())
        assertFalse(store.bool(transfer.key))
    }
}
