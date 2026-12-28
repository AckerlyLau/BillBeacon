/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.ui.api.findComponentActivity
import net.ankio.auto.ui.screen.home.HomeTabs
import net.ankio.auto.ui.screen.home.LocalTabSwitcher
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.ledger.yimu.YiMuLedgerReader
import org.ezbook.server.tools.runCatchingExceptCancel

/** 只带日期与收支合计，不传报告原文、商户、账户或明细。 */
internal class AnalysisRequest(
    private val start: Long,
    private val end: Long,
    private val income: Double? = null,
    private val expense: Double? = null,
    private val missingRates: Boolean = false,
) {
    private fun day(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
    private val from = day(start)
    private val to = day(end)
    private val month = YearMonth.from(from)
    private val fullMonth = from == month.atDay(1) && to == month.atEndOfMonth()

    // “本月”任务截至今天。跨月和自定义区间保留原始日期，不能套用首页的整月合计。
    val key = if (fullMonth || (from == month.atDay(1) && to == LocalDate.now() && YearMonth.from(to) == month))
        month.toString() else "$from — $to"
    val title get() = autoApp.getString(R.string.agent_period_title, key)

    suspend fun context(): String {
        val totals = runCatchingExceptCancel {
            when {
                income != null && expense != null -> Totals(income, expense, missingRates)
                fullMonth && PrefManager.usesYiMuLedger() -> {
                    val stats = YiMuLedgerReader(PrefManager.yimuConfig())
                        .monthlyStatsOrNull(month.year, month.monthValue) ?: return@runCatchingExceptCancel null
                    Totals(stats["income"], stats["expense"], (stats["missingRateCount"] ?: 0.0) > 0)
                }
                else -> {
                    val stats = BillAPI.summary(start, end, key)?.get("basicStats") as? Map<*, *>
                    fun value(field: String) = (stats?.get(field) as? Number)?.toDouble()
                    Totals(value("totalIncome"), value("totalExpense"), (value("missingRateCount") ?: 0.0) > 0)
                }
            }
        }.getOrNull()
        val period = "$from — $to"
        val inc = totals?.income
        val exp = totals?.expense
        if (inc == null || exp == null || !inc.isFinite() || !exp.isFinite()) {
            return autoApp.getString(R.string.agent_period_unavailable, period)
        }
        return autoApp.getString(R.string.agent_period_totals, period, PrefManager.baseCurrency,
            BillTool.formatAmount(inc), BillTool.formatAmount(exp)) +
            if (totals.missingRates) "\n" + autoApp.getString(R.string.rates_missing) else ""
    }

    private data class Totals(val income: Double?, val expense: Double?, val missingRates: Boolean)

    companion object {
        fun month(period: YearMonth = YearMonth.now(), income: Double? = null, expense: Double? = null,
                  missingRates: Boolean = false): AnalysisRequest {
            fun first(m: YearMonth) = m.atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            return AnalysisRequest(first(period), first(period.plusMonths(1)) - 1, income, expense, missingRates)
        }

        fun task(task: AnalysisTaskModel, income: Double? = null, expense: Double? = null) =
            AnalysisRequest(task.startTime, task.endTime, income, expense)
    }
}

/** 复用底栏的活动级 VM。导航参数和系统保存的返回栈里都不放财务数据。 */
@Composable
internal fun AnalyzeWithAgent(tag: String, request: () -> AnalysisRequest) {
    val host = LocalContext.current.findComponentActivity()
    val switch = LocalTabSwitcher.current
    val d = AnkioTheme.design
    Row(
        Modifier.fillMaxWidth().testTag(tag).clickable(role = Role.Button) {
            ViewModelProvider(host)["ai_tab", AgentChatViewModel::class.java].openAnalysis(request())
            switch(HomeTabs.AI)
        }.heightIn(min = 44.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeIcon(R.drawable.ic_ai, null, Modifier.size(18.dp), tint = d.colors.accent)
        ThemeText(stringResource(R.string.agent_analyze_more), d.type.rowTitle, d.colors.accent)
    }
}
