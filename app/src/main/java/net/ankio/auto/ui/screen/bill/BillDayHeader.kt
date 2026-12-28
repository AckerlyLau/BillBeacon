package net.ankio.auto.ui.screen.bill

import net.ankio.auto.utils.PrefManager
import net.ankio.auto.utils.BillTool
import org.ezbook.server.db.model.baseAmountOrNull
import org.ezbook.server.constant.BillType

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.BillInfoModel
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 日期分组标题：按记账本位币分别汇总收入和支出 */
object BillDayHeader {
    enum class Day { TODAY, YESTERDAY, OTHER }

    fun dayOf(date: String, today: LocalDate = LocalDate.now()): Day =
        when (runCatching { LocalDate.parse(date) }.getOrNull()) {
            today -> Day.TODAY
            today.minusDays(1) -> Day.YESTERDAY
            else -> Day.OTHER
        }

    internal data class Totals(val income: BigDecimal, val expense: BigDecimal, val missingRate: Boolean) {
        val net get() = income - expense
    }

    /** 逐笔折算后再求和，与日净额、月报共用口径。预算标志不影响收支。 */
    internal fun totals(bills: List<BillInfoModel>, base: String?): Totals {
        var income = BigDecimal.ZERO
        var expense = BigDecimal.ZERO
        var missing = false
        for (b in bills) {
            if (!b.money.isFinite() || b.hasFlag(BillInfoModel.FLAG_NOT_COUNT)) continue
            val incoming = when (b.type) {
                BillType.Expend, BillType.ExpendReimbursement -> false
                BillType.Income, BillType.IncomeRefund, BillType.IncomeReimbursement -> true
                else -> continue
            }
            val amount = if (base == null) b.baseAmountOrNull() else b.baseAmountOrNull(base)
            if (amount == null) {
                missing = true
                continue
            }
            val value = BigDecimal.valueOf(amount).abs()
            if (incoming) income += value else expense += value
        }
        return Totals(income.setScale(2, RoundingMode.HALF_UP), expense.setScale(2, RoundingMode.HALF_UP), missing)
    }

    fun net(bills: List<BillInfoModel>, base: String? = null): BigDecimal = totals(bills, base).net

    fun format(net: BigDecimal, symbol: String = "¥"): String {
        val s = DecimalFormat("#,##0.00").format(net.abs())
        return when (net.signum()) { -1 -> "-$symbol$s"; 1 -> "+$symbol$s"; else -> "$symbol$s" }
    }

    fun tag(date: String) = "bill:dayHeader:$date"
}

@Composable
fun BillDayHeaderRow(date: String, bills: List<BillInfoModel>) {
    val d = AnkioTheme.design
    val base = PrefManager.baseCurrency
    val currency = BillTool.currencySymbol(base)
    val totals = BillDayHeader.totals(bills, base)
    val relative = when (BillDayHeader.dayOf(date)) {
        BillDayHeader.Day.TODAY -> stringResource(R.string.bill_day_today)
        BillDayHeader.Day.YESTERDAY -> stringResource(R.string.bill_day_yesterday)
        BillDayHeader.Day.OTHER -> null
    }
    val locale = LocalConfiguration.current.locales[0]
    val calendar = if (relative == null) date else LocalDate.parse(date).format(
        DateTimeFormatter.ofPattern(android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd"), locale))
    val net = BillDayHeader.format(totals.net, currency)
    val mixed = totals.income.signum() != 0 && totals.expense.signum() != 0
    val description = if (mixed) stringResource(R.string.tonal_bill_net, net) else null
    FlowRow(Modifier.fillMaxWidth().padding(top = 5.dp, start = 2.dp, end = 2.dp)
        .testTag(BillDayHeader.tag(date)).semantics { if (description != null) stateDescription = description },
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.padding(end = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ThemeText(relative ?: calendar, d.type.cardTitle, d.colors.text)
            if (relative != null) ThemeText(calendar, d.type.rowSub, d.colors.muted)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            @Composable fun total(label: Int, amount: String) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    ThemeText(stringResource(label), d.type.rowSub, d.colors.muted)
                    ThemeText(amount, d.type.rowSub.copy(fontFeatureSettings = "tnum"), d.colors.muted)
                }
            }
            if (totals.income.signum() > 0) total(R.string.type_for_income, BillDayHeader.format(totals.income, currency))
            if (totals.expense.signum() > 0) total(R.string.type_for_pay, BillDayHeader.format(-totals.expense, currency))
            if (!mixed && totals.net.signum() == 0 && !totals.missingRate) total(R.string.tonal_bill_balance, net)
        }
        if (totals.missingRate) ThemeText(stringResource(R.string.rates_missing), d.type.rowSub, d.colors.warm)
    }
}
