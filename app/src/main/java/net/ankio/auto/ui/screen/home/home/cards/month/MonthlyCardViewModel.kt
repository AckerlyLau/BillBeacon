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

package net.ankio.auto.ui.screen.home.home.cards.month

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.YearMonth
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.BuildConfig
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.ui.screen.agent.AnalysisRequest
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.ledger.yimu.YiMuLedgerReader

class MonthlyCardViewModel : ViewModel() {
    private data class Source(
        val month: YearMonth,
        val bookApp: String,
        val baseCurrency: String,
        val yiMuEndpoint: String?,
        val endpointChangedAt: Long?,
    )

    private var source: Source? = null
    private data class Totals(val income: Double, val expense: Double, val missingRates: Boolean)
    private var totals by mutableStateOf<Totals?>(null)
    var hidden by mutableStateOf(PrefManager.homePrivacyMode)
        private set

    private fun amount(value: (Totals) -> Double): String = when {
        hidden -> "****"
        else -> totals?.let { String.format(Locale.getDefault(), "%,.2f", value(it)) } ?: "—"
    }

    val incomeAmount get() = amount { it.income }
    val expenseAmount get() = amount { it.expense }
    val balanceAmount get() = amount { it.income - it.expense }
    val missingRates get() = totals?.missingRates == true
    val spendingShare get() = totals?.takeUnless { hidden || it.missingRates }
        ?.let { expenseShare(it.income, it.expense) }

    var isExpenseRed by mutableStateOf(PrefManager.isExpenseRed)
        private set
    var isIncomeUp by mutableStateOf(PrefManager.isIncomeUp)
        private set

    var showAiButton by mutableStateOf(PrefManager.featureAiAvailable && PrefManager.aiMonthlySummary)
        private set
    var showSyncButton by mutableStateOf(PrefManager.bookApp != BuildConfig.APPLICATION_ID)
        private set

    var month by mutableStateOf(YearMonth.now())
        private set
    internal val analysis get() = totals?.let {
        AnalysisRequest.month(month, it.income, it.expense, it.missingRates)
    } ?: AnalysisRequest.month(month)

    fun togglePrivacy() {
        hidden = !hidden
        PrefManager.homePrivacyMode = hidden
    }

    private var loading: Job? = null

    fun refresh() {
        isExpenseRed = PrefManager.isExpenseRed
        isIncomeUp = PrefManager.isIncomeUp
        showAiButton = PrefManager.featureAiAvailable && PrefManager.aiMonthlySummary
        showSyncButton = PrefManager.bookApp != BuildConfig.APPLICATION_ID

        hidden = PrefManager.homePrivacyMode
        loading?.cancel()
        val period = YearMonth.now()
        val yiMu = if (PrefManager.usesYiMuLedger()) PrefManager.yimuConfig() else null
        val next = Source(period, PrefManager.bookApp, PrefManager.baseCurrency, yiMu?.endpoint, yiMu?.endpointChangedAt)
        if (source != next) {
            source = next
            month = period
            totals = null
        }
        loading = viewModelScope.launch {
            try {
                val stats = if (yiMu != null) {
                    YiMuLedgerReader(yiMu).monthlyStatsOrNull(period.year, period.monthValue, next.baseCurrency)
                } else BillAPI.getMonthlyStats(period.year, period.monthValue)
                ensureActive()
                if (stats == null) return@launch
                val income = stats["income"]?.takeIf { it.isFinite() } ?: return@launch
                val expense = stats["expense"]?.takeIf { it.isFinite() } ?: return@launch
                totals = Totals(income, expense, (stats["missingRateCount"] ?: 0.0) > 0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                net.ankio.auto.storage.Logger.w("Monthly overview unavailable")
            }
        }
    }
}

/** 只比较已折算的本月收支总额。无流水或退款造成负支出时，饼图没有可解释的占比。 */
internal fun expenseShare(income: Double, expense: Double): Float? {
    val total = income + expense
    if (!total.isFinite() || total <= 0.0 || income < 0.0 || expense < 0.0) return null
    return (expense / total).toFloat()
}
