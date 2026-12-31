/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.service

import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.dialog.loadCurrencyChoices
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.Setting
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class CurrencySyncWorkerTest : AppServerTestBase() {
    @Test fun onlyEnabledCurrenciesScheduleUniqueDailyConnectedWorkAndClosingCancels() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val manager = WorkManager.getInstance(app)
        fun work() = manager.getWorkInfosForUniqueWork(CurrencySyncWorker.NAME).get()
        CurrencySyncWorker.configure()
        assertTrue(work().isEmpty())
        PrefManager.featureMultiCurrency = true
        CurrencySyncWorker.configure()
        val job = work().single()
        assertEquals(WorkInfo.State.ENQUEUED, job.state)
        assertEquals(NetworkType.CONNECTED, job.constraints.requiredNetworkType)
        assertEquals(TimeUnit.HOURS.toMillis(24), job.periodicityInfo?.repeatIntervalMillis)
        PrefManager.featureMultiCurrency = false
        assertEquals(WorkInfo.State.CANCELLED, work().single().state)
        assertFalse(drive { CurrencySyncWorker.refresh(force = true) })
    }

    @Test fun selectorReadsSwitchAndBaseImmediatelyWithoutRoomCopies() = drive {
        app.getSharedPreferences("it", 0).edit().putBoolean(Setting.SETTING_CURRENCY_MANAGER, true)
            .putString(Setting.SETTING_BASE_CURRENCY, "USD").commit()
        val json = """{"baseCurrency":"USD","day":"${LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"EUR":1.15}}"""
        db.settingDao().set("currency_rates_USD", json)
        assertTrue(SettingUtils.featureMultiCurrency())
        assertEquals("USD", SettingUtils.baseCurrency())
        assertNull(db.settingDao().query(Setting.SETTING_CURRENCY_MANAGER))
        val rates = requireNotNull(loadCurrencyChoices("USD"))
        assertEquals(1.15, rates.getValue("EUR").rate, 0.0)
        assertNull(db.settingDao().query(Setting.SETTING_BASE_CURRENCY))
        PrefManager.baseCurrency = "EUR"
        assertEquals("EUR", SettingUtils.baseCurrency())
    }

    @Test fun freshDailyTableDoesNotNeedAnUpdateOnResume() = drive {
        val json = """{"baseCurrency":"CNY","day":"${LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"EUR":8}}"""
        db.settingDao().set("currency_rates_CNY", json)
        PrefManager.featureMultiCurrency = true
        assertTrue(CurrencySyncWorker.refresh())
        assertEquals(json, db.settingDao().query("currency_rates_CNY")?.value)
    }
}
