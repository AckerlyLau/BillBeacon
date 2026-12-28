/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.sync.Mutex
import net.ankio.auto.App
import net.ankio.auto.autoApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.currency.CurrencyService
import java.util.concurrent.TimeUnit

class CurrencySyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!PrefManager.featureMultiCurrency) return Result.success()
        return if (refresh() || !PrefManager.featureMultiCurrency) Result.success() else Result.retry()
    }

    companion object {
        const val NAME = "currency-rate-sync"
        private val foreground = Mutex()

        fun configure() {
            if (!WorkManager.isInitialized()) return
            val manager = WorkManager.getInstance(autoApp)
            if (!PrefManager.featureMultiCurrency) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<CurrencySyncWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /** 冷启动与首个 Activity 进入前台可能重合，合并为一次检查。 */
        fun onForeground() {
            if (!PrefManager.featureMultiCurrency) return
            App.launchIO {
                if (!foreground.tryLock()) return@launchIO
                try {
                    refresh()
                } finally {
                    foreground.unlock()
                }
            }
        }

        internal suspend fun refresh(force: Boolean = false): Boolean =
            PrefManager.featureMultiCurrency && PrefManager.syncCurrencySettings() &&
                PrefManager.featureMultiCurrency && CurrencyService.refresh(PrefManager.baseCurrency, force)
    }
}
